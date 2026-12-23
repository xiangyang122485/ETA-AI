package io.github.mangi.eta.agent.mcp

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.github.mangi.eta.data.model.McpServerSetting
import java.net.InetSocketAddress
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 目录里的工具说明只有一份前缀，没有下一页可翻。
 *
 * 说明被预算掐断时，模型看到的开头和整份说明长得一样，就会照半句话调用工具；
 * 被掐掉的长度必须写进那一行本身。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class McpToolDescriptionBudgetTest {
    @Test
    fun descriptionsCutByTheCatalogBudgetReportHowMuchIsMissing() {
        val description = "说".repeat(2_100)
        val title = "T".repeat(200)
        val tool = discover(description, title)
        assertEquals(
            description.take(2_000) + "…（此处显示前 2000 字，共 2100 字）",
            tool.description,
        )
        assertEquals("T".repeat(160) + "…（此处显示前 160 字，共 200 字）", tool.title)
    }

    @Test
    fun descriptionsInsideTheBudgetStayExactlyWhatTheServerSent() {
        val description = "只在本机读日历。"
        val title = "读日历"
        val tool = discover(description, title)
        assertEquals(description, tool.description)
        assertEquals(title, tool.title)
    }

    private fun discover(description: String, title: String) =
        withServer(toolsReply(description, title)) { server ->
            McpHttpClient(
                McpServerSetting(id = "test", name = "Test", url = server.url()),
                bearerToken = null,
            ).use { it.discoverTools().tools.single() }
        }

    private fun <T> withServer(body: String, block: (HttpServer) -> T): T {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/mcp") { exchange -> exchange.respond(body) }
            start()
        }
        try {
            return block(server)
        } finally {
            server.stop(0)
        }
    }

    private fun toolsReply(description: String, title: String): String =
        JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", 1)
            .put(
                "result",
                JSONObject()
                    .put("resultType", "complete")
                    .put("ttlMs", 1_000)
                    .put(
                        "tools",
                        JSONArray().put(
                            JSONObject()
                                .put("name", "read_calendar")
                                .put("title", title)
                                .put("description", description)
                                .put("inputSchema", JSONObject().put("type", "object")),
                        ),
                    ),
            )
            .toString()

    private fun HttpExchange.respond(body: String) {
        responseHeaders.set("Content-Type", "application/json")
        val bytes = body.toByteArray()
        sendResponseHeaders(200, bytes.size.toLong())
        responseBody.use { it.write(bytes) }
    }

    private fun HttpServer.url(): String = "http://127.0.0.1:${address.port}/mcp"
}
