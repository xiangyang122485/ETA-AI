package io.github.mangi.eta.ui.screens.mcp

import io.github.mangi.eta.agent.mcp.McpCustomHeaders
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 模板是连接器的唯一入口：地址、头名和“不要加 Bearer”的提醒一旦写错，
 * 用户照着填完只会收到 401。这里锁住三家官方文档给出的固定部分。
 */
class McpConnectorTemplatesTest {

    @Test
    fun tencentTemplateUsesTheOfficialEndpointAndRawAuthorizationHeader() {
        val template = McpConnectorTemplates.TENCENT_DOCS
        assertEquals("https://docs.qq.com/openapi/mcp", template.url)
        val headers = McpCustomHeaders.parse(template.headersText + "token")
        assertEquals(listOf("Authorization"), headers.keys.toList())
        assertTrue(template.hintRes != null)
    }

    @Test
    fun feishuTemplateShipsBothRequiredHeadersAndAVisibleToolAllowList() {
        val template = McpConnectorTemplates.FEISHU
        assertEquals("https://mcp.feishu.cn/mcp", template.url)
        // UAT 行故意留空等用户填；原文直接提交必须被挡住，而不是悄悄发一个空凭证。
        assertTrue(template.headersText.contains("X-Lark-MCP-UAT: "))
        assertTrue(
            runCatching { McpCustomHeaders.parse(template.headersText) }.isFailure
        )
        val headers = McpCustomHeaders.parse(
            template.headersText.replace("X-Lark-MCP-UAT: ", "X-Lark-MCP-UAT: u-test")
        )
        assertEquals(
            listOf("X-Lark-MCP-UAT", "X-Lark-MCP-Allowed-Tools"),
            headers.keys.toList(),
        )
        val allowed = headers.getValue("X-Lark-MCP-Allowed-Tools")
        assertTrue("Allowed-Tools 为空时飞书不返回任何工具", allowed.contains("search-doc"))
        assertTrue(allowed.contains("fetch-doc"))
    }

    @Test
    fun wecomTemplateOnlyAsksForTheUrlBecauseTheUrlCarriesTheGrant() {
        val template = McpConnectorTemplates.WECOM
        assertEquals("", template.url)
        assertEquals("", template.headersText)
        assertTrue(template.hintRes != null)
    }

    @Test
    fun tenthBatchTemplatesUseTheOfficialHeaderNames() {
        assertEquals(14, McpConnectorTemplates.ALL.size)
        // 头名写错就是 401：问卷网 API-Key、途牛 apiKey、WPS Bearer、飞书项目 X-Mcp-Token。
        listOf(
            McpConnectorTemplates.WENJUAN to "API-Key",
            McpConnectorTemplates.TUNIU to "apiKey",
            McpConnectorTemplates.WPS365 to "Authorization",
            McpConnectorTemplates.FEISHU_PROJECT to "X-Mcp-Token",
        ).forEach { (template, key) ->
            assertTrue(template.url.startsWith("https://"))
            assertTrue(template.headersText.startsWith("$key: "))
            assertTrue(template.hintRes != null)
            val headers = McpCustomHeaders.parse(template.headersText + "test-value")
            assertEquals(listOf(key), headers.keys.toList())
        }
        // 腾讯联网搜索要三头齐发，source 已预填，两个密钥等用户填。
        val tencent = McpConnectorTemplates.TENCENT_WEBSEARCH
        assertTrue(
            runCatching { McpCustomHeaders.parse(tencent.headersText) }.isFailure
        )
        val headers = McpCustomHeaders.parse(
            tencent.headersText
                .replace("TENCENTCLOUD_SECRET_ID: ", "TENCENTCLOUD_SECRET_ID: id-test")
                .replace("TENCENTCLOUD_SECRET_KEY: ", "TENCENTCLOUD_SECRET_KEY: key-test"),
        )
        assertEquals(
            listOf("TENCENTCLOUD_SECRET_ID", "TENCENTCLOUD_SECRET_KEY", "source"),
            headers.keys.toList(),
        )
        assertEquals("tx_cloud_user", headers.getValue("source"))

        // 墨刀只认 `modao-token` 头，值不带 Bearer 前缀。
        val modao = McpConnectorTemplates.MODAO
        assertEquals("https://modao.cc/agent-py/ai/mcp", modao.url)
        assertEquals(listOf("modao-token"), McpCustomHeaders.parse(modao.headersText + "t").keys.toList())
    }

    @Test
    fun templatesHaveUniqueIdsAndCustomIsTheDefaultFallback() {
        val ids = McpConnectorTemplates.ALL.map(McpConnectorTemplate::id)
        assertEquals(ids.size, ids.toSet().size)
        assertEquals(McpConnectorTemplates.CUSTOM, McpConnectorTemplates.byId(null))
        assertEquals(McpConnectorTemplates.CUSTOM, McpConnectorTemplates.byId("missing"))
        assertEquals(
            McpConnectorTemplates.CUSTOM,
            McpConnectorTemplates.byId(McpConnectorTemplates.CUSTOM_ID),
        )
        assertNotEquals(McpConnectorTemplates.CUSTOM, McpConnectorTemplates.TENCENT_DOCS)
    }
}
