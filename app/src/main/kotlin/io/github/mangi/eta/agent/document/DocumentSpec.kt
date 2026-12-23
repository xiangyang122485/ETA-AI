package io.github.mangi.eta.agent.document

import java.io.IOException
import kotlin.math.roundToInt
import org.json.JSONArray
import org.json.JSONObject

/** 生成哪一类容器：扩展名与容器一一对应，写出去的字节头与这里选的那一种一致。 */
internal enum class DocumentWriteFormat(val extension: String) {
    Docx("docx"),
    Pptx("pptx"),
    Xlsx("xlsx"),
    Pdf("pdf"),
}

/**
 * 正文块：四种容器都能表达的最低集合。
 *
 * 每种容器拿到的只是同一份内容在自己的排版规则里的落法，因此同一段内容换成 pptx 或 pdf 不会丢字。
 */
internal sealed interface DocumentNode {
    data class Heading(val level: Int, val text: String) : DocumentNode

    data class Paragraph(val text: String) : DocumentNode

    /** [ordered] 为真按序号排；[level] 是缩进层级，从 0 起。 */
    data class Bullets(val ordered: Boolean, val level: Int, val items: List<String>) : DocumentNode

    data class Table(val columns: List<String>, val rows: List<List<String>>) : DocumentNode

    data class Quote(val text: String) : DocumentNode

    data class Code(val text: String) : DocumentNode

    /** 一张图：参数里只有路径与尺寸要求，字节由调用方在那条文件通道上取回并交 [DocumentImagePlan] 量过。 */
    data class Image(val request: ImageRequest) : DocumentNode

    data object PageBreak : DocumentNode
}

internal data class SlideSpec(
    val title: String,
    val subtitle: String?,
    val bullets: List<String>,
    val notes: String?,
    val image: ImageRequest?,
)

/**
 * 图片在这一份容器里的版面：包内条目前缀与可排定的宽高（毫米）。
 *
 * [partPrefix] 对 PDF 是空串——它没有包内条目，图直接画进页面。
 */
internal data class ImageLayout(
    val partPrefix: String,
    val contentWidthMm: Double,
    val contentHeightMm: Double,
)

internal data class SheetSpec(
    val name: String,
    val columns: List<String>,
    val rows: List<List<String>>,
    val freezeHeader: Boolean,
)

internal data class PageSpec(
    val size: String,
    val marginMillimetres: Int,
    val landscape: Boolean,
)

/** 已经按横排定好的纸张长短边与页边距，单位毫米；正文可用区域由这两个值减出来。 */
internal data class PaperSize(
    val widthMillimetres: Double,
    val heightMillimetres: Double,
    val marginMillimetres: Double = 0.0,
) {
    val contentWidthMillimetres: Double get() = (widthMillimetres - 2 * marginMillimetres).coerceAtLeast(1.0)

    val contentHeightMillimetres: Double get() = (heightMillimetres - 2 * marginMillimetres).coerceAtLeast(1.0)
}

/** 一次生成的完整规格：路径已经补全扩展名，内容已经过校验。 */
internal data class DocumentWriteSpec(
    val format: DocumentWriteFormat,
    val path: String,
    val title: String,
    val subtitle: String?,
    val author: String?,
    val nodes: List<DocumentNode>,
    val slides: List<SlideSpec>,
    val sheets: List<SheetSpec>,
    val page: PageSpec,
    val overwrite: Boolean,
)

internal class DocumentSpecException(
    val code: String,
    message: String,
) : IOException(message)

/**
 * 生成文档的规则层：定档、校验、把参数收成规格。
 *
 * 与 [DocumentPlan] 同一套立场：这一层不碰 Android 类型、不写字节，所以每条上限都能离机逐条测；
 * 目录里写出的取值范围与这里的常量共用同一份出处。
 */
internal object DocumentWritePlan {
    const val MAX_TITLE_CHARS = 200
    const val MAX_SUBTITLE_CHARS = 400
    const val MAX_AUTHOR_CHARS = 100

