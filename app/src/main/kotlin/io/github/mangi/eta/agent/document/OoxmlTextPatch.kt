package io.github.mangi.eta.agent.document

/**
 * 在 OOXML 正文条目里做字面替换：只改文本元素里的字符数据，其余字节原样交出。
 *
 * 不用 DOM 重序列化：那会改写属性引号、属性次序与命名空间声明，办公套件对这三样比我们的读手严格得多。
 * 于是这里做的是"找到文本元素的那一段字符数据，只替换这一段"，同一条目里的标记结构一概不动。
 *
 * 元素名按去掉前缀后的本地名匹配，与 [OfficeDocumentReader] 同一口径：`w:t`、`a:t`、`m:t` 与不带前缀的
 * `t` 都算文本元素。前缀是文档自己声明的别名，不同生成器写的不一样。
 */
internal object OoxmlTextPatch {

    /** 一条替换：`all` 为假时整份文档只允许命中一处。 */
    data class Edit(val oldText: String, val newText: String, val all: Boolean)

    /** 一个文本元素：[openTagEnd]..[contentEnd] 是字符数据，[closeEnd] 是闭合标签之后。 */
    private data class Node(
        val openTagStart: Int,
        val openTagEnd: Int,
        val contentEnd: Int,
        val closeEnd: Int,
        val decoded: String,
    )

    /** 闭合标签：[start] 指向 `</`，[end] 指向 `>` 之后。 */
    private data class Close(val start: Int, val end: Int)

    /** 一个条目改完之后的结果，与每条替换在这个条目里的命中数。 */
    data class Patch(val xml: String, val hits: List<Int>, val spaceAttributesAdded: Int)

    /** 正文条目：只有这些包内条目里装着可替换的文字。 */
    fun isTextPart(name: String, format: DocumentFormat): Boolean = when (format) {
        DocumentFormat.Word -> name matches WORD_TEXT_PART
        DocumentFormat.Presentation -> name matches PRESENTATION_TEXT_PART
        DocumentFormat.Spreadsheet -> name matches SPREADSHEET_TEXT_PART
        else -> false
    }

    /** 注音算不算正文：与 [OfficeDocumentReader] 同一口径，共享字符串表里不算，其余容器里算。 */
    fun skipPhoneticRuns(format: DocumentFormat): Boolean = format == DocumentFormat.Spreadsheet

    /**
     * 先数命中：跨条目共用一份计数，允许命中一处的替换在两个条目里各出现一次也是歧义。
     *
     * [skipPhoneticRuns] 与读取侧同一条口径：共享字符串表里注音不算正文，
     * Word 与 PPT 的正文里注音算正文。按容器选同一份判据，读得到的文字与改得到的文字才是同一批。
     */
    fun count(xml: String, edits: List<Edit>, skipPhoneticRuns: Boolean): List<Int> {
        val nodes = textNodes(xml, skipPhoneticRuns)
        return edits.map { edit -> nodes.sumOf { node -> occurrences(node.decoded, edit.oldText) } }
    }

    /**
     * 再改：[budget] 与 [count] 同下标，给出每条替换还能命中几次。
     *
     * 额度用完就不再改，于是"整份文档只有一处"由计数决定，而不是由条目次序决定改到哪一处。
     */
    fun apply(xml: String, edits: List<Edit>, budget: List<Int>, skipPhoneticRuns: Boolean): Patch {
        val remaining = budget.toIntArray()
        val hits = MutableList(edits.size) { 0 }
        var addedSpaceAttributes = 0
        val builder = StringBuilder(xml.length + 64)
        var cursor = 0
        textNodes(xml, skipPhoneticRuns).forEach { node ->
            var content = node.decoded
            edits.forEachIndexed { index, edit ->
                if (remaining[index] <= 0) return@forEachIndexed
                val found = occurrences(content, edit.oldText)
                if (found == 0) return@forEachIndexed
                val allowance = minOf(found, remaining[index])
                content = replace(content, edit.oldText, edit.newText, allowance)
                remaining[index] -= allowance
                hits[index] += allowance
            }
            if (content == node.decoded) return@forEach
            var openTag = xml.substring(node.openTagStart, node.openTagEnd)
            // 正文首尾的空格只有带 xml:space="preserve" 时才保得住：新文字带空格就补这个属性。
            if (needsSpaceAttribute(content) && !openTag.contains("xml:space")) {
                openTag = insertSpaceAttribute(openTag)
                addedSpaceAttributes++
            }
            builder.append(xml, cursor, node.openTagStart)
            builder.append(openTag)
            builder.append(encode(content))
            builder.append(xml, node.contentEnd, node.closeEnd)
            cursor = node.closeEnd
        }
        builder.append(xml, cursor, xml.length)
        return Patch(builder.toString(), hits, addedSpaceAttributes)
    }

