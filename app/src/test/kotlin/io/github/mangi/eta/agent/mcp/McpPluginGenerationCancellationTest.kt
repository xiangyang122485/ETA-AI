package io.github.mangi.eta.agent.mcp

import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.data.model.McpProtocolMode
import io.github.mangi.eta.data.model.McpServerSetting
import io.github.mangi.eta.data.model.McpToolDefinition
import io.github.mangi.eta.plugin.EtaKernel
import io.github.mangi.eta.plugin.EtaPlugin
import io.github.mangi.eta.plugin.ExtensionPoints
import io.github.mangi.eta.plugin.McpServerContribution
import io.github.mangi.eta.plugin.MemoryPluginStateStore
import io.github.mangi.eta.plugin.PluginCapability
import io.github.mangi.eta.plugin.PluginHost
import io.github.mangi.eta.plugin.PluginManifest
import io.github.mangi.eta.plugin.PluginRuntime
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class McpPluginGenerationCancellationTest {
    @Test
    fun generationChangeClosesOwnedClientAndRejectsItsLateSuccess() {
        val ownerId = "test.mcp.generation-change"
        val capabilities = setOf(PluginCapability.MCP, PluginCapability.NETWORK)
        val contribution = McpServerContribution(
            "remote",
            JSONObject("""{"id":"remote","name":"Remote","url":"http://127.0.0.1:8080/mcp"}"""),
        )
        val host = PluginHost(MemoryPluginStateStore(), capabilities)
        host.register(
            PluginManifest(
                id = ownerId,
                name = ownerId,
                version = "1.0.0",
                runtime = PluginRuntime.BUILTIN,
                defaultEnabled = true,
                capabilities = capabilities,
            ),
            object : EtaPlugin {
                override fun enable(context: io.github.mangi.eta.plugin.PluginContext) {
                    context.contribute(ExtensionPoints.MCP_SERVERS, contribution)
                }
            },
        )
        host.startAll()
        val registeredContribution = host.extensionsWithOwner(ExtensionPoints.MCP_SERVERS).single().second
        val generation = requireNotNull(host.activationGeneration(ownerId))
        val setting = McpServerSetting(
            id = "plugin.$ownerId.remote",
            name = "Remote",
            url = "http://127.0.0.1:8080/mcp",
            lastProtocolVersion = McpProtocolMode.LEGACY,
        )
        val binding = EtaKernel.PluginMcpServerBinding(
            host, ownerId, generation, registeredContribution, setting,
        )
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val clientClosed = CountDownLatch(1)
        val closeCount = AtomicInteger()
        val snapshot = McpRunSnapshot(
            listOf(
                McpRunTool(
                    "mcp_generation_echo",
                    setting,
                    McpToolDefinition(name = "echo", inputSchemaJson = "{}"),
                    bearerToken = null,
                    pluginBinding = binding,
                ),
            ),
        )
        val executor = McpToolExecutor(
            snapshot = snapshot,
            isPluginBindingActive = EtaKernel::isPluginMcpBindingActive,
            registerPluginClient = EtaKernel::registerPluginMcpClient,
            openClient = { _, _, _, _, _, _ ->
                object : McpClient {
                    override fun discoverTools() = McpToolDiscovery(McpProtocolMode.LEGACY, emptyList(), null)

                    override fun callTool(tool: McpToolDefinition, arguments: JSONObject): JSONObject {
                        entered.countDown()
                        check(release.await(2, TimeUnit.SECONDS))
                        return JSONObject()
                            .put("resultType", "complete")
                            .put("isError", false)
                            .put("content", org.json.JSONArray().put(JSONObject().put("type", "text").put("text", "STALE")))
                    }

                    override fun close() {
                        closeCount.incrementAndGet()
                        clientClosed.countDown()
                    }
                }
            },
        )
        val result = AtomicReference<AgentModelClient.ToolResult>()
        val caller = Thread {
            result.set(executor.execute(AgentModelClient.ToolCall("call", "mcp_generation_echo", "{}")))
        }

        try {
            caller.start()
            assertTrue("MCP call did not enter its controlled client", entered.await(2, TimeUnit.SECONDS))
            host.disable(ownerId)
            host.enable(ownerId, manual = true)
            assertTrue(requireNotNull(host.activationGeneration(ownerId)) > generation)
            assertTrue("owner resource was not closed", clientClosed.await(1, TimeUnit.SECONDS))
            release.countDown()
            caller.join(2_000)

            assertFalse(caller.isAlive)
            assertEquals("PLUGIN_DISABLED", JSONObject(requireNotNull(result.get()).content).optString("code"))
            assertFalse(requireNotNull(result.get()).content.contains("STALE"))
            assertEquals(1, closeCount.get())
        } finally {
            release.countDown()
            caller.join(2_000)
            executor.close()
            host.disable(ownerId)
        }
    }
}