    const val MAX_BLOCKS = 200
    const val MAX_BLOCK_CHARS = 8_000

    /** 一次调用交进来的文字合计上限，按字符数算。 */
    const val MAX_TOTAL_CHARS = 200_000

    const val MAX_SLIDES = 100
    const val MAX_SHEETS = 30
    const val MAX_SHEET_ROWS = 2_000
    const val MAX_TABLE_ROWS = 500

    /** 列数上限：再宽的表在 A4 横排也放不下，先分组比塞进一格更读得清。 */
    const val MAX_TABLE_COLUMNS = 40
    const val MAX_CELL_CHARS = 4_000
    const val MAX_LIST_ITEMS = 500
    const val MAX_NOTES_CHARS = 4_000

    /** 标题层级与列表缩进共用的最大深度。 */
    const val MAX_OUTLINE_DEPTH = 4

    /** 成品字节上限：与读取侧同档，超过就退回，不给半份文件。 */
    const val MAX_OUTPUT_BYTES = 64L * 1024 * 1024

    /** PDF 页数上限：排版按内容自然分页，触顶就报「内容超出」而不是悄悄截断。 */
    const val MAX_PDF_PAGES = 200

    val PAGE_SIZES = setOf("a4", "letter", "a5")

    /**
     * 正文块允许的形态：目录里的 `enum` 与这里报错时列出的可用值是同一份，不认识的那一支也念它。
     *
     * `list` 与 `pagebreak` 作为别名继续接受，但不进这一张表——目录让模型只填一种写法，
     * 两条口都在实现里读得回来，就不会出现「说明列了七种、报错说八种」。
     */
    val BLOCK_TYPES = listOf("heading", "paragraph", "bullets", "numbered", "table", "quote", "code", "image", "page_break")

    /**
     * 纸张尺寸只按毫米存这一张表。
     *
     * DOCX 把同一个值换算成缇、PDF 换算成点：两处若各存一份，页面边界与分页位置就会在两种容器里
     * 对不上，而差多少从文件里看不出来。
     */
    val PAPER_SIZES: Map<String, PaperSize> = mapOf(
        "a4" to PaperSize(210.0, 297.0),
        "letter" to PaperSize(215.9, 279.4),
        "a5" to PaperSize(148.0, 210.0),
    )

    fun formatOf(format: String?, path: String): DocumentWriteFormat {
        val fromFormat = format?.trim()?.lowercase()?.takeIf { it.isNotBlank() }
        val extension = path.trim().substringAfterLast('.', "").lowercase()
        val fromPath = DocumentWriteFormat.entries.firstOrNull { it.extension == extension }
        return when {
            fromFormat != null && fromPath != null && fromFormat != fromPath.extension -> throw DocumentSpecException(
                "WRITE_FORMAT_MISMATCH",
                "format=$format 与路径的扩展名 .$extension 不一致；两者取其一即可。",
            )

            fromFormat != null -> DocumentWriteFormat.entries.firstOrNull { it.extension == fromFormat }
                ?: throw DocumentSpecException(
                    "WRITE_FORMAT_UNSUPPORTED",
                    "format 只能是 ${DocumentWriteFormat.entries.joinToString("、") { it.extension }}。",
                )

            fromPath != null -> fromPath
            else -> throw DocumentSpecException(
                "WRITE_FORMAT_UNKNOWN",
                "既没给 format，路径也没有可识别的扩展名；请写 .docx、.pptx、.xlsx 或 .pdf。",
            )
        }
    }

    /** 只给了不含扩展名的路径时补上容器后缀；已经带对的扩展名不动。 */
    fun resolvePath(rawPath: String, format: DocumentWriteFormat): String {
        val path = rawPath.trim().removePrefix("file://")
        if (path.isEmpty()) throw DocumentSpecException("WRITE_PATH_EMPTY", "path 不能为空")
        if ("://" in path) {
            throw DocumentSpecException(
                "WRITE_PATH_DENIED",
                "生成文档只接受文件系统绝对路径，不接受 content 或 doc URI。",
            )
        }
        if (!path.startsWith("/")) throw DocumentSpecException("WRITE_PATH_DENIED", "path 必须是绝对路径")
        if (path.endsWith("/")) throw DocumentSpecException("WRITE_PATH_DENIED", "path 必须指向文件而不是目录")
        return if (path.substringAfterLast('.', "").lowercase() == format.extension) path else "$path.${format.extension}"
    }