    private fun occurrences(text: String, needle: String): Int {
        if (needle.isEmpty()) return 0
        var count = 0
        var from = 0
        while (true) {
            val found = text.indexOf(needle, from)
            if (found < 0) return count
            count++
            from = found + needle.length
        }
    }

    private fun replace(text: String, needle: String, replacement: String, limit: Int): String {
        val builder = StringBuilder(text.length)
        var from = 0
        var done = 0
        while (done < limit) {
            val found = text.indexOf(needle, from)
            if (found < 0) break
            builder.append(text, from, found)
            builder.append(replacement)
            from = found + needle.length
            done++
        }
        builder.append(text, from, text.length)
        return builder.toString()
    }

    private fun needsSpaceAttribute(content: String): Boolean =
        content.isNotEmpty() && (content.first().isWhitespace() || content.last().isWhitespace())

    private fun insertSpaceAttribute(openTag: String): String {
        val selfClosed = openTag.endsWith("/>")
        val body = if (selfClosed) openTag.dropLast(2) else openTag.dropLast(1)
        return "$body xml:space=\"preserve\"${if (selfClosed) "/>" else ">"}"
    }

    /**
     * 扫出一个条目里所有文本元素的字符数据段。
     *
     * 依据的是 OOXML 里"文本元素不含子元素"这一条：开标签到闭合标签之间整段当字符数据处理。
     * 开标签里的 `>` 可能是属性值的一部分，所以按引号收标签尾。
     * 闭合标签的前缀和本地名都要与开标签一致才算成对；配不上对的整段原样交出，不做任何修改。
     * [skipPhoneticRuns] 为真时，祖先里出现 `rPh` 的文本元素跳过：那是日语注音，与正文里的原字同形但不是原字。
     */
    private fun textNodes(part: String, skipPhoneticRuns: Boolean): List<Node> {
        val nodes = mutableListOf<Node>()
        val ancestors = mutableListOf<String>()
        var index = 0
        while (index < part.length) {
            val open = part.indexOf('<', index)
            if (open < 0) break
            val nameStart = open + 1
            if (nameStart >= part.length) break
            val head = part[nameStart]
            if (head == '/' || head == '!' || head == '?') {
                if (head == '/') {
                    val closed = localName(part.substring(nameStart + 1, part.nameEndOf(nameStart + 1)))
                    if (ancestors.lastOrNull() == closed) ancestors.removeAt(ancestors.lastIndex)
                }
                index = part.indexOf('>', nameStart).takeIf { it >= 0 }?.plus(1) ?: break
                continue
            }
            val nameEnd = part.nameEndOf(nameStart)
            val tagName = part.substring(nameStart, nameEnd)
            if (nameEnd >= part.length) break
            val afterName = part[nameEnd]
            if (afterName != '>' && afterName != '/' && !afterName.isWhitespace()) {
                index = nameEnd
                continue
            }
            val tagEnd = part.tagEndOf(nameEnd)
            if (tagEnd < 0) break
            // [tagEnd] 由 [tagEndOf] 返回，指向 `>` 之后一位，所以自闭合的 `/` 在它前第二格。
            if (tagEnd >= 2 && part[tagEnd - 2] == '/') {
                // 自闭合的文本元素没有正文，改不了，也不进祖先栈。
                index = tagEnd
                continue
            }
            ancestors += localName(tagName)
            if (localName(tagName) != TEXT_LOCAL_NAME) {
                index = tagEnd
                continue
            }
            val close = part.closingOf(tagEnd, tagName)
            if (close == null) {
                // 配不上闭合标签：整段原样交出，这一层也不能留在祖先栈里。
                ancestors.removeAt(ancestors.lastIndex)
                index = tagEnd
                continue
            }
            if (!skipPhoneticRuns || !ancestors.contains(PHONETIC_LOCAL_NAME)) {
                nodes += Node(
                    openTagStart = open,
                    openTagEnd = tagEnd,
                    contentEnd = close.start,
                    closeEnd = close.end,
                    decoded = decode(part.substring(tagEnd, close.start)),
                )
            }
            if (ancestors.lastOrNull() == TEXT_LOCAL_NAME) ancestors.removeAt(ancestors.lastIndex)
            index = close.end
        }
        return nodes
    }

