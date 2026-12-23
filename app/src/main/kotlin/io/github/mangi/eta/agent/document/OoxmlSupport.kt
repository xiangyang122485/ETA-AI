package io.github.mangi.eta.agent.document

import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * OOXML 三个容器共用的外壳：转义、控制字符、压缩包与文档属性。
 *
 * 关系表、内容类型表和主题这三样缺任一个，Excel、PowerPoint、WPS 都会直接判文件损坏；
 * 因此这一层只允许被三个写手调用，不接受调用方传进来的自定义包结构。
 */
internal object OoxmlSupport {
    class Counter {
        var droppedControlChars: Int = 0
    }

    /**
     * 一次生成的产物：字节、被剔掉的控制字符数，以及这个容器里每张图实际占的盒子。
     *
     * [placed] 由写手在落笔时收集：回执要报"文件里的那一个"，而不是绑定阶段以为的那一个（幻灯片正文区与要点共存时会不同）。
     */
    data class Payload(val bytes: ByteArray, val droppedControlChars: Int, val placed: List<PlacedImage> = emptyList())

    /**
     * 包内条目：文本部件给 [xml]，媒体条目给原始字节。
     *
     * 图片一律带原始字节，不重编码：把 PNG 转成 JPEG 是有损改动，而文件里、回执里都看不出被换过。
     */
    class Part(val name: String, val bytes: ByteArray) {
        constructor(name: String, xml: String) : this(name, xml.toByteArray(Charsets.UTF_8))

        val isTextual: Boolean get() = name.endsWith(".xml") || name.endsWith(".rels")

        /** 只在判错与日志里用：媒体条目的字节不是文本，不许被当成 XML 打印出去。 */
        fun describe(): String = if (isTextual) "${bytes.size} 字节文本" else "${bytes.size} 字节二进制"
    }

    const val W_NS = "http://schemas.openxmlformats.org/wordprocessingml/2006/main"
    const val A_NS = "http://schemas.openxmlformats.org/drawingml/2006/main"
    const val WP_NS = "http://schemas.openxmlformats.org/drawingml/2006/wordprocessingDrawing"
    const val PIC_NS = "http://schemas.openxmlformats.org/drawingml/2006/picture"
    const val P_NS = "http://schemas.openxmlformats.org/presentationml/2006/main"
    const val R_NS = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
    const val SHEET_NS = "http://schemas.openxmlformats.org/spreadsheetml/2006/main"
    const val REL_PKG_NS = "http://schemas.openxmlformats.org/package/2006/relationships"
    const val CONTENT_NS = "http://schemas.openxmlformats.org/package/2006/content-types"
    const val CORE_NS = "http://schemas.openxmlformats.org/package/2006/metadata/core-properties"
    const val DC_NS = "http://purl.org/dc/elements/1.1/"
    const val DCTERMS_NS = "http://purl.org/dc/terms/"
    const val DCMITYPE_NS = "http://purl.org/dc/dcmitype/"
    const val XSI_NS = "http://www.w3.org/2001/XMLSchema-instance"
    const val VT_NS = "http://schemas.openxmlformats.org/officeDocument/2006/docPropsVTypes"
    const val EXTENDED_NS = "http://schemas.openxmlformats.org/officeDocument/2006/extended-properties"
    const val REL_BASE = "http://schemas.openxmlformats.org/officeDocument/2006/relationships/"

    const val XML_HEAD = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"

    /**
     * XML 1.0 不接受的控制字符逐条去掉并计数。
     *
     * 计数要报出去：这些字符是被删掉的正文，写手不能把"少了字"讲成"写完了"。
     */
    fun clean(text: String, counter: Counter): String {
        if (text.isEmpty()) return text
        var index = text.indexOfFirst { it.code < 0x20 && it != '\n' && it != '\r' && it != '\t' }
        if (index < 0) return text
        val builder = StringBuilder(text.length)
        builder.append(text, 0, index)
        while (index < text.length) {
            val char = text[index]
            if (char == '\n' || char == '\r' || char == '\t' || char.code >= 0x20) {
                builder.append(char)
            } else {
                counter.droppedControlChars += 1
            }
            index++
        }
        return builder.toString()
    }

