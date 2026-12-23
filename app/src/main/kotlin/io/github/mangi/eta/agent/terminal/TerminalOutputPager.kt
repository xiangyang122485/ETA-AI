package io.github.mangi.eta.agent.terminal

import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/**
 * 一次命令抓回来的输出先留在内存里分页，页给不完不等于没有。
 *
 * 只做内存留档：终端正文可能带口令、日志可能带他的数据，落盘等于把这些交给别人的读取面。
 */
internal object TerminalOutputPager {
    /** 留最近几次；再多就丢最早的，旧编号按失效处理，不假装还能读。 */
    private const val MAX_ENTRIES = 6

    /** 留档总量上限（字符数）：一次命令最多抓 256 KB 输出，这里够装下约四次满额输出。 */
    private const val MAX_TOTAL_CHARS = 1_000_000

    const val DEFAULT_PAGE_CHARS = 16_000

    /**
     * 切页是按字符/字节来的，不是按行：续读的第一页开头完全可能是上一行剩下的半截。
     * 不写明这一点，模型会把它读成"输出乱序"或"工具切错了"，然后花掉一轮去怀疑命令重跑。
     */
    const val PAGE_NOTE = "续读按字符或字节切页，切点可能落在行中间：这一页开头可能是上一行剩余的部分，" +
        "随后才是整行。这不是输出乱序，也不表示命令被重复执行，不应因此再次执行该命令。"

    private val lock = Any()

    private val entries = object : LinkedHashMap<String, Map<String, String>>(16, 0.75f, true) {}

    /**
     * 把各路输出一页一页交出去，并给出接着读剩下的路。
     *
     * @param streams 输出流名到完整正文，顺序即写进结果的顺序。
     * @param capped 抓取阶段就被字节上限削过的流——那一部分是真没了，分页读不回来。
     */
    fun attach(
        result: JSONObject,
        streams: Map<String, String>,
        pageChars: Int = DEFAULT_PAGE_CHARS,
        capped: Set<String> = emptySet(),
        offset: Int = 0,
        outputId: String? = null,
    ): JSONObject = synchronized(lock) {
        val id = outputId ?: streams.values.firstOrNull { it.length > offset + pageChars }?.let { store(streams) }
        var midline = false
        if (id != null) {
            result.put("output_id", id)
        } else {
            result.remove("output_id")
        }
        for ((key, text) in streams) {
            val page = slice(text, offset, pageChars)
            val next = offset + page.length
            val hasMore = next < text.length
            result.put(key, page)
            result.put("${key}_chars", text.length)
            result.put("${key}_offset", offset)
            result.put("${key}_has_more", hasMore)
            if (hasMore) {
                result.put("next_${key}_offset", next)
            } else {
                result.remove("next_${key}_offset")
            }
            // 分页没给完的部分还能读；只有抓取被字节上限削过才算真丢，两种情况不许共用一个旗子。
            result.put("${key}_truncated", hasMore || key in capped)
            // 只有确实切在两个换行之间才旗标；第一页（offset=0）和空页都不算"半行开头"。
            if (page.isNotEmpty() && offset > 0 && offset <= text.length && text[offset - 1] != '\n') {
                result.put("${key}_starts_midline", true)
                midline = true
            }
        }
        if (midline) {
            result.put("page_note", PAGE_NOTE)
        }
        if (capped.isNotEmpty()) {
            result.put("output_capped", true)
            result.put("output_capped_streams", JSONArray(capped.toList()))
        }
        result
    }

    /** action=read_output 的正文续读：编号失效要明说，不许回一段空文本冒充读完了。 */
    fun readJson(
        outputId: String,
        stream: String,
        offset: Int,
        pageChars: Int = DEFAULT_PAGE_CHARS,
        allowedStreams: Set<String>,
    ): String {
        val base = JSONObject()
            .put("ok", true)
            .put("tool", "terminal")
            .put("action", "read_output")
            .put("output_id", outputId)
            .put("stream", stream)
        if (outputId.isBlank()) {
            return base.put("ok", false)
                .put("code", "INVALID_ARGUMENT")
                .put("message", "read_output 需要 exec 返回里的 output_id")
                .toString()
        }
        val retained = synchronized(lock) { entries[outputId] }
            ?: return base.put("ok", false)
                .put("code", "OUTPUT_EXPIRED")
                .put(
                    "message",
                    "该输出已不在留档中（仅保留最近 $MAX_ENTRIES 次命令的结果）。" +
                        "如需再次读取，请收窄命令输出（head/tail/grep/更小的时间窗），" +
                        "长时间运行的任务改用 terminal_job；其输出写入日志文件，不受该留档条数限制。",
                )
                .toString()
        val text = retained[stream]
        if (text == null || stream !in allowedStreams) {
            return base.put("ok", false)
                .put("code", "INVALID_ARGUMENT")
                .put("message", "stream 只支持 ${allowedStreams.joinToString("/")}，这份输出里没有「$stream」")
                .toString()
        }
        return attach(
            base,
            mapOf(stream to text),
            pageChars = pageChars,
            offset = offset.coerceIn(0, text.length),
            outputId = outputId,
        ).toString()
    }

