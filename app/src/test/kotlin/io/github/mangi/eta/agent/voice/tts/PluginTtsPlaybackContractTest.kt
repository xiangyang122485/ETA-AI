package io.github.mangi.eta.agent.voice.tts

import io.github.mangi.eta.data.model.SpeechSettings
import io.github.mangi.eta.data.model.TtsProvider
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.coroutines.runBlocking

class PluginTtsPlaybackContractTest {
    @Test fun pcmAboveExistingLimitIsRejectedBeforeOutputWrite() = runBlocking {
        val oversizedPcm = ByteArray(64 * 1024 * 1024 + 1)
        val nativeTexts = mutableListOf<String>()
        var sessionCloseCalls = 0
        var outputWriteCalls = 0
        var outputCloseCalls = 0
        val host = ttsHost(PluginTtsProvider {
            object : PluginTtsSession {
                override suspend fun synthesize(
                    request: PluginTtsRequest,
                    onPcm24KhzMonoS16Le: suspend (ByteArray) -> Unit,
                ) {
                    onPcm24KhzMonoS16Le(oversizedPcm)
                }

                override fun close() { sessionCloseCalls++ }
            }
        })
        val output = object : SpeechAudioOutput {
            override fun write(bytes: ByteArray) { outputWriteCalls++ }
            override fun finish() = Unit
            override fun drained() = true
            override fun close() { outputCloseCalls++ }
        }

        PluginTtsPlayback.speak(
            settings = SpeechSettings(tts = TtsProvider.SYSTEM),
            produceText = { emit -> emit("oversized PCM") },
            nativeFallback = { nativeTexts += it },
            createOutput = { output },
            host = host,
        )

        assertEquals(listOf("oversized PCM"), nativeTexts)
        assertEquals(0, outputWriteCalls)
        assertEquals(1, sessionCloseCalls)
        assertEquals(1, outputCloseCalls)
        assertTrue(host.status().single().crashCount > 0)
    }

    private fun ttsHost(provider: PluginTtsProvider): PluginHost {
        val owner = "tts.contract"
        val host = PluginHost(
            MemoryPluginStateStore(),
            setOf(PluginCapability.SERVICES),
            requireExplicitCapabilityGrants = true,
        )
        host.register(
            PluginManifest(
                id = owner,
                name = "TTS contract fixture",
                version = "1.0.0",
                runtime = PluginRuntime.BUILTIN,
                defaultEnabled = true,
                capabilities = setOf(PluginCapability.SERVICES),
            ),
            object : EtaPlugin {
                override fun enable(context: PluginContext) {
                    context.contribute(
                        ExtensionPoints.TTS_PROVIDERS,
                        PluginTtsProviderContribution("fixture.tts", provider),
                    )
                }
            },
        )
        host.grantCapabilities(owner, setOf(PluginCapability.SERVICES))
        host.startAll()
        return host
    }
}
