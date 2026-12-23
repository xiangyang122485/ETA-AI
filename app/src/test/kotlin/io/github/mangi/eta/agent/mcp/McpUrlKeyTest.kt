package io.github.mangi.eta.agent.mcp

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class McpUrlKeyTest {

    @Test
    fun appendsTheKeyToTheOutgoingAddress() {
        val url = "https://example.com/mcp".toHttpUrl().withUrlKey("ak", "secret")
        assertEquals("secret", url.queryParameter("ak"))
        // 数据库里保存的地址不变；密钥只出现在这一次请求的地址上。
        assertEquals("https://example.com/mcp", url.newBuilder().removeAllQueryParameters("ak").build().toString())
    }

    @Test
    fun replacesAnExistingValueOfTheSameParameter() {
        val url = "https://example.com/mcp?ak=old&x=1".toHttpUrl().withUrlKey("ak", "new")
        assertEquals("new", url.queryParameter("ak"))
        assertEquals("1", url.queryParameter("x"))
        assertEquals(1, url.queryParameterValues("ak").size)
    }

    @Test
    fun keepsTheAddressUntouchedWithoutAParameterOrValue() {
        val base = "https://example.com/mcp".toHttpUrl()
        assertEquals(base, base.withUrlKey("", "secret"))
        assertEquals(base, base.withUrlKey("ak", null))
        assertEquals(base, base.withUrlKey("ak", "  "))
    }

    @Test
    fun encodesTheValueInsteadOfSplicingRawText() {
        val url = "https://example.com/mcp".toHttpUrl().withUrlKey("key", "a&b=c")
        assertNull(url.queryParameter("key")?.takeIf { it == "a" })
        assertEquals("a&b=c", url.queryParameter("key"))
    }
}
