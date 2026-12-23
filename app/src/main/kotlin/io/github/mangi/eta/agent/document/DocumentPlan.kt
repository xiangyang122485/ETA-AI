package io.github.mangi.eta.agent.document

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.zip.ZipFile
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** 文档容器：能读出正文的四类，加上两类"知道为什么读不出"的形态。 */
internal enum class DocumentFormat {
    Pdf,
    Word,
    Presentation,
    Spreadsheet,

    /** 旧版二进制 Office（`.doc`、`.ppt`、`.xls`）：系统没有可用的解析接口。 */
    LegacyOffice,

    /** 文件头不属于上面任何一类，或压缩包里没有办公文档的结构。 */
    Unknown,
}

/** 一次页面渲染的区间，页号从 1 起、含首含尾。 */
internal data class DocumentPageWindow(val startPage: Int, val endPage: Int)

/** 一页栅格化要用多大的位图，以及落笔时的缩放倍数。 */
internal data class DocumentRenderSize(val width: Int, val height: Int, val scale: Double)

/**
 * 读文档的规则层：判容器、定档位、算区间、切段落。
 *
 * 这一层不解任何正文，也不碰 Android 类型，所以能离机逐条测；目录里的取值范围与这里的常量
 * 共用同一份出处，避免说明与实现各说各话。
 */
internal object DocumentPlan {

    const val MIN_PAGES = 1
    const val MAX_PAGES = 6
    const val DEFAULT_PAGES = 3

    /** 页面是矢量栅格化出来的，长边越大字越清楚；这一档是渲染上限。 */
    const val PAGE_LONG_EDGE = 1_600
    const val MIN_PAGE_LONG_EDGE = 600

    /** 单次调用送出的页面正文合计上限。 */
    const val MAX_TOTAL_PAGE_BYTES = 4 * 1024 * 1024

    const val MIN_BLOCKS = 1
    const val MAX_BLOCKS = 600
    const val DEFAULT_BLOCKS = 200

    /** 单次调用送出的文字合计上限，按字符数算。 */
    const val MAX_TEXT_CHARS_PER_CALL = 20_000

    /** 单个段落或单元格的上限：超过就截这一段，并把原长报出去。 */
    const val MAX_BLOCK_CHARS = 4_000

    /** 落地限量与媒体工具同档。 */
    const val MAX_DOCUMENT_FILE_BYTES = 64L * 1024 * 1024

    /** 单个条目的读取上限：办公文档的正文条目远小于这个数，超过就不当成正文读。 */
    const val MAX_TEXT_ENTRY_BYTES = 24L * 1024 * 1024

    /** 扫条目名只读压缩包的中央目录，不解压；这里封顶是为了对付条目数异常多的包。 */
    const val MAX_ZIP_NAMES_SCANNED = 20_000

    /** 整份文档最多收成多少段：超过就停，并把"没数完"报出去。 */
    const val MAX_DOCUMENT_BLOCKS = 20_000

    const val HEADER_BYTES = 8

    private val pdfHeader = byteArrayOf(0x25, 0x50, 0x44, 0x46, 0x2D) // %PDF-
    private val zipHeader = byteArrayOf(0x50, 0x4B, 0x03, 0x04) // 带条目的压缩包
    private val emptyZipHeader = byteArrayOf(0x50, 0x4B, 0x05, 0x06) // 空压缩包的中心目录头
    private val oleHeader = byteArrayOf(
        0xD0.toByte(), 0xCF.toByte(), 0x11.toByte(), 0xE0.toByte(),
        0xA1.toByte(), 0xB1.toByte(), 0x1A.toByte(), 0xE1.toByte(),
    )

    /** 文件头是不是一个按条目存内容的压缩包：是才需要再读条目名才能分清 Word、PPT 还是 Excel。 */
    fun looksLikeArchive(header: ByteArray): Boolean =
        header.startsWith(zipHeader) || header.startsWith(emptyZipHeader)

