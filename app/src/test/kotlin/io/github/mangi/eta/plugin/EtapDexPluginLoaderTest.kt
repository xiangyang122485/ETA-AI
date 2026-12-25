package io.github.mangi.eta.plugin

import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EtapDexPluginLoaderTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private fun schema(name: String): JSONObject = JSONObject()
        .put("type", "function")
        .put(
            "function",
            JSONObject().put("name", name).put("parameters", JSONObject().put("type", "object")),
        )

    private fun manifest(
        runtime: String = "DEX",
        capabilities: List<String> = listOf(PluginCapability.AGENT_TOOLS),
        entry: String? = "dex/plugin.dex",
    ): JSONObject = JSONObject()
        .put("id", "sample.dex")
        .put("name", "Sample Dex")
        .put("version", "1.0.0")
        .put("runtime", runtime)
        .apply { if (entry != null) put("entry", entry) }
        .put("capabilities", JSONArray(capabilities))

    private fun tool(name: String = "dex_echo"): JSONObject = JSONObject()
        .put("name", name)
        .put("risk", PluginToolRisk.READ_ONLY.name)
        .put("schema", schema("dex_echo"))

    private fun dexBytes(): ByteArray = ByteArray(128).also { bytes ->
        "dex\n039\u0000".toByteArray(Charsets.US_ASCII).copyInto(bytes)
    }

    private fun writePackage(
        manifestJson: JSONObject,
        tools: List<JSONObject>? = listOf(tool()),
        dex: ByteArray? = dexBytes(),
        entryName: String = "dex/plugin.dex",
        extra: Map<String, ByteArray> = emptyMap(),
    ): File {
        val file = temporaryFolder.newFile("sample-${System.nanoTime()}.etap")
        ZipOutputStream(FileOutputStream(file)).use { zip ->
            val root = JSONObject()
                .put("manifest", manifestJson)
                .put("dex", JSONObject().put("className", "com.example.DexSamplePlugin"))
            if (tools != null) root.put("tools", JSONArray(tools))
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(root.toString().toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            if (dex != null) {
                zip.putNextEntry(ZipEntry(entryName))
                zip.write(dex)
                zip.closeEntry()
            }
            extra.forEach { (name, bytes) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return file
    }

    private fun expectFailure(block: () -> Unit): String {
        val failure = runCatching(block).exceptionOrNull()
        assertNotNull("expected package validation failure", failure)
        return failure?.message.orEmpty()
    }

    @Test
    fun `trusted dex package loads with declared tool metadata and payload`() {
        val loaded = EtapPackageLoader.load(writePackage(manifest()))

        assertEquals(PluginRuntime.DEX, loaded.manifest.runtime)
        assertEquals("dex/plugin.dex", loaded.manifest.entry)
        assertEquals("com.example.DexSamplePlugin", loaded.dexClassName)
        assertEquals("dex/plugin.dex", loaded.dexEntry)
        assertTrue(loaded.dexBytes?.contentEquals(dexBytes()) == true)
        assertEquals(setOf(PluginCapability.AGENT_TOOLS), loaded.manifest.capabilities)
        assertEquals(1, loaded.tools.size)
        val tool = loaded.tools.single()
        assertEquals("dex_echo", tool.name)
        assertTrue(tool.dex)
        assertEquals(null, tool.script)
        assertEquals(PluginToolRisk.READ_ONLY, tool.risk)
    }

    @Test
    fun `dex package rejects capabilities beyond agent tools`() {
        val error = expectFailure {
            EtapPackageLoader.load(
                writePackage(manifest(capabilities = listOf(PluginCapability.AGENT_TOOLS, PluginCapability.SKILLS))),
            )
        }
        assertTrue(error.contains("ETAP_DEX_CAPABILITY_SET_INVALID"))
    }

    @Test
    fun `dex package rejects non dex entry path`() {
        val error = expectFailure {
            EtapPackageLoader.load(
                writePackage(manifest(entry = "tools/plugin.js"), entryName = "tools/plugin.js"),
            )
        }
        assertTrue(error.contains("ETAP_DEX_ENTRY_INVALID"))
    }

    @Test
    fun `dex package rejects malformed dex bytes`() {
        val error = expectFailure {
            EtapPackageLoader.load(writePackage(manifest(), dex = ByteArray(256) { 0x41 }))
        }
        assertTrue(error.contains("ETAP_DEX_BYTES_INVALID"))
    }

    @Test
    fun `dex package rejects script style tool declaration`() {
        val scriptTool = tool().put("script", "tools/echo.js")
        val error = expectFailure {
            EtapPackageLoader.load(writePackage(manifest(), tools = listOf(scriptTool)))
        }
        assertTrue(error.contains("ETAP_PAYLOAD_FIELDS_INVALID"))
    }

    @Test
    fun `js package cannot smuggle an unreferenced dex payload`() {
        val jsManifest = manifest(runtime = "JS", entry = null)
        val file = temporaryFolder.newFile("smuggle.etap")
        ZipOutputStream(FileOutputStream(file)).use { zip ->
            val scriptTool = tool().put("script", "tools/echo.js")
            val root = JSONObject()
                .put("manifest", jsManifest)
                .put("tools", JSONArray(listOf(scriptTool)))
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(root.toString().toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            for ((name, text) in listOf("tools/echo.js" to "return JSON.stringify({ok:true});", "dex/plugin.dex" to null)) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(if (text == null) dexBytes() else text.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }
        val error = expectFailure { EtapPackageLoader.load(file) }
        assertTrue(error.contains("ETAP_UNREFERENCED_ENTRY"))
    }
}