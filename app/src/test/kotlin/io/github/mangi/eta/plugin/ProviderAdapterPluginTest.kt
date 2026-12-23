package io.github.mangi.eta.plugin

import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.model.provider.AgentModelClient.ModelImage
import io.github.mangi.eta.agent.model.provider.AgentProviderClient
import io.github.mangi.eta.agent.model.provider.BrokeredProviderAdapter
import io.github.mangi.eta.agent.model.provider.BrokeredProviderInput
import io.github.mangi.eta.agent.model.provider.BrokeredProviderRequest
import io.github.mangi.eta.agent.model.provider.EndpointKind
import io.github.mangi.eta.agent.model.provider.ProviderCapabilities
import io.github.mangi.eta.agent.model.provider.ProviderRequest
import io.github.mangi.eta.agent.model.provider.ProviderResponse
import io.github.mangi.eta.agent.model.provider.ProviderEvent
import io.github.mangi.eta.agent.model.provider.ProviderClientFactory
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.data.model.ProviderTypes
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.MediaType.Companion.toMediaType

class ProviderAdapterPluginTest {
    @Test
    fun `legacy provider adapter is selected but rejected before receiving credentials`() {
        val host = PluginHost(MemoryPluginStateStore(), PluginCapability.all)
        val adapter = FixtureProvider()
        host.register(
            PluginManifest(
                id = "demo.provider",
                name = "Demo provider",
                version = "1.0.0",
                runtime = PluginRuntime.BUILTIN,
                defaultEnabled = true,
                capabilities = setOf(PluginCapability.MODEL, PluginCapability.NETWORK),
            ),
            object : EtaPlugin {
                override fun enable(context: PluginContext) {
                    context.contribute(
                        ExtensionPoints.PROVIDER_ADAPTERS,
                        ProviderAdapterContribution("https://provider.example/v1", adapter),
                    )
                }
            },
        )
        host.startAll()
        val config = config(baseUrl = "https://provider.example/v1/")

        val selected = ProviderClientFactory.getClient(config, host)

        assertEquals("plugin:demo.provider", selected.id)
        val failure = runCatching {
            selected.complete(
                ProviderRequest(
                    config,
                    JSONArray().put(JSONObject().put("role", "user").put("content", "hello")),
                    JSONArray(),
                    toolResultImages = mapOf(
                        "tool-1" to listOf(ModelImage("data:image/png;base64,AA==", "image/png", 1, source = "tool")),
                    ),
                ),
                AgentRunController(),
            )
        }.exceptionOrNull()
        assertTrue(failure is io.github.mangi.eta.agent.model.provider.AgentModelFailure)
        assertEquals("PROVIDER_BROKER_LEGACY_ADAPTER_DENIED", (failure as io.github.mangi.eta.agent.model.provider.AgentModelFailure).code)
        assertFalse(adapter.called)
        assertFalse("legacy adapter cannot advertise capabilities without the broker contract", selected.capabilities.imageInput)
        assertFalse(selected.capabilities.strictTools)
    }

    @Test
    fun `provider adapter cancellation observes run cancellation`() {
        val host = PluginHost(MemoryPluginStateStore(), PluginCapability.all)
        val adapter = FixtureProvider()
        host.register(
            PluginManifest(
                id = "demo.provider",
                name = "Demo provider",
                version = "1.0.0",
                runtime = PluginRuntime.BUILTIN,
                defaultEnabled = true,
                capabilities = setOf(PluginCapability.MODEL, PluginCapability.NETWORK),
            ),
            object : EtaPlugin {
                override fun enable(context: PluginContext) {
                    context.contribute(
                        ExtensionPoints.PROVIDER_ADAPTERS,
                        ProviderAdapterContribution("https://provider.example/v1", adapter),
                    )
                }
            },
        )
        host.startAll()
        val selected = ProviderClientFactory.getClient(config(), host)
        val controller = AgentRunController().apply { cancel() }

        assertTrue(runCatching {
            selected.complete(ProviderRequest(config(), JSONArray(), JSONArray()), controller)
        }.isFailure)
        assertFalse(adapter.called)
    }

