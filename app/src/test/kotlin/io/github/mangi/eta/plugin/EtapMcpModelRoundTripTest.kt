package io.github.mangi.eta.plugin

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import io.github.mangi.eta.agent.mcp.McpHttpClient
import io.github.mangi.eta.agent.mcp.McpRunSnapshot
import io.github.mangi.eta.agent.mcp.McpToolExecutor
import io.github.mangi.eta.agent.mcp.RoutingToolExecutor
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.model.provider.AgentProviderClient
import io.github.mangi.eta.agent.model.provider.EndpointKind
import io.github.mangi.eta.agent.model.provider.ProviderCapabilities
import io.github.mangi.eta.agent.model.provider.ProviderEvent
import io.github.mangi.eta.agent.model.provider.ProviderRequest
import io.github.mangi.eta.agent.model.provider.ProviderResponse
import io.github.mangi.eta.agent.runtime.AgentRunController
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
class EtapMcpModelRoundTripTest {
    @get:Rule
    val temporaryFolder = org.junit.rules.TemporaryFolder()

    @Test
    fun grantedExternalEtapMcpResultReturnsInNextProviderRequest() = runBlocking {
        EtaKernel.shutdown()
        EtaDatabase.closeForTests()
        val app = RuntimeEnvironment.getApplication()
        val prefix = "plugin-mcp-model-roundtrip-${UUID.randomUUID()}"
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
        try {
            fixture.start()
            assertTrue(EtaKernel.install(context) != null)
            val manifest = EtaKernel.installEtapPackage(samplePackage().inputStream())
            val host = requireNotNull(EtaKernel.pluginHost())
            host.grantCapabilities(manifest.id, setOf(PluginCapability.MCP, PluginCapability.NETWORK))
            host.enable(manifest.id, manual = true)
            McpServerRepository.init(context)

            val snapshot = McpRunSnapshot.load(
                waitForRefresh = true,
                discover = { _, _, _, _ -> error("user MCP discovery must not handle ETAP servers") },
                openPluginClient = { setting ->
                    McpHttpClient(
                        setting.copy(url = "http://127.0.0.1:${fixture.address.port}/rpc"),
                        bearerToken = null,
                        followRedirects = false,
                    )
                },
            )
            val tool = snapshot.tools.single()
            assertEquals(manifest.id, tool.pluginBinding?.ownerId)
            val additionalTools = JSONArray().also(snapshot::appendModelTools)
            assertTrue(additionalTools.toString().contains(tool.modelName))

            val provider = RoundTripProvider(tool.modelName)
            val routing = RoutingToolExecutor(
                local = AgentModelClient.ToolExecutor { error("unexpected local tool: ${it.name}") },
                mcp = McpToolExecutor(
                    snapshot,
                    openClient = { setting, _, _, _, _, followRedirects ->
                        assertFalse("ETAP MCP connections must reject redirects", followRedirects)
                        McpHttpClient(
                            setting.copy(url = "http://127.0.0.1:${fixture.address.port}/rpc"),
                            bearerToken = null,
                            followRedirects = false,
                        )
                    },
                ),
                snapshot = snapshot,
            )

            val result = AgentModelClient.complete(
                config = AgentModelClient.ModelConfig(
                    baseUrl = "https://example.invalid/v1",
                    apiKey = "test-key",
                    model = "test-model",
                    contextWindow = 128_000,
                    systemPrompt = "",
                    browserTools = false,
                ),
                prompt = "调用外部 MCP 后返回结果",
                provider = provider,
                toolExecutor = routing,
                additionalTools = additionalTools,
            )

            assertEquals("模型已收到 ETAP_FIXTURE_OK", result.content)
            assertEquals(2, provider.requests.size)
            assertTrue(provider.requests.first().tools.toString().contains(tool.modelName))
            val secondMessages = provider.requests[1].messages
            val returnedToolResult = (0 until secondMessages.length())
                .map(secondMessages::getJSONObject)
                .single { it.optString("role") == "tool" }
            assertEquals("mcp-call", returnedToolResult.optString("tool_call_id"))
            assertTrue(returnedToolResult.optString("content").contains("ETAP_FIXTURE_OK"))
            assertEquals(1, calls.get())
            assertTrue(requests.get() >= 2)
        } finally {
            fixture.stop(0)
            fixtureExecutor.shutdownNow()
            EtaKernel.shutdown()
            EtaDatabase.closeForTests()
            context.deleteDatabase("eta.db")
        }
    }

    private class RoundTripProvider(private val modelToolName: String) : AgentProviderClient {
        override val id = "scripted-etap-mcp"
        override val capabilities = ProviderCapabilities(
            endpoint = EndpointKind.CHAT_COMPLETIONS,
            streamingText = true,
            streamingToolCalls = true,
            imageInput = true,
            toolResultImages = false,
            strictTools = false,
            parallelToolCalls = false,
        )
        val requests = mutableListOf<ProviderRequest>()

        override fun complete(
            request: ProviderRequest,
            runController: AgentRunController,
            onEvent: (ProviderEvent) -> Unit,
        ): ProviderResponse {
            requests += ProviderRequest(
                config = request.config,
                messages = JSONArray(request.messages.toString()),
                tools = JSONArray(request.tools.toString()),
                sessionId = request.sessionId,
                purpose = request.purpose,
                toolResultImages = request.toolResultImages,
            )
            return if (requests.size == 1) {
                assertTrue(request.tools.toString().contains(modelToolName))
                ProviderResponse(
                    JSONObject()
                        .put("role", "assistant")
                        .put("content", "")
                        .put("finish_reason", "tool_calls")
                        .put("tool_calls", JSONArray().put(
                            JSONObject()
                                .put("id", "mcp-call")
                                .put("type", "function")
                                .put("function", JSONObject()
                                    .put("name", modelToolName)
                                    .put("arguments", "{}")),
                        )),
                )
            } else {
                val toolResult = (0 until request.messages.length())
                    .map(request.messages::getJSONObject)
                    .single { it.optString("role") == "tool" }
                assertEquals("mcp-call", toolResult.optString("tool_call_id"))
                assertTrue(toolResult.optString("content").contains("ETAP_FIXTURE_OK"))
                ProviderResponse(
                    JSONObject()
                        .put("role", "assistant")
                        .put("content", "模型已收到 ETAP_FIXTURE_OK")
                        .put("finish_reason", "stop"),
                )
            }
        }
    }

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