    fun parse(args: JSONObject): DocumentWriteSpec {
        val format = formatOf(args.optString("format").takeIf { it.isNotBlank() }, args.optString("path"))
        val spec = DocumentWriteSpec(
            format = format,
            path = resolvePath(args.optString("path"), format),
            title = trimmed(args, "title", MAX_TITLE_CHARS).orEmpty(),
            subtitle = trimmed(args, "subtitle", MAX_SUBTITLE_CHARS),
            author = trimmed(args, "author", MAX_AUTHOR_CHARS),
            nodes = parseNodes(args.optJSONArray("blocks")),
            slides = parseSlides(args.optJSONArray("slides")),
            sheets = parseSheets(args.optJSONArray("sheets")),
            page = parsePage(args.optJSONObject("page")),
            overwrite = args.optBoolean("overwrite", false),
        )
        requireContent(spec)
        checkTotalChars(spec)
        rejectImagesOutsideContainers(spec)
        return spec
    }

    /**
     * 图片只进 docx、pptx、pdf 三种容器；xlsx 这一支明确拒绝。
     *
     * 拒绝而不是忽略：工作表里嵌图要另一套绘图关系表，这一版没有做——静默跳过会让模型以为盘上有图，
     * 而 `verification.parsed` 只核正文，核不出少了两张图。
     */
    private fun rejectImagesOutsideContainers(spec: DocumentWriteSpec) {
        if (spec.format != DocumentWriteFormat.Xlsx) return
        val paths = allImageRequests(spec).map { it.path }
        if (paths.isEmpty()) return
        throw DocumentSpecException(
            "WRITE_IMAGE_CONTAINER_UNSUPPORTED",
            "xlsx 这一版不嵌图片：这次给了 ${paths.size} 处（${paths.joinToString("；")}）。" +
                "请把图文一起交给 docx 或 pdf，或者单独用 write_file 把图片放到别的名字下。" +
                "本次一个字节都没写。",
        )
    }

    /** 这次调用里出现过的全部图片请求（含容器不收的那些）：只用于拒绝与点名。 */
    private fun allImageRequests(spec: DocumentWriteSpec): List<ImageRequest> =
        spec.nodes.filterIsInstance<DocumentNode.Image>().map { it.request } + spec.slides.mapNotNull { it.image }

    /**
     * 这份容器真会写进去的图，按出现先后排；**写法**全同的两处只列一次。
     *
     * 与 [shapeNotes] 同一条取舍：PPTX 只认 slides、DOCX 与 PDF 只认 blocks，
     * 把另一支的图也绑进字节就是凭空多读一遍盘、还让回执多报数。
     * 去重看的是整份请求（路径 + 宽度 + 说明）而不是路径：同一路径配两种宽度要各留一条，
     * 排版盒子按请求算；字节在 [DocumentImagePlan.bind] 里仍按路径只读一份。
     */
    fun imageRequests(spec: DocumentWriteSpec): List<ImageRequest> {
        val source = when (spec.format) {
            DocumentWriteFormat.Docx, DocumentWriteFormat.Pdf -> spec.nodes.filterIsInstance<DocumentNode.Image>().map { it.request }
            DocumentWriteFormat.Pptx -> spec.slides.mapNotNull { it.image }
            DocumentWriteFormat.Xlsx -> emptyList()
        }
        return source.distinct()
    }

