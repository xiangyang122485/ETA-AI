package io.github.mangi.eta.agent.terminal.files

import java.io.File
import java.util.Base64
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import io.github.mangi.eta.agent.terminal.OneShotShellResult
import io.github.mangi.eta.agent.terminal.SHELL_STDIN_FAILED_EXIT_CODE
import io.github.mangi.eta.testing.assumePosixFileSystem
import io.github.mangi.eta.testing.assumePosixShell
import io.github.mangi.eta.agent.terminal.shellQuote
import io.github.mangi.eta.agent.terminal.ExecutionIdentity

/** 读取预算：这几条用例量的是"字节能不能原样回来"，不是预算本身。 */
private const val UNLIMITED = 1_000_000

class ShellFileToolBackendTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun resolvePreservesQuotedPathsAndUsesEnvironmentHome() {
        assumePosixShell()
        assumePosixFileSystem()
        val backend = newBackend { command, _, _ ->
            runShell("readlink() { printf '%s\\n' \"\$3\"; }; $command")
        }
        listOf(
            "/workspace/plain", "/workspace/a b", "/workspace/a'b", "/workspace/line\nend\n",
            "/workspace/\$(printf injected)", "/workspace/`printf injected`", "/workspace/*?[x]",
        ).forEach { path -> assertEquals(path, backend.resolve(path)) }
        assertEquals("/workspace/-leading-option", backend.resolve("-leading-option"))
        assertEquals("/guest-home", backend.resolve("~"))
        assertEquals("/guest-home/a'b", backend.resolve("~/a'b"))
    }

    @Test
    fun resolveDoesNotCollapseDotDotBeforeFollowingRemoteSymlink() {
        var requested = ""
        val backend = newBackend { command, _, _ ->
            requested = command
            result("/elsewhere/file\n")
        }
        assertEquals("/elsewhere/file", backend.resolve("link/../file"))
        assertTrue(requested, requested.contains("'/workspace/link/../file'"))
        val missing = newBackend { _, _, _ -> result(exit = 1) }
        assertEquals("/workspace/link/../new/file", missing.resolve("link/../new/file"))
        assertFailure("FILE_COMMAND_FAILED") { newBackend { _, _, _ -> result(exit = 127) }.resolve("file") }
        assertFailure("INVALID_PATH") { backend.resolve("bad\u0000path") }
    }

    @Test
    fun statPassesRealNewlineFormatAndPathAsSeparateLiteralArguments() {
        assumePosixShell()
        assumePosixFileSystem()
        val file = temporaryFolder.newFile("-a'b\n\$(printf injected)`printf injected`")
        val arguments = File(temporaryFolder.root, "stat-arguments")
        val backend = newBackend { command, _, _ ->
            val stub = "stat() { printf '%s\\000' \"\$@\" > ${shellQuote(arguments.absolutePath)}; " +
                "printf '7\\n1:2:7:10:11:modified:changed\\n'; }; "
            runShell(stub + command)
        }
        val stat = backend.stat(file.absolutePath)
        assertEquals(FileToolKind.FILE, stat.kind)
        assertEquals(7L, stat.sizeBytes)
        val args = arguments.readText().split('\u0000').dropLast(1)
        assertEquals(listOf("-c", "%s\n%d:%i:%s:%Y:%Z:%y:%z", "--", file.absolutePath), args)
    }

    @Test
    fun statRejectsInvalidOrTruncatedMetadata() {
        listOf(
            "unknown\n7\n1:2:7:10:11:modified:changed\n",
            "file\n-1\n1:2:-1:10:11:modified:changed\n",
            "file\n7\\n1:2:7:10:11:modified:changed\n",
            "file\n7\n",
            "file\n7\n1:2:8:10:11:modified:changed\n",
            "file\n7\n?:2:7:10:11:modified:changed\n",
        ).forEach { output ->
            assertFailure("FILE_METADATA_INVALID") { newBackend { _, _, _ -> result(output) }.stat("/workspace/a") }
        }
        assertFailure("UNSUPPORTED_ENCODING") {
            newBackend { _, _, _ -> OneShotShellResult(0, byteArrayOf(0xc3.toByte(), 0x28), byteArrayOf()) }.stat("/workspace/a")
        }
        assertFailure("FILE_OUTPUT_LIMIT") {
            newBackend { _, _, _ -> result(metadata(), truncated = true) }.stat("/workspace/a")
        }
    }

    @Test
    fun blockReadsReturnExactUnalignedByteRangeAndHandleEof() {
        val bytes = ByteArray(20_000) { (it % 251).toByte() }
        val backend = newBackend { command, input, maxBytes ->
            assertEquals(null, input)
            assertTrue(command, command.contains("dd if='/workspace/a' bs=4096"))
            assertTrue(command, command.contains("| base64"))
            val emitted = shellWindow(command, bytes)
            assertTrue("预算小于 shell 这次要吐出的字节数：$maxBytes < ${emitted.size}", maxBytes >= emitted.size)
            result(emitted.decodeToString())
        }
        listOf(0L to 4, 4095L to 6, 4096L to 4096, 8193L to 7000, 19_998L to 8, 30_000L to 8).forEach { (offset, limit) ->
            val start = offset.coerceAtMost(bytes.size.toLong()).toInt()
            assertArrayEquals(bytes.copyOfRange(start, (start + limit).coerceAtMost(bytes.size)), backend.readBytes("/workspace/a", offset, limit))
        }
        assertFailure("INVALID_ARGUMENT") { backend.readBytes("/workspace/a", -1, 2) }
        assertFailure("INVALID_ARGUMENT") { backend.readBytes("/workspace/a", 0, 0) }
    }

    /**
     * #237：adb 那一路的一次性命令把 stdout 当 **UTF-8 字符串**收回（AdbSession.Result.stdout 是 String），
     * 再转回字节交给文件层。凡是构不成 UTF-8 序列的字节都在那一趟变成 U+FFFD，长度也会变。
     *
     * 判据落在字节上：裸字节的读法红在这里（读回来的不是盘上那份），而不是红在我模拟通道的某一句里。
     */
    @Test
    fun binaryReadReturnsExactlyTheBytesOnDiskThroughTheUtf8LossyChannel() {
        // 41 字节的 PNG 签名 + 一段高位字节：嵌进文档的图就是这种形状，读成字符串再转回来必然变形。
        val png = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10) + ByteArray(33) { (it - 128).toByte() }
        val backend = newBackend { command, input, _ ->
            assertEquals(null, input)
            if ("dd if=" in command) result(lossyChannel(shellWindow(command, png))) else result(metadata(size = png.size.toLong()))
        }
        assertArrayEquals(png, backend.readAllBytes("/workspace/a", UNLIMITED))
        assertArrayEquals(png, backend.readBytes("/workspace/a", 0, png.size))
        assertArrayEquals(png.copyOfRange(8, png.size), backend.readBytes("/workspace/a", 8, png.size - 8))
    }

    /** 整份读与窗口读都必须在同一份通道上成立：短读不能靠补零凑够长度，也不能交出被削过尾的另一份。 */
    @Test
    fun wholeFileReadNeverPadsBytesThatTheChannelNeverReturned() {
        val source = ByteArray(5_000) { (it * 7 % 256 - 128).toByte() }
        val backend = newBackend { command, input, _ ->
            assertEquals(null, input)
            if ("dd if=" in command) result(lossyChannel(shellWindow(command, source))) else result(metadata(size = source.size.toLong()))
        }
        assertArrayEquals(source, backend.readAllBytes("/workspace/a", UNLIMITED))
        assertNull("文件比预算大时要交回 null，不能交一份截过的", backend.readAllBytes("/workspace/a", 10))
        assertArrayEquals(source.copyOfRange(0, 1_000), backend.readBytes("/workspace/a", 0, 1_000))
    }

    /** 送回来的连一个完整的 base64 块都凑不出来时报错交回：静默交一份短了的字节＝让调用方拿一份看不出问题的文件。 */
    @Test
    fun truncatedBase64StreamFailsInsteadOfReturningPartialBytes() {
        val backend = newBackend { command, input, _ ->
            assertEquals(null, input)
            if ("dd if=" in command) {
                val emitted = shellWindow(command, ByteArray(41) { (it - 128).toByte() })
                result(emitted.decodeToString().dropLast(3))
            } else result(metadata(size = 41))
        }
        assertFailure("FILE_OUTPUT_INVALID") { backend.readBytes("/workspace/a", 0, 41) }
    }

    /** 通道若把行尾换成 `\r\n`（带终端时 adb 就这样），换行仍不该被当成文件内容的一部分。 */
    @Test
    fun carriageReturnsInsideTheBase64StreamAreNotReadAsFileBytes() {
        val png = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10) + ByteArray(90) { (it - 128).toByte() }
        val backend = newBackend { command, input, _ ->
            assertEquals(null, input)
            if ("dd if=" in command) {
                val wrapped = String(shellWindow(command, png), Charsets.UTF_8).replace("\n", "\r\n").toByteArray()
                result(wrapped)
            } else result(metadata(size = png.size.toLong()))
        }
        assertArrayEquals(png, backend.readBytes("/workspace/a", 0, png.size))
    }

    /** 真实 shell 走一遍这条命令：证明 `dd | base64` 本身在 sh 上能跑、且还原出来就是盘上那份。 */
    @Test
    fun realShellRoundTripsBinaryBytesThroughBase64() {
        assumePosixShell()
        assumePosixFileSystem()
        val source = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10) + ByteArray(5_000) { (it % 251 - 128).toByte() }
        File(temporaryFolder.root, "a.bin").writeBytes(source)
        val backend = ShellFileToolBackend("linux", ExecutionIdentity.USER, temporaryFolder.root.absolutePath, "/guest-home") { command, input, _ ->
            runShell(command, input)
        }
        assertArrayEquals(source, backend.readAllBytes("a.bin", UNLIMITED))
        assertArrayEquals(source.copyOfRange(4_000, source.size), backend.readBytes("a.bin", 4_000, 4_000))
    }

    @Test
    fun listKeepsNulDelimitedNamesAndUsesStablePagination() {
        val paths = listOf("/workspace/z", "/workspace/a\n'b", "/workspace/-first")
        var batch = 0
        val backend = newBackend { command, input, _ ->
            when {
                "find " in command -> result(paths.joinToString("\u0000", postfix = "\u0000"))
                command == "sh -s" -> {
                    val selected = if (batch++ == 0) paths.sorted().take(2) else listOf("/workspace/z")
                    selected.forEach { assertTrue(input!!.decodeToString().contains(shellQuote(it))) }
                    result(selected.joinToString("") { metadata() + '\u0000' })
                }
                "stat -c" in command && "if [ -L '/workspace' ]" in command -> result(metadata("directory"))
                else -> throw AssertionError("目录条目没有使用批量查询")
            }
        }
        val first = backend.list("/workspace", 0, 2)
        assertEquals(paths.sorted().take(2), first.entries.map { it.path })
        assertTrue(first.hasMore)
        assertEquals(2, first.nextOffset)
        val last = backend.list("/workspace", first.nextOffset, 2, first.revision)
        assertEquals(listOf("/workspace/z"), last.entries.map { it.path })
        assertFalse(last.hasMore)
        assertEquals(3, last.nextOffset)
    }

    @Test
    fun fullDirectoryPageUsesFourExecutionsAndStdinForLongPaths() {
        val root = "/" + List(6) { "directory".repeat(20) }.joinToString("/")
        val paths = List(200) { "$root/entry-${it.toString().padStart(3, '0')}\n'\$(printf literal)" }
        var calls = 0
        var batches = 0
        val backend = newBackend { command, input, _ ->
            calls++
            when {
                "find " in command -> result(paths.joinToString("\u0000", postfix = "\u0000"))
                command == "sh -s" -> {
                    batches++
                    assertTrue(input!!.size > 131_072)
                    val script = input.decodeToString()
                    paths.forEach { assertTrue(script.contains(shellQuote(it))) }
                    result(paths.joinToString("") { metadata() + '\u0000' })
                }
                else -> result(metadata("directory"))
            }
        }
        val page = backend.list(root, 0, 200)
        assertEquals(paths, page.entries.map { it.path })
        assertEquals(4, calls)
        assertEquals(1, batches)
        assertFalse(page.hasMore)
    }

    @Test
    fun batchedStatScriptKeepsNewlinesAndQuotesOutOfRecordFraming() {
        assumePosixShell()
        assumePosixFileSystem()
        val files = listOf("line\n'a", "\$(printf injected)", "-option").map { temporaryFolder.newFile(it) }
        val paths = files.map { it.absolutePath }.sorted()
        val backend = newBackend { command, input, _ ->
            when {
                "find " in command -> result(paths.joinToString("\u0000", postfix = "\u0000"))
                command == "sh -s" -> {
                    val stub = "stat() { printf '7\\n1:2:7:10:11:modified:changed\\n'; };\n"
                    runShell("sh -s", stub.toByteArray() + input!!)
                }
                else -> result(metadata("directory"))
            }
        }
        assertEquals(paths, backend.list(temporaryFolder.root.absolutePath, 0, 200).entries.map { it.path })
    }

    @Test
    fun batchRejectsMissingExtraAndUnterminatedMetadataRecords() {
        listOf(metadata(), metadata() + '\u0000', (metadata() + '\u0000').repeat(3)).forEach { batchOutput ->
            val backend = newBackend { command, _, _ ->
                when {
                    "find " in command -> result("/workspace/a\u0000/workspace/b\u0000")
                    command == "sh -s" -> result(batchOutput)
                    else -> result(metadata("directory"))
                }
            }
            assertFailure("FILE_METADATA_INVALID") { backend.list("/workspace", 0, 2) }
        }
    }

    @Test
    fun listDoesNotTreatTruncatedOrChangedEnumerationAsComplete() {
        listOf(result("/workspace/a"), result("/workspace/a\u0000", truncated = true)).forEach { listing ->
            val backend = newBackend { command, _, _ ->
                if ("find " in command) listing else result(metadata("directory"))
            }
            assertFailure(if (listing.outputTruncated) "FILE_OUTPUT_LIMIT" else "DIRECTORY_TOO_LARGE") {
                backend.list("/workspace", 0, 2)
            }
        }
        var stats = 0
        val changing = newBackend { command, _, _ ->
            if ("find " in command) result()
            else result(metadata("directory", version = (++stats).toString()))
        }
        assertFailure("STALE_CURSOR") { changing.list("/workspace", 0, 2) }
        var calls = 0
        val stale = newBackend { _, _, _ -> calls++; result(metadata("directory")) }
        assertFailure("STALE_CURSOR") { stale.list("/workspace", 0, 2, "old-revision") }
        assertEquals(1, calls)
    }

    @Test
    fun writesCheckHashBeforeRedirectionAndKeepReplacementOutOfScript() {
        assumePosixShell()
        assumePosixFileSystem()
        val file = temporaryFolder.newFile("-a'b\n\$(printf injected)").apply { writeText("original") }
        val expectedHash = "a".repeat(64)
        val replacement = "replacement\n\$(printf should_stay_literal)".toByteArray()
        var match = false
        var writeCommand = ""
        val backend = newBackend { command, input, _ ->
            if (input == null) result(metadata(size = file.length()))
            else {
                writeCommand = command
                assertArrayEquals(replacement, input)
                assertFalse(command.contains("should_stay_literal"))
                val actualHash = if (match) expectedHash else "b".repeat(64)
                val stub = "sha256sum() { cat >/dev/null; printf '%s  -\\n' '$actualHash'; }; "
                runShell(stub + command, input)
            }
        }
        assertFailure("FILE_CHANGED") { backend.write(file.absolutePath, replacement, false, expectedSha256 = expectedHash) }
        assertEquals("original", file.readText())
        assertTrue(writeCommand.indexOf("sha256sum") < writeCommand.indexOf("cat >"))
        match = true
        val written = backend.write(file.absolutePath, replacement, false, expectedSha256 = expectedHash)
        assertFalse(written.atomic)
        assertArrayEquals(replacement, file.readBytes())
        backend.write(file.absolutePath, replacement, true)
        assertArrayEquals(replacement + replacement, file.readBytes())
    }

    @Test
    fun staleRevisionAndInvalidHashNeverSubmitWrite() {
        var calls = 0
        val backend = newBackend { _, input, _ ->
            calls++
            assertEquals(null, input)
            result(metadata())
        }
        assertFailure("FILE_CHANGED") { backend.write("/workspace/a", byteArrayOf(1), false, expectedRevision = "stale") }
        assertEquals(1, calls)
        assertFailure("INVALID_ARGUMENT") { backend.write("/workspace/a", byteArrayOf(1), false, expectedSha256 = "invalid") }
        assertEquals(1, calls)
    }

    @Test
    fun cancellationAndAuthorizationChangesPropagateBeforeAndAfterExecution() {
        var cancellation: String? = "CANCELLED"
        var calls = 0
        val backend = ShellFileToolBackend("linux", ExecutionIdentity.USER, "/workspace", "/guest-home", ensureActive = {
            cancellation?.let { throw FileToolException(it, "操作不可继续") }
        }) { _, _, _ ->
            calls++
            cancellation = "ROOT_REQUIRED"
            result("secret")
        }
        assertFailure("CANCELLED") { backend.readBytes("/workspace/a", 0, 3) }
        assertEquals(0, calls)
        cancellation = null
        assertFailure("ROOT_REQUIRED") { backend.readBytes("/workspace/a", 0, 3) }
        assertEquals(1, calls)
        assertFailure("CANCELLED") {
            newBackend { _, _, _ -> result(exit = -3, truncated = true) }.readBytes("/workspace/a", 0, 3)
        }
        assertFailure("FILE_TIMEOUT") { newBackend { _, _, _ -> result(exit = -2) }.readBytes("/workspace/a", 0, 3) }
        assertFailure("FILE_INPUT_FAILED") {
            newBackend { _, _, _ -> result(exit = SHELL_STDIN_FAILED_EXIT_CODE) }
                .write("/workspace/a", byteArrayOf(1), false)
        }
        assertFailure("FILE_ACCESS_DENIED") { newBackend { _, _, _ -> result(exit = 43) }.stat("/workspace/a") }
        assertFailure("FILE_HASH_UNAVAILABLE") {
            newBackend { _, _, _ -> result(exit = 45) }.write("/workspace/a", byteArrayOf(1), false, expectedSha256 = "a".repeat(64))
        }
    }

    private fun newBackend(execute: (String, ByteArray?, Int) -> OneShotShellResult) =
        ShellFileToolBackend("linux", ExecutionIdentity.USER, "/workspace", "/guest-home", execute = execute)

    /** 照 dd 的窗口合同算出这条命令本来该吐出的字节；命令里带 `| base64` 就按 base64 吐。 */
    private fun shellWindow(command: String, source: ByteArray): ByteArray {
        // dd 没写 skip 就是从头读。
        val blockOffset = Regex("skip=([0-9]+)").find(command)?.groupValues?.get(1)?.toLong() ?: 0L
        val count = Regex("count=([0-9]+)").find(command)!!.groupValues[1].toInt()
        val start = (blockOffset * 4096).coerceAtMost(source.size.toLong()).toInt()
        val window = source.copyOfRange(start, (start + count * 4096L).coerceAtMost(source.size.toLong()).toInt())
        return if ("| base64" in command) Base64.getMimeEncoder().encodeToString(window).toByteArray() else window
    }

    /** adb 那一路的 stdout 是 String：字节按 UTF-8 解成字符串再转回字节，构不成序列的字节全变成 U+FFFD。 */
    private fun lossyChannel(raw: ByteArray): ByteArray = String(raw, Charsets.UTF_8).toByteArray(Charsets.UTF_8)

    private fun metadata(kind: String = "file", size: Long = 7, version: String = "1") =
        "$kind\n$size\n1:2:$size:10:11:modified$version:changed$version\n"

    private fun result(output: String = "", exit: Int = 0, truncated: Boolean = false) =
        OneShotShellResult(exit, output.toByteArray(), byteArrayOf(), outputTruncated = truncated)

    private fun result(output: ByteArray, exit: Int = 0, truncated: Boolean = false) =
        OneShotShellResult(exit, output, byteArrayOf(), outputTruncated = truncated)

    private fun assertFailure(code: String, block: () -> Unit) {
        try {
            block()
            throw AssertionError("Expected $code")
        } catch (failure: FileToolException) {
            assertEquals(code, failure.code)
        }
    }

    private fun runShell(command: String, input: ByteArray? = null): OneShotShellResult {
        // Run source from a file rather than passing a large quoted script through Windows CreateProcess -> MSYS argv.
        // This keeps the shell's tested path arguments unchanged while still feeding file payload via stdin.
        val scriptFile = temporaryFolder.newFile("shell-${System.nanoTime()}.sh").apply { writeText(command) }
        val inputFile = temporaryFolder.newFile().apply { writeBytes(input ?: byteArrayOf()) }
        val process = ProcessBuilder("sh", scriptFile.absolutePath)
            .directory(temporaryFolder.root)
            .redirectInput(inputFile)
            .start()
        val output = process.inputStream.readBytes()
        val error = process.errorStream.readBytes()
        assertTrue("测试 Shell 没有正常结束", process.waitFor(5, TimeUnit.SECONDS))
        return OneShotShellResult(process.exitValue(), output, error)
    }
}
