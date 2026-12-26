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

class EtapWebSearchProviderPackageTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun packageLoadsAndRegistersOnlyWhenBothCapabilitiesGrantedAndRevokesOnDisable() {
        val definition = EtapPackageLoader.load(archive())
        val provider = definition.webSearchProviders.single()
        assertEquals("fixture.search", provider.id)
        assertEquals("Fixture Search", provider.name)

        val host = host()
        host.registerInstalledPackage(definition)
        val denied = runCatching { host.enable(definition.manifest.id, manual = true) }.exceptionOrNull()
        assertTrue(denied is PluginException)
        assertTrue(host.activeExtensionsWithOwner(ExtensionPoints.WEB_SEARCH_PROVIDERS).isEmpty())

        host.grantCapabilities(definition.manifest.id, setOf(PluginCapability.WEB_SEARCH, PluginCapability.NETWORK))
        host.enable(definition.manifest.id, manual = true)
        val active = host.activeExtensionsWithOwner(ExtensionPoints.WEB_SEARCH_PROVIDERS)
        assertEquals(1, active.size)
        val (owner, contribution) = active.single()
        assertEquals(definition.manifest.id, owner)
        assertEquals("fixture.search", contribution.id)

        host.disable(definition.manifest.id)
        assertTrue(host.activeExtensionsWithOwner(ExtensionPoints.WEB_SEARCH_PROVIDERS).isEmpty())
    }

    @Test
    fun invalidDeclarationsAreRejectedByLoader() {
        assertRejected(archive(includeProviders = false), "ETAP_CAPABILITY_PAYLOAD_MISMATCH")
        assertRejected(archive(capabilities = listOf(PluginCapability.WEB_SEARCH)), "ETAP_WEB_SEARCH_CAPABILITY_PAIR_INVALID")
        assertRejected(archive(providerId = "Bad ID"), "ETAP_WEB_SEARCH_PROVIDER_ID_INVALID")
        assertRejected(archive(name = ""), "ETAP_WEB_SEARCH_PROVIDER_NAME_INVALID")
        assertRejected(archive(scriptPath = "tools/search.js"), "ETAP_WEB_SEARCH_SCRIPT_INVALID")
    }

    @Test
    fun webSearchUsesNetworkBrokerOnlyWithBothGrantsAndActiveGeneration() {
        var calls = 0
        val host = host(
            broker = { payload, isCancelled, _ ->
                assertTrue(!isCancelled())
                calls++
                EtaHostRpc.success(JSONObject().put("status", 200).put("contentType", "application/json").put("body", "{}"))
            },
        )
        val definition = EtapPackageLoader.load(archive())
        host.registerInstalledPackage(definition)
        val owner = definition.manifest.id
        val denied = JSONObject(host.handleIsolatedHostCall(owner, 1L, "http.request", "{}"))
        assertEquals("CAPABILITY_DENIED", denied.getJSONObject("error").getString("code"))
        assertEquals(0, calls)

        host.grantCapabilities(owner, setOf(PluginCapability.WEB_SEARCH, PluginCapability.NETWORK))
        host.enable(owner, manual = true)
        val generation = requireNotNull(host.activationGeneration(owner))
        val ok = JSONObject(
            host.handleIsolatedHostCall(owner, generation, "http.request", """{"url":"https://api.example.com/search"}""", { false }),
        )
        assertTrue(ok.getBoolean("ok"))
        assertEquals(200, ok.getJSONObject("result").getInt("status"))
        assertEquals(1, calls)

        val stale = JSONObject(host.handleIsolatedHostCall(owner, generation + 1, "http.request", "{}", { false }))
        assertEquals("PLUGIN_DISABLED", stale.getJSONObject("error").getString("code"))
        assertEquals(1, calls)
    }

    private fun host(
        broker: ((String, () -> Boolean, (String) -> ByteArray?) -> String)? = null,
    ): PluginHost = PluginHost(
        store = MemoryPluginStateStore(),
        grantedCapabilities = setOf(PluginCapability.WEB_SEARCH, PluginCapability.NETWORK),
        requireExplicitCapabilityGrants = true,
        isolatedScriptExecutor = { _, _, _, _, _ -> "{}" },
        networkRequestBroker = broker,
        webSearchContributionFactory = { id, name, _, _, _ ->
            WebSearchProviderContribution(
                id = id,
                name = name,
                provider = PluginWebSearchProvider { _, _ -> emptyList() },
            )
        },
    )

    private fun assertRejected(file: File, expectedCode: String) {
        val failure = runCatching { EtapPackageLoader.load(file) }.exceptionOrNull()
        assertEquals(expectedCode, failure?.message)
    }

    private fun archive(
        capabilities: List<String> = listOf(PluginCapability.WEB_SEARCH, PluginCapability.NETWORK),
        providerId: String = "fixture.search",
        name: String = "Fixture Search",
        scriptPath: String = "providers/search.js",
        includeProviders: Boolean = true,
    ): File {
        val file = temporaryFolder.newFile("${UUID.randomUUID()}.etap")
        val manifest = JSONObject()
            .put("id", "dev.websearch.fixture")
            .put("name", "Web search fixture")
            .put("version", "1.0.0")
            .put("runtime", "V8")
            .put("defaultEnabled", false)
            .put("maxCrashes", 1)
            .put("capabilities", JSONArray(capabilities))
        val provider = JSONObject()
            .put("id", providerId)
            .put("name", name)
            .put("script", scriptPath)
        val root = JSONObject()
            .put("manifest", manifest)
        if (includeProviders) root.put("webSearchProviders", JSONArray().put(provider))
        ZipOutputStream(FileOutputStream(file)).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(root.toString().toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            if (scriptPath == "providers/search.js") {
                zip.putNextEntry(ZipEntry("providers/search.js"))
                zip.write("return JSON.stringify({ ok: true, results: [] });".toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }
        return file
    }
}