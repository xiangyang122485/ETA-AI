package io.github.mangi.eta.plugin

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

class EtapBrowserActionManifestTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private fun archive(action: String, risk: PluginToolRisk): File {
        val file = temporaryFolder.newFile("browser-${UUID.randomUUID()}.etap")
        val schema = JSONObject()
            .put("type", "function")
            .put("function", JSONObject()
                .put("name", "browser_extra")
                .put("description", "Browser action extension")
                .put("parameters", JSONObject()
                    .put("type", "object")
                    .put("properties", JSONObject())))
        val packageJson = JSONObject()
            .put("manifest", JSONObject()
                .put("id", "test.browser")
                .put("name", "Browser extension")
                .put("version", "1.0.0")
                .put("runtime", "JS")
                .put("defaultEnabled", false)
                .put("maxCrashes", 1)
                .put("capabilities", JSONArray().put(PluginCapability.AGENT_TOOLS)))
            .put("tools", JSONArray().put(JSONObject()
                .put("name", "browser_extra")
                .put("browserAction", action)
                .put("risk", risk.name)
                .put("schema", schema)))
        ZipOutputStream(FileOutputStream(file)).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(packageJson.toString().toByteArray(Charsets.UTF_8))
            zip.closeEntry()
        }
        return file
    }

    private fun browserUiArchive(): File {
        val file = temporaryFolder.newFile("browser-ui-${UUID.randomUUID()}.etap")
        val packageJson = JSONObject()
            .put("manifest", JSONObject()
                .put("id", "test.browser.ui")
                .put("name", "Browser UI extension")
                .put("version", "1.0.0")
                .put("runtime", "JS")
                .put("defaultEnabled", false)
                .put("maxCrashes", 1)
                .put("capabilities", JSONArray().put(PluginCapability.UI)))
            .put("features", JSONArray().put(JSONObject()
                .put("id", "browser.ui.feature")
                .put("title", "Browser action")
                .put("response", "Feature completed")))
            .put("browserUi", JSONArray().put(JSONObject()
                .put("id", "browser.ui.toolbar")
                .put("sections", JSONArray()
                    .put(JSONObject().put("kind", "text").put("text", "Search helper"))
                    .put(JSONObject().put("kind", "button").put("label", "Run helper").put("feature", "browser.ui.feature")))))
        ZipOutputStream(FileOutputStream(file)).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(packageJson.toString().toByteArray(Charsets.UTF_8))
            zip.closeEntry()
        }
        return file
    }

    @Test
    fun `package can declare host brokered browser action without script`() {
        val loaded = EtapPackageLoader.load(archive("get_readable", PluginToolRisk.READ_ONLY))
        assertEquals("get_readable", loaded.tools.single().browserAction)
        assertEquals(null, loaded.tools.single().script)
    }

    @Test
    fun `real package browser UI is published through granted host contribution and disappears on revoke`() {
        val file = browserUiArchive()
        val loaded = EtapPackageLoader.load(file)
        val host = PluginHost(
            store = MemoryPluginStateStore(),
            grantedCapabilities = PluginCapability.all,
            requireExplicitCapabilityGrants = true,
        )
        host.registerInstalledPackage(loaded, imported = true)
        host.startAll()
        host.grantCapabilities(loaded.manifest.id, setOf(PluginCapability.UI))
        host.enable(loaded.manifest.id, manual = true)

        val binding = EtaKernel.browserUiBindings(host).single()
        assertTrue(EtaKernel.isCurrentBrowserUiBinding(binding))
        assertEquals("Search helper", binding.contribution.sections.first().getString("text"))

        host.revokeCapabilities(loaded.manifest.id, setOf(PluginCapability.UI))
        assertTrue(EtaKernel.browserUiBindings(host).isEmpty())
        assertTrue(!EtaKernel.isCurrentBrowserUiBinding(binding))
        host.stopAll()
    }

    @Test
    fun `package cannot declare arbitrary browser actions or understate action risk`() {
        assertTrue(runCatching {
            EtapPackageLoader.load(archive("devtools_eval", PluginToolRisk.HIGH_RISK))
        }.isFailure)
        assertTrue(runCatching {
            EtapPackageLoader.load(archive("click", PluginToolRisk.READ_ONLY))
        }.isFailure)
    }
}
