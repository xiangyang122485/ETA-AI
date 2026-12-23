package io.github.mangi.eta.plugin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PluginHostActivationBrokerTest {
    @Test
    fun `stop invalidates the old generation before disable callback and restart opens a new one`() {
        val store = MemoryPluginStateStore()
        val host = PluginHost(store, grantedCapabilities = setOf(PluginCapability.PROMPT))
        val owner = "test.activation.broker"
        val point = ExtensionPoints.PROMPT_SEGMENTS
        val contribution = PromptSegment("broker", "prompt")
        var generation = 0L
        var activeDuringDisable = true
        var registrationDuringDisable: AutoCloseable? = null
        var rejectedResourceCloses = 0
        var activeResourceCloses = 0
        val resource = AutoCloseable { activeResourceCloses++ }
        host.register(PluginManifest(id = owner, name = owner, version = "1.0.0", runtime = PluginRuntime.BUILTIN,
            defaultEnabled = true, capabilities = setOf(PluginCapability.PROMPT)), object : EtaPlugin {
            override fun enable(context: PluginContext) {
                context.contribute(point, contribution)
            }

            override fun disable(context: PluginContext) {
                activeDuringDisable = host.isActiveContribution(owner, generation, point, contribution)
                registrationDuringDisable = host.registerOwnedResource(owner, generation, emptySet(),
                    AutoCloseable { rejectedResourceCloses++ })
            }
        })
        host.enable(owner)
        generation = requireNotNull(host.activationGeneration(owner))
        val previousRegistration = requireNotNull(host.registerOwnedResource(owner, generation, emptySet(), resource))

        host.stopAll()

        assertFalse(activeDuringDisable)
        assertNull(registrationDuringDisable)
        assertEquals(1, rejectedResourceCloses)
        assertEquals(1, activeResourceCloses)
        host.enable(owner)
        val nextGeneration = requireNotNull(host.activationGeneration(owner))
        assertTrue(nextGeneration > generation)
        assertFalse(host.isActiveContribution(owner, generation, point, contribution))
        assertTrue(host.isActiveContribution(owner, nextGeneration, point, contribution))
        requireNotNull(host.registerOwnedResource(owner, nextGeneration, emptySet(), resource))
        previousRegistration.close()

        host.disable(owner)

        assertEquals(2, activeResourceCloses)
    }
}
