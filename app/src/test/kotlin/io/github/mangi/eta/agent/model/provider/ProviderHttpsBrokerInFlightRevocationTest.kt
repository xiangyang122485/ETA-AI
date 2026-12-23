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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.MediaType.Companion.toMediaType
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = android.app.Application::class)
class ProviderHttpsBrokerInFlightRevocationTest {
    @Test
    fun revokeDuringInFlightRequestCancelsOwnerResourceAndRejectsLateResponse() {
        verifyInvalidation { host ->
            host.revokeCapabilities(OWNER_ID, setOf(PluginCapability.NETWORK))
        }
    }

    @Test
    fun disableDuringInFlightRequestCancelsOwnerResourceAndRejectsLateResponse() {
        verifyInvalidation { host -> host.disable(OWNER_ID) }
    }

    @Test
    fun generationChangeDuringInFlightRequestCancelsOwnerResourceAndRejectsLateResponse() {
        verifyInvalidation { host ->
            host.disable(OWNER_ID)
            host.enable(OWNER_ID, manual = true)
        }
    }

    private fun verifyInvalidation(invalidate: (PluginHost) -> Unit) {
        val host = newHost()
        val binding = activeBinding(host)
        val enteredInterceptor = CountDownLatch(1)
        val releaseInterceptor = CountDownLatch(1)
        val clientRef = AtomicReference<OkHttpClient>()
        val callCancelled = CountDownLatch(1)
        val result = AtomicReference<BrokeredProviderCompletion>()
        val failure = AtomicReference<Throwable>()
        val broker = ProviderHttpsBroker(
            resolver = object : okhttp3.Dns {
                override fun lookup(hostname: String) = listOf(address("8.8.8.8"))
            },
            newClientBuilder = {
                OkHttpClient.Builder()
                    .eventListener(object : EventListener() {
                        override fun canceled(call: okhttp3.Call) {
                            callCancelled.countDown()
                        }
                    })
                    .addInterceptor { chain ->
                        enteredInterceptor.countDown()
                        check(releaseInterceptor.await(5, TimeUnit.SECONDS))
                        response(chain.request(), LATE_RESPONSE)
                    }
            },
            onClientBuilt = clientRef::set,
        )
        val worker = Thread {
            try {
                result.set(broker.execute(binding, config(), input(), AgentRunController()))
            } catch (caught: Throwable) {
                failure.set(caught)
            }
        }
        worker.start()

        assertTrue("request did not enter the injected client", enteredInterceptor.await(5, TimeUnit.SECONDS))
        invalidate(host)
        releaseInterceptor.countDown()
        worker.join(TimeUnit.SECONDS.toMillis(5))

        assertFalse("broker request did not finish", worker.isAlive)
        assertEquals(null, result.get())
        assertEquals("PROVIDER_BROKER_OWNER_REVOKED", (failure.get() as AgentModelFailure).code)
        assertTrue("owner cancellation did not cancel the in-flight call", callCancelled.await(1, TimeUnit.SECONDS))
        assertEquals(0, clientRef.get().connectionPool.connectionCount())
    }

    private fun newHost(): PluginHost {
        val host = PluginHost(MemoryPluginStateStore(), PluginCapability.all, requireExplicitCapabilityGrants = true)
        val adapter = object : ProviderAdapter {
            override val capabilities = io.github.mangi.eta.plugin.ProviderAdapterCapabilities()
            override fun complete(
                request: io.github.mangi.eta.plugin.ProviderAdapterRequest,
                cancellation: io.github.mangi.eta.plugin.ProviderAdapterCancellation,
            ) = "{}"
        }
        host.register(
            PluginManifest(
                id = OWNER_ID,
                name = "Fixture Provider",
                version = "1.0.0",
                runtime = PluginRuntime.BUILTIN,
                defaultEnabled = true,
                capabilities = setOf(PluginCapability.MODEL, PluginCapability.NETWORK),
                maxCrashes = 2,
            ),
            object : EtaPlugin {
                override fun enable(context: PluginContext) {
                    context.contribute(
                        ExtensionPoints.PROVIDER_ADAPTERS,
                        ProviderAdapterContribution(BASE_URL, adapter),
                    )
                }
            },
        )
        host.grantCapabilities(OWNER_ID, setOf(PluginCapability.MODEL, PluginCapability.NETWORK))
        host.startAll()
        return host
    }

    private fun activeBinding(host: PluginHost): ProviderBrokerBinding {
        val (owner, contribution) = host.activeExtensionsWithOwner(ExtensionPoints.PROVIDER_ADAPTERS).single()
        return ProviderBrokerBinding(host, owner, host.activationGeneration(owner)!!, contribution)
    }

    private fun input() = BrokeredProviderRequest(
        listOf("chat", "completions"),
        JSONObject().put("model", "fixture"),
    )

    private fun config() = AgentModelClient.ModelConfig(
        providerId = "fixture",
        providerName = "Fixture",
        providerType = ProviderTypes.OPENAI_COMPATIBLE,
        providerSourceType = ProviderSourceTypes.CUSTOM,
        baseUrl = BASE_URL,
        apiKey = "fixture-secret",
        model = "fixture-model",
        systemPrompt = "",
        authMode = ProviderAuthModes.API_KEY,
    )

    private fun address(value: String) = InetAddress.getByAddress(
        value.split('.').map { it.toInt().toByte() }.toByteArray(),
    )

    private fun response(request: okhttp3.Request, body: String) = Response.Builder()
        .request(request)
        .protocol(Protocol.HTTP_1_1)
        .code(200)
        .message("fixture")
        .body(body.toResponseBody("application/json".toMediaType()))
        .build()

    private companion object {
        const val OWNER_ID = "demo.provider"
        const val BASE_URL = "https://api.example.net/v1"
        const val LATE_RESPONSE = """{"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"late"}}]}"""
    }
}
