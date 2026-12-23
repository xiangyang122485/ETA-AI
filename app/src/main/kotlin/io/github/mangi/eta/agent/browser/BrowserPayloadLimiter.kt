package io.github.mangi.eta.agent.browser

import org.json.JSONObject

/** 浏览器文本结果的最终 UTF-8 载荷闸门。 */
internal object BrowserPayloadLimiter {
    const val MAX_BYTES = 12 * 1024

    fun serialize(envelope: JSONObject, maxBytes: Int = MAX_BYTES): String {
        require(maxBytes >= 512)

        fun encodedSize(): Int = envelope.toString().toByteArray(Charsets.UTF_8).size

        envelope.optJSONArray("elements")?.let { elements ->
            if (encodedSize() > maxBytes) {
                val reported = elements.length()
                envelope.put("elements_truncated", true)
                envelope.put("truncated", true)
                while (elements.length() > 1 && encodedSize() > maxBytes) {
                    elements.remove(elements.length() - 1)
                    envelope.put("element_count", elements.length())
                }
                if (elements.length() == reported) {
                    envelope.remove("elements_truncated")
                } else {
                    // 闸门砍掉的每一条都得还能翻回来：续读位置按真正给出去的条数重算，
                    // 不许留一个网页那边算好的旧位置骗模型说"后面没有了"。
                    val offset = envelope.optInt("element_offset", 0).coerceAtLeast(0)
                    val matched = envelope.optInt("matched_elements", reported)
                    val next = offset + elements.length()
                    envelope.put("next_element_offset", next)
                    envelope.put("has_more_elements", next < matched)
                    envelope.put("dropped_elements", matched - next)
                }
            }
        }

        if (encodedSize() > maxBytes && envelope.has("text")) {
            val original = envelope.optString("text")
            val offset = envelope.optInt("offset", 0).coerceAtLeast(0)
            envelope.put("payload_truncated", true)
            envelope.put("truncated", true)
            envelope.put("text", "")
            envelope.put("returned_chars", 0)
            envelope.put("next_offset", offset)

            var bestEnd = 0
            var low = 0
            var high = original.length
            while (low <= high) {
                val midpoint = (low + high) ushr 1
                val safeEnd = safePrefixEnd(original, midpoint)
                envelope.put("text", original.substring(0, safeEnd))
                envelope.put("returned_chars", safeEnd)
                envelope.put("next_offset", offset + safeEnd)
                if (encodedSize() <= maxBytes) {
                    bestEnd = safeEnd
                    low = midpoint + 1
                } else {
                    high = midpoint - 1
                }
            }
            envelope.put("text", original.substring(0, bestEnd))
            envelope.put("returned_chars", bestEnd)
            envelope.put("next_offset", offset + bestEnd)
        }

        if (encodedSize() > maxBytes) trimStringField(envelope, "body", "body_truncated", maxBytes)
        if (encodedSize() > maxBytes) trimStringField(envelope, "html", "html_truncated", maxBytes)

        // 资源时序是附带信息：装不下时整段撤掉，别为它挤掉调用方真正要的请求记录。
        if (encodedSize() > maxBytes && envelope.has("resources")) {
            envelope.remove("resources")
            envelope.put("resources_dropped", true)
            envelope.put("truncated", true)
        }

        envelope.optJSONArray("entries")?.let { entries ->
            if (encodedSize() > maxBytes) {
                var dropped = 0
                while (entries.length() > 1 && encodedSize() > maxBytes) {
                    entries.remove(0)
                    dropped++
                }
                if (dropped > 0) {
                    envelope.put("entries_dropped", dropped)
                    envelope.put("truncated", true)
                    envelope.put("more", true)
                }
            }
        }

        // 脚本返回值是任意 JSON：宁可明说没装下，也不要让闸门退化成只剩骨架。
        if (encodedSize() > maxBytes && envelope.has("value")) {
            envelope.remove("value")
            envelope.put("value_dropped", true)
            envelope.put("truncated", true)
        }

        if (encodedSize() <= maxBytes) return envelope.toString()

        val minimal = JSONObject()
        listOf(
            "ok", "tool", "action", "status", "code", "message", "content_source",
            "network_policy", "url", "display_url", "host", "title", "http_status",
            "risk_challenge",
            // 连骨架都要带上取回路径：正文装不下是一回事，告诉模型从哪儿续是另一回事。
            "content_format", "offset", "next_offset", "text_length",
            "element_offset", "next_element_offset", "element_count", "matched_elements",
            "has_more_elements", "dropped_elements",
            "instrumented", "returned", "total", "more", "last", "id", "available", "type",
            "truncated", "returned_chars", "entries_dropped", "resources_dropped",
            "body_truncated", "html_truncated", "value_dropped", "await_promise",
            "cleared", "matched", "selector",
        ).forEach { key ->
            if (!envelope.has(key)) return@forEach
            val value = envelope.opt(key)
            minimal.put(key, if (value is String) value.take(240) else value)
        }
        minimal.put("payload_truncated", true)
        return minimal.toString()
    }

    /** 把一个已知的正文列截到预算内，并留下 `returned_chars` 让调用方知道实际拿到多少。 */
    private fun trimStringField(
        envelope: JSONObject,
        key: String,
        flag: String,
        maxBytes: Int,
    ) {
        fun encodedSize(): Int = envelope.toString().toByteArray(Charsets.UTF_8).size

        if (!envelope.has(key)) return
        val original = envelope.optString(key)
        envelope.put(flag, true)
        envelope.put("truncated", true)
        envelope.put(key, "")
        envelope.put("returned_chars", 0)

        var bestEnd = 0
        var low = 0
        var high = original.length
        while (low <= high) {
            val midpoint = (low + high) ushr 1
            val safeEnd = safePrefixEnd(original, midpoint)
            envelope.put(key, original.substring(0, safeEnd))
            envelope.put("returned_chars", safeEnd)
            if (encodedSize() <= maxBytes) {
                bestEnd = safeEnd
                low = midpoint + 1
            } else {
                high = midpoint - 1
            }
        }
        envelope.put(key, original.substring(0, bestEnd))
        envelope.put("returned_chars", bestEnd)
    }

    private fun safePrefixEnd(value: String, requestedEnd: Int): Int {
        var end = requestedEnd.coerceIn(0, value.length)
        if (
            end in 1 until value.length &&
            Character.isHighSurrogate(value[end - 1]) &&
            Character.isLowSurrogate(value[end])
        ) {
            end--
        }
        return end
    }
}
