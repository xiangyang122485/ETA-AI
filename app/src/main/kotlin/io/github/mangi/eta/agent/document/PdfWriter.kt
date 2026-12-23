package io.github.mangi.eta.agent.document

import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import java.io.ByteArrayOutputStream

/**
 * PDF 容器：系统 `PdfDocument` 排版画出来，不走标记语言。
 *
 * 只用安卓自带的字体与生成器，因此不依赖网络，也不依赖模型有没有视觉——与三份 OOXML 写手同一种立场。
 *
 * 分页按内容自然走：一块放不下就整块挪到下一页；单块高过一页时截到装得下并计数报出去，不许静默少字。
 * 页数触到 [DocumentWritePlan.MAX_PDF_PAGES] 直接报错，不交半份文件。
 */
internal object PdfWriter {
    data class Result(
        val bytes: ByteArray,
        val pages: Int,
        val droppedControlChars: Int,
        val blocksTruncated: Int,
        val undecodedImages: Int,
        val placed: List<PlacedImage>,
    )

    fun compose(spec: DocumentWriteSpec, images: List<EmbeddedImage> = emptyList()): Result {
        val counter = OoxmlSupport.Counter()
        val paper = DocumentWritePlan.paperOf(spec.page)
        val widthPt = DocumentWritePlan.millimetresToPoints(paper.widthMillimetres)
        val heightPt = DocumentWritePlan.millimetresToPoints(paper.heightMillimetres)
        val marginPt = DocumentWritePlan.millimetresToPoints(paper.marginMillimetres)
        val contentWidthPt = DocumentWritePlan.millimetresToPoints(paper.contentWidthMillimetres)
        val contentHeightPt = DocumentWritePlan.millimetresToPoints(paper.contentHeightMillimetres)
        val document = PdfDocument()
        val flow = PageFlow(document, widthPt, heightPt, marginPt, heightPt - marginPt)
        val styles = Styles()
        val typesetter = Typesetter(contentWidthPt, contentHeightPt, counter)
        val painter = ImagePainter(images, flow, contentWidthPt)
        try {
            if (spec.title.isNotBlank()) {
                flow.put(typesetter.layout(typesetter.fit(spec.title, styles.title), styles.title), BLOCK_GAP_PT)
            }
            spec.subtitle?.let { subtitle ->
                flow.put(typesetter.layout(typesetter.fit(subtitle, styles.subtitle), styles.subtitle), BLOCK_GAP_PT)
            }
            DocumentWritePlan.docxNodes(spec).forEach { node ->
                drawNode(node, flow, styles, typesetter, contentWidthPt, counter, painter)
            }
            val pages = flow.finish()
            val output = ByteArrayOutputStream(64 * 1024)
            document.writeTo(output)
            return Result(
                bytes = output.toByteArray(),
                pages = pages,
                droppedControlChars = counter.droppedControlChars,
                blocksTruncated = typesetter.blocksTruncated,
                undecodedImages = painter.undecoded,
                placed = painter.placed,
            )
        } finally {
            document.close()
        }
    }

    /**
     * 把位图画到页上：这一层是 PDF 唯一需要解码的地方。
     *
     * OOXML 三个容器把原始字节带过去，PDF 必须交出像素，所以只有这一支会失败在解码上。
     * 解不出来就计数并跳过这一处：一张坏图不能让整份文件失败，但也绝不许它算成"写进去了"——
     * 计数进回执，调用方看得见少了几张。
     */
    private class ImagePainter(
        images: List<EmbeddedImage>,
        private val flow: PageFlow,
        private val contentWidthPt: Float,
    ) {
        private val byRequest = images.associateBy { it.request }
        var undecoded: Int = 0
            private set
        val placed = mutableListOf<PlacedImage>()

        fun draw(request: ImageRequest) {
            val image = byRequest[request]
                ?: throw DocumentSpecException(
                    "WRITE_IMAGE_UNBOUND",
                    "正文引用了 ${request.path}，但这一份的媒体台账里没有它：本次一个字节都没写。",
                )
            val box = image.box
            flow.reserve(box.heightPt + IMAGE_GAP_PT)
            val left = (contentWidthPt - box.widthPt).coerceAtLeast(0f) / 2f
            val top = flow.cursorY
            val bitmap = BitmapFactory.decodeByteArray(image.bytes, 0, image.bytes.size)
            if (bitmap == null) {
                undecoded += 1
            } else {
                try {
                    flow.canvas.drawBitmap(
                        bitmap,
                        null,
                        RectF(left, top, left + box.widthPt, top + box.heightPt),
                        SMOOTH_PAINT,
                    )
                } finally {
                    bitmap.recycle()
                }
                placed += PlacedImage.of(image, "第 ${flow.pageNumber} 页", box)
            }
            flow.gap(box.heightPt + IMAGE_GAP_PT)
        }

        private companion object {
            val SMOOTH_PAINT = Paint().apply { isFilterBitmap = true }
        }
    }