    /**
     * 图片进这一份容器时的版面与包内条目前缀。
     *
     * DOCX 与 PDF 按纸张正文区、PPTX 按幻灯片正文区：两处若各算各的，同一张图换容器就会变大小，
     * 而这一点从文件里看不出来。绑定与写手都从这里取，工具层不再自己换算。
     */
    fun imageLayout(spec: DocumentWriteSpec): ImageLayout {
        val paper = paperOf(spec.page)
        return when (spec.format) {
            DocumentWriteFormat.Docx ->
                ImageLayout("word/media", paper.contentWidthMillimetres, paper.contentHeightMillimetres)

            DocumentWriteFormat.Pdf ->
                ImageLayout("", paper.contentWidthMillimetres, paper.contentHeightMillimetres)

            DocumentWriteFormat.Pptx -> ImageLayout(
                partPrefix = "ppt/media",
                contentWidthMm = PptxWriter.BODY_WIDTH_MM,
                contentHeightMm = PptxWriter.BODY_HEIGHT_MM,
            )

            DocumentWriteFormat.Xlsx -> throw DocumentSpecException(
                "WRITE_IMAGE_CONTAINER_UNSUPPORTED",
                "xlsx 这一版不嵌图片：本次一个字节都没写。",
            )
        }
    }

    /**
     * 容器与内容形态对不上的地方逐条报出来。
     *
     * 这一条不让步：把 slides 交给 .xlsx 时写手只会取自己那一段，调用方拿到的文件比它以为的小，
     * 而差额在文件里看不见。
     */
    fun shapeNotes(format: DocumentWriteFormat, spec: DocumentWriteSpec): List<String> {
        val notes = mutableListOf<String>()
        when (format) {
            DocumentWriteFormat.Pptx -> {
                if (spec.sheets.isNotEmpty()) notes += "PPTX 不承载工作表：sheets 的 ${spec.sheets.size} 张未写入"
                if (spec.nodes.isNotEmpty()) notes += "PPTX 按 slides 分页：blocks 的 ${spec.nodes.size} 段未写入"
                if (spec.slides.isEmpty()) notes += "PPTX 没有 slides：只写封面页"
                val dropped = spec.nodes.count { it is DocumentNode.Image }
                if (dropped > 0) notes += "PPTX 的图片只从 slides[].image 取：blocks 里的 $dropped 处图片未写入"
            }

            DocumentWriteFormat.Xlsx -> {
                if (spec.nodes.isNotEmpty()) notes += "XLSX 不承载正文块：blocks 的 ${spec.nodes.size} 段未写入"
                if (spec.slides.isNotEmpty()) notes += "XLSX 不承载幻灯片：slides 的 ${spec.slides.size} 页未写入"
                if (spec.sheets.isEmpty()) notes += "XLSX 没有 sheets：只写一张空表"
            }

            DocumentWriteFormat.Docx, DocumentWriteFormat.Pdf -> {
                if (spec.slides.isNotEmpty()) notes += "${format.extension.uppercase()} 按 blocks 排版：slides 的 ${spec.slides.size} 页未写入"
                if (spec.sheets.isNotEmpty()) notes += "${format.extension.uppercase()} 把 sheets 落成表格：共 ${spec.sheets.size} 张"
                val dropped = spec.slides.count { it.image != null }
                if (dropped > 0) {
                    notes += "${format.extension.uppercase()} 只排 blocks：slides 里的 $dropped 处图片未写入"
                }
            }
        }
        return notes
    }

    /** 横排只交换长短边，页边距原样带下去。 */
    fun paperOf(page: PageSpec): PaperSize {
        val paper = PAPER_SIZES.getValue(page.size)
        val longEdge = maxOf(paper.widthMillimetres, paper.heightMillimetres)
        val shortEdge = minOf(paper.widthMillimetres, paper.heightMillimetres)
        return if (page.landscape) {
            PaperSize(longEdge, shortEdge, page.marginMillimetres.toDouble())
        } else {
            PaperSize(shortEdge, longEdge, page.marginMillimetres.toDouble())
        }
    }

    fun millimetresToTwips(millimetres: Double): Int = (millimetres * TWIPS_PER_MILLIMETRE).roundToInt()

    fun millimetresToPoints(millimetres: Double): Float = (millimetres * POINTS_PER_MILLIMETRE).toFloat()