    /**
     * 按文件头判容器；压缩包要再看条目名才能分清 Word、PPT 还是 Excel。
     *
     * [entryNames] 只在文件头是压缩包时才用得上，其余容器传 null 也判得出来。
     */
    fun formatOf(header: ByteArray, entryNames: List<String>?): DocumentFormat {
        if (header.startsWith(pdfHeader)) return DocumentFormat.Pdf
        if (header.startsWith(oleHeader)) return DocumentFormat.LegacyOffice
        if (!header.startsWith(zipHeader) && !header.startsWith(emptyZipHeader)) return DocumentFormat.Unknown
        val names = entryNames ?: return DocumentFormat.Unknown
        return when {
            names.any { it == "word/document.xml" } -> DocumentFormat.Word
            names.any { it == "ppt/presentation.xml" } -> DocumentFormat.Presentation
            names.any { it == "xl/workbook.xml" } -> DocumentFormat.Spreadsheet
            else -> DocumentFormat.Unknown
        }
    }

    /** 页档：把请求的页数收拢到范围内。 */
    fun pageCount(requested: Int?): Int = requested?.coerceIn(MIN_PAGES, MAX_PAGES) ?: DEFAULT_PAGES

    /** 段落档：把请求的段落数收拢到范围内。 */
    fun blockCount(requested: Int?): Int = requested?.coerceIn(MIN_BLOCKS, MAX_BLOCKS) ?: DEFAULT_BLOCKS

    /** 渲染长边：低于可读下限的抬到下限，高于上限的压到上限。 */
    fun pageLongEdge(requested: Int?): Int =
        requested?.coerceIn(MIN_PAGE_LONG_EDGE, PAGE_LONG_EDGE) ?: PAGE_LONG_EDGE

    /**
     * 把请求的页区间折成实际可用的区间。
     *
     * 起点越过总页数返回 null，而不是悄悄从第一页开始：那会让模型以为自己请求的那一段真读到了。
     */
    fun pageWindow(totalPages: Int?, startPage: Int?, requestedPages: Int): DocumentPageWindow? {
        if (requestedPages <= 0) return null
        val start = (startPage ?: 1).coerceAtLeast(1)
        // 页数读到 0 是"这份文档一页都没有"，不是"页数还不知道"：这时候不能折出第 1 页。
        val knownTotal = totalPages?.takeIf { it >= 0 }
        if (knownTotal != null && start > knownTotal) return null
        val end = min(start + requestedPages - 1, knownTotal ?: (start + requestedPages - 1))
        if (end < start) return null
        return DocumentPageWindow(startPage = start, endPage = end)
    }

    /**
     * 页面点宽与点高折成位图边长与缩放倍数，保持长宽比。
     *
     * 两个方向都要缩：系统按页面自然尺寸（72 dpi 下点即像素）落笔，位图比页面小会把右边和下边裁掉，
     * 位图比页面大则只画左上角一块。A4 是 595×842，长边档到 1600 必须真放大才够得着——
     * 这一条路上「字认不认得出来」就是这个倍数决定的。
     */
    fun renderSize(widthPoints: Int, heightPoints: Int, longEdge: Int): DocumentRenderSize {
        if (widthPoints <= 0 || heightPoints <= 0) return DocumentRenderSize(0, 0, 0.0)
        val scale = pageLongEdge(longEdge).toDouble() / max(widthPoints, heightPoints)
        return DocumentRenderSize(
            width = max(1, (widthPoints * scale).roundToInt()),
            height = max(1, (heightPoints * scale).roundToInt()),
            scale = scale,
        )
    }

