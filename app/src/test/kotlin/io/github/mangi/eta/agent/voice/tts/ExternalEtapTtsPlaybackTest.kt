package io.github.mangi.eta.agent.voice.tts

import io.github.mangi.eta.data.model.SpeechSettings
import io.github.mangi.eta.plugin.EtaPlugin
import io.github.mangi.eta.plugin.ExtensionPoints
import io.github.mangi.eta.plugin.MemoryPluginStateStore
import io.github.mangi.eta.plugin.PluginCapability
import io.github.mangi.eta.plugin.PluginContext
import io.github.mangi.eta.plugin.PluginHost
import io.github.mangi.eta.plugin.PluginManifest
import io.github.mangi.eta.plugin.PluginRuntime
import io.github.mangi.eta.plugin.PluginTtsProvider
import io.github.mangi.eta.plugin.PluginTtsProviderContribution
import io.github.mangi.eta.plugin.PluginTtsRequest
import io.github.mangi.eta.plugin.PluginTtsSession
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ExternalEtapTtsPlaybackTest {
    @Test
    fun activeExternalProviderPcmReachesProductionPlaybackOutput() = runBlocking {
        val pcm = byteArrayOf(1, 2, 3, 4)
        val writes = mutableListOf<ByteArray>()
        var finishCalls = 0
        val nativeTexts = mutableListOf<String>()
        val host = externalTtsHost(PluginTtsProvider {
            object : PluginTtsSession {
                override suspend fun synthesize(
                    request: PluginTtsRequest,
                    onPcm24KhzMonoS16Le: suspend (ByteArray) -> Unit,
                ) {
                    assertEquals("external speech", request.text)
                    onPcm24KhzMonoS16Le(pcm)
                }

                override fun close() = Unit
            }
        })

        PluginTtsPlayback.speak(
            settings = SpeechSettings(),
            produceText = { emit -> emit("external speech") },
            nativeFallback = { nativeTexts += it },
            createOutput = {
                object : SpeechAudioOutput {
                    override fun write(bytes: ByteArray) { writes += bytes.copyOf() }
                    override fun finish() { finishCalls++ }
                    override fun drained() = true
                    override fun close() = Unit
                }
            },
            host = host,
        )

        assertEquals(1, writes.size)
        assertTrue(pcm.contentEquals(writes.single()))
        assertEquals(1, finishCalls)
        assertTrue(nativeTexts.isEmpty())
    }

    private fun externalTtsHost(provider: PluginTtsProvider): PluginHost {
        val owner = "external.tts.fixture"
        val host = PluginHost(
            store = MemoryPluginStateStore(),
            grantedCapabilities = setOf(PluginCapability.TTS, PluginCapability.SERVICES),
            requireExplicitCapabilityGrants = true,
        )
        host.register(
            PluginManifest(
                id = owner,
                name = owner,
                version = "1.0.0",
                runtime = PluginRuntime.BUILTIN,
                defaultEnabled = true,
                capabilities = setOf(PluginCapability.TTS, PluginCapability.SERVICES),
            ),
            object : EtaPlugin {
                override fun enable(context: PluginContext) {
                    context.contribute(
                        ExtensionPoints.TTS_PROVIDERS,
                        PluginTtsProviderContribution("external.fixture.voice", provider),
                    )
                }
            },
        )
        host.grantCapabilities(owner, setOf(PluginCapability.TTS, PluginCapability.SERVICES))
        host.startAll()
        return host
    }
}
