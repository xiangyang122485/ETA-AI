package io.github.mangi.eta.plugin

import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EtapMultimodalCapabilityTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private fun archive(capabilities: List<String>): File {
        val root = JSONObject()
            .put(
                "manifest",
                JSONObject()
                    .put("id", "eta.sample.multimodal")
                    .put("name", "Sample Multimodal")
                    .put("version", "1.0.0")
                    .put("runtime", "JS")
                    .put("capabilities", JSONArray(capabilities)),
            )
            .put(
                "tools",
                JSONArray().put(
                    JSONObject()
                        .put("name", "sample_media")
                        .put("script", "tools/sample_media.js")
                        .put("risk", PluginToolRisk.HIGH_RISK.name)
                        .put("requiredCapabilities", JSONArray(listOf(PluginCapability.MULTIMODAL_GENERATION)))
                        .put(
                            "schema",
                            JSONObject()
                                .put("type", "function")
                                .put(
                                    "function",
                                    JSONObject().put("name", "sample_media")
                                        .put("parameters", JSONObject().put("type", "object")),
                                ),
                        ),
                ),
            )
        val file = temporaryFolder.newFile("multimodal-${System.nanoTime()}.etap")
        ZipOutputStream(FileOutputStream(file)).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(root.toString().toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("tools/sample_media.js"))
            zip.write("""return JSON.stringify({ok:true,media_request:{kind:"image",url:"https://example.com/a.png"}});""".toByteArray(Charsets.UTF_8))
            zip.closeEntry()
        }
        return file
    }

    @Test
    fun `multimodal generation capability passes loader and external registration`() {
        val loaded = EtapPackageLoader.load(
            archive(listOf(PluginCapability.AGENT_TOOLS, PluginCapability.MULTIMODAL_GENERATION, PluginCapability.NETWORK)),
        )
        assertEquals(
            setOf(PluginCapability.AGENT_TOOLS, PluginCapability.MULTIMODAL_GENERATION, PluginCapability.NETWORK),
            loaded.manifest.capabilities,
        )
        assertEquals(setOf(PluginCapability.MULTIMODAL_GENERATION), loaded.tools.single().requiredCapabilities)

        val host = PluginHost(store = MemoryPluginStateStore())
        host.registerInstalledPackage(loaded)
        assertEquals(
            listOf(
                PluginHost.PluginStatus(
                    "eta.sample.multimodal",
                    PluginHost.PluginState.REGISTERED,
                    0,
                    external = true,
                ),
            ),
            host.status(),
        )
    }

    @Test
    fun `multimodal generation requires network capability`() {
        val failure = runCatching {
            EtapPackageLoader.load(
                archive(listOf(PluginCapability.AGENT_TOOLS, PluginCapability.MULTIMODAL_GENERATION)),
            )
        }.exceptionOrNull()
        assertEquals("ETAP_MULTIMODAL_CAPABILITY_PAIR_INVALID", failure?.message)
    }
}