    @Test
    fun `legacy provider adapter is rejected before receiving credentials`() {
        val host = PluginHost(MemoryPluginStateStore(), PluginCapability.all)
        host.register(
            PluginManifest(
                id = "demo.provider",
                name = "Demo provider",
                version = "1.0.0",
                runtime = PluginRuntime.BUILTIN,
                defaultEnabled = true,
                capabilities = setOf(PluginCapability.MODEL, PluginCapability.NETWORK),
            ),
            object : EtaPlugin {
                override fun enable(context: PluginContext) {
                    context.contribute(
                        ExtensionPoints.PROVIDER_ADAPTERS,
                        ProviderAdapterContribution("https://provider.example/v1", object : ProviderAdapter {
                            override val capabilities = ProviderAdapterCapabilities()
                            override fun complete(request: ProviderAdapterRequest, cancellation: ProviderAdapterCancellation) =
                                JSONObject().put("role", "user").toString()
                        }),
                    )
                }
            },
        )
        host.startAll()
        var fallbackCalls = 0
        val selected = ProviderClientFactory.getClient(config(), host, fallbackProvider { fallbackCalls++ })

        val failure = runCatching {
            selected.complete(ProviderRequest(config(), JSONArray(), JSONArray()), AgentRunController())
        }.exceptionOrNull() as io.github.mangi.eta.agent.model.provider.AgentModelFailure
        assertEquals("PROVIDER_BROKER_LEGACY_ADAPTER_DENIED", failure.code)
        assertEquals(0, fallbackCalls)
        assertEquals(PluginHost.PluginState.ENABLED, host.status().single().state)
    }

    @Test
    fun `legacy provider adapter IOException is rejected without invocation`() {
        val host = hostWithAdapter(object : ProviderAdapter {
            override val capabilities = ProviderAdapterCapabilities()
            override fun complete(request: ProviderAdapterRequest, cancellation: ProviderAdapterCancellation): String =
                throw IOException("network unavailable")
        })
        var fallbackCalls = 0
        val selected = ProviderClientFactory.getClient(config(), host, fallbackProvider { fallbackCalls++ })

        val failure = runCatching {
            selected.complete(ProviderRequest(config(), JSONArray(), JSONArray()), AgentRunController())
        }.exceptionOrNull() as io.github.mangi.eta.agent.model.provider.AgentModelFailure

        assertEquals("PROVIDER_BROKER_LEGACY_ADAPTER_DENIED", failure.code)
        assertEquals(0, fallbackCalls)
        assertFalse(host.status().single().state == PluginHost.PluginState.CRASHED)
        assertEquals(0, host.status().single().crashCount)
    }

    @Test
    fun `legacy provider runtime failure is rejected before invocation`() {
        val host = hostWithAdapter(object : ProviderAdapter {
            override val capabilities = ProviderAdapterCapabilities()
            override fun complete(request: ProviderAdapterRequest, cancellation: ProviderAdapterCancellation): String =
                error("adapter bug")
        }, maxCrashes = 2)
        var fallbackCalls = 0
        val selected = ProviderClientFactory.getClient(config(), host, fallbackProvider { fallbackCalls++ })

        val failure = runCatching {
            selected.complete(ProviderRequest(config(), JSONArray(), JSONArray()), AgentRunController())
        }.exceptionOrNull() as io.github.mangi.eta.agent.model.provider.AgentModelFailure

        assertEquals("PROVIDER_BROKER_LEGACY_ADAPTER_DENIED", failure.code)
        assertEquals(0, fallbackCalls)
        assertEquals(PluginHost.PluginState.ENABLED, host.status().single().state)
        assertEquals(0, host.status().single().crashCount)
    }

