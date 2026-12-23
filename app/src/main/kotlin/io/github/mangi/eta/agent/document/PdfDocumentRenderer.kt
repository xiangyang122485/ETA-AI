package io.github.mangi.eta.agent.document

import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import io.github.mangi.eta.agent.media.AgentModelImageEncoder
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException

/** 一页已经渲染并编码好的正文。 */
internal data class DocumentPageImage(
    val pageNumber: Int,
    val image: AgentModelClient.ModelImage,
)

/**
 * 一次页面渲染的结果。
 *
 * [undecodablePages] 是渲染器对那一页确实没给出画面，[stoppedAtPage] 是压根没试过的页
 * （正文预算到顶或线程被打断）：两者混在一起会让人以为文档里那几页本来就是空白页。
 */
internal data class DocumentPageRender(
    val pageCount: Int,
    val pages: List<DocumentPageImage>,
    val undecodablePages: List<Int>,
    val stoppedAtPage: Int?,
    val stoppedByBudget: Boolean,
    val cancelled: Boolean,
    val elapsedMillis: Long,
)

/**
 * 用系统自带的 [PdfRenderer] 把 PDF 的页面栅格化成图片。
 *
 * 这一条路只给画面、不给文字：按页取文字住在 [PdfDocumentText] 里，且只对自带文本层的 PDF 有效，
 * 扫描版仍然取不出字。栅格化不看这些——排版、嵌字体、扫描版都按同一张画面交出去，
 * 字由视觉模型自己读。
 */
internal object PdfDocumentRenderer {

    /** 只数页数，不渲染任何一页：工具层要先知道总页数，才能判断请求的页区间够不够得着。 */
    fun pageCount(file: File): Int = withRenderer(file) { renderer -> renderer.pageCount }

    fun renderPages(
        file: File,
        window: DocumentPageWindow,
        longEdge: Int,
        budgetBytes: Int,
    ): DocumentPageRender {
        val startedAt = SystemClock.elapsedRealtime()
        return withRenderer(file) { renderer ->
            val total = renderer.pageCount
            val images = mutableListOf<DocumentPageImage>()
            val undecodable = mutableListOf<Int>()
            var usedBytes = 0
            var stoppedAt: Int? = null
            var stoppedByBudget = false
            var cancelled = false
            for (pageNumber in window.startPage..window.endPage) {
                if (Thread.currentThread().isInterrupted) {
                    stoppedAt = pageNumber
                    cancelled = true
                    break
                }
                val page = runCatching { renderPage(renderer, pageNumber, total, longEdge) }.getOrNull()
                if (page == null) {
                    undecodable += pageNumber
                    continue
                }
                if (!DocumentPlan.pageFits(usedBytes, page.image.bytes, budgetBytes)) {
                    stoppedAt = pageNumber
                    stoppedByBudget = true
                    break
                }
                usedBytes += page.image.bytes
                images += page
            }
            DocumentPageRender(
                pageCount = total,
                pages = images,
                undecodablePages = undecodable,
                stoppedAtPage = stoppedAt,
                stoppedByBudget = stoppedByBudget,
                cancelled = cancelled,
                elapsedMillis = SystemClock.elapsedRealtime() - startedAt,
            )
        }
    }

    private fun renderPage(
        renderer: PdfRenderer,
        pageNumber: Int,
        totalPages: Int,
        longEdge: Int,
    ): DocumentPageImage? {
        val index = pageNumber - 1
        if (index < 0 || index >= totalPages) return null
        renderer.openPage(index).use { page ->
            val size = DocumentPlan.renderSize(page.width, page.height, longEdge)
            if (size.width <= 0 || size.height <= 0) {
                throw DocumentDecodeException("第 $pageNumber 页读不出页面尺寸")
            }
            val bitmap = Bitmap.createBitmap(size.width, size.height, Bitmap.Config.ARGB_8888)
            return try {
                // 缩放必须由 transform 给出：不传的话系统按页面自然尺寸落笔，
                // 位图小了裁掉右下一块，大了留下一块白底，两种都看不出是渲染问题。
                val transform = Matrix().apply { setScale(size.scale.toFloat(), size.scale.toFloat()) }
                page.render(bitmap, null, transform, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                DocumentPageImage(
                    pageNumber = pageNumber,
                    image = AgentModelImageEncoder.documentPage(bitmap, PAGE_IMAGE_SOURCE),
                )
            } finally {
                // 渲染失败或编码失败都不交出这张位图：空画布看起来与空白页完全一样，分不出来。
                if (!bitmap.isRecycled) bitmap.recycle()
            }
        }
    }

    /** 打开一份 PDF 并把失败归成一条可读的原因：文字与画面两条路共用这一道工序。 */
    internal fun <T> withRenderer(file: File, block: (PdfRenderer) -> T): T {
        val descriptor = try {
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        } catch (failure: FileNotFoundException) {
            throw DocumentDecodeException("PDF 文件不存在或已经不可读：${failure.message.orEmpty()}")
        } catch (failure: SecurityException) {
            throw DocumentDecodeException("当前身份无权打开这份 PDF：${failure.message.orEmpty()}")
        } catch (failure: IOException) {
            throw DocumentDecodeException("PDF 文件打不开：${failure.message.orEmpty()}")
        }
        return descriptor.use { handle ->
            val renderer = try {
                PdfRenderer(handle)
            } catch (failure: IOException) {
                // 受密码保护的 PDF 也走这一条：系统只报"结构读不出来"，分不出损坏与加密。
                throw DocumentDecodeException(
                    "PDF 结构读不出来；受密码保护的 PDF 也报这一条：${failure.message.orEmpty()}",
                )
            }
            renderer.use { open -> block(open) }
        }
    }

    private const val PAGE_IMAGE_SOURCE = "tool_read_document"
}