    private fun drawNode(
        node: DocumentNode,
        flow: PageFlow,
        styles: Styles,
        typesetter: Typesetter,
        contentWidthPt: Float,
        counter: OoxmlSupport.Counter,
        painter: ImagePainter,
    ) {
        when (node) {
            DocumentNode.PageBreak -> flow.newPage()

            is DocumentNode.Image -> painter.draw(node.request)

            is DocumentNode.Heading -> {
                val paint = styles.heading(node.level)
                flow.put(typesetter.layout(typesetter.fit(node.text, paint), paint), PARAGRAPH_GAP_PT)
            }

            is DocumentNode.Paragraph ->
                lines(node.text, counter).forEach { line ->
                    flow.put(typesetter.layout(typesetter.fit(line, styles.body), styles.body), PARAGRAPH_GAP_PT)
                }

            is DocumentNode.Quote -> {
                val bar = Paint().apply {
                    color = COLOR_MUTED
                    isAntiAlias = true
                }
                val width = contentWidthPt - QUOTE_INDENT_PT
                lines(node.text, counter).forEach { line ->
                    val layout = typesetter.layout(typesetter.fit(line, styles.quote, widthPt = width), styles.quote, width)
                    flow.put(layout, PARAGRAPH_GAP_PT, leftPt = QUOTE_INDENT_PT) { canvas, top, drawn ->
                        canvas.drawRect(QUOTE_BAR_WIDTH_PT, top, QUOTE_BAR_WIDTH_PT + 2f, top + drawn.height, bar)
                    }
                }
            }

            is DocumentNode.Bullets -> node.items.forEachIndexed { index, item ->
                val marker = if (node.ordered) "${index + 1}." else BULLET_MARK
                val indent = LIST_INDENT_PT * (node.level + 1)
                val width = contentWidthPt - indent
                lines(item, counter).forEachIndexed { lineIndex, line ->
                    val prefix = if (lineIndex == 0) "$marker  " else " ".repeat(marker.length + 2)
                    val layout = typesetter.layout(
                        typesetter.fit(line, styles.body, prefix = prefix, widthPt = width),
                        styles.body,
                        width,
                    )
                    flow.put(layout, PARAGRAPH_GAP_PT, leftPt = indent)
                }
            }

            is DocumentNode.Code -> {
                val background = Paint().apply { color = COLOR_CODE_BACKGROUND }
                val width = contentWidthPt - 2 * CODE_PADDING_PT
                lines(node.text, counter).forEach { line ->
                    val layout = typesetter.layout(
                        typesetter.fit(line, styles.code, widthPt = width).ifEmpty { " " },
                        styles.code,
                        width,
                    )
                    flow.put(layout, CODE_LINE_GAP_PT, leftPt = CODE_PADDING_PT) { canvas, top, drawn ->
                        canvas.drawRect(0f, top, contentWidthPt, top + drawn.height + CODE_LINE_GAP_PT, background)
                    }
                }
                flow.gap(PARAGRAPH_GAP_PT)
            }

            is DocumentNode.Table -> table(node, flow, styles, typesetter, contentWidthPt)
        }
    }

    /**
     * 表格：等宽分列，行高取该格最高的一格，整行放不下就换页。
     *
     * 列宽不按内容加权：分列要在排版前定死，"内容多的列更窄"在 A4 上只会把长句挤成竖条。
     * 单格高过一页时由 [Typesetter] 截到装得下并计数。
     */
    private fun table(
        node: DocumentNode.Table,
        flow: PageFlow,
        styles: Styles,
        typesetter: Typesetter,
        contentWidthPt: Float,
    ) {
        val columns = maxOf(node.columns.size, node.rows.maxOfOrNull { it.size } ?: 0)
        if (columns == 0) return
        val columnWidth = contentWidthPt / columns
        val cellWidth = (columnWidth - 2 * TABLE_CELL_GAP_PT).coerceAtLeast(1f)
        val border = Paint().apply {
            color = COLOR_RULE
            strokeWidth = 0.6f
            isAntiAlias = true
        }
        val headerBackground = Paint().apply { color = COLOR_CODE_BACKGROUND }
        fun row(values: List<String>, header: Boolean) {
            val paint = if (header) styles.tableHeader else styles.tableBody
            val cells = (0 until columns).map { index ->
                typesetter.layout(
                    typesetter.fit(values.getOrElse(index) { "" }, paint, widthPt = cellWidth),
                    paint,
                    cellWidth,
                )
            }
            val rowHeight = maxOf(cells.maxOf { it.height.toFloat() }, textHeight(paint)) + 2 * TABLE_CELL_GAP_PT
            flow.reserve(rowHeight)
            val top = flow.cursorY
            if (header) flow.canvas.drawRect(0f, top, contentWidthPt, top + rowHeight, headerBackground)
            cells.forEachIndexed { index, layout -> flow.drawAt(index * columnWidth + TABLE_CELL_GAP_PT, layout) }
            (0..columns).forEach { index ->
                val left = index * columnWidth
                flow.canvas.drawLine(left, top, left, top + rowHeight, border)
            }
            flow.canvas.drawLine(0f, top + rowHeight, contentWidthPt, top + rowHeight, border)
            flow.gap(rowHeight)
        }
        if (node.columns.isNotEmpty()) row(node.columns, header = true)
        node.rows.forEach { values -> row(values, header = false) }
        flow.gap(PARAGRAPH_GAP_PT)
    }