    @Test
    fun `revoked provider capability removes adapter and previously selected client fails closed`() {
        val store = MemoryPluginStateStore()
        val host = PluginHost(store, PluginCapability.all, requireExplicitCapabilityGrants = true)
        val adapter = FixtureProvider()
        val id = "demo.provider.granted"
        host.register(
            PluginManifest(
                id = id,
                name = id,
                version = "1.0.0",
                runtime = PluginRuntime.BUILTIN,
                defaultEnabled = true,
                capabilities = setOf(PluginCapability.MODEL, PluginCapability.NETWORK),
            ),
            object : EtaPlugin {
                override fun enable(context: PluginContext) {
                    context.contribute(
                        ExtensionPoints.PROVIDER_ADAPTERS,
                        ProviderAdapterContribution("https://provider.example/v1", adapter),
                    )
                }
            },
        )
        host.grantCapabilities(id, setOf(PluginCapability.MODEL, PluginCapability.NETWORK))
        host.startAll()
        var fallbackCalls = 0
        val selected = ProviderClientFactory.getClient(config(), host, fallbackProvider { fallbackCalls++ })
        host.revokeCapabilities(id, setOf(PluginCapability.NETWORK))

        val failure = runCatching {
            selected.complete(ProviderRequest(config(), JSONArray(), JSONArray()), AgentRunController())
        }.exceptionOrNull()

        assertTrue(failure is io.github.mangi.eta.agent.model.provider.AgentModelFailure)
        assertEquals(0, fallbackCalls)
        assertFalse(adapter.called)
        assertTrue(host.extensions(ExtensionPoints.PROVIDER_ADAPTERS).isEmpty())
    }

    @Test
    fun `provider adapter without explicit capability grants never activates`() {
        val host = PluginHost(
            MemoryPluginStateStore(),
            PluginCapability.all,
            requireExplicitCapabilityGrants = true,
        )
        val adapter = FixtureProvider()
        val id = "demo.provider.ungranted"
        host.register(
            PluginManifest(
                id = id,
                name = id,
                version = "1.0.0",
                runtime = PluginRuntime.BUILTIN,
                defaultEnabled = true,
                capabilities = setOf(PluginCapability.MODEL, PluginCapability.NETWORK),
            ),
            object : EtaPlugin {
                override fun enable(context: PluginContext) {
                    context.contribute(
                        ExtensionPoints.PROVIDER_ADAPTERS,
                        ProviderAdapterContribution("https://provider.example/v1", adapter),
                    )
                }
            },
        )

        val report = host.startAll()
        val selected = ProviderClientFactory.getClient(config(), host)

        assertEquals("CAPABILITY_DENIED", report.failed[id])
        assertFalse(adapter.called)
        assertSame(io.github.mangi.eta.agent.model.provider.openai.OpenAiChatCompletionsProvider, selected)
    }

    @Test
    fun `provider adapter does not match a different base URL`() {
        val host = PluginHost(MemoryPluginStateStore(), PluginCapability.all)
        val adapter = FixtureProvider()
        host.register(
            PluginManifest(
                id = "demo.provider",
                name = "Demo provider",
                version = "1.0.0",
                runtime = PluginRuntime.BUILTIN,
                defaultEnabled = true,
                capabilities = setOf(PluginCapability.MODEL, PluginCapability.NETWORK),
            ),
            object : EtaPlugin {
                override fun enable(context: PluginContext) {
                    context.contribute(
                        ExtensionPoints.PROVIDER_ADAPTERS,
                        ProviderAdapterContribution("https://provider.example/v1", adapter),
                    )
                }
            },
        )
        host.startAll()

        val selected = ProviderClientFactory.getClient(config(baseUrl = "https://other.example/v1"), host)

        assertFalse(adapter.called)
        assertSame(io.github.mangi.eta.agent.model.provider.openai.OpenAiChatCompletionsProvider, selected)
    }

