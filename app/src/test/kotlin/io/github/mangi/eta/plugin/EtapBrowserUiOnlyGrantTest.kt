package io.github.mangi.eta.plugin

import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EtapBrowserUiOnlyGrantTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun browserUiOnlyPackageCanReceiveUiGrantAndPublishesUntilRevoked() {
        val packageJson = JSONObject()
            .put("manifest", JSONObject()
                .put("id", "test.browser.ui.only")
                .put("name", "Browser UI only")
                .put("version", "1.0.0")
                .put("runtime", "JS")
                .put("defaultEnabled", false)
                .put("maxCrashes", 1)
                .put("capabilities", JSONArray().put(PluginCapability.UI)))
            .put("browserUi", JSONArray().put(JSONObject()
                .put("id", "browser.ui.only")
                .put("sections", JSONArray().put(JSONObject().put("kind", "text").put("text", "Browser panel")))))
        val archive = ByteArrayOutputStream().also { output ->
            ZipOutputStream(output).use { zip ->
                zip.putNextEntry(ZipEntry("manifest.json"))
                zip.write(packageJson.toString().toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }.toByteArray()
        val packageFile = temporaryFolder.newFile("browser-ui-only.etap")
        packageFile.writeBytes(archive)
        val definition = EtapPackageLoader.load(packageFile)
        val host = PluginHost(
            store = MemoryPluginStateStore(),
            grantedCapabilities = PluginCapability.all - PluginCapability.UI,
            requireExplicitCapabilityGrants = true,
        )

        host.registerInstalledPackage(definition)
        host.startAll()
        host.grantCapabilities(definition.manifest.id, setOf(PluginCapability.UI))
        host.enable(definition.manifest.id, manual = true)

        val binding = EtaKernel.browserUiBindings(host).single()
        assertEquals("test.browser.ui.only", binding.ownerId)
        assertEquals("Browser panel", binding.contribution.sections.single().getString("text"))
        assertTrue(EtaKernel.isCurrentBrowserUiBinding(binding))

        host.revokeCapabilities(definition.manifest.id, setOf(PluginCapability.UI))
        assertTrue(EtaKernel.browserUiBindings(host).isEmpty())
        assertTrue(!EtaKernel.isCurrentBrowserUiBinding(binding))
        host.stopAll()
    }
}