    /** 一段文字里写进去的换行按块分开：块与块各自分页，正文段落因此不会跨页粘连成一段。 */
    private fun lines(text: String, counter: OoxmlSupport.Counter): List<String> {
        val cleaned = OoxmlSupport.clean(normaliseNewlines(text), counter)
        return if (cleaned.isEmpty()) emptyList() else cleaned.split('\n')
    }

    private fun normaliseNewlines(text: String): String = text.replace("\r\n", "\n").replace('\r', '\n')

    private fun textHeight(paint: Paint): Float = paint.descent() - paint.ascent()

    private fun staticLayout(text: CharSequence, paint: TextPaint, widthPt: Float): StaticLayout =
        StaticLayout.Builder
            .obtain(text, 0, text.length, paint, widthPt.toInt().coerceAtLeast(1))
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setLineSpacing(0f, LINE_SPACING_MULTIPLE)
            .setIncludePad(true)
            .build()

    /**
     * 排版器：把一段文字收成装得下的 `StaticLayout`。
     *
     * 高度超过一页时按行截断并计数（[blocksTruncated]）——"少了字但文件看着完整"是这一族 bug 的原形，宁可报数。
     * 控制字符与换行只在 [fit] 里归一一次：两处归一会把同一个字符数两遍。
     */
    private class Typesetter(
        private val contentWidthPt: Float,
        private val maxBlockHeightPt: Float,
        private val counter: OoxmlSupport.Counter,
    ) {
        var blocksTruncated: Int = 0
            private set

        /**
         * 去掉 XML 不收的字符，并截到一页装得下。
         *
         * [prefix] 是这一行前面的项目符号：它占宽度但不算内容，因此截断的位置要按 `prefix` 之后的原文回推。
         */
        fun fit(text: String, paint: TextPaint, prefix: String = "", widthPt: Float = contentWidthPt): String {
            val cleaned = OoxmlSupport.clean(normaliseNewlines(text), counter)
            if (cleaned.isEmpty()) return cleaned
            val measured = staticLayout(prefix + cleaned, paint, widthPt)
            if (measured.height <= maxBlockHeightPt) return cleaned
            var low = 1
            var high = measured.lineCount
            while (low < high) {
                val middle = (low + high + 1) / 2
                if (measured.getLineTop(middle) <= maxBlockHeightPt) low = middle else high = middle - 1
            }
            blocksTruncated += 1
            val end = measured.getLineEnd(low)
            return if (end <= prefix.length) "" else cleaned.substring(0, (end - prefix.length).coerceIn(0, cleaned.length))
        }

        /** 传进来的 [text] 必须已经过 [fit]：这里不再清洗，否则同一字符被计两次。 */
        fun layout(text: String, paint: TextPaint, widthPt: Float = contentWidthPt): StaticLayout =
            staticLayout(text, paint, widthPt)
    }