    @Test
    fun `provider adapter does not override a recognized provider source`() {
        val host = PluginHost(MemoryPluginStateStore(), PluginCapability.all)
        val adapter = FixtureProvider()
        host.register(
            PluginManifest(
                id = "demo.provider",
                name = "Demo provider",
                version = "1.0.0",
                runtime = PluginRuntime.BUILTIN,
                defaultEnabled = true,
                capabilities = setOf(PluginCapability.MODEL, PluginCapability.NETWORK),
            ),
            object : EtaPlugin {
                override fun enable(context: PluginContext) {
                    context.contribute(
                        ExtensionPoints.PROVIDER_ADAPTERS,
                        ProviderAdapterContribution("https://provider.example/v1", adapter),
                    )
                }
            },
        )
        host.startAll()
        val config = config().copy(providerSourceType = io.github.mangi.eta.data.model.ProviderSourceTypes.OPENAI)

        val selected = ProviderClientFactory.getClient(config, host)

        assertFalse(adapter.called)
        assertSame(io.github.mangi.eta.agent.model.provider.openai.OpenAiChatCompletionsProvider, selected)
    }

    @Test
    fun `provider adapters require model and network capabilities`() {
        val host = PluginHost(MemoryPluginStateStore(), PluginCapability.all)
        host.register(
            PluginManifest(
                id = "demo.provider",
                name = "Demo provider",
                version = "1.0.0",
                runtime = PluginRuntime.BUILTIN,
                defaultEnabled = true,
                capabilities = setOf(PluginCapability.MODEL),
            ),
            object : EtaPlugin {
                override fun enable(context: PluginContext) {
                    context.contribute(
                        ExtensionPoints.PROVIDER_ADAPTERS,
                        ProviderAdapterContribution("https://provider.example/v1", FixtureProvider()),
                    )
                }
            },
        )

        val report = host.startAll()

        assertTrue(report.failed.containsKey("demo.provider"))
        assertEquals("CAPABILITY_NOT_DECLARED", report.failed["demo.provider"])
    }

    @Test
    fun `duplicate provider adapter base URL is rejected`() {
        val host = PluginHost(MemoryPluginStateStore(), PluginCapability.all)
        repeat(2) { index ->
            host.register(
                PluginManifest(
                    id = "demo.provider$index",
                    name = "Demo provider $index",
                    version = "1.0.0",
                    runtime = PluginRuntime.BUILTIN,
                    defaultEnabled = true,
                    capabilities = setOf(PluginCapability.MODEL, PluginCapability.NETWORK),
                ),
                object : EtaPlugin {
                    override fun enable(context: PluginContext) {
                        context.contribute(
                            ExtensionPoints.PROVIDER_ADAPTERS,
                            ProviderAdapterContribution("https://provider.example/v1", FixtureProvider()),
                        )
                    }
                },
            )
        }

        val report = host.startAll()

        assertEquals(1, report.enabled.size)
        assertEquals("PROVIDER_ADAPTER_DUPLICATE", report.failed["demo.provider1"])
    }

    @Test
    fun `provider adapter rejects credentials query and fragment in base URL`() {
        val invalidUrls = listOf(
            "https://user:pass@provider.example/v1",
            "https://provider.example/v1?token=secret",
            "https://provider.example/v1#fragment",
            "http://provider.example/v1",
        )

        invalidUrls.forEach { url ->
            assertTrue(runCatching { ProviderAdapterContribution(url, FixtureProvider()) }.isFailure)
        }
    }

    @Test
    fun `OAuth connections do not use plugin provider adapters`() {
        val host = PluginHost(MemoryPluginStateStore(), PluginCapability.all)
        val adapter = FixtureProvider()
        host.register(
            PluginManifest(
                id = "demo.provider",
                name = "Demo provider",
                version = "1.0.0",
                runtime = PluginRuntime.BUILTIN,
                defaultEnabled = true,
                capabilities = setOf(PluginCapability.MODEL, PluginCapability.NETWORK),
            ),
            object : EtaPlugin {
                override fun enable(context: PluginContext) {
                    context.contribute(
                        ExtensionPoints.PROVIDER_ADAPTERS,
                        ProviderAdapterContribution("https://provider.example/v1", adapter),
                    )
                }
            },
        )
        host.startAll()
        val config = config(baseUrl = "https://provider.example/v1").copy(
            authMode = io.github.mangi.eta.data.model.ProviderAuthModes.OPENAI_CHATGPT,
        )

        val selected = ProviderClientFactory.getClient(config, host)

        assertFalse(adapter.called)
        assertSame(io.github.mangi.eta.agent.model.provider.openai.OpenAiResponsesProvider, selected)
    }

