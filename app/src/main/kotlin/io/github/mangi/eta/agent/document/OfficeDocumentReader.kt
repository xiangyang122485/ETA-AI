package io.github.mangi.eta.agent.document

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipFile
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory

/** 文档里的一段正文：一个段落、一行表格或一页幻灯片上的一块文字。 */
internal data class DocumentBlock(
    val kind: String,
    val section: String?,
    val text: String,
)

internal object DocumentBlockKind {
    const val PARAGRAPH = "paragraph"
    const val HEADING = "heading"
    const val TABLE_ROW = "table_row"
    const val SLIDE_TITLE = "slide_title"
    const val SLIDE_TEXT = "slide_text"
    const val SLIDE_NOTES = "slide_notes"
    const val SHEET_ROW = "sheet_row"
}

internal class DocumentDecodeException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * 一份已经收好的办公文档正文。
 *
 * [blocksCapped] 为真时段落数只算到停下的那一处，是下界而不是整份文档的段数；这一条由调用方
 * 写进结果，不能让模型把下界当成总数。
 */
internal data class OfficeDocument(
    val blocks: List<DocumentBlock>,
    val blocksCapped: Boolean,
    val nameScanCapped: Boolean,
    val slideCount: Int = 0,
    val sheetNames: List<String> = emptyList(),
    val emptySheets: List<String> = emptyList(),
    val sheetsWithoutPart: List<String> = emptyList(),
    val cellsWithoutCachedValue: Int = 0,
    val media: DocumentMediaInventory = DocumentMediaPlan.inventory(emptyList()),
)

/**
 * 把 Word、PPT、Excel 的包读成按文档顺序排的段落列表。
 *
 * 三条路做的是同一件事：从压缩包里取正文条目，按 OOXML 的元素名收成文本。不渲染、不还原版式，
 * 也不读图片与图表里的文字——读不到的部分由调用方写成说明交出去。
 *
 * 元素名与属性名都按"去掉前缀后的本地名"匹配：`w:`、`a:`、`r:` 这些前缀是文档自己声明的命名空间
 * 别名，不同生成器用的别名不一定相同，本地名才是稳定的一半。
 */
internal object OfficeDocumentReader {

    fun read(file: File, format: DocumentFormat): OfficeDocument = try {
        ZipFile(file).use { zip ->
            when (format) {
                DocumentFormat.Word -> readWord(zip)
                DocumentFormat.Presentation -> readPresentation(zip)
                DocumentFormat.Spreadsheet -> readSpreadsheet(zip)
                else -> throw DocumentDecodeException("这个容器不是按条目存正文的办公文档")
            }
        }
    } catch (failure: DocumentDecodeException) {
        throw failure
    } catch (failure: Exception) {
        throw DocumentDecodeException(
            "正文解析失败：${failure.message ?: failure.javaClass.simpleName}",
            failure,
        )
    }

