package io.github.mangi.eta.plugin

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import io.github.mangi.eta.agent.mcp.McpHttpClient
import io.github.mangi.eta.agent.mcp.McpRunSnapshot
import io.github.mangi.eta.agent.mcp.McpToolExecutor
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.data.db.EtaDatabase
import io.github.mangi.eta.data.repository.McpServerRepository
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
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
import kotlinx.coroutines.runBlocking

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class EtapMcpReauthorizationConsumerTest {
    @get:Rule
    val temporaryFolder = org.junit.rules.TemporaryFolder()

    @Test
    fun reauthorizedPackageReachesMcpConsumerAndRejectsOldGenerationSnapshot() = runBlocking {
        EtaKernel.shutdown()
        EtaDatabase.closeForTests()
        val app = RuntimeEnvironment.getApplication()
        val prefix = "plugin-mcp-reauthorization-${UUID.randomUUID()}"
        val filesRoot = temporaryFolder.newFolder("files")
        val context = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = filesRoot
            override fun getSharedPreferences(name: String, mode: Int) =
                app.getSharedPreferences("$prefix-$name", mode)
        }
        val requests = AtomicInteger()
        val calls = AtomicInteger()
        val fixtureExecutor = Executors.newSingleThreadExecutor()
        val fixture = fixtureServer(requests, calls, fixtureExecutor)
        val capabilities = setOf(PluginCapability.MCP, PluginCapability.NETWORK)
        val serverUrl = "https://mcp.example.invalid/rpc"
        try {
            fixture.start()
            assertTrue(EtaKernel.install(context) != null)
            val manifest = EtaKernel.installEtapPackage(samplePackage().inputStream())
            val host = requireNotNull(EtaKernel.pluginHost())
            host.grantCapabilities(manifest.id, capabilities)
            host.enable(manifest.id, manual = true)

            McpServerRepository.init(context)
            val oldSnapshot = discoverSnapshot(fixture, serverUrl)
            val oldTool = oldSnapshot.tools.single()
            val oldBinding = requireNotNull(oldTool.pluginBinding)
            val oldGeneration = oldBinding.activationGeneration
            assertEquals(manifest.id, oldBinding.ownerId)
            assertEquals("fixture_echo", oldTool.definition.name)
            assertEquals("ETAP_FIXTURE_OK", call(oldSnapshot, oldTool.modelName, fixture).let {
                JSONObject(it.content).getJSONArray("content").getString(0)
            })
            assertEquals(1, calls.get())

            host.revokeCapabilities(manifest.id, capabilities)
            assertFalse(host.isActive(manifest.id, oldGeneration))
            assertTrue(EtaKernel.pluginMcpServers(host).isEmpty())

            host.grantCapabilities(manifest.id, capabilities)
            host.enable(manifest.id, manual = true)
            val newBinding = EtaKernel.pluginMcpServers(host).single()
            assertEquals(oldBinding.ownerId, newBinding.ownerId)
            assertTrue(newBinding.activationGeneration > oldGeneration)

            val callsBeforeStaleUse = calls.get()
            val stale = executor(oldSnapshot, fixture).use {
                it.execute(AgentModelClient.ToolCall("stale-after-regrant", oldTool.modelName, "{}"))
            }
            assertEquals("PLUGIN_DISABLED", JSONObject(stale.content).optString("code"))
            assertEquals(callsBeforeStaleUse, calls.get())

            val newSnapshot = discoverSnapshot(fixture, serverUrl)
            val newTool = newSnapshot.tools.single()
            assertEquals(manifest.id, newTool.pluginBinding?.ownerId)
            assertEquals(newBinding.activationGeneration, newTool.pluginBinding?.activationGeneration)
            val result = call(newSnapshot, newTool.modelName, fixture)
            assertEquals("ETAP_FIXTURE_OK", JSONObject(result.content).getJSONArray("content").getString(0))
            assertEquals(2, calls.get())
            assertTrue(requests.get() >= 4)
        } finally {
            fixture.stop(0)
            fixtureExecutor.shutdownNow()
            EtaKernel.shutdown()
            EtaDatabase.closeForTests()
            context.deleteDatabase("eta.db")
        }
    }

    private suspend fun discoverSnapshot(fixture: HttpServer, serverUrl: String): McpRunSnapshot =
        McpRunSnapshot.load(
            waitForRefresh = true,
            discover = { _, _, _, _ -> error("user MCP discovery must not handle ETAP servers") },
            openPluginClient = { setting ->
                McpHttpClient(
                    setting.copy(url = "http://127.0.0.1:${fixture.address.port}/rpc"),
                    bearerToken = null,
                    followRedirects = false,
                )
            },
        ).also { snapshot ->
            assertEquals(serverUrl, requireNotNull(snapshot.tools.single().pluginBinding).setting.url)
        }

    private fun call(snapshot: McpRunSnapshot, modelName: String, fixture: HttpServer) =
        executor(snapshot, fixture).use { executor ->
            executor.execute(AgentModelClient.ToolCall("fixture-call", modelName, "{}"))
        }

    private fun executor(snapshot: McpRunSnapshot, fixture: HttpServer) =
        McpToolExecutor(
            snapshot,
            openClient = { setting, _, _, _, _, followRedirects ->
                assertFalse("ETAP MCP connections must reject redirects", followRedirects)
                McpHttpClient(
                    setting.copy(url = "http://127.0.0.1:${fixture.address.port}/rpc"),
                    bearerToken = null,
                    followRedirects = false,
                )
            },
        )

    private fun fixtureServer(
        requests: AtomicInteger,
        calls: AtomicInteger,
        executor: java.util.concurrent.ExecutorService,
    ): HttpServer = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0).apply {
        this.executor = executor
        createContext("/rpc") { exchange ->
            requests.incrementAndGet()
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
                    calls.incrementAndGet()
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