    @Test
    fun `disabling provider plugin leaves previously selected legacy adapter fail closed`() {
        val host = PluginHost(MemoryPluginStateStore(), PluginCapability.all)
        val adapter = FixtureProvider()
        var fallbackCalls = 0
        host.register(
            PluginManifest(
                id = "demo.provider",
                name = "Demo provider",
                version = "1.0.0",
                runtime = PluginRuntime.BUILTIN,
                defaultEnabled = true,
                capabilities = setOf(PluginCapability.MODEL, PluginCapability.NETWORK),
            ),
            object : EtaPlugin {
                override fun enable(context: PluginContext) {
                    context.contribute(
                        ExtensionPoints.PROVIDER_ADAPTERS,
                        ProviderAdapterContribution("https://provider.example/v1", adapter),
                    )
                }
            },
        )
        host.startAll()
        val selected = ProviderClientFactory.getClient(
            config(baseUrl = "https://provider.example/v1"),
            host,
            fallbackProvider { fallbackCalls++ },
        )
        host.disable("demo.provider")
        host.enable("demo.provider", manual = true)

        val failure = runCatching {
            selected.complete(ProviderRequest(config(), JSONArray(), JSONArray()), AgentRunController())
        }.exceptionOrNull()
        assertTrue(failure is io.github.mangi.eta.agent.model.provider.AgentModelFailure)
        assertEquals(0, fallbackCalls)
        assertFalse(adapter.called)
    }

    @Test
    fun `safe mode revokes selected legacy provider adapter and fails closed`() {
        val host = hostWithAdapter(FixtureProvider())
        var fallbackCalls = 0
        val selected = ProviderClientFactory.getClient(config(), host, fallbackProvider { fallbackCalls++ })

        host.setSafeMode(true)
        val failure = runCatching {
            selected.complete(ProviderRequest(config(), JSONArray(), JSONArray()), AgentRunController())
        }.exceptionOrNull()

        assertTrue(failure is io.github.mangi.eta.agent.model.provider.AgentModelFailure)
        assertEquals(0, fallbackCalls)
        assertTrue(host.extensions(ExtensionPoints.PROVIDER_ADAPTERS).isEmpty())
        assertEquals(PluginHost.PluginState.DISABLED, host.status().single().state)
    }

    @Test
    fun `previously selected legacy adapter rejects after disable and reenable`() {
        val host = hostWithAdapter(FixtureProvider())
        var fallbackCalls = 0
        val selected = ProviderClientFactory.getClient(config(), host, fallbackProvider { fallbackCalls++ })
        host.disable("demo.provider")
        host.enable("demo.provider", manual = true)

        val failure = runCatching {
            selected.complete(ProviderRequest(config(), JSONArray(), JSONArray()), AgentRunController())
        }.exceptionOrNull()

        assertTrue(failure is io.github.mangi.eta.agent.model.provider.AgentModelFailure)
        assertEquals(0, fallbackCalls)
        assertEquals(PluginHost.PluginState.ENABLED, host.status().single().state)
    }

    @Test
    fun `cancellation is rejected before legacy adapter invocation`() {
        val host = hostWithAdapter(FixtureProvider())
        val selected = ProviderClientFactory.getClient(config(), host)
        val controller = AgentRunController().apply { cancel() }

        val failure = runCatching {
            selected.complete(ProviderRequest(config(), JSONArray(), JSONArray()), controller)
        }.exceptionOrNull()

        assertTrue(failure != null)
        assertEquals(PluginHost.PluginState.ENABLED, host.status().single().state)
        assertEquals(0, host.status().single().crashCount)
    }

