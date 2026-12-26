package io.github.mangi.eta.agent.knowledge

import android.os.Build
import io.github.mangi.eta.agent.document.DocumentBlockKind
import io.github.mangi.eta.agent.document.DocumentFormat
import io.github.mangi.eta.agent.document.DocumentPageWindow
import io.github.mangi.eta.agent.document.DocumentPlan
import io.github.mangi.eta.agent.document.OfficeDocumentReader
import io.github.mangi.eta.agent.document.PdfDocumentRenderer
import io.github.mangi.eta.agent.document.PdfDocumentText
import io.github.mangi.eta.agent.web.WebPageContent
import java.io.File
import java.io.IOException
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.zip.ZipFile

/**
 * 把一份已复制进私有目录的资料读成带出处的段落列表。
 *
 * 三条解析链全部复用既有实现：PDF 走系统文本层（[PdfDocumentText]，Android 15 起），
 * Word/PPT/Excel 走 [OfficeDocumentReader]，网页与 HTML 文件走 [WebPageContent]；
 * 纯文本按 UTF-8 严格解码，解不出就如实报"不是可读文本"，不把二进制当正文收进索引。
 * 读不到的部分（扫描页、旧版 Office、截断）各记一笔说明，随资料一起落盘。
 */
internal object KnowledgeTextExtractor {

    /** 一次收录最多读多少页 PDF：再多的正文也会被切块上限拦下，先在这里停并把话说明。 */
    const val MAX_PDF_PAGES = 2_000

    /** 纯文本一次最多读进内存的字节数：与切块的字数上限同档，留一点多字节字符的余量。 */
    const val MAX_TEXT_FILE_BYTES = 8L * 1024 * 1024

    private const val MAX_SEGMENT_CHARS = 8_000
    private val TEXT_EXTENSIONS = setOf(
        "txt", "md", "markdown", "csv", "tsv", "json", "log", "xml", "yaml", "yml",
        "properties", "ini", "srt", "vtt", "tex", "rst", "org",
    )
    private val HTML_EXTENSIONS = setOf("html", "htm")

    data class Extracted(
        val format: KnowledgeFormat,
        val segments: List<KnowledgeChunker.Segment>,
        val notes: List<String>,
    )

    /** 提供给插件解析器的格式提示；读不出格式时按纯文本处理，不阻断插件接管。 */
    fun formatHint(file: File): KnowledgeFormat {
        return try {
            val header = ByteArray(DocumentPlan.HEADER_BYTES)
            val read = file.inputStream().use { it.read(header) }
            val head = if (read > 0) header.copyOf(read) else ByteArray(0)
            val entryNames = if (DocumentPlan.looksLikeArchive(head)) {
                ZipFile(file).use { DocumentPlan.entryNames(it).names }
            } else null
            when (DocumentPlan.formatOf(head, entryNames)) {
                DocumentFormat.Pdf -> KnowledgeFormat.Pdf
                DocumentFormat.Word -> KnowledgeFormat.Word
                DocumentFormat.Presentation -> KnowledgeFormat.Presentation
                DocumentFormat.Spreadsheet -> KnowledgeFormat.Spreadsheet
                else -> KnowledgeFormat.Text
            }
        } catch (_: Exception) {
            KnowledgeFormat.Text
        }
    }

