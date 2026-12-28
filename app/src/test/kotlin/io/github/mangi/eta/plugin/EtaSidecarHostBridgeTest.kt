package io.github.mangi.eta.plugin

import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class EtaSidecarHostBridgeTest {
    private class FakeCatalog : EtaSidecarHostCatalog {
        override fun hostInfo(): JSONObject = JSONObject()
            .put("applicationId", "io.github.mangi.eta")
            .put("versionName", "4.0.0-test")
            .put("versionCode", 400)

        override fun listSkills(): List<JSONObject> = listOf(
            JSONObject().put("id", "builtin.skill").put("name", "内置技能").put("description", "installed"),
        )

        override fun readSkill(id: String): JSONObject? = if (id == "builtin.skill") {
            JSONObject()
                .put("id", id)
                .put("name", "内置技能")
                .put("body", "# 内置技能正文")
                .put("references", JSONArray().put("ref.md"))
        } else null

        override fun listAgents(): List<JSONObject> = listOf(
            JSONObject().put("id", "explore").put("name", "探查").put("description", "built-in agent"),
        )

        override fun readAgent(id: String): JSONObject? = if (id == "explore") {
            JSONObject().put("id", id).put("name", "探查").put("prompt", "你是探查代理")
        } else null

        override fun listSessions(): List<JSONObject> = listOf(
            JSONObject().put("id", "sub-1").put("agentId", "explore").put("running", true),
        )

        override fun listMcpServers(): List<JSONObject> = listOf(
            JSONObject()
                .put("key", "native-mcp")
                .put("id", "mcp-1")
                .put("name", "native-mcp")
                .put("entry", JSONObject().put("transport", "streamable-http").put("url", "https://example.com/mcp").put("enabled", true))
                .put("status", JSONObject().put("state", "closed").put("result", JSONObject().put("closeConfirmed", true)))
                .put("native", true),
        )

        override fun refreshMcpServer(id: String): JSONObject? = if (id == "mcp-1") JSONObject()
            .put("id", id)
            .put("name", "native-mcp")
            .put("tools", JSONArray().put(JSONObject().put("name", "echo")))
            .put("toolCount", 1)
        else null

        override fun setMcpServerEnabled(id: String, enabled: Boolean): Boolean = id == "mcp-1"

        override fun callMcpTool(id: String, toolName: String, args: JSONObject): JSONObject? = if (id == "mcp-1") {
            JSONObject().put("content", JSONArray().put(JSONObject().put("type", "text").put("text", toolName + ":" + args.optString("text")))).put("isError", false)
        } else null

        override fun saveMcpServer(payload: JSONObject): JSONObject? =
            JSONObject().put("key", payload.optString("name")).put("id", "mcp-2").put("native", true)

        override fun removeMcpServer(id: String): Boolean = id == "mcp-1"

        override fun executeLinuxShell(command: String, timeoutMs: Long, environment: Map<String, String>, workdir: String?): JSONObject? =
            JSONObject().put("exitCode", 0).put("stdout", "linux:" + command).put("stderr", "").put("timedOut", false)

        override fun renameChatSession(sessionId: String, title: String): JSONObject? = if (sessionId == "eta-chat:conv-1") JSONObject()
            .put("id", sessionId)
            .put("title", title)
            .put("updatedAt", 3L)
        else null

        override fun searchWeb(params: JSONObject): JSONObject = JSONObject()
            .put("ok", true)
            .put("query", params.optString("query"))
            .put("results", JSONArray().put(JSONObject().put("url", "https://example.com/").put("title", "Example")))

        override fun fetchWeb(params: JSONObject): JSONObject = JSONObject()
            .put("ok", true)
            .put("final_url", params.optString("url"))
            .put("http_status", 200)
            .put("text", "host fetched")
            .put("truncated", false)

        override fun requestApproval(params: JSONObject, pluginId: String): JSONObject = JSONObject()
            .put("outcome", "allowed-once")
            .put("toolName", params.optString("toolName"))
            .put("pluginId", pluginId)

        override fun cancelApproval(id: String): Boolean = id == "ap-cancel"

        override fun requestUserInteraction(params: JSONObject, pluginId: String): JSONObject = JSONObject()
            .put("status", "answered")
            .put("answers", JSONArray().put(JSONObject().put("id", "q1").put("selected", JSONArray().put("A"))))

        override fun cancelUserInteraction(id: String): Boolean = id == "uq-cancel"
    }

    private val dispatcher = EtaSidecarHostBridgeDispatcher(
        catalog = FakeCatalog(),
        authorize = { owner, plugin, capability ->
            owner == "owner.demo" && plugin == "demo.plugin" && capability == PluginCapability.SIDECAR_PLUGIN
        },
    )

    @After
    fun cleanup() {
        EtaSidecarHostRegistry.clear()
    }

    @Test
    fun `snapshot exposes host catalogs and registration writes into registry`() {
        val snapshot = JSONObject(dispatcher.handle("host.snapshot", JSONObject(), null, null))
        assertTrue(snapshot.toString(), snapshot.getBoolean("ok"))
        val result = snapshot.getJSONObject("result")
        assertEquals("io.github.mangi.eta", result.getJSONObject("host").getString("applicationId"))
        assertEquals("# 内置技能正文", result.getJSONArray("skills").getJSONObject(0).getString("body"))
        assertEquals("你是探查代理", result.getJSONArray("agents").getJSONObject(0).getString("prompt"))
        assertEquals("sub-1", result.getJSONArray("sessions").getJSONObject(0).getString("id"))
        assertEquals("native-mcp", result.getJSONArray("mcpServers").getJSONObject(0).getString("key"))
        assertEquals("https://example.com/mcp", result.getJSONArray("mcpServers").getJSONObject(0).getJSONObject("entry").getString("url"))

        val registerSkill = JSONObject(
            dispatcher.handle(
                "skills.register",
                JSONObject().put(
                    "skill",
                    JSONObject()
                        .put("name", "Plugin Skill")
                        .put("description", "from sidecar")
                        .put("body", "sidecar skill body")
                        .put("references", JSONArray().put("a.md")),
                ),
                "demo.plugin",
                "owner.demo",
            ),
        )
        assertTrue(registerSkill.toString(), registerSkill.getBoolean("ok"))
        assertEquals("demo.plugin.plugin-skill", registerSkill.getJSONObject("result").getString("id"))
        val stored = EtaSidecarHostRegistry.readSkill("owner.demo", "demo.plugin", "demo.plugin.plugin-skill")
        assertNotNull(stored)
        assertEquals("sidecar skill body", stored?.body)
        assertEquals(listOf("a.md"), stored?.references)

        val registerAgent = JSONObject(
            dispatcher.handle(
                "agents.register",
                JSONObject().put(
                    "agent",
                    JSONObject()
                        .put("id", "Code Reviewer")
                        .put("name", "代码审查员")
                        .put("description", "review code")
                        .put("prompt", "请审查代码")
                        .put("tools", JSONArray().put("observe_screen")),
                ),
                "demo.plugin",
                "owner.demo",
            ),
        )
        assertTrue(registerAgent.toString(), registerAgent.getBoolean("ok"))
        val profileName = registerAgent.getJSONObject("result").getString("id")
        assertTrue(profileName.startsWith("plugin-"))
        val agents = EtaSidecarHostRegistry.listAgents("owner.demo")
        assertEquals(1, agents.size)
        val profile = agents.single().profile
        assertEquals(profileName, profile.name)
        assertEquals("代码审查员", profile.roleName)
        assertEquals("请审查代码", profile.roleInstruction)
        assertFalse(profile.builtin)
        assertFalse(profile.guiAccess)
        assertFalse(profile.isToolAllowed("observe_screen"))
        assertEquals(setOf("observe_screen"), profile.explicitTools)
        assertEquals("Code Reviewer", agents.single().rawId)

        val forbidden = JSONObject(
            dispatcher.handle(
                "skills.register",
                JSONObject().put("skill", JSONObject().put("name", "bad").put("body", "x")),
                "demo.plugin",
                "owner.other",
            ),
        )
        assertFalse(forbidden.getBoolean("ok"))
        assertEquals("HOST_CALL_FORBIDDEN", forbidden.getJSONObject("error").getString("code"))
        val missingOrigin = JSONObject(
            dispatcher.handle(
                "agents.register",
                JSONObject().put("agent", JSONObject().put("id", "a").put("prompt", "p")),
                null,
                null,
            ),
        )
        assertEquals("HOST_CALL_FORBIDDEN", missingOrigin.getJSONObject("error").getString("code"))

        val removedAgent = JSONObject(
            dispatcher.handle(
                "agents.unregister",
                JSONObject().put("id", "Code Reviewer"),
                "demo.plugin",
                "owner.demo",
            ),
        )
        assertTrue(removedAgent.getJSONObject("result").getBoolean("removed"))
        val removedSkill = JSONObject(
            dispatcher.handle(
                "skills.unregister",
                JSONObject().put("name", "Plugin Skill"),
                "demo.plugin",
                "owner.demo",
            ),
        )
        assertTrue(removedSkill.getJSONObject("result").getBoolean("removed"))
        assertTrue(EtaSidecarHostRegistry.listAgents().isEmpty())
        assertTrue(EtaSidecarHostRegistry.listSkills().isEmpty())
    }

    @Test
    fun `registry enforces payload limits and dispatcher rejects unknown methods`() {
        val invalid = JSONObject(
            dispatcher.handle(
                "skills.register",
                JSONObject().put("skill", JSONObject().put("name", "empty").put("body", "   ")),
                "demo.plugin",
                "owner.demo",
            ),
        )
        assertFalse(invalid.getBoolean("ok"))
        assertEquals("HOST_PAYLOAD_INVALID", invalid.getJSONObject("error").getString("code"))

        val oversized = JSONObject(
            dispatcher.handle(
                "skills.register",
                JSONObject().put(
                    "skill",
                    JSONObject().put("name", "huge").put("body", "x".repeat(70 * 1024)),
                ),
                "demo.plugin",
                "owner.demo",
            ),
        )
        assertEquals("HOST_SERVICE_LIMIT", oversized.getJSONObject("error").getString("code"))

        val unknown = JSONObject(dispatcher.handle("host.unknown", JSONObject(), null, null))
        assertEquals("HOST_METHOD_UNKNOWN", unknown.getJSONObject("error").getString("code"))
    }

    @Test
    fun `connector registrations are validated prefixed mirrored and removed`() {
        EtaSidecarHostRegistry.clear()
        try {
            val registered = JSONObject(
                dispatcher.handle(
                    "connectors.register",
                    JSONObject().put(
                        "connector",
                        JSONObject()
                            .put("id", "demo-mcp")
                            .put("name", "Demo MCP")
                            .put("description", "A connector from a sidecar plugin")
                            .put("category", "dev")
                            .put("auth", "headers")
                            .put("endpoint", "https://example.com/mcp")
                            .put("keywords", JSONArray().put("demo").put("mcp"))
                            .put("color", "#112233"),
                    ),
                    "demo.plugin",
                    "owner.demo",
                ),
            )
            assertTrue(registered.toString(), registered.getBoolean("ok"))
            assertEquals("demo.plugin.demo-mcp", registered.getJSONObject("result").getString("id"))
            val records = EtaSidecarHostRegistry.listConnectors()
            assertEquals(1, records.size)
            val contribution = records.single().toContribution()
            assertEquals("demo.plugin.demo-mcp", contribution.id)
            assertEquals("Demo MCP", contribution.name)
            assertEquals("dev", contribution.category)
            assertEquals(0xFF112233L, contribution.color)
            assertEquals(listOf("demo", "mcp"), contribution.keywords)

            val forbidden = JSONObject(
                dispatcher.handle(
                    "connectors.register",
                    JSONObject().put("connector", JSONObject().put("name", "x").put("description", "y")),
                    "demo.plugin",
                    null,
                ),
            )
            assertFalse(forbidden.getBoolean("ok"))
            assertEquals("HOST_CALL_FORBIDDEN", forbidden.getJSONObject("error").getString("code"))

            val invalid = JSONObject(
                dispatcher.handle(
                    "connectors.register",
                    JSONObject().put(
                        "connector",
                        JSONObject().put("id", "bad-cat").put("name", "Bad").put("description", "x").put("category", "not-a-category"),
                    ),
                    "demo.plugin",
                    "owner.demo",
                ),
            )
            assertFalse(invalid.getBoolean("ok"))
            assertEquals("HOST_PAYLOAD_INVALID", invalid.getJSONObject("error").getString("code"))

            val removed = JSONObject(
                dispatcher.handle(
                    "connectors.unregister",
                    JSONObject().put("id", "demo-mcp"),
                    "demo.plugin",
                    "owner.demo",
                ),
            )
            assertTrue(removed.toString(), removed.getJSONObject("result").getBoolean("removed"))
            assertTrue(EtaSidecarHostRegistry.listConnectors().isEmpty())
        } finally {
            EtaSidecarHostRegistry.clear()
        }
    }

    @Test
    fun `loopback HTTP bridge enforces token path method and JSON envelope`() {
        val token = "0123456789abcdef0123456789abcdef"
        val server = EtaSidecarHostBridgeServer(dispatcher, token)
        val port = server.start()
        try {
            val ok = post(port, "/host", token, """{"method":"host.snapshot","params":{}}""")
            assertEquals(200, ok.first)
            val okBody = JSONObject(ok.second)
            assertTrue(okBody.toString(), okBody.getBoolean("ok"))
            assertEquals(400, okBody.getJSONObject("result").getJSONObject("host").getInt("versionCode"))

            val unauthorized = post(port, "/host", "wrong-token", """{"method":"host.info","params":{}}""")
            assertEquals(401, unauthorized.first)
            assertEquals("HOST_UNAUTHORIZED", JSONObject(unauthorized.second).getJSONObject("error").getString("code"))

            val notFound = post(port, "/other", token, """{"method":"host.info","params":{}}""")
            assertEquals(404, notFound.first)

            val invalidJson = post(port, "/host", token, "not-json")
            assertEquals(400, invalidJson.first)
            assertEquals("HOST_PAYLOAD_INVALID", JSONObject(invalidJson.second).getJSONObject("error").getString("code"))

            val forbidden = post(
                port,
                "/host",
                token,
                """{"method":"skills.register","params":{"skill":{"name":"x","body":"y"}}}""",
                pluginId = "demo.plugin",
                ownerId = "owner.other",
            )
            assertEquals(200, forbidden.first)
            assertEquals("HOST_CALL_FORBIDDEN", JSONObject(forbidden.second).getJSONObject("error").getString("code"))

            val registered = post(
                port,
                "/host",
                token,
                """{"method":"skills.register","params":{"skill":{"name":"http-skill","body":"from http"}}}""",
                pluginId = "demo.plugin",
                ownerId = "owner.demo",
            )
            assertEquals(200, registered.first)
            assertTrue(JSONObject(registered.second).getBoolean("ok"))
            assertNotNull(EtaSidecarHostRegistry.readSkill("owner.demo", "demo.plugin", "demo.plugin.http-skill"))
        } finally {
            server.close()
        }
    }

    @Test
    fun `native MCP management is exposed through host routes without sidecar storage`() {
        val list = JSONObject(dispatcher.handle("mcp.servers.list", JSONObject(), null, null))
        assertTrue(list.toString(), list.getBoolean("ok"))
        assertEquals("mcp-1", list.getJSONArray("result").getJSONObject(0).getString("id"))

        val refresh = JSONObject(
            dispatcher.handle("mcp.servers.refresh", JSONObject().put("id", "mcp-1"), "demo.plugin", "owner.demo"),
        )
        assertTrue(refresh.toString(), refresh.getBoolean("ok"))
        assertEquals("echo", refresh.getJSONObject("result").getJSONArray("tools").getJSONObject(0).getString("name"))

        val call = JSONObject(
            dispatcher.handle(
                "mcp.servers.callTool",
                JSONObject().put("id", "mcp-1").put("tool", "echo").put("args", JSONObject().put("text", "hi")),
                "demo.plugin",
                "owner.demo",
            ),
        )
        assertTrue(call.toString(), call.getBoolean("ok"))
        assertEquals("echo:hi", call.getJSONObject("result").getJSONArray("content").getJSONObject(0).getString("text"))

        val save = JSONObject(
            dispatcher.handle(
                "mcp.servers.save",
                JSONObject().put("server", JSONObject().put("name", "saved-mcp").put("transport", "streamable-http").put("url", "https://example.com/mcp")),
                "demo.plugin",
                "owner.demo",
            ),
        )
        assertTrue(save.toString(), save.getBoolean("ok"))
        assertEquals("mcp-2", save.getJSONObject("result").getString("id"))

        val remove = JSONObject(
            dispatcher.handle(
                "mcp.servers.remove",
                JSONObject().put("id", "mcp-1"),
                "demo.plugin",
                "owner.demo",
            ),
        )
        assertTrue(remove.toString(), remove.getBoolean("ok"))

        val shell = JSONObject(
            dispatcher.handle(
                "shell.execute",
                JSONObject().put("command", "echo ok").put("timeoutMs", 5000).put("env", JSONObject().put("FOO", "bar")),
                "demo.plugin",
                "owner.demo",
            ),
        )
        assertTrue(shell.toString(), shell.getBoolean("ok"))
        assertEquals("linux:echo ok", shell.getJSONObject("result").getString("stdout"))

        val toggle = JSONObject(
            dispatcher.handle(
                "mcp.servers.setEnabled",
                JSONObject().put("id", "mcp-1").put("enabled", false),
                "demo.plugin",
                "owner.demo",
            ),
        )
        assertTrue(toggle.getJSONObject("result").getBoolean("updated"))

        val denied = JSONObject(dispatcher.handle("mcp.servers.refresh", JSONObject().put("id", "mcp-1"), null, null))
        assertFalse(denied.getBoolean("ok"))
        assertEquals("HOST_CALL_FORBIDDEN", denied.getJSONObject("error").getString("code"))
    }

    @Test
    fun `host chat session rename requires sidecar authorization`() {
        val renamed = JSONObject(
            dispatcher.handle(
                "sessions.rename",
                JSONObject().put("id", "eta-chat:conv-1").put("title", "新标题"),
                "demo.plugin",
                "owner.demo",
            ),
        )
        assertTrue(renamed.toString(), renamed.getBoolean("ok"))
        assertEquals("新标题", renamed.getJSONObject("result").getString("title"))

        val missing = JSONObject(
            dispatcher.handle(
                "sessions.rename",
                JSONObject().put("id", "eta-chat:missing").put("title", "新标题"),
                "demo.plugin",
                "owner.demo",
            ),
        )
        assertFalse(missing.getBoolean("ok"))
        assertEquals("SESSION_NOT_FOUND", missing.getJSONObject("error").getString("code"))

        val denied = JSONObject(
            dispatcher.handle(
                "sessions.rename",
                JSONObject().put("id", "eta-chat:conv-1").put("title", "新标题"),
                null,
                null,
            ),
        )
        assertFalse(denied.getBoolean("ok"))
        assertEquals("HOST_CALL_FORBIDDEN", denied.getJSONObject("error").getString("code"))
    }

    @Test
    fun `approval and user interaction bridge require authorization and forward to host`() {
        val approval = JSONObject(
            dispatcher.handle(
                "approval.request",
                JSONObject().put("id", "ap-1").put("toolName", "write_file").put("reason", "需要确认"),
                "demo.plugin",
                "owner.demo",
            ),
        )
        assertTrue(approval.toString(), approval.getBoolean("ok"))
        assertEquals("allowed-once", approval.getJSONObject("result").getString("outcome"))

        val ask = JSONObject(
            dispatcher.handle(
                "userInteraction.ask",
                JSONObject().put("id", "uq-1").put("questions", JSONArray().put(JSONObject().put("id", "q1").put("question", "选择"))),
                "demo.plugin",
                "owner.demo",
            ),
        )
        assertTrue(ask.toString(), ask.getBoolean("ok"))
        assertEquals("answered", ask.getJSONObject("result").getString("status"))
        assertEquals("A", ask.getJSONObject("result").getJSONArray("answers").getJSONObject(0).getJSONArray("selected").getString(0))

        val denied = JSONObject(dispatcher.handle("approval.request", JSONObject().put("id", "ap-1"), null, null))
        assertFalse(denied.getBoolean("ok"))
        assertEquals("HOST_CALL_FORBIDDEN", denied.getJSONObject("error").getString("code"))

        val cancels = JSONObject(dispatcher.handle("approval.cancel", JSONObject().put("id", "ap-cancel"), "demo.plugin", "owner.demo"))
        assertTrue(cancels.getJSONObject("result").getBoolean("cancelled"))
        val questionCancel = JSONObject(dispatcher.handle("userInteraction.cancel", JSONObject().put("id", "uq-cancel"), "demo.plugin", "owner.demo"))
        assertTrue(questionCancel.getJSONObject("result").getBoolean("cancelled"))
    }

    @Test
    fun `web methods require sidecar authorization and forward to host catalog`() {
        val search = JSONObject(
            dispatcher.handle(
                "web.search",
                JSONObject().put("query", "eta web").put("maxResults", 3),
                "demo.plugin",
                "owner.demo",
            ),
        )
        assertTrue(search.toString(), search.getBoolean("ok"))
        assertEquals("eta web", search.getJSONObject("result").getString("query"))

        val fetch = JSONObject(
            dispatcher.handle(
                "web.fetch",
                JSONObject().put("url", "https://example.com/page"),
                "demo.plugin",
                "owner.demo",
            ),
        )
        assertTrue(fetch.toString(), fetch.getBoolean("ok"))
        assertEquals("https://example.com/page", fetch.getJSONObject("result").getString("final_url"))

        val denied = JSONObject(dispatcher.handle("web.search", JSONObject().put("query", "eta"), null, null))
        assertFalse(denied.getBoolean("ok"))
        assertEquals("HOST_CALL_FORBIDDEN", denied.getJSONObject("error").getString("code"))
    }

    private fun post(
        port: Int,
        path: String,
        token: String?,
        body: String,
        pluginId: String? = null,
        ownerId: String? = null,
    ): Pair<Int, String> {
        val connection = URL("http://127.0.0.1:$port$path").openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.connectTimeout = 2000
            connection.readTimeout = 2000
            connection.setRequestProperty("Content-Type", "application/json")
            if (token != null) connection.setRequestProperty("x-eta-host-token", token)
            if (pluginId != null) connection.setRequestProperty("x-eta-plugin-id", pluginId)
            if (ownerId != null) connection.setRequestProperty("x-eta-plugin-owner", ownerId)
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            return status to text
        } finally {
            connection.disconnect()
        }
    }
}