    private fun readWord(zip: ZipFile): OfficeDocument {
        val blocks = mutableListOf<DocumentBlock>()
        val body = DocumentPlan.openEntry(zip, "word/document.xml")
            ?: throw DocumentDecodeException("压缩包里条目齐全，但没有 word/document.xml，这份文件不含可读正文")
        var capped = false
        body.use { input ->
            val parser = newParser(input)
            var paragraph = StringBuilder()
            var cell = StringBuilder()
            var rowCells: MutableList<String>? = null
            var tableIndex = 0
            var inTable = 0
            var inParagraph = false
            var styleId: String? = null
            var outlineLevel = -1
            var leaf = ""
            while (parser.next() != XmlPullParser.END_DOCUMENT) {
                when (parser.eventType) {
                    XmlPullParser.START_TAG -> {
                        leaf = localName(parser.name)
                        when (leaf) {
                            "tbl" -> {
                                inTable += 1
                                tableIndex += 1
                            }

                            "tr" -> rowCells = mutableListOf()
                            "tc" -> cell = StringBuilder()
                            "p" -> {
                                inParagraph = true
                                paragraph = StringBuilder()
                                styleId = null
                                outlineLevel = -1
                            }

                            "pStyle" -> styleId = attr(parser, "val")
                            "outlineLvl" -> outlineLevel = attr(parser, "val")?.toIntOrNull() ?: -1
                            "tab" -> if (inParagraph) paragraph.append('\t')
                            "br", "cr" -> if (inParagraph) paragraph.append('\n')
                        }
                    }

                    XmlPullParser.TEXT -> if (leaf == "t") paragraph.append(parser.text)

                    XmlPullParser.END_TAG -> when (localName(parser.name)) {
                        "p" -> {
                            inParagraph = false
                            val text = paragraph.toString().trim()
                            if (text.isNotEmpty()) {
                                if (inTable > 0) {
                                    if (cell.isNotEmpty()) cell.append('\n')
                                    cell.append(text)
                                } else if (!emit(blocks, DocumentBlock(headingKind(styleId, outlineLevel), null, text))) {
                                    capped = true
                                    break
                                }
                            }
                        }

                        "tc" -> rowCells?.add(cell.toString().trim())
                        "tr" -> {
                            val cells = rowCells?.filter { value -> value.isNotEmpty() }.orEmpty()
                            if (cells.isNotEmpty() &&
                                !emit(blocks, DocumentBlock(DocumentBlockKind.TABLE_ROW, "table $tableIndex", cells.joinToString(" | ")))
                            ) {
                                capped = true
                                break
                            }
                            rowCells = null
                        }

                        "tbl" -> inTable = (inTable - 1).coerceAtLeast(0)
                    }
                }
            }
        }
        val scan = DocumentPlan.entryNames(zip)
        return OfficeDocument(
            blocks = blocks,
            blocksCapped = capped,
            nameScanCapped = scan.capped,
            media = readMedia(zip, scan.names, emptyMap()),
        )
    }

    private fun readPresentation(zip: ZipFile): OfficeDocument {
        val scan = DocumentPlan.entryNames(zip)
        val slides = scan.names
            .mapNotNull { name -> SLIDE_ENTRY.matchEntire(name)?.groupValues?.get(1)?.toIntOrNull() }
            .sorted()
        val notesSlides = scan.names
            .mapNotNull { name -> NOTES_ENTRY.matchEntire(name)?.groupValues?.get(1)?.toIntOrNull() }
            .toSet()
        val blocks = mutableListOf<DocumentBlock>()
        var capped = false
        for (number in slides) {
            DocumentPlan.openEntry(zip, "ppt/slides/slide$number.xml")?.use { input ->
                readSlide(newParser(input), number) { block ->
                    if (blocks.size < DocumentPlan.MAX_DOCUMENT_BLOCKS) {
                        blocks += block
                        true
                    } else {
                        capped = true
                        false
                    }
                }
            }
            if (capped) break
            if (number in notesSlides) {
                DocumentPlan.openEntry(zip, "ppt/notesSlides/notesSlide$number.xml")?.use { input ->
                    readNotes(newParser(input), number) { block ->
                        if (blocks.size < DocumentPlan.MAX_DOCUMENT_BLOCKS) {
                            blocks += block
                            true
                        } else {
                            capped = true
                            false
                        }
                    }
                }
                if (capped) break
            }
        }
        return OfficeDocument(
            blocks = blocks,
            blocksCapped = capped,
            nameScanCapped = scan.capped,
            slideCount = slides.size,
            media = readMedia(zip, scan.names, emptyMap()),
        )
    }

