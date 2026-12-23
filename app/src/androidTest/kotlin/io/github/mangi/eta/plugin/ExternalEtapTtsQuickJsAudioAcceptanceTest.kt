package io.github.mangi.eta.plugin

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.mangi.eta.agent.voice.audio.SpeechPcmOutput
import io.github.mangi.eta.agent.voice.tts.EtapTtsScriptProviderFactory
import io.github.mangi.eta.agent.voice.tts.PluginTtsPlayback
import io.github.mangi.eta.agent.voice.tts.SpeechAudioOutput
import io.github.mangi.eta.data.model.SpeechSettings
import java.io.ByteArrayInputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ExternalEtapTtsQuickJsAudioAcceptanceTest {
    @Test
    fun installedArchiveQuickJsPcmReachesAudioTrackAndRevocationCancelsThePendingStream() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val id = "androidtest.tts.${UUID.randomUUID().toString().replace('-', '.') }"
        val directory = File(context.cacheDir, "etap-tts-${UUID.randomUUID()}")
        check(directory.mkdirs())
        val repository = EtapPackageRepository(directory)
        val host = PluginHost(
            store = MemoryPluginStateStore(),
            grantedCapabilities = setOf(PluginCapability.TTS),
            requireExplicitCapabilityGrants = true,
            ttsContributionFactory = { providerId, ownerId, generation, script ->
                EtapTtsScriptProviderFactory.contribution(
                    providerId,
                    ownerId,
                    generation,
                    script,
                    EtapTtsScriptProviderFactory.isolatedExecutor(context),
                )
            },
        )
        var installedFile: File? = null
        var output: SpeechAudioOutput? = null
        val pcmWritten = CompletableDeferred<Unit>()
        val pcmWrites = AtomicInteger()
        val outputClosed = AtomicBoolean(false)
        try {
            installedFile = repository.install(ByteArrayInputStream(archive(id))).file
            val definition = EtapPackageLoader.load(installedFile!!)
            host.registerInstalledPackage(definition)
            assertTrue(host.explicitlyGrantedCapabilities(id).isEmpty())
            val denied = runCatching { host.enable(id, manual = true) }.exceptionOrNull()
            assertEquals("CAPABILITY_DENIED", (denied as? PluginException)?.code)

            host.grantCapabilities(id, setOf(PluginCapability.TTS))
            host.enable(id, manual = true)
            val generation = requireNotNull(host.activationGeneration(id))
            val cancelled = AtomicBoolean(false)
            val playback = async {
                runCatching {
                    PluginTtsPlayback.speak(
                        settings = SpeechSettings(),
                        produceText = { emit -> emit("device tts acceptance") },
                        nativeFallback = { error("native fallback must not run") },
                        createOutput = {
                            val deviceOutput = SpeechPcmOutput()
                            object : SpeechAudioOutput {
                                override fun write(bytes: ByteArray) {
                                    deviceOutput.write(bytes)
                                    pcmWrites.incrementAndGet()
                                    if (!pcmWritten.isCompleted) {
                                        host.revokeCapabilities(id, setOf(PluginCapability.TTS))
                                        pcmWritten.complete(Unit)
                                    }
                                }

                                override fun finish() = deviceOutput.finish()
                                override fun drained() = deviceOutput.drained()
                                override fun close() {
                                    deviceOutput.close()
                                    outputClosed.set(true)
                                }
                            }.also { output = it }
                        },
                        host = host,
                    )
                }.onFailure { if (it is CancellationException) cancelled.set(true) }
            }

            withTimeout(10_000L) { pcmWritten.await() }
            assertTrue("real AudioTrack output must be closed after revocation", outputClosed.get())
            assertTrue(generation > 0L)
            val result = withTimeout(5_000L) { playback.await() }
            assertTrue("revocation must cancel active TTS instead of falling back", result.isFailure)
            assertTrue(cancelled.get())
            assertEquals(1, pcmWrites.get())
            assertEquals(PluginHost.PluginState.DISABLED, host.status().single { it.id == id }.state)
        } finally {
            host.disable(id)
            output?.close()
            if (host.status().any { it.id == id }) {
                runCatching { repository.removeById(id) }
            }
            directory.listFiles()?.forEach(File::delete)
            directory.delete()
        }
    }

    private fun archive(id: String): ByteArray {
        val root = JSONObject()
            .put("manifest", JSONObject()
                .put("id", id)
                .put("name", "External TTS audio acceptance")
                .put("version", "1.0.0")
                .put("runtime", "JS")
                .put("defaultEnabled", false)
                .put("maxCrashes", 1)
                .put("capabilities", JSONArray().put(PluginCapability.TTS)))
            .put("tts", JSONObject().put("version", 1).put("providers", JSONArray().put(
                JSONObject().put("providerId", "fixture.voice").put("script", "tools/tts.js"),
            )))
        val bytes = java.io.ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(root.toString().toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("tools/tts.js"))
            zip.write("for (let part = 0; part < 2; part++) { let pcm = new Uint8Array(24000); for (let i = 0; i < pcm.length; i += 2) { let sample = Math.sin(i * 0.02) * 8000; pcm[i] = sample & 255; pcm[i + 1] = (sample >> 8) & 255; } emitPcm(pcm); }".toByteArray(Charsets.UTF_8))
            zip.closeEntry()
        }
        return bytes.toByteArray()
    }

}
