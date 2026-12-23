package io.github.mangi.eta.agent.knowledge

/**
 * 把解析出的正文切成可召回的块。
 *
 * 块是召回与引用的单位：太大则一次命中送出一整页无关正文，太小则出处碎得没法引用。
 * 目标 1200 字、硬上限 2000 字：连续的小段（段落、表格行、幻灯片块）合并到目标值，
 * 单段超过硬上限才切开，切点优先落在换行上，出处带上分段序号。
 *
 * 这一层不碰 Android 类型，也不读文件：输入是带出处的段落列表，输出是带出处的块，
 * 上限与截断说明都能离机逐条测。
 */
internal object KnowledgeChunker {

    const val TARGET_CHUNK_CHARS = 1_200
    const val MAX_CHUNK_CHARS = 2_000
    const val MAX_CHUNKS = KnowledgeStore.MAX_CHUNKS_PER_DOC

    /** 单份资料送进索引的正文合计上限：超过就停，并把"没切完"报出去。 */
    const val MAX_TOTAL_CHARS = 2_000_000

    /** 一段带出处的正文：页、章节、幻灯片或段落。 */
    data class Segment(val locator: String, val text: String)

    data class Draft(val locator: String, val text: String)

    /** [capped] 为真时块数或字数只算到停下的那一处；[capReason] 说清是哪条上限拦的。 */
    data class Result(val chunks: List<Draft>, val capped: Boolean, val capReason: String?)

    fun chunk(segments: List<Segment>): Result {
        val meaningful = segments.map { Segment(it.locator, it.text.trim()) }.filter { it.text.isNotEmpty() }
        val chunks = mutableListOf<Draft>()
        var usedChars = 0L
        val buffer = StringBuilder()
        var bufferFirstLocator = ""
        var bufferLastLocator = ""

        fun flush() {
            if (buffer.isEmpty()) return
            val locator = if (bufferFirstLocator == bufferLastLocator) bufferFirstLocator
            else "$bufferFirstLocator–$bufferLastLocator"
            chunks += Draft(locator, buffer.toString())
            usedChars += buffer.length
            buffer.setLength(0)
            bufferFirstLocator = ""
            bufferLastLocator = ""
        }

        fun append(locator: String, text: String) {
            if (buffer.isEmpty()) bufferFirstLocator = locator else buffer.append('\n')
            buffer.append(text)
            bufferLastLocator = locator
        }

        meaningful.forEachIndexed { index, segment ->
            val text = segment.text
            if (text.length > MAX_CHUNK_CHARS) {
                flush()
                var from = 0
                var part = 1
                while (from < text.length) {
                    if (chunks.size >= MAX_CHUNKS || usedChars >= MAX_TOTAL_CHARS) {
                        return cappedResult(chunks, usedChars)
                    }
                    val end = cutPoint(text, from)
                    val piece = text.substring(from, end)
                    chunks += Draft("${segment.locator}·part$part", piece)
                    usedChars += piece.length
                    from = end
                    part++
                }
                return@forEachIndexed
            }
            if (buffer.isNotEmpty() && buffer.length + 1 + text.length > TARGET_CHUNK_CHARS) flush()
            append(segment.locator, text)
            if (buffer.length >= TARGET_CHUNK_CHARS) flush()
            // 只有后面还有正文时才报"没切完"：上限恰好落在最后一段末尾不算截断。
            if (index < meaningful.lastIndex && (chunks.size >= MAX_CHUNKS || usedChars >= MAX_TOTAL_CHARS)) {
                flush()
                return cappedResult(chunks, usedChars)
            }
        }
        flush()
        return Result(chunks, capped = false, capReason = null)
    }

    /**
     * 硬切一段超长正文的切点：不超过 from + MAX_CHUNK_CHARS，优先落在窗口后段的最后一个换行上，
     * 没有换行才硬切——把一句话拦腰截断比多占一点块空间更伤召回。
     */
    private fun cutPoint(text: String, from: Int): Int {
        val hardEnd = minOf(text.length, from + MAX_CHUNK_CHARS)
        if (hardEnd == text.length) return hardEnd
        val softFloor = from + MAX_CHUNK_CHARS * 3 / 5
        val newline = text.lastIndexOf('\n', hardEnd - 1)
        return if (newline >= softFloor) newline + 1 else hardEnd
    }

    private fun cappedResult(chunks: List<Draft>, usedChars: Long): Result {
        val reason = if (chunks.size >= MAX_CHUNKS) {
            "单份资料最多 $MAX_CHUNKS 块，后面的正文没有收录"
        } else {
            "单份资料正文最多 $MAX_TOTAL_CHARS 字（已收 $usedChars 字），后面的正文没有收录"
        }
        return Result(chunks, capped = true, capReason = reason)
    }

    /**
     * 把整段纯文本按空行切成段落；每段带一个序号出处。
     * 网页正文与 txt/md 走这条路：空行是这类文本唯一稳定的分段信号。
     */
    fun paragraphs(text: String, locatorPrefix: String = "段"): List<Segment> {
        val segments = mutableListOf<Segment>()
        var ordinal = 0
        text.split(Regex("\n[ \\t]*\n")).forEach { paragraph ->
            val body = paragraph.trim()
            if (body.isEmpty()) return@forEach
            ordinal++
            segments += Segment("$locatorPrefix$ordinal", body)
        }
        // 整份文本没有一个空行时不能交白卷：按行切，每 MAX_CHUNK_CHARS 内的行归一段。
        if (segments.isEmpty() && text.isNotBlank()) {
            val lines = text.lines().filter(String::isNotBlank)
            val buffer = StringBuilder()
            lines.forEach { line ->
                if (buffer.isNotEmpty() && buffer.length + 1 + line.length > MAX_CHUNK_CHARS) {
                    ordinal++
                    segments += Segment("$locatorPrefix$ordinal", buffer.toString())
                    buffer.setLength(0)
                }
                if (buffer.isNotEmpty()) buffer.append('\n')
                buffer.append(line.trim())
            }
            if (buffer.isNotEmpty()) {
                ordinal++
                segments += Segment("$locatorPrefix$ordinal", buffer.toString())
            }
        }
        return segments
    }
}