    /** 文件窗口算出来的三个数：这一段从哪起、前面还有没有、后面该从哪接着读。 */
    internal class FileWindow(
        val offsetBytes: Long,
        val hasEarlier: Boolean,
        val nextOffsetBytes: Long?,
    )

    /**
     * 算文件窗口。[startBytes] 必须是设备侧这一页实际使用的起点，不是请求里那个原始偏移：
     * 偏移越界时设备侧会夹到最后一个完整窗口，夹过之后的起点才配拿去当游标。
     *
     * [consumedBytes] 是这一页真正交出去的字节数（已经去掉页首尾那半个字符），
     * 所以 next 永远落在字符边界上：下一页不会重复半个字，也不会跳过半个字。
     */
    fun fileWindow(totalBytes: Long, startBytes: Long, consumedBytes: Int): FileWindow {
        val start = startBytes.coerceIn(0L, totalBytes.coerceAtLeast(0L))
        val end = start + consumedBytes
        return FileWindow(
            offsetBytes = start,
            hasEarlier = start > 0L,
            nextOffsetBytes = if (end < totalBytes) end else null,
        )
    }

    /** 设备侧回的一段窗口字节换算成的正文与窗口。 */
    internal class FilePage(val text: String, val window: FileWindow)

    /**
     * 把设备侧读回的窗口字节换算成正文和游标：页首那半个字符丢掉，页尾那半个退回下一页。
     *
     * [startBytes] 是设备侧实际用的起点（越界夹过之后的那个数），不是请求里的原始偏移。
     */
    fun filePage(totalBytes: Long, startBytes: Long, raw: ByteArray): FilePage {
        val dropped = dropLeadingPartialChar(raw)
        var text = raw.copyOfRange(dropped, raw.size).decodeToString()
        // 区间两头都可能落在一个汉字中间：留着只是一个乱码方块，退回上一页/下一页各半个字节比切成两半强。
        while (text.endsWith("\uFFFD")) text = text.dropLast(1)
        // 日志本身不是 UTF-8 时，乱码方块重新编码会比原字节长——游标只按实际读到的字节走，宁可重叠不许跳过。
        val consumed = minOf(text.toByteArray(Charsets.UTF_8).size, raw.size - dropped)
        return FilePage(text, fileWindow(totalBytes, startBytes + dropped, consumed))
    }

    /**
     * 把窗口的开头推到字符边界：从中间切开的字节只可能是上一字符的尾巴，留着就是一个乱码方块。
     *
     * 返回丢掉几个字节；调用方把它加进起点，页数与游标才不会错位。
     */
    fun dropLeadingPartialChar(bytes: ByteArray): Int {
        var dropped = 0
        while (dropped < bytes.size && bytes[dropped].toInt() and 0xC0 == 0x80) dropped++
        return dropped
    }

    /**
     * 正文来自设备上的文件时不用内存留档——文件本身就是续读的凭据，偏移改成按字节算。
     *
     * 字节而不是字符：续读要能把同一个汉字完整读回来，宁可重叠几个字节。
     */
    fun attachBytePage(
        result: JSONObject,
        key: String,
        window: FileWindow,
        totalBytes: Long,
    ): JSONObject {
        val hasMore = window.nextOffsetBytes != null
        result.put("${key}_bytes", totalBytes)
        result.put("${key}_offset_bytes", window.offsetBytes)
        result.put("${key}_has_more", hasMore)
        result.put("${key}_has_earlier", window.hasEarlier)
        if (hasMore) {
            result.put("next_${key}_offset_bytes", window.nextOffsetBytes)
        } else {
            result.remove("next_${key}_offset_bytes")
        }
        result.put("${key}_truncated", hasMore || window.hasEarlier)
        // 按字节开窗，前面有内容就等于这一页可能从半行开始；这里不回头看那个字节，只说"可能"。
        if (window.hasEarlier) {
            result.put("page_note", PAGE_NOTE)
        }
        return result
    }

    /** 留档被进程回收或超出容量时按失效处理，绝不在这里悄悄返回半截。 */
    fun clear() = synchronized(lock) {
        entries.clear()
    }

    private fun store(streams: Map<String, String>): String {
        val id = "ot-" + UUID.randomUUID().toString().take(8)
        entries[id] = streams.toMap()
        while (entries.size > MAX_ENTRIES) {
            val oldest = entries.keys.firstOrNull() ?: break
            entries.remove(oldest)
        }
        while (entries.size > 1 && entries.values.sumOf { stream -> stream.values.sumOf { it.length } } > MAX_TOTAL_CHARS) {
            entries.remove(entries.keys.first())
        }
        return id
    }

    /** 按字符切一页，末尾落在代理对中间就往回收，避免把一个 emoji 切成两半。 */
    private fun slice(text: String, offset: Int, pageChars: Int): String {
        if (offset >= text.length) return ""
        val end = (offset + pageChars).coerceAtMost(text.length)
        val cut = if (end < text.length && text[end - 1].isHighSurrogate()) end - 1 else end
        return text.substring(offset, cut.coerceAtLeast(offset))
    }
}