    @Test
    fun `brokered provider consumes remote response in host without adapter decoding or crash attribution`() {
        val secret = "fixture-key"
        val plugin = FixtureBrokeredProvider()
        val host = PluginHost(MemoryPluginStateStore(), PluginCapability.all).apply {
            register(
                PluginManifest(
                    id = "demo.provider", name = "Demo provider", version = "1.0.0",
                    runtime = PluginRuntime.BUILTIN, defaultEnabled = true,
                    capabilities = setOf(PluginCapability.MODEL, PluginCapability.NETWORK), maxCrashes = 2,
                ),
                object : EtaPlugin {
                    override fun enable(context: PluginContext) {
                        context.contribute(
                            ExtensionPoints.PROVIDER_ADAPTERS,
                            ProviderAdapterContribution("https://provider.example/v1", plugin),
                        )
                    }
                },
            )
            startAll()
        }
        val broker = io.github.mangi.eta.agent.model.provider.ProviderHttpsBroker(
            resolver = object : okhttp3.Dns {
                override fun lookup(hostname: String) = listOf(InetAddress.getByAddress(byteArrayOf(8, 8, 8, 8)))
            },
            newClientBuilder = {
                OkHttpClient.Builder().addInterceptor { chain ->
                    assertEquals("Bearer $secret", chain.request().header("Authorization"))
                    Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body("""{"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"host parsed"}}]}""".toResponseBody("application/json".toMediaType()))
                        .build()
                }
            },
        )
        val source = host.activeExtensionsWithOwner(ExtensionPoints.PROVIDER_ADAPTERS).single()
        val binding = io.github.mangi.eta.agent.model.provider.ProviderBrokerBinding(
            host, source.first, host.activationGeneration(source.first)!!, source.second,
        )
        val client = io.github.mangi.eta.agent.model.provider.BrokeredProviderClient(
            binding, plugin, "custom-provider",
            ProviderCapabilities(EndpointKind.CHAT_COMPLETIONS, false, false, false, false, false, false), broker,
        )
        val requestConfig = config()
        val result = client.complete(ProviderRequest(requestConfig, JSONArray(), JSONArray()), AgentRunController())

        assertEquals("host parsed", result.assistantMessage.getString("content"))
        assertEquals(1, plugin.prepareCalls)
        assertEquals(PluginHost.PluginState.ENABLED, host.status().single().state)
        assertEquals(0, host.status().single().crashCount)
    }

    @Test
    fun `adapter preparation failure uses host request builder through the same broker`() {
        val adapter = object : BrokeredProviderAdapter {
            override val capabilities = ProviderAdapterCapabilities()
            override fun prepare(input: BrokeredProviderInput, cancellation: ProviderAdapterCancellation): BrokeredProviderRequest =
                error("adapter preparation failed")
        }
        val host = hostWithAdapter(adapter, maxCrashes = 2)
        var requestBody = ""
        val broker = io.github.mangi.eta.agent.model.provider.ProviderHttpsBroker(
            resolver = object : okhttp3.Dns {
                override fun lookup(hostname: String) = listOf(InetAddress.getByAddress(byteArrayOf(8, 8, 8, 8)))
            },
            newClientBuilder = {
                OkHttpClient.Builder().addInterceptor { chain ->
                    assertEquals("Bearer fixture-key", chain.request().header("Authorization"))
                    requestBody = chain.request().body!!.let { body ->
                        val buffer = okio.Buffer()
                        body.writeTo(buffer)
                        buffer.readUtf8()
                    }
                    Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body("""{"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"fallback response"}}]}"""
                            .toResponseBody("application/json".toMediaType()))
                        .build()
                }
            },
        )
        val source = host.activeExtensionsWithOwner(ExtensionPoints.PROVIDER_ADAPTERS).single()
        val binding = io.github.mangi.eta.agent.model.provider.ProviderBrokerBinding(
            host, source.first, host.activationGeneration(source.first)!!, source.second,
        )
        val client = io.github.mangi.eta.agent.model.provider.BrokeredProviderClient(
            binding, adapter, "custom-provider",
            ProviderCapabilities(EndpointKind.CHAT_COMPLETIONS, false, false, false, false, false, false), broker,
        )
        val requestConfig = config()

        val result = client.complete(
            ProviderRequest(requestConfig, JSONArray().put(JSONObject().put("role", "user").put("content", "hello")), JSONArray()),
            AgentRunController(),
        )

        assertEquals("fallback response", result.assistantMessage.getString("content"))
        assertTrue(requestBody.contains("\"content\":\"hello\""))
        assertEquals(1, host.status().single().crashCount)
    }

