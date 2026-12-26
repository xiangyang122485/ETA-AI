package io.github.mangi.eta.plugin

import io.github.mangi.eta.agent.voice.asr.EtapAsrProviderFactory
import io.github.mangi.eta.kernel.EtaHostRpc
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EtapAsrProviderPackageTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun packageLoadsAndRegistersOnlyWhenBothCapabilitiesGrantedAndRevokesOnDisable() {
        val definition = EtapPackageLoader.load(archive())
        val provider = definition.asrProviders.single()
        assertEquals("fixture.asr", provider.id)
        assertEquals("Fixture ASR", provider.name)

        val host = host()
        host.registerInstalledPackage(definition)
        val denied = runCatching { host.enable(definition.manifest.id, manual = true) }.exceptionOrNull()
        assertTrue(denied is PluginException)
        assertTrue(host.activeExtensionsWithOwner(ExtensionPoints.ASR_PROVIDERS).isEmpty())

        host.grantCapabilities(definition.manifest.id, setOf(PluginCapability.ASR, PluginCapability.NETWORK))
        host.enable(definition.manifest.id, manual = true)
        val active = host.activeExtensionsWithOwner(ExtensionPoints.ASR_PROVIDERS)
        assertEquals(1, active.size)
        val (owner, contribution) = active.single()
        assertEquals(definition.manifest.id, owner)
        assertEquals("fixture.asr", contribution.id)

        host.disable(definition.manifest.id)
        assertTrue(host.activeExtensionsWithOwner(ExtensionPoints.ASR_PROVIDERS).isEmpty())
    }

    @Test
    fun invalidDeclarationsAreRejectedByLoader() {
        assertRejected(archive(includeProviders = false), "ETAP_CAPABILITY_PAYLOAD_MISMATCH")
        assertRejected(archive(capabilities = listOf(PluginCapability.ASR)), "ETAP_ASR_CAPABILITY_PAIR_INVALID")
        assertRejected(archive(providerId = "Bad ID"), "ETAP_ASR_PROVIDER_ID_INVALID")
        assertRejected(archive(name = ""), "ETAP_ASR_PROVIDER_NAME_INVALID")
        assertRejected(archive(scriptPath = "tools/reader.js"), "ETAP_ASR_SCRIPT_INVALID")
    }

    @Test
    fun asrUsesNetworkBrokerWithAudioHandleOnlyWithBothGrantsAndExpiresHandle() {
        val audio = byteArrayOf(1, 2, 3, 4)
        var calls = 0
        lateinit var hostRef: PluginHost
        var capturedHandle: String? = null
        val host = host(
            broker = { payload, isCancelled, audioResolver ->
                assertTrue(!isCancelled())
                val handle = JSONObject(payload).getJSONObject("audio").getString("handle")
                val bytes = audioResolver(handle)
                if (bytes == null) {
                    EtaHostRpc.failure("HTTP_AUDIO_INVALID", "音频句柄无效或已过期")
                } else {
                    capturedHandle = handle
                    assertArrayEquals(audio, bytes)
                    calls++
                    EtaHostRpc.success(JSONObject().put("status", 200).put("contentType", "application/json").put("body", "{\"text\":\"ok\"}"))
                }
            },
            executor = { ownerId, generation, _, args, _ ->
                val handle = JSONObject(args).getJSONObject("audio").getString("handle")
                val envelope = JSONObject(
                    hostRef.handleIsolatedHostCall(
                        ownerId,
                        generation,
                        "http.request",
                        JSONObject().put("url", "https://api.example.com/asr")
                            .put("audio", JSONObject().put("handle", handle)).toString(),
                        { false },
                    ),
                )
                assertTrue(envelope.getBoolean("ok"))
                "{\"ok\":true,\"text\":\"ok\"}"
            },
        )
        hostRef = host
        val definition = EtapPackageLoader.load(archive())
        host.registerInstalledPackage(definition)
        val owner = definition.manifest.id
        val denied = JSONObject(host.handleIsolatedHostCall(owner, 1L, "http.request", "{}"))
        assertEquals("CAPABILITY_DENIED", denied.getJSONObject("error").getString("code"))
        assertEquals(0, calls)

        host.grantCapabilities(owner, setOf(PluginCapability.ASR, PluginCapability.NETWORK))
        host.enable(owner, manual = true)
        val generation = requireNotNull(host.activationGeneration(owner))
        val result = host.executeEtapAsrProviderScript(owner, generation, "providers/reader.js", "{}", audio) { false }
        assertTrue(result.contains("ok"))
        assertEquals(1, calls)
        val handle = requireNotNull(capturedHandle)
        // 执行结束后句柄失效：同一插件也不能在后续调用里复用旧音频。
        val expired = JSONObject(
            host.handleIsolatedHostCall(
                owner,
                generation,
                "http.request",
                JSONObject().put("url", "https://api.example.com/asr")
                    .put("audio", JSONObject().put("handle", handle)).toString(),
                { false },
            ),
        )
        assertEquals("HTTP_AUDIO_INVALID", expired.getJSONObject("error").getString("code"))
        val factoryResult = EtapAsrProviderFactory.contribution("fixture.asr", "Fixture ASR", "providers/reader.js") { _, _, _, _ ->
            "{\"ok\":true,\"text\":\"你好\"}"
        }
        assertEquals("你好", factoryResult.provider.transcribe(PluginAsrRequest(audio), { false }))
    }

    private fun host(
        broker: ((String, () -> Boolean, (String) -> ByteArray?) -> String)? = null,
        executor: ((String, Long, String, String, () -> Boolean) -> String)? = null,
    ): PluginHost = PluginHost(
        store = MemoryPluginStateStore(),
        grantedCapabilities = setOf(PluginCapability.ASR, PluginCapability.NETWORK),
        requireExplicitCapabilityGrants = true,
        isolatedScriptExecutor = executor ?: { _, _, _, _, _ -> "{}" },
        networkRequestBroker = broker,
        asrContributionFactory = { id, name, _, _, _ ->
            AsrProviderContribution(
                id = id,
                name = name,
                provider = PluginAsrProvider { _, _ -> error("unused") },
            )
        },
    )

    private fun assertRejected(file: File, expectedCode: String) {
        val failure = runCatching { EtapPackageLoader.load(file) }.exceptionOrNull()
        assertEquals(expectedCode, failure?.message)
    }

    private fun archive(
        capabilities: List<String> = listOf(PluginCapability.ASR, PluginCapability.NETWORK),
        providerId: String = "fixture.asr",
        name: String = "Fixture ASR",
        scriptPath: String = "providers/reader.js",
        includeProviders: Boolean = true,
    ): File {
        val file = temporaryFolder.newFile("${UUID.randomUUID()}.etap")
        val manifest = JSONObject()
            .put("id", "dev.asr.fixture")
            .put("name", "ASR fixture")
            .put("version", "1.0.0")
            .put("runtime", "V8")
            .put("defaultEnabled", false)
            .put("maxCrashes", 1)
            .put("capabilities", JSONArray(capabilities))
        val provider = JSONObject()
            .put("id", providerId)
            .put("name", name)
            .put("script", scriptPath)
        val root = JSONObject().put("manifest", manifest)
        if (includeProviders) root.put("asrProviders", JSONArray().put(provider))
        ZipOutputStream(FileOutputStream(file)).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(root.toString().toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            if (scriptPath == "providers/reader.js") {
                zip.putNextEntry(ZipEntry("providers/reader.js"))
                zip.write("return JSON.stringify({ ok: true, text: 'fixture' });".toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }
        return file
    }
}