    fun escape(value: String): String = buildString(value.length + 16) {
        value.forEach { char ->
            when (char) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&apos;")
                else -> append(char)
            }
        }
    }

    /**
     * 内容类型表：两条固定 Default、主件与各部件的 Override，外加图片带来的按扩展名 Default。
     *
     * 媒体条目必须走 `Default Extension=`：它没有单一的 PartName 可登记，少这一条时 Office 判包损坏，
     * 而我们自己的读手照样读得回来。
     */
    fun packagePart(
        contentTypes: List<Pair<String, String>>,
        mainTarget: String,
        mainType: String,
        mediaDefaults: List<Pair<String, String>> = emptyList(),
    ): String = buildString {
        append(XML_HEAD)
        append("<Types xmlns=\"$CONTENT_NS\">")
        append("<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>")
        append("<Default Extension=\"xml\" ContentType=\"application/xml\"/>")
        mediaDefaults.forEach { (extension, type) -> append("<Default Extension=\"$extension\" ContentType=\"$type\"/>") }
        append("<Override PartName=\"${partName(mainTarget)}\" ContentType=\"$mainType\"/>")
        append("<Override PartName=\"/docProps/core.xml\" ContentType=\"application/vnd.openxmlformats-package.core-properties+xml\"/>")
        contentTypes.forEach { (part, type) -> append("<Override PartName=\"${partName(part)}\" ContentType=\"$type\"/>") }
        append("</Types>")
    }

    /**
     * 部件名必须是以单个斜杠起头的绝对路径：写成 `//word/document.xml` 时 Office 认不出这个部件，
     * 打开时判「内容有问题，需要修复」——而我们自己的读手照样读得回来，所以在离机看不出来。
     */
    private fun partName(name: String): String = "/" + name.trimStart('/')

    /**
     * 包级关系表只有主件与文档属性两条。
     *
     * `docProps/app.xml` 有意不写：它只是统计信息，字段又有固定次序，
     * 少一个部件比写错次序更容易被办公套件判成损坏。
     */
    fun rootRels(mainTarget: String): String = buildString {
        append(XML_HEAD)
        append("<Relationships xmlns=\"$REL_PKG_NS\">")
        append("<Relationship Id=\"rId1\" Type=\"${REL_BASE}officeDocument\" Target=\"$mainTarget\"/>")
        append("<Relationship Id=\"rId2\" Type=\"${REL_BASE}core-properties\" Target=\"docProps/core.xml\"/>")
        append("</Relationships>")
    }

    fun coreXml(title: String, subtitle: String?, author: String?): String {
        val stamp = UTC_FORMAT.format(Date())
        val creator = (author ?: "Eta").ifBlank { "Eta" }
        return XML_HEAD +
            "<cp:coreProperties xmlns:cp=\"$CORE_NS\" xmlns:dc=\"$DC_NS\" xmlns:dcterms=\"$DCTERMS_NS\" " +
            "xmlns:dcmitype=\"$DCMITYPE_NS\" xmlns:xsi=\"$XSI_NS\">" +
            "<dc:title>${escape(title.ifBlank { "未命名文档" })}</dc:title>" +
            "<dc:subject>${escape(subtitle.orEmpty())}</dc:subject>" +
            "<dc:creator>${escape(creator)}</dc:creator>" +
            "<cp:lastModifiedBy>${escape(creator)}</cp:lastModifiedBy>" +
            "<dcterms:created xsi:type=\"dcterms:W3CDTF\">$stamp</dcterms:created>" +
            "<dcterms:modified xsi:type=\"dcterms:W3CDTF\">$stamp</dcterms:modified>" +
            "</cp:coreProperties>"
    }

    /**
     * A、B、…、Z、AA：只有一种列名写法，读取侧缺列号时补的名字才与写出的一致。
     */
    fun columnName(index: Int): String {
        // 0 传进来会循环零次、返回空串，于是格子写成 r="1" 这种没有列字母的引用，包仍然是合法 XML、
        // 只在 Excel 打开时才炸，所以这里要响，不能让它安静地组出一个坏表。
        require(index >= 1) { "列名从 1 起算，收到 $index" }
        var remaining = index
        val builder = StringBuilder()
        while (remaining > 0) {
            builder.insert(0, 'A' + (remaining - 1) % 26)
            remaining = (remaining - 1) / 26
        }
        return builder.toString()
    }

    /** 关系表一条记录。 */
    fun relationship(id: String, type: String, target: String): String =
        "<Relationship Id=\"$id\" Type=\"$type\" Target=\"$target\"/>"

    fun relationships(vararg entries: String): String =
        XML_HEAD + "<Relationships xmlns=\"$REL_PKG_NS\">" + entries.joinToString("") + "</Relationships>"

    fun zip(parts: List<Part>, counter: Counter): Payload {
        val output = ByteArrayOutputStream(64 * 1024)
        ZipOutputStream(output).use { archive ->
            archive.setMethod(ZipOutputStream.DEFLATED)
            parts.forEach { part ->
                if (part.name.isBlank()) {
                    throw DocumentSpecException("WRITE_PART_INVALID", "包内条目名为空")
                }
                archive.putNextEntry(ZipEntry(part.name))
                val bytes = part.bytes
                if (bytes.size.toLong() > DocumentWritePlan.MAX_OUTPUT_BYTES) {
                    throw DocumentSpecException(
                        "WRITE_OUTPUT_TOO_LARGE",
                        "条目 ${part.name}（${part.describe()}）超过单次生成上限 ${DocumentWritePlan.MAX_OUTPUT_BYTES} 字节",
                    )
                }
                archive.write(bytes)
                archive.closeEntry()
            }
        }
        return Payload(output.toByteArray(), counter.droppedControlChars)
    }

    private val UTC_FORMAT = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.ROOT).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }
}
