package io.github.mangi.eta.agent.document

import android.app.Application
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipInputStream
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.xmlpull.v1.XmlPullParser

/**
 * 生成包内部引用完整性的守卫。
 *
 * 这一族缺陷的共同特征是「本家读手照读不误，Office 打开那一刻才弹『内容有问题，需要修复』」：
 * 部件没登记进 `[Content_Types].xml`、关系指向包内不存在的条目、`r:id` 没有出处、
 * 单元格引用不合法或与 `dimension` 不符、样式与编号下标越界。逐条按 Office 实际会查的口径核对，
 * 不看正文读不读得回来——正文那一面由 `DocumentWriteRoundTripTest` 管。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class DocumentPackageIntegrityTest {
    @Test
    fun wordPackageIsInternallyConsistent() {
        val spec = DocumentWritePlan.parse(arguments("report.docx", "blocks", docxBlocks()))
        val payload = DocxWriter.write(spec, bindEveryRequestedImage(spec))
        val parts = parts(payload.bytes)
        assertEveryPartIsWellFormedXml(parts, "docx")
        assertEveryPartIsDeclaredInContentTypes(parts, "docx")
        assertRelationshipTargetsExist(parts, "docx")
        assertRelationshipIdsHaveSource(parts, "docx")
        assertWordStyleAndNumberingReferencesExist(parts)
    }

    @Test
    fun spreadsheetGeometryAndStyleIndicesAreLegal() {
        val payload = XlsxWriter.write(DocumentWritePlan.parse(arguments("book.xlsx", "sheets", spreadsheetSheets())))
        val parts = parts(payload.bytes)
        assertEveryPartIsWellFormedXml(parts, "xlsx")
        assertEveryPartIsDeclaredInContentTypes(parts, "xlsx")
        assertRelationshipTargetsExist(parts, "xlsx")
        assertRelationshipIdsHaveSource(parts, "xlsx")
        assertCellReferencesAreOrderedAndInsideDimension(parts)
    }

    @Test
    fun presentationPackageIsInternallyConsistent() {
        val spec = DocumentWritePlan.parse(arguments("deck.pptx", "slides", presentationSlides()))
        val payload = PptxWriter.write(spec, bindEveryRequestedImage(spec))
        val parts = parts(payload.bytes)
        assertEveryPartIsWellFormedXml(parts, "pptx")
        assertEveryPartIsDeclaredInContentTypes(parts, "pptx")
        assertRelationshipTargetsExist(parts, "pptx")
        assertRelationshipIdsHaveSource(parts, "pptx")
    }

    /** 实体字符没转义就是坏 XML（当场红）；转义对了还要看读回来是不是原串——半转义会读回 `&amp;` 这种字面量。 */
    @Test
    fun specialCharactersRoundTripUnchanged() {
        val tricky = "甲 & 乙 <标签> \"引号\" '撇"
        val cases = listOf(
            "report2.docx" to DocumentFormat.Word,
            "book2.xlsx" to DocumentFormat.Spreadsheet,
            "deck2.pptx" to DocumentFormat.Presentation,
        )
        cases.forEach { (fileName, readerFormat) ->
            val body: JSONArray = when {
                fileName.endsWith(".docx") -> JSONArray().put(JSONObject().put("type", "paragraph").put("text", tricky))
                fileName.endsWith(".xlsx") -> JSONArray().put(
                    JSONObject().put("name", tricky).put("columns", JSONArray(listOf(tricky))).put("rows", JSONArray().put(JSONArray(listOf(tricky)))),
                )
                else -> JSONArray().put(JSONObject().put("title", tricky).put("bullets", JSONArray(listOf(tricky))))
            }
            val key = when {
                fileName.endsWith(".docx") -> "blocks"
                fileName.endsWith(".xlsx") -> "sheets"
                else -> "slides"
            }
            val bytes = writeBytes(fileName, key, body)
            val texts = readBack(bytes, fileName.substringAfterLast('.'), readerFormat).map { block -> block.text }
            assertTrue("$fileName 里那串特殊字符没按原样读回：$texts", texts.any { it.contains(tricky) })
            assertTrue("$fileName 出现了半转义（正文里留着 &amp; 或 &lt; 字面量）：$texts", texts.none { it.contains("&amp;") || it.contains("&lt;") })
        }
    }

    private fun writeBytes(fileName: String, key: String, body: JSONArray): ByteArray {
        val spec = DocumentWritePlan.parse(arguments(fileName, key, body))
        return when (spec.format) {
            DocumentWriteFormat.Docx -> DocxWriter.write(spec).bytes
            DocumentWriteFormat.Xlsx -> XlsxWriter.write(spec).bytes
            DocumentWriteFormat.Pptx -> PptxWriter.write(spec).bytes
            DocumentWriteFormat.Pdf -> error("这一格不走 PDF：离机没有 PDF 引擎")
        }
    }

    private fun readBack(bytes: ByteArray, extension: String, format: DocumentFormat): List<DocumentBlock> {
        val file = File.createTempFile("eta-package-integrity-", ".$extension")
        try {
            FileOutputStream(file).use { output -> output.write(bytes) }
            return OfficeDocumentReader.read(file, format).blocks
        } finally {
            file.delete()
        }
    }

    private fun arguments(fileName: String, key: String, body: JSONArray): JSONObject = JSONObject()
        .put("path", "/out/$fileName")
        .put("title", "季度 & 小结 <标签>")
        .put("subtitle", "副 \"引号\" '撇")
        .put(key, body)

    private fun docxBlocks(): JSONArray = JSONArray()
        .put(JSONObject().put("type", "heading").put("text", "一级 & 标题").put("level", 1))
        .put(JSONObject().put("type", "heading").put("text", "二级 <b>").put("level", 2))
        .put(JSONObject().put("type", "paragraph").put("text", "正文第一行\n第二行 \"引号\""))
        .put(JSONObject().put("type", "bullets").put("ordered", false).put("items", JSONArray(listOf("要点甲", "要点 \"乙\""))))
        .put(JSONObject().put("type", "numbered").put("ordered", true).put("items", JSONArray(listOf("第一 & 条", "第二条"))))
        .put(JSONObject().put("type", "numbered").put("ordered", true).put("level", 2).put("items", JSONArray(listOf("嵌在二级里的一条"))))
        .put(
            JSONObject().put("type", "table")
                .put("columns", JSONArray(listOf("项目", "金额 & 数")))
                .put("rows", JSONArray().put(JSONArray(listOf("云服务", "1,200"))).put(JSONArray(listOf("带宽")))),
        )
        .put(JSONObject().put("type", "quote").put("text", "引用 & <文本>"))
        .put(JSONObject().put("type", "code").put("text", "println(\"1 < 2\")"))
        .put(JSONObject().put("type", "image").put("path", "/sdcard/图 甲 & <b>.png").put("alt", "示意图 \"引号\""))
        .put(JSONObject().put("type", "page_break"))

    private fun spreadsheetSheets(): JSONArray = JSONArray()
        .put(
            JSONObject().put("name", "收入 & 汇总")
                .put("columns", JSONArray(listOf("月份", "金额", "备注")))
                .put(
                    "rows",
                    JSONArray()
                        .put(JSONArray(listOf("1月", "100", "已到账")))
                        .put(JSONArray(listOf("2月", "007", "工号样的字符串")))
                        .put(JSONArray(listOf("3月", "-12.50"))),
                ),
        )
        .put(
            JSONObject().put("name", "不冻结")
                .put("columns", JSONArray(listOf("甲")))
                .put("rows", JSONArray().put(JSONArray(listOf("1,234"))))
                .put("freeze_header", false),
        )
        .put(JSONObject().put("name", "空表"))

    private fun presentationSlides(): JSONArray = JSONArray()
        .put(
            JSONObject().put("title", "封面 \"引号\" & <标签>")
                .put("subtitle", "副标题")
                .put("bullets", JSONArray(listOf("要点甲", "要点 & 乙 <b>")))
                .put("notes", "讲稿 \"引号\" & <标签>"),
        )
        .put(
            JSONObject()
                .put("bullets", JSONArray(listOf("只有要点的第一条", "第二条\n换行")))
                .put("image", JSONObject().put("path", "/sdcard/a.png").put("width_mm", 120)),
        )

    /**
     * 按这一份容器真会写的那几处把图片绑上，字节用同一份合成 PNG 头部。
     *
     * 走 [DocumentImagePlan.bind] 而不是手搓 `EmbeddedImage`：包结构守卫要核的是写手拿到的那一份台账，
     * 手搓会跳过条目命名与单位换算，那一段就没人管了。
     */
    private fun bindEveryRequestedImage(spec: DocumentWriteSpec): List<EmbeddedImage> {
        val requests = DocumentWritePlan.imageRequests(spec)
        if (requests.isEmpty()) return emptyList()
        val layout = DocumentWritePlan.imageLayout(spec)
        return DocumentImagePlan.bind(
            requests = requests,
            bytesOf = { syntheticPng(1_200, 600) },
            partPrefix = layout.partPrefix,
            contentWidthMm = layout.contentWidthMm,
            contentHeightMm = layout.contentHeightMm,
        )
    }

    private fun syntheticPng(width: Int, height: Int): ByteArray {
        val bytes = ByteArray(41)
        byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte()).copyInto(bytes, 0)
        byteArrayOf(0x0d, 0x0a, 0x1a, 0x0a).copyInto(bytes, 4)
        bytes.putInt(8, 13)
        "IHDR".toByteArray(Charsets.ISO_8859_1).copyInto(bytes, 12)
        bytes.putInt(16, width)
        bytes.putInt(20, height)
        return bytes
    }

    private fun ByteArray.putInt(offset: Int, value: Int) {
        this[offset] = (value ushr 24).toByte()
        this[offset + 1] = (value ushr 16).toByte()
        this[offset + 2] = (value ushr 8).toByte()
        this[offset + 3] = value.toByte()
    }

    private fun parts(bytes: ByteArray): Map<String, String> {        val out = LinkedHashMap<String, String>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                if (!entry.isDirectory) out[entry.name] = zip.readBytes().toString(Charsets.UTF_8)
                zip.closeEntry()
                entry = zip.nextEntry
            }
        }
        return out
    }

    private fun assertEveryPartIsWellFormedXml(parts: Map<String, String>, container: String) {
        parts.forEach { (name, text) ->
            if (!name.endsWith(".xml") && !name.endsWith(".rels")) return@forEach
            val parser = android.util.Xml.newPullParser()
            parser.setInput(text.reader())
            try {
                var event = parser.eventType
                while (event != XmlPullParser.END_DOCUMENT) event = parser.next()
            } catch (failure: Exception) {
                throw AssertionError("$container 的部件 $name 不是良构 XML：${failure.message}")
            }
        }
    }

    private fun assertEveryPartIsDeclaredInContentTypes(parts: Map<String, String>, container: String) {
        val types = parts["[Content_Types].xml"]
        assertNotNull("$container 的包里没有 [Content_Types].xml，Office 无从判断部件角色", types)
        val declared = PART_NAME.findAll(types!!).map { it.groupValues[1] }.toSet()
        // 位图这类部件按扩展名登记一次默认内容类型（<Default Extension="png" …/>），不逐条写 PartName。
        val defaulted = DEFAULT_EXTENSION.findAll(types).map { it.groupValues[1].lowercase() }.toSet()
        val undeclared = parts.keys.filter { name ->
            name != "[Content_Types].xml" &&
                !name.endsWith(".rels") &&
                "/$name" !in declared &&
                name.substringAfterLast('.', "").lowercase() !in defaulted
        }
        assertTrue("$container 里有部件没登记进 [Content_Types].xml（打开时报『需要修复』）：$undeclared", undeclared.isEmpty())
    }

    private fun assertRelationshipTargetsExist(parts: Map<String, String>, container: String) {
        val broken = mutableListOf<String>()
        parts.filterKeys { it.endsWith(".rels") }.forEach { (relsName, text) ->
            val base = relsName.substringBeforeLast("/_rels/", "")
            RELATIONSHIP.findAll(text).forEach { match ->
                val element = match.value
                if (element.contains("TargetMode=\"External\"")) return@forEach
                val target = TARGET.find(element)?.groupValues?.get(1).orEmpty()
                if (target.isEmpty() || resolve(base, target) !in parts) broken += "$relsName -> \"$target\""
            }
        }
        assertTrue("$container 的关系表指向了包内不存在的条目：$broken", broken.isEmpty())
    }

    private fun resolve(base: String, target: String): String {
        if (target.startsWith("/")) return target.removePrefix("/")
        val segments = mutableListOf<String>()
        val path = if (base.isEmpty()) target else "$base/$target"
        path.split("/").forEach { segment ->
            when (segment) {
                "", "." -> Unit
                ".." -> if (segments.isNotEmpty()) segments.removeAt(segments.lastIndex)
                else -> segments += segment
            }
        }
        return segments.joinToString("/")
    }

    private fun assertRelationshipIdsHaveSource(parts: Map<String, String>, container: String) {
        val orphans = mutableListOf<String>()
        parts.forEach { (name, text) ->
            if (!name.endsWith(".xml") || name == "[Content_Types].xml") return@forEach
            val used = RELATIONSHIP_USED.findAll(text).map { it.groupValues[1] }.toSet()
            if (used.isEmpty()) return@forEach
            val relsName = "${name.substringBeforeLast('/', "")}/_rels/${name.substringAfterLast('/')}.rels"
            val declared = parts[relsName]?.let { rels -> RELATIONSHIP_ID.findAll(rels).map { it.groupValues[1] }.toSet() }.orEmpty()
            (used - declared).forEach { id -> orphans += "$name 用了 $id，而它声明关系的那张表（$relsName）里没有这个 Id" }
        }
        assertTrue("$container 里有 r:id/r:embed 没有出处：$orphans", orphans.isEmpty())
    }

    private fun assertWordStyleAndNumberingReferencesExist(parts: Map<String, String>) {
        val body = parts["word/document.xml"].orEmpty()
        val definedStyles = STYLE_ID.findAll(parts["word/styles.xml"].orEmpty()).map { it.groupValues[1] }.toSet()
        val missingStyles = STYLE_USED.findAll(body).map { it.groupValues[1] }.toSet() - definedStyles
        assertTrue("正文引用了样式表里没有的样式，Word 会静默按默认排版（看不出坏）：$missingStyles", missingStyles.isEmpty())

        val numbering = parts["word/numbering.xml"].orEmpty()
        val definedNumbers = NUMBER_ID.findAll(numbering).map { it.groupValues[1] }.toSet()
        val missingNumbers = NUMBER_ID_USED.findAll(body).map { it.groupValues[1] }.toSet() - definedNumbers
        assertTrue("列表引用了编号表里没有的 numId，Word 会把整段降级成普通段落：$missingNumbers", missingNumbers.isEmpty())

        val definedLevels = LEVEL_DEFINED.findAll(numbering).map { it.groupValues[1] }.toSet()
        val missingLevels = LEVEL_USED.findAll(body).map { it.groupValues[1] }.toSet() - definedLevels
        assertTrue(
            "列表用了编号表里没有的层级（w:ilvl 越界时 Word 把该级降级排版，缩进没了但文件仍合法）：$missingLevels，" +
                "编号表里定义的层级是 $definedLevels，而 MAX_OUTLINE_DEPTH=${DocumentWritePlan.MAX_OUTLINE_DEPTH}",
            missingLevels.isEmpty(),
        )
    }

    private fun assertCellReferencesAreOrderedAndInsideDimension(parts: Map<String, String>) {
        val styleCount = CELL_XFS.find(parts["xl/styles.xml"].orEmpty())?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val sheets = parts.keys.filter { SHEET_PART.matches(it) }.sorted()
        assertTrue("工作簿里一张表都没有，Excel 拒绝打开", sheets.isNotEmpty())
        sheets.forEach { name ->
            val text = parts.getValue(name)
            var previousRow = 0
            var highestColumn = 0
            var highestRow = 0
            ROW.findAll(text).forEach { match ->
                val rowNumber = match.groupValues[1].toInt()
                assertTrue("$name 行号没递增：第 $rowNumber 行跟在第 $previousRow 行后面", rowNumber > previousRow)
                previousRow = rowNumber
                var previousColumn = 0
                CELL.findAll(match.groupValues[2]).forEach { cell ->
                    val reference = cell.groupValues[1]
                    val parsed = CELL_REF.find(reference)
                    assertNotNull("$name 第 $rowNumber 行出现非法单元格引用 r=\"$reference\"（缺列字母或写法不对）", parsed)
                    val column = parsed!!.groupValues[1].columnIndex()
                    val rowInReference = parsed.groupValues[2].toInt()
                    assertEquals("$name 的格子 $reference 标在第 $rowNumber 行里，行号不一致", rowNumber, rowInReference)
                    assertTrue("$name 第 $rowNumber 行里列字母没往右走：$reference 跟在第 $previousColumn 列后面", column > previousColumn)
                    previousColumn = column
                    cell.groupValues[2].toIntOrNull()?.let { style ->
                        assertTrue("$name 用了样式下标 s=\"$style\"，而样式表 cellXfs 只有 $styleCount 条", style in 0 until styleCount)
                    }
                    highestColumn = maxOf(highestColumn, column)
                    highestRow = maxOf(highestRow, rowNumber)
                }
            }
            val dimension = DIMENSION.find(text)?.groupValues?.get(1).orEmpty()
            val expected = if (highestRow == 0) "A1:A1" else "A1:${highestColumn.columnName()}$highestRow"
            assertEquals("$name 的 dimension 与实际最远的格子不符（少数一列＝整表被当成更窄）", expected, dimension)
        }
    }

    private fun String.columnIndex(): Int = fold(0) { acc, char -> acc * 26 + (char - 'A' + 1) }

    private fun Int.columnName(): String {
        var remaining = this
        val builder = StringBuilder()
        while (remaining > 0) {
            builder.insert(0, 'A' + (remaining - 1) % 26)
            remaining = (remaining - 1) / 26
        }
        return builder.toString()
    }

    private companion object {
        val PART_NAME = Regex("""PartName="([^"]+)"""")
        val RELATIONSHIP = Regex("""<Relationship\s[^>]*""")
        val DEFAULT_EXTENSION = Regex("""<Default\s[^>]*Extension="([^"]+)""")
        val RELATIONSHIP_ID = Regex("""Id="([^"]+)"""")
        val TARGET = Regex("""Target="([^"]*)"""")
        val RELATIONSHIP_USED = Regex("""r:(?:id|embed|link)="([^"]+)"""")
        val STYLE_ID = Regex("""w:styleId="([^"]+)"""")
        val STYLE_USED = Regex("""w:(?:pStyle|tblStyle) w:val="([^"]+)"""")
        val NUMBER_ID = Regex("""<w:num w:numId="([^"]+)"""")
        val NUMBER_ID_USED = Regex("""<w:numId w:val="([^"]+)"""")
        val LEVEL_DEFINED = Regex("""<w:lvl w:ilvl="([^"]+)"""")
        val LEVEL_USED = Regex("""<w:ilvl w:val="([^"]+)"""")
        val SHEET_PART = Regex("""xl/worksheets/sheet\d+\.xml""")
        val ROW = Regex("""<row r="(\d+)"[^>]*>(.*?)</row>""")
        val CELL = Regex("""<c r="([^"]*)"(?: s="(\d+)")?""")
        val CELL_REF = Regex("""^([A-Z]+)([0-9]+)$""")
        val DIMENSION = Regex("""<dimension ref="([^"]+)"""")
        val CELL_XFS = Regex("""<cellXfs[^>]*count="(\d+)"""")
    }
}
