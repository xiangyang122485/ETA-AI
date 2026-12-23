package io.github.mangi.eta.agent.browser

import android.app.Application
import android.content.Context
import io.github.mangi.eta.agent.runtime.AgentRunCancelledException
import io.github.mangi.eta.plugin.BrowserSessionProviderContribution
import io.github.mangi.eta.plugin.EtaPlugin
import io.github.mangi.eta.plugin.ExtensionPoints
import io.github.mangi.eta.plugin.MemoryPluginStateStore
import io.github.mangi.eta.plugin.PluginCapability
import io.github.mangi.eta.plugin.PluginContext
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class BrowserSessionProviderRaceTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Test
    fun invalidationDuringFailedProviderCallClosesSessionAndRejectsHostFallbackAndLateResult() {
        val invalidations: List<Pair<String, (PluginHost) -> Unit>> = listOf(
            "revoke" to { host ->
                host.revokeCapabilities(OWNER, setOf(PluginCapability.AGENT_TOOLS))
            },
            "disable" to { host -> host.disable(OWNER) },
            "safe-mode" to { host -> host.setSafeMode(true) },
            "generation-change" to { host ->
                host.disable(OWNER)
                host.enable(OWNER, manual = true)
            },
        )

        invalidations.forEach { (name, invalidate) ->
            val providerEntered = CountDownLatch(1)
            val releaseProvider = CountDownLatch(1)
            val providerCloseCount = AtomicInteger()
            val hostCallCount = AtomicInteger()
            val provider = BrowserSessionProvider { hostSession ->
                object : BrowserProviderSession {
                    override val sessionKey = hostSession.sessionKey

                    override fun execute(
                        context: Context,
                        args: JSONObject,
                        runId: String,
                        toolCallId: String,
                        checkCancellation: () -> Unit,
                    ): BrowserToolResult {
                        providerEntered.countDown()
                        check(releaseProvider.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
                        throw IllegalStateException("provider failed after $name")
                    }

                    override fun executeDevtools(
                        context: Context,
                        args: JSONObject,
                        runId: String,
                        toolCallId: String,
                        checkCancellation: () -> Unit,
                    ): BrowserToolResult = error("unexpected devtools invocation")

                    override fun interruptAgentAction(runId: String?) = Unit
                    override fun close() {
                        providerCloseCount.incrementAndGet()
                    }
                }
            }
            val host = createHost(provider)
            val hostSession = object : BrowserToolSession {
                override val sessionKey = "browser:provider-race"

                override fun execute(
                    context: Context,
                    args: JSONObject,
                    runId: String,
                    toolCallId: String,
                    checkCancellation: () -> Unit,
                ): BrowserToolResult {
                    hostCallCount.incrementAndGet()
                    return BrowserToolResult("host result")
                }

                override fun executeDevtools(
                    context: Context,
                    args: JSONObject,
                    runId: String,
                    toolCallId: String,
                    checkCancellation: () -> Unit,
                ): BrowserToolResult = error("unexpected devtools fallback")

                override fun interruptAgentAction(runId: String?) = Unit
            }
            val lease = BrowserSessionAccess.acquire(hostSession, "run-$name", host)
            val result = AtomicReference<BrowserToolResult?>()
            val failure = AtomicReference<Throwable?>()
            val worker = Thread {
                try {
                    result.set(
                        lease.execute(
                            context,
                            JSONObject().put("action", "get_page_info"),
                            "run-$name",
                            "tool-$name",
                        ),
                    )
                } catch (thrown: Throwable) {
                    failure.set(thrown)
                }
            }
            worker.start()
            try {
                assertTrue("provider call did not start: $name", providerEntered.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
                invalidate(host)
                assertEquals("provider session must close on $name", 1, providerCloseCount.get())
                releaseProvider.countDown()
                worker.join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS))

                assertFalse("provider call did not finish: $name", worker.isAlive)
                assertNull("late provider result must not escape: $name", result.get())
                assertTrue("invalidated call must cancel: $name", failure.get() is AgentRunCancelledException)
                assertEquals("invalidated call must not fall back: $name", 0, hostCallCount.get())
                assertEquals("provider session closes exactly once: $name", 1, providerCloseCount.get())
            } finally {
                releaseProvider.countDown()
                lease.close()
                worker.join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS))
            }
        }
    }

    @Test
    fun providerFailureFallsBackWhileCrashThresholdRemainsUnreached() {
        val providerCalls = AtomicInteger()
        val hostCalls = AtomicInteger()
        val providerCloseCount = AtomicInteger()
        val provider = BrowserSessionProvider { hostSession ->
            object : BrowserProviderSession {
                override val sessionKey = hostSession.sessionKey
                override fun execute(
                    context: Context,
                    args: JSONObject,
                    runId: String,
                    toolCallId: String,
                    checkCancellation: () -> Unit,
                ): BrowserToolResult {
                    providerCalls.incrementAndGet()
                    error("provider read failed")
                }
                override fun executeDevtools(
                    context: Context,
                    args: JSONObject,
                    runId: String,
                    toolCallId: String,
                    checkCancellation: () -> Unit,
                ) = error("unexpected devtools invocation")
                override fun interruptAgentAction(runId: String?) = Unit
                override fun close() { providerCloseCount.incrementAndGet() }
            }
        }
        val host = createHost(provider, maxCrashes = 2)
        val hostSession = object : BrowserToolSession {
            override val sessionKey = "browser:provider-fallback"
            override fun execute(
                context: Context,
                args: JSONObject,
                runId: String,
                toolCallId: String,
                checkCancellation: () -> Unit,
            ): BrowserToolResult {
                checkCancellation()
                hostCalls.incrementAndGet()
                return BrowserToolResult("host fallback")
            }
            override fun executeDevtools(
                context: Context,
                args: JSONObject,
                runId: String,
                toolCallId: String,
                checkCancellation: () -> Unit,
            ) = error("unexpected devtools fallback")
            override fun interruptAgentAction(runId: String?) = Unit
        }
        val lease = BrowserSessionAccess.acquire(hostSession, "run-provider-fallback", host)
        try {
            val result = lease.execute(
                context,
                JSONObject().put("action", "get_page_info"),
                "run-provider-fallback",
                "read",
            )
            assertEquals("host fallback", result.content)
            assertEquals(1, providerCalls.get())
            assertEquals(1, hostCalls.get())
            assertEquals(1, providerCloseCount.get())
            assertEquals(1, host.status().single().crashCount)
            assertTrue(host.activationGeneration(OWNER) != null)
        } finally {
            lease.close()
        }
    }

    private fun createHost(provider: BrowserSessionProvider, maxCrashes: Int = 1): PluginHost {
        val host = PluginHost(
            MemoryPluginStateStore(),
            setOf(PluginCapability.AGENT_TOOLS),
            requireExplicitCapabilityGrants = true,
        )
        host.register(
            PluginManifest(
                id = OWNER,
                name = "Browser provider",
                version = "1.0.0",
                runtime = PluginRuntime.BUILTIN,
                defaultEnabled = true,
                capabilities = setOf(PluginCapability.AGENT_TOOLS),
                maxCrashes = maxCrashes,
            ),
            object : EtaPlugin {
                override fun enable(context: PluginContext) {
                    context.contribute(
                        ExtensionPoints.BROWSER_SESSION_PROVIDERS,
                        BrowserSessionProviderContribution("browser.race-fixture", provider),
                    )
                }
            },
        )
        host.grantCapabilities(OWNER, setOf(PluginCapability.AGENT_TOOLS))
        host.startAll()
        return host
    }

    private companion object {
        const val OWNER = "browser.provider.race"
        const val TIMEOUT_SECONDS = 5L
    }
}
