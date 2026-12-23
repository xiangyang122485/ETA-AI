package io.github.mangi.eta.agent.terminal.files

import java.io.File
import java.security.MessageDigest
import java.util.Base64
import io.github.mangi.eta.agent.terminal.OneShotShellResult
import io.github.mangi.eta.agent.terminal.SHELL_STDIN_FAILED_EXIT_CODE
import io.github.mangi.eta.agent.terminal.shellQuote
import io.github.mangi.eta.agent.terminal.ExecutionIdentity

/** 文件操作在所选命名空间内执行，Linux 的链接不能交给 Android 宿主解析。 */
internal class ShellFileToolBackend(
    override val environment: String,
    override val identity: ExecutionIdentity,
    private val cwd: String,
    private val home: String,
    private val ensureActive: () -> Unit = {},
    private val execute: (command: String, stdin: ByteArray?, maxOutputBytes: Int) -> OneShotShellResult,
) : FileToolBackend {
    override fun checkActive() = ensureActive()

    override val maxWriteBytes: Int get() = MAX_READ_BYTES

    override fun resolve(path: String): String {
        checkActive()
        if ('\u0000' in path || path.length > 4096) fail("INVALID_PATH", "文件路径无效或过长")
        val raw = path.ifEmpty { cwd }
        val absolute = when {
            raw == "~" -> home
            raw.startsWith("~/") -> "$home/${raw.removePrefix("~/")}"
            raw.startsWith('/') -> raw
            else -> "$cwd/$raw"
        }
        // 先让目标命名空间解析链接；提前折叠 link/.. 会改变内核实际访问的目录。
        val result = run("readlink -f -- ${shellQuote(absolute)}", maxOutputBytes = 8192, allowFailure = true)
        return if (result.exitCode == 0) {
            decode(result.output).removeSuffix("\n").takeIf { it.startsWith('/') }
                ?: fail("FILE_METADATA_INVALID", "系统返回的规范路径无效")
        } else absolute
    }

    override fun stat(path: String): FileToolStat {
        val result = run(statScript(shellQuote(path)), maxOutputBytes = MAX_STAT_BYTES)
        return parseStat(path, decode(result.output))
    }

    private fun statScript(quotedPath: String): String {
        val format = shellQuote("%s\n%d:%i:%s:%Y:%Z:%y:%z")
        return """
            if [ -L $quotedPath ]; then printf 'symlink\n'
            elif [ -f $quotedPath ]; then printf 'file\n'
            elif [ -d $quotedPath ]; then printf 'directory\n'
            elif [ -e $quotedPath ]; then printf 'other\n'
            else exit 41; fi
            LC_ALL=C stat -c $format -- $quotedPath
        """.trimIndent()
    }

    private fun parseStat(path: String, output: String): FileToolStat {
        val fields = output.split('\n', limit = 3)
        val kind = FileToolKind.entries.firstOrNull { it.wireName == fields.firstOrNull() }
            ?: fail("FILE_METADATA_INVALID", "无法识别系统返回的文件类型")
        val size = fields.getOrNull(1)?.toLongOrNull()
            ?: fail("FILE_METADATA_INVALID", "无法识别系统返回的文件大小")
        val metadata = fields.getOrNull(2)?.trimEnd('\n').orEmpty()
        val versionFields = metadata.split(':', limit = 6)
        if (size < 0 || versionFields.size != 6 ||
            versionFields.take(2).any { !it.matches(Regex("[0-9]+")) } ||
            versionFields[2].toLongOrNull() != size ||
            versionFields[3].toLongOrNull() == null || versionFields[4].toLongOrNull() == null ||
            versionFields[5].isBlank() || '?' in metadata || '%' in metadata || '\n' in metadata
        ) fail("FILE_METADATA_INVALID", "系统返回的文件版本信息无效")
        return FileToolStat(path, File(path).name.ifEmpty { "/" }, kind, size, digest(metadata.toByteArray()))
    }

    /**
     * 整份取回一次 dd 读完。
     *
     * 分多次读会把两次之间发生的改动拼成一份哪一版都不是的文件；写后校验要的正是"这条通道落地的这一份"。
     *
     * 字节一律经 base64 取回：一次性命令的 stdout 在 adb 那一路是当 UTF-8 **字符串**收回再转回字节的
     * （AdbSession.Result.stdout 是 String），凡是不成 UTF-8 序列的字节都在那一趟被换成 U+FFFD。
     * 文本读不受影响，二进制读拿到的是"长度对得上、内容却是另一份"的缓冲——嵌图会报
     * "这张图的字节头不是允许的格式"，写后回读校验会报内容不一致，两句都在讲通道而不是讲文件。
     */
    override fun readAllBytes(path: String, maxBytes: Int): ByteArray? {
        require(maxBytes > 0)
        val stat = runCatching { stat(path) }.getOrNull() ?: return null
        if (stat.kind != FileToolKind.FILE || stat.sizeBytes > maxBytes) return null
        val blocks = ((stat.sizeBytes + BLOCK_BYTES - 1) / BLOCK_BYTES).coerceAtLeast(1).toInt()
        return decodeBlockRun(path, 0, blocks, stat.sizeBytes.toInt())
    }

    override fun readBytes(path: String, offset: Long, limit: Int): ByteArray {
        if (offset < 0 || limit !in 1..MAX_READ_BYTES) fail("INVALID_ARGUMENT", "读取范围无效")
        if (offset > Long.MAX_VALUE - limit) fail("INVALID_ARGUMENT", "读取范围无效")
        val blockOffset = offset / BLOCK_BYTES
        val prefix = (offset % BLOCK_BYTES).toInt()
        val blocks = (prefix + limit + BLOCK_BYTES - 1) / BLOCK_BYTES
        return decodeBlockRun(path, blockOffset, blocks, null).let { window ->
            val from = prefix.coerceAtMost(window.size)
            window.copyOfRange(from, (from + limit).coerceAtMost(window.size))
        }
    }

    /**
     * 取一个 dd 块窗口并按 base64 还原成盘上那份字节。
     *
     * 用 MIME 解码器而不是标准解码器：base64 命令行会折行（本机 toybox 实测 76 字符一行），
     * 换行与回车不是文件内容的一部分。
     *
     * exactBytes 给整份读用来把尾部多余的零块削掉；分块读由窗口边界自己决定长度，
     * 读到多少就是多少（文件比请求短时要交出实际那份，不能补出没有的字节）。
     */
    private fun decodeBlockRun(path: String, blockOffset: Long, blocks: Int, exactBytes: Int?): ByteArray {
        val quoted = shellQuote(path)
        val windowBytes = blocks.toLong() * BLOCK_BYTES
        val result = run(
            "[ -f $quoted ] || exit 42; [ -r $quoted ] || exit 43; " +
                "dd if=$quoted bs=$BLOCK_BYTES skip=$blockOffset count=$blocks | base64",
            maxOutputBytes = base64Capacity(windowBytes),
        )
        val bytes = runCatching { Base64.getMimeDecoder().decode(result.output) }.getOrElse {
            // 传输截断由 outputTruncated 在上面报掉，走到这里只剩"送回来的不是 base64"这一种：
            // 静默当成读到一份别的字节，等于让调用方拿一份看不出问题的文件。
            fail("FILE_OUTPUT_INVALID", "文件字节没能完整送回，这条通道这次没给出可用的内容")
        }
        return if (exactBytes == null) bytes else bytes.copyOf(minOf(exactBytes, bytes.size))
    }

    /**
     * base64 每三字节出四字符，命令行输出还会折行。
     *
     * 折行宽度按几种常见实现里最窄的（48）算，宁可多留预算：少留会把一份正常文件误报成"结果超过预算"。
     * 本机 toybox 实测 76 字符一行，预算因此只多不少。
     */
    private fun base64Capacity(rawBytes: Long): Int {
        val encoded = ((rawBytes + 2) / 3) * 4 + rawBytes / BASE64_MIN_WRAP_CHARS + BASE64_ALLOWANCE
        return encoded.coerceAtMost(Integer.MAX_VALUE.toLong()).toInt()
    }

    override fun list(path: String, offset: Int, limit: Int, expectedRevision: String?): FileToolDirectoryPage {
        if (offset < 0 || limit !in 1..200) fail("INVALID_ARGUMENT", "目录分页范围无效")
        val before = stat(path)
        if (before.kind != FileToolKind.DIRECTORY) fail("NOT_DIRECTORY", "目标不是目录")
        if (expectedRevision != null && expectedRevision != before.revision) {
            fail("STALE_CURSOR", "目录已变化，请从第一页重新读取")
        }
        val quoted = shellQuote(path)
        val result = run(
            "[ -r $quoted ] && [ -x $quoted ] || exit 43; " +
                "find $quoted -mindepth 1 -maxdepth 1 -print0",
            maxOutputBytes = MAX_DIRECTORY_BYTES,
        )
        if (result.output.isNotEmpty() && result.output.last() != 0.toByte()) {
            fail("DIRECTORY_TOO_LARGE", "目录枚举超过预算，请缩小目录范围")
        }
        val names = decode(result.output).split('\u0000').filter(String::isNotEmpty)
        if (names.size > MAX_DIRECTORY_ENTRIES) fail("DIRECTORY_TOO_LARGE", "目录条目过多，请缩小范围")
        val sorted = names.sorted()
        val selected = statPage(sorted.drop(offset).take(limit))
        if (stat(path).revision != before.revision) fail("STALE_CURSOR", "目录读取期间已变化，请重新读取")
        val next = (offset.toLong() + selected.size).coerceAtMost(sorted.size.toLong()).toInt()
        return FileToolDirectoryPage(selected, next, next < sorted.size, before.revision)
    }

    /** 一页条目的元数据共用一次命名空间；路径经 stdin 传入，避免撑满 exec 参数。 */
    private fun statPage(paths: List<String>): List<FileToolStat> {
        if (paths.isEmpty()) return emptyList()
        val script = buildString {
            append("eta_file_stat() {\n")
            append(statScript("\"${'$'}1\""))
            append("\n}\n")
            paths.forEach { path ->
                append("eta_file_stat ").append(shellQuote(path)).append(" || exit ${'$'}?\n")
                append("printf '\\000'\n")
            }
        }
        val result = run(
            "sh -s",
            stdin = script.toByteArray(Charsets.UTF_8),
            maxOutputBytes = minOf(paths.size * MAX_STAT_BYTES, MAX_DIRECTORY_BYTES),
        )
        val records = decode(result.output).split('\u0000')
        if (records.size != paths.size + 1 || records.last().isNotEmpty()) {
            fail("FILE_METADATA_INVALID", "目录条目元数据不完整，请重新读取")
        }
        return paths.mapIndexed { index, path -> parseStat(path, records[index]) }
    }

    override fun write(
        path: String,
        bytes: ByteArray,
        append: Boolean,
        expectedRevision: String?,
        expectedSha256: String?,
        requireAbsent: Boolean,
    ): FileToolWriteResult {
        if (bytes.size > MAX_READ_BYTES) fail("FILE_TOO_LARGE", "单次写入内容超过限制")
        if (expectedSha256 != null && !expectedSha256.matches(Regex("[a-f0-9]{64}"))) {
            fail("INVALID_ARGUMENT", "内容版本格式无效")
        }
        val quoted = shellQuote(path)
        val parent = shellQuote(File(path).parent ?: "/")
        expectedRevision?.let {
            if (stat(path).revision != it) fail("FILE_CHANGED", "文件已变化，请重新读取后编辑")
        }
        val hashCheck = expectedSha256?.let {
            "eta_hash=${'$'}(sha256sum < $quoted) || exit 45; " +
                "[ \"${'$'}{eta_hash%% *}\" = ${shellQuote(it)} ] || exit 44; "
        }.orEmpty()
        val absentCheck = if (requireAbsent) "if [ -e $quoted ] || [ -L $quoted ]; then exit 46; fi; " else ""
        // 保留既有 inode 的属主、模式和 SELinux 标签；如实报告非原子写入。
        run(
            "mkdir -p -- $parent || exit 43; " +
                absentCheck +
                "if [ -e $quoted ] && [ ! -f $quoted ]; then exit 42; fi; " +
                hashCheck + "cat ${if (append) ">>" else ">"} $quoted",
            stdin = bytes,
            maxOutputBytes = 8192,
        )
        return FileToolWriteResult(stat(path), atomic = false)
    }

    private fun run(
        command: String,
        stdin: ByteArray? = null,
        maxOutputBytes: Int,
        allowFailure: Boolean = false,
    ): OneShotShellResult {
        checkActive()
        val result = execute(command, stdin, maxOutputBytes)
        checkActive()
        when (result.exitCode) {
            SHELL_STDIN_FAILED_EXIT_CODE -> fail("FILE_INPUT_FAILED", "文件写入内容未能完整传输，请重新读取并确认文件状态")
            -3 -> fail("CANCELLED", "文件操作已取消")
            -2 -> fail("FILE_TIMEOUT", "文件操作超时")
            -1 -> fail(
                "FILE_PROCESS_FAILED",
                // 没跑起来的真实原因在被执行方给的 stderr 里（例如 adb 身份已断开），丢掉就等于让模型猜。
                "无法启动文件操作" + result.stderr.toString(Charsets.UTF_8).trim()
                    .takeIf { it.isNotEmpty() }?.let { "：${it.take(200)}" }.orEmpty(),
            )
            41 -> fail("FILE_NOT_FOUND", "文件不存在或当前身份无法访问")
            42 -> fail("NOT_REGULAR_FILE", "目标不是普通文件")
            43 -> fail("FILE_ACCESS_DENIED", "当前身份没有文件访问权限")
            44 -> fail("FILE_CHANGED", "文件内容已变化，请重新读取后编辑")
            45 -> fail("FILE_HASH_UNAVAILABLE", "当前环境无法验证文件内容版本")
            46 -> fail("FILE_ALREADY_EXISTS", "目标已存在，本次未写入；要覆盖请明确 overwrite=true")
            0 -> Unit
            else -> if (!allowFailure || result.exitCode != 1) fail("FILE_COMMAND_FAILED", "文件操作失败（exit=${result.exitCode}）")
        }
        if (result.outputTruncated) fail("FILE_OUTPUT_LIMIT", "文件操作结果超过预算，请缩小范围")
        return result
    }

    private fun decode(bytes: ByteArray): String = try {
        bytes.decodeToString(throwOnInvalidSequence = true)
    } catch (_: CharacterCodingException) {
        fail("UNSUPPORTED_ENCODING", "文件名或元数据不是有效 UTF-8")
    }

    private fun digest(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it) }

    private fun fail(code: String, message: String): Nothing = throw FileToolException(code, message)

    private companion object {
        const val BLOCK_BYTES = 4096
        const val MAX_READ_BYTES = 512 * 1024
        const val MAX_DIRECTORY_BYTES = 1024 * 1024
        const val MAX_DIRECTORY_ENTRIES = 20_000
        const val MAX_STAT_BYTES = 8192
        const val BASE64_MIN_WRAP_CHARS = 48L
        const val BASE64_ALLOWANCE = 4096L
    }
}