    /** 一页一页地走：游标、翻页、画布只在这里改，画的地方不再各自持有状态。 */
    private class PageFlow(
        private val document: PdfDocument,
        widthPt: Float,
        heightPt: Float,
        private val contentTopPt: Float,
        private val contentBottomPt: Float,
    ) {
        private val width = widthPt.toInt().coerceAtLeast(1)
        private val height = heightPt.toInt().coerceAtLeast(1)
        private var pagesStarted = 0
        private var current: PdfDocument.Page = open()

        val canvas: Canvas get() = current.canvas
        var cursorY: Float = contentTopPt
            private set

        /** 当前是第几页（从 1 起）：图片落在哪一页要进回执，事后从字节里看不出来。 */
        val pageNumber: Int get() = pagesStarted

        /** 放不下且这一页还有内容时才翻页：一整块比一页还高时留在当前页顶，由排版器截断。 */
        fun reserve(blockHeight: Float) {
            if (cursorY + blockHeight > contentBottomPt && cursorY > contentTopPt) newPage()
        }

        fun newPage() {
            document.finishPage(current)
            current = open()
            cursorY = contentTopPt
        }

        fun put(
            layout: StaticLayout,
            gap: Float,
            leftPt: Float = 0f,
            before: ((Canvas, Float, StaticLayout) -> Unit)? = null,
        ) {
            reserve(layout.height + gap)
            drawAt(leftPt, layout, before)
            cursorY += layout.height + gap
        }

        fun drawAt(leftPt: Float, layout: StaticLayout, before: ((Canvas, Float, StaticLayout) -> Unit)? = null) {
            before?.invoke(canvas, cursorY, layout)
            canvas.save()
            canvas.translate(leftPt, cursorY)
            layout.draw(canvas)
            canvas.restore()
        }

        fun gap(points: Float) {
            cursorY += points
        }

        /** 收尾：交掉最后一页，返回真正写出的页数。 */
        fun finish(): Int {
            document.finishPage(current)
            return pagesStarted
        }

        private fun open(): PdfDocument.Page {
            if (pagesStarted + 1 > DocumentWritePlan.MAX_PDF_PAGES) {
                throw DocumentSpecException(
                    "WRITE_PAGE_LIMIT",
                    "正文排到第 ${pagesStarted + 1} 页，超过单次生成上限 ${DocumentWritePlan.MAX_PDF_PAGES} 页；" +
                        "请分成多份文档，或压缩表格行数。",
                )
            }
            pagesStarted += 1
            return document.startPage(PdfDocument.PageInfo.Builder(width, height, pagesStarted).create())
        }
    }

    private class Styles {
        val title: TextPaint = paint(TITLE_SIZE_PT, bold = true, color = COLOR_HEADING)
        val subtitle: TextPaint = paint(SUBTITLE_SIZE_PT, bold = false, color = COLOR_MUTED)
        val body: TextPaint = paint(BODY_SIZE_PT, bold = false, color = Color.BLACK)
        val quote: TextPaint = paint(BODY_SIZE_PT, bold = false, color = COLOR_MUTED, italic = true)
        val code: TextPaint = paint(SMALL_SIZE_PT, bold = false, color = Color.BLACK, monospace = true)
        val tableHeader: TextPaint = paint(SMALL_SIZE_PT, bold = true, color = COLOR_HEADING)
        val tableBody: TextPaint = paint(SMALL_SIZE_PT, bold = false, color = Color.BLACK)

        fun heading(level: Int): TextPaint = paint(
            HEADING_SIZE_PT[(level - 1).coerceIn(0, HEADING_SIZE_PT.lastIndex)],
            bold = true,
            color = COLOR_HEADING,
        )
    }

    private fun paint(sizePt: Float, bold: Boolean, color: Int, italic: Boolean = false, monospace: Boolean = false): TextPaint {
        val typeStyle = when {
            bold && italic -> Typeface.BOLD_ITALIC
            bold -> Typeface.BOLD
            italic -> Typeface.ITALIC
            else -> Typeface.NORMAL
        }
        return TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            textSize = sizePt
            typeface = Typeface.create(if (monospace) Typeface.MONOSPACE else Typeface.DEFAULT, typeStyle)
            isDither = false
            style = Paint.Style.FILL
        }
    }

    private const val LINE_SPACING_MULTIPLE = 1.15f
    private const val TITLE_SIZE_PT = 24f
    private const val SUBTITLE_SIZE_PT = 14f
    private val HEADING_SIZE_PT = floatArrayOf(20f, 16f, 13.5f, 12f)
    private const val BODY_SIZE_PT = 11f
    private const val SMALL_SIZE_PT = 9.5f
    private const val BLOCK_GAP_PT = 10f
    private const val PARAGRAPH_GAP_PT = 6f
    private const val TABLE_CELL_GAP_PT = 4f
    private const val LIST_INDENT_PT = 16f
    private const val QUOTE_INDENT_PT = 14f
    private const val QUOTE_BAR_WIDTH_PT = 4f
    private const val CODE_PADDING_PT = 6f
    private const val CODE_LINE_GAP_PT = 1f
    private const val IMAGE_GAP_PT = 8f
    private const val BULLET_MARK = "•"
    private val COLOR_HEADING = 0xFF1F3864.toInt()
    private val COLOR_MUTED = 0xFF44546A.toInt()
    private val COLOR_RULE = 0xFFBFBFBF.toInt()
    private val COLOR_CODE_BACKGROUND = 0xFFF2F2F2.toInt()
}
