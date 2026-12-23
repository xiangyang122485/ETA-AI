package io.github.mangi.eta.agent.model

import io.github.mangi.eta.plugin.EtaPlugin
import io.github.mangi.eta.plugin.MemoryPluginStateStore
import io.github.mangi.eta.plugin.PluginCapability
import io.github.mangi.eta.plugin.PluginContext
import io.github.mangi.eta.plugin.PluginHost
import io.github.mangi.eta.plugin.PluginManifest
import io.github.mangi.eta.plugin.PluginRuntime
import io.github.mangi.eta.plugin.policy.DefaultReflectionPolicy
import io.github.mangi.eta.plugin.policy.ReflectionPolicy
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentPluginPolicyAccessTest {
    @Test
    fun reflectionPolicyFallsBackAfterItsOwnerIsDisabled() {
        val host = PluginHost(MemoryPluginStateStore(), setOf(PluginCapability.SERVICES))
        val pluginPolicy = object : ReflectionPolicy by DefaultReflectionPolicy {
            override val maxInjections = 17
        }
        host.register(
            PluginManifest(
                id = "core.reflection",
                name = "Reflection policy fixture",
                version = "1.0.0",
                runtime = PluginRuntime.BUILTIN,
                defaultEnabled = true,
                capabilities = setOf(PluginCapability.SERVICES),
            ),
            object : EtaPlugin {
                override fun enable(context: PluginContext) {
                    context.provide(ReflectionPolicy::class.java, pluginPolicy)
                }
            },
        )
        host.startAll()

        val snapshot = AgentPluginPolicyAccess.reflection(host)
        assertEquals("core.reflection", snapshot.ownerId)
        assertTrue(snapshot.generation!! > 0L)
        assertEquals(17, snapshot.invoke { it.maxInjections })
        assertTrue(snapshot.isCurrent())

        host.disable("core.reflection")

        assertFalse(snapshot.isCurrent())
        assertEquals(AgentReflectionGuard.MAX_INJECTIONS, snapshot.invoke { it.maxInjections })
        assertEquals("default", snapshot.effectiveKey)
    }

    @Test
    fun reflectionPolicyFromAnUnexpectedOwnerIsNeverBound() {
        val host = PluginHost(MemoryPluginStateStore(), setOf(PluginCapability.SERVICES))
        host.register(
            PluginManifest(
                id = "not.core.reflection",
                name = "Unexpected policy owner",
                version = "1.0.0",
                runtime = PluginRuntime.BUILTIN,
                defaultEnabled = true,
                capabilities = setOf(PluginCapability.SERVICES),
            ),
            object : EtaPlugin {
                override fun enable(context: PluginContext) {
                    context.provide(ReflectionPolicy::class.java, object : ReflectionPolicy by DefaultReflectionPolicy {
                        override val maxInjections = 99
                    })
                }
            },
        )
        host.startAll()

        val snapshot = AgentPluginPolicyAccess.reflection(host)

        assertEquals(null, snapshot.ownerId)
        assertEquals(AgentReflectionGuard.MAX_INJECTIONS, snapshot.invoke { it.maxInjections })
    }
}
