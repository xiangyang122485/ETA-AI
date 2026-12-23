package io.github.mangi.eta.agent.model.provider

import io.github.mangi.eta.plugin.EtapPackageLoader
import io.github.mangi.eta.plugin.ExtensionPoints
import io.github.mangi.eta.plugin.MemoryPluginStateStore
import io.github.mangi.eta.plugin.PluginCapability
import io.github.mangi.eta.plugin.PluginHost
import io.github.mangi.eta.plugin.ProviderAdapterCancellation
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EtapProviderAdapterTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private fun archive(): File {
        val file = temporaryFolder.newFile("provider-adapter.etap")
        val manifest = JSONObject()
            .put("id", "test.provider")
            .put("name", "Provider adapter")
            .put("version", "1.0.0")
            .put("runtime", "JS")
            .put("defaultEnabled", false)
            .put("maxCrashes", 1)
            .put("capabilities", JSONArray()
                .put(PluginCapability.MODEL)
                .put(PluginCapability.NETWORK))
        val payload = JSONObject()
            .put("manifest", manifest)
            .put("providerAdapters", JSONArray().put(JSONObject()
                .put("baseUrl", "https://api.example.net/v1")
                .put("script", "hooks/provider.js")))
        ZipOutputStream(file.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(payload.toString().toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("hooks/"))
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("hooks/provider.js"))
            zip.write("JSON.stringify(args)".toByteArray(Charsets.UTF_8))
            zip.closeEntry()
        }
        return file
    }

    @Test
    fun `external provider adapter prepares only brokered request and loses access on revoke`() {
        var scriptArguments = ""
        val host = PluginHost(
            store = MemoryPluginStateStore(),
            grantedCapabilities = setOf(PluginCapability.MODEL, PluginCapability.NETWORK),
            requireExplicitCapabilityGrants = true,
            isolatedScriptExecutor = { _, _, script, args, _ ->
                assertEquals("JSON.stringify(args)", script)
                scriptArguments = args
                """{"pathSegments":["chat","completions"],"body":{"model":"model-x","messages":[]}}"""
            },
        )
        val loaded = EtapPackageLoader.load(archive())
        host.registerInstalledPackage(loaded)
        host.startAll()
        host.grantCapabilities(loaded.manifest.id, setOf(PluginCapability.MODEL, PluginCapability.NETWORK))
        host.enable(loaded.manifest.id, manual = true)

        val contribution = host.extensions(ExtensionPoints.PROVIDER_ADAPTERS).single()
        assertEquals("https://api.example.net/v1", contribution.normalizedBaseUrl)
        val adapter = createEtapBrokeredProviderAdapter(
            host,
            loaded.manifest.id,
            requireNotNull(host.activationGeneration(loaded.manifest.id)),
            requireNotNull(contribution.isolatedScript),
        )
        val prepared = adapter.prepare(
            BrokeredProviderInput("model-x", "system", "[]", "[]", "{}", "chat"),
            ProviderAdapterCancellation {},
        )
        assertEquals(listOf("chat", "completions"), prepared.pathSegments)
        assertEquals("model-x", prepared.body.getString("model"))
        assertTrue(scriptArguments.contains("\"model\":\"model-x\""))
        assertFalse(scriptArguments.contains("apiKey"))

        host.revokeCapabilities(loaded.manifest.id, setOf(PluginCapability.MODEL))
        val failure = runCatching {
            adapter.prepare(
                BrokeredProviderInput("model-x", "system", "[]", "[]", "{}", "chat"),
                ProviderAdapterCancellation {},
            )
        }.exceptionOrNull()
        assertTrue(failure is io.github.mangi.eta.plugin.PluginException)
        host.stopAll()
    }
}