    /**
     * 从 [startBlock] 起切出这次要送出的正文。
     *
     * 三条上限叠在一起：单段上限 [MAX_BLOCK_CHARS]、本次合计上限 [charBudget]、段数上限 [maxBlocks]。
     * 任何一条把正文切断，都从切点给出续读位置——[TextSlice.nextStartBlock] 与
     * [TextSlice.nextStartChar] 指的是"这次没送出的第一个字符"，续读从这里起既不丢内容也不重发。
     * 因此某一段被截到一半时，它是这次的最后一段：后面的段落留到下一次，免得两条游标互相打架。
     */
    fun takeText(
        blocks: List<String>,
        startBlock: Int,
        startChar: Int = 0,
        maxBlocks: Int,
        charBudget: Int = MAX_TEXT_CHARS_PER_CALL,
    ): TextSlice {
        val start = startBlock.coerceIn(0, blocks.size)
        val sent = mutableListOf<SentBlock>()
        var used = 0
        var index = start
        var offset = max(0, startChar)
        var stoppedByBudget = false
        while (index < blocks.size && sent.size < maxBlocks) {
            val text = blocks[index]
            val from = min(offset, text.length)
            val take = min(MAX_BLOCK_CHARS, charBudget - used)
            if (take <= 0) {
                stoppedByBudget = true
                break
            }
            val window = text.substring(from, minOf(text.length, from + take))
            // 段尾已经送完、游标落在这一段末尾：这一段的其余部分是空的，直接跳到下一段。
            if (window.isEmpty()) {
                index += 1
                offset = 0
                continue
            }
            used += window.length
            sent += SentBlock(index, window, from, text.length, truncated = from > 0 || from + window.length < text.length)
            val remainder = from + window.length
            if (remainder < text.length) {
                return TextSlice(
                    startBlock = start,
                    blocks = sent,
                    charsSent = used,
                    nextStartBlock = index,
                    nextStartChar = remainder,
                    stoppedByBudget = false,
                )
            }
            index += 1
            offset = 0
        }
        return TextSlice(
            startBlock = start,
            blocks = sent,
            charsSent = used,
            nextStartBlock = index.takeIf { it < blocks.size },
            nextStartChar = null,
            stoppedByBudget = stoppedByBudget,
        )
    }

    /**
     * 按页给出这次送出的 PDF 正文。
     *
     * [reads] 已经按窗口页序取好，所以这里不再设页数上限：窗口本身由 `max_pages` 折出来，
     * 再加一道会把「试读了几页」和「送了几页」搅成两个互相解释不了的数。
     * 单页也没有独立字符上限，只有本次合计 [charBudget]：页是文档自己的分节，
     * 把一页切成两段发出去比把三页挤成一段更清楚，而切点仍然给得回续读位置。
     * 取不到正文的页分两类各记一笔（文本层没有文字对象、这一页取的时候返回失败），两类都不占正文预算。
     */
    fun takePageText(
        reads: List<PageTextRead>,
        startChar: Int = 0,
        charBudget: Int = MAX_TEXT_CHARS_PER_CALL,
    ): PageTextSlice {
        val sent = mutableListOf<SentPageText>()
        val withoutText = mutableListOf<Int>()
        val unreadable = mutableListOf<Int>()
        var used = 0
        var offset = max(0, startChar)
        for (read in reads) {
            // 起点只作用于窗口里的第一页：后面每一页都从头给出。
            val position = offset
            offset = 0
            when (read) {
                is PageTextRead.Unreadable -> unreadable += read.pageNumber
                is PageTextRead.WithoutText -> withoutText += read.pageNumber
                is PageTextRead.Text -> {
                    if (used >= charBudget) {
                        return PageTextSlice(
                            pages = sent,
                            charsSent = used,
                            withoutTextPages = withoutText,
                            unreadablePages = unreadable,
                            nextStartPage = read.pageNumber,
                            nextStartChar = position.takeIf { it > 0 },
                            stoppedByBudget = true,
                        )
                    }
                    val text = read.text
                    val from = min(position, text.length)
                    val window = text.substring(from, minOf(text.length, from + charBudget - used))
                    // 起点落在页尾：这一页剩下的是空串，直接跳到下一页，不交出看起来像空页的一段。
                    if (window.isEmpty()) continue
                    used += window.length
                    sent += SentPageText(
                        pageNumber = read.pageNumber,
                        text = window,
                        startChar = from,
                        originalChars = text.length,
                        truncated = from > 0 || from + window.length < text.length,
                    )
                    val remainder = from + window.length
                    if (remainder < text.length) {
                        return PageTextSlice(
                            pages = sent,
                            charsSent = used,
                            withoutTextPages = withoutText,
                            unreadablePages = unreadable,
                            nextStartPage = read.pageNumber,
                            nextStartChar = remainder,
                            stoppedByBudget = true,
                        )
                    }
                }
            }
        }
        return PageTextSlice(
            pages = sent,
            charsSent = used,
            withoutTextPages = withoutText,
            unreadablePages = unreadable,
            nextStartPage = null,
            nextStartChar = null,
            stoppedByBudget = false,
        )
    }