    fun extract(file: File, displayName: String, mime: String?): Extracted {
        val header = ByteArray(DocumentPlan.HEADER_BYTES)
        val read = try {
            file.inputStream().use { it.read(header) }
        } catch (failure: IOException) {
            throw KnowledgeException("KNOWLEDGE_READ_FAILED", "资料读不出来：${failure.message}", failure)
        }
        val head = if (read > 0) header.copyOf(read) else ByteArray(0)
        val entryNames = if (DocumentPlan.looksLikeArchive(head)) {
            try {
                ZipFile(file).use { DocumentPlan.entryNames(it).names }
            } catch (failure: IOException) {
                throw KnowledgeException("KNOWLEDGE_READ_FAILED", "压缩包结构读不出来：${failure.message}", failure)
            }
        } else {
            null
        }
        return when (val format = DocumentPlan.formatOf(head, entryNames)) {
            DocumentFormat.Pdf -> extractPdf(file)
            DocumentFormat.Word, DocumentFormat.Presentation, DocumentFormat.Spreadsheet ->
                extractOffice(file, format)
            DocumentFormat.LegacyOffice -> throw KnowledgeException(
                "KNOWLEDGE_UNSUPPORTED_FORMAT",
                "旧版二进制 Office（.doc/.ppt/.xls）没有可用的解析接口；请另存为 .docx/.pptx/.xlsx 后再导入。",
            )
            DocumentFormat.Unknown -> extractText(file, displayName, mime)
        }
    }