    /**
     * 元素名的结束下标：名字由字母、数字、点、下划线、连字符与命名空间分隔符 `:` 组成，其余字符不属于元素名。
     *
     * `:` 必须在内：OOXML 的正文元素全都写成带前缀的样子（`w:t`、`a:t`），把它当名字的一部分才能一次扫到标签尾。
     */
    private fun String.nameEndOf(from: Int): Int {
        var index = from
        while (index < length && (this[index].isLetterOrDigit() || this[index] == '.' || this[index] == '_' ||
                this[index] == '-' || this[index] == ':')
        ) {
            index++
        }
        return index
    }

    /** 标签尾：引号里面的 `>` 不算。返回 `>` 之后的下标，扫不到返回 -1。 */
    private fun String.tagEndOf(from: Int): Int {
        var index = from
        var quote = ' '
        while (index < length) {
            val char = this[index]
            when {
                quote != ' ' -> if (char == quote) quote = ' '
                char == '"' || char == '\'' -> quote = char
                char == '>' -> return index + 1
            }
            index++
        }
        return -1
    }

    /** 从 [from] 起找与 [tagName] 配对的闭合标签；找不到返回 null。 */
    private fun String.closingOf(from: Int, tagName: String): Close? {
        var search = from
        while (true) {
            val at = indexOf("</", search)
            if (at < 0) return null
            val nameEnd = nameEndOf(at + 2)
            if (substring(at + 2, nameEnd) == tagName) {
                var index = nameEnd
                while (index < length && this[index].isWhitespace()) index++
                if (index < length && this[index] == '>') return Close(at, index + 1)
            }
            search = at + 2
        }
    }

    private fun localName(name: String): String = name.substringAfterLast(':')

    private const val TEXT_LOCAL_NAME = "t"
    private const val PHONETIC_LOCAL_NAME = "rPh"
    private const val MAX_ENTITY_CHARS = 12

    /** 五个预定义实体与十进制、十六进制数字实体；认不出的 `&` 原样留着。 */
    private fun decode(text: String): String {
        if (text.indexOf('&') < 0) return text
        val builder = StringBuilder(text.length)
        var index = 0
        while (index < text.length) {
            val amp = text.indexOf('&', index)
            if (amp < 0) {
                builder.append(text, index, text.length)
                break
            }
            builder.append(text, index, amp)
            val semicolon = text.indexOf(';', amp + 1)
            val entity = if (semicolon < 0 || semicolon - amp > MAX_ENTITY_CHARS) null else text.substring(amp + 1, semicolon)
            val resolved = entity?.let { name ->
                when (name) {
                    "amp" -> "&"
                    "lt" -> "<"
                    "gt" -> ">"
                    "quot" -> "\""
                    "apos" -> "'"
                    else -> numeric(name)?.toString()
                }
            }
            if (resolved == null) {
                builder.append('&')
                index = amp + 1
            } else {
                builder.append(resolved)
                index = semicolon + 1
            }
        }
        return builder.toString()
    }

    private fun numeric(entity: String): Char? {
        if (!entity.startsWith("#")) return null
        val hex = entity.startsWith("#x") || entity.startsWith("#X")
        val code = entity.substring(if (hex) 2 else 1).toIntOrNull(if (hex) 16 else 10) ?: return null
        return if (code in 0..0xFFFF) code.toChar() else null
    }

    /** 写回时只转义 `&`、`<`、`>`：引号在字符数据里合法，留着不动可以让差异更小。 */
    private fun encode(text: String): String = buildString(text.length + 16) {
        text.forEach { char ->
            when (char) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                else -> append(char)
            }
        }
    }

    private val WORD_TEXT_PART =
        Regex("""^word/(document|footnotes|endnotes|comments)\.xml$|^word/(header|footer)\d*\.xml$""")
    private val PRESENTATION_TEXT_PART =
        Regex("""^ppt/(slides|notesSlides|slideMasters|slideLayouts)/[^/]+\.xml$""")
    private val SPREADSHEET_TEXT_PART =
        Regex("""^xl/sharedStrings\.xml$|^xl/worksheets/[^/]+\.xml$|^xl/comments\d*\.xml$""")
}