    /** 一页文本层的读数：取到文字、这一页没有文字对象、这一页取的时候返回失败，三态不混。 */
    internal sealed interface PageTextRead {
        data class Text(val pageNumber: Int, val text: String) : PageTextRead
        data class WithoutText(val pageNumber: Int) : PageTextRead
        data class Unreadable(val pageNumber: Int) : PageTextRead
    }

    internal data class SentPageText(
        val pageNumber: Int,
        val text: String,
        val startChar: Int,
        val originalChars: Int,
        val truncated: Boolean,
    )

    internal data class PageTextSlice(
        val pages: List<SentPageText>,
        val charsSent: Int,
        val withoutTextPages: List<Int>,
        val unreadablePages: List<Int>,
        val nextStartPage: Int?,
        val nextStartChar: Int?,
        val stoppedByBudget: Boolean,
    )

    data class SentBlock(
        val blockIndex: Int,
        val text: String,
        val startChar: Int,
        val originalChars: Int,
        val truncated: Boolean,
    )

    data class TextSlice(
        val startBlock: Int,
        val blocks: List<SentBlock>,
        val charsSent: Int,
        val nextStartBlock: Int?,
        val nextStartChar: Int?,
        val stoppedByBudget: Boolean,
    )

    /** 这一页之后还有没有可读的页。 */
    fun hasMorePages(totalPages: Int?, window: DocumentPageWindow): Boolean =
        totalPages != null && totalPages > 0 && window.endPage < totalPages

    /** 页面预算能不能再塞下这一页：第一页永远放行。 */
    fun pageFits(usedBytes: Int, pageBytes: Int, budgetBytes: Int): Boolean =
        usedBytes == 0 || usedBytes.toLong() + pageBytes.toLong() <= budgetBytes.toLong()

    /**
     * 扫压缩包里的条目名：只读中央目录，不解压任何内容。
     *
     * [EntryScan.capped] 为真说明条目多到扫不完，靠名字找页面时就要把这一条报出去。
     */
    internal class EntryScan(val names: List<String>, val capped: Boolean)

    internal fun entryNames(zip: ZipFile): EntryScan {
        val names = mutableListOf<String>()
        val entries = zip.entries()
        while (entries.hasMoreElements()) {
            if (names.size >= MAX_ZIP_NAMES_SCANNED) return EntryScan(names, capped = true)
            names.add(entries.nextElement().name)
        }
        return EntryScan(names, capped = false)
    }

    /** 控制类条目（工作簿、共享字符串表、关系表）整份读进内存；超过上限就报错，不给半份。 */
    internal fun readEntry(zip: ZipFile, name: String, maxBytes: Long = MAX_TEXT_ENTRY_BYTES): ByteArray {
        val entry = zip.getEntry(name) ?: throw IOException("压缩包里没有找到条目 $name")
        zip.getInputStream(entry).use { input ->
            val collected = ByteArrayOutputStream(64 * 1024)
            val buffer = ByteArray(64 * 1024)
            var total = 0L
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                total += read.toLong()
                if (total > maxBytes) throw IOException("条目 $name 超过单次读取上限 $maxBytes 字节")
                collected.write(buffer, 0, read)
            }
            return collected.toByteArray()
        }
    }

    /** 正文类条目按流解析：边读边收段落，收满就停，不把整份 XML 留在内存里。 */
    internal fun openEntry(zip: ZipFile, name: String): java.io.InputStream? =
        zip.getEntry(name)?.let { entry -> zip.getInputStream(entry) }

    private fun ByteArray.startsWith(prefix: ByteArray): Boolean {
        if (size < prefix.size) return false
        return prefix.indices.all { index -> this[index] == prefix[index] }
    }
}
