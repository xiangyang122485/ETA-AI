package io.github.mangi.eta.plugin

import io.github.mangi.eta.kernel.EtaHostRpc
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EtapMultimodalProviderPackageTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun realPackageLoadsAndRegistersMultimodalProvidersOnlyWhenGrantedAndRevokesOnDisable() {
        val definition = EtapPackageLoader.load(archive())
        assertEquals(1, definition.multimodalProviders.size)
        val provider = definition.multimodalProviders.single()
        assertEquals("fixture.media", provider.id)
        assertEquals(setOf(MultimodalProviderKind.IMAGE, MultimodalProviderKind.AUDIO), provider.kinds)
        assertEquals("Fixture Media", provider.label)
        assertEquals("fixture script", provider.summary)

        val host = host()
        host.registerInstalledPackage(definition)
        val denied = runCatching { host.enable(definition.manifest.id, manual = true) }.exceptionOrNull()
        assertTrue(denied is PluginException)
        assertTrue(host.activeExtensionsWithOwner(ExtensionPoints.MULTIMODAL_PROVIDERS).isEmpty())

        host.grantCapabilities(definition.manifest.id, setOf(PluginCapability.MULTIMODAL_GENERATION, PluginCapability.NETWORK))
        host.enable(definition.manifest.id, manual = true)
        val active = host.activeExtensionsWithOwner(ExtensionPoints.MULTIMODAL_PROVIDERS)
        assertEquals(2, active.size)
        assertEquals(setOf(MultimodalProviderKind.IMAGE, MultimodalProviderKind.AUDIO), active.map { (it.second as MultimodalProviderContribution).kind }.toSet())
        assertEquals(setOf(definition.manifest.id), active.map { it.first }.toSet())

        host.disable(definition.manifest.id)
        assertTrue(host.activeExtensionsWithOwner(ExtensionPoints.MULTIMODAL_PROVIDERS).isEmpty())
    }

    @Test
    fun invalidDeclarationsAreRejectedByLoader() {
        assertRejected(archive(capabilities = listOf(PluginCapability.IMAGE_GENERATION, PluginCapability.NETWORK)), "ETAP_CAPABILITY_PAYLOAD_MISMATCH")
        assertRejected(archive(capabilities = listOf(PluginCapability.MULTIMODAL_GENERATION)), "ETAP_MULTIMODAL_CAPABILITY_PAIR_INVALID")
        assertRejected(archive(kinds = listOf("image", "text")), "ETAP_MULTIMODAL_PROVIDER_KINDS_INVALID")
        assertRejected(archive(scriptPath = "tools/media.js"), "ETAP_MULTIMODAL_PROVIDER_SCRIPT_INVALID")
        assertRejected(archive(label = ""), "ETAP_MULTIMODAL_PROVIDER_INVALID")
    }

    @Test
    fun multimodalHttpBrokerRequiresNetworkAndGenerationGrantsAndActiveGeneration() {
        var calls = 0
        var lastPayload = ""
        val host = host(
            broker = { payload, isCancelled, _ ->
                assertTrue(!isCancelled())
                calls++
                lastPayload = payload
                EtaHostRpc.success(JSONObject().put("status", 200).put("contentType", "application/json").put("body", "{}"))
            },
        )
        val definition = EtapPackageLoader.load(archive())
        host.registerInstalledPackage(definition)
        val owner = definition.manifest.id
        val denied = JSONObject(host.handleIsolatedHostCall(owner, 1L, "http.request", "{}"))
        assertEquals("CAPABILITY_DENIED", denied.getJSONObject("error").getString("code"))
        assertEquals(0, calls)

        host.grantCapabilities(owner, setOf(PluginCapability.MULTIMODAL_GENERATION, PluginCapability.NETWORK))
        host.enable(owner, manual = true)
        val generation = requireNotNull(host.activationGeneration(owner))
        val ok = JSONObject(
            host.handleIsolatedHostCall(owner, generation, "http.request", """{"url":"https://api.example.com"}""", { false }),
        )
        assertTrue(ok.getBoolean("ok"))
        assertEquals(200, ok.getJSONObject("result").getInt("status"))
        assertEquals(1, calls)
        assertEquals("""{"url":"https://api.example.com"}""", lastPayload)

        val stale = JSONObject(host.handleIsolatedHostCall(owner, generation + 1, "http.request", "{}", { false }))
        assertEquals("PLUGIN_DISABLED", stale.getJSONObject("error").getString("code"))
        assertEquals(1, calls)

        val services = JSONObject(host.handleIsolatedHostCall(owner, generation, "host.info", "{}", { false }))
        assertEquals("CAPABILITY_DENIED", services.getJSONObject("error").getString("code"))

        val withoutBroker = host(broker = null)
        withoutBroker.registerInstalledPackage(EtapPackageLoader.load(archive()))
        withoutBroker.grantCapabilities(owner, setOf(PluginCapability.MULTIMODAL_GENERATION, PluginCapability.NETWORK))
        withoutBroker.enable(owner, manual = true)
        val unavailable = JSONObject(
            withoutBroker.handleIsolatedHostCall(
                owner,
                requireNotNull(withoutBroker.activationGeneration(owner)),
                "http.request",
                "{}",
                { false },
            ),
        )
        assertEquals("NETWORK_BROKER_UNAVAILABLE", unavailable.getJSONObject("error").getString("code"))
    }

    private fun host(
        broker: ((String, () -> Boolean, (String) -> ByteArray?) -> String)? = null,
    ): PluginHost = PluginHost(
        store = MemoryPluginStateStore(),
        grantedCapabilities = setOf(PluginCapability.MULTIMODAL_GENERATION, PluginCapability.NETWORK),
        requireExplicitCapabilityGrants = true,
        networkRequestBroker = broker,
        multimodalProviderContributionFactory = { ownerId, _, definition ->
            definition.kinds.map { kind ->
                MultimodalProviderContribution(
                    id = definition.id,
                    kind = kind,
                    label = definition.label,
                    summary = definition.summary,
                    provider = PluginMultimodalProvider { _, _ -> emptyList() },
                )
            }
        },
    )

    private fun assertRejected(file: File, expectedCode: String) {
        val failure = runCatching { EtapPackageLoader.load(file) }.exceptionOrNull()
        assertEquals(expectedCode, failure?.message)
    }

    private fun archive(
        capabilities: List<String> = listOf(PluginCapability.MULTIMODAL_GENERATION, PluginCapability.NETWORK),
        kinds: List<String> = listOf("image", "audio"),
        label: String = "Fixture Media",
        scriptPath: String = "providers/media.js",
    ): File {
        val file = temporaryFolder.newFile("${UUID.randomUUID()}.etap")
        val manifest = JSONObject()
            .put("id", "dev.multimodal.fixture")
            .put("name", "Multimodal fixture")
            .put("version", "1.0.0")
            .put("runtime", "JS")
            .put("defaultEnabled", false)
            .put("maxCrashes", 1)
            .put("capabilities", JSONArray(capabilities))
        val provider = JSONObject()
            .put("providerId", "fixture.media")
            .put("kinds", JSONArray(kinds))
            .put("label", label)
            .put("summary", "fixture script")
            .put("script", scriptPath)
        val root = JSONObject()
            .put("manifest", manifest)
            .put("multimodalProviders", JSONArray().put(provider))
        ZipOutputStream(FileOutputStream(file)).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(root.toString().toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            if (scriptPath == "providers/media.js") {
                zip.putNextEntry(ZipEntry("providers/media.js"))
                zip.write("return JSON.stringify({ ok: true, url: 'https://example.com/media' });".toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }
        return file
    }
}