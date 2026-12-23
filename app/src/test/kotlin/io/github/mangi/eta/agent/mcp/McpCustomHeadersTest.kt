package io.github.mangi.eta.agent.mcp

import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 连接器凭证的头格式契约：腾讯文档要原始 Authorization，飞书要两个 X-Lark-MCP-* 头；
 * 协议头由客户端自己写，用户写进来只会把握手弄坏，必须在解析阶段挡掉。
 */
class McpCustomHeadersTest {

    @Test
    fun tencentDocsRawAuthorizationIsKeptVerbatim() {
        val headers = McpCustomHeaders.parse("Authorization: abc.def-123")
        assertEquals(mapOf("Authorization" to "abc.def-123"), headers)
        assertTrue("不能擅自加 Bearer", headers.getValue("Authorization") == "abc.def-123")
    }

    @Test
    fun feishuCredentialsAndAllowedToolsBothRoundTrip() {
        val text = """
            # 飞书
            X-Lark-MCP-UAT: u-123
            X-Lark-MCP-Allowed-Tools: search-doc,fetch-doc
        """.trimIndent()
        val headers = McpCustomHeaders.parse(text)
        assertEquals(
            listOf("X-Lark-MCP-UAT", "X-Lark-MCP-Allowed-Tools"),
            headers.keys.toList(),
        )
        assertEquals(text.lines().drop(1).joinToString("\n"), McpCustomHeaders.toText(headers))
    }

    @Test
    fun blankAndCommentLinesAreIgnoredButBlankHeadersAreRejected() {
        assertEquals(emptyMap<String, String>(), McpCustomHeaders.parse("  \n# note\n"))
        val failure = runCatching { McpCustomHeaders.parse("Authorization: ") }.exceptionOrNull()
        assertTrue(failure?.message.orEmpty().contains("值为空"))
    }

    @Test
    fun transportOwnedHeadersCannotBeOverridden() {
        listOf(
            "Content-Type: text/plain",
            "Accept: application/json",
            "Mcp-Session-Id: forged",
            "MCP-Protocol-Version: 1999-01-01",
            "Content-Length: 0",
        ).forEach { line ->
            val failure = runCatching { McpCustomHeaders.parse(line) }.exceptionOrNull()
            assertTrue("$line 应该被拒绝", failure is IllegalArgumentException)
        }
    }

    @Test
    fun malformedAndDuplicateHeadersAreRejected() {
        assertTrue(runCatching { McpCustomHeaders.parse("no-colon") }.isFailure)
        assertTrue(runCatching { McpCustomHeaders.parse("Bad Header: x") }.isFailure)
        assertTrue(
            runCatching {
                McpCustomHeaders.parse("Authorization: a\nAuthorization: b")
            }.isFailure
        )
    }

    @Test
    fun headerCountIsBounded() {
        val tooMany = (1..McpCustomHeaders.MAX_HEADERS + 1)
            .joinToString("\n") { "X-Test-$it: v" }
        assertTrue(runCatching { McpCustomHeaders.parse(tooMany) }.isFailure)
    }

    @Test
    fun applyWritesCustomAuthorizationWithoutBearerPrefix() {
        val request = Request.Builder()
            .url("https://docs.qq.com/openapi/mcp")
            .header("Accept", "application/json, text/event-stream")
            .apply { McpCustomHeaders.apply(this, mapOf("Authorization" to "raw-token")) }
            .build()
        assertEquals("raw-token", request.header("Authorization"))
        assertEquals("application/json, text/event-stream", request.header("Accept"))
        assertNull(request.header("Mcp-Session-Id"))
    }
}