    private fun fallbackProvider(onComplete: () -> Unit = {}): AgentProviderClient = object : AgentProviderClient {
        override val id = "built-in-fallback-fixture"
        override val capabilities = ProviderCapabilities(
            endpoint = EndpointKind.CHAT_COMPLETIONS,
            streamingText = false,
            streamingToolCalls = false,
            imageInput = false,
            toolResultImages = false,
            strictTools = false,
            parallelToolCalls = false,
        )

        override fun complete(
            request: ProviderRequest,
            runController: AgentRunController,
            onEvent: (ProviderEvent) -> Unit,
        ): ProviderResponse {
            onComplete()
            runController.throwIfCancelled()
            return ProviderResponse(JSONObject().put("role", "assistant").put("content", "built-in fallback"))
        }
    }

    private fun hostWithAdapter(adapter: ProviderAdapter, maxCrashes: Int = 1): PluginHost = PluginHost(
        MemoryPluginStateStore(),
        PluginCapability.all,
    ).also { host ->
        host.register(
            PluginManifest(
                id = "demo.provider",
                name = "Demo provider",
                version = "1.0.0",
                runtime = PluginRuntime.BUILTIN,
                defaultEnabled = true,
                capabilities = setOf(PluginCapability.MODEL, PluginCapability.NETWORK),
                maxCrashes = maxCrashes,
            ),
            object : EtaPlugin {
                override fun enable(context: PluginContext) {
                    context.contribute(
                        ExtensionPoints.PROVIDER_ADAPTERS,
                        ProviderAdapterContribution("https://provider.example/v1", adapter),
                    )
                }
            },
        )
        host.startAll()
    }

    private fun config(baseUrl: String = "https://provider.example/v1") = AgentModelClient.ModelConfig(
        providerId = "custom-provider",
        providerName = "Custom provider",
        providerType = ProviderTypes.OPENAI_COMPATIBLE,
        providerSourceType = io.github.mangi.eta.data.model.ProviderSourceTypes.CUSTOM,
        baseUrl = baseUrl,
        apiKey = "fixture-key",
        model = "fixture-model",
        systemPrompt = "fixture",
    )

    private class FixtureBrokeredProvider : BrokeredProviderAdapter {
        var prepareCalls = 0
        override val capabilities = ProviderAdapterCapabilities()

        override fun prepare(
            input: BrokeredProviderInput,
            cancellation: ProviderAdapterCancellation,
        ): BrokeredProviderRequest {
            prepareCalls++
            cancellation.throwIfCancelled()
            return BrokeredProviderRequest(
                listOf("chat", "completions"),
                JSONObject().put("model", input.model).put("messages", JSONArray(input.messagesJson)),
            )
        }
    }

    private class FixtureProvider : ProviderAdapter {
        var called = false
        lateinit var lastRequest: ProviderAdapterRequest
        override val capabilities = ProviderAdapterCapabilities(
            imageInput = true,
            strictTools = true,
        )

        override fun complete(request: ProviderAdapterRequest, cancellation: ProviderAdapterCancellation): String {
            called = true
            lastRequest = request
            cancellation.throwIfCancelled()
            return JSONObject().put("role", "assistant").put("content", "plugin result").toString()
        }
    }
}
