package io.github.mangi.eta.agent.document

import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/**
 * 写后回读的解析层：把落到临时文件里的那份字节按容器读成正文计数。
 *
 * 与 [DocumentLanding] 同住规则层，因此「生成 → 落盘 → 回读解析」这一整条工序可以离机逐条测；
 * 工具层只把这里的读数折成回执，不再自己实现一遍读法。
 */
internal object DocumentReadback {
    /** 回读样例只用来让调用方确认自己写的字真在文件里，不用于重建正文。 */
    const val MAX_SAMPLE_CHARS = 160

    /** 写侧的容器档位换成读侧的解析档位；PDF 在这条路上只数页。 */
    fun readerFormat(format: DocumentWriteFormat): DocumentFormat = when (format) {
        DocumentWriteFormat.Docx -> DocumentFormat.Word
        DocumentWriteFormat.Pptx -> DocumentFormat.Presentation
        DocumentWriteFormat.Xlsx -> DocumentFormat.Spreadsheet
        DocumentWriteFormat.Pdf -> DocumentFormat.Pdf
    }

    /** 读不出正文就抛异常，由 [DocumentLanding] 折成 `parsed=false`，成功与损坏不共用一个回执。 */
    fun apply(temporary: File, format: DocumentWriteFormat, output: JSONObject) {
        when (format) {
            DocumentWriteFormat.Docx, DocumentWriteFormat.Pptx, DocumentWriteFormat.Xlsx -> {
                val document = OfficeDocumentReader.read(temporary, readerFormat(format))
                output.put("read_block_count", document.blocks.size)
                document.blocks.firstOrNull()?.let { output.put("first_block", it.text.take(MAX_SAMPLE_CHARS)) }
                document.blocks.lastOrNull()?.let { output.put("last_block", it.text.take(MAX_SAMPLE_CHARS)) }
                if (document.blocksCapped) output.put("read_blocks_capped", true)
                if (document.slideCount > 0) output.put("read_slide_count", document.slideCount)
                if (document.sheetNames.isNotEmpty()) output.put("read_sheet_names", JSONArray(document.sheetNames))
                if (document.emptySheets.isNotEmpty()) output.put("read_empty_sheets", JSONArray(document.emptySheets))
            }

            DocumentWriteFormat.Pdf -> output.put("read_page_count", PdfDocumentRenderer.pageCount(temporary))
        }
    }
}
