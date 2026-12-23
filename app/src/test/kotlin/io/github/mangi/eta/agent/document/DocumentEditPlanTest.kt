package io.github.mangi.eta.agent.document

import android.app.Application
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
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
 * 就地改文档这条工序的守卫，走的是生产代码：[DocumentWritePlan] 定档 → 三个写手组出真实字节 →
 * 这里加一条图片条目 → [DocumentEditPlan] 数命中并整份重写 → [OfficeDocumentReader] 把改后的包再读一遍。
 *
 * 断言钉的是这一族真正会出事的两头：一头是「改文字时把没让改的内容换掉了」，所以条目的名字与次序、
 * 图片条目的内容、表格靠下标取值的格子都要逐条核对；另一头是「没改成却讲成改好了」，所以命中数、
 * 改动过的条目名与拒绝时的原因都要读得出来，且拒绝的原因里必须写明文件没被改动。
 *
 * 回读那一步要用平台解析器，所以整类跑在 Robolectric 上，与 [OfficeDocumentReaderTest] 同一档配置。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class DocumentEditPlanTest {
    @JvmField
    @Rule
    val folder = TemporaryFolder()

    @Test
    fun anEditChangesOnlyTheMatchedTextPartAndCarriesEveryOtherEntryThrough() {
        val edited = edit(
            withImageEntry(wordBytes("季度小结", "第一段正文", "第二段正文")),
            DocumentFormat.Word,
            editSpec("第一段正文", "第一段改后的文字"),
        )

        assertEquals(listOf(1), edited.outcome.hits)
        assertEquals(listOf("word/document.xml"), edited.outcome.partsChanged)
        val before = entries(edited.source)
        val after = entries(edited.file)
        assertEquals("条目次序或名字被改动了", before.names, after.names)
        before.content.forEach { (name, bytes) ->
            if (name == "word/document.xml") return@forEach
            assertArrayEquals("条目 $name 的内容被改动", bytes, after.content.getValue(name))
        }
        assertTrue("图片条目没带过：${after.names}", after.content.containsKey("word/media/logo.png"))

        val texts = OfficeDocumentReader.read(edited.file, DocumentFormat.Word).blocks.map { block -> block.text }
        assertTrue("改后的正文读不回来：$texts", texts.contains("第一段改后的文字"))
        assertTrue("没让改的那一段被顺带动到：$texts", texts.contains("第二段正文"))
        assertFalse("旧文字还留在正文里：$texts", texts.any { it.contains("第一段正文") })
    }

    /** 连着两次就地修改都要落在同一份文件上，第二次读的是第一次的结果。 */
    @Test
    fun aSecondEditReadsTheFileTheFirstEditProduced() {
        val first = edit(withImageEntry(wordBytes("标题", "第一段")), DocumentFormat.Word, editSpec("第一段", "改过一回"))
        val second = edit(first.file, DocumentFormat.Word, editSpec("改过一回", "改过两回"))
        val texts = OfficeDocumentReader.read(second.file, DocumentFormat.Word).blocks.map { block -> block.text }
        assertTrue("第二次的结果里读不到改动：$texts", texts.contains("改过两回"))
        assertEquals(listOf("word/document.xml"), second.outcome.partsChanged)
    }

    /**
     * 新写进去的文字首尾带空格时，包里的字符数据要照原样在。
     *
     * 读手把整段 trim 掉，所以这一条只能对着包里的字节判；本家写手每个文本元素已经带了
     * `xml:space="preserve"`，因此这里要的是「不重复加同一个属性」。
     */
    @Test
    fun newTextWithEdgeSpacesStaysInPackageWithoutADuplicateSpaceAttribute() {
        val edited = edit(withImageEntry(wordBytes("标题", "占位")), DocumentFormat.Word, editSpec("占位", "  留白  "))
        val part = entries(edited.file).content.getValue("word/document.xml").toString(Charsets.UTF_8)
        assertTrue("首尾空格没进包：$part", part.contains("  留白  "))
        assertFalse("同一个开标签上重复补了 xml:space：$part", part.contains("xml:space=\"preserve\" xml:space=\"preserve\""))
        assertEquals(0, edited.outcome.spaceAttributesAdded)
    }

    /** 开标签原本没带 `xml:space` 的包（外部生成器常见写法）改出带空格的新文字时，要补上一格。 */
    @Test
    fun aSpaceAtEitherEndOfTheNewTextAddsThePreserveAttributeOnce() {
        val edited = edit(plainWordPackage(), DocumentFormat.Word, editSpec("外部写法", "  补属性  "))
        val part = entries(edited.file).content.getValue("word/document.xml").toString(Charsets.UTF_8)
        assertTrue("没补 xml:space，首尾空格会被读手吃掉：$part", part.contains("<w:t xml:space=\"preserve\">  补属性  </w:t>"))
        assertEquals(1, edited.outcome.spaceAttributesAdded)
    }

    @Test
    fun aMatchFoundTwiceIsRefusedUnlessEveryHitIsAskedFor() {
        val source = wordBytes("标题", "重复的一句", "又一处重复的一句")
        val refused = refuse { edit(source, DocumentFormat.Word, editSpec("重复的一句", "改写")) }
        assertEquals("EDIT_AMBIGUOUS_MATCH", refused.code)
        assertTrue("拒绝时要把数到的命中念出来：${refused.message}", refused.message.orEmpty().contains("命中 2 处"))

        val replaced = edit(source, DocumentFormat.Word, editSpec("重复的一句", "改写", all = true))
        assertEquals(listOf(2), replaced.outcome.hits)
        val texts = OfficeDocumentReader.read(replaced.file, DocumentFormat.Word).blocks.map { block -> block.text }
        assertFalse("还有一处没改：$texts", texts.any { it.contains("重复的一句") })
    }

    /** 同一个匹配分散在两个条目里也算两处：计数跨条目做，不然「只有一处」是按条目次序猜的。 */
    @Test
    fun hitsInTwoDifferentPartsCountAsTwoAndAreNamed() {
        val source = presentationBytes("甲乙丙", notes = "甲乙丙")
        val refused = refuse { edit(source, DocumentFormat.Presentation, editSpec("甲乙丙", "改写")) }
        assertEquals("EDIT_AMBIGUOUS_MATCH", refused.code)
        val message = refused.message.orEmpty()
        assertTrue(
            "没列出查过的两个条目：$message",
            listOf("ppt/slides/slide2.xml", "ppt/notesSlides/notesSlide2.xml").all { message.contains(it) },
        )

        val replaced = edit(source, DocumentFormat.Presentation, editSpec("甲乙丙", "改写", all = true))
        assertEquals(listOf(2), replaced.outcome.hits)
        assertEquals(
            "两个条目都要记成改动",
            listOf("ppt/slides/slide2.xml", "ppt/notesSlides/notesSlide2.xml"),
            replaced.outcome.partsChanged,
        )
        val texts = OfficeDocumentReader.read(replaced.file, DocumentFormat.Presentation).blocks.map { block -> block.text }
        assertFalse("正文里还留着旧文字：$texts", texts.any { it.contains("甲乙丙") })
    }

    @Test
    fun aMatchThatIsNotThereRefusesAndSaysWhatWasLookedAt() {
        val source = withImageEntry(wordBytes("标题", "第一段"))
        val refused = refuse { edit(source, DocumentFormat.Word, editSpec("根本没有的这句话", "改写")) }
        assertEquals("EDIT_MATCH_NOT_FOUND", refused.code)
        val message = refused.message.orEmpty()
        assertTrue("没念出查过的条目：$message", message.contains("word/document.xml"))
        assertTrue("没说清文件没动：$message", message.contains("文件未改动"))
    }

    /** 表格里同一串文字往往只存一份、各格按下标指过去：改共享字符串时不能碰格子所在的条目。 */
    @Test
    fun sharedStringEditsLeaveTheCellReferencesUntouched() {
        val edited = edit(sharedStringsPackage(), DocumentFormat.Spreadsheet, editSpec("1月", "7月"))
        assertEquals(listOf("xl/sharedStrings.xml"), edited.outcome.partsChanged)
        val before = entries(edited.source)
        val after = entries(edited.file)
        assertEquals(before.names, after.names)
        before.content.forEach { (name, bytes) ->
            if (name != "xl/sharedStrings.xml") assertArrayEquals("条目 $name 被改动", bytes, after.content.getValue(name))
        }
        // 格子仍然按下标取值，下标一个都没动。
        val sheet = after.content.getValue("xl/worksheets/sheet1.xml").toString(Charsets.UTF_8)
        listOf("t=\"s\"><v>0</v>", "t=\"s\"><v>1</v>", "t=\"s\"><v>2</v>").forEach { reference ->
            assertTrue("格子取值被改动：$sheet", sheet.contains(reference))
        }
        val texts = OfficeDocumentReader.read(edited.file, DocumentFormat.Spreadsheet).blocks.map { block -> block.text }
        assertTrue("格子里读不到改后的值：$texts", texts.contains("A1=7月 | B1=金额"))
        assertFalse("旧值还挂着：$texts", texts.any { it.contains("1月") })
    }

    /**
     * 注音与正文在同一张共享字符串表里：读手不认注音，改文也不能改到注音。
     *
     * 两边按同一条口径判，「读到的文字」与「改得到的文字」才是同一批；这条口径一旦分叉，
     * 就会出现「屏幕上看得见、工具说没命中」或者反过来「注音被顺手改掉」。
     */
    @Test
    fun aPhoneticReadingIsNeitherBodyTextNorEditable() {
        val source = sharedStringsPackage(phonetic = true)
        val refused = refuse { edit(source, DocumentFormat.Spreadsheet, editSpec("トウキョウ", "改写")) }
        assertEquals("EDIT_MATCH_NOT_FOUND", refused.code)

        val edited = edit(source, DocumentFormat.Spreadsheet, editSpec("東京", "京都"))
        val shared = entries(edited.file).content.getValue("xl/sharedStrings.xml").toString(Charsets.UTF_8)
        assertTrue("注音被顺带改掉：$shared", shared.contains("トウキョウ"))
        val texts = OfficeDocumentReader.read(edited.file, DocumentFormat.Spreadsheet).blocks.map { block -> block.text }
        assertTrue("改后的正文读不回来：$texts", texts.any { it.contains("京都") })
    }

    /** 本家写手的 xlsx 用行内字符串，正文直接落在工作表条目里。 */
    @Test
    fun inlineStringEditsLandInTheWorksheetPart() {
        val edited = edit(sheetBytes("月份", "1月", "金额", "100"), DocumentFormat.Spreadsheet, editSpec("1月", "7月"))
        assertEquals(listOf("xl/worksheets/sheet1.xml"), edited.outcome.partsChanged)
        val before = entries(edited.source)
        val after = entries(edited.file)
        before.content.forEach { (name, bytes) ->
            if (name != "xl/worksheets/sheet1.xml") assertArrayEquals("条目 $name 被改动", bytes, after.content.getValue(name))
        }
        val texts = OfficeDocumentReader.read(edited.file, DocumentFormat.Spreadsheet).blocks.map { block -> block.text }
        assertTrue("格子里读不到改后的值：$texts", texts.contains("A2=7月"))
        // 数值格没被当成文本改动。
        assertTrue("数值格被改动：$texts", texts.contains("A4=100"))
    }

    /** 删除的一条新文本是空串：空串含在任何文本里，不能因此把「一条删除加一条改写」判成重叠。 */
    @Test
    fun aDeletionNextToAnotherEditIsNotTreatedAsOverlap() {
        val spec = DocumentEditPlan.parse(argsJson("/d/a.docx", editItem("第一段", ""), editItem("第二段", "改写的那段")))
        val edited = edit(withImageEntry(wordBytes("标题", "第一段", "第二段")), DocumentFormat.Word, spec)
        assertEquals(listOf(1, 1), edited.outcome.hits)
        val texts = OfficeDocumentReader.read(edited.file, DocumentFormat.Word).blocks.map { block -> block.text }
        assertFalse("该删掉的句子还在：$texts", texts.any { it.contains("第一段") })
        assertTrue("另一条没改掉：$texts", texts.contains("改写的那段"))
    }

    @Test
    fun overlappingEditsAreRefused() {
        val nested = refuse { DocumentEditPlan.parse(argsJson("/d/a.docx", editItem("第一段", "改"), editItem("一段", "另一段"))) }
        assertEquals("EDIT_OVERLAPPING_MATCHES", nested.code)

        val injected = refuse { DocumentEditPlan.parse(argsJson("/d/a.docx", editItem("甲", "乙丙"), editItem("乙丙", "丁"))) }
        assertEquals("EDIT_OVERLAPPING_MATCHES", injected.code)
    }

    /** 漏写 new_text 与写空串是两件事：前者拒绝，后者是明确的删除（删除那一条见 [[aDeletionNextToAnotherEditIsNotTreatedAsOverlap]]）。 */
    @Test
    fun aMissingNewTextKeyIsRefused() {
        val missing = refuse { DocumentEditPlan.parse(argsJson("/d/a.docx", JSONObject().put("old_text", "第一段"))) }
        assertEquals("EDIT_NEW_TEXT_MISSING", missing.code)
    }

    /** 把 A 换成 A 不该留下任何写入理由。 */
    @Test
    fun anEditThatChangesNothingIsRefused() {
        val refusal = refuse { DocumentEditPlan.parse(argsJson("/d/a.docx", editItem("同一句", "同一句"))) }
        assertEquals("EDIT_NO_CHANGE", refusal.code)
    }

    @Test
    fun argumentLimitsAndPathShapesAreCheckedBeforeAnyReading() {
        assertEquals(
            "EDIT_PATH_EMPTY",
            refuse { DocumentEditPlan.parse(JSONObject().put("edits", JSONArray().put(editItem("甲", "乙")))) }.code,
        )
        assertEquals(
            "EDIT_PATH_DENIED",
            refuse { DocumentEditPlan.parse(argsJson("content://media/external/1", editItem("甲", "乙"))) }.code,
        )
        assertEquals("EDIT_NO_EDITS", refuse { DocumentEditPlan.parse(JSONObject().put("path", "/d/a.docx")) }.code)
        // 列表里混进一个不是对象的元素：属性名再对也接不上替换，得先报形状。
        assertEquals("EDIT_ITEM_INVALID", refuse { DocumentEditPlan.parse(argsJson("/d/a.docx", "这不是一条替换")) }.code)
        assertEquals(
            "EDIT_OLD_TEXT_EMPTY",
            refuse { DocumentEditPlan.parse(argsJson("/d/a.docx", JSONObject().put("old_text", "").put("new_text", "乙"))) }.code,
        )
        assertEquals(
            "EDIT_TOO_MANY_EDITS",
            refuse {
                DocumentEditPlan.parse(
                    JSONObject().put("path", "/d/a.docx").put(
                        "edits",
                        JSONArray().also { array -> repeat(DocumentEditPlan.MAX_EDITS + 1) { array.put(editItem("甲", "乙")) } },
                    ),
                )
            }.code,
        )
        assertEquals(
            "EDIT_TEXT_TOO_LONG",
            refuse {
                DocumentEditPlan.parse(argsJson("/d/a.docx", editItem("甲".repeat(DocumentEditPlan.MAX_MATCH_CHARS + 1), "乙")))
            }.code,
        )
        // 逐条都合规、合起来超了：这一条要在重叠检查之前判，否则五处长文本先报成重叠。
        assertEquals(
            "EDIT_TOTAL_CHAR_LIMIT",
            refuse {
                DocumentEditPlan.parse(
                    JSONObject().put("path", "/d/a.docx").put(
                        "edits",
                        JSONArray().also { array ->
                            repeat(5) {
                                array.put(
                                    editItem(
                                        "甲".repeat(DocumentEditPlan.MAX_MATCH_CHARS),
                                        "乙".repeat(DocumentEditPlan.MAX_MATCH_CHARS),
                                    ),
                                )
                            }
                        },
                    ),
                )
            }.code,
        )
        assertFalse(DocumentEditPlan.parse(argsJson("/d/a.docx", editItem("甲", "乙"))).dryRun)
        assertTrue(DocumentEditPlan.parse(argsJson("/d/a.docx", editItem("甲", "乙")).put("dry_run", true)).dryRun)
    }

    /** 只有正文可替换的三种容器进这条路，其余在打开包之前就拒绝。 */
    @Test
    fun containersWithoutEditableTextPartsAreRefusedWithTheirReason() {
        val source = withImageEntry(wordBytes("标题", "第一段"))
        listOf(DocumentFormat.Pdf, DocumentFormat.LegacyOffice, DocumentFormat.Unknown).forEach { format ->
            val refusal = refuse { edit(source, format, editSpec("第一段", "改写")) }
            assertEquals("$format 不该进这条路", "EDIT_FORMAT_NOT_EDITABLE", refusal.code)
        }
    }

    /** 包结构读不出来时报出读不出来的原因，而不是让调用方以为这条替换没有命中。 */
    @Test
    fun anUnreadablePackageSaysSoInsteadOfReportingNoMatch() {
        val garbage = File(folder.root, "garbage.docx").apply {
            FileOutputStream(this).use { it.write("%PDF-1.7 这不是压缩包".toByteArray()) }
        }
        val refusal = refuse { DocumentEditPlan.edit(garbage, DocumentFormat.Word, editSpec("第一段", "改写"), target()) }
        assertEquals("EDIT_ARCHIVE_UNREADABLE", refusal.code)
        assertTrue("原因没写进回执：${refusal.message}", refusal.message.orEmpty().contains("文件未改动"))
    }

    /** 两遍工序之间不能完全无事：改写后的字节要真在成品里，条目数要报得出。 */
    @Test
    fun theRewrittenPackageReportsItsSizeAndEntryCount() {
        val edited = edit(
            withImageEntry(wordBytes("标题", "第一段", "第二段")),
            DocumentFormat.Word,
            editSpec("第一段", "改写后的一段"),
        )
        val entries = entries(edited.file)
        assertEquals(edited.outcome.entriesRewritten, entries.names.size)
        assertEquals(edited.outcome.outputBytes, edited.file.length())
        assertArrayEquals(LOGO, entries.content.getValue("word/media/logo.png"))
        assertTrue(edited.outcome.partsScanned >= 1)
    }

    /** 一次改动的两份读数：改前的文件与改后的文件，断言都在真实字节上做。 */
    private class Edited(val outcome: DocumentEditOutcome, val source: File, val file: File)

    private fun edit(source: ByteArray, format: DocumentFormat, spec: DocumentEditSpec): Edited =
        edit(writeInput(source), format, spec)

    private fun edit(source: File, format: DocumentFormat, spec: DocumentEditSpec): Edited {
        val target = target()
        return Edited(DocumentEditPlan.edit(source, format, spec, target), source, target)
    }

    private fun target(): File = File(folder.root, "out-${System.nanoTime()}.bin")

    private fun writeInput(bytes: ByteArray): File =
        File(folder.root, "in-${System.nanoTime()}.bin").apply { FileOutputStream(this).use { it.write(bytes) } }

    /** 拒绝这条路要走到底：这一条本应被拒却成功了就是缺一条守卫，抛出的类型不对也当场红。 */
    private fun refuse(block: () -> Unit): DocumentSpecException {
        val result = runCatching(block)
        if (result.isSuccess) throw AssertionError("这一条本应被拒绝，但它成功了")
        return result.exceptionOrNull() as? DocumentSpecException
            ?: throw AssertionError("拒绝的原因不是本层的错误码：${result.exceptionOrNull()}")
    }

    private fun editSpec(oldText: String, newText: String, all: Boolean = false): DocumentEditSpec =
        DocumentEditPlan.parse(argsJson("/d/target.docx", editItem(oldText, newText, all)))

    private fun editItem(oldText: String, newText: String, all: Boolean = false) =
        JSONObject().put("old_text", oldText).put("new_text", newText).put("all", all)

    /** 一条替换的完整参数对象：`parse` 收的是整份 args，不是单条 item。 */
    private fun argsJson(path: String, vararg items: Any) =
        JSONObject().put("path", path).put("edits", JSONArray().also { array -> items.forEach { array.put(it) } })

    private fun wordBytes(title: String, vararg paragraphs: String): ByteArray {
        val blocks = JSONArray()
        paragraphs.forEach { text -> blocks.put(JSONObject().put("type", "paragraph").put("text", text)) }
        return DocxWriter.write(
            DocumentWritePlan.parse(JSONObject().put("path", "/d/w.docx").put("title", title).put("blocks", blocks)),
        ).bytes
    }

    private fun sheetBytes(vararg values: String): ByteArray {
        val rows = JSONArray(values.toList().map { JSONArray(listOf(it)) })
        val sheets = JSONArray().put(JSONObject().put("name", "表一").put("rows", rows))
        return XlsxWriter.write(DocumentWritePlan.parse(JSONObject().put("path", "/d/s.xlsx").put("sheets", sheets))).bytes
    }

    private fun presentationBytes(bullet: String, notes: String?): ByteArray {
        val slides = JSONArray().put(
            JSONObject().put("title", "第一页").put("bullets", JSONArray(listOf(bullet))).put("notes", notes ?: "默认备注"),
        )
        return PptxWriter.write(DocumentWritePlan.parse(JSONObject().put("path", "/d/p.pptx").put("slides", slides))).bytes
    }

    /**
     * 外部生成器常见的写法：文本元素不带 `xml:space`。
     *
     * 本家写手每个开标签都带这个属性，所以「补一格」这条路只能用手搭的包走到。
     */
    private fun plainWordPackage(): ByteArray = zipOf(
        "[Content_Types].xml" to OoxmlSupport.packagePart(
            emptyList(),
            mainTarget = "word/document.xml",
            mainType = "application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml",
        ),
        "_rels/.rels" to OoxmlSupport.rootRels("word/document.xml"),
        "word/document.xml" to OoxmlSupport.XML_HEAD +
            "<w:document xmlns:w=\"${OoxmlSupport.W_NS}\"><w:body>" +
            "<w:p><w:r><w:t>外部写法</w:t></w:r></w:p>" +
            "<w:p><w:r><w:t>另一段不动</w:t></w:r></w:p>" +
            "</w:body></w:document>",
    )

    /** 带共享字符串表的表格包：格子只存下标，文字整份存在另一条目里。 */
    private fun sharedStringsPackage(phonetic: Boolean = false): ByteArray {
        val strings = StringBuilder("<sst xmlns=\"${OoxmlSupport.SHEET_NS}\">")
        strings.append("<si><t>1月</t></si><si><t>金额</t></si><si><t>备注一句</t></si>")
        if (phonetic) {
            strings.append("<si><t>東京</t><rPh sb=\"0\" eb=\"2\"><r><t>トウキョウ</t></r></rPh><phoneticPr fontId=\"1\"/></si>")
        }
        strings.append("</sst>")
        val sheet = OoxmlSupport.XML_HEAD +
            "<worksheet xmlns=\"${OoxmlSupport.SHEET_NS}\"><sheetData>" +
            "<row r=\"1\"><c r=\"A1\" t=\"s\"><v>0</v></c><c r=\"B1\" t=\"s\"><v>1</v></c></row>" +
            "<row r=\"2\"><c r=\"A2\" t=\"s\"><v>2</v></c>" +
            (if (phonetic) "<c r=\"B2\" t=\"s\"><v>3</v></c>" else "") +
            "</row></sheetData></worksheet>"
        return zipOf(
            "[Content_Types].xml" to OoxmlSupport.packagePart(
                listOf("xl/sharedStrings.xml" to "application/vnd.openxmlformats-officedocument.spreadsheetml.sharedStrings+xml"),
                mainTarget = "xl/workbook.xml",
                mainType = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml",
            ),
            "_rels/.rels" to OoxmlSupport.rootRels("xl/workbook.xml"),
            "xl/workbook.xml" to OoxmlSupport.XML_HEAD +
                "<workbook xmlns=\"${OoxmlSupport.SHEET_NS}\" xmlns:r=\"${OoxmlSupport.R_NS}\">" +
                "<sheets><sheet name=\"表一\" sheetId=\"1\" r:id=\"rId1\"/></sheets></workbook>",
            "xl/_rels/workbook.xml.rels" to OoxmlSupport.relationships(
                OoxmlSupport.relationship("rId1", "${OoxmlSupport.REL_BASE}worksheet", "worksheets/sheet1.xml"),
            ),
            "xl/worksheets/sheet1.xml" to sheet,
            "xl/sharedStrings.xml" to strings.toString(),
        )
    }

    private fun zipOf(vararg parts: Pair<String, String>): ByteArray {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { archive ->
            parts.forEach { (name, xml) ->
                archive.putNextEntry(ZipEntry(name))
                archive.write(xml.toByteArray(Charsets.UTF_8))
                archive.closeEntry()
            }
        }
        return output.toByteArray()
    }

    /**
     * 往真实写手生成的包里补一条 STORED 的图片条目，条目名与次序按原样带过。
     *
     * 图片必须用 STORED：这一条既贴近真实文件的写法，也顺便证明「保留原压缩方式」不是只走 DEFLATED 那一路。
     */
    private fun withImageEntry(source: ByteArray): ByteArray {
        val input = writeInput(source)
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { archive ->
            ZipFile(input).use { zip ->
                zip.entries().asSequence().forEach { entry ->
                    val bytes = zip.getInputStream(entry).readBytes()
                    archive.putNextEntry(storedCopy(entry, bytes))
                    archive.write(bytes)
                    archive.closeEntry()
                }
            }
            val logo = ZipEntry("word/media/logo.png")
            logo.method = ZipEntry.STORED
            logo.size = LOGO.size.toLong()
            logo.compressedSize = LOGO.size.toLong()
            logo.crc = CRC32().apply { update(LOGO) }.value
            archive.putNextEntry(logo)
            archive.write(LOGO)
            archive.closeEntry()
        }
        return output.toByteArray()
    }

    private fun storedCopy(entry: ZipEntry, bytes: ByteArray): ZipEntry {
        val copy = ZipEntry(entry.name)
        if (entry.method == ZipEntry.STORED) {
            copy.method = ZipEntry.STORED
            copy.size = bytes.size.toLong()
            copy.compressedSize = bytes.size.toLong()
            copy.crc = CRC32().apply { update(bytes) }.value
        }
        return copy
    }

    /**
     * 包内条目的名字与次序，加上每个条目解压出来的内容。
     *
     * 比的是内容字节而不是压缩后的字节：重新打包时未改动的条目会被再压一遍，压缩流本身可能不同，
     * 而「这份文件里的正文有没有变」只看内容。
     */
    private class Contents(val names: List<String>, val content: Map<String, ByteArray>)

    private fun entries(file: File): Contents {
        val names = mutableListOf<String>()
        val content = LinkedHashMap<String, ByteArray>()
        ZipFile(file).use { zip ->
            zip.entries().asSequence().forEach { entry ->
                names += entry.name
                content[entry.name] = if (entry.isDirectory) ByteArray(0) else zip.getInputStream(entry).readBytes()
            }
        }
        return Contents(names, content)
    }

    private companion object {
        val LOGO = ByteArray(4096) { (it % 251).toByte() }
    }
}