    /**
     * DOCX 与 PDF 的正文顺序：blocks 在前，工作表紧接着各成一张表。
     *
     * 两种容器读同一份列表，所以"换成 PDF 会不会少内容"这一条不用分别验。
     */
    fun docxNodes(spec: DocumentWriteSpec): List<DocumentNode> =
        spec.nodes + spec.sheets.flatMap { sheet ->
            listOf(DocumentNode.Heading(level = 1, text = sheet.name), DocumentNode.Table(sheet.columns, sheet.rows))
        }

    private fun requireContent(spec: DocumentWriteSpec) {
        if (spec.nodes.isNotEmpty() || spec.slides.isNotEmpty() || spec.sheets.isNotEmpty() || spec.title.isNotBlank()) {
            return
        }
        throw DocumentSpecException(
            "WRITE_CONTENT_EMPTY",
            "blocks、slides、sheets 与 title 至少给一样；这份文档没有可写的内容。",
        )
    }

    private fun checkTotalChars(spec: DocumentWriteSpec) {
        var total = spec.title.length + spec.subtitle?.length.orZero() + spec.author?.length.orZero()
        spec.slides.forEach { slide ->
            total += slide.title.length + slide.subtitle?.length.orZero() + slide.notes?.length.orZero()
            total += slide.bullets.sumOf { it.length } + slide.image?.alt?.length.orZero()
        }
        spec.sheets.forEach { sheet ->
            total += sheet.name.length + sheet.columns.sumOf { it.length }
            total += sheet.rows.sumOf { row -> row.sumOf { it.length } }
        }
        spec.nodes.forEach { node ->
            total += when (node) {
                is DocumentNode.Heading -> node.text.length
                is DocumentNode.Paragraph -> node.text.length
                is DocumentNode.Bullets -> node.items.sumOf { it.length }
                is DocumentNode.Table -> node.columns.sumOf { it.length } +
                    node.rows.sumOf { row -> row.sumOf { it.length } }

                is DocumentNode.Quote -> node.text.length
                is DocumentNode.Code -> node.text.length
                is DocumentNode.Image -> node.request.alt?.length.orZero()
                DocumentNode.PageBreak -> 0
            }
        }
        if (total > MAX_TOTAL_CHARS) {
            throw DocumentSpecException(
                "WRITE_TOTAL_CHAR_LIMIT",
                "这次交进来的正文合计 $total 字符，超过单次上限 $MAX_TOTAL_CHARS 字符；请分成多份或减少段落。",
            )
        }
    }

    private fun parseNodes(array: JSONArray?): List<DocumentNode> {
        if (array == null) return emptyList()
        if (array.length() > MAX_BLOCKS) {
            throw DocumentSpecException("WRITE_BLOCK_LIMIT", "blocks 最多 $MAX_BLOCKS 个，这次给了 ${array.length()} 个")
        }
        return (0 until array.length()).map { index ->
            val block = array.optJSONObject(index)
                ?: throw DocumentSpecException("WRITE_BLOCK_INVALID", "blocks[$index] 不是对象")
            val type = block.optString("type").trim().lowercase()
            val where = "blocks[$index]"
            when (type) {
                "heading" -> DocumentNode.Heading(
                    level = block.optInt("level", 1).coerceIn(1, MAX_OUTLINE_DEPTH),
                    text = required(block, "text", where, MAX_BLOCK_CHARS),
                )

                "paragraph" -> DocumentNode.Paragraph(required(block, "text", where, MAX_BLOCK_CHARS))
                "bullets", "list", "numbered" -> DocumentNode.Bullets(
                    ordered = type == "numbered" || block.optBoolean("ordered", false),
                    level = block.optInt("level", 0).coerceIn(0, MAX_OUTLINE_DEPTH - 1),
                    items = strings(block.optJSONArray("items"), "$where.items", MAX_LIST_ITEMS, MAX_BLOCK_CHARS),
                )

                "table" -> DocumentNode.Table(
                    columns = strings(block.optJSONArray("columns"), "$where.columns", MAX_TABLE_COLUMNS, MAX_CELL_CHARS),
                    rows = rows(block.optJSONArray("rows"), "$where.rows", MAX_TABLE_ROWS),
                )

                "quote" -> DocumentNode.Quote(required(block, "text", where, MAX_BLOCK_CHARS))
                "code" -> DocumentNode.Code(required(block, "text", where, MAX_BLOCK_CHARS))
                "image" -> DocumentNode.Image(DocumentImagePlan.requestOf(block, where))
                "page_break", "pagebreak" -> DocumentNode.PageBreak
                else -> throw DocumentSpecException(
                    "WRITE_BLOCK_TYPE_UNKNOWN",
                    "$where.type=$type 不认识；可用的是 ${BLOCK_TYPES.joinToString("、")}。",
                )
            }
        }
    }

