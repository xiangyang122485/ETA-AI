package io.github.mangi.eta.plugin

import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.runtime.AgentRuntimeRunExecutor
import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EtapDemoToolLateResultConsumerTest {
    @Test
    fun demoToolResultIsRejectedAfterRevokeAndReenableBeforeCommit() {
        val host = PluginHost(
            store = MemoryPluginStateStore(),
            grantedCapabilities = PluginCapability.all,
            requireExplicitCapabilityGrants = true,
            isolatedScriptExecutor = { _, _, _, _, _ ->
                "{\"ok\":true,\"characters\":25,\"words\":4,\"uppercase\":\"ETA PLUGINS ARE EXPLICIT.\"}"
            },
        )
        val loaded = EtapPackageLoader.load(samplePackage())
        val pluginId = loaded.manifest.id
        host.registerInstalledPackage(loaded, imported = true)
        host.startAll()
        host.grantCapabilities(pluginId, loaded.manifest.capabilities)
        host.enable(pluginId, manual = true)

        try {
            val oldBinding = EtaKernel.agentToolBindings(host).single { it.contribution.name == "demo_text_stats" }
            val call = AgentModelClient.ToolCall(
                "late-demo-result",
                oldBinding.modelName,
                "{\"text\":\"Eta plugins are explicit.\"}",
            )
            val result = requireNotNull(EtaKernel.executeAgentTool(call, oldBinding, source = host))
            assertTrue(result.content.contains("ETA PLUGINS ARE EXPLICIT"))

            host.disable(pluginId)
            host.revokeCapabilities(pluginId, setOf(PluginCapability.AGENT_TOOLS))
            host.grantCapabilities(pluginId, setOf(PluginCapability.AGENT_TOOLS))
            host.enable(pluginId, manual = true)

            val newBinding = EtaKernel.agentToolBindings(host).single { it.contribution.name == "demo_text_stats" }
            assertNotEquals(oldBinding.activationGeneration, newBinding.activationGeneration)
            assertFalse(EtaKernel.isCurrentAgentToolBinding(oldBinding, host))
            assertTrue(EtaKernel.isCurrentAgentToolBinding(newBinding, host))

            val committed = AgentRuntimeRunExecutor.commitPluginToolResult(call.name, oldBinding, result, host)
            assertEquals("PLUGIN_TOOL_UNAVAILABLE", JSONObject(committed.content).getString("code"))
            assertFalse(committed.content.contains("ETA PLUGINS ARE EXPLICIT"))

            val newGenerationResult = requireNotNull(EtaKernel.executeAgentTool(call, newBinding, source = host))
            assertEquals(
                newGenerationResult.content,
                AgentRuntimeRunExecutor.commitPluginToolResult(call.name, newBinding, newGenerationResult, host).content,
            )
        } finally {
            host.stopAll()
        }
    }

    private fun samplePackage(): File {
        var candidate = File(requireNotNull(System.getProperty("user.dir"))).canonicalFile
        repeat(8) {
            val packageFile = File(candidate, "samples/plugins/eta-demo-kit.etap")
            if (packageFile.isFile) return packageFile
            candidate = candidate.parentFile
                ?: throw AssertionError("Repository root containing samples/plugins/eta-demo-kit.etap was not found")
        }
        throw AssertionError("Repository root containing samples/plugins/eta-demo-kit.etap was not found")
    }
}