    /** 一页幻灯片：标题占位符里的段落单独成一档，其余文字按出现顺序收。 */
    private fun readSlide(parser: XmlPullParser, number: Int, emit: (DocumentBlock) -> Boolean) {
        var shapeIsTitle = false
        var paragraph = StringBuilder()
        var inParagraph = false
        var leaf = ""
        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            when (parser.eventType) {
                XmlPullParser.START_TAG -> {
                    leaf = localName(parser.name)
                    when (leaf) {
                        "sp" -> shapeIsTitle = false
                        "ph" -> {
                            val type = attr(parser, "type").orEmpty()
                            shapeIsTitle = type == "title" || type == "ctrTitle"
                        }

                        "p" -> {
                            inParagraph = true
                            paragraph = StringBuilder()
                        }

                        "br" -> if (inParagraph) paragraph.append('\n')
                    }
                }

                XmlPullParser.TEXT -> if (leaf == "t") paragraph.append(parser.text)

                XmlPullParser.END_TAG -> if (localName(parser.name) == "p") {
                    inParagraph = false
                    val text = paragraph.toString().trim()
                    if (text.isNotEmpty()) {
                        val kind = if (shapeIsTitle) DocumentBlockKind.SLIDE_TITLE else DocumentBlockKind.SLIDE_TEXT
                        if (!emit(DocumentBlock(kind, "slide $number", text))) return
                    }
                }
            }
        }
    }

    /** 备注页：只收备注占位符里的段落；页码与日期那一类占位符不算备注。 */
    private fun readNotes(parser: XmlPullParser, number: Int, emit: (DocumentBlock) -> Boolean) {
        var shapeIsNotes = false
        var paragraph = StringBuilder()
        var inParagraph = false
        var leaf = ""
        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            when (parser.eventType) {
                XmlPullParser.START_TAG -> {
                    leaf = localName(parser.name)
                    when (leaf) {
                        "sp" -> shapeIsNotes = false
                        "ph" -> shapeIsNotes = attr(parser, "type") == "body"
                        "p" -> {
                            inParagraph = true
                            paragraph = StringBuilder()
                        }

                        "br" -> if (inParagraph) paragraph.append('\n')
                    }
                }

                XmlPullParser.TEXT -> if (leaf == "t") paragraph.append(parser.text)

                XmlPullParser.END_TAG -> if (localName(parser.name) == "p") {
                    inParagraph = false
                    val text = paragraph.toString().trim()
                    if (shapeIsNotes && text.isNotEmpty()) {
                        if (!emit(DocumentBlock(DocumentBlockKind.SLIDE_NOTES, "slide $number", text))) return
                    }
                }
            }
        }
    }

    private fun readSpreadsheet(zip: ZipFile): OfficeDocument {
        val sheetOrder = parseSheetNames(DocumentPlan.readEntry(zip, "xl/workbook.xml"))
        val targets = parseWorkbookTargets(zip)
        val shared = parseSharedStrings(zip)
        val blocks = mutableListOf<DocumentBlock>()
        val emptySheets = mutableListOf<String>()
        val sheetsWithoutPart = mutableListOf<String>()
        var cellsWithoutCachedValue = 0
        var capped = false
        for (name in sheetOrder) {
            val entry = targets[name]
            val input = entry?.let { DocumentPlan.openEntry(zip, it) }
            if (input == null) {
                sheetsWithoutPart += name
                continue
            }
            val before = blocks.size
            input.use { stream ->
                cellsWithoutCachedValue += readSheet(newParser(stream), name, shared) { block ->
                    if (blocks.size < DocumentPlan.MAX_DOCUMENT_BLOCKS) {
                        blocks += block
                        true
                    } else {
                        capped = true
                        false
                    }
                }
            }
            if (blocks.size == before) emptySheets += name
            if (capped) break
        }
        val scan = DocumentPlan.entryNames(zip)
        return OfficeDocument(
            blocks = blocks,
            blocksCapped = capped,
            nameScanCapped = scan.capped,
            sheetNames = sheetOrder,
            emptySheets = emptySheets,
            sheetsWithoutPart = sheetsWithoutPart,
            cellsWithoutCachedValue = cellsWithoutCachedValue,
            media = readMedia(zip, scan.names, sheetNamesByPart(sheetOrder, targets)),
        )
    }

    /** 一张工作表：一行一条记录。空行跳过，但行号留在正文里，缺的行因此看得见。 */
    private fun readSheet(
        parser: XmlPullParser,
        sheetName: String,
        shared: List<String>,
        emit: (DocumentBlock) -> Boolean,
    ): Int {
        var cellsWithoutCachedValue = 0
        val row = mutableListOf<String>()
        var cellRef = ""
        var cellType = ""
        var value = StringBuilder()
        var inline = StringBuilder()
        var hasValue = false
        var hasFormula = false
        var inInline = false
        var leaf = ""
        var column = 0
        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            when (parser.eventType) {
                XmlPullParser.START_TAG -> {
                    leaf = localName(parser.name)
                    when (leaf) {
                        "row" -> {
                            row.clear()
                            column = 0
                        }

                        "c" -> {
                            value = StringBuilder()
                            inline = StringBuilder()
                            hasValue = false
                            hasFormula = false
                            inInline = false
                            cellType = attr(parser, "t").orEmpty()
                            cellRef = attr(parser, "r").orEmpty()
                            column += 1
                        }

                        "v" -> hasValue = true
                        "f" -> hasFormula = true
                        "is" -> inInline = true
                    }
                }

                XmlPullParser.TEXT -> when (leaf) {
                    "v" -> value.append(parser.text)
                    "t" -> if (inInline) inline.append(parser.text)
                }

                XmlPullParser.END_TAG -> when (localName(parser.name)) {
                    "c" -> {
                        val text = cellText(cellType, value.toString(), inline.toString(), shared)
                        if (text.isNotEmpty()) {
                            row += "${cellRef.ifEmpty { columnName(column) }}=$text"
                        } else if (hasFormula && !hasValue) {
                            cellsWithoutCachedValue += 1
                        }
                    }

                    "row" -> if (row.isNotEmpty() &&
                        !emit(DocumentBlock(DocumentBlockKind.SHEET_ROW, sheetName, row.joinToString(" | ")))
                    ) {
                        return cellsWithoutCachedValue
                    }
                }
            }
        }
        return cellsWithoutCachedValue
    }

    /** 共享字符串表：`si` 里可能有多个富文本片段，全部拼上；`rPh` 是注音，不进正文。 */
    private fun parseSharedStrings(zip: ZipFile): List<String> {
        val input = DocumentPlan.openEntry(zip, "xl/sharedStrings.xml") ?: return emptyList()
        val out = mutableListOf<String>()
        input.use { stream ->
            val parser = newParser(stream)
            var current: StringBuilder? = null
            var inPhonetic = false
            var leaf = ""
            while (parser.next() != XmlPullParser.END_DOCUMENT) {
                when (parser.eventType) {
                    XmlPullParser.START_TAG -> {
                        leaf = localName(parser.name)
                        when (leaf) {
                            "si" -> current = StringBuilder()
                            "rPh" -> inPhonetic = true
                        }
                    }

                    XmlPullParser.TEXT -> if (!inPhonetic && leaf == "t") current?.append(parser.text)

                    XmlPullParser.END_TAG -> when (val name = localName(parser.name)) {
                        "si" -> {
                            out += current?.toString().orEmpty()
                            current = null
                        }

                        "rPh" -> inPhonetic = false
                        "t" -> leaf = ""
                    }
                }
            }
        }
        return out
    }

    private fun parseSheetNames(workbook: ByteArray): List<String> {
        val parser = newParser(workbook.inputStream())
        val names = mutableListOf<String>()
        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            if (parser.eventType == XmlPullParser.START_TAG && localName(parser.name) == "sheet") {
                attr(parser, "name")?.let { names += it }
            }
        }
        return names
    }

    /**
     * 表名到包内条目的对应关系。
     *
     * 工作表写的是 `r:id`，关系表写的也是 id，两边靠 id 接起来；按名猜条目会把
     * "Sheet2" 接到 `sheet10.xml` 上（数字排序与文件序号不是一回事）。
     */
    private fun parseWorkbookTargets(zip: ZipFile): Map<String, String> {
        val relsInput = DocumentPlan.openEntry(zip, "xl/_rels/workbook.xml.rels") ?: return emptyMap()
        val byId = mutableMapOf<String, String>()
        relsInput.use { stream ->
            val parser = newParser(stream)
            while (parser.next() != XmlPullParser.END_DOCUMENT) {
                if (parser.eventType != XmlPullParser.START_TAG || localName(parser.name) != "Relationship") continue
                val id = attr(parser, "Id") ?: continue
                val type = attr(parser, "Type").orEmpty()
                val target = attr(parser, "Target") ?: continue
                if (type.endsWith("/worksheet")) byId[id] = normalizeTarget(target)
            }
        }
        val parser = newParser(DocumentPlan.readEntry(zip, "xl/workbook.xml").inputStream())
        val out = mutableMapOf<String, String>()
        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            if (parser.eventType != XmlPullParser.START_TAG || localName(parser.name) != "sheet") continue
            val name = attr(parser, "name") ?: continue
            val target = attr(parser, "id")?.let { byId[it] }
            if (target != null) out[name] = target
        }
        return out
    }

    /** 关系表里的 Target 可能是 `worksheets/sheet1.xml`（相对 xl/），也可能写成 `/xl/worksheets/sheet1.xml`。 */
    private fun normalizeTarget(target: String): String {
        val trimmed = target.removePrefix("/")
        return if (trimmed.startsWith("xl/")) trimmed else "xl/$trimmed"
    }

    /**
     * 单元格取值：`t` 属性决定 `<v>` 里存的是哪种东西。
     *
     * `s` 是共享字符串表的下标；下标越界就当空——表本身读不到时不猜内容。
     */
    private fun cellText(type: String, raw: String, inline: String, shared: List<String>): String = when (type) {
        "s" -> raw.toIntOrNull()?.let { index -> shared.getOrNull(index) }.orEmpty()
        "inlineStr" -> inline
        "b" -> when (raw) {
            "1" -> "TRUE"
            "0" -> "FALSE"
            else -> raw
        }

        else -> raw
    }

    /** 单元格没写列号时按出现顺序补一个列名：A、B、…、Z、AA。 */
    private fun columnName(index: Int): String {
        var remaining = index
        val builder = StringBuilder()
        while (remaining > 0) {
            builder.insert(0, 'A' + (remaining - 1) % 26)
            remaining = (remaining - 1) / 26
        }
        return builder.toString()
    }

    private fun headingKind(styleId: String?, outlineLevel: Int): String {
        val style = styleId.orEmpty()
        val looksLikeHeading = style.startsWith("Heading", ignoreCase = true) ||
            style.equals("Title", ignoreCase = true) ||
            style.equals("TT", ignoreCase = true)
        return if (outlineLevel in 0..8 || looksLikeHeading) DocumentBlockKind.HEADING else DocumentBlockKind.PARAGRAPH
    }

    /** 收满上限就返回 false，让调用方带着"没数完"停手。 */
    private fun emit(blocks: MutableList<DocumentBlock>, block: DocumentBlock): Boolean {
        if (blocks.size >= DocumentPlan.MAX_DOCUMENT_BLOCKS) return false
        blocks += block
        return true
    }

    /**
     * 工作表条目到表名：媒体台账的落点要用表名，和正文行的 `section` 同一个写法。
     *
     * 方向是从 [parseWorkbookTargets]（表名→条目）反过来，因此只包含接得上条目的表；
     * 同一个条目被两张表指向时取 sheetOrder 里靠前的那个名字——这种包本来就不合规，
     * 这里要的不是裁决，而是别让台账里的落点随散列顺序变。
     */
    private fun sheetNamesByPart(sheetOrder: List<String>, targets: Map<String, String>): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        sheetOrder.forEach { name -> targets[name]?.let { part -> out.putIfAbsent(part, name) } }
        return out
    }

    /**
     * 包内媒体台账：条目名里挑出 `<容器>/media/` 下的条目，按字节头认格式，引用处从各正文部分的关系表接过来。
     *
     * 只读每个媒体条目的开头 [DocumentMediaPlan.MEDIA_HEADER_BYTES] 字节——尺寸本来就在头部，
     * 一张几 MB 的照片不需要整份读进内存；条目的解压后字节数直接取压缩包目录里的记录。
     *
     * [sheetLabels] 只在工作表这一族里用到：`xl/worksheets/sheet1.xml` 这种条目名不是给人看的落点，
     * 正文行的 `section` 用的是表名，台账也必须是表名，否则两边写法不一致（见 [mediaUsage]）。
     */
    private fun readMedia(
        zip: ZipFile,
        names: List<String>,
        sheetLabels: Map<String, String>,
    ): DocumentMediaInventory {
        val usage = mediaUsage(zip, names, sheetLabels)
        val sources = names.filter { name -> DocumentMediaPlan.isMediaPart(name) }.map { name ->
            val entry = zip.getEntry(name)
            DocumentMediaSource(
                part = name,
                bytes = entry?.size?.coerceAtLeast(0L) ?: 0L,
                header = entry?.let { readPrefix(zip, it) } ?: ByteArray(0),
                usedBy = usage[name]?.toList().orEmpty(),
            )
        }
        return DocumentMediaPlan.inventory(sources)
    }

    private fun readPrefix(zip: ZipFile, entry: java.util.zip.ZipEntry): ByteArray =
        zip.getInputStream(entry).use { input ->
            val buffer = ByteArray(DocumentMediaPlan.MEDIA_HEADER_BYTES)
            var filled = 0
            while (filled < buffer.size) {
                val read = input.read(buffer, filled, buffer.size - filled)
                if (read < 0) break
                filled += read
            }
            buffer.copyOf(filled)
        }

    /**
     * 每个媒体条目被哪些正文部分引用：一趟关系表，标签取引用方，不取媒体条目自己的名字。
     *
     * `TargetMode="External"` 的关系指向包外的地址，包里没有对应的字节，因此不登记——
     * 把它算成"包内的一张图"会让台账凭空多一张。同一个条目被同一处引用多次只记一个标签：
     * 「第 3 页」说的是什么地方，不该因为那页放了两遍就变成两个落点。
     *
     * 工作表的关系表在 [DocumentMediaPlan.consumerLabel] 里没有条目：表名是从属关系而不是条目名，
     * 只有 `xl/workbook.xml` 配 `xl/_rels/workbook.xml.rels` 才接得出来（按数字猜会把 "Sheet2" 接到
     * `sheet10.xml`）。所以这一族的落点用 [sheetLabels] 补，补出来的正是正文行 `section` 里那个名字。
     */
    private fun mediaUsage(
        zip: ZipFile,
        names: List<String>,
        sheetLabels: Map<String, String>,
    ): Map<String, LinkedHashSet<String>> {
        val usage = LinkedHashMap<String, LinkedHashSet<String>>()
        names.filter { name -> name.endsWith(".rels") }.forEach { relsName ->
            val consumer = DocumentMediaPlan.relsConsumer(relsName)
            val label = DocumentMediaPlan.consumerLabel(consumer) ?: sheetLabels[consumer] ?: return@forEach
            DocumentPlan.openEntry(zip, relsName)?.use { input ->
                val parser = newParser(input)
                while (parser.next() != XmlPullParser.END_DOCUMENT) {
                    if (parser.eventType != XmlPullParser.START_TAG || localName(parser.name) != "Relationship") continue
                    if (attr(parser, "TargetMode")?.equals("External", ignoreCase = true) == true) continue
                    if (!localName(attr(parser, "Type").orEmpty()).endsWith("image")) continue
                    val target = attr(parser, "Target").orEmpty()
                    val part = DocumentMediaPlan.resolveTarget(consumer, target) ?: continue
                    if (!DocumentMediaPlan.isMediaPart(part)) continue
                    usage.getOrPut(part) { linkedSetOf() } += label
                }
            }
        }
        return usage
    }

    private fun newParser(input: InputStream): XmlPullParser {
        val parser = XmlPullParserFactory.newInstance().newPullParser()
        parser.setInput(input, null)
        return parser
    }

    /** 去掉命名空间前缀的本地名。 */
    private fun localName(name: String): String = name.substringAfterLast(':')

    /**
     * 按本地名取属性：同一个元素上的属性可能一半带前缀、一半不带，
     * 所以逐条比本地名，而不是拼一个猜出来的前缀。
     */
    private fun attr(parser: XmlPullParser, name: String): String? {
        for (index in 0 until parser.attributeCount) {
            if (localName(parser.getAttributeName(index)) == name) return parser.getAttributeValue(index)
        }
        return null
    }

    private val SLIDE_ENTRY = Regex("ppt/slides/slide(\\d+)\\.xml")
    private val NOTES_ENTRY = Regex("ppt/notesSlides/notesSlide(\\d+)\\.xml")
}
