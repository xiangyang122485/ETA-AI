package io.github.mangi.eta.agent.phone

import org.json.JSONObject

/**
 * vivo 本地接口与原生 provider 共用分页口径，默认第一页与旧行为一致。
 */
internal object NoteContentPaging {
    const val PAGE_CHARS = 24_000
    const val MAX_OFFSET = 1_000_000

    fun page(note: JSONObject, offset: Int): JSONObject {
        if (!note.has("content")) return note
        val content = note.optString("content")
        val start = offset.coerceIn(0, content.length)
        var end = (start + PAGE_CHARS).coerceAtMost(content.length)
        if (end < content.length && end > start && content[end - 1].isHighSurrogate()) end--
        if (end == start && start < content.length) end = (start + PAGE_CHARS).coerceAtMost(content.length)
        val clipped = end < content.length
        note.put("content", content.substring(start, end))
        if (clipped || start > 0) {
            note.put("content_chars", content.length)
                .put("content_offset", start)
                .put("content_truncated", clipped)
            if (clipped) note.put("content_next_offset", end)
        }
        return note
    }
}
