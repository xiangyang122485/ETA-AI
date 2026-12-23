package io.github.mangi.eta.plugin

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import io.github.mangi.eta.agent.mcp.McpHttpClient
import io.github.mangi.eta.agent.mcp.McpRunSnapshot
import io.github.mangi.eta.agent.mcp.McpToolExecutor
import io.github.mangi.eta.agent.mcp.RoutingToolExecutor
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.data.db.EtaDatabase
import io.github.mangi.eta.data.repository.McpServerRepository
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class EtapMcpLifecycleKernelTest {
    @get:Rule
    val temporaryFolder = org.junit.rules.TemporaryFolder()

    private val requestCount = AtomicInteger()
    private val toolCallCount = AtomicInteger()

    @Test
    fun realPackageDiscoversCallsAndRevokesMcpGeneration() = runBlocking {
        EtaKernel.shutdown()
        EtaDatabase.closeForTests()
        val app = RuntimeEnvironment.getApplication()
        val prefix = "plugin-mcp-lifecycle-${UUID.randomUUID()}"
        val filesRoot = temporaryFolder.newFolder("files")
        val context = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = filesRoot
            override fun getSharedPreferences(name: String, mode: Int) =
                app.getSharedPreferences("$prefix-$name", mode)
        }
        if (context.getDatabasePath("eta.db").exists()) check(context.deleteDatabase("eta.db"))
        val fixture = fixtureServer()
        val server = fixture.server
        try {
            assertTrue(server.address.port > 0)
            server.start()
            val base = "https://mcp.example.invalid/rpc"
            assertTrue("Kernel must initialize", EtaKernel.install(context) != null)
            val manifest = EtaKernel.installEtapPackage(samplePackage().inputStream())
            assertEquals("eta.demo.mcp.lifecycle", manifest.id)
            val host = requireNotNull(EtaKernel.pluginHost())
            assertTrue(EtaKernel.pluginMcpServers(host).isEmpty())
            assertEquals(PluginHost.PluginState.REGISTERED, host.status().single { it.id == manifest.id }.state)
            assertTrue(runCatching { host.enable(manifest.id, manual = true) }.exceptionOrNull() is PluginException)

            host.grantCapabilities(manifest.id, setOf(PluginCapability.MCP, PluginCapability.NETWORK))
            host.enable(manifest.id, manual = true)
            val binding = EtaKernel.pluginMcpServers(host).single()
            assertEquals("Eta MCP Fixture", binding.setting.name)
            assertEquals(base, binding.setting.url)

            McpServerRepository.init(context)
            val snapshot = McpRunSnapshot.load(
                waitForRefresh = true,
                discover = { _, _, _, _ -> error("user MCP path must not handle package servers") },
                openPluginClient = {
                    McpHttpClient(
                        it.copy(url = "http://127.0.0.1:${server.address.port}/rpc"),
                        bearerToken = null,
                        followRedirects = false,
                    )
                },
            )
            assertEquals(listOf("fixture_echo"), snapshot.tools.map { it.definition.name })
            val schemas = JSONArray().also(snapshot::appendModelTools)
            val modelName = schemas.getJSONObject(0).getJSONObject("function").getString("name")
            assertTrue(modelName.startsWith("mcp_"))

            val executor = McpToolExecutor(
                snapshot,
                openClient = { setting, _, _, _, _, followRedirects ->
                    assertFalse("ETAP MCP connections must reject redirects", followRedirects)
                    McpHttpClient(
                        setting.copy(url = "http://127.0.0.1:${server.address.port}/rpc"),
                        bearerToken = null,
                        followRedirects = false,
                    )
                },
            )
            val result = executor.execute(AgentModelClient.ToolCall("fixture-call", modelName, "{}"))
            assertTrue(JSONObject(result.content).optBoolean("ok"))
            assertTrue(result.content.contains("ETAP_FIXTURE_OK"))
            assertEquals(1, toolCallCount.get())
            assertTrue(requestCount.get() >= 2)

            val oldBinding = snapshot.tools.single().pluginBinding ?: error("snapshot lost package owner binding")
            val oldGeneration = oldBinding.activationGeneration
            executor.close()
            host.revokeCapabilities(manifest.id, setOf(PluginCapability.MCP, PluginCapability.NETWORK))
            assertFalse(host.isActive(manifest.id, oldGeneration))
            assertFalse(EtaKernel.isPluginMcpBindingActive(oldBinding))
            assertTrue(EtaKernel.pluginMcpServers(host).isEmpty())
            val staleCatalog = JSONArray().also(snapshot::appendModelTools)
            assertEquals(0, staleCatalog.length())
            val staleExecutor = McpToolExecutor(snapshot)
            val stale = staleExecutor.execute(AgentModelClient.ToolCall("stale", modelName, "{}"))
            assertEquals("PLUGIN_DISABLED", JSONObject(stale.content).optString("code"))
            val routed = RoutingToolExecutor(
                local = AgentModelClient.ToolExecutor { AgentModelClient.ToolResult("local fallback") },
                mcp = staleExecutor,
                snapshot = snapshot,
            )
            val staleRouted = routed.execute(AgentModelClient.ToolCall("stale-routed", modelName, "{}"))
            assertEquals("PLUGIN_DISABLED", JSONObject(staleRouted.content).optString("code"))
            val staleDetail = snapshot.directoryResult("""{"name":"$modelName"}""").content
            assertEquals("UNKNOWN_MCP_TOOL", JSONObject(staleDetail).optString("code"))
            assertFalse(staleDetail.contains("inputSchema"))
            assertEquals(1, toolCallCount.get())
            routed.close()
        } finally {
            server.stop(0)
            fixture.executor.shutdownNow()
            EtaKernel.shutdown()
            EtaDatabase.closeForTests()
            context.deleteDatabase("eta.db")
        }
    }

    private data class FixtureServer(val server: HttpServer, val executor: ExecutorService)

    private fun fixtureServer(): FixtureServer {
        val executor = Executors.newSingleThreadExecutor()
        val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        server.executor = executor
        server.createContext("/rpc") { exchange ->
            requestCount.incrementAndGet()
            val request = JSONObject(exchange.requestBody.bufferedReader().use { it.readText() })
            val id = request.optLong("id")
            when (request.optString("method")) {
                "tools/list" -> exchange.respond(
                    200,
                    JSONObject()
                        .put("jsonrpc", "2.0")
                        .put("id", id)
                        .put("result", JSONObject()
                            .put("resultType", "complete")
                            .put("tools", JSONArray().put(JSONObject()
                                .put("name", "fixture_echo")
                                .put("inputSchema", JSONObject().put("type", "object")))))
                        .toString(),
                )
                "tools/call" -> {
                    toolCallCount.incrementAndGet()
                    exchange.respond(
                    200,
                    JSONObject()
                        .put("jsonrpc", "2.0")
                        .put("id", id)
                        .put("result", JSONObject()
                            .put("resultType", "complete")
                            .put("content", JSONArray().put(JSONObject()
                                .put("type", "text")
                                .put("text", "ETAP_FIXTURE_OK"))))
                        .toString(),
                    )
                }
                else -> exchange.respond(404, "unknown method")
            }
        }
        return FixtureServer(server, executor)
    }

    private fun HttpExchange.respond(status: Int, body: String) {
        val bytes = body.toByteArray()
        responseHeaders.add("Content-Type", "application/json")
        sendResponseHeaders(status, bytes.size.toLong())
        responseBody.use { it.write(bytes) }
    }

    private fun samplePackage(): File {
        var candidate = File(requireNotNull(System.getProperty("user.dir"))).canonicalFile
        repeat(8) {
            val packageFile = File(candidate, "samples/plugins/eta-mcp-lifecycle.etap")
            if (packageFile.isFile) return packageFile
            candidate = candidate.parentFile ?: throw AssertionError("repository root was not found")
        }
        throw AssertionError("samples/plugins/eta-mcp-lifecycle.etap was not found")
    }

}
