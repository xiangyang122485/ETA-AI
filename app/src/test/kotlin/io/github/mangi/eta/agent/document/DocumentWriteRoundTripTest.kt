package io.github.mangi.eta.agent.document

import android.app.Application
import android.graphics.pdf.PdfDocument
import io.github.mangi.eta.agent.terminal.ExecutionIdentity
import io.github.mangi.eta.agent.terminal.files.FileToolBackend
import io.github.mangi.eta.agent.terminal.files.FileToolException
import io.github.mangi.eta.agent.terminal.files.FileToolWriteResult
import io.github.mangi.eta.agent.terminal.files.LocalFileToolBackend
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 生成的文档落盘并回读解析这一整条工序的守卫。
 *
 * 走的是生产代码：[DocumentWritePlan] 定档、写手组字节、[DocumentLanding] 落盘与校验、[DocumentReadback] 解析。
 * 断言只认两件事——回执里的每一列是真量出来的，以及盘上那份文件用本家解析器读得回写进去的字。
 * 「写出去」与「盘上有」必须来自同一条通道的两个读数，所以覆盖、拒写与分块这几格都在调用前后各读一次。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class DocumentWriteRoundTripTest {
    @JvmField
    @Rule
    val folder = TemporaryFolder()

    @Test
    fun wordDocumentLandsAndReadsBackEveryBlockKind() {
        val args = JSONObject()
            .put("path", "/out/report.docx")
            .put("title", "季度小结")
            .put("subtitle", "第二版")
            .put(
                "blocks",
                JSONArray()
                    .put(JSONObject().put("type", "heading").put("level", 2).put("text", "结论"))
                    .put(JSONObject().put("type", "paragraph").put("text", "第一段\n第二行"))
                    .put(JSONObject().put("type", "bullets").put("items", JSONArray(listOf("甲", "乙"))))
                    .put(JSONObject().put("type", "numbered").put("items", JSONArray(listOf("第一步", "第二步"))))
                    .put(
                        JSONObject().put("type", "table")
                            .put("columns", JSONArray(listOf("项目", "金额")))
                            .put("rows", JSONArray().put(JSONArray(listOf("云服务", "1200"))))
                    )
                    .put(JSONObject().put("type", "quote").put("text", "引用一句"))
                    .put(JSONObject().put("type", "code").put("text", "fun main() {\n    println(1)\n}"))
                    .put(JSONObject().put("type", "page_break")),
            )
        val landed = land(args)
        assertEquals("docx", landed.getString("format"))
        assertEquals(1, landed.getInt("write_chunks"))
        assertEquals(landed.getInt("bytes").toLong(), landed.getLong("bytes_on_disk"))
        assertEquals(64, landed.getString("sha256").length)
        val verification = landed.getJSONObject("verification")
        assertEquals("digest_matched", verification.getString("readback"))
        assertTrue("回读的字节日本家解析器读不出正文，这份文件不可用：${verification.opt("parse_note")}", verification.getBoolean("parsed"))
        assertEquals("季度小结", verification.getString("first_block"))

        val document = OfficeDocumentReader.read(File(landed.getString("path")), DocumentFormat.Word)
        val texts = document.blocks.map { block -> block.text }
        assertTrue("标题没落进正文：$texts", texts.contains("结论"))
        assertTrue("段内换行没读回来：$texts", texts.contains("第一段\n第二行"))
        assertTrue("列表项没落进正文：$texts", texts.contains("甲") && texts.contains("第二步"))
        assertTrue("表格行没按列分隔：$texts", texts.contains("云服务 | 1200"))
        assertTrue("代码块换行没读回来：$texts", texts.any { it.contains("println(1)") })
        assertFalse("工作表这一列不该出现在 docx 回执里：$verification", verification.has("read_sheet_names"))
    }

    @Test
    fun spreadsheetLandsWithSheetNamesAndPaddedRows() {
        val args = JSONObject()
            .put("path", "/out/ledger")
            .put("format", "xlsx")
            .put(
                "sheets",
                JSONArray()
                    .put(
                        JSONObject().put("name", "收入")
                            .put("columns", JSONArray(listOf("月份", "金额", "备注")))
                            .put(
                                "rows",
                                JSONArray()
                                    .put(JSONArray(listOf("1月", "100", "已到账")))
                                    .put(JSONArray(listOf("2月", "200")))
                            )
                    )
                    .put(JSONObject().put("name", "空表")),
            )
        val landed = land(args)
        assertEquals("xlsx", landed.getString("format"))
        // 路径没给扩展名时按容器补全，回执里的路径必须是补全后的那一份。
        assertTrue("路径没按容器补全扩展名：${landed.getString("path")}", landed.getString("path").endsWith(".xlsx"))
        val verification = landed.getJSONObject("verification")
        assertEquals("digest_matched", verification.getString("readback"))
        assertTrue(verification.getBoolean("parsed"))
        assertEquals(listOf("收入", "空表"), verification.getJSONArray("read_sheet_names").stringValues())
        assertEquals(listOf("空表"), verification.getJSONArray("read_empty_sheets").stringValues())

        val document = OfficeDocumentReader.read(File(landed.getString("path")), DocumentFormat.Spreadsheet)
        val texts = document.blocks.map { block -> block.text }
        // 读手把每格自己的坐标写进正文，所以行形状是 `A1=… | B1=…`：
        // 少列字母或整列左移一个（第一格标成 A1）在这一条上就直接红。
        assertTrue("表头三列的坐标错位：$texts", texts.contains("A1=月份 | B1=金额 | C1=备注"))
        assertTrue("短的那行不该把已有格子往前挪：$texts", texts.contains("A3=2月 | B3=200"))
    }

    @Test
    fun presentationLandsOneCoverPlusEverySlide() {
        val args = JSONObject()
            .put("path", "/out/deck.pptx")
            .put("title", "发布说明")
            .put(
                "slides",
                JSONArray()
                    .put(
                        JSONObject().put("title", "第一项")
                            .put("subtitle", "副标题")
                            .put("bullets", JSONArray(listOf("要点甲", "要点乙")))
                            .put("notes", "讲这页时先说背景")
                    )
                    .put(JSONObject().put("bullets", JSONArray(listOf("只有要点的那页", "第二条")))),
            )
        val landed = land(args)
        assertEquals("pptx", landed.getString("format"))
        val verification = landed.getJSONObject("verification")
        assertEquals("digest_matched", verification.getString("readback"))
        assertTrue(verification.getBoolean("parsed"))
        // 封面页由写手补出，页数是 slides 加一页。
        assertEquals(3, verification.getInt("read_slide_count"))

        val document = OfficeDocumentReader.read(File(landed.getString("path")), DocumentFormat.Presentation)
        val texts = document.blocks.map { block -> block.text }
        assertTrue("页标题没读回来：$texts", texts.contains("第一项"))
        assertTrue("只给 bullets 的那页首条应成为标题：$texts", texts.contains("只有要点的那页"))
        assertTrue("要点没读回来：$texts", texts.contains("要点乙"))
    }

    @Test
    fun existingPathIsRefusedAndTheFirstFileStaysUntouched() {
        val first = land(JSONObject().put("path", "/out/keep.docx").put("blocks", JSONArray().put(JSONObject().put("type", "paragraph").put("text", "第一版"))))
        val backend = backend(null)
        val target = backend.resolve(first.getString("path"))
        val sizeBefore = backend.stat(target).sizeBytes
        val bytesBefore = backend.readAllBytes(target, DocumentLanding.MAX_VERIFY_READ_BYTES)
        assertNotNull("回读通道没取到基线字节，这一格无法证明文件没被改动", bytesBefore)

        val failure = runCatching {
            land(JSONObject().put("path", "/out/keep.docx").put("blocks", JSONArray().put(JSONObject().put("type", "paragraph").put("text", "第二版"))))
        }.exceptionOrNull()
        assertTrue("拒绝覆盖应抛 FileToolException，实际是 $failure", failure is FileToolException)
        assertEquals("FILE_ALREADY_EXISTS", (failure as FileToolException).code)
        assertTrue(failure.message!!.contains("未写入"))

        // 同一把尺子再量一次：大小与字节都必须与调用前一致。
        assertEquals(sizeBefore, backend.stat(target).sizeBytes)
        assertTrue(bytesBefore!!.contentEquals(backend.readAllBytes(target, DocumentLanding.MAX_VERIFY_READ_BYTES)))
    }

    @Test
    fun overwriteReplacesTheFileOnTheSameChannel() {
        val first = land(JSONObject().put("path", "/out/swap.docx").put("blocks", JSONArray().put(JSONObject().put("type", "paragraph").put("text", "第一版"))))
        val backend = backend(null)
        val target = backend.resolve(first.getString("path"))
        val before = backend.readAllBytes(target, DocumentLanding.MAX_VERIFY_READ_BYTES)!!

        val second = land(
            JSONObject().put("path", "/out/swap.docx").put("overwrite", true)
                .put("blocks", JSONArray().put(JSONObject().put("type", "paragraph").put("text", "第二版，换了内容"))),
        )
        val after = backend.readAllBytes(target, DocumentLanding.MAX_VERIFY_READ_BYTES)!!
        assertFalse("覆盖后盘上还是原来那份字节", before.contentEquals(after))
        assertEquals(second.getInt("bytes"), after.size)
        assertEquals(second.getString("sha256"), shaOf(after))
        assertEquals("digest_matched", second.getJSONObject("verification").getString("readback"))
        assertTrue(
            "覆盖写没有把新正文读回来：${second.getJSONObject("verification")}",
            OfficeDocumentReader.read(File(second.getString("path")), DocumentFormat.Word).blocks.any { block -> block.text.contains("第二版") },
        )
    }

    @Test
    fun smallBackendChunksTheWriteAndStillVerifies() {
        val landed = land(
            JSONObject().put("path", "/out/chunked.xlsx")
                .put(
                    "sheets",
                    JSONArray().put(
                        JSONObject().put("name", "长表")
                            .put("columns", JSONArray(listOf("序号", "说明")))
                            .put("rows", JSONArray((1..120).map { index -> JSONArray(listOf(index.toString(), "第 $index 行说明文字")) }))
                    ),
                ),
            maxWriteBytes = 256,
        )
        assertTrue("分块没有跑起来：write_chunks=${landed.optInt("write_chunks")}", landed.getInt("write_chunks") > 1)
        assertFalse("分块落盘被说成原子替换：$landed", landed.getBoolean("atomic"))
        val verification = landed.getJSONObject("verification")
        assertEquals("digest_matched", verification.getString("readback"))
        assertEquals(landed.getInt("bytes"), verification.getInt("readback_bytes"))
        assertTrue(verification.getBoolean("parsed"))
        assertEquals(listOf("长表"), verification.getJSONArray("read_sheet_names").stringValues())
    }

    @Test
    fun pdfDocumentLandsAndPageCountReadsBack() {
        assumeTrue(
            "离机环境没有 PDF 引擎：PdfDocument 建文档拿到的原生句柄是 0，第一次 startPage 必报 " +
                "\"document is closed!\"（栈停在 PdfWriter.kt:303）。这一格只在真机算数，" +
                "判据＝回执 verification.read_page_count 有数且与排出的页数同档，见 HANDOFF §一百七十八第六节 1。",
            hasPdfEngine(),
        )
        val blocks = JSONArray()
        repeat(24) { index ->
            blocks.put(JSONObject().put("type", "paragraph").put("text", "第 ${index + 1} 段：这一段用来把正文推到第二页，验证页数这一列是真数出来的而不是猜的。"))
        }
        val landed = land(
            JSONObject().put("path", "/out/paper.pdf")
                .put("title", "打印稿")
                .put("blocks", blocks)
                .put("page", JSONObject().put("size", "a4").put("margin_mm", 18).put("landscape", false)),
        )
        assertEquals("pdf", landed.getString("format"))
        val verification = landed.getJSONObject("verification")
        assertEquals("digest_matched", verification.getString("readback"))
        assertTrue("回读的 PDF 页码数不出来：$verification", verification.getBoolean("parsed"))
        assertTrue(
            "页数这一列必须与本次排出来的页数同档：${verification.opt("read_page_count")}",
            verification.getInt("read_page_count") >= 2,
        )
    }

    /**
     * 离机能不能真的出 PDF：构造之后原生句柄为 0，就是这条通道没有引擎（不是写手提前关了文档——
     * `close()` 只在 compose 的 finally 一处）。真机上句柄非 0，本格随即按正文断言跑。
     */
    private fun hasPdfEngine(): Boolean = runCatching {
        val document = PdfDocument()
        try {
            val handle = PdfDocument::class.java.getDeclaredField("mDocumentId")
                .apply { isAccessible = true }
                .getLong(document)
            handle != 0L
        } finally {
            runCatching { document.close() }
        }
    }.getOrDefault(false)

    private fun land(args: JSONObject, maxWriteBytes: Int? = null): JSONObject {
        val spec = DocumentWritePlan.parse(args)
        val bytes = when (spec.format) {
            DocumentWriteFormat.Docx -> DocxWriter.write(spec).bytes
            DocumentWriteFormat.Xlsx -> XlsxWriter.write(spec).bytes
            DocumentWriteFormat.Pptx -> PptxWriter.write(spec).bytes
            DocumentWriteFormat.Pdf -> PdfWriter.compose(spec).bytes
        }
        return DocumentLanding.land(backend(maxWriteBytes), spec, bytes, DocumentReadback::apply)
    }

    private fun backend(maxWriteBytes: Int?): FileToolBackend {
        val local = LocalFileToolBackend(workspace = folder.root, home = folder.root, environment = "android", identity = ExecutionIdentity.USER)
        return if (maxWriteBytes == null) local else SmallWriteWindow(local, maxWriteBytes)
    }

    private fun shaOf(bytes: ByteArray): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun JSONArray.stringValues(): List<String> = (0 until length()).map(::getString)

    /** 一次只让交这么些字节：分块这条路要在离机也能被真的走一遍。 */
    private class SmallWriteWindow(
        private val delegate: FileToolBackend,
        override val maxWriteBytes: Int,
    ) : FileToolBackend {
        override val environment: String get() = delegate.environment
        override val identity: ExecutionIdentity get() = delegate.identity
        override fun resolve(path: String): String = delegate.resolve(path)
        override fun stat(path: String) = delegate.stat(path)
        override fun readBytes(path: String, offset: Long, limit: Int): ByteArray = delegate.readBytes(path, offset, limit)
        override fun readAllBytes(path: String, maxBytes: Int): ByteArray? = delegate.readAllBytes(path, maxBytes)
        override fun list(path: String, offset: Int, limit: Int, expectedRevision: String?) = delegate.list(path, offset, limit, expectedRevision)

        override fun write(
            path: String,
            bytes: ByteArray,
            append: Boolean,
            expectedRevision: String?,
            expectedSha256: String?,
            requireAbsent: Boolean,
        ): FileToolWriteResult = delegate.write(path, bytes, append, expectedRevision, expectedSha256, requireAbsent)
    }
}
