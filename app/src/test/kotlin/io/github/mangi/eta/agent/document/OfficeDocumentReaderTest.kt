package io.github.mangi.eta.agent.document

import android.app.Application
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 办公文档三条解析路的守卫。
 *
 * 夹具按真文件的写法排：正文条目压成一整行、元素与属性都带命名空间前缀。前缀是文档自己声明的别名，
 * 这一族里另有三条判据要钉住——只比去掉前缀的本地名，表名靠关系表的 id 接而不是靠名字猜，
 * 以及媒体条目的落点靠关系表接（`_rels` 那一层目录剥不掉就把每一处引用都判成「没人引用」）。
 * 收成什么样由这里说了算，因此每条断言看的都是「模型拿到手的正文长什么样」：段落顺序、表格的列分隔、
 * 单元格取值靠类型决定、以及读不到的部分有没有留下可报的账。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class OfficeDocumentReaderTest {
    @JvmField
    @Rule
    val folder = TemporaryFolder()

    @Test
    fun wordParagraphsKeepDocumentOrderAndHeadingStylesAreSeparated() {
        val file = zip(
            "a.docx",
            "word/document.xml" to
                "<w:document><w:body>" +
                "<w:p><w:pPr><w:pStyle w:val=\"Heading1\"/></w:pPr><w:r><w:t>标题</w:t></w:r></w:p>" +
                "<w:p><w:r><w:t>第一段</w:t></w:r></w:p>" +
                "<w:p><w:pPr><w:outlineLvl w:val=\"2\"/></w:pPr><w:r><w:t>只按大纲级判的标题</w:t></w:r></w:p>" +
                "<w:p><w:r><w:t>尾段</w:t></w:r></w:p>" +
                "</w:body></w:document>",
        )
        val document = OfficeDocumentReader.read(file, DocumentFormat.Word)
        assertEquals(
            listOf(
                DocumentBlockKind.HEADING to "标题",
                DocumentBlockKind.PARAGRAPH to "第一段",
                DocumentBlockKind.HEADING to "只按大纲级判的标题",
                DocumentBlockKind.PARAGRAPH to "尾段",
            ),
            document.blocks.map { block -> block.kind to block.text },
        )
        assertEquals(false, document.blocksCapped)
    }

    /** 一个单元格里可能有几段：段与段在正文里合成一块，但整行仍按列分隔。 */
    @Test
    fun wordTableRowsAreJoinedByColumnAndTaggedWithTheirTableNumber() {
        val file = zip(
            "t.docx",
            "word/document.xml" to
                "<w:document><w:body>" +
                "<w:p><w:r><w:t>表前</w:t></w:r></w:p>" +
                "<w:tbl>" +
                "<w:tr><w:tc><w:p><w:r><w:t>项目</w:t></w:r></w:p></w:tc>" +
                "<w:tc><w:p><w:r><w:t>金额</w:t></w:r></w:p></w:tc></w:tr>" +
                "<w:tr><w:tc><w:p><w:r><w:t>房租</w:t></w:r></w:p>" +
                "<w:p><w:r><w:t>含管理费</w:t></w:r></w:p></w:tc>" +
                "<w:tc><w:p><w:r><w:t>1200</w:t></w:r></w:p></w:tc></w:tr>" +
                "<w:tr><w:tc><w:p><w:r><w:t></w:t></w:r></w:p></w:tc></w:tr>" +
                "</w:tbl>" +
                "<w:p><w:r><w:t>表后</w:t></w:r></w:p>" +
                "</w:body></w:document>",
        )
        val blocks = OfficeDocumentReader.read(file, DocumentFormat.Word).blocks
        assertEquals(
            listOf(
                null to "表前",
                "table 1" to "项目 | 金额",
                "table 1" to "房租\n含管理费 | 1200",
                null to "表后",
            ),
            blocks.map { block -> block.section to block.text },
        )
        assertTrue(blocks.filter { it.section != null }.all { it.kind == DocumentBlockKind.TABLE_ROW })
    }

    /** 制表符与换行是正文的一部分：软回车把一段切成两行，跨页的段落因此在一次换行处断。 */
    @Test
    fun wordTabsAndLineBreaksSurviveInsideOneParagraph() {
        val file = zip(
            "br.docx",
            "word/document.xml" to
                "<w:document><w:body>" +
                "<w:p><w:r><w:t>甲</w:t></w:r><w:r><w:tab/></w:r><w:r><w:t>乙</w:t></w:r>" +
                "<w:r><w:br/><w:t>丙</w:t></w:r></w:p>" +
                "</w:body></w:document>",
        )
        assertEquals(listOf("甲\t乙\n丙"), OfficeDocumentReader.read(file, DocumentFormat.Word).blocks.map { it.text })
    }

    @Test
    fun wordArchiveWithoutDocumentPartSaysSoInsteadOfReturningEmptyBody() {
        val file = zip("empty.docx", "[Content_Types].xml" to "<Types/>")
        val failure = runCatching { OfficeDocumentReader.read(file, DocumentFormat.Word) }.exceptionOrNull()
        assertTrue(
            "读不出正文时报的应当是「没有 word/document.xml」这一条：${(failure as? DocumentDecodeException)?.message}",
            failure is DocumentDecodeException && "word/document.xml" in failure.message.orEmpty(),
        )
    }

    /** 幻灯片按条目名的数字排；页码与日期占位符不算备注，标题占位符单独成一档。 */
    @Test
    fun presentationSlidesAreOrderedNumericallyAndOnlyBodyPlaceholdersBecomeNotes() {
        val file = zip(
            "a.pptx",
            "ppt/presentation.xml" to "<p:presentation/>",
            "ppt/slides/slide1.xml" to
                "<p:sld><p:cSld><p:sp><p:nvSpPr><p:nvPr><p:ph type=\"ctrTitle\"/></p:nvPr></p:nvSpPr>" +
                "<p:txBody><a:p><a:r><a:t>第一页标题</a:t></a:r></a:p></p:txBody></p:sp>" +
                "<p:sp><p:nvSpPr><p:nvPr><p:ph type=\"body\"/></p:nvPr></p:nvSpPr>" +
                "<p:txBody><a:p><a:r><a:t>要点一</a:t></a:r></a:p><a:p><a:r><a:t>要点二</a:t></a:r></a:p></p:txBody></p:sp>" +
                "</p:cSld></p:sld>",
            "ppt/slides/slide10.xml" to
                "<p:sld><p:cSld><p:sp><p:txBody><a:p><a:r><a:t>第十页</a:t></a:r></a:p></p:txBody></p:sp></p:cSld></p:sld>",
            "ppt/slides/slide2.xml" to
                "<p:sld><p:cSld><p:sp><p:txBody><a:p><a:r><a:t>第二页</a:t></a:r></a:p></p:txBody></p:sp></p:cSld></p:sld>",
            "ppt/notesSlides/notesSlide1.xml" to
                "<p:notes><p:cSld><p:sp><p:nvSpPr><p:nvPr><p:ph type=\"sldNum\"/></p:nvPr></p:nvSpPr>" +
                "<p:txBody><a:p><a:r><a:t>1</a:t></a:r></a:p></p:txBody></p:sp>" +
                "<p:sp><p:nvSpPr><p:nvPr><p:ph type=\"body\"/></p:nvPr></p:nvSpPr>" +
                "<p:txBody><a:p><a:r><a:t>讲稿</a:t></a:r></a:p></p:txBody></p:sp></p:cSld></p:notes>",
        )
        val document = OfficeDocumentReader.read(file, DocumentFormat.Presentation)
        assertEquals(
            listOf(
                DocumentBlockKind.SLIDE_TITLE to "slide 1",
                DocumentBlockKind.SLIDE_TEXT to "slide 1",
                DocumentBlockKind.SLIDE_TEXT to "slide 1",
                DocumentBlockKind.SLIDE_NOTES to "slide 1",
                DocumentBlockKind.SLIDE_TEXT to "slide 2",
                DocumentBlockKind.SLIDE_TEXT to "slide 10",
            ),
            document.blocks.map { block -> block.kind to block.section.orEmpty() },
        )
        assertEquals(3, document.slideCount)
    }

    /** 一页上都没有文字也要数进 slide_count：模型据此知道自己看到的只是有字的那些页。 */
    @Test
    fun presentationCountedSlidesIncludingTheOnesThatCarryNoText() {
        val file = zip(
            "blank.pptx",
            "ppt/presentation.xml" to "<p:presentation/>",
            "ppt/slides/slide1.xml" to "<p:sld><p:cSld><p:sp><p:txBody><a:p><a:endParaRPr/></a:p></p:txBody></p:sp></p:cSld></p:sld>",
            "ppt/slides/slide2.xml" to "<p:sld><p:cSld><p:pic/></p:cSld></p:sld>",
        )
        val document = OfficeDocumentReader.read(file, DocumentFormat.Presentation)
        assertEquals(2, document.slideCount)
        assertEquals(emptyList<DocumentBlock>(), document.blocks)
    }

    /**
     * 表名到条目的对应靠关系表的 id：把 "表2" 按名字接到 `sheet2.xml` 上就接错了。
     *
     * 这里故意让第二个表指向 `sheet10.xml`，且第一个表用相对路径、第二个用带 `xl/` 前缀的绝对写法，
     * 两种 Target 写法都得落到正确的条目。格子自己没写引用时按出现顺序补列名，补出来的是 "A" 而不是
     * "A1"：引用里没有的信息不能编出来。
     */
    @Test
    fun spreadsheetSheetsAreMappedToPartsByRelationshipIdNotByName() {
        val file = zip(
            "a.xlsx",
            "xl/workbook.xml" to
                "<workbook xmlns:r=\"x\"><sheets>" +
                "<sheet name=\"表1\" sheetId=\"1\" r:id=\"rId9\"/>" +
                "<sheet name=\"表2\" sheetId=\"2\" r:id=\"rId7\"/>" +
                "</sheets></workbook>",
            "xl/_rels/workbook.xml.rels" to
                "<Relationships xmlns=\"r\">" +
                "<Relationship Id=\"rId9\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet\" " +
                "Target=\"worksheets/sheet1.xml\"/>" +
                "<Relationship Id=\"rId7\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet\" " +
                "Target=\"/xl/worksheets/sheet10.xml\"/>" +
                "<Relationship Id=\"rId3\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/sharedStrings\" " +
                "Target=\"sharedStrings.xml\"/>" +
                "</Relationships>",
            "xl/sharedStrings.xml" to
                "<sst><si><t>项目</t></si><si><r><t>富</t></r><r><t>文本</t></r></si></sst>",
            "xl/worksheets/sheet1.xml" to
                "<worksheet><sheetData>" +
                "<row r=\"1\"><c r=\"A1\" t=\"s\"><v>0</v></c><c r=\"B1\" t=\"s\"><v>1</v></c></row>" +
                "<row r=\"2\"><c r=\"A2\"><v>42</v></c><c r=\"B2\" t=\"b\"><v>1</v></c></row>" +
                "</sheetData></worksheet>",
            "xl/worksheets/sheet10.xml" to
                "<worksheet><sheetData>" +
                "<row r=\"3\"><c t=\"inlineStr\"><is><t>没有列号的格子</t></is></c></row>" +
                "</sheetData></worksheet>",
        )
        val document = OfficeDocumentReader.read(file, DocumentFormat.Spreadsheet)
        assertEquals(listOf("表1", "表2"), document.sheetNames)
        assertEquals(
            listOf("表1" to "A1=项目 | B1=富文本", "表1" to "A2=42 | B2=TRUE", "表2" to "A=没有列号的格子"),
            document.blocks.map { block -> block.section.orEmpty() to block.text },
        )
        assertEquals(emptyList<String>(), document.emptySheets)
        assertEquals(emptyList<String>(), document.sheetsWithoutPart)
    }

    /** 空表与丢条目的表分别记账：两者都表现为「这一张表没有正文」，但续读与说明的写法不一样。 */
    @Test
    fun spreadsheetReportsEmptySheetsAndSheetsWhosePartIsMissingSeparately() {
        val file = zip(
            "gaps.xlsx",
            "xl/workbook.xml" to
                "<workbook xmlns:r=\"x\"><sheets>" +
                "<sheet name=\"有字\" sheetId=\"1\" r:id=\"rId1\"/>" +
                "<sheet name=\"空的\" sheetId=\"2\" r:id=\"rId2\"/>" +
                "<sheet name=\"缺条目\" sheetId=\"3\" r:id=\"rId3\"/>" +
                "<sheet name=\"没接上\" sheetId=\"4\" r:id=\"rId4\"/>" +
                "</sheets></workbook>",
            "xl/_rels/workbook.xml.rels" to
                "<Relationships>" +
                "<Relationship Id=\"rId1\" Type=\"t/worksheet\" Target=\"worksheets/sheet1.xml\"/>" +
                "<Relationship Id=\"rId2\" Type=\"t/worksheet\" Target=\"worksheets/sheet2.xml\"/>" +
                "<Relationship Id=\"rId3\" Type=\"t/worksheet\" Target=\"worksheets/sheet3.xml\"/>" +
                "</Relationships>",
            "xl/worksheets/sheet1.xml" to "<worksheet><sheetData><row><c r=\"A1\"><v>1</v></c></row></sheetData></worksheet>",
            "xl/worksheets/sheet2.xml" to "<worksheet><sheetData><row r=\"5\"></row></sheetData></worksheet>",
        )
        val document = OfficeDocumentReader.read(file, DocumentFormat.Spreadsheet)
        assertEquals(listOf("空的"), document.emptySheets)
        assertEquals(listOf("缺条目", "没接上"), document.sheetsWithoutPart)
        assertEquals(listOf("有字", "空的", "缺条目", "没接上"), document.sheetNames)
        assertEquals(1, document.blocks.size)
    }

    /** 公式没缓存值时格子里是空的：这一列的数量要让调用方报出去，不然模型以为表就是空的。 */
    @Test
    fun spreadsheetCountsFormulaCellsThatCarryNoCachedValue() {
        val file = zip(
            "f.xlsx",
            "xl/workbook.xml" to "<workbook xmlns:r=\"x\"><sheets><sheet name=\"S\" r:id=\"rId1\"/></sheets></workbook>",
            "xl/_rels/workbook.xml.rels" to "<Relationships><Relationship Id=\"rId1\" Type=\"t/worksheet\" Target=\"sheetData1.xml\"/></Relationships>",
            "xl/sheetData1.xml" to
                "<worksheet><sheetData>" +
                "<row r=\"1\"><c r=\"A1\"><v>1</v></c><c r=\"B1\"><f>A1*2</f></c><c r=\"C1\"><f>A1+1</f><v>3</v></c></row>" +
                "<row r=\"2\"><c r=\"A2\" t=\"s\"><v>99</v></c></row>" +
                "</sheetData></worksheet>",
        )
        val document = OfficeDocumentReader.read(file, DocumentFormat.Spreadsheet)
        assertEquals(1, document.cellsWithoutCachedValue)
        assertEquals(listOf("A1=1 | C1=3"), document.blocks.map { it.text })
    }

    /** 注音是给人看的拼音，不属于正文；共享字符串表整个读不到时不猜内容，格子按空处理。 */
    @Test
    fun spreadsheetSkipsPhoneticReadingsAndUnknownSharedStringIndexes() {
        val file = zip(
            "s.xlsx",
            "xl/workbook.xml" to "<workbook xmlns:r=\"x\"><sheets><sheet name=\"S\" r:id=\"rId1\"/></sheets></workbook>",
            "xl/_rels/workbook.xml.rels" to "<Relationships><Relationship Id=\"rId1\" Type=\"t/worksheet\" Target=\"worksheets/sheet1.xml\"/></Relationships>",
            "xl/sharedStrings.xml" to
                "<sst><si><t>行</t></si>" +
                "<si><r><t>音</t><rPh><t>いん</t></rPh></r><r><t>乐</t></r></si></sst>",
            "xl/worksheets/sheet1.xml" to
                "<worksheet><sheetData>" +
                "<row r=\"1\"><c r=\"A1\" t=\"s\"><v>0</v></c><c r=\"B1\" t=\"s\"><v>1</v></c><c r=\"C1\" t=\"s\"><v>7</v></c></row>" +
                "</sheetData></worksheet>",
        )
        val document = OfficeDocumentReader.read(file, DocumentFormat.Spreadsheet)
        assertEquals(listOf("A1=行 | B1=音乐"), document.blocks.map { it.text })
    }

    @Test
    fun sharedStringsAbsentMakesEveryTextCellEmptyWithoutInventingContent() {
        val file = zip(
            "noss.xlsx",
            "xl/workbook.xml" to "<workbook xmlns:r=\"x\"><sheets><sheet name=\"S\" r:id=\"rId1\"/></sheets></workbook>",
            "xl/_rels/workbook.xml.rels" to "<Relationships><Relationship Id=\"rId1\" Type=\"t/worksheet\" Target=\"worksheets/sheet1.xml\"/></Relationships>",
            "xl/worksheets/sheet1.xml" to
                "<worksheet><sheetData>" +
                "<row r=\"1\"><c r=\"A1\" t=\"s\"><v>0</v></c><c r=\"B1\"><v>5</v></c></row>" +
                "</sheetData></worksheet>",
        )
        val document = OfficeDocumentReader.read(file, DocumentFormat.Spreadsheet)
        assertEquals(listOf("B1=5"), document.blocks.map { it.text })
    }

    /** 列名补到 26 列以外要进第二字母区：缺列号的格子仍要有个能对上号的名字。 */
    @Test
    fun spreadsheetNamesColumnsPastTheAlphabetWhenCellsOmitTheirReference() {
        val cells = (1..27).joinToString("") { index -> "<c><v>$index</v></c>" }
        val file = zip(
            "c.xlsx",
            "xl/workbook.xml" to "<workbook xmlns:r=\"x\"><sheets><sheet name=\"S\" r:id=\"rId1\"/></sheets></workbook>",
            "xl/_rels/workbook.xml.rels" to "<Relationships><Relationship Id=\"rId1\" Type=\"t/worksheet\" Target=\"worksheets/sheet1.xml\"/></Relationships>",
            "xl/worksheets/sheet1.xml" to "<worksheet><sheetData><row r=\"1\">$cells</row></sheetData></worksheet>",
        )
        val text = OfficeDocumentReader.read(file, DocumentFormat.Spreadsheet).blocks.single().text
        assertEquals("A=1", text.substringBefore(" | "))
        assertEquals("Z=26", text.split(" | ")[25])
        assertEquals("AA=27", text.substringAfterLast(" | "))
    }

    /** 正文引用了包里的图：台账要把这张图报出来，并把落点写成正文段落用的那套名字。 */
    @Test
    fun mediaPartsInsideThePackageAreLedgeredAndAttributedToTheReferencingBody() {
        val file = zipBytes(
            "a.docx",
            "word/document.xml" to "<w:document><w:body><w:p><w:r><w:t>正文一段</w:t></w:r></w:p></w:body></w:document>".toByteArray(),
            "word/_rels/document.xml.rels" to
                (
                    "<Relationships>" +
                        "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/image\" Target=\"media/image1.png\"/>" +
                        "</Relationships>"
                    ).toByteArray(),
            "word/media/image1.png" to pngBytes(40, 20),
            "word/media/image2.png" to pngBytes(8, 8),
        )
        val media = OfficeDocumentReader.read(file, DocumentFormat.Word).media
        assertEquals(
            listOf(
                DocumentMediaRow("word/media/image1.png", "PNG", pngBytes(40, 20).size.toLong(), 40, 20, listOf("正文")),
                DocumentMediaRow("word/media/image2.png", "PNG", pngBytes(8, 8).size.toLong(), 8, 8, emptyList()),
            ),
            media.rows,
        )
        assertEquals(2, media.count)
        assertEquals(1, media.unattributed)
        // 正文段落仍然照常送出，台账不是取代正文的另一条路。
        assertEquals(listOf("正文一段"), OfficeDocumentReader.read(file, DocumentFormat.Word).blocks.map { block -> block.text })
    }

    /** 一张图被两页用到 ⇒ 一行、两个落点；同一个条目不会因为引用处多而数成两张图。 */
    @Test
    fun oneMediaPartUsedByTwoSlidesIsOneRowNamingBothPlaces() {
        val file = zipBytes(
            "a.pptx",
            "ppt/presentation.xml" to "<p:presentation/>".toByteArray(),
            "ppt/slides/slide2.xml" to "<p:sld><p:cSld><p:sp><p:txBody><a:p><a:r><a:t>第二页</a:t></a:r></a:p></p:txBody></p:sp></p:cSld></p:sld>".toByteArray(),
            "ppt/slides/slide3.xml" to "<p:sld><p:cSld><p:sp><p:txBody><a:p><a:r><a:t>第三页</a:t></a:r></a:p></p:txBody></p:sp></p:cSld></p:sld>".toByteArray(),
            "ppt/slides/_rels/slide2.xml.rels" to
                "<Relationships><Relationship Id=\"rId2\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/image\" Target=\"../media/image1.png\"/></Relationships>".toByteArray(),
            "ppt/slides/_rels/slide3.xml.rels" to
                "<Relationships><Relationship Id=\"rId2\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/image\" Target=\"../media/image1.png\"/></Relationships>".toByteArray(),
            "ppt/media/image1.png" to pngBytes(60, 30),
        )
        val media = OfficeDocumentReader.read(file, DocumentFormat.Presentation).media
        assertEquals(1, media.count)
        assertEquals(listOf("slide 2", "slide 3"), media.rows.single().usedBy)
        // 写法与正文段落的 section 同一个口径，同一份结果里「第三页」不该有两种名字。
        assertEquals(listOf("slide 2", "slide 3"), OfficeDocumentReader.read(file, DocumentFormat.Presentation).blocks.map { block -> block.section })
    }

    /**
     * 工作表里的图落在**表名**上，与正文行的 `section` 同一个写法。
     *
     * 夹具故意把两张表与两个条目的编号错开（"表1" 接 `sheet10.xml`、"表2" 接 `sheet1.xml`）：
     * 落点若按条目名里的数字猜，图就会报到另一张表上去，而表名本身在 `xl/workbook.xml` 里。
     * 接不出的条目（`sheet99.xml` 不在工作簿的表清单里）仍留在台账里，只落进 `unattributed`。
     */
    @Test
    fun spreadsheetMediaRowsNameTheSheetThatReferencesThem() {
        val file = zipBytes(
            "a.xlsx",
            "xl/workbook.xml" to
                (
                    "<workbook xmlns:r=\"x\"><sheets><sheet name=\"表1\" sheetId=\"1\" r:id=\"rId9\"/>" +
                        "<sheet name=\"表2\" sheetId=\"2\" r:id=\"rId7\"/></sheets></workbook>"
                    ).toByteArray(),
            "xl/_rels/workbook.xml.rels" to
                (
                    "<Relationships xmlns=\"r\">" +
                        "<Relationship Id=\"rId9\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet\" Target=\"worksheets/sheet10.xml\"/>" +
                        "<Relationship Id=\"rId7\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet\" Target=\"worksheets/sheet1.xml\"/>" +
                        "</Relationships>"
                    ).toByteArray(),
            "xl/worksheets/sheet10.xml" to "<worksheet><sheetData><row r=\"1\"><c r=\"A1\"><v>7</v></c></row></sheetData></worksheet>".toByteArray(),
            "xl/worksheets/sheet1.xml" to "<worksheet><sheetData><row r=\"1\"><c r=\"A1\"><v>8</v></c></row></sheetData></worksheet>".toByteArray(),
            "xl/worksheets/_rels/sheet10.xml.rels" to
                "<Relationships><Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/image\" Target=\"../media/chart1.png\"/></Relationships>".toByteArray(),
            "xl/worksheets/_rels/sheet1.xml.rels" to
                "<Relationships><Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/image\" Target=\"../media/logo.png\"/></Relationships>".toByteArray(),
            "xl/worksheets/_rels/sheet99.xml.rels" to
                "<Relationships><Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/image\" Target=\"../media/orphan.png\"/></Relationships>".toByteArray(),
            "xl/media/chart1.png" to pngBytes(20, 10),
            "xl/media/logo.png" to pngBytes(4, 4),
            "xl/media/orphan.png" to pngBytes(6, 6),
        )
        val document = OfficeDocumentReader.read(file, DocumentFormat.Spreadsheet)
        // 正文行的落点先钉住，台账的写法必须和它一致。
        assertEquals(listOf("表1" to "A1=7", "表2" to "A1=8"), document.blocks.map { block -> block.section to block.text })
        val labelsByPart = document.media.rows.associate { row -> row.part to row.usedBy }
        assertEquals(listOf("表1"), labelsByPart["xl/media/chart1.png"])
        assertEquals(listOf("表2"), labelsByPart["xl/media/logo.png"])
        // 接不上的那张仍要在账里，只是没有落点：少一行与多一个落点是两种失真。
        assertEquals(emptyList<String>(), labelsByPart["xl/media/orphan.png"])
        assertEquals(listOf("xl/media/orphan.png"), document.media.rows.filter { row -> row.usedBy.isEmpty() }.map { row -> row.part })
        assertEquals(3, document.media.count)
        assertEquals(1, document.media.unattributed)
    }

    /**
     * `TargetMode="External"` 的关系不算包里的图。
     *
     * 这类关系指向包外的地址，即便它的 `Target` 写得和包内条目同名也不能接上——把它当成「这一页放了一张图」
     * 会让台账多出一处并不存在的落点，模型照着取图就会取空。
     */
    @Test
    fun externallyTargetedRelationshipsNeitherInventARowNorAttributeOne() {
        val file = zipBytes(
            "b.pptx",
            "ppt/presentation.xml" to "<p:presentation/>".toByteArray(),
            "ppt/slides/slide1.xml" to "<p:sld><p:cSld><p:sp><p:txBody><a:p><a:r><a:t>第一页</a:t></a:r></a:p></p:txBody></p:sp></p:cSld></p:sld>".toByteArray(),
            "ppt/slides/_rels/slide1.xml.rels" to
                (
                    "<Relationships>" +
                        "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/image\" Target=\"http://example.com/logo.png\" TargetMode=\"External\"/>" +
                        "<Relationship Id=\"rId2\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/image\" Target=\"../media/logo.png\" TargetMode=\"External\"/>" +
                        "</Relationships>"
                    ).toByteArray(),
            "ppt/media/logo.png" to pngBytes(16, 16),
        )
        val media = OfficeDocumentReader.read(file, DocumentFormat.Presentation).media
        assertEquals(listOf("ppt/media/logo.png"), media.rows.map { row -> row.part })
        assertEquals(emptyList<String>(), media.rows.single().usedBy)
        // 条目在包里就仍要留账：「没人引用」与「没有图」是两件事。
        assertEquals(1, media.unattributed)
        assertEquals(1, media.count)
    }

    /**
     * 字节数取压缩包目录里的解压后大小，头部只读前 4 KiB。
     *
     * 一张带大 EXIF 缩略图的照片，SOFn 落在 4 KiB 之后——这一条读不出尺寸是设计取舍而不是 bug，
     * 但必须落进 `dimensions_unreadable` 这个数里；整份读进内存换一次尺寸不划算。
     * 条目在包里的真实字节数照旧报得出，因为它来自目录记录，不来自我们读了多少。
     */
    @Test
    fun mediaByteCountsComeFromTheEntryRecordWhileOnlyTheHeaderIsRead() {
        val padded = pngBytes(96, 64) + ByteArray(9_000) { (it % 251).toByte() }
        val file = zipBytes(
            "big.docx",
            "word/document.xml" to "<w:document><w:body><w:p><w:r><w:t>正文</w:t></w:r></w:p></w:body></w:document>".toByteArray(),
            "word/media/image1.png" to padded,
            "word/media/image2.jpg" to jpegWithLargeExif(640, 480),
        )
        val media = OfficeDocumentReader.read(file, DocumentFormat.Word).media
        val png = media.rows.first { row -> row.part == "word/media/image1.png" }
        assertEquals(padded.size.toLong(), png.bytes)
        assertEquals("PNG", png.format)
        assertEquals(96 to 64, png.widthPx to png.heightPx)
        val photo = media.rows.first { row -> row.part == "word/media/image2.jpg" }
        assertEquals(jpegWithLargeExif(640, 480).size.toLong(), photo.bytes)
        assertEquals("JPEG", photo.format)
        assertNull(photo.widthPx)
        assertEquals(1, media.dimensionsUnreadable)
        // 尾部那些字节没被当成第二个条目：台账数的是条目，不是字节。
        assertEquals(2, media.count)
    }

    @Test
    fun containersThatAreNotOfficeArchivesAreRejectedByName() {
        val file = zip("other.zip", "readme.txt" to "不是办公文档")
        val failure = runCatching { OfficeDocumentReader.read(file, DocumentFormat.Pdf) }.exceptionOrNull()
        assertNotNull(failure)
        assertTrue(
            "PDF 不该走正文解析这一条：${(failure as? DocumentDecodeException)?.message}",
            failure is DocumentDecodeException && "办公文档" in failure.message.orEmpty(),
        )
    }

    private fun zip(name: String, vararg entries: Pair<String, String>): File =
        zipBytes(name, *entries.map { (entryName, content) -> entryName to content.toByteArray() }.toTypedArray())

    /** 媒体条目是二进制，夹具按真文件的写法只写一个能读出格式与宽高的头部。 */
    private fun zipBytes(name: String, vararg entries: Pair<String, ByteArray>): File {
        val file = File(folder.root, name)
        ZipOutputStream(FileOutputStream(file)).use { out ->
            entries.forEach { (entryName, content) ->
                out.putNextEntry(ZipEntry(entryName))
                out.write(content)
                out.closeEntry()
            }
        }
        return file
    }

    private fun pngBytes(width: Int, height: Int): ByteArray {
        val bytes = ByteArray(41)
        byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte()).copyInto(bytes, 0)
        byteArrayOf(0x0d, 0x0a, 0x1a, 0x0a).copyInto(bytes, 4)
        bytes.putBigEndian(8, 13)
        bytes[12] = 'I'.code.toByte()
        bytes[13] = 'H'.code.toByte()
        bytes[14] = 'D'.code.toByte()
        bytes[15] = 'R'.code.toByte()
        bytes.putBigEndian(16, width)
        bytes.putBigEndian(20, height)
        bytes[24] = 8
        bytes[25] = 6
        return bytes
    }

    /** 真相机的写法：APP1 里塞几 KB 的 EXIF 缩略图，SOFn 因此排在很后面。 */
    private fun jpegWithLargeExif(width: Int, height: Int): ByteArray {
        val exifLength = 5_002
        val segment = byteArrayOf(
            0xFF.toByte(), 0xC0.toByte(), 0x00, 0x11, 0x08,
            (height ushr 8).toByte(), height.toByte(),
            (width ushr 8).toByte(), width.toByte(), 0x03,
        ) + ByteArray(12)
        return byteArrayOf(
            0xFF.toByte(), 0xD8.toByte(),
            0xFF.toByte(), 0xE1.toByte(), (exifLength ushr 8).toByte(), exifLength.toByte(),
        ) + ByteArray(exifLength - 2) + segment
    }

    private fun ByteArray.putBigEndian(offset: Int, value: Int) {
        this[offset] = (value ushr 24).toByte()
        this[offset + 1] = (value ushr 16).toByte()
        this[offset + 2] = (value ushr 8).toByte()
        this[offset + 3] = value.toByte()
    }
}