    private fun parseSlides(array: JSONArray?): List<SlideSpec> {
        if (array == null) return emptyList()
        if (array.length() > MAX_SLIDES) {
            throw DocumentSpecException("WRITE_SLIDE_LIMIT", "slides 最多 $MAX_SLIDES 页，这次给了 ${array.length()} 页")
        }
        return (0 until array.length()).map { index ->
            val slide = array.optJSONObject(index)
                ?: throw DocumentSpecException("WRITE_SLIDE_INVALID", "slides[$index] 不是对象")
            val where = "slides[$index]"
            val bullets = strings(slide.optJSONArray("bullets"), "$where.bullets", MAX_LIST_ITEMS, MAX_BLOCK_CHARS)
            val title = trimmed(slide, "title", MAX_BLOCK_CHARS)
                ?: bullets.firstOrNull()
                ?: throw DocumentSpecException("WRITE_SLIDE_EMPTY", "$where 既没有 title 也没有 bullets")
            // 写了 image 却不是对象：这里必须响，静默按"这页没图"办就是模型照着说明做、盘上却没图那一族。
            val image = when {
                !slide.has("image") -> null
                slide.optJSONObject("image") == null -> throw DocumentSpecException(
                    "WRITE_SLIDE_IMAGE_INVALID",
                    "$where.image 必须是对象（至少含 path）；现在给的是 ${slide.opt("image")}。",
                )

                else -> DocumentImagePlan.requestOf(slide.optJSONObject("image")!!, "$where.image")
            }
            SlideSpec(
                title = title,
                subtitle = trimmed(slide, "subtitle", MAX_BLOCK_CHARS),
                bullets = if (title == bullets.firstOrNull()) bullets.drop(1) else bullets,
                notes = trimmed(slide, "notes", MAX_NOTES_CHARS),
                image = image,
            )
        }
    }

    private fun parseSheets(array: JSONArray?): List<SheetSpec> {
        if (array == null) return emptyList()
        if (array.length() > MAX_SHEETS) {
            throw DocumentSpecException("WRITE_SHEET_LIMIT", "sheets 最多 $MAX_SHEETS 张，这次给了 ${array.length()} 张")
        }
        val used = mutableSetOf<String>()
        return (0 until array.length()).map { index ->
            val sheet = array.optJSONObject(index)
                ?: throw DocumentSpecException("WRITE_SHEET_INVALID", "sheets[$index] 不是对象")
            val where = "sheets[$index]"
            val name = (trimmed(sheet, "name", MAX_SHEET_NAME_CHARS) ?: "Sheet${index + 1}")
                .replace(SHEET_NAME_ILLEGAL, "_")
            if (!used.add(name.lowercase())) {
                throw DocumentSpecException("WRITE_SHEET_DUPLICATE", "$where.name=$name 与前面的工作表同名")
            }
            SheetSpec(
                name = name,
                columns = strings(sheet.optJSONArray("columns"), "$where.columns", MAX_TABLE_COLUMNS, MAX_CELL_CHARS),
                rows = rows(sheet.optJSONArray("rows"), "$where.rows", MAX_SHEET_ROWS),
                freezeHeader = sheet.optBoolean("freeze_header", true),
            )
        }
    }

