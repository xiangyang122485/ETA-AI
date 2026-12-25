package io.github.mangi.eta.plugin

import io.github.mangi.eta.kernel.EtaSidecarConfig
import io.github.mangi.eta.kernel.EtaSidecarHealth
import io.github.mangi.eta.kernel.EtaSidecarKernel
import io.github.mangi.eta.kernel.EtaSidecarKind
import io.github.mangi.eta.kernel.EtaSidecarManager
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SidecarDynamicToolBindingTest {
    private class FakeListKernel(private val listJson: String) : EtaSidecarKernel {
        override val id: String = "node.sidecar"
        override val displayName: String = "fake sidecar"
        override val kind: EtaSidecarKind = EtaSidecarKind.NODE
        override fun health(): EtaSidecarHealth = EtaSidecarHealth(
            available = true,
            version = "v22.0.0",
            protocol = 1,
            capabilities = setOf("node.info", "plugins.list"),
        )
        override fun call(method: String, paramsJson: String): String =
            if (method == "plugins.list") listJson else "{}"
    }

    @Test
    fun `runtime sidecar tools become authorized agent bindings without duplicating static proxies`() {
        val owner = "com.acme.dynamic"
        val capabilities = setOf(PluginCapability.AGENT_TOOLS, PluginCapability.SIDECAR_PLUGIN)
        val host = PluginHost(MemoryPluginStateStore(), PluginCapability.all, requireExplicitCapabilityGrants = true)
        val staticSchema = JSONObject()
            .put("type", "function")
            .put(
                "function",
                JSONObject()
                    .put("name", "menu_echo_static")
                    .put("description", "Static echo proxy")
                    .put("parameters", JSONObject().put("type", "object").put("properties", JSONObject())),
            )
        host.registerInstalledPackage(
            LoadedEtapPackage(
                manifest = PluginManifest(owner, "Dynamic tools", "1.0.0", PluginRuntime.JS, capabilities = capabilities),
                tools = emptyList(),
                sidecarPlugins = listOf(
                    EtapSidecarPluginDefinition("demo.menu", "export default function setup(ctx) {}"),
                ),
                sidecarTools = listOf(
                    EtapToolDefinition(
                        "menu_echo_static",
                        staticSchema,
                        EtapPackageLoader.buildSidecarToolScript("demo.menu", "multi.echo"),
                        PluginToolRisk.READ_ONLY,
                        sidecarPluginId = "demo.menu",
                        sidecarToolName = "multi.echo",
                    ),
                ),
            ),
            imported = true,
        )
        host.startAll()
        host.grantCapabilities(owner, capabilities)
        host.enable(owner, manual = true)

        val listJson = JSONObject()
            .put(
                "plugins",
                org.json.JSONArray().put(
                    JSONObject()
                        .put("id", "demo.menu")
                        .put("owner", owner)
                        .put("state", "loaded")
                        .put(
                            "tools",
                            org.json.JSONArray().put(
                                JSONObject()
                                    .put("name", "multi.echo")
                                    .put("description", "Dynamic echo")
                                    .put(
                                        "parameters",
                                        JSONObject()
                                            .put("type", "object")
                                            .put("properties", JSONObject().put("text", JSONObject().put("type", "string")))
                                            .put("required", org.json.JSONArray().put("text")),
                                    ),
                            ).put(
                                JSONObject()
                                    .put("name", "multi.other")
                                    .put("description", "Dynamic other")
                                    .put("parameters", JSONObject().put("type", "object").put("properties", JSONObject())),
                            ),
                        ),
                ),
            )
            .toString()
        try {
            assertTrue(
                EtaSidecarManager.configure(EtaSidecarConfig(enabled = true), "test-token") { _, _ ->
                    FakeListKernel(listJson)
                },
            )
            assertTrue(EtaSidecarManager.health().available)

            val bindings = EtaKernel.agentToolBindings(host)
            val staticBinding = bindings.single { it.contribution.name == "menu_echo_static" }
            assertFalse(staticBinding.isDynamicSidecarTool)
            val dynamicBinding = bindings.single { it.isDynamicSidecarTool }
            assertEquals("menu_multi_other", dynamicBinding.contribution.name)
            assertEquals("demo.menu", dynamicBinding.sidecarPluginId)
            assertEquals("multi.other", dynamicBinding.sidecarToolName)
            assertEquals(PluginToolRisk.HIGH_RISK, dynamicBinding.contribution.risk)
            assertTrue(EtaKernel.isAgentToolAuthorized(dynamicBinding, host))
            assertEquals(dynamicBinding.modelName, EtaKernel.agentToolSchema(dynamicBinding).getJSONObject("function").getString("name"))
            assertEquals("Dynamic other", EtaKernel.agentToolSchema(dynamicBinding).getJSONObject("function").getString("description"))
            assertTrue(
                EtaKernel.agentToolSchemas(host).toString().contains(dynamicBinding.modelName),
            )
            assertTrue(
                bindings.none { it.isDynamicSidecarTool && it.sidecarToolName == "multi.echo" },
            )

            host.revokeCapabilities(owner, setOf(PluginCapability.SIDECAR_PLUGIN))
            assertFalse(EtaKernel.isAgentToolAuthorized(dynamicBinding, host))
            assertFalse(EtaKernel.agentToolSchemas(host).toString().contains(dynamicBinding.modelName))
            assertFalse(EtaKernel.agentToolBindings(host).any { it.isDynamicSidecarTool })

            host.grantCapabilities(owner, setOf(PluginCapability.SIDECAR_PLUGIN))
            host.enable(owner, manual = true)
            val refreshed = EtaKernel.agentToolBindings(host).single { it.isDynamicSidecarTool }
            assertTrue(EtaKernel.isAgentToolAuthorized(refreshed, host))

            host.disable(owner)
            assertFalse(EtaKernel.isAgentToolAuthorized(refreshed, host))
        } finally {
            EtaSidecarManager.configure(EtaSidecarConfig(enabled = false), null)
            host.stopAll()
        }
    }
}
