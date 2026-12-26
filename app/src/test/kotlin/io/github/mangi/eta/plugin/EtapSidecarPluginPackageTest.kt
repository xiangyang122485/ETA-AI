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
            .put("runtime", "V8")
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
            .put("config", JSONObject().put("prefix", "P:").put("retries", 2))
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
        assertEquals("P:", JSONObject(plugin.config).getString("prefix"))
        assertTrue(plugin.script.contains("setup(ctx)"))
    }

    @Test
    fun `cordis compatible sidecar preserves compat and extended timeout`() {
        val declaration = JSONObject()
            .put("id", "acme.cordis")
            .put("entry", "sidecar/echo.mjs")
            .put("compat", "cordis")
            .put("timeoutMs", 15000)
        val loaded = EtapPackageLoader.load(
            packageWith(JSONArray().put(declaration), "export function apply(ctx) {}"),
        )
        val plugin = loaded.sidecarPlugins.single()
        assertEquals("cordis", plugin.compat)
        assertEquals(15000, plugin.timeoutMs)
    }

    @Test
    fun `sidecar tool bridge builds host call proxy and requires capabilities`() {
        val manifest = JSONObject()
            .put("id", "test.sidecar.toolbridge")
            .put("name", "Sidecar Tool Bridge")
            .put("version", "1.0.0")
            .put("runtime", "V8")
            .put("defaultEnabled", false)
            .put("maxCrashes", 1)
            .put(
                "capabilities",
                JSONArray(listOf(PluginCapability.AGENT_TOOLS, PluginCapability.SIDECAR_PLUGIN)),
            )
        val sidecarPlugin = JSONObject().put("id", "acme.tools").put("entry", "sidecar/echo.mjs").put("compat", "cordis")
        val schema = JSONObject()
            .put("type", "function")
            .put("function", JSONObject()
                .put("name", "acme_echo")
                .put("description", "Echo text through sidecar")
                .put("parameters", JSONObject().put("type", "object").put("properties", JSONObject().put("text", JSONObject().put("type", "string")))))
        val sidecarTool = JSONObject()
            .put("name", "acme_echo")
            .put("plugin", "acme.tools")
            .put("tool", "cordis_echo")
            .put("schema", schema)
            .put("risk", "READ_ONLY")
        val root = JSONObject().put("manifest", manifest)
            .put("sidecarPlugins", JSONArray().put(sidecarPlugin))
            .put("sidecarTools", JSONArray().put(sidecarTool))
        val file = temporaryFolder.newFile("sidecar-bridge-${UUID.randomUUID()}.etap")
        ZipOutputStream(file.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(root.toString().toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("sidecar/echo.mjs"))
            zip.write("export function apply(ctx) {}".toByteArray(Charsets.UTF_8))
            zip.closeEntry()
        }
        val loaded = EtapPackageLoader.load(file)
        val tool = loaded.sidecarTools.single()
        assertEquals("acme_echo", tool.name)
        assertEquals(PluginToolRisk.READ_ONLY, tool.risk)
        assertTrue(tool.script.orEmpty().contains("hostCall(\"sidecar.invokePluginTool\""))
        assertTrue(tool.script.orEmpty().contains("args"))
        assertTrue(tool.script.orEmpty().contains("acme.tools"))
        assertEquals("acme_echo", JSONObject(tool.schema.toString()).getJSONObject("function").getString("name"))
    }

    @Test
    fun `sidecar tool targeting external plugin is rejected`() {
        val manifest = JSONObject()
            .put("id", "test.sidecar.badtool")
            .put("name", "Bad Tool")
            .put("version", "1.0.0")
            .put("runtime", "V8")
            .put("defaultEnabled", false)
            .put("maxCrashes", 1)
            .put(
                "capabilities",
                JSONArray(listOf(PluginCapability.AGENT_TOOLS, PluginCapability.SIDECAR_PLUGIN)),
            )
        val schema = JSONObject()
            .put("type", "function")
            .put("function", JSONObject().put("name", "bad_tool").put("parameters", JSONObject().put("type", "object")))
        val root = JSONObject().put("manifest", manifest)
            .put("sidecarPlugins", JSONArray().put(JSONObject().put("id", "acme.tools").put("entry", "sidecar/echo.mjs")))
            .put("sidecarTools", JSONArray().put(JSONObject().put("name", "bad_tool").put("plugin", "other.tools").put("tool", "x").put("schema", schema)))
        val file = temporaryFolder.newFile("sidecar-badtool-${UUID.randomUUID()}.etap")
        ZipOutputStream(file.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(root.toString().toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("sidecar/echo.mjs"))
            zip.write("export default function setup() {}".toByteArray(Charsets.UTF_8))
            zip.closeEntry()
        }
        val failure = runCatching { EtapPackageLoader.load(file) }.exceptionOrNull()
        assertTrue(failure is IllegalArgumentException)
        assertTrue(failure!!.message.orEmpty().contains("ETAP_SIDECAR_TOOL_TARGET_INVALID"))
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
            .put("runtime", "V8")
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
            config = """{"prefix":"P:"}""",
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
                "pkg__com.acme.tools__acme.echo/package.json",
                "pkg__com.acme.tools__acme.echo/index.mjs",
            ),
            files.keys,
        )
        val manifest = JSONObject(files.getValue("pkg__com.acme.tools__acme.echo/plugin.json"))
        assertEquals("acme.echo", manifest.getString("id"))
        assertEquals("com.acme.tools", manifest.getString("owner"))
        assertEquals("index.mjs", manifest.getString("entry"))
        assertEquals(listOf("acme.text"), manifest.getJSONArray("provides").let { array ->
            (0 until array.length()).map(array::getString)
        })
        assertEquals(1500, manifest.getInt("timeoutMs"))
        assertEquals("eta", manifest.getString("compat"))
        assertEquals("P:", manifest.getJSONObject("config").getString("prefix"))
        val digest = EtaSidecarPluginDeployer.digest(files)
        assertEquals(digest, EtaSidecarPluginDeployer.digest(files.toSortedMap()))
        val changed = files.toMutableMap()
        changed["pkg__com.acme.tools__acme.echo/index.mjs"] = "export default function setup() { return 1; }"
        assertNotEquals(digest, EtaSidecarPluginDeployer.digest(changed))
    }

    @Test
    fun `plugin digests isolate changed plugins for incremental reload targets`() {
        val first = EtaSidecarPluginDeployer.Bundle(
            ownerId = "com.acme.tools",
            pluginId = "acme.one",
            name = "One",
            version = "1.0.0",
            script = "export default function setup(ctx) {}",
        )
        val second = EtaSidecarPluginDeployer.Bundle(
            ownerId = "com.acme.tools",
            pluginId = "acme.two",
            name = "Two",
            version = "1.0.0",
            script = "export default function setup(ctx) {}",
        )
        val files = EtaSidecarPluginDeployer.desiredFiles(
            bundles = listOf(first, second),
            sampleManifest = """{"id":"eta.sample.text"}""",
            sampleScript = "export default function setup() {}",
        )
        val digests = EtaSidecarPluginDeployer.pluginDigests(files)
        assertEquals(setOf("eta.sample.text", "acme.one", "acme.two"), digests.keys)
        val changed = files.toMutableMap()
        changed["pkg__com.acme.tools__acme.one/index.mjs"] = "export default function setup() { return 1; }"
        val next = EtaSidecarPluginDeployer.pluginDigests(changed)
        assertEquals(listOf("acme.one"), EtaSidecarPluginDeployer.changedPluginIds(digests, next))
        assertEquals(listOf("acme.two"), EtaSidecarPluginDeployer.changedPluginIds(digests, digests - "acme.two"))
        assertEquals(emptyList<String>(), EtaSidecarPluginDeployer.changedPluginIds(digests, digests))
    }

    @Test
    fun `multi file sidecar bundle loads entry, helper modules and preserves relative layout`() {
        val manifest = JSONObject()
            .put("id", "test.sidecar.bundle")
            .put("name", "Bundle")
            .put("version", "1.0.0")
            .put("runtime", "V8")
            .put("defaultEnabled", false)
            .put("maxCrashes", 1)
            .put("capabilities", JSONArray(listOf(PluginCapability.SIDECAR_PLUGIN)))
        val declaration = JSONObject()
            .put("id", "acme.bundle")
            .put("entry", "sidecar/acme/lib/index.js")
            .put("compat", "cordis")
        val root = JSONObject().put("manifest", manifest).put("sidecarPlugins", JSONArray().put(declaration))
        val file = temporaryFolder.newFile("sidecar-bundle-${UUID.randomUUID()}.etap")
        ZipOutputStream(file.outputStream()).use { zip ->
            fun put(path: String, text: String) {
                zip.putNextEntry(ZipEntry(path))
                zip.write(text.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
            put("manifest.json", root.toString())
            put("sidecar/acme/lib/index.js", "import { helper } from './helper.js'; export function apply(ctx) { helper(ctx); }")
            put("sidecar/acme/lib/helper.js", "export function helper(ctx) {}")
        }
        val loaded = EtapPackageLoader.load(file)
        val plugin = loaded.sidecarPlugins.single()
        assertEquals("lib/index.js", plugin.entry)
        assertEquals(setOf("lib/index.js", "lib/helper.js"), plugin.files.keys)
        assertTrue(plugin.script.contains("export function apply(ctx)"))
        assertEquals(plugin.files.getValue("lib/index.js"), plugin.script)
        assertTrue(plugin.files.getValue("lib/helper.js").contains("export function helper"))
    }

    @Test
    fun `deployer writes nested module files and package type for multi file bundle`() {
        val bundle = EtaSidecarPluginDeployer.Bundle(
            ownerId = "com.acme.bundle",
            pluginId = "acme.bundle",
            name = "Acme Bundle",
            version = "1.0.0",
            script = "export function apply(ctx) {}",
            compat = "cordis",
            entry = "lib/index.js",
            files = mapOf(
                "lib/index.js" to "export function apply(ctx) {}",
                "lib/helper.mjs" to "export const value = 1;",
            ),
        )
        val files = EtaSidecarPluginDeployer.desiredFiles(listOf(bundle), "{}", "export default function setup() {}")
        val folder = "pkg__com.acme.bundle__acme.bundle"
        assertTrue("$folder/package.json" in files)
        assertTrue("$folder/plugin.json" in files)
        assertEquals("export function apply(ctx) {}", files["$folder/lib/index.js"])
        assertEquals("export const value = 1;", files["$folder/lib/helper.mjs"])
        val manifest = JSONObject(files.getValue("$folder/plugin.json"))
        assertEquals("lib/index.js", manifest.getString("entry"))
        assertEquals("cordis", manifest.getString("compat"))
        val rejectsTraversal = bundle.copy(entry = "../escape.js", files = mapOf("../escape.js" to "x"))
        val rejected = EtaSidecarPluginDeployer.desiredFiles(listOf(rejectsTraversal), "{}", "export default function setup() {}")
        assertFalse(rejected.keys.any { it.contains("escape.js") })
    }

    @Test
    fun `sidecar plugin config must be a bounded json object`() {
        val badDeclaration = JSONObject()
            .put("id", "acme.echo")
            .put("entry", "sidecar/echo.mjs")
            .put("config", JSONArray(listOf("not", "an", "object")))
        val failure = runCatching {
            EtapPackageLoader.load(
                packageWith(JSONArray().put(badDeclaration), "export default function setup() {}"),
            )
        }.exceptionOrNull()
        assertTrue(failure is IllegalArgumentException)
        assertTrue(failure!!.message.orEmpty().contains("ETAP_SIDECAR_PLUGIN_CONFIG_INVALID"))
        val oversized = JSONObject()
        oversized.put("big", "x".repeat(EtapPackageLoader.MAX_SIDECAR_CONFIG_BYTES))
        val tooLarge = JSONObject()
            .put("id", "acme.echo")
            .put("entry", "sidecar/echo.mjs")
            .put("config", oversized)
        val oversizedFailure = runCatching {
            EtapPackageLoader.load(
                packageWith(JSONArray().put(tooLarge), "export default function setup() {}"),
            )
        }.exceptionOrNull()
        assertTrue(oversizedFailure is IllegalArgumentException)
        assertTrue(oversizedFailure!!.message.orEmpty().contains("ETAP_SIDECAR_PLUGIN_CONFIG_INVALID"))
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