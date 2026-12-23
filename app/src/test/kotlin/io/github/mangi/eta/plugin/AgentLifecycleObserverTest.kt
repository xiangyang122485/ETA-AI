package io.github.mangi.eta.plugin

import io.github.mangi.eta.agent.runtime.ipc.AgentEvent
import io.github.mangi.eta.agent.runtime.toPluginLifecycleEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentLifecycleObserverTest {
    @Test
    fun `observer receives only accepted lifecycle metadata and one crash does not block others`() {
        val host = PluginHost(MemoryPluginStateStore(), PluginCapability.all)
        val received = mutableListOf<AgentLifecycleEvent>()
        host.register(manifest("demo.observer1"), object : EtaPlugin {
            override fun enable(context: PluginContext) {
                context.contribute(
                    ExtensionPoints.AGENT_OBSERVERS,
                    AgentObserverContribution("observer.crash") { error("observer failed") },
                )
            }
        })
        host.register(manifest("demo.observer2"), object : EtaPlugin {
            override fun enable(context: PluginContext) {
                context.contribute(
                    ExtensionPoints.AGENT_OBSERVERS,
                    AgentObserverContribution("observer.capture") { event -> received.add(event) },
                )
            }
        })
        host.startAll()
        val internal = AgentEvent.ToolStarted(
            round = 3,
            toolCallId = "call-secret-id",
            name = "read_file",
            argsPreview = "secret-arguments",
            command = "secret-command",
        )
        val safe = internal.toPluginLifecycleEvent("conversation-1", "run-1")!!

        host.dispatchAgentLifecycleEvent(safe)

        assertEquals(listOf(safe), received)
        assertEquals(PluginHost.PluginState.CRASHED, host.status().first().state)
        assertEquals(PluginHost.PluginState.ENABLED, host.status().last().state)
        assertFalse(safe.toString().contains("secret"))
        assertFalse(safe.toString().contains("call-secret-id"))
        assertEquals("read_file", safe.toolName)
        assertEquals(3, safe.round)
    }

    @Test
    fun `content events are not exposed to lifecycle observers`() {
        val delta = AgentEvent.AssistantBlockDelta(
            round = 1,
            kind = AgentEvent.AssistantBlockKind.TEXT,
            index = 0,
            deltaChars = 12,
            delta = "private text",
        )
        val failure = AgentEvent.RunFailed("private failure reason")

        assertNull(delta.toPluginLifecycleEvent("session", "run"))
        val safeFailure = failure.toPluginLifecycleEvent("session", "run")!!
        assertEquals(AgentLifecycleEventType.RUN_FAILED, safeFailure.type)
        assertFalse(safeFailure.toString().contains("private"))
    }

    @Test
    fun `observer contribution requires its capability declaration`() {
        val host = PluginHost(MemoryPluginStateStore(), PluginCapability.all)
        host.register(
            manifest("demo.observer").copy(capabilities = emptySet()),
            object : EtaPlugin {
                override fun enable(context: PluginContext) {
                    context.contribute(
                        ExtensionPoints.AGENT_OBSERVERS,
                        AgentObserverContribution("observer.capture") {},
                    )
                }
            },
        )

        val report = host.startAll()

        assertEquals("CAPABILITY_NOT_DECLARED", report.failed["demo.observer"])
    }

    @Test
    fun `observer dispatch is revoked by disable safe mode crash and capability revocation`() {
        fun fixture(id: String, observer: AgentObserverContribution): PluginHost {
            val host = PluginHost(MemoryPluginStateStore(), PluginCapability.all)
            host.register(manifest(id), object : EtaPlugin {
                override fun enable(context: PluginContext) {
                    context.contribute(ExtensionPoints.AGENT_OBSERVERS, observer)
                }
            })
            host.startAll()
            return host
        }
        val event = AgentLifecycleEvent("session", "run", AgentLifecycleEventType.RUN_STARTED)

        val disabledCalls = mutableListOf<String>()
        val disabled = fixture("demo.observer.disable", AgentObserverContribution("observer.disable") { disabledCalls += "called" })
        disabled.dispatchAgentLifecycleEvent(event)
        disabled.disable("demo.observer.disable")
        disabled.dispatchAgentLifecycleEvent(event)
        assertEquals(listOf("called"), disabledCalls)

        val safeModeCalls = mutableListOf<String>()
        val safeMode = fixture("demo.observer.safe", AgentObserverContribution("observer.safe") { safeModeCalls += "called" })
        safeMode.dispatchAgentLifecycleEvent(event)
        safeMode.setSafeMode(true)
        safeMode.dispatchAgentLifecycleEvent(event)
        assertEquals(listOf("called"), safeModeCalls)

        val crashCalls = mutableListOf<String>()
        val crashed = fixture("demo.observer.crash", AgentObserverContribution("observer.crash.once") {
            crashCalls += "called"
            error("observer failure")
        })
        crashed.dispatchAgentLifecycleEvent(event)
        crashed.dispatchAgentLifecycleEvent(event)
        assertEquals(listOf("called"), crashCalls)
        assertEquals(PluginHost.PluginState.CRASHED, crashed.status().single().state)

        val store = MemoryPluginStateStore()
        val explicit = PluginHost(store, PluginCapability.all, requireExplicitCapabilityGrants = true)
        var grantedCalls = 0
        val id = "demo.observer.grant"
        explicit.register(manifest(id), object : EtaPlugin {
            override fun enable(context: PluginContext) {
                context.contribute(ExtensionPoints.AGENT_OBSERVERS, AgentObserverContribution("observer.grant") { grantedCalls++ })
            }
        })
        assertEquals("CAPABILITY_DENIED", explicit.startAll().failed[id])
        explicit.dispatchAgentLifecycleEvent(event)
        assertEquals(0, grantedCalls)
        explicit.grantCapabilities(id, setOf(PluginCapability.AGENT_OBSERVER))
        explicit.enable(id, manual = true)
        explicit.dispatchAgentLifecycleEvent(event)
        assertEquals(1, grantedCalls)
        explicit.revokeCapabilities(id, setOf(PluginCapability.AGENT_OBSERVER))
        explicit.dispatchAgentLifecycleEvent(event)
        assertEquals(1, grantedCalls)
    }

    @Test
    fun `observer failure revokes only its owner listener before plugin crash threshold`() {
        val host = PluginHost(MemoryPluginStateStore(), PluginCapability.all)
        val failedCalls = mutableListOf<String>()
        val healthyCalls = mutableListOf<String>()
        host.register(manifest("demo.observer.failed", maxCrashes = 2), object : EtaPlugin {
            override fun enable(context: PluginContext) {
                context.contribute(ExtensionPoints.AGENT_OBSERVERS, AgentObserverContribution("observer.failed") {
                    failedCalls += "called"
                    error("observer failure")
                })
            }
        })
        host.register(manifest("demo.observer.healthy"), object : EtaPlugin {
            override fun enable(context: PluginContext) {
                context.contribute(ExtensionPoints.AGENT_OBSERVERS, AgentObserverContribution("observer.healthy") {
                    healthyCalls += "called"
                })
            }
        })
        host.startAll()
        val event = AgentLifecycleEvent("session", "run", AgentLifecycleEventType.RUN_STARTED)

        host.dispatchAgentLifecycleEvent(event)
        host.dispatchAgentLifecycleEvent(event)

        assertEquals(listOf("called"), failedCalls)
        assertEquals(listOf("called", "called"), healthyCalls)
        assertEquals(PluginHost.PluginState.ENABLED, host.status().first { it.id == "demo.observer.failed" }.state)
        assertEquals(PluginHost.PluginState.ENABLED, host.status().first { it.id == "demo.observer.healthy" }.state)
    }

    @Test
    fun `observer snapshot skips removed contributions after reentrant plugin restart`() {
        lateinit var host: PluginHost
        val received = mutableListOf<String>()
        var restarted = false
        val first = AgentObserverContribution("observer.first") {
            received += "first"
            if (!restarted) {
                restarted = true
                host.disable("demo.reentrant")
                host.enable("demo.reentrant", manual = true)
            }
        }
        val second = AgentObserverContribution("observer.second") { received += "second" }
        val plugin = object : EtaPlugin {
            override fun enable(context: PluginContext) {
                context.contribute(ExtensionPoints.AGENT_OBSERVERS, first)
                context.contribute(ExtensionPoints.AGENT_OBSERVERS, second)
            }
        }
        host = PluginHost(MemoryPluginStateStore(), PluginCapability.all)
        host.register(manifest("demo.reentrant"), plugin)
        host.startAll()
        val event = AgentLifecycleEvent("session", "run", AgentLifecycleEventType.RUN_STARTED)

        host.dispatchAgentLifecycleEvent(event)

        assertEquals(listOf("first"), received)
        host.dispatchAgentLifecycleEvent(event)
        assertEquals(listOf("first", "first", "second"), received)
    }

    private fun manifest(id: String, maxCrashes: Int = 1) = PluginManifest(
        id = id,
        name = id,
        version = "1.0.0",
        runtime = PluginRuntime.BUILTIN,
        defaultEnabled = true,
        maxCrashes = maxCrashes,
        capabilities = setOf(PluginCapability.AGENT_OBSERVER),
    )
}