    private fun parsePage(source: JSONObject?): PageSpec {
        val size = trimmed(source, "size", 20) ?: DEFAULT_PAGE_SIZE
        if (size !in PAGE_SIZES) {
            throw DocumentSpecException("WRITE_PAGE_SIZE_UNKNOWN", "page.size=$size 不认识；可用的是 ${PAGE_SIZES.joinToString("、")}")
        }
        return PageSpec(
            size = size,
            marginMillimetres = (source?.optInt("margin_mm", DEFAULT_MARGIN_MM) ?: DEFAULT_MARGIN_MM)
                .coerceIn(MIN_MARGIN_MM, MAX_MARGIN_MM),
            landscape = source?.optBoolean("landscape", false) ?: false,
        )
    }

    /** 行只接受数组；列数不齐按最长那行补空格，缺的格子因此看得见而不是错位。 */
    private fun rows(array: JSONArray?, where: String, maxRows: Int): List<List<String>> {
        if (array == null) return emptyList()
        if (array.length() > maxRows) {
            throw DocumentSpecException("WRITE_ROW_LIMIT", "$where 最多 $maxRows 行，这次给了 ${array.length()} 行")
        }
        val rows = (0 until array.length()).map { index ->
            val row = array.optJSONArray(index)
                ?: throw DocumentSpecException("WRITE_ROW_INVALID", "$where[$index] 不是数组；一行就是格子从左到右的列表")
            strings(row, "$where[$index]", MAX_TABLE_COLUMNS, MAX_CELL_CHARS)
        }
        val widest = rows.maxOfOrNull { it.size } ?: 0
        return rows.map { row -> if (row.size == widest) row else row + List(widest - row.size) { "" } }
    }

    private fun strings(array: JSONArray?, where: String, maxItems: Int, maxItemChars: Int): List<String> {
        if (array == null) return emptyList()
        if (array.length() > maxItems) {
            throw DocumentSpecException("WRITE_ITEM_LIMIT", "$where 最多 $maxItems 项，这次给了 ${array.length()} 项")
        }
        return (0 until array.length()).map { index ->
            val item = array.optString(index).trim()
            if (item.length > maxItemChars) {
                throw DocumentSpecException("WRITE_FIELD_TOO_LONG", "$where[$index] 长 ${item.length} 字符，超过上限 $maxItemChars 字符")
            }
            item
        }
    }

    private fun trimmed(source: JSONObject?, key: String, maxChars: Int): String? =
        source?.optString(key).orEmpty().trim().takeIf { it.isNotEmpty() }?.let { within(key, it, maxChars) }

    private fun required(source: JSONObject, key: String, where: String, maxChars: Int): String {
        val value = source.optString(key).trim()
        if (value.isEmpty()) throw DocumentSpecException("WRITE_FIELD_MISSING", "$where.$key 不能为空")
        return within("$where.$key", value, maxChars)
    }

    private fun within(where: String, value: String, maxChars: Int): String {
        if (value.length > maxChars) {
            throw DocumentSpecException("WRITE_FIELD_TOO_LONG", "$where 长 ${value.length} 字符，超过上限 $maxChars 字符")
        }
        return value
    }

    private fun Int?.orZero(): Int = this ?: 0

    private const val DEFAULT_PAGE_SIZE = "a4"

    /** 页边距三档与工作表名长度同时出现在工具目录里：目录写出的范围与这里校验用的是同一份出处。 */
    const val DEFAULT_MARGIN_MM = 20
    const val MIN_MARGIN_MM = 8
    const val MAX_MARGIN_MM = 50
    const val MAX_SHEET_NAME_CHARS = 31
    private const val TWIPS_PER_MILLIMETRE = 1440.0 / 25.4
    private const val POINTS_PER_MILLIMETRE = 72.0 / 25.4

    /** 工作表名里 Excel 不收的字符全部换成下划线：只改标题，不改正文。 */
    private val SHEET_NAME_ILLEGAL = Regex("""[\[\]:*?/\\]""")
}
