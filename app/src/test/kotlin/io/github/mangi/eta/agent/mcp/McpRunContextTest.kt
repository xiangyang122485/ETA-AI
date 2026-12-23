package io.github.mangi.eta.agent.mcp

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.data.model.McpProtocolMode
import io.github.mangi.eta.data.model.McpServerSetting
import io.github.mangi.eta.data.model.McpToolDefinition
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class McpRunContextTest {
    @Test
    fun enabledToolIsActiveRegardlessOfSchemaKeywords() {
        val definition = McpToolDefinition(
            name = "create_task",
            inputSchemaJson = """{"type":"object","anyOf":[]}""",
        )
        val server = McpServerSetting(
            id = "server",
            name = "Server",
            url = "https://example.com/mcp",
            tools = listOf(definition),
            enabledToolNames = setOf(definition.name),
        )

        assertEquals(listOf(definition), server.activeTools)
    }

    @Test
    fun snapshotUsesFrozenTokenAndReportsTruncatedOrUnsupportedContent() {
        val authorization = AtomicReference<String>()
        val server = localServer { exchange ->
            authorization.set(exchange.requestHeaders.getFirst("Authorization"))
            exchange.respond(
                """{"jsonrpc":"2.0","id":1,"result":{"resultType":"complete","content":[{"type":"resource_link","name":"Docs","uri":"https://example.com/docs"},{"type":"audio","mimeType":"audio/wav","data":"AA=="},{"type":"text","text":"${"x".repeat(600_000)}"}]}}""",
            )
        }
        try {
            val definition = McpToolDefinition(
                name = "search",
                inputSchemaJson = """{"type":"object"}""",
            )
            val setting = McpServerSetting(
                id = "server",
                name = "Server",
                url = server.url(),
                lastProtocolVersion = McpProtocolMode.LATEST,
                tools = listOf(definition),
                enabledToolNames = setOf(definition.name),
            )
            val executor = McpToolExecutor(
                McpRunSnapshot(
                    listOf(McpRunTool("mcp_server_search", setting, definition, "run-token"))
                )
            )

            val result = executor.execute(
                AgentModelClient.ToolCall("call-1", "mcp_server_search", "{}")
            )
            executor.close()
            val payload = JSONObject(result.content)

            assertEquals("Bearer run-token", authorization.get())
            assertTrue(result.sensitive)
            assertTrue(payload.getBoolean("truncated"))
            assertEquals(1, payload.getInt("omitted_items"))
            assertTrue(payload.getJSONArray("content").getString(0).contains("https://example.com/docs"))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun closedExecutorDoesNotStartFirstRemoteCall() {
        val requests = AtomicInteger()
        val server = localServer { exchange ->
            requests.incrementAndGet()
            exchange.respond("""{"jsonrpc":"2.0","id":1,"result":{"resultType":"complete","content":[]}}""")
        }
        try {
            val definition = McpToolDefinition("search", inputSchemaJson = """{"type":"object"}""")
            val setting = McpServerSetting(
                id = "server",
                name = "Server",
                url = server.url(),
                lastProtocolVersion = McpProtocolMode.LATEST,
            )
            val executor = McpToolExecutor(
                McpRunSnapshot(
                    listOf(McpRunTool("mcp_server_search", setting, definition, null))
                )
            )
            executor.close()

            val result = executor.execute(
                AgentModelClient.ToolCall("call-1", "mcp_server_search", "{}")
            )

            assertEquals("MCP_EXECUTOR_CLOSED", JSONObject(result.content).getString("code"))
            assertEquals(0, requests.get())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun unknownMcpToolNamePointsAtTheServersRealTools() {
        val server = McpServerSetting(id = "gitee", name = "Gitee", url = "https://example.com/mcp")
        val definition = McpToolDefinition("whoami", inputSchemaJson = """{"type":"object"}""")
        val snapshot = McpRunSnapshot(
            listOf(McpRunTool("mcp_gitee_whoami_ab12cd34", server, definition, null))
        )

        val hint = requireNotNull(snapshot.unavailableToolHint("mcp_gitee_who_am_i_ffffffff"))

        assertTrue(hint.contains("Gitee"))
        assertTrue(hint.contains("mcp_gitee_whoami_ab12cd34"))
        assertEquals(null, snapshot.unavailableToolHint("web_search"))
    }

    @Test
    fun unknownMcpToolHintNamesIdleServers() {
        val snapshot = McpRunSnapshot(emptyList(), idleServers = listOf("Gitee"))

        val hint = requireNotNull(snapshot.unavailableToolHint("mcp_gitee_whoami_deadbeef"))

        assertTrue(hint.contains("Gitee"))
        assertTrue(hint.contains("没有可用工具"))
        assertTrue(hint.contains("不要凭记忆"))
    }

    @Test
    fun largeServerCatalogGoesThroughDirectoryToolsInsteadOfIndividualSchemas() {
        val server = McpServerSetting(id = "gitee", name = "Gitee", url = "https://example.com/mcp")
        val tools = (1..McpRunSnapshot.DIRECT_SCHEMA_LIMIT + 1).map { index ->
            val definition = McpToolDefinition("tool$index", inputSchemaJson = """{"type":"object"}""")
            McpRunTool(McpRunSnapshot.modelToolName(server.id, definition.name), server, definition, null)
        }
        val snapshot = McpRunSnapshot(tools)

        val catalog = JSONArray().also(snapshot::appendModelTools)
        val catalogNames = (0 until catalog.length()).map { index ->
            catalog.getJSONObject(index).getJSONObject("function").getString("name")
        }

        assertTrue(McpRunSnapshot.DIRECTORY_LIST_TOOL in catalogNames)
        assertTrue(McpRunSnapshot.DIRECTORY_CALL_TOOL in catalogNames)
        assertTrue(tools.none { it.modelName in catalogNames })
        assertEquals(tools.size, snapshot.tools.size)
    }

    @Test
    fun largeDirectoryAnnouncesRealToolNamesBeforeTheModelGuesses() {
        val server = McpServerSetting(id = "github", name = "GitHub", url = "https://example.com/mcp")
        val tools = (1..46).map { index ->
            val definition = McpToolDefinition("tool$index", inputSchemaJson = """{"type":"object"}""")
            McpRunTool(McpRunSnapshot.modelToolName(server.id, definition.name), server, definition, null)
        }
        val snapshot = McpRunSnapshot(tools)

        val catalog = JSONArray().also(snapshot::appendModelTools)
        val description = (0 until catalog.length())
            .map { catalog.getJSONObject(it).getJSONObject("function") }
            .first { it.getString("name") == McpRunSnapshot.DIRECTORY_LIST_TOOL }
            .getString("description")

        assertTrue(description.contains("GitHub"))
        assertTrue(description.contains("46"))
        assertTrue(description.contains("tool1"))
    }

    @Test
    fun directoryListingCarriesOriginalNamesAndNameIndex() {
        val server = McpServerSetting(id = "github", name = "GitHub", url = "https://example.com/mcp")
        val definition = McpToolDefinition("search_repositories", inputSchemaJson = """{"type":"object"}""")
        val tools = (1..McpRunSnapshot.DIRECT_SCHEMA_LIMIT + 1).map { index ->
            val tool = McpToolDefinition("tool$index", inputSchemaJson = """{"type":"object"}""")
            McpRunTool(McpRunSnapshot.modelToolName(server.id, tool.name), server, tool, null)
        } + McpRunTool(McpRunSnapshot.modelToolName(server.id, definition.name), server, definition, null)
        val snapshot = McpRunSnapshot(tools)

        val listing = JSONObject(snapshot.directoryResult("{}").content)
        val firstServer = listing.getJSONArray("servers").getJSONObject(0)
        val originalNames = (0 until firstServer.getJSONArray("tools").length()).map {
            firstServer.getJSONArray("tools").getJSONObject(it).getString("tool")
        }

        assertTrue("search_repositories" in originalNames)
        assertTrue(listing.getJSONObject("name_index").getJSONArray("GitHub").length() > 0)
    }

    @Test
    fun guessedServerToolNameFallsBackToNearbyRealTools() {
        val server = McpServerSetting(id = "github", name = "GitHub", url = "https://example.com/mcp")
        val definition = McpToolDefinition("search_repositories", inputSchemaJson = """{"type":"object"}""")
        val modelName = McpRunSnapshot.modelToolName(server.id, definition.name)
        val snapshot = McpRunSnapshot(listOf(McpRunTool(modelName, server, definition, null)))

        val hint = requireNotNull(snapshot.unavailableToolHint("github_search_repositories"))

        assertTrue(hint.contains(modelName))
        assertTrue(hint.contains("最接近"))
    }

    @Test
    fun smallServerCatalogStaysDirectlyCallable() {
        val server = McpServerSetting(id = "gitee", name = "Gitee", url = "https://example.com/mcp")
        val definition = McpToolDefinition("whoami", inputSchemaJson = """{"type":"object"}""")
        val snapshot = McpRunSnapshot(
            listOf(McpRunTool(McpRunSnapshot.modelToolName(server.id, "whoami"), server, definition, null))
        )

        val catalog = JSONArray().also(snapshot::appendModelTools)

        assertEquals(1, catalog.length())
        assertEquals(
            McpRunSnapshot.modelToolName(server.id, "whoami"),
            catalog.getJSONObject(0).getJSONObject("function").getString("name"),
        )
    }

    @Test
    fun totalInlineToolBudgetFallsBackToDirectoryInsteadOfDroppingServers() {
        val tools = (1..3).flatMap { serverIndex ->
            val server = McpServerSetting(
                id = "server$serverIndex",
                name = "Server $serverIndex",
                url = "https://example.com/mcp",
            )
            (1..30).map { toolIndex ->
                val definition = McpToolDefinition("tool$toolIndex", inputSchemaJson = "{}")
                McpRunTool(McpRunSnapshot.modelToolName(server.id, definition.name), server, definition, null)
            }
        }
        val snapshot = McpRunSnapshot(tools)

        val catalog = JSONArray().also(snapshot::appendModelTools)
        val catalogNames = (0 until catalog.length()).map { index ->
            catalog.getJSONObject(index).getJSONObject("function").getString("name")
        }

        assertEquals(90, snapshot.tools.size)
        assertEquals(
            setOf(McpRunSnapshot.DIRECTORY_LIST_TOOL, McpRunSnapshot.DIRECTORY_CALL_TOOL),
            catalogNames.toSet(),
        )
    }

    @Test
    fun directoryResultFindsToolsByNameAndReturnsTheSchema() {
        val server = McpServerSetting(id = "gitee", name = "Gitee", url = "https://example.com/mcp")
        val tools = (1..McpRunSnapshot.DIRECT_SCHEMA_LIMIT + 1).map { index ->
            val definition = McpToolDefinition(
                name = "tool$index",
                title = "工具 $index",
                description = "第 $index 条说明",
                inputSchemaJson = """{"type":"object","properties":{"q":{"type":"string"}}}""",
            )
            McpRunTool(McpRunSnapshot.modelToolName(server.id, definition.name), server, definition, null)
        }
        val snapshot = McpRunSnapshot(tools)
        val target = McpRunSnapshot.modelToolName(server.id, "tool7")

        val listing = JSONObject(snapshot.directoryResult("""{"query":"tool7"}""").content)
        val detail = JSONObject(snapshot.directoryResult("""{"name":"$target"}""").content)

        assertEquals(1, listing.getInt("total"))
        assertEquals("Gitee", detail.getString("server"))
        assertEquals("object", detail.getJSONObject("parameters").getString("type"))
    }

    @Test
    fun multiWordQueryMatchesAcrossServerAndToolNames() {
        val server = McpServerSetting(id = "gitee", name = "Gitee", url = "https://example.com/mcp")
        val tools = (1..McpRunSnapshot.DIRECT_SCHEMA_LIMIT + 1).map { index ->
            val definition = McpToolDefinition(
                name = "tool$index",
                title = "工具 $index",
                inputSchemaJson = """{"type":"object"}""",
            )
            McpRunTool(McpRunSnapshot.modelToolName(server.id, definition.name), server, definition, null)
        } + McpRunTool(
            McpRunSnapshot.modelToolName(server.id, "whoami"),
            server,
            McpToolDefinition("whoami", inputSchemaJson = """{"type":"object"}"""),
            null,
        )
        val snapshot = McpRunSnapshot(tools)

        val result = JSONObject(snapshot.directoryResult("""{"query":"gitee whoami"}""").content)

        assertEquals(1, result.getInt("total"))
        assertEquals(
            McpRunSnapshot.modelToolName(server.id, "whoami"),
            result.getJSONArray("servers").getJSONObject(0)
                .getJSONArray("tools").getJSONObject(0).getString("name"),
        )
    }

    @Test
    fun emptyQueryResultNamesTheServersThatAreAvailable() {
        val server = McpServerSetting(id = "gitee", name = "Gitee", url = "https://example.com/mcp")
        val definition = McpToolDefinition("whoami", inputSchemaJson = """{"type":"object"}""")
        val snapshot = McpRunSnapshot(
            listOf(McpRunTool(McpRunSnapshot.modelToolName(server.id, "whoami"), server, definition, null))
        )

        val result = JSONObject(snapshot.directoryResult("""{"query":"nothing-matches-this"}""").content)

        assertEquals(0, result.getInt("total"))
        assertTrue(result.getString("message").contains("Gitee(1)"))
    }

    @Test
    fun directoryServerHintPointsAtTheDirectoryInsteadOfIndividualNames() {
        val server = McpServerSetting(id = "gitee", name = "Gitee", url = "https://example.com/mcp")
        val tools = (1..McpRunSnapshot.DIRECT_SCHEMA_LIMIT + 1).map { index ->
            val definition = McpToolDefinition("tool$index", inputSchemaJson = "{}")
            McpRunTool(McpRunSnapshot.modelToolName(server.id, definition.name), server, definition, null)
        }
        val snapshot = McpRunSnapshot(tools)

        val hint = requireNotNull(snapshot.unavailableToolHint("mcp_gitee_who_am_i_ffffffff"))

        assertTrue(hint.contains("mcp_tools"))
        assertTrue(hint.contains("mcp_call"))
    }

    @Test
    fun directoryCallResolvesTheInnerToolForApprovalAndExecution() {
        val requests = AtomicInteger()
        val server = localServer { exchange ->
            requests.incrementAndGet()
            exchange.respond("""{"jsonrpc":"2.0","id":1,"result":{"resultType":"complete","content":[{"type":"text","text":"ok"}]}}""")
        }
        try {
            val definition = McpToolDefinition("whoami", inputSchemaJson = """{"type":"object"}""")
            val setting = McpServerSetting(
                id = "server",
                name = "Server",
                url = server.url(),
                lastProtocolVersion = McpProtocolMode.LATEST,
            )
            val tool = McpRunTool(McpRunSnapshot.modelToolName(setting.id, "whoami"), setting, definition, null)
            val snapshot = McpRunSnapshot(listOf(tool))
            val executor = RoutingToolExecutor(
                local = AgentModelClient.ToolExecutor { AgentModelClient.ToolResult("local") },
                mcp = McpToolExecutor(snapshot),
                snapshot = snapshot,
            )

            assertEquals(tool, snapshot.resolveRequested(McpRunSnapshot.DIRECTORY_CALL_TOOL, """{"name":"${tool.modelName}"}"""))
            val result = executor.execute(
                AgentModelClient.ToolCall(
                    id = "call-1",
                    name = McpRunSnapshot.DIRECTORY_CALL_TOOL,
                    argumentsJson = """{"name":"${tool.modelName}","arguments":{}}""",
                )
            )
            executor.close()

            assertEquals(1, requests.get())
            assertTrue(JSONObject(result.content).getBoolean("ok"))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun directoryCallRejectsUnknownToolNamesWithTheRealChoices() {
        val server = McpServerSetting(id = "server", name = "Server", url = "https://example.com/mcp")
        val definition = McpToolDefinition("whoami", inputSchemaJson = """{"type":"object"}""")
        val snapshot = McpRunSnapshot(
            listOf(McpRunTool(McpRunSnapshot.modelToolName(server.id, "whoami"), server, definition, null))
        )
        val executor = RoutingToolExecutor(
            local = AgentModelClient.ToolExecutor { AgentModelClient.ToolResult("local") },
            mcp = McpToolExecutor(snapshot),
            snapshot = snapshot,
        )

        val unknown = JSONObject(
            executor.execute(
                AgentModelClient.ToolCall("call-1", McpRunSnapshot.DIRECTORY_CALL_TOOL, """{"name":"mcp_server_nope_deadbeef"}""")
            ).content
        )
        val missingName = JSONObject(
            executor.execute(
                AgentModelClient.ToolCall("call-2", McpRunSnapshot.DIRECTORY_CALL_TOOL, "{}")
            ).content
        )
        executor.close()

        assertEquals("UNKNOWN_MCP_TOOL", unknown.getString("code"))
        assertTrue(unknown.getString("message").contains("mcp_tools"))
        assertEquals("INVALID_ARGUMENT", missingName.getString("code"))
    }

    @Test
    fun bareToolNameResolvesToTheCatalogName() {
        val server = McpServerSetting(id = "gitee", name = "Gitee", url = "https://example.com/mcp")
        val definition = McpToolDefinition(
            name = "list_user_repos",
            title = "列出仓库",
            inputSchemaJson = """{"type":"object"}""",
        )
        val modelName = McpRunSnapshot.modelToolName(server.id, definition.name)
        val snapshot = McpRunSnapshot(listOf(McpRunTool(modelName, server, definition, null)))

        assertEquals(snapshot.tools.single(), snapshot.resolveLoose("list_user_repos"))
        assertEquals(snapshot.tools.single(), snapshot.resolveLoose("LIST_USER_REPOS"))
        assertTrue(requireNotNull(snapshot.unavailableToolHint("list_user_repos")).contains(modelName))
    }

    @Test
    fun directoryCallAcceptsTheServersBareToolName() {
        val requests = AtomicInteger()
        val server = localServer { exchange ->
            requests.incrementAndGet()
            exchange.respond("""{"jsonrpc":"2.0","id":1,"result":{"resultType":"complete","content":[{"type":"text","text":"ok"}]}}""")
        }
        try {
            val definition = McpToolDefinition("whoami", inputSchemaJson = """{"type":"object"}""")
            val setting = McpServerSetting(
                id = "server",
                name = "Server",
                url = server.url(),
                lastProtocolVersion = McpProtocolMode.LATEST,
            )
            val tool = McpRunTool(McpRunSnapshot.modelToolName(setting.id, "whoami"), setting, definition, null)
            val snapshot = McpRunSnapshot(listOf(tool))
            val executor = RoutingToolExecutor(
                local = AgentModelClient.ToolExecutor { AgentModelClient.ToolResult("local") },
                mcp = McpToolExecutor(snapshot),
                snapshot = snapshot,
            )

            assertEquals(
                tool,
                snapshot.resolveRequested(McpRunSnapshot.DIRECTORY_CALL_TOOL, """{"name":"whoami"}"""),
            )
            val result = executor.execute(
                AgentModelClient.ToolCall(
                    id = "call-1",
                    name = McpRunSnapshot.DIRECTORY_CALL_TOOL,
                    argumentsJson = """{"name":"whoami","arguments":{}}""",
                )
            )
            executor.close()

            assertEquals(1, requests.get())
            assertTrue(JSONObject(result.content).getBoolean("ok"))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun ambiguousBareNameIsReportedWithBothCatalogNames() {
        val definition = McpToolDefinition("search", inputSchemaJson = """{"type":"object"}""")
        val first = McpServerSetting(id = "serverA", name = "A", url = "https://example.com/mcp")
        val second = McpServerSetting(id = "serverB", name = "B", url = "https://example.com/mcp")
        val tools = listOf(first, second).map { server ->
            McpRunTool(McpRunSnapshot.modelToolName(server.id, definition.name), server, definition, null)
        }
        val snapshot = McpRunSnapshot(tools)
        val routing = RoutingToolExecutor(
            local = AgentModelClient.ToolExecutor { AgentModelClient.ToolResult("local") },
            mcp = McpToolExecutor(snapshot),
            snapshot = snapshot,
        )

        val detail = JSONObject(snapshot.directoryResult("""{"name":"search"}""").content)
        val call = JSONObject(
            routing.execute(
                AgentModelClient.ToolCall("call-1", McpRunSnapshot.DIRECTORY_CALL_TOOL, """{"name":"search"}""")
            ).content
        )
        routing.close()

        assertEquals("AMBIGUOUS_MCP_TOOL", detail.getString("code"))
        assertTrue(detail.getString("message").contains(tools[0].modelName))
        assertTrue(detail.getString("message").contains(tools[1].modelName))
        assertEquals("AMBIGUOUS_MCP_TOOL", call.getString("code"))
    }

    @Test
    fun largeSchemasGoThroughTheDirectoryEvenWithFewTools() {
        val server = McpServerSetting(id = "gitee", name = "Gitee", url = "https://example.com/mcp")
        val hugeSchema = """{"type":"object","description":"${"x".repeat(20_000)}"}"""
        val tools = (1..2).map { index ->
            val definition = McpToolDefinition("tool$index", inputSchemaJson = hugeSchema)
            McpRunTool(McpRunSnapshot.modelToolName(server.id, definition.name), server, definition, null)
        }
        val snapshot = McpRunSnapshot(tools)

        val catalog = JSONArray().also(snapshot::appendModelTools)
        val catalogNames = (0 until catalog.length()).map { index ->
            catalog.getJSONObject(index).getJSONObject("function").getString("name")
        }

        assertEquals(
            setOf(McpRunSnapshot.DIRECTORY_LIST_TOOL, McpRunSnapshot.DIRECTORY_CALL_TOOL),
            catalogNames.toSet(),
        )
    }

    @Test
    fun batchSchemaLookupReturnsSeveralToolsInOneCall() {
        val server = McpServerSetting(id = "gitee", name = "Gitee", url = "https://example.com/mcp")
        val tools = (1..McpRunSnapshot.DIRECT_SCHEMA_LIMIT + 1).map { index ->
            val definition = McpToolDefinition(
                name = "tool$index",
                inputSchemaJson = """{"type":"object"}""",
            )
            McpRunTool(McpRunSnapshot.modelToolName(server.id, definition.name), server, definition, null)
        }
        val snapshot = McpRunSnapshot(tools)

        val payload = JSONObject(snapshot.directoryResult("""{"names":["tool1","tool2"]}""").content)

        assertTrue(payload.getBoolean("ok"))
        assertEquals(2, payload.getJSONArray("tools").length())
        assertEquals(
            McpRunSnapshot.modelToolName(server.id, "tool1"),
            payload.getJSONArray("tools").getJSONObject(0).getString("name"),
        )
    }

    @Test
    fun largeDirectoryReturnsEverythingByDefaultAndStillSupportsExplicitPaging() {
        val snapshot = largeCatalog()

        val firstPayload = JSONObject(snapshot.directoryResult("{}").content)
        val paged = JSONObject(snapshot.directoryResult("""{"offset":200,"limit":50}""").content)
        val beyondPayload = JSONObject(snapshot.directoryResult("""{"offset":999}""").content)

        // 与官方一致：默认一次给全部，不再强制分页。
        assertEquals(273, firstPayload.getInt("total"))
        assertEquals(273, firstPayload.getInt("returned"))
        assertEquals(false, firstPayload.getBoolean("has_more"))
        assertTrue(!firstPayload.has("next_offset"))

        // 模型显式要一页时才分页。
        assertEquals(200, paged.getInt("offset"))
        assertEquals(50, paged.getInt("returned"))
        assertTrue(paged.getBoolean("has_more"))
        assertEquals(250, paged.getInt("next_offset"))

        // 越界 offset 明确告诉模型总数与起点。
        assertEquals(0, beyondPayload.getInt("returned"))
        assertTrue(beyondPayload.getString("message").contains("273"))
    }

    @Test
    fun askingForMcpToolsByNameExplainsTheEntryInsteadOfDenyingItExists() {
        val snapshot = largeCatalog()

        val listHint = JSONObject(snapshot.directoryResult("""{"name":"mcp_tools"}""").content)
        val callHint = JSONObject(snapshot.directoryResult("""{"name":"mcp_call"}""").content)

        assertEquals("UNKNOWN_MCP_TOOL", listHint.getString("code"))
        assertTrue(listHint.getString("message").contains("mcp_tools"))
        assertTrue(callHint.getString("message").contains("mcp_call"))
        assertEquals(false, listHint.getString("message").contains("本轮没有需要目录入口"))
        assertEquals(false, callHint.getString("message").contains("本轮没有需要目录入口"))
    }

    /** 273 条、每条 160 字说明：接近 Gitee 大目录的真实体积。 */
    private fun largeCatalog(): McpRunSnapshot {
        val server = McpServerSetting(id = "gitee", name = "Gitee", url = "https://example.com/mcp")
        val tools = (1..273).map { index ->
            val definition = McpToolDefinition(
                name = "tool$index",
                title = "工具 $index",
                description = "${"说明".repeat(80)}#$index",
                inputSchemaJson = """{"type":"object"}""",
            )
            McpRunTool(McpRunSnapshot.modelToolName(server.id, definition.name), server, definition, null)
        }
        return McpRunSnapshot(tools)
    }

    private fun localServer(handler: (HttpExchange) -> Unit): HttpServer =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/mcp", handler)
            start()
        }

    private fun HttpServer.url(): String = "http://127.0.0.1:${address.port}/mcp"

    private fun HttpExchange.respond(body: String) {
        responseHeaders.set("Content-Type", "application/json")
        val bytes = body.toByteArray()
        sendResponseHeaders(200, bytes.size.toLong())
        responseBody.use { it.write(bytes) }
    }
}
