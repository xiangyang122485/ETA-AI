package io.github.mangi.eta.plugin

import io.github.mangi.eta.agent.model.provider.AgentModelClient
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PluginSurfacesTest {
    private fun manifest(id: String, maxCrashes: Int = 1) = PluginManifest(
        id = id,
        name = id,
        version = "1.0.0",
        runtime = PluginRuntime.BUILTIN,
        defaultEnabled = true,
        capabilities = PluginCapability.all,
        maxCrashes = maxCrashes,
    )

    private fun host(store: PluginStateStore = MemoryPluginStateStore()) =
        PluginHost(store, PluginCapability.all)

    private fun toolSchema(name: String) = JSONObject(
        """{"type":"function","function":{"name":"$name","description":"demo","parameters":{"type":"object","properties":{}}}}""",
    )

    private fun call(name: String) = AgentModelClient.ToolCall(id = "call-1", name = name, argumentsJson = "{}")

    @Test
    fun `prompt segments disappear after disable and capability revoke`() {
        val store = MemoryPluginStateStore()
        val host = PluginHost(store, PluginCapability.all, requireExplicitCapabilityGrants = true)
        val pluginId = "demo.prompt"
        host.register(
            manifest(pluginId).copy(capabilities = setOf(PluginCapability.PROMPT)),
            object : EtaPlugin {
                override fun enable(context: PluginContext) {
                    context.contribute(ExtensionPoints.PROMPT_SEGMENTS, PromptSegment("segment", "plugin guidance"))
                }
            },
        )
        host.grantCapabilities(pluginId, setOf(PluginCapability.PROMPT))
        host.enable(pluginId, manual = true)
        assertEquals(listOf("plugin guidance"), EtaKernel.promptSegments(roleplay = false, source = host).map { it.text })

        host.revokeCapabilities(pluginId, setOf(PluginCapability.PROMPT))
        assertTrue(EtaKernel.promptSegments(roleplay = false, source = host).isEmpty())
    }

    @Test
    fun `tool contribution is listed and executed`() {
        val host = host()
        host.register(manifest("demo.tools"), object : EtaPlugin {
            override fun enable(context: PluginContext) {
                context.contribute(
                    ExtensionPoints.AGENT_TOOLS,
                    AgentToolContribution("demo_echo", toolSchema("demo_echo")) { args -> "echo:$args" },
                )
            }
        })

        host.startAll()

        val binding = EtaKernel.agentToolBindings(host).single()
        assertEquals(1, EtaKernel.agentToolSchemas(host).length())
        assertEquals(binding.modelName, EtaKernel.agentToolSchemas(host).getJSONObject(0)
            .getJSONObject("function").getString("name"))
        val result = EtaKernel.executeAgentTool(call(binding.modelName), binding, host)
        assertEquals("echo:{}", result?.content)
        assertNull(EtaKernel.executeAgentTool(call("other_tool"), binding, host))
    }

    @Test
    fun `JS tool dispatch uses isolated executor and becomes stale after disable`() {
        val store = MemoryPluginStateStore().apply {
            setEnabled("demo.js", true)
            setGrantedCapabilities("demo.js", setOf(PluginCapability.AGENT_TOOLS))
        }
        val executions = mutableListOf<Triple<String, Long, String>>()
        val host = PluginHost(
            store = store,
            grantedCapabilities = PluginCapability.all,
            requireExplicitCapabilityGrants = true,
            isolatedScriptExecutor = { id, generation, script, arguments, _ ->
                executions += Triple(id, generation, "$script:$arguments")
                "{\"ok\":true}"
            },
        )
        host.register(
            manifest("demo.js").copy(runtime = PluginRuntime.JS, capabilities = setOf(PluginCapability.AGENT_TOOLS)),
            object : EtaPlugin {
                override fun enable(context: PluginContext) {
                    context.contribute(
                        ExtensionPoints.AGENT_TOOLS,
                        AgentToolContribution(
                            "demo_js",
                            toolSchema("demo_js"),
                            isolatedScript = "JSON.stringify(args)",
                        ),
                    )
                }
            },
        )

        host.enable("demo.js", manual = true)
        val binding = EtaKernel.agentToolBindings(host).single()
        assertEquals("{\"ok\":true}", EtaKernel.executeAgentTool(call(binding.modelName), binding, host)?.content)
        assertEquals(listOf(Triple("demo.js", binding.activationGeneration, "JSON.stringify(args):{}")), executions)

        host.disable("demo.js")

        assertNull(EtaKernel.executeAgentTool(call(binding.modelName), binding, host))
        assertEquals(1, executions.size)
    }

    @Test
    fun `JS runtime remains unavailable without an isolated executor`() {
        val host = PluginHost(MemoryPluginStateStore(), PluginCapability.all)
        host.register(
            manifest("demo.js").copy(runtime = PluginRuntime.JS),
            object : EtaPlugin {},
        )

        val report = host.startAll()

        assertEquals("RUNTIME_UNAVAILABLE", report.failed["demo.js"])
        assertEquals(PluginHost.PluginState.UNAVAILABLE, host.status().single().state)
    }

    @Test
    fun `different plugins can contribute the same local tool name without shadowing`() {
        val host = host()
        repeat(2) { index ->
            val id = "demo.same$index"
            host.register(manifest(id), object : EtaPlugin {
                override fun enable(context: PluginContext) {
                    context.contribute(
                        ExtensionPoints.AGENT_TOOLS,
                        AgentToolContribution("lookup", toolSchema("lookup")) { id },
                    )
                }
            })
        }
        host.startAll()

        val bindings = EtaKernel.agentToolBindings(host)
        assertEquals(2, bindings.map { it.modelName }.toSet().size)
        assertTrue(bindings.all { it.modelName.startsWith("plugin_") })
        assertEquals(setOf("demo.same0", "demo.same1"), bindings.map { it.ownerId }.toSet())
    }

    @Test
    fun `tool exception becomes failure result and crash record`() {
        val store = MemoryPluginStateStore()
        val host = host(store)
        host.register(manifest("demo.tools"), object : EtaPlugin {
            override fun enable(context: PluginContext) {
                context.contribute(
                    ExtensionPoints.AGENT_TOOLS,
                    AgentToolContribution("demo_boom", toolSchema("demo_boom")) { error("tool exploded") },
                )
            }
        })
        host.startAll()

        val binding = EtaKernel.agentToolBindings(host).single()
        val result = EtaKernel.executeAgentTool(call(binding.modelName), binding, host)

        assertNotNull(result)
        val json = JSONObject(result!!.content)
        assertFalse(json.optBoolean("ok"))
        assertEquals("PLUGIN_TOOL_FAILED", json.optString("code"))
        assertEquals(PluginHost.PluginState.CRASHED, host.status().single().state)
        assertNull(EtaKernel.executeAgentTool(call(binding.modelName), binding, host))
        assertTrue(host.lastCrash()!!.contains("demo.tools"))
    }

    @Test
    fun `tool schema name mismatch is rejected at enable`() {
        val host = host()
        host.register(manifest("demo.tools"), object : EtaPlugin {
            override fun enable(context: PluginContext) {
                context.contribute(
                    ExtensionPoints.AGENT_TOOLS,
                    AgentToolContribution("declared_name", toolSchema("schema_name")) { "" },
                )
            }
        })

        val report = host.startAll()

        assertEquals("TOOL_SCHEMA_INVALID", report.failed["demo.tools"])
    }

    @Test
    fun `tool contributions require an explicit capability declaration`() {
        val host = host()
        host.register(manifest("demo.tools").copy(capabilities = emptySet()), object : EtaPlugin {
            override fun enable(context: PluginContext) {
                context.contribute(
                    ExtensionPoints.AGENT_TOOLS,
                    AgentToolContribution("echo", toolSchema("echo")) { "ok" },
                )
            }
        })

        val report = host.startAll()

        assertEquals("CAPABILITY_NOT_DECLARED", report.failed["demo.tools"])
    }

    @Test
    fun `duplicate local tool names are namespaced across plugins`() {
        val host = host()
        repeat(2) { index ->
            host.register(manifest("demo.tools$index"), object : EtaPlugin {
                override fun enable(context: PluginContext) {
                    context.contribute(
                        ExtensionPoints.AGENT_TOOLS,
                        AgentToolContribution("shared_name", toolSchema("shared_name")) { "" },
                    )
                }
            })
        }

        val report = host.startAll()

        assertEquals(2, report.enabled.size)
        assertTrue(report.failed.isEmpty())
        assertEquals(2, EtaKernel.agentToolBindings(host).map { it.modelName }.toSet().size)
    }

    @Test
    fun `prompt segments follow roleplay filter and priority`() {
        val host = host()
        host.register(manifest("demo.prompt"), object : EtaPlugin {
            override fun enable(context: PluginContext) {
                context.contribute(ExtensionPoints.PROMPT_SEGMENTS, PromptSegment("real", "A", priority = 10, realTasksOnly = true))
                context.contribute(ExtensionPoints.PROMPT_SEGMENTS, PromptSegment("both", "B", priority = 20))
                context.contribute(ExtensionPoints.PROMPT_SEGMENTS, PromptSegment("play", "C", priority = 30, roleplayOnly = true))
            }
        })
        host.startAll()

        assertEquals(listOf("A", "B"), EtaKernel.promptSegments(roleplay = false, source = host).map { it.text })
        assertEquals(listOf("B", "C"), EtaKernel.promptSegments(roleplay = true, source = host).map { it.text })
    }

    @Test
    fun `skill contribution is indexed and resolvable without disk`() {
        val host = host()
        host.register(manifest("demo.skill"), object : EtaPlugin {
            override fun enable(context: PluginContext) {
                context.contribute(
                    ExtensionPoints.SKILLS,
                    SkillContribution("demo.skill.id", "Demo Skill", "demo description", "# body"),
                )
            }
        })
        host.startAll()

        val entry = EtaKernel.skillEntries(host).single()
        assertEquals("demo.skill.id", entry.id)
        assertEquals("plugin:demo.skill", entry.source)
        assertTrue(entry.installed)

        val resolved = EtaKernel.pluginSkill(entry, "agent 读取", host)
        assertEquals("# body", resolved?.bodyMarkdown)
        assertEquals("Demo Skill", resolved?.frontmatter?.get("name"))
        assertNull(EtaKernel.pluginSkill(entry.copy(pluginGeneration = requireNotNull(entry.pluginGeneration) + 1), "stale", host))
        assertNull(EtaKernel.pluginSkill(entry.copy(pluginOwnerId = null), "unbound", host))
    }

    @Test
    fun `mcp contributions accept http and reject builtin or malformed`() {
        val host = host()
        host.register(manifest("demo.mcp"), object : EtaPlugin {
            override fun enable(context: PluginContext) {
                context.contribute(
                    ExtensionPoints.MCP_SERVERS,
                    McpServerContribution(
                        "plugin.http",
                        JSONObject(
                            """{"id":"plugin.http","name":"Plugin HTTP","url":"https://example.com/mcp","transport":"http"}""",
                        ),
                    ),
                )
                context.contribute(
                    ExtensionPoints.MCP_SERVERS,
                    McpServerContribution(
                        "plugin.builtin",
                        JSONObject("""{"id":"plugin.builtin","name":"B","url":"builtin://x","transport":"builtin"}"""),
                    ),
                )
                context.contribute(
                    ExtensionPoints.MCP_SERVERS,
                    McpServerContribution(
                        "plugin.bad",
                        JSONObject("""{"id":"plugin.bad","name":"Bad","url":"https://example.com/bad","tools":"not-a-list"}"""),
                    ),
                )
            }
        })
        host.startAll()

        val binding = EtaKernel.pluginMcpServers(host).single()
        val generation = requireNotNull(host.activationGeneration("demo.mcp"))
        assertEquals("demo.mcp", binding.ownerId)
        assertEquals(generation, binding.activationGeneration)
        assertEquals("plugin.http", binding.contribution.id)
        assertEquals("https://example.com/mcp", binding.setting.url)

        host.disable("demo.mcp")

        assertTrue(EtaKernel.pluginMcpServers(host).isEmpty())
    }

    @Test
    fun `ui page and feature are exposed and feature failure is contained`() {
        val host = host()
        host.register(manifest("demo.ui"), object : EtaPlugin {
            override fun enable(context: PluginContext) {
                context.contribute(
                    ExtensionPoints.UI_PAGES,
                    UiPageContribution(
                        "demo.page",
                        "Demo Page",
                        JSONObject("""{"version":1,"sections":[{"kind":"text","text":"hello"}],"slotOperations":[]}"""),
                    ),
                )
                context.contribute(
                    ExtensionPoints.SETTINGS_ENTRIES,
                    SettingsEntryContribution("demo.page", "Demo Page", "Open demo extension"),
                )
                context.contribute(
                    ExtensionPoints.FEATURES,
                    FeatureContribution(id = "demo.ok", title = "OK feature", handler = { "done" }),
                )
                context.contribute(
                    ExtensionPoints.FEATURES,
                    FeatureContribution(
                        id = "demo.fail",
                        title = "Fail feature",
                        handler = { error("feature exploded") },
                    ),
                )
            }
        })
        host.startAll()

        assertEquals("demo.page", EtaKernel.uiPages(host).single().id)
        assertEquals("demo.page", EtaKernel.settingsEntries(host).single().id)
        assertEquals("done", EtaKernel.runFeature("demo.ok", host)?.message)

        val failure = EtaKernel.runFeature("demo.fail", host)
        assertNotNull(failure)
        assertFalse(failure!!.success)
        assertTrue(failure.message.contains("feature exploded"))
        assertEquals(PluginHost.PluginState.CRASHED, host.status().single().state)
        assertTrue(EtaKernel.uiPages(host).isEmpty())
        assertTrue(EtaKernel.features(host).isEmpty())
        assertNull(EtaKernel.runFeature("demo.ok", host))
    }
}