    private fun extractPdf(file: File): Extracted {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            throw KnowledgeException(
                "KNOWLEDGE_PDF_UNSUPPORTED",
                "按页取 PDF 文字需要 Android 15 及以上；这台系统读不出 PDF 文本层，扫描版与低版本系统都暂不支持收录 PDF。",
            )
        }
        val totalPages = try {
            PdfDocumentRenderer.pageCount(file)
        } catch (failure: Exception) {
            throw KnowledgeException("KNOWLEDGE_READ_FAILED", failure.message ?: "PDF 打不开", failure)
        }
        val segments = mutableListOf<KnowledgeChunker.Segment>()
        val notes = mutableListOf<String>()
        val withoutText = mutableListOf<Int>()
        val unreadable = mutableListOf<Int>()
        val pagesToRead = minOf(totalPages, MAX_PDF_PAGES)
        var start = 1
        while (start <= pagesToRead) {
            val end = minOf(start + DocumentPlan.MAX_PAGES - 1, pagesToRead)
            val reads = try {
                PdfDocumentText.readPages(file, DocumentPageWindow(start, end))
            } catch (failure: Exception) {
                throw KnowledgeException("KNOWLEDGE_READ_FAILED", failure.message ?: "PDF 正文读不出来", failure)
            }
            reads.forEach { read ->
                when (read) {
                    is DocumentPlan.PageTextRead.Text -> segments += KnowledgeChunker.Segment("第${read.pageNumber}页", read.text)
                    is DocumentPlan.PageTextRead.WithoutText -> withoutText += read.pageNumber
                    is DocumentPlan.PageTextRead.Unreadable -> unreadable += read.pageNumber
                }
            }
            start = end + 1
        }
        if (totalPages > MAX_PDF_PAGES) notes += "这份 PDF 共 $totalPages 页，只收录了前 $MAX_PDF_PAGES 页"
        if (withoutText.isNotEmpty()) notes += "第 ${withoutText.joinToString("、")} 页没有文字对象（空白页或扫描图），未收录"
        if (unreadable.isNotEmpty()) notes += "第 ${unreadable.joinToString("、")} 页读取失败，未收录"
        if (segments.isEmpty()) {
            throw KnowledgeException(
                "KNOWLEDGE_NO_TEXT",
                "这份 PDF 没有取到任何文字：扫描版没有文本层，本系统也没有 OCR 通道；请换带文本层的 PDF。",
            )
        }
        return Extracted(KnowledgeFormat.Pdf, segments, notes)
    }

    private fun extractOffice(file: File, format: DocumentFormat): Extracted {
        val document = try {
            OfficeDocumentReader.read(file, format)
        } catch (failure: Exception) {
            throw KnowledgeException("KNOWLEDGE_READ_FAILED", failure.message ?: "办公文档正文解析失败", failure)
        }
        val knowledgeFormat = when (format) {
            DocumentFormat.Word -> KnowledgeFormat.Word
            DocumentFormat.Presentation -> KnowledgeFormat.Presentation
            else -> KnowledgeFormat.Spreadsheet
        }
        val segments = mutableListOf<KnowledgeChunker.Segment>()
        val buffer = StringBuilder()
        var locator = "正文"
        var sectionKey: String? = null

        fun flush() {
            if (buffer.isNotEmpty()) {
                segments += KnowledgeChunker.Segment(locator, buffer.toString())
                buffer.setLength(0)
            }
        }

        document.blocks.forEachIndexed { index, block ->
            // 标题另起一节：出处落在章节名上，而不是整份文档一个"正文"。
            val key = when {
                block.kind == DocumentBlockKind.HEADING -> "heading#$index"
                block.section != null -> block.section
                else -> null
            }
            if (key != sectionKey || buffer.length >= MAX_SEGMENT_CHARS) flush()
            sectionKey = key
            if (block.kind == DocumentBlockKind.HEADING) locator = block.text.take(60).ifBlank { "正文" }
            else if (block.section != null) locator = block.section
            if (buffer.isNotEmpty()) buffer.append('\n')
            buffer.append(block.text)
        }
        flush()
        val notes = mutableListOf<String>()
        if (document.blocksCapped) notes += "段落数超过 ${DocumentPlan.MAX_DOCUMENT_BLOCKS} 上限，后面的段落没有收录"
        if (document.nameScanCapped) notes += "压缩包条目过多，条目名只扫了一部分"
        if (document.emptySheets.isNotEmpty()) notes += "工作表 ${document.emptySheets.joinToString("、")} 是空的"
        if (segments.isEmpty()) {
            throw KnowledgeException("KNOWLEDGE_NO_TEXT", "这份办公文档没有解析出任何正文。")
        }
        return Extracted(knowledgeFormat, segments, notes)
    }

    private fun extractText(file: File, displayName: String, mime: String?): Extracted {
        val extension = displayName.substringAfterLast('.', "").lowercase()
        val isHtml = extension in HTML_EXTENSIONS || mime?.lowercase() == "text/html"
        if (!isHtml && extension !in TEXT_EXTENSIONS && mime?.lowercase()?.startsWith("text/") != true) {
            throw KnowledgeException(
                "KNOWLEDGE_UNSUPPORTED_FORMAT",
                "这种文件（.$extension）不是可解析的文档或纯文本；目前支持 PDF、Word、PPT、Excel、常见纯文本与网页。",
            )
        }
        if (file.length() > MAX_TEXT_FILE_BYTES) {
            throw KnowledgeException(
                "KNOWLEDGE_FILE_TOO_LARGE",
                "纯文本资料一次最多读 ${MAX_TEXT_FILE_BYTES / 1024 / 1024} MiB 正文；请拆分后再导入。",
            )
        }
        val text = try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(java.nio.ByteBuffer.wrap(file.readBytes()))
                .toString()
        } catch (_: CharacterCodingException) {
            throw KnowledgeException(
                "KNOWLEDGE_UNSUPPORTED_FORMAT",
                "这份文件不是 UTF-8 文本（可能是二进制或别的编码）；请转成 UTF-8 后再导入。",
            )
        } catch (failure: IOException) {
            throw KnowledgeException("KNOWLEDGE_READ_FAILED", "资料读不出来：${failure.message}", failure)
        }
        if (text.isBlank()) throw KnowledgeException("KNOWLEDGE_NO_TEXT", "这份文本是空的，没有可收录的内容。")
        if (isHtml) {
            val page = WebPageContent.extract(text, "text/html", file.toURI().toString())
            if (page.content.isBlank()) throw KnowledgeException("KNOWLEDGE_NO_TEXT", "这份 HTML 没有解析出正文。")
            return Extracted(KnowledgeFormat.Webpage, KnowledgeChunker.paragraphs(page.content), emptyList())
        }
        return Extracted(KnowledgeFormat.Text, KnowledgeChunker.paragraphs(text), emptyList())
    }
}