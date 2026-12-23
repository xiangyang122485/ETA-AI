package io.github.mangi.eta.plugin

import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import io.github.mangi.eta.agent.voice.tts.EtapTtsScriptProviderFactory
import io.github.mangi.eta.agent.voice.tts.EtapTtsStreamExecutor
import io.github.mangi.eta.agent.voice.tts.PluginTtsPlayback
import io.github.mangi.eta.agent.voice.tts.SpeechAudioOutput
import io.github.mangi.eta.data.model.SpeechSettings
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EtapTtsPackageFlowTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun realPackageLoadsAndRegistersOnlyWhenTtsIsGrantedAndRevokesOnDisable() {
        val definition = EtapPackageLoader.load(archive(includeTts = true))
        assertEquals(1, definition.ttsProviders.size)
        assertEquals("fixture.voice", definition.ttsProviders.single().id)
        val host = host()
        host.registerInstalledPackage(definition)
        val denied = runCatching { host.enable(definition.manifest.id, manual = true) }.exceptionOrNull()
        assertTrue(denied is PluginException)
        assertTrue(host.activeExtensionsWithOwner(ExtensionPoints.TTS_PROVIDERS).isEmpty())
        host.grantCapabilities(definition.manifest.id, setOf(PluginCapability.TTS))
        host.enable(definition.manifest.id, manual = true)
        val active = host.activeExtensionsWithOwner(ExtensionPoints.TTS_PROVIDERS)
        assertEquals(1, active.size)
        assertEquals(definition.manifest.id, active.single().first)
        assertEquals("fixture.voice", active.single().second.id)
        host.disable(definition.manifest.id)
        assertFalse(host.activeExtensionsWithOwner(ExtensionPoints.TTS_PROVIDERS).any { it.second.id == "fixture.voice" })
    }

    @Test
    fun loadedEtapScriptProviderPcmReachesProductionPlaybackOutput() = runBlocking {
        val pcm = byteArrayOf(2, 4, 6, 8)
        val writes = mutableListOf<ByteArray>()
        val definition = EtapPackageLoader.load(archive(includeTts = true))
        val host = host(EtapTtsStreamExecutor { _, _, script, request, cancelled, emit ->
            assertEquals("return { ok: true };", script)
            assertEquals("external speech", request.text)
            assertFalse(cancelled())
            emit(pcm)
        })
        host.registerInstalledPackage(definition)
        host.grantCapabilities(definition.manifest.id, setOf(PluginCapability.TTS))
        host.enable(definition.manifest.id, manual = true)

        PluginTtsPlayback.speak(
            settings = SpeechSettings(),
            produceText = { emit -> emit("external speech") },
            nativeFallback = { throw AssertionError("native fallback must not run") },
            createOutput = {
                object : SpeechAudioOutput {
                    override fun write(bytes: ByteArray) { writes += bytes.copyOf() }
                    override fun finish() = Unit
                    override fun drained() = true
                    override fun close() = Unit
                }
            },
            host = host,
        )

        assertEquals(1, writes.size)
        assertTrue(pcm.contentEquals(writes.single()))
        host.disable(definition.manifest.id)
    }

    @Test
    fun ttsUnknownFieldsAndCapabilityPayloadMismatchAreRejected() {
        assertRejected(archive(includeTts = true, extraTtsField = true))
        assertRejected(archive(includeTts = false, declareCapability = true))
        assertRejected(archive(includeTts = true, declareCapability = false))
    }

    private fun host(executor: EtapTtsStreamExecutor = EtapTtsStreamExecutor { _, _, _, _, _, _ -> }): PluginHost = PluginHost(
        store = MemoryPluginStateStore(),
        grantedCapabilities = setOf(PluginCapability.TTS),
        requireExplicitCapabilityGrants = true,
        ttsContributionFactory = { id, owner, generation, script ->
            EtapTtsScriptProviderFactory.contribution(id, owner, generation, script, executor)
        },
    )

    private fun assertRejected(file: File) {
        try {
            EtapPackageLoader.load(file)
            throw AssertionError("expected TTS package rejection")
        } catch (_: IllegalArgumentException) {
            // Expected fail-closed Loader behavior.
        }
    }

    private fun archive(
        includeTts: Boolean,
        extraTtsField: Boolean = false,
        declareCapability: Boolean = includeTts,
    ): File {
        val file = temporaryFolder.newFile("${UUID.randomUUID()}.etap")
        val capabilities = JSONArray()
        if (declareCapability) capabilities.put(PluginCapability.TTS)
        val manifest = JSONObject().put("id", "dev.tts.fixture").put("name", "TTS fixture")
            .put("version", "1.0.0").put("runtime", "JS").put("defaultEnabled", false)
            .put("maxCrashes", 1).put("capabilities", capabilities)
        val root = JSONObject().put("manifest", manifest)
        if (includeTts) {
            val provider = JSONObject().put("providerId", "fixture.voice").put("script", "tools/tts.js")
            val tts = JSONObject().put("version", 1).put("providers", JSONArray().put(provider))
            if (extraTtsField) tts.put("unexpected", true)
            root.put("tts", tts)
        }
        ZipOutputStream(FileOutputStream(file)).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(root.toString().toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            if (includeTts) {
                zip.putNextEntry(ZipEntry("tools/tts.js"))
                zip.write("return { ok: true };".toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }
        return file
    }
}
