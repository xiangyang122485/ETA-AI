package io.github.mangi.eta.plugin

import java.io.File
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class EtapSidecarPluginPackageTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private fun packageWith(sidecarPlugins: JSONArray, entryContent: String, entryPath: String = "sidecar/echo.mjs"): File {
        val file = temporaryFolder.newFile("sidecar-${UUID.randomUUID()}.etap")
        val manifest = JSONObject()
            .put("id", "test.sidecar.sender")
            .put("name", "Sidecar Sender")
            .put("version", "1.2.0")
            .put("runtime", "JS")
            .put("defaultEnabled", false)
            .put("maxCrashes", 1)
            .put("capabilities", JSONArray(listOf(PluginCapability.SIDECAR_PLUGIN)))
        val root = JSONObject().put("manifest", manifest).put("sidecarPlugins", sidecarPlugins)
        ZipOutputStream(file.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(root.toString().toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            zip.putNextEntry(ZipEntry(entryPath))
            zip.write(entryContent.toByteArray(Charsets.UTF_8))
            zip.closeEntry()
        }
        return file
    }

    @Test
    fun `sidecarPlugins declaration loads script with services and timeout`() {
        val declaration = JSONObject()
            .put("id", "acme.echo")
            .put("entry", "sidecar/echo.mjs")
            .put("provides", JSONArray(listOf("acme.text")))
            .put("requires", JSONArray(listOf("eta.base")))
            .put("timeoutMs", 1200)
        val loaded = EtapPackageLoader.load(
            packageWith(JSONArray().put(declaration), "export default function setup(ctx) {}"),
        )
        assertEquals(1, loaded.sidecarPlugins.size)
        val plugin = loaded.sidecarPlugins.single()
        assertEquals("acme.echo", plugin.id)
        assertEquals(listOf("acme.text"), plugin.provides)
        assertEquals(listOf("eta.base"), plugin.requires)
        assertEquals(1200, plugin.timeoutMs)
        assertTrue(plugin.script.contains("setup(ctx)"))
    }

    @Test
    fun `sidecar plugin entry outside sidecar directory is rejected`() {
        val declaration = JSONObject()
            .put("id", "acme.echo")
            .put("entry", "tools/echo.mjs")
        val file = packageWith(JSONArray().put(declaration), "export default function setup() {}", "tools/echo.mjs")
        assertThrows(IllegalArgumentException::class.java) { EtapPackageLoader.load(file) }
    }

    @Test
    fun `sidecar capability without plugin payload is rejected`() {
        val manifest = JSONObject()
            .put("id", "test.sidecar.empty")
            .put("name", "Empty")
            .put("version", "1.0.0")
            .put("runtime", "JS")
            .put("defaultEnabled", false)
            .put("maxCrashes", 1)
            .put("capabilities", JSONArray(listOf(PluginCapability.SIDECAR_PLUGIN)))
        val file = temporaryFolder.newFile("sidecar-empty-${UUID.randomUUID()}.etap")
        ZipOutputStream(file.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(JSONObject().put("manifest", manifest).toString().toByteArray(Charsets.UTF_8))
            zip.closeEntry()
        }
        val failure = runCatching { EtapPackageLoader.load(file) }.exceptionOrNull()
        assertTrue(failure is IllegalArgumentException)
        assertTrue(failure!!.message.orEmpty().contains("ETAP_CAPABILITY_PAYLOAD_MISMATCH"))
    }

    @Test
    fun `deployer writes sample and namespaced plugin folders deterministically`() {
        val bundle = EtaSidecarPluginDeployer.Bundle(
            ownerId = "com.acme.tools",
            pluginId = "acme.echo",
            name = "Acme Echo",
            version = "2.0.0",
            script = "export default function setup(ctx) {}",
            provides = listOf("acme.text"),
            requires = listOf("eta.sample.text"),
            timeoutMs = 1500,
        )
        val invalid = bundle.copy(ownerId = "Bad Owner", pluginId = "bad.plugin")
        val files = EtaSidecarPluginDeployer.desiredFiles(
            bundles = listOf(bundle, invalid),
            sampleManifest = """{"id":"eta.sample.text"}""",
            sampleScript = "export default function setup() {}",
        )
        assertEquals(
            setOf(
                "eta.sample.text/plugin.json",
                "eta.sample.text/index.mjs",
                "pkg__com.acme.tools__acme.echo/plugin.json",
                "pkg__com.acme.tools__acme.echo/index.mjs",
            ),
            files.keys,
        )
        val manifest = JSONObject(files.getValue("pkg__com.acme.tools__acme.echo/plugin.json"))
        assertEquals("acme.echo", manifest.getString("id"))
        assertEquals("index.mjs", manifest.getString("entry"))
        assertEquals(listOf("acme.text"), manifest.getJSONArray("provides").let { array ->
            (0 until array.length()).map(array::getString)
        })
        assertEquals(1500, manifest.getInt("timeoutMs"))
        val digest = EtaSidecarPluginDeployer.digest(files)
        assertEquals(digest, EtaSidecarPluginDeployer.digest(files.toSortedMap()))
        val changed = files.toMutableMap()
        changed["pkg__com.acme.tools__acme.echo/index.mjs"] = "export default function setup() { return 1; }"
        assertNotEquals(digest, EtaSidecarPluginDeployer.digest(changed))
    }

    @Test
    fun `deployer skips duplicate plugin ids and caps total plugins`() {
        val bundles = (0 until 40).map { index ->
            EtaSidecarPluginDeployer.Bundle(
                ownerId = "com.acme.owner",
                pluginId = "acme.plugin.${index.toString().padStart(2, '0')}",
                name = "Plugin $index",
                version = "1.0.0",
                script = "export default function setup() {}",
            )
        } + EtaSidecarPluginDeployer.Bundle(
            ownerId = "com.acme.zzother",
            pluginId = "acme.plugin.00",
            name = "Duplicate",
            version = "1.0.0",
            script = "export default function setup() {}",
        )
        val files = EtaSidecarPluginDeployer.desiredFiles(bundles, "{}", "export default function setup() {}")
        val folders = files.keys.map { it.substringBefore('/') }.toSet()
        assertEquals(EtaSidecarPluginDeployer.MAX_DEPLOYED_PLUGINS, folders.size)
        assertTrue("eta.sample.text" in folders)
        assertFalse("pkg__com.acme.zzother__acme.plugin.00" in folders)
        assertTrue("pkg__com.acme.owner__acme.plugin.00" in folders)
    }
}