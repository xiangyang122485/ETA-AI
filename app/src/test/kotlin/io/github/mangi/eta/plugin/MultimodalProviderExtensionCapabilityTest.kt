package io.github.mangi.eta.plugin

import io.github.mangi.eta.agent.multimodal.MultimodalProviderKeys
import io.github.mangi.eta.plugin.builtin.BuiltinPlugins
import io.github.mangi.eta.agent.multimodal.MultimodalProviderEngine
import io.github.mangi.eta.data.model.ImageGenBackend
import io.github.mangi.eta.data.model.AudioGenBackend
import io.github.mangi.eta.data.model.VideoGenBackend
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MultimodalProviderExtensionCapabilityTest {
    @Test
    fun externalMultimodalProvidersRequireGenerationAndNetworkWhileBuiltinRetainsServices() {
        assertEquals(
            setOf(PluginCapability.MULTIMODAL_GENERATION, PluginCapability.NETWORK),
            ExtensionPoints.MULTIMODAL_PROVIDERS.capabilitiesFor(external = true),
        )
        assertEquals(
            setOf(PluginCapability.SERVICES, PluginCapability.MULTIMODAL_GENERATION),
            ExtensionPoints.MULTIMODAL_PROVIDERS.capabilitiesFor(external = false),
        )
    }

    @Test
    fun builtinProviderPluginContributesThroughTheSameExtensionPoint() {
        val owner = "core.multimodal_providers"
        val host = PluginHost(
            store = MemoryPluginStateStore(),
            grantedCapabilities = setOf(PluginCapability.SERVICES, PluginCapability.MULTIMODAL_GENERATION, PluginCapability.NETWORK),
            builtInCapabilityGrants = mapOf(
                owner to setOf(
                    PluginCapability.SERVICES,
                    PluginCapability.MULTIMODAL_GENERATION,
                    PluginCapability.NETWORK,
                ),
            ),
            requireExplicitCapabilityGrants = true,
        )
        host.register(
            PluginManifest(
                id = owner,
                name = owner,
                version = "1.0.0",
                runtime = PluginRuntime.BUILTIN,
                defaultEnabled = true,
                capabilities = setOf(
                    PluginCapability.SERVICES,
                    PluginCapability.MULTIMODAL_GENERATION,
                    PluginCapability.NETWORK,
                ),
            ),
            object : EtaPlugin {
                override fun enable(context: PluginContext) {
                    context.contribute(
                        ExtensionPoints.MULTIMODAL_PROVIDERS,
                        MultimodalProviderContribution(
                            id = "image.gemini",
                            kind = MultimodalProviderKind.IMAGE,
                            label = "Gemini fixture",
                            provider = PluginMultimodalProvider { _, _ -> emptyList() },
                        ),
                    )
                }
            },
        )
        assertTrue(host.startAll().failed.isEmpty())
        val active = host.activeExtensions(ExtensionPoints.MULTIMODAL_PROVIDERS)
        assertEquals(1, active.size)
        val contribution = active.single() as MultimodalProviderContribution
        assertEquals("image.gemini", contribution.id)
    }

    @Test
    fun providerKeysRoundTripAndRejectMalformedPluginKeys() {
        val builtinImage = MultimodalProviderKeys.builtinImage(ImageGenBackend.GEMINI)
        assertEquals("builtin.image.gemini", builtinImage)
        assertEquals("gemini", MultimodalProviderKeys.parseBuiltin(builtinImage, MultimodalProviderKind.IMAGE))
        assertNull(MultimodalProviderKeys.parseBuiltin(builtinImage, MultimodalProviderKind.VIDEO))
        assertEquals("builtin.video.gemini_veo", MultimodalProviderKeys.builtinVideo(VideoGenBackend.GEMINI_VEO))
        assertEquals("builtin.audio.openai_compatible", MultimodalProviderKeys.builtinAudio(AudioGenBackend.OPENAI_COMPATIBLE))

        val pluginKey = MultimodalProviderKeys.plugin("dev.media.plugin", "fixture.media", MultimodalProviderKind.VIDEO)
        assertEquals("plugin:dev.media.plugin:fixture.media:video", pluginKey)
        assertTrue(MultimodalProviderKeys.isPlugin(pluginKey))
        val parsed = MultimodalProviderKeys.parsePlugin(pluginKey)
        assertEquals("dev.media.plugin", parsed?.first)
        assertEquals("fixture.media", parsed?.second)
        assertEquals(MultimodalProviderKind.VIDEO, parsed?.third)
        assertNull(MultimodalProviderKeys.parsePlugin("plugin:broken:key"))
        assertNull(MultimodalProviderKeys.parsePlugin("plugin:owner:id:unknown"))
    }

    @Test
    fun builtinOptionsCoverEveryBuiltinChannel() {
        val images = MultimodalProviderEngine.builtinOptions(MultimodalProviderKind.IMAGE)
        val videos = MultimodalProviderEngine.builtinOptions(MultimodalProviderKind.VIDEO)
        val audios = MultimodalProviderEngine.builtinOptions(MultimodalProviderKind.AUDIO)
        assertEquals(ImageGenBackend.entries.size, images.size)
        assertEquals(VideoGenBackend.entries.size, videos.size)
        assertEquals(AudioGenBackend.entries.size, audios.size)
        assertTrue(images.all { !it.plugin && it.key.startsWith("builtin.image.") && it.label.isNotBlank() })
        assertTrue(videos.all { !it.plugin && it.key.startsWith("builtin.video.") && it.label.isNotBlank() })
        assertTrue(audios.all { !it.plugin && it.key.startsWith("builtin.audio.") && it.label.isNotBlank() })
    }

    @Test
    fun legacySavedCompositionReceivesNewBuiltinDefaultsWithoutOverwritingUserChoices() {
        val default = BuiltinPlugins.defaultComposition
        val legacy = PluginCompositionSpec(base = listOf(default.base.first().copy(enabled = false)))
        val merged = BuiltinPlugins.withNewDefaults(legacy)
        assertEquals(default.base.size, merged.base.size)
        assertEquals(false, merged.base.first().enabled)
        val coreEntry = merged.base.first { it.implementationId == "core.multimodal_providers" }
        assertTrue(coreEntry.enabled)
        val removed = legacy.copy(
            layers = listOf(
                PluginCompositionLayer(
                    id = "user",
                    operations = listOf(PluginCompositionOperation.Remove(coreEntry.instanceId)),
                ),
            ),
        )
        assertTrue(BuiltinPlugins.withNewDefaults(removed).base.none { it.implementationId == "core.multimodal_providers" })
    }
}