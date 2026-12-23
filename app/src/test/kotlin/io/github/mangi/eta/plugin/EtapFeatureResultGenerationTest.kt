package io.github.mangi.eta.plugin

import io.github.mangi.eta.ui.screens.plugins.capturePluginFeatureExecutionBinding
import io.github.mangi.eta.ui.screens.plugins.isCurrentPluginFeatureExecution
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EtapFeatureResultGenerationTest {
    @Test
    fun `feature result from disabled generation is rejected after reenable`() {
        val (host, pluginId) = enabledHost()
        val binding = capturePluginFeatureExecutionBinding(host, FEATURE_ID)
        assertNotNull(binding)
        assertTrue(isCurrentPluginFeatureExecution(host, binding))

        host.disable(pluginId)
        host.enable(pluginId, manual = true)

        assertFalse(isCurrentPluginFeatureExecution(host, binding))
    }

    @Test
    fun `feature result from revoked generation is rejected after regrant and reenable`() {
        val (host, pluginId) = enabledHost()
        val binding = capturePluginFeatureExecutionBinding(host, FEATURE_ID)
        assertNotNull(binding)

        host.revokeCapabilities(pluginId, setOf(PluginCapability.UI))
        host.grantCapabilities(pluginId, setOf(PluginCapability.UI))
        host.enable(pluginId, manual = true)

        assertFalse(isCurrentPluginFeatureExecution(host, binding))
    }

    private fun enabledHost(): Pair<PluginHost, String> {
        val pluginId = "test.feature.result"
        val host = PluginHost(
            store = MemoryPluginStateStore(),
            grantedCapabilities = PluginCapability.all,
            requireExplicitCapabilityGrants = true,
        )
        host.register(
            PluginManifest(
                id = pluginId,
                name = pluginId,
                version = "1.0.0",
                runtime = PluginRuntime.BUILTIN,
                defaultEnabled = true,
                capabilities = setOf(PluginCapability.UI),
            ),
            object : EtaPlugin {
                override fun enable(context: PluginContext) {
                    context.contribute(
                        ExtensionPoints.FEATURES,
                        FeatureContribution(FEATURE_ID, "Test feature", handler = { "result" }),
                    )
                }
            },
        )
        host.grantCapabilities(pluginId, setOf(PluginCapability.UI))
        host.enable(pluginId, manual = true)
        return host to pluginId
    }

    private companion object {
        const val FEATURE_ID = "test.feature.result.action"
    }
}
