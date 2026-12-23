package io.github.mangi.eta.plugin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TtsExtensionCapabilityContractTest {
    @Test fun externalTtsProviderRequiresDedicatedCapabilityWhileBuiltinRetainsServices() {
        assertEquals(setOf(PluginCapability.TTS), ExtensionPoints.TTS_PROVIDERS.capabilitiesFor(external = true))
        assertEquals(setOf(PluginCapability.SERVICES), ExtensionPoints.TTS_PROVIDERS.capabilitiesFor(external = false))

        val owner = "builtin.tts"
        val host = PluginHost(
            store = MemoryPluginStateStore(),
            grantedCapabilities = setOf(PluginCapability.SERVICES),
            builtInCapabilityGrants = mapOf(owner to setOf(PluginCapability.SERVICES)),
            requireExplicitCapabilityGrants = true,
        )
        host.register(
            PluginManifest(
                id = owner,
                name = owner,
                version = "1.0.0",
                runtime = PluginRuntime.BUILTIN,
                defaultEnabled = true,
                capabilities = setOf(PluginCapability.SERVICES),
            ),
            object : EtaPlugin {
                override fun enable(context: PluginContext) {
                    context.contribute(
                        ExtensionPoints.TTS_PROVIDERS,
                        PluginTtsProviderContribution("builtin.tts", PluginTtsProvider {
                            object : PluginTtsSession {
                                override suspend fun synthesize(
                                    request: PluginTtsRequest,
                                    onPcm24KhzMonoS16Le: suspend (ByteArray) -> Unit,
                                ) = Unit
                                override fun close() = Unit
                            }
                        }),
                    )
                }
            },
        )
        assertTrue(host.startAll().failed.isEmpty())
        assertEquals(1, host.activeExtensions(ExtensionPoints.TTS_PROVIDERS).size)
    }
}
