package io.github.mangi.eta.agent.browser

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowserPayloadLimiterTest {
    @Test
    fun `limits multibyte text by utf8 bytes without splitting surrogate pairs`() {
        val source = "网页🙂".repeat(4_000)
        val payload = BrowserPayloadLimiter.serialize(
            JSONObject()
                .put("ok", true)
                .put("action", "get_readable")
                .put("offset", 120)
                .put("text", source)
                .put("returned_chars", source.length)
                .put("truncated", false),
            maxBytes = 2_048,
        )

        assertTrue(payload.toByteArray(Charsets.UTF_8).size <= 2_048)
        val decoded = JSONObject(payload)
        val text = decoded.getString("text")
        assertTrue(text.isNotEmpty())
        assertTrue(decoded.getBoolean("payload_truncated"))
        assertEquals(120 + text.length, decoded.getInt("next_offset"))
        assertTrue(text.lastOrNull()?.isHighSurrogate() != true)
    }

    @Test
    fun `drops trailing element descriptions until payload fits`() {
        val elements = JSONArray().apply {
            repeat(40) { index ->
                put(
                    JSONObject()
                        .put("selector", "#item-$index")
                        .put("text", "很长的元素说明".repeat(40))
                )
            }
        }
        val payload = BrowserPayloadLimiter.serialize(
            JSONObject()
                .put("ok", true)
                .put("action", "find_elements")
                .put("element_count", elements.length())
                .put("elements", elements),
            maxBytes = 2_048,
        )

        assertTrue(payload.toByteArray(Charsets.UTF_8).size <= 2_048)
        val decoded = JSONObject(payload)
        assertTrue(decoded.getJSONArray("elements").length() < 40)
        assertTrue(decoded.getBoolean("elements_truncated"))
        assertEquals(decoded.getJSONArray("elements").length(), decoded.getInt("element_count"))
    }

    @Test
    fun `the resume cursor is recomputed from what was actually handed over`() {
        val elements = JSONArray().apply {
            repeat(16) { index ->
                put(
                    JSONObject()
                        .put("selector", "#item-$index")
                        .put("text", "很长的元素说明".repeat(40))
                )
            }
        }
        val payload = BrowserPayloadLimiter.serialize(
            JSONObject()
                .put("ok", true)
                .put("action", "find_elements")
                .put("element_offset", 16)
                .put("element_count", elements.length())
                .put("matched_elements", 60)
                // 网页那边算好的续读位置按"16 条都给出去了"算，闸门砍掉几条之后这个数就是假的。
                .put("next_element_offset", 32)
                .put("has_more_elements", true)
                .put("elements", elements),
            maxBytes = 2_048,
        )

        val decoded = JSONObject(payload)
        val kept = decoded.getJSONArray("elements").length()
        assertTrue("闸门确实砍掉了尾巴", kept < 16)
        assertEquals(16 + kept, decoded.getInt("next_element_offset"))
        assertTrue(decoded.getBoolean("has_more_elements"))
        assertEquals(60 - 16 - kept, decoded.getInt("dropped_elements"))
    }

    @Test
    fun `skeleton keeps returned and total apart`() {
        val entries = JSONArray().apply {
            repeat(20) { index ->
                put(
                    JSONObject()
                        .put("id", index)
                        .put("url", "https://example.test/" + "x".repeat(500))
                )
            }
        }
        val payload = BrowserPayloadLimiter.serialize(
            JSONObject()
                .put("ok", true)
                .put("action", "network")
                .put("returned", 20)
                .put("total", 27)
                .put("more", true)
                .put("blob", "x".repeat(5_000))
                .put("entries", entries),
            maxBytes = 2_048,
        )

        val decoded = JSONObject(payload)
        assertTrue(decoded.getBoolean("payload_truncated"))
        assertEquals(20, decoded.getInt("returned"))
        assertEquals(27, decoded.getInt("total"))
        assertTrue(decoded.getBoolean("more"))
    }

    @Test
    fun `even the skeleton keeps the way back to the rest`() {
        val elements = JSONArray().put(
            JSONObject().put("selector", "#huge").put("text", "字".repeat(6_000))
        )
        val payload = BrowserPayloadLimiter.serialize(
            JSONObject()
                .put("ok", true)
                .put("action", "find_elements")
                .put("url", "https://example.test/list")
                .put("element_offset", 0)
                .put("element_count", 1)
                .put("matched_elements", 400)
                .put("next_element_offset", 1)
                .put("has_more_elements", true)
                .put("elements", elements),
            maxBytes = 2_048,
        )

        val decoded = JSONObject(payload)
        assertTrue(payload.toByteArray(Charsets.UTF_8).size <= 2_048)
        assertTrue(decoded.getBoolean("payload_truncated"))
        assertEquals("https://example.test/list", decoded.getString("url"))
        // 骨架可以再短，续读位置不能没有：没有它，这 399 条就等于永久丢了。
        assertEquals(1, decoded.getInt("next_element_offset"))
        assertEquals(400, decoded.getInt("matched_elements"))
        assertTrue(decoded.getBoolean("has_more_elements"))
    }
}
