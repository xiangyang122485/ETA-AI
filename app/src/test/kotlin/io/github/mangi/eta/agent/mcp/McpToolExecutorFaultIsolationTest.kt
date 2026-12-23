package io.github.mangi.eta.agent.mcp

import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.data.model.McpProtocolMode
import io.github.mangi.eta.data.model.McpServerSetting
import io.github.mangi.eta.data.model.McpToolDefinition
import io.github.mangi.eta.plugin.EtaKernel
import io.github.mangi.eta.plugin.EtaPlugin
import io.github.mangi.eta.plugin.EtapPackageLoader
import io.github.mangi.eta.plugin.MemoryPluginStateStore
import io.github.mangi.eta.plugin.McpServerContribution
import io.github.mangi.eta.plugin.PluginCapability
import io.github.mangi.eta.plugin.PluginHost
import io.github.mangi.eta.plugin.PluginManifest
import io.github.mangi.eta.plugin.PluginRuntime
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 一台服务器坏掉时，本轮不该被它拖着反复等超时。
 *
 * 用注入的假客户端控制每一步的结果：失败要不要换连接、连续失败几次后停手、
 * 一次成功能不能把计数清零，这些只看"又开了几次连接"就能看出来。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class McpToolExecutorFaultIsolationTest {
    @Test
    fun aFailedCallDropsTheConnectionSoTheNextCallStartsClean() {
        val transport = ScriptedTransport(listOf(failed("连接被拒"), failed("连接被拒")))
        transport.executor().use { executor ->
            assertEquals("MCP_CALL_FAILED", executor.call().code())
            assertEquals("MCP_CALL_FAILED", executor.call().code())
        }
        assertEquals(2, transport.opens)
    }

    @Test
    fun threeConsecutiveFailuresStopTouchingThatServerForTheRestOfTheRun() {
        val transport = ScriptedTransport(List(10) { failed("读取超时") })
        transport.executor().use { executor ->
            repeat(3) { executor.call() }
            val blocked = executor.call()
            assertEquals("MCP_SERVER_UNAVAILABLE", blocked.code())
            assertEquals(true, blocked.message().contains("测试服务器"))
        }
        assertEquals(3, transport.opens)
    }

    @Test
    fun oneSuccessfulCallClearsTheFailureStreak() {
        val transport = ScriptedTransport(
            listOf(failed("连接被拒"), failed("连接被拒"), ok(), failed("连接被拒"), failed("连接被拒"), failed("连接被拒")),
        )
        transport.executor().use { executor ->
            repeat(3) { executor.call() }
            assertEquals(3, transport.opens)
            // 成功那一次留下的连接接着用，失败后作废。
            assertEquals("MCP_CALL_FAILED", executor.call().code())
            assertEquals(3, transport.opens)
            assertEquals("MCP_CALL_FAILED", executor.call().code())
            assertEquals(4, transport.opens)
            // 这里是连续第 3 次失败：真的去开了连接，说明成功确实把计数清零了。
            assertEquals("MCP_SERVER_UNAVAILABLE", executor.call().code())
            assertEquals(5, transport.opens)
            assertEquals("MCP_SERVER_UNAVAILABLE", executor.call().code())
            assertEquals(5, transport.opens)
        }
    }

    @Test
    fun aToolLevelErrorIsNotATransportFailure() {
        val transport = ScriptedTransport(
            listOf(ok(isError = true), ok(isError = true), failed("连接被拒"), failed("连接被拒"), failed("连接被拒")),
        )
        transport.executor().use { executor ->
            val toolError = executor.call()
            assertEquals("MCP_TOOL_ERROR", toolError.code())
            assertFalse(JSONObject(toolError.content).getBoolean("ok"))
            executor.call()
            executor.call()
            executor.call()
            val lastAttempt = executor.call()
            // 前两次工具级报错不算失败：第 2 次用的还是同一个连接，第 4、5 次都还有资格重开。
            assertEquals(3, transport.opens)
            assertEquals("MCP_SERVER_UNAVAILABLE", lastAttempt.code())
        }
    }

    @Test
    fun importedEtapMcpUsesSnapshotTransportAndRevocationLeavesHostMcpUsable() {
        val packageDefinition = EtapPackageLoader.load(etapFixture())
        val capabilities = setOf(PluginCapability.MCP, PluginCapability.NETWORK)
        val host = PluginHost(
            store = MemoryPluginStateStore(),
            grantedCapabilities = capabilities,
            requireExplicitCapabilityGrants = true,
        )
        host.registerInstalledPackage(packageDefinition, imported = true)
        host.startAll()

        assertTrue(EtaKernel.pluginMcpServers(host).isEmpty())
        assertTrue(runCatching { host.enable("test.plugin", manual = true) }.isFailure)

        host.grantCapabilities("test.plugin", capabilities)
        host.enable("test.plugin", manual = true)
        val binding = EtaKernel.pluginMcpServers(host).single()
        val discovered = fixtureDiscovery(binding.setting)
        val snapshot = McpRunSnapshot(
            discovered.tools.map { tool ->
                McpRunTool(
                    modelName = McpRunSnapshot.modelToolName(binding.setting.id, tool.name),
                    server = binding.setting.copy(
                        tools = discovered.tools,
                        enabledToolNames = discovered.tools.mapTo(mutableSetOf()) { it.name },
                        lastProtocolVersion = discovered.protocolVersion,
                    ),
                    definition = tool,
                    bearerToken = null,
                    pluginBinding = binding,
                )
            },
        )
        val hostTool = McpRunTool(
            modelName = "mcp_host_echo",
            server = McpServerSetting(
                id = "host-server",
                name = "Normal host MCP",
                url = "http://127.0.0.1:9/mcp",
                lastProtocolVersion = McpProtocolMode.LEGACY,
            ),
            definition = McpToolDefinition(name = "host_echo", inputSchemaJson = "{}"),
            bearerToken = null,
        )
        val callEntered = CountDownLatch(1)
        val releaseCall = CountDownLatch(1)
        val executor = McpToolExecutor(
            snapshot = McpRunSnapshot(snapshot.tools + hostTool),
            isPluginBindingActive = EtaKernel::isPluginMcpBindingActive,
            registerPluginClient = EtaKernel::registerPluginMcpClient,
            openClient = { server, _, _, _, _, _ ->
                if (server.id != binding.setting.id) {
                    fixtureClient(server.id)
                } else {
                    object : McpClient {
                        override fun discoverTools() = discovered

                        override fun callTool(tool: McpToolDefinition, arguments: JSONObject): JSONObject {
                            callEntered.countDown()
                            check(releaseCall.await(2, TimeUnit.SECONDS))
                            return fixtureResult("ETAP_FIXTURE_OK")
                        }

                        override fun close() {
                            releaseCall.countDown()
                        }
                    }
                }
            },
        )
        val pluginResult = AtomicReference<AgentModelClient.ToolResult>()
        val caller = Thread {
            pluginResult.set(
                executor.execute(
                    AgentModelClient.ToolCall(
                        id = "fixture-call",
                        name = snapshot.tools.single().modelName,
                        argumentsJson = "{}",
                    ),
                ),
            )
        }

        try {
            caller.start()
            assertTrue(callEntered.await(2, TimeUnit.SECONDS))
            host.disable("test.plugin")
            releaseCall.countDown()
            caller.join(2_000)

            assertFalse(caller.isAlive)
            assertEquals("PLUGIN_DISABLED", JSONObject(requireNotNull(pluginResult.get()).content).getString("code"))
            assertEquals("PLUGIN_DISABLED", executor.call(snapshot.tools.single().modelName).code())

            val hostCall = executor.execute(
                AgentModelClient.ToolCall("host-call", hostTool.modelName, "{}"),
            )
            assertEquals("ETAP_HOST_OK", JSONObject(hostCall.content).getJSONArray("content").getString(0))
        } finally {
            releaseCall.countDown()
            caller.join(2_000)
            executor.close()
        }
    }

    @Test
    fun revokingPluginDuringCallDiscardsTheTransportFailure() {
        val capabilities = setOf(PluginCapability.MCP, PluginCapability.NETWORK)
        val ownerId = "test.mcp"
        val host = PluginHost(MemoryPluginStateStore(), capabilities)
        val contribution = McpServerContribution(
            "remote",
            JSONObject("""{"id":"remote","name":"Remote","url":"https://example.com/mcp"}"""),
        )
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
                    context.contribute(io.github.mangi.eta.plugin.ExtensionPoints.MCP_SERVERS, contribution)
                }
            },
        )
        host.startAll()
        val registeredContribution = host.extensionsWithOwner(io.github.mangi.eta.plugin.ExtensionPoints.MCP_SERVERS)
            .single().second
        val generation = requireNotNull(host.activationGeneration(ownerId))
        val server = McpServerSetting(
            id = "plugin.$ownerId.remote",
            name = "Remote",
            url = "https://example.com/mcp",
            lastProtocolVersion = McpProtocolMode.LEGACY,
        )
        val binding = EtaKernel.PluginMcpServerBinding(
            host,
            ownerId,
            generation,
            registeredContribution,
            server,
        )
        val callEntered = CountDownLatch(1)
        val clientClosed = CountDownLatch(1)
        val executor = McpToolExecutor(
            snapshot = pluginSnapshot(server, binding),
            isPluginBindingActive = { candidate ->
                candidate.host.isActiveContribution(
                    candidate.ownerId,
                    candidate.activationGeneration,
                    io.github.mangi.eta.plugin.ExtensionPoints.MCP_SERVERS,
                    candidate.contribution,
                )
            },
            registerPluginClient = { candidate, client ->
                candidate.host.registerOwnedResource(
                    candidate.ownerId,
                    candidate.activationGeneration,
                    capabilities,
                    client,
                )
            },
            openClient = { _, _, _, _, _, _ ->
                object : McpClient {
                    override fun discoverTools() = McpToolDiscovery(McpProtocolMode.LEGACY, emptyList(), null)

                    override fun callTool(tool: McpToolDefinition, arguments: JSONObject): JSONObject {
                        callEntered.countDown()
                        check(clientClosed.await(2, TimeUnit.SECONDS))
                        throw IOException("client closed by plugin revocation")
                    }

                    override fun close() {
                        clientClosed.countDown()
                    }
                }
            },
        )
        val result = AtomicReference<AgentModelClient.ToolResult>()
        val caller = Thread { result.set(executor.call()) }

        caller.start()
        assertEquals(true, callEntered.await(2, TimeUnit.SECONDS))
        host.disable(ownerId)
        caller.join(2_000)

        assertEquals(false, caller.isAlive)
        assertTrue(clientClosed.await(1, TimeUnit.SECONDS))
        assertEquals("PLUGIN_DISABLED", requireNotNull(result.get()).code())
        executor.close()
    }

    @Test
    fun revokingPluginDuringSuccessfulCallDiscardsTheLateResult() {
        val capabilities = setOf(PluginCapability.MCP, PluginCapability.NETWORK)
        val ownerId = "test.mcp.late-success"
        val host = PluginHost(MemoryPluginStateStore(), capabilities)
        val contribution = McpServerContribution(
            "remote",
            JSONObject("""{"id":"remote","name":"Remote","url":"https://example.com/mcp"}"""),
        )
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
                    context.contribute(io.github.mangi.eta.plugin.ExtensionPoints.MCP_SERVERS, contribution)
                }
            },
        )
        host.startAll()
        val registeredContribution = host.extensionsWithOwner(io.github.mangi.eta.plugin.ExtensionPoints.MCP_SERVERS)
            .single().second
        val server = McpServerSetting(
            id = "plugin.$ownerId.remote",
            name = "Remote",
            url = "https://example.com/mcp",
            lastProtocolVersion = McpProtocolMode.LEGACY,
        )
        val binding = EtaKernel.PluginMcpServerBinding(
            host,
            ownerId,
            requireNotNull(host.activationGeneration(ownerId)),
            registeredContribution,
            server,
        )
        val callEntered = CountDownLatch(1)
        val releaseCall = CountDownLatch(1)
        val clientClosed = CountDownLatch(1)
        val closeCount = AtomicInteger()
        val executor = McpToolExecutor(
            snapshot = pluginSnapshot(server, binding),
            isPluginBindingActive = { candidate ->
                candidate.host.isActiveContribution(
                    candidate.ownerId,
                    candidate.activationGeneration,
                    io.github.mangi.eta.plugin.ExtensionPoints.MCP_SERVERS,
                    candidate.contribution,
                )
            },
            registerPluginClient = { candidate, client ->
                candidate.host.registerOwnedResource(
                    candidate.ownerId,
                    candidate.activationGeneration,
                    capabilities,
                    client,
                )
            },
            openClient = { _, _, _, _, _, _ ->
                object : McpClient {
                    override fun discoverTools() = McpToolDiscovery(McpProtocolMode.LEGACY, emptyList(), null)

                    override fun callTool(tool: McpToolDefinition, arguments: JSONObject): JSONObject {
                        callEntered.countDown()
                        check(releaseCall.await(2, TimeUnit.SECONDS))
                        return ok().invoke()
                    }

                    override fun close() {
                        closeCount.incrementAndGet()
                        clientClosed.countDown()
                    }
                }
            },
        )
        val result = AtomicReference<AgentModelClient.ToolResult>()
        val caller = Thread { result.set(executor.call()) }

        try {
            caller.start()
            assertTrue(callEntered.await(2, TimeUnit.SECONDS))
            host.disable(ownerId)
            assertTrue(clientClosed.await(1, TimeUnit.SECONDS))
            assertFalse(
                host.isActiveContribution(
                    ownerId,
                    binding.activationGeneration,
                    io.github.mangi.eta.plugin.ExtensionPoints.MCP_SERVERS,
                    binding.contribution,
                ),
            )
            releaseCall.countDown()
            caller.join(2_000)

            assertFalse(caller.isAlive)
            assertEquals("PLUGIN_DISABLED", requireNotNull(result.get()).code())
            assertEquals("PLUGIN_DISABLED", executor.call().code())
        } finally {
            releaseCall.countDown()
            caller.join(2_000)
            executor.close()
        }

        assertEquals(1, closeCount.get())
    }

    @Test
    fun concurrentFirstCallsKeepOneClientAndCloseTheLosingClientOnce() {
        val capabilities = setOf(PluginCapability.MCP, PluginCapability.NETWORK)
        val ownerId = "test.concurrent.mcp"
        val host = PluginHost(MemoryPluginStateStore(), capabilities)
        val contribution = McpServerContribution(
            "remote",
            JSONObject("""{"id":"remote","name":"Remote","url":"https://example.com/mcp"}"""),
        )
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
                    context.contribute(io.github.mangi.eta.plugin.ExtensionPoints.MCP_SERVERS, contribution)
                }
            },
        )
        host.startAll()
        val registeredContribution = host.extensionsWithOwner(io.github.mangi.eta.plugin.ExtensionPoints.MCP_SERVERS)
            .single().second
        val server = McpServerSetting(
            id = "plugin.$ownerId.remote",
            name = "Remote",
            url = "https://example.com/mcp",
            lastProtocolVersion = McpProtocolMode.LEGACY,
        )
        val binding = EtaKernel.PluginMcpServerBinding(
            host,
            ownerId,
            requireNotNull(host.activationGeneration(ownerId)),
            registeredContribution,
            server,
        )
        val openersEntered = CountDownLatch(2)
        val releaseOpeners = CountDownLatch(1)
        val openedClients = mutableListOf<CountingClient>()
        val clientLock = Any()
        val openCount = AtomicInteger()
        val executor = McpToolExecutor(
            snapshot = pluginSnapshot(server, binding),
            isPluginBindingActive = { candidate ->
                candidate.host.isActiveContribution(
                    candidate.ownerId,
                    candidate.activationGeneration,
                    io.github.mangi.eta.plugin.ExtensionPoints.MCP_SERVERS,
                    candidate.contribution,
                )
            },
            registerPluginClient = { candidate, client ->
                candidate.host.registerOwnedResource(
                    candidate.ownerId,
                    candidate.activationGeneration,
                    capabilities,
                    client,
                )
            },
            openClient = { _, _, _, _, _, _ ->
                val client = CountingClient()
                synchronized(clientLock) { openedClients += client }
                openCount.incrementAndGet()
                openersEntered.countDown()
                check(releaseOpeners.await(2, TimeUnit.SECONDS))
                client
            },
        )
        val results = arrayOfNulls<AgentModelClient.ToolResult>(2)
        val callers = List(2) { index -> Thread { results[index] = executor.call() } }

        try {
            callers.forEach { it.start() }
            assertTrue(openersEntered.await(2, TimeUnit.SECONDS))
            releaseOpeners.countDown()
            callers.forEach { it.join(2_000) }

            assertTrue(callers.none { it.isAlive })
            assertEquals(2, openCount.get())
            assertEquals(2, openedClients.size)
            assertEquals(listOf(1, 0), openedClients.map { it.closeCount.get() }.sortedDescending())
            assertTrue(results.all { it != null && JSONObject(it.content).getBoolean("ok") })

            val reusedResult = executor.call()
            assertTrue(JSONObject(reusedResult.content).getBoolean("ok"))
            assertEquals(2, openCount.get())
            assertEquals(listOf(1, 0), openedClients.map { it.closeCount.get() }.sortedDescending())
        } finally {
            releaseOpeners.countDown()
            callers.forEach { it.join(2_000) }
            executor.close()
        }

        assertEquals(listOf(1, 1), openedClients.map { it.closeCount.get() }.sorted())
    }

    @Test
    fun unknownToolsFailWithoutOpeningAnything() {
        val transport = ScriptedTransport(listOf(ok()))
        val result = transport.executor().use { it.call("mcp_missing") }
        assertEquals("UNKNOWN_MCP_TOOL", result.code())
        assertEquals(0, transport.opens)
    }

    private fun AgentModelClient.ToolExecutor.call(
        name: String = "mcp_test_echo",
    ): AgentModelClient.ToolResult =
        execute(AgentModelClient.ToolCall(id = "call-${name.hashCode()}", name = name, argumentsJson = "{}"))

    private fun AgentModelClient.ToolResult.code(): String = JSONObject(content).optString("code")

    private fun AgentModelClient.ToolResult.message(): String = JSONObject(content).optString("message")

    private fun failed(message: String): () -> JSONObject = { throw IOException(message) }

    private fun ok(isError: Boolean = false): () -> JSONObject = {
        JSONObject()
            .put("resultType", "complete")
            .put("isError", isError)
            .put("content", JSONArray())
    }

    private class CountingClient : McpClient {
        val closeCount = AtomicInteger()

        override fun discoverTools() = McpToolDiscovery(McpProtocolMode.LEGACY, emptyList(), null)

        override fun callTool(tool: McpToolDefinition, arguments: JSONObject): JSONObject =
            JSONObject()
                .put("resultType", "complete")
                .put("isError", false)
                .put("content", JSONArray())

        override fun close() {
            closeCount.incrementAndGet()
        }
    }

    private class ScriptedTransport(private val script: List<() -> JSONObject>) {
        var opens = 0
            private set
        private var calls = 0

        fun executor(): McpToolExecutor = McpToolExecutor(snapshot()) { _, _, _, _, _, _ ->
            opens += 1
            FakeClient { next() }
        }

        private fun next(): JSONObject {
            val step = script.getOrNull(calls++) ?: throw IOException("脚本已用尽")
            return step()
        }
    }

    private class FakeClient(private val answer: () -> JSONObject) : McpClient {
        override fun discoverTools() = McpToolDiscovery(McpProtocolMode.LEGACY, emptyList(), null)

        override fun callTool(tool: McpToolDefinition, arguments: JSONObject): JSONObject = answer()

        override fun close() = Unit
    }

    private companion object {
        fun etapFixture(): java.io.File {
            val file = Files.createTempFile("eta-mcp-fixture-", ".etap").toFile()
            file.deleteOnExit()
            val manifest = JSONObject()
                .put(
                    "manifest",
                    JSONObject()
                        .put("id", "test.plugin")
                        .put("name", "Test MCP")
                        .put("version", "1.0.0")
                        .put("runtime", "JS")
                        .put("defaultEnabled", false)
                        .put("maxCrashes", 1)
                        .put("capabilities", JSONArray(listOf(PluginCapability.MCP, PluginCapability.NETWORK))),
                )
                .put(
                    "mcpServers",
                    JSONArray().put(
                        JSONObject()
                            .put("id", "fixture")
                            .put("name", "In-memory fixture")
                            .put("url", "https://fixture.invalid/mcp"),
                    ),
                )
            ZipOutputStream(FileOutputStream(file)).use { zip ->
                zip.putNextEntry(ZipEntry("manifest.json"))
                zip.write(manifest.toString().toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
            return file
        }

        fun fixtureDiscovery(server: McpServerSetting): McpToolDiscovery =
            fixtureClient(server.id).use { it.discoverTools() }

        fun fixtureClient(serverId: String): McpClient = object : McpClient {
            override fun discoverTools() = McpToolDiscovery(
                protocolVersion = McpProtocolMode.LEGACY,
                tools = listOf(McpToolDefinition(name = "fixture_echo", inputSchemaJson = "{}")),
                cacheTtlMs = null,
            )

            override fun callTool(tool: McpToolDefinition, arguments: JSONObject): JSONObject =
                fixtureResult(if (serverId == "host-server") "ETAP_HOST_OK" else "ETAP_FIXTURE_OK")

            override fun close() = Unit
        }

        fun fixtureResult(marker: String): JSONObject =
            JSONObject()
                .put("resultType", "complete")
                .put("isError", false)
                .put(
                    "content",
                    JSONArray().put(JSONObject().put("type", "text").put("text", marker)),
                )

        fun pluginSnapshot(
            server: McpServerSetting,
            binding: EtaKernel.PluginMcpServerBinding,
        ): McpRunSnapshot = McpRunSnapshot(
            listOf(
                McpRunTool(
                    modelName = "mcp_test_echo",
                    server = server,
                    definition = McpToolDefinition(name = "echo", inputSchemaJson = "{}"),
                    bearerToken = null,
                    pluginBinding = binding,
                ),
            ),
        )

        fun snapshot(): McpRunSnapshot {
            val server = McpServerSetting(
                id = "server-1",
                name = "测试服务器",
                url = "http://127.0.0.1:9/mcp",
                lastProtocolVersion = McpProtocolMode.LEGACY,
            )
            return McpRunSnapshot(
                listOf(
                    McpRunTool(
                        modelName = "mcp_test_echo",
                        server = server,
                        definition = McpToolDefinition(name = "echo", inputSchemaJson = "{}"),
                        bearerToken = null,
                    ),
                ),
            )
        }
    }
}
