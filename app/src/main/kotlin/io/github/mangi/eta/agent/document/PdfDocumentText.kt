package io.github.mangi.eta.agent.document

import android.graphics.pdf.PdfRenderer
import android.os.Build
import androidx.annotation.RequiresApi
import java.io.File

/**
 * 按页取 PDF 自带文本层的文字。
 *
 * 系统的按页取文字接口从 Android 15（API 35）起提供，调用方按本机 SDK 档位决定走不走这条路；
 * 取回来的每页读数分三态（取到文字、这一页没有文字对象、这一页取的时候返回失败），
 * 三态各说各的话：把「取不出」并到「这一页是空白」，扫描版与损坏文件就成了同一种说法。
 *
 * 窗口怎么切、预算怎么算全部交给 [DocumentPlan.takePageText]，这一层只负责把系统的条目拼成一页的文字：
 * 同一页内每个文字条目之间补一个换行，条目本身的切分不由我们改，也不按坐标合并同一行。
 */
internal object PdfDocumentText {

    /** 取窗口内每一页的文本层读数；页数按 [DocumentPageWindow] 给出，页号从 1 起。 */
    @RequiresApi(Build.VERSION_CODES.VANILLA_ICE_CREAM)
    fun readPages(file: File, window: DocumentPageWindow): List<DocumentPlan.PageTextRead> =
        PdfDocumentRenderer.withRenderer(file) { renderer ->
            val total = renderer.pageCount
            (window.startPage..window.endPage).map { pageNumber -> readPage(renderer, pageNumber, total) }
        }

    /** 单页取失败只记在这一页上：一份文件里第 3 页读不出，不该让已经读到的第 1、2 页一起丢掉。 */
    @RequiresApi(Build.VERSION_CODES.VANILLA_ICE_CREAM)
    private fun readPage(renderer: PdfRenderer, pageNumber: Int, totalPages: Int): DocumentPlan.PageTextRead {
        val index = pageNumber - 1
        if (index < 0 || index >= totalPages) return DocumentPlan.PageTextRead.Unreadable(pageNumber)
        val text = runCatching {
            renderer.openPage(index).use { page ->
                page.textContents.mapNotNull { content -> content.text?.takeIf { it.isNotEmpty() } }.joinToString("\n")
            }
        }.getOrNull() ?: return DocumentPlan.PageTextRead.Unreadable(pageNumber)
        // 空列表与全是空串都落在"这一页没有文字对象"：空白页与整页扫描图在这一态里分不出来，由结果层的说明讲清。
        return if (text.isEmpty()) {
            DocumentPlan.PageTextRead.WithoutText(pageNumber)
        } else {
            DocumentPlan.PageTextRead.Text(pageNumber, text)
        }
    }
}
