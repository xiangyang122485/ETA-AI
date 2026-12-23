package io.github.mangi.eta.plugin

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

class EtapPackageUiPageIdTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `archive rejects duplicate UI page ids`() {
        val valid = EtapPackageLoader.load(archive("page.second"))
        assertEquals(listOf("page.first", "page.second"), valid.uiPages.map { it.id })

        val failure = runCatching { EtapPackageLoader.load(archive("page.first")) }.exceptionOrNull()
        assertTrue("Expected duplicate-page rejection, got $failure", failure is IllegalArgumentException)
        assertEquals("ETAP_UI_PAGE_ID_INVALID", failure?.message)
    }

    private fun archive(secondPageId: String): File {
        val manifest = JSONObject()
            .put("id", "contract.pages")
            .put("name", "Page ID contract")
            .put("version", "1.0.0")
            .put("runtime", "JS")
            .put("capabilities", JSONArray().put(PluginCapability.UI))
        val pages = JSONArray()
            .put(page("page.first", "First page"))
            .put(page(secondPageId, "Second page"))
        val packageJson = JSONObject().put("manifest", manifest).put("uiPages", pages)
        return temporaryFolder.newFile().also { file ->
            ZipOutputStream(file.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("manifest.json"))
                zip.write(packageJson.toString().toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }
    }

    private fun page(id: String, title: String): JSONObject = JSONObject()
        .put("id", id)
        .put("title", title)
        .put("spec", JSONObject()
            .put("version", 1)
            .put("sections", JSONArray().put(JSONObject().put("kind", "text").put("text", title))))
}
