package io.github.mangi.eta.agent.mcp

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class McpSseTransportTest {

    @Test
    fun decoderDispatchesEventOnBlankLine() {
        val decoder = McpSseEventDecoder()
        assertNull(decoder.feed("event: endpoint"))
        assertNull(decoder.feed("data: /message?sessionId=abc"))
        val event = decoder.feed("")
        assertEquals("endpoint", event?.name)
        assertEquals("/message?sessionId=abc", event?.data)
        // 空行之后没有内容，不该再分派一个空事件。
        assertNull(decoder.feed(""))
    }

    @Test
    fun decoderJoinsMultilineDataAndKeepsDefaultEventName() {
        val decoder = McpSseEventDecoder()
        decoder.feed("event: message")
        decoder.feed("data: {\"jsonrpc\":\"2.0\",")
        decoder.feed("data: \"id\":1}")
        val event = decoder.feed("")
        assertEquals("message", event?.name)
        assertEquals("{\"jsonrpc\":\"2.0\",\n\"id\":1}", event?.data)

        decoder.feed("data: no-name")
        assertNull(decoder.feed("")?.name)
    }

    @Test
    fun decoderIgnoresCommentsAndUnknownFields() {
        val decoder = McpSseEventDecoder()
        assertNull(decoder.feed(": keep-alive"))
        assertNull(decoder.feed("id: 7"))
        assertNull(decoder.feed("retry: 3000"))
        assertNull(decoder.feed(""))
        decoder.feed("data:payload-without-space")
        assertEquals("payload-without-space", decoder.feed("")?.data)
    }

    @Test
    fun endpointEventResolvesRelativePathAgainstStreamUrl() {
        val base = "https://mcp-pan.baidu.com/sse".toHttpUrl()
        val target = resolveMcpSseEndpoint(
            base,
            "/message?sessionId=9027dd53-325c-4e0c-951d-7009e062e03c",
        )
        assertEquals(
            "https://mcp-pan.baidu.com/message?sessionId=9027dd53-325c-4e0c-951d-7009e062e03c",
            target.toString(),
        )
    }

    @Test
    fun endpointEventRejectsAbsoluteUrlWithDifferentOrigin() {
        val base = "https://mcp-pan.baidu.com/sse".toHttpUrl()
        assertEquals(
            "https://example.com/message?sessionId=x",
            resolveMcpSseEndpoint(base, " https://example.com/message?sessionId=x ").toString(),
        )
        assertNull(resolveMcpSseEndpoint(base, "https://example.com/message?sessionId=x", sameOriginOnly = true))
        assertNull(resolveMcpSseEndpoint(base, "http://mcp-pan.baidu.com/message?sessionId=x", sameOriginOnly = true))
        assertNull(resolveMcpSseEndpoint(base, "https://mcp-pan.baidu.com:444/message?sessionId=x", sameOriginOnly = true))
    }

    @Test
    fun endpointEventAcceptsAbsoluteUrlWithSameOrigin() {
        val base = "https://mcp-pan.baidu.com/sse".toHttpUrl()
        val target = resolveMcpSseEndpoint(base, " https://mcp-pan.baidu.com/message?sessionId=x ")
        assertEquals("https://mcp-pan.baidu.com/message?sessionId=x", target.toString())
    }

    @Test
    fun endpointEventRejectsBlankValue() {
        val base = "https://mcp-pan.baidu.com/sse".toHttpUrl()
        assertNull(resolveMcpSseEndpoint(base, "   "))
    }
}
