package io.github.mangi.eta.agent.runtime

import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.plugin.AgentToolContribution
import io.github.mangi.eta.plugin.EtaKernel
import io.github.mangi.eta.plugin.EtaPlugin
import io.github.mangi.eta.plugin.ExtensionPoints
import io.github.mangi.eta.plugin.MemoryPluginStateStore
import io.github.mangi.eta.plugin.PluginCapability
import io.github.mangi.eta.plugin.PluginHost
import io.github.mangi.eta.plugin.PluginManifest
import io.github.mangi.eta.plugin.PluginRuntime
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentPluginToolFreshnessTest {
    @Test
    fun latePluginResultIsDiscardedAfterDisableAndReenable() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val host = PluginHost(MemoryPluginStateStore(), PluginCapability.all)
        host.register(
            PluginManifest(
                id = "test.agent.tool",
                name = "Test agent tool",
                version = "1.0.0",
                runtime = PluginRuntime.BUILTIN,
                defaultEnabled = true,
                capabilities = PluginCapability.all,
            ),
            object : EtaPlugin {
                override fun enable(context: io.github.mangi.eta.plugin.PluginContext) {
                    context.contribute(
                        ExtensionPoints.AGENT_TOOLS,
                        AgentToolContribution("late_result", toolSchema()) {
                            entered.countDown()
                            check(release.await(5, TimeUnit.SECONDS))
                            "old-generation-result"
                        },
                    )
                }
            },
        )
        host.startAll()
        val binding = EtaKernel.agentToolBindings(host).single()
        val call = AgentModelClient.ToolCall("call", binding.modelName, "{}")
        val executionResult = AtomicReference<AgentModelClient.ToolResult?>()
        val worker = Thread {
            executionResult.set(EtaKernel.executeAgentTool(call, binding, host))
        }
        worker.start()
        try {
            assertTrue("plugin handler did not start", entered.await(5, TimeUnit.SECONDS))
            host.disable(binding.ownerId)
            host.enable(binding.ownerId, manual = true)
            assertTrue(host.isActive(binding.ownerId, binding.activationGeneration).not())
            release.countDown()
            worker.join(5000)
            assertFalse("plugin handler is still blocked", worker.isAlive)

            val committed = AgentRuntimeRunExecutor.commitPluginToolResult(
                call.name,
                binding,
                executionResult.get(),
                host,
            )
            val toolResults = listOf(committed.content)
            val transcript = listOf(AgentModelClient.ConversationMessage("tool", committed.content))

            assertTrue(JSONObject(committed.content).optBoolean("ok").not())
            assertEquals("PLUGIN_TOOL_UNAVAILABLE", JSONObject(committed.content).optString("code"))
            assertFalse(toolResults.any { "old-generation-result" in it })
            assertFalse(transcript.any { "old-generation-result" in it.content })
        } finally {
            release.countDown()
            worker.join(5000)
        }
    }

    @Test
    fun staleGenerationFailureDoesNotCrashTheReenabledPlugin() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val store = MemoryPluginStateStore()
        val host = PluginHost(store, PluginCapability.all)
        host.register(
            PluginManifest(
                id = "test.agent.stale.failure",
                name = "Test stale failure",
                version = "1.0.0",
                runtime = PluginRuntime.BUILTIN,
                defaultEnabled = true,
                capabilities = PluginCapability.all,
                maxCrashes = 1,
            ),
            object : EtaPlugin {
                override fun enable(context: io.github.mangi.eta.plugin.PluginContext) {
                    context.contribute(
                        ExtensionPoints.AGENT_TOOLS,
                        AgentToolContribution("late_failure", toolSchema("late_failure")) {
                            entered.countDown()
                            check(release.await(5, TimeUnit.SECONDS))
                            error("old generation failed")
                        },
                    )
                }
            },
        )
        host.startAll()
        val binding = EtaKernel.agentToolBindings(host).single()
        val call = AgentModelClient.ToolCall("call", binding.modelName, "{}")
        val worker = Thread { EtaKernel.executeAgentTool(call, binding, host) }
        worker.start()
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            host.disable(binding.ownerId)
            host.enable(binding.ownerId, manual = true)
            val currentGeneration = requireNotNull(host.activationGeneration(binding.ownerId))
            release.countDown()
            worker.join(5_000)
            assertFalse(worker.isAlive)
            assertEquals(currentGeneration, host.activationGeneration(binding.ownerId))
            assertEquals(0, host.status().single().crashCount)
            assertTrue(host.isEnabled(binding.ownerId))
        } finally {
            release.countDown()
            worker.join(5_000)
        }
    }

    @Test
    fun stalePluginToolFailureIsRejectedAtCommit() {
        val host = PluginHost(MemoryPluginStateStore(), PluginCapability.all)
        host.register(
            PluginManifest(
                id = "test.agent.failed.result",
                name = "Test failed result",
                version = "1.0.0",
                runtime = PluginRuntime.BUILTIN,
                defaultEnabled = true,
                capabilities = PluginCapability.all,
            ),
            object : EtaPlugin {
                override fun enable(context: io.github.mangi.eta.plugin.PluginContext) {
                    context.contribute(
                        ExtensionPoints.AGENT_TOOLS,
                        AgentToolContribution("failed_result", toolSchema("failed_result")) { "unused" },
                    )
                }
            },
        )
        host.startAll()
        val binding = EtaKernel.agentToolBindings(host).single()
        host.disable(binding.ownerId)
        val pluginFailure = AgentModelClient.ToolResult(
            JSONObject().put("ok", false).put("code", "PLUGIN_TOOL_FAILED").toString(),
        )

        val committed = AgentRuntimeRunExecutor.commitPluginToolResult(
            binding.modelName,
            binding,
            pluginFailure,
            host,
        )

        assertEquals("PLUGIN_TOOL_UNAVAILABLE", JSONObject(committed.content).optString("code"))
        assertFalse(committed.content.contains("PLUGIN_TOOL_FAILED"))
    }

    @Test
    fun stalePluginResultIsSanitizedBeforeEvidenceRecordCallback() {
        val host = PluginHost(MemoryPluginStateStore(), PluginCapability.all)
        host.register(
            PluginManifest(
                id = "test.agent.evidence",
                name = "Evidence boundary",
                version = "1.0.0",
                runtime = PluginRuntime.BUILTIN,
                defaultEnabled = true,
                capabilities = PluginCapability.all,
            ),
            object : EtaPlugin {
                override fun enable(context: io.github.mangi.eta.plugin.PluginContext) {
                    context.contribute(
                        ExtensionPoints.AGENT_TOOLS,
                        AgentToolContribution("evidence_result", toolSchema("evidence_result")) { "unused" },
                    )
                }
            },
        )
        host.startAll()
        val binding = EtaKernel.agentToolBindings(host).single()
        val lateResult = AgentModelClient.ToolResult("old-generation-secret")
        val recorded = mutableListOf<String>()
        host.disable(binding.ownerId)
        host.enable(binding.ownerId, manual = true)

        val returned = AgentRuntimeRunExecutor.recordPluginToolResultIfCurrent(
            binding.modelName,
            binding,
            lateResult,
            host,
        ) { committed -> recorded += committed.content }

        assertEquals(listOf(returned.content), recorded)
        assertEquals("PLUGIN_TOOL_UNAVAILABLE", JSONObject(recorded.single()).optString("code"))
        assertFalse(recorded.single().contains("old-generation-secret"))
    }

    @Test
    fun builtinToolResultsDoNotUsePluginGenerationState() {
        val host = PluginHost(MemoryPluginStateStore(), PluginCapability.all)
        host.register(
            PluginManifest(
                id = "test.agent.tool",
                name = "Test agent tool",
                version = "1.0.0",
                runtime = PluginRuntime.BUILTIN,
                defaultEnabled = true,
                capabilities = PluginCapability.all,
            ),
            object : EtaPlugin {
                override fun enable(context: io.github.mangi.eta.plugin.PluginContext) {
                    context.contribute(
                        ExtensionPoints.AGENT_TOOLS,
                        AgentToolContribution("builtin_result", toolSchema("builtin_result")) { "builtin-result" },
                    )
                }
            },
        )
        host.startAll()
        val binding = EtaKernel.agentToolBindings(host).single()
        val result = AgentModelClient.ToolResult("builtin-result")

        assertEquals(
            result.content,
            AgentRuntimeRunExecutor.commitPluginToolResult(binding.modelName, binding, result, host).content,
        )
        assertEquals("builtin-result", result.content)
    }

    private fun toolSchema(name: String = "late_result") = JSONObject(
        """{"type":"function","function":{"name":"$name","description":"test","parameters":{"type":"object","properties":{}}}}""",
    )
}
