package io.github.mangi.eta.plugin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PluginHostActivationCommitFailureRegressionTest {
    @Test
    fun `commit failure after writing resumable state revokes the activation and allows retry`() {
        val owner = "activation.commit.regression"
        val capabilities = setOf(PluginCapability.SERVICES)
        val point = ExtensionPoint<Long>("test.activation.commit")
        val state = MemoryPluginStateStore()
        val writeFailure = IllegalStateException("PLUGIN_STATE_WRITE_FAILED")
        var failNextCompletion = false
        val store = object : PluginStateStore by state {
            override fun completeActivation(id: String) {
                assertFalse(state.activationResumable(id))
                state.completeActivation(id)
                if (failNextCompletion) {
                    failNextCompletion = false
                    assertTrue(state.activationResumable(id))
                    throw writeFailure
                }
            }
        }
        val host = PluginHost(store = store, grantedCapabilities = capabilities)
        val service = Any()
        val contexts = mutableListOf<PluginContext>()
        val profileGenerations = mutableListOf<Long>()
        val closedGenerations = mutableListOf<Long>()
        host.register(
            PluginManifest(
                id = owner,
                name = owner,
                version = "1.0.0",
                runtime = PluginRuntime.BUILTIN,
                defaultEnabled = true,
                capabilities = capabilities,
                maxCrashes = 3,
            ),
            object : EtaPlugin {
                override fun enable(context: PluginContext) {
                    val generation = context.activationGeneration
                    contexts += context
                    profileGenerations += store.profileGeneration(owner)
                    context.provide(Any::class.java, service)
                    context.contribute(point, generation)
                    val resource = AutoCloseable { closedGenerations += generation }
                    assertNotNull(host.registerOwnedResource(owner, generation, capabilities, resource))
                }
            },
        )

        host.enable(owner)
        val oldBinding = requireNotNull(host.serviceBinding(Any::class.java))
        assertTrue(host.isCurrentServiceBinding(oldBinding))
        host.stopAll()
        assertTrue(state.activationResumable(owner))
        failNextCompletion = true

        assertSame(writeFailure, runCatching { host.enable(owner) }.exceptionOrNull())

        assertEquals(2, contexts.size)
        val failedContext = contexts.last()
        val failedGeneration = failedContext.activationGeneration
        val revokedGeneration = state.activationGeneration(owner)
        val revokedProfileGeneration = state.profileGeneration(owner)
        assertFalse(host.isEnabled(owner))
        assertNull(host.activationGeneration(owner))
        assertTrue(failedGeneration > oldBinding.activationGeneration)
        assertTrue(revokedGeneration > failedGeneration)
        assertEquals(profileGenerations.first(), profileGenerations.last())
        assertTrue(revokedProfileGeneration > profileGenerations.last())
        assertFalse(state.activationResumable(owner))
        assertTrue(state.isEnabled(owner, default = false))
        assertNull(host.service(Any::class.java))
        assertNull(host.serviceBinding(Any::class.java))
        assertFalse(host.isCurrentServiceBinding(oldBinding))
        assertTrue(host.extensions(point).isEmpty())
        val expectedClosures = listOf(oldBinding.activationGeneration, failedGeneration)
        assertEquals(expectedClosures, closedGenerations)
        var rejectedResourceClosed = false
        val staleResource = AutoCloseable { rejectedResourceClosed = true }
        assertNull(host.registerOwnedResource(owner, failedGeneration, capabilities, staleResource))
        assertTrue(rejectedResourceClosed)

        host.enable(owner)

        assertTrue(host.isEnabled(owner))
        assertEquals(3, contexts.size)
        val recoveredGeneration = contexts.last().activationGeneration
        assertTrue(recoveredGeneration > revokedGeneration)
        assertTrue(profileGenerations.last() > revokedProfileGeneration)
        assertEquals(recoveredGeneration, host.activationGeneration(owner))
        assertEquals(recoveredGeneration, state.activationGeneration(owner))
        assertTrue(state.activationResumable(owner))
        val recoveredBinding = requireNotNull(host.serviceBinding(Any::class.java))
        assertSame(oldBinding.instance, recoveredBinding.instance)
        assertEquals(recoveredGeneration, recoveredBinding.activationGeneration)
        assertTrue(host.isCurrentServiceBinding(recoveredBinding))
        assertFalse(host.isCurrentServiceBinding(oldBinding))
        val staleWrite = runCatching { failedContext.contribute(point, failedGeneration) }.exceptionOrNull()
        assertEquals("PLUGIN_DISABLED", (staleWrite as? PluginException)?.code)
        assertEquals(listOf(recoveredGeneration), host.extensions(point))
        assertEquals(expectedClosures, closedGenerations)
    }
}
