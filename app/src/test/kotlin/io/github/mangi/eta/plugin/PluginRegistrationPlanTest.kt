package io.github.mangi.eta.plugin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class PluginRegistrationPlanTest {
    @Test
    fun `registration plan preserves owner and implementation identity`() {
        val manifest = manifest("core.test")
        val plan = PluginRegistrationPlan(
            identity = PluginInstanceIdentity("core.test.instance", manifest.id),
            manifest = manifest,
            plugin = NoopPlugin,
            defaultConfig = mapOf("mode" to "test"),
        )

        assertEquals("core.test.instance", plan.identity.ownerId)
        assertEquals("core.test", plan.identity.implementationId)
        assertEquals("test", plan.defaultConfig["mode"])
    }

    @Test
    fun `registration plan rejects dependency owners outside the manifest contract`() {
        val manifest = manifest("core.test")

        assertThrows(IllegalArgumentException::class.java) {
            PluginRegistrationPlan(
                identity = PluginInstanceIdentity("core.test.instance", manifest.id),
                manifest = manifest,
                plugin = NoopPlugin,
                dependencyOwners = mapOf("unrequested.provider" to "provider.instance"),
            )
        }
    }

    private fun manifest(id: String) = PluginManifest(
        id = id,
        name = id,
        version = "1.0.0",
        runtime = PluginRuntime.BUILTIN,
    )

    private object NoopPlugin : EtaPlugin {
        override fun enable(context: PluginContext) = Unit
    }
}
