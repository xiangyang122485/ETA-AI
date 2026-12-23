package io.github.mangi.eta.agent.browser

import android.app.Application
import android.content.Context
import io.github.mangi.eta.plugin.BrowserSessionProviderContribution
import io.github.mangi.eta.plugin.EtaPlugin
import io.github.mangi.eta.plugin.MemoryPluginStateStore
import io.github.mangi.eta.plugin.PluginCapability
import io.github.mangi.eta.plugin.PluginContext
import io.github.mangi.eta.plugin.PluginHost
import io.github.mangi.eta.plugin.PluginManifest
import io.github.mangi.eta.plugin.PluginRuntime
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class BrowserSessionRegistrationPlanTest {
    @Test
    fun registrationPlanBindsConsumerLeaseToOwnerInstanceGenerationAndRun() {
        val providerCloseCount = AtomicInteger()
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
            ),
            object : EtaPlugin {
                override fun enable(context: PluginContext) {
                    context.contribute(
                        io.github.mangi.eta.plugin.ExtensionPoints.BROWSER_SESSION_PROVIDERS,
                        BrowserSessionProviderContribution(PROVIDER_INSTANCE) { hostSession ->
                            object : BrowserProviderSession {
                                override val sessionKey = hostSession.sessionKey

                                override fun execute(
                                    context: Context,
                                    args: JSONObject,
                                    runId: String,
                                    toolCallId: String,
                                    checkCancellation: () -> Unit,
                                ) = hostSession.execute(context, args, runId, toolCallId, checkCancellation)

                                override fun executeDevtools(
                                    context: Context,
                                    args: JSONObject,
                                    runId: String,
                                    toolCallId: String,
                                    checkCancellation: () -> Unit,
                                ) = hostSession.executeDevtools(context, args, runId, toolCallId, checkCancellation)

                                override fun interruptAgentAction(runId: String?) = hostSession.interruptAgentAction(runId)

                                override fun close() {
                                    providerCloseCount.incrementAndGet()
                                }
                            }
                        },
                    )
                }
            },
        )
        host.grantCapabilities(OWNER, setOf(PluginCapability.AGENT_TOOLS))
        host.startAll()
        host.enable(OWNER, manual = true)

        val hostSession = RecordingBrowserSession()
        val lease = BrowserSessionAccess.acquire(hostSession, RUN_ID, host)
        try {
            val plan = requireNotNull(lease.registrationPlan)
            assertEquals(PluginCapability.AGENT_TOOLS, plan.capability)
            assertEquals(OWNER, plan.ownerId)
            assertEquals(PROVIDER_INSTANCE, plan.instanceId)
            assertEquals(host.activationGeneration(OWNER), plan.generation)
            assertEquals(RUN_ID, plan.runId)
            assertEquals(hostSession.sessionKey, plan.sessionKey)

            val result = lease.execute(
                RuntimeEnvironment.getApplication(),
                JSONObject().put("action", "get_page_info"),
                RUN_ID,
                "tool-1",
            )
            assertEquals("host result", result.content)
            assertEquals(1, hostSession.calls)

            host.revokeCapabilities(OWNER, setOf(PluginCapability.AGENT_TOOLS))
            assertTrue(runCatching {
                lease.execute(
                    RuntimeEnvironment.getApplication(),
                    JSONObject().put("action", "get_page_info"),
                    RUN_ID,
                    "tool-2",
                )
            }.exceptionOrNull() is io.github.mangi.eta.agent.runtime.AgentRunCancelledException)
            assertEquals(1, providerCloseCount.get())
            assertEquals(1, hostSession.calls)
        } finally {
            lease.close()
            host.stopAll()
        }
    }

    private class RecordingBrowserSession : BrowserToolSession {
        override val sessionKey = "browser:registration-plan"
        var calls = 0

        override fun execute(
            context: Context,
            args: JSONObject,
            runId: String,
            toolCallId: String,
            checkCancellation: () -> Unit,
        ): BrowserToolResult {
            checkCancellation()
            calls++
            return BrowserToolResult("host result")
        }

        override fun executeDevtools(
            context: Context,
            args: JSONObject,
            runId: String,
            toolCallId: String,
            checkCancellation: () -> Unit,
        ): BrowserToolResult = error("unexpected devtools call")

        override fun interruptAgentAction(runId: String?) = Unit
    }

    private companion object {
        const val OWNER = "browser.registration.owner"
        const val PROVIDER_INSTANCE = "browser.registration.instance"
        const val RUN_ID = "browser-registration-run"
    }
}
