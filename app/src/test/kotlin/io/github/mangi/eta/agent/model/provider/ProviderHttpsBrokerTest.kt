package io.github.mangi.eta.agent.model.provider

import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.data.model.ProviderAuthModes
import io.github.mangi.eta.data.model.ProviderSourceTypes
import io.github.mangi.eta.data.model.ProviderTypes
import io.github.mangi.eta.plugin.EtaPlugin
import io.github.mangi.eta.plugin.ExtensionPoints
import io.github.mangi.eta.plugin.MemoryPluginStateStore
import io.github.mangi.eta.plugin.PluginCapability
import io.github.mangi.eta.plugin.PluginContext
import io.github.mangi.eta.plugin.PluginHost
import io.github.mangi.eta.plugin.PluginManifest
import io.github.mangi.eta.plugin.PluginRuntime
import io.github.mangi.eta.plugin.ProviderAdapter
import io.github.mangi.eta.plugin.ProviderAdapterContribution
import java.net.InetAddress
import java.net.Proxy
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.MediaType.Companion.toMediaType
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = android.app.Application::class)
class ProviderHttpsBrokerTest {
    @Test
    fun rejectsHttpIpLiteralAndLocalDomainBeforeUsingApiKey() {
        val broker = ProviderHttpsBroker()
        val binding = binding("https://api.example.net/v1")
        listOf(
            "http://api.example.net/v1",
            "https://127.0.0.1/v1",
            "https://[::1]/v1",
            "https://metadata.google.internal/v1",
            "https://api.example.net/v1/../admin",
        ).forEach { url ->
            val failure = runCatching { broker.validateConfig(binding, config(url)) }.exceptionOrNull()
            assertEquals(url, "PROVIDER_BROKER_TARGET_DENIED", (failure as AgentModelFailure).code)
        }
    }

