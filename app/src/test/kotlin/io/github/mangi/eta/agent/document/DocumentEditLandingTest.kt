package io.github.mangi.eta.agent.document

import android.app.Application
import io.github.mangi.eta.agent.terminal.ExecutionIdentity
import io.github.mangi.eta.agent.terminal.files.FileToolBackend
import io.github.mangi.eta.agent.terminal.files.FileToolDirectoryPage
import io.github.mangi.eta.agent.terminal.files.FileToolException
import io.github.mangi.eta.agent.terminal.files.FileToolStat
import io.github.mangi.eta.agent.terminal.files.FileToolWriteResult
import io.github.mangi.eta.agent.terminal.files.LocalFileToolBackend
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 就地改文档的落盘工序：真实文件 + [LocalFileToolBackend] + [DocumentEditLanding]，一条都不 mock 磁盘。
 *
 * 这一层守的是三种「把用户自己的文档弄坏」的后果，所以断言全部落在盘上那份字节，不落在这条路的说法上：
 *
 * - 改到一半失败：原文要按读回的字节整份回去，回不去就要在回执里明说这份文件现在不完整。
 * - 读完之后别人又改了：第一块就拒，盘上留下的必须是那个人的字节，不是我们的。
 * - 读不回来：校验要写成「没做」，不能因为字节数对得上就报成已校验。
 *
 * 落盘后用平台解析器回读，所以整类跑在 Robolectric 上，与 [DocumentEditPlanTest] 同一档配置。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class DocumentEditLandingTest {
    @JvmField
    @Rule
    val folder = TemporaryFolder()

    /** 分块覆盖 + 整份回读 + 回执逐栏：小块也拼得出正确字节，靠的是回读 sha256 与改写结果一致。 */
    @Test
    fun anEditInPlaceRewritesTheSamePathAndReportsWhatItChanged() {
        val document = wordFile("季度小结", "第一段正文", "第二段正文")
        val original = document.readBytes()
        val backend = ScriptedBackend(LocalFileToolBackend(folder.root), chunkBytes = 512)

        val receipt = DocumentEditLanding.apply(backend, editSpec(document, "第一段正文", "第一段改后的文字"))

        assertEquals("word", receipt.getString("format"))
        assertEquals("document_edit", receipt.getString("result_shape"))
        assertEquals(document.canonicalPath, receipt.getString("path"))
        assertEquals(listOf(1), receipt.getJSONArray("hits").toList())
        assertEquals(listOf("word/document.xml"), receipt.getJSONArray("parts_changed").toList())
        assertEquals(original.size.toLong(), receipt.getLong("bytes_before"))
        assertEquals(document.length(), receipt.getLong("bytes_after"))
        assertEquals(512, receipt.getInt("chunk_limit_bytes"))
        assertTrue("没有分块就说明这条没走到：${backend.writes}", backend.writes > 2)
        assertEquals("digest_matched", receipt.getJSONObject("verification").getString("readback"))
        assertTrue(receipt.getJSONObject("verification").getBoolean("parsed"))
        // 落盘成功与"内容没被别人动过"只有字节这一把尺子；回执说的话必须跟盘上一致。
        val texts = OfficeDocumentReader.read(document, DocumentFormat.Word).blocks.map { block -> block.text }
        assertTrue("改后的正文读不回来：$texts", texts.contains("第一段改后的文字"))
        assertTrue("没让改的那一段被顺带动到：$texts", texts.contains("第二段正文"))
        assertFalse("旧文字还留在正文里：$texts", texts.any { it.contains("第一段正文") })
        assertFalse("首尾没空格却报了补属性", receipt.has("space_attributes_added"))
        assertTrue("说明没写「内容不变」：$receipt", receipt.getString("structure_note").contains("内容不变"))
    }

    /** dry_run 一块都不能交出去：它只报数，因此也就没有回读可校验。 */
    @Test
    fun aDryRunHandsOverNoBytesAndSaysThereWasNothingToReadBack() {
        val document = wordFile("标题", "第一段正文")
        val original = document.readBytes()
        val backend = ScriptedBackend(LocalFileToolBackend(folder.root))

        val receipt = DocumentEditLanding.apply(backend, editSpec(document, "第一段正文", "改写", dryRun = true))

        assertEquals(0, backend.writes)
        assertArrayEquals("dry_run 改了盘上那份", original, document.readBytes())
        assertTrue(receipt.getBoolean("dry_run"))
        assertEquals(listOf(1), receipt.getJSONArray("hits").toList())
        assertEquals("skipped_dry_run", receipt.getJSONObject("verification").getString("readback"))
    }

    /** 读完之后第三方改了这份文件：第一块带 CAS，拦住之后盘上留下的还是那个人的字节。 */
    @Test
    fun aConcurrentChangeIsRefusedBeforeTheFirstChunk() {
        val document = wordFile("标题", "第一段正文")
        val backend = ScriptedBackend(LocalFileToolBackend(folder.root))
        backend.onFirstWrite = { document.writeText("别人在这期间改过这份文件，内容比原来长。") }

        val refusal = refuseTool { DocumentEditLanding.apply(backend, editSpec(document, "第一段正文", "改写")) }

        assertEquals("FILE_CHANGED", refusal.code)
        assertTrue("没说清一个字节都没交：${refusal.message}", refusal.message.orEmpty().contains("没有向"))
        assertFalse("CAS 拦不住，把别人的改动覆盖了", document.readBytes().decodeToString().contains("第一段正文"))
    }

    /** 交到一半被拒：原文按读回的字节整份写回，盘上那份要跟改之前逐字节相同。 */
    @Test
    fun aWriteThatFailsHalfwayPutsTheOriginalBytesBack() {
        val document = wordFile("标题", "第一段正文", "第二段正文", "第三段是一段更长一些的文字，用来把成品推到好几块。")
        val original = document.readBytes()
        val backend = ScriptedBackend(LocalFileToolBackend(folder.root), chunkBytes = 256)
        backend.failingWrites = setOf(3)

        val refusal = refuseTool { DocumentEditLanding.apply(backend, editSpec(document, "第一段正文", "改写后的第一段")) }

        assertTrue("没把原文写回去：${refusal.message}", refusal.message.orEmpty().contains("原文已按读回的字节整份写回"))
        assertArrayEquals("还原后的字节与原文不一致", original, document.readBytes())
    }

    /** 还原也失败时要如实说不完整：这一步之后这份文件是哪一版，只有调用方能判断。 */
    @Test
    fun aFailedRestoreSaysTheFileIsNowIncomplete() {
        val document = wordFile("标题", "第一段正文", "第二段正文", "第三段是一段更长一些的文字，用来把成品推到好几块。")
        val backend = ScriptedBackend(LocalFileToolBackend(folder.root), chunkBytes = 256)
        backend.failingWrites = setOf(3, 4)

        val refusal = refuseTool { DocumentEditLanding.apply(backend, editSpec(document, "第一段正文", "改写后的第一段")) }

        val message = refusal.message.orEmpty()
        assertTrue("还原失败却说写回了：$message", message.contains("原文没能写回"))
        assertTrue("没说这份不完整：$message", message.contains("当前不完整"))
        assertEquals("半截成品没落下块数：${document.length()}", 512L, document.length())
    }

    /** 就地修改不创建新文件：目标不存在时单列一码，并把它指回生成新文档的那条，别换着写法反复重试。 */
    @Test
    fun aMissingTargetIsRefusedWithItsOwnCodeAndPointedAtTheWriter() {
        val missing = File(folder.root, "没有这一份.docx")
        val backend = ScriptedBackend(LocalFileToolBackend(folder.root))

        val refusal = refuseTool { DocumentEditLanding.apply(backend, editSpec(missing, "第一段正文", "改写")) }

        assertEquals("EDIT_FILE_NOT_FOUND", refusal.code)
        assertTrue("没指回 write_document：${refusal.message}", refusal.message.orEmpty().contains("write_document"))
        assertFalse("拒绝却把文件创建出来了", missing.exists())
        assertEquals(0, backend.writes)
    }

    /** 目录、符号链接这类目标不进这条路：分块追加会把目录名当成文件来覆盖。 */
    @Test
    fun aDirectoryIsRefusedAsNotARegularFile() {
        val directory = folder.newFolder("里面")
        val backend = ScriptedBackend(LocalFileToolBackend(folder.root))

        val refusal = refuseTool { DocumentEditLanding.apply(backend, editSpec(directory, "第一段正文", "改写")) }

        assertEquals("EDIT_NOT_REGULAR_FILE", refusal.code)
        assertEquals(0, backend.writes)
    }

    /** 整份取不回来就拒绝，不做分段拼接：拼出来的字节两版都不是，改它等于换掉没让改的部分。 */
    @Test
    fun aFileTheChannelCannotFetchWholeIsRefusedInsteadOfStitchedTogether() {
        val document = wordFile("标题", "第一段正文")
        val original = document.readBytes()
        val backend = ScriptedBackend(LocalFileToolBackend(folder.root))
        backend.unreadableRead = 1

        val refusal = refuseSpec { DocumentEditLanding.apply(backend, editSpec(document, "第一段正文", "改写")) }

        assertEquals("EDIT_SOURCE_UNREADABLE", refusal.code)
        assertTrue("没说这条不拼接：${refusal.message}", refusal.message.orEmpty().contains("不做分段拼接"))
        assertArrayEquals("拒绝之前就把文件动了", original, document.readBytes())
        assertEquals(0, backend.writes)
    }

    /** 超过输入上限的这份不读：读了也只是把内存换掉，直接按大小拒。 */
    @Test
    fun aFileOverTheInputBudgetIsRefusedWithoutReadingIt() {
        val document = File(folder.root, "很大.docx")
        RandomAccessFile(document, "rw").use { it.setLength(DocumentEditPlan.MAX_INPUT_BYTES + 1) }
        val backend = ScriptedBackend(LocalFileToolBackend(folder.root))

        val refusal = refuseSpec { DocumentEditLanding.apply(backend, editSpec(document, "第一段正文", "改写")) }

        assertEquals("EDIT_INPUT_TOO_LARGE", refusal.code)
        assertEquals("没读就拒绝，一次整份取回都不该发生", 0, backend.reads)
    }

    /** 落盘之后读不回来：字节数核对过，但正文与摘要都没校验，这一条要写成"没做"。 */
    @Test
    fun anUndeliveredReadbackIsReportedAsNotVerified() {
        val document = wordFile("标题", "第一段正文")
        val backend = ScriptedBackend(LocalFileToolBackend(folder.root))
        backend.unreadableRead = 2

        val receipt = DocumentEditLanding.apply(backend, editSpec(document, "第一段正文", "改写后的第一段"))

        val verification = receipt.getJSONObject("verification")
        assertEquals("skipped", verification.getString("readback"))
        assertFalse("读不回来却报了解析成功", verification.optBoolean("parsed"))
        assertTrue("没说明哪些校验没做：$verification", verification.getString("readback_note").contains("没能把成品整份读回"))
        val texts = OfficeDocumentReader.read(document, DocumentFormat.Word).blocks.map { block -> block.text }
        assertTrue("这条虽然读不回来但确实改了盘上那份：$texts", texts.contains("改写后的第一段"))
    }

    /** 回读字节与改写结果不一致：不能用"落盘大小对得上"顶替"内容就是这份"。 */
    @Test
    fun aTamperedReadbackIsReportedAsMismatch() {
        val document = wordFile("标题", "第一段正文")
        val backend = ScriptedBackend(LocalFileToolBackend(folder.root))
        backend.tamperedRead = 2

        val receipt = DocumentEditLanding.apply(backend, editSpec(document, "第一段正文", "改写后的第一段"))

        val verification = receipt.getJSONObject("verification")
        assertEquals("mismatch", verification.getString("readback"))
        assertFalse("字节不一致还报已校验", verification.optBoolean("parsed"))
    }

    /** 写完这段时间里文件又长大了：尺寸对不上就不算落成本次的成品。 */
    @Test
    fun aFileThatGrewBehindOurBackIsNotReportedAsTheProducedSize() {
        val document = wordFile("标题", "第一段正文")
        val backend = ScriptedBackend(LocalFileToolBackend(folder.root))
        backend.appendGarbageAfterWrite = true

        val refusal = refuseTool { DocumentEditLanding.apply(backend, editSpec(document, "第一段正文", "改写后的第一段")) }

        assertEquals("EDIT_SIZE_MISMATCH", refusal.code)
        assertTrue("没让调用方先核对：${refusal.message}", refusal.message.orEmpty().contains("read_document"))
    }

    /** 非包容器在打开包之前就拒绝：PDF 与旧版二进制没有可替换的正文条目。 */
    @Test
    fun aFileThatIsNotAPackageIsRefusedBeforeThePackageIsOpened() {
        val document = File(folder.root, "说明.pdf").apply { writeText("%PDF-1.7 这不是压缩包".toByteArray()) }
        val original = document.readBytes()
        val backend = ScriptedBackend(LocalFileToolBackend(folder.root))

        val refusal = refuseSpec { DocumentEditLanding.apply(backend, editSpec(document, "第一段正文", "改写")) }

        assertEquals("EDIT_FORMAT_NOT_EDITABLE", refusal.code)
        assertTrue("没念出读出的类型：${refusal.message}", refusal.message.orEmpty().contains("pdf"))
        assertArrayEquals("拒绝之前就把文件动了", original, document.readBytes())
    }

    /** 旧版二进制 Office 文件同样不进这条路——它的正文不是条目。 */
    @Test
    fun aLegacyOfficeFileIsRefusedToo() {
        val document = File(folder.root, "旧版.doc").apply {
            val oleHeader = intArrayOf(0xD0, 0xCF, 0x11, 0xE0, 0xA1, 0xB1, 0x1B, 0xE1)
                .map { digit -> (digit and 0xFF).toByte() }
                .toByteArray()
            writeText(oleHeader + ByteArray(64))
        }
        val backend = ScriptedBackend(LocalFileToolBackend(folder.root))

        val refusal = refuseSpec { DocumentEditLanding.apply(backend, editSpec(document, "第一段正文", "改写")) }

        assertEquals("EDIT_FORMAT_NOT_EDITABLE", refusal.code)
        assertEquals(0, backend.writes)
    }

    /**
     * 按脚本改变行为的后端包装：只用来造出"读不到""写到一半被拒""回读被人动过"这些时机，
     * 真正的读写全部交给同一个 [LocalFileToolBackend]，盘上那份始终是真实字节。
     */
    private class ScriptedBackend(
        private val delegate: FileToolBackend,
        val chunkBytes: Int = delegate.maxWriteBytes,
    ) : FileToolBackend {
        var writes = 0
        var reads = 0
        override val environment: String get() = delegate.environment
        override val identity: ExecutionIdentity get() = delegate.identity
        override val maxWriteBytes: Int get() = chunkBytes

        /** 第一次 write 之前执行：模拟读完之后第三方又改了这份文件。 */
        var onFirstWrite: (() -> Unit)? = null

        /** 这些次序的 write 直接抛出，不落到委托后端。 */
        var failingWrites: Set<Int> = emptySet()

        /** 第几次整份回读返回 null（落盘之后读不回来）。 */
        var unreadableRead = 0

        /** 第几次整份回读返回被改过一位的字节。 */
        var tamperedRead = 0

        /** 每次写成功之后往这份文件追加几字节：模拟另一个写入者在我们的分块之间动手。 */
        var appendGarbageAfterWrite = false

        override fun checkActive() = delegate.checkActive()

        override fun resolve(path: String): String = delegate.resolve(path)

        override fun stat(path: String): FileToolStat = delegate.stat(path)

        override fun readBytes(path: String, offset: Long, limit: Int): ByteArray =
            delegate.readBytes(path, offset, limit)

        override fun list(path: String, offset: Int, limit: Int, expectedRevision: String?): FileToolDirectoryPage =
            delegate.list(path, offset, limit, expectedRevision)

        override fun readAllBytes(path: String, maxBytes: Int): ByteArray? {
            reads++
            if (reads == unreadableRead) return null
            val bytes = delegate.readAllBytes(path, maxBytes) ?: return null
            if (reads != tamperedRead) return bytes
            return bytes.copyOf().also { flipped -> flipped[0] = (flipped[0].toInt() xor 0xFF).toByte() }
        }

        override fun write(
            path: String,
            bytes: ByteArray,
            append: Boolean,
            expectedRevision: String?,
            expectedSha256: String?,
            requireAbsent: Boolean,
        ): FileToolWriteResult {
            writes++
            if (writes == 1) onFirstWrite?.invoke()
            if (writes in failingWrites) throw FileToolException("WRITE_DENIED", "包装后端按脚本拒绝第 $writes 次写入")
            val result = delegate.write(path, bytes, append, expectedRevision, expectedSha256, requireAbsent)
            if (appendGarbageAfterWrite) FileOutputStream(File(path), true).use { it.write("!!!".toByteArray()) }
            return result
        }
    }

    private fun refuseSpec(block: () -> Unit): DocumentSpecException {
        val result = runCatching(block)
        if (result.isSuccess) throw AssertionError("这一条本应被拒绝，但它成功了：${result.getOrNull()}")
        return result.exceptionOrNull() as? DocumentSpecException
            ?: throw AssertionError("拒绝的原因不是本层的错误码：${result.exceptionOrNull()}")
    }

    private fun refuseTool(block: () -> Unit): FileToolException {
        val result = runCatching(block)
        if (result.isSuccess) throw AssertionError("这一条本应被拒绝，但它成功了：${result.getOrNull()}")
        return result.exceptionOrNull() as? FileToolException
            ?: throw AssertionError("拒绝的原因不是文件通道的错误码：${result.exceptionOrNull()}")
    }

    private fun editSpec(
        file: File,
        oldText: String,
        newText: String,
        all: Boolean = false,
        dryRun: Boolean = false,
    ): DocumentEditSpec = DocumentEditPlan.parse(
        JSONObject()
            .put("path", file.canonicalPath)
            .put("dry_run", dryRun)
            .put(
                "edits",
                JSONArray().put(
                    JSONObject().put("old_text", oldText).put("new_text", newText).put("all", all),
                ),
            ),
    )

    private fun wordFile(title: String, vararg paragraphs: String): File {
        val blocks = JSONArray()
        paragraphs.forEach { text -> blocks.put(JSONObject().put("type", "paragraph").put("text", text)) }
        val bytes = DocxWriter.write(
            DocumentWritePlan.parse(JSONObject().put("path", "/d/word.docx").put("title", title).put("blocks", blocks)),
        ).bytes
        return File(folder.root, "doc-${System.nanoTime()}.docx").also { file ->
            FileOutputStream(file).use { output -> output.write(bytes) }
        }
    }

    private fun File.writeText(bytes: ByteArray): Unit = FileOutputStream(this).use { it.write(bytes) }

    private fun JSONArray.toList(): List<Any> = (0 until length()).map { get(it) }
}