    @Test
    fun rejectsHttpsBaseUrlNotExactlyBoundBeforeResolvingOrSendingCredentials() {
        val dnsCalls = AtomicInteger()
        val broker = ProviderHttpsBroker(
            resolver = object : okhttp3.Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    dnsCalls.incrementAndGet()
                    error("an unbound target must be rejected before DNS")
                }
            },
            newClientBuilder = { error("an unbound target must be rejected before HTTP") },
        )
        val binding = binding("https://api.example.net/v1")

        listOf("https://other.example/v1", "https://api.example.net/other").forEach { url ->
            val failure = runCatching {
                broker.execute(binding, config(url), input(), AgentRunController())
            }.exceptionOrNull()
            assertEquals(url, "PROVIDER_BROKER_TARGET_DENIED", (failure as AgentModelFailure).code)
        }
        assertEquals(0, dnsCalls.get())
    }

    @Test
    fun rejectsCustomCredentialBearingRequestOverrides() {
        val broker = ProviderHttpsBroker()
        val binding = binding("https://api.example.net/v1")
        val failure = runCatching {
            broker.validateConfig(binding, config("https://api.example.net/v1").copy(extraBodyJson = "{\"url\":\"https://127.0.0.1\"}"))
        }.exceptionOrNull()
        assertEquals("PROVIDER_BROKER_CONFIG_UNSUPPORTED", (failure as AgentModelFailure).code)
    }

    @Test
    fun resolvesAllAddressesAndRejectsMixedPublicAndPrivateAnswers() {
        val calls = AtomicInteger()
        val broker = ProviderHttpsBroker(
            resolver = object : okhttp3.Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    assertEquals("api.example.net", hostname)
                    calls.incrementAndGet()
                    return listOf(address("8.8.8.8"), address("10.0.0.2"))
                }
            },
            newClientBuilder = { error("private resolution must stop before HTTP") },
        )
        val failure = runCatching {
            broker.execute(binding("https://api.example.net/v1"), config("https://api.example.net/v1"), input(), AgentRunController())
        }.exceptionOrNull()
        assertEquals("PROVIDER_BROKER_ADDRESS_DENIED", (failure as AgentModelFailure).code)
        assertEquals(1, calls.get())
    }

    @Test
    fun pinsResolutionAndNeverFollowsRedirectsOrUsesSystemProxy() {
        val dnsCalls = AtomicInteger()
        val requests = AtomicInteger()
        val public = address("8.8.8.8")
        val broker = ProviderHttpsBroker(
            resolver = object : okhttp3.Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    assertEquals("api.example.net", hostname)
                    dnsCalls.incrementAndGet()
                    return listOf(public)
                }
            },
            newClientBuilder = {
                OkHttpClient.Builder()
                    .proxy(Proxy(Proxy.Type.HTTP, java.net.InetSocketAddress(address("127.0.0.1"), 8080)))
                    .followRedirects(true)
                    .followSslRedirects(true)
                    .retryOnConnectionFailure(true)
                    .addInterceptor { chain ->
                        requests.incrementAndGet()
                        assertEquals("api.example.net", chain.request().url.host)
                        response(chain.request(), 302, "", "https://other.example/elsewhere")
                    }
            },
            onClientBuilt = { client ->
                assertEquals(Proxy.NO_PROXY, client.proxy)
                assertFalse(client.followRedirects)
                assertFalse(client.followSslRedirects)
                assertFalse(client.retryOnConnectionFailure)
                assertEquals(listOf(public), client.dns.lookup("api.example.net"))
                assertTrue(runCatching { client.dns.lookup("other.example") }.exceptionOrNull() is java.net.UnknownHostException)
            },
        )
        val failure = runCatching {
            broker.execute(binding("https://api.example.net/v1"), config("https://api.example.net/v1"), input(), AgentRunController())
        }.exceptionOrNull()
        assertEquals("PROVIDER_BROKER_REDIRECT_DENIED", (failure as AgentModelFailure).code)
        assertEquals(1, dnsCalls.get())
        assertEquals(1, requests.get())
    }

    @Test
    fun projectsOnlyHostValidatedAssistantFields() {
        val message = executeResponse(
            """{"id":"ignored","choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"hello","debug":"discard this"}}]}""",
        ).assistantMessage

        assertEquals("hello", message.getString("content"))
        assertEquals("stop", message.getString("finish_reason"))
        assertFalse(message.has("debug"))
        assertFalse(message.has("id"))
    }

    @Test
    fun acceptsStandardToolCallResponseWithNullContent() {
        val message = executeResponse(
            """{"choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"call-1","type":"function","function":{"name":"lookup","arguments":"{}"}}]}}]}""",
        ).assistantMessage

        assertEquals("", message.getString("content"))
        assertEquals("tool_calls", message.getString("finish_reason"))
        assertEquals("lookup", message.getJSONArray("tool_calls").getJSONObject(0)
            .getJSONObject("function").getString("name"))
    }

    @Test
    fun rejectsCredentialEchoInTextHeadersAndNestedToolArgumentsWithoutDiagnostics() {
        val secret = "fixture-secret"
        val bodies = listOf(
            """{"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"Bearer $secret"}}]}""",
            """{"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"fixture\u002dsecret"}}]}""",
            """{"choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","tool_calls":[{"id":"call-1","type":"function","function":{"name":"fixture","arguments":"{\"fixture\\u002dsecret\":true}"}}]}}]}""",
        )
        bodies.forEach { body -> assertCredentialRejected(runCatching { executeResponse(body) }.exceptionOrNull()) }
        assertCredentialRejected(runCatching {
            executeResponse(bodies.first().replace("Bearer $secret", "safe"), "Bearer $secret")
        }.exceptionOrNull())
        val httpFailure = runCatching {
            executeResponse("""{"error":{"message":"$secret","code":"$secret"}}""", status = 400)
        }.exceptionOrNull() as AgentModelFailure
        assertEquals("HTTP_400", httpFailure.code)
        assertFalse(httpFailure.message.orEmpty().contains(secret))
        assertFalse(httpFailure.diagnostic.orEmpty().contains(secret))
        assertEquals(null, httpFailure.cause)
    }

    @Test
    fun rejectsOverDepthTopLevelAndEmbeddedJsonWithoutSensitiveFailureDetails() {
        val topLevelDeep = "[".repeat(129) + "0" + "]".repeat(129)
        val topLevelFailure = runCatching { executeResponse(topLevelDeep) }.exceptionOrNull() as AgentModelFailure
        assertEquals("PROVIDER_BROKER_RESPONSE_INVALID", topLevelFailure.code)
        assertEquals(null, topLevelFailure.cause)
        assertEquals(null, topLevelFailure.diagnostic)

        val embeddedDeepArguments = "[".repeat(129) + "0" + "]".repeat(129)
        val toolCompletion = JSONObject()
            .put("choices", JSONArray().put(JSONObject()
                .put("finish_reason", "tool_calls")
                .put("message", JSONObject()
                    .put("role", "assistant")
                    .put("tool_calls", JSONArray().put(JSONObject()
                        .put("id", "call-1")
                        .put("type", "function")
                        .put("function", JSONObject().put("name", "fixture").put("arguments", embeddedDeepArguments)))))))
            .toString()
        val embeddedFailure = runCatching { executeResponse(toolCompletion) }.exceptionOrNull() as AgentModelFailure
        assertEquals("PROVIDER_BROKER_CREDENTIAL_ECHO", embeddedFailure.code)
        assertEquals(null, embeddedFailure.cause)
        assertEquals(null, embeddedFailure.diagnostic)
        assertFalse(embeddedFailure.message.orEmpty().contains("fixture-secret"))
    }

    private fun assertCredentialRejected(error: Throwable?) {
        val failure = error as AgentModelFailure
        assertEquals("PROVIDER_BROKER_CREDENTIAL_ECHO", failure.code)
        assertFalse(failure.message.orEmpty().contains("fixture-secret"))
        assertEquals(null, failure.diagnostic)
        assertEquals(null, failure.cause)
    }

    private fun executeResponse(body: String, reflectedHeader: String? = null, status: Int = 200): ProviderResponse {
        val url = "https://api.example.net/v1"
        val broker = ProviderHttpsBroker(
            resolver = object : okhttp3.Dns { override fun lookup(hostname: String) = listOf(address("8.8.8.8")) },
            newClientBuilder = {
                OkHttpClient.Builder().addInterceptor { chain ->
                    assertEquals("Bearer fixture-secret", chain.request().header("Authorization"))
                    response(chain.request(), status, body).newBuilder().apply {
                        reflectedHeader?.let { header("X-Fixture-Echo", it) }
                    }.build()
                }
            },
        )
        return ProviderResponse(broker.execute(binding(url), config(url), input(), AgentRunController()).assistantMessage)
    }

    @Test
    fun revocationAfterRemoteBodyReadDiscardsLateResponse() {
        val host = grantedHost()
        val binding = binding(host)
        val url = "https://api.example.net/v1"
        val broker = ProviderHttpsBroker(
            resolver = object : okhttp3.Dns { override fun lookup(hostname: String) = listOf(address("8.8.8.8")) },
            newClientBuilder = {
                OkHttpClient.Builder().addInterceptor { chain ->
                    response(chain.request(), 200,
                        """{"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"late"}}]}""")
                }
            },
            onResponseBodyRead = { host.revokeCapabilities("demo.provider", setOf(PluginCapability.NETWORK)) },
        )
        val failure = runCatching {
            broker.execute(binding, config(url), input(), AgentRunController())
        }.exceptionOrNull()

        assertEquals("PROVIDER_BROKER_OWNER_REVOKED", (failure as AgentModelFailure).code)
    }

    private fun grantedHost(): PluginHost {
        val host = PluginHost(MemoryPluginStateStore(), PluginCapability.all, requireExplicitCapabilityGrants = true)
        val adapter = object : ProviderAdapter {
            override val capabilities = io.github.mangi.eta.plugin.ProviderAdapterCapabilities()
            override fun complete(request: io.github.mangi.eta.plugin.ProviderAdapterRequest, cancellation: io.github.mangi.eta.plugin.ProviderAdapterCancellation) = "{}"
        }
        host.register(
            PluginManifest(
                id = "demo.provider", name = "Demo", version = "1.0.0", runtime = PluginRuntime.BUILTIN,
                defaultEnabled = true, capabilities = setOf(PluginCapability.MODEL, PluginCapability.NETWORK), maxCrashes = 2,
            ),
            object : EtaPlugin {
                override fun enable(context: PluginContext) {
                    context.contribute(ExtensionPoints.PROVIDER_ADAPTERS, ProviderAdapterContribution("https://api.example.net/v1", adapter))
                }
            },
        )
        host.grantCapabilities("demo.provider", setOf(PluginCapability.MODEL, PluginCapability.NETWORK))
        host.startAll()
        return host
    }

    @Test
    fun refusesResponseLargerThanConfiguredLimitAndDoesNotExposeBody() {
        val broker = ProviderHttpsBroker(
            resolver = object : okhttp3.Dns { override fun lookup(hostname: String) = listOf(address("8.8.8.8")) },
            newClientBuilder = {
                OkHttpClient.Builder().addInterceptor { chain -> response(chain.request(), 200, "123456") }
            },
            maxResponseBytes = 5,
        )
        val failure = runCatching {
            broker.execute(binding("https://api.example.net/v1"), config("https://api.example.net/v1"), input(), AgentRunController())
        }.exceptionOrNull()
        assertEquals("PROVIDER_BROKER_RESPONSE_TOO_LARGE", (failure as AgentModelFailure).code)
        assertFalse(failure.message.orEmpty().contains("123456"))
    }

    @Test
    fun rejectsNonProtocolPathBeforeResolvingOrSendingCredentials() {
        val broker = ProviderHttpsBroker(
            resolver = object : okhttp3.Dns {
                override fun lookup(hostname: String): List<InetAddress> = error("path rejection must precede DNS")
            },
        )
        val failure = runCatching {
            broker.execute(
                binding("https://api.example.net/v1"),
                config("https://api.example.net/v1"),
                BrokeredProviderRequest(listOf("admin"), JSONObject()),
                AgentRunController(),
            )
        }.exceptionOrNull()
        assertEquals("PROVIDER_BROKER_PATH_DENIED", (failure as AgentModelFailure).code)
    }

    @Test
    fun acceptsPublicIpv6AndRejectsSpecialIpv6Ranges() {
        assertTrue(ProviderHttpsBroker.isPublicAddress(ipv6("2606:4700:4700::1111")))
        assertTrue(ProviderHttpsBroker.isPublicAddress(ipv6("2001:4860:4860::8888")))
        assertFalse(ProviderHttpsBroker.isPublicAddress(mappedIpv4Address("8.8.8.8")))
        listOf(
            "::", "::1", "fc00::1", "fe80::1", "ff02::1",
            "2001::1", "2001:2::1", "2001:db8::1", "2002:0808:0808::1", "3fff::1",
        ).forEach { value -> assertFalse(value, ProviderHttpsBroker.isPublicAddress(ipv6(value))) }
    }

    @Test
    fun acceptsPublicIpv4AndRejectsSpecialIpv4Ranges() {
        assertTrue(ProviderHttpsBroker.isPublicAddress(address("8.8.8.8")))
        listOf(
            "0.1.2.3", "10.0.0.1", "100.64.0.1", "127.0.0.1", "169.254.1.1", "172.16.0.1",
            "192.0.2.1", "192.168.0.1", "198.18.0.1", "198.51.100.1", "203.0.113.1", "224.0.0.1",
        ).forEach { value -> assertFalse(value, ProviderHttpsBroker.isPublicAddress(address(value))) }
    }

    @Test
    fun requiresCurrentOwnerGenerationAndBothGrants() {
        val host = PluginHost(MemoryPluginStateStore(), PluginCapability.all, requireExplicitCapabilityGrants = true)
        val adapter = object : ProviderAdapter {
            override val capabilities = io.github.mangi.eta.plugin.ProviderAdapterCapabilities()
            override fun complete(request: io.github.mangi.eta.plugin.ProviderAdapterRequest, cancellation: io.github.mangi.eta.plugin.ProviderAdapterCancellation) = "{}"
        }
        host.register(
            PluginManifest(
                id = "demo.provider",
                name = "Demo",
                version = "1.0.0",
                runtime = PluginRuntime.BUILTIN,
                defaultEnabled = true,
                capabilities = setOf(PluginCapability.MODEL, PluginCapability.NETWORK),
                maxCrashes = 2,
            ),
            object : EtaPlugin {
                override fun enable(context: PluginContext) {
                    context.contribute(ExtensionPoints.PROVIDER_ADAPTERS, ProviderAdapterContribution("https://api.example.net/v1", adapter))
                }
            },
        )
        host.grantCapabilities("demo.provider", setOf(PluginCapability.MODEL, PluginCapability.NETWORK))
        host.startAll()
        val binding = binding(host)
        assertTrue(binding.isCurrent())
        host.revokeCapabilities("demo.provider", setOf(PluginCapability.NETWORK))
        assertFalse(binding.isCurrent())
        val failure = runCatching {
            ProviderHttpsBroker().execute(binding, config("https://api.example.net/v1"), input(), AgentRunController())
        }.exceptionOrNull()
        assertEquals("PROVIDER_BROKER_OWNER_REVOKED", (failure as AgentModelFailure).code)
    }

    private fun binding(url: String): ProviderBrokerBinding {
        val host = PluginHost(MemoryPluginStateStore(), PluginCapability.all)
        val adapter = object : ProviderAdapter {
            override val capabilities = io.github.mangi.eta.plugin.ProviderAdapterCapabilities()
            override fun complete(request: io.github.mangi.eta.plugin.ProviderAdapterRequest, cancellation: io.github.mangi.eta.plugin.ProviderAdapterCancellation) = "{}"
        }
        host.register(
            PluginManifest(
                id = "demo.provider",
                name = "Demo",
                version = "1.0.0",
                runtime = PluginRuntime.BUILTIN,
                defaultEnabled = true,
                capabilities = setOf(PluginCapability.MODEL, PluginCapability.NETWORK),
                maxCrashes = 2,
            ),
            object : EtaPlugin {
                override fun enable(context: PluginContext) {
                    context.contribute(ExtensionPoints.PROVIDER_ADAPTERS, ProviderAdapterContribution(url, adapter))
                }
            },
        )
        host.startAll()
        return binding(host)
    }

    private fun binding(host: PluginHost): ProviderBrokerBinding {
        val (owner, contribution) = host.activeExtensionsWithOwner(ExtensionPoints.PROVIDER_ADAPTERS).single()
        return ProviderBrokerBinding(host, owner, host.activationGeneration(owner)!!, contribution)
    }

    private fun input() = BrokeredProviderRequest(listOf("chat", "completions"), JSONObject().put("model", "fixture"))

    private fun config(url: String) = AgentModelClient.ModelConfig(
        providerId = "fixture",
        providerName = "Fixture",
        providerType = ProviderTypes.OPENAI_COMPATIBLE,
        providerSourceType = ProviderSourceTypes.CUSTOM,
        baseUrl = url,
        apiKey = "fixture-secret",
        model = "fixture-model",
        systemPrompt = "",
        authMode = ProviderAuthModes.API_KEY,
    )

    private fun address(value: String) = InetAddress.getByAddress(value.split('.').map { it.toInt().toByte() }.toByteArray())

    private fun ipv6(value: String): InetAddress = InetAddress.getByName(value)

    private fun mappedIpv4Address(value: String): InetAddress {
        val ipv4 = address(value).address
        return java.net.Inet6Address.getByAddress(null, byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, -1, -1) + ipv4, -1)
    }

    private fun response(
        request: okhttp3.Request,
        code: Int,
        body: String,
        location: String? = null,
    ) = Response.Builder()
        .request(request)
        .protocol(Protocol.HTTP_1_1)
        .code(code)
        .message("fixture")
        .apply { if (location != null) header("Location", location) }
        .body(body.toResponseBody("application/json".toMediaType()))
        .build()
}
