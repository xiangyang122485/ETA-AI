package io.github.mangi.eta.plugin

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DshCorpusCompatTest {
    private fun repoRoot(): File {
        var cursor: File? = File("").absoluteFile
        while (cursor != null) {
            if (File(cursor, "integrations/dsh-corpus").isDirectory) return cursor
            cursor = cursor.parentFile
        }
        error("repository root with integrations/dsh-corpus not found")
    }

    private fun zipDirectory(directory: File): ByteArray {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            directory.walkTopDown().filter { it.isFile }.forEach { file ->
                val relative = file.relativeTo(directory).path.replace(File.separatorChar, '/')
                zip.putNextEntry(ZipEntry("package/$relative"))
                zip.write(file.readBytes())
                zip.closeEntry()
            }
        }
        return output.toByteArray()
    }

    private fun entriesOf(bytes: ByteArray): Map<String, String> {
        val entries = LinkedHashMap<String, String>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (!entry.isDirectory) entries[entry.name] = zip.readBytes().toString(Charsets.UTF_8)
            }
        }
        return entries
    }

    @Test
    fun `real dsh corpus packages convert with entries and cordis patch config`() {
        val corpusRoot = File(repoRoot(), "integrations/dsh-corpus")
        val samples = listOf("tool-esm", "service-cjs", "config-patch")
        for (sample in samples) {
            val conversion = DshPackageCompat.convertIfNeeded(zipDirectory(File(corpusRoot, sample)))
            assertTrue("$sample should convert", conversion.converted)
            assertTrue("$sample should embed sidecar", conversion.sidecarEmbedded)
        }

        val toolEntries = entriesOf(DshPackageCompat.convertIfNeeded(zipDirectory(File(corpusRoot, "tool-esm"))).bytes)
        assertTrue(toolEntries.containsKey("sidecar/module/lib/index.js"))
        assertTrue(toolEntries.getValue("sidecar/module/lib/index.js").contains("defineTool"))
        val toolPlugin = JSONObject(toolEntries.getValue("manifest.json")).getJSONArray("sidecarPlugins").getJSONObject(0)
        assertEquals("sidecar/module/lib/index.js", toolPlugin.getString("entry"))
        assertEquals("cordis", toolPlugin.getString("compat"))
        assertFalse(toolPlugin.has("config"))
        assertFalse(toolPlugin.has("requires"))

        val cjsEntries = entriesOf(DshPackageCompat.convertIfNeeded(zipDirectory(File(corpusRoot, "service-cjs"))).bytes)
        val cjsPlugin = JSONObject(cjsEntries.getValue("manifest.json")).getJSONArray("sidecarPlugins").getJSONObject(0)
        assertEquals("sidecar/module/lib/index.cjs", cjsPlugin.getString("entry"))
        assertTrue(cjsEntries.containsKey("sidecar/module/lib/index.cjs"))

        val patchEntries = entriesOf(DshPackageCompat.convertIfNeeded(zipDirectory(File(corpusRoot, "config-patch"))).bytes)
        val patchPlugin = JSONObject(patchEntries.getValue("manifest.json")).getJSONArray("sidecarPlugins").getJSONObject(0)
        val config = patchPlugin.getJSONObject("config")
        assertEquals("/tmp/corpus-default", config.getString("workspace"))
        assertEquals(5, config.getInt("maxDepth"))
        assertEquals(2, config.getInt("retries"))
        assertEquals("safe", config.getString("mode"))
        assertTrue(config.getBoolean("enabled"))
        assertEquals(listOf("alpha", "beta"), config.getJSONArray("tags").let { array ->
            (0 until array.length()).map(array::getString)
        })
        assertFalse(patchPlugin.has("requires"))
    }

    @Test
    fun `bundle patch uses declared custom path and skips js expressions`() {
        val script = "export function apply(ctx) { ctx.tools.register({ name: 'x', execute() { return {}; } }); }"
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            fun put(name: String, text: String) {
                zip.putNextEntry(ZipEntry(name)); zip.write(text.toByteArray(Charsets.UTF_8)); zip.closeEntry()
            }
            put("package/package.json", """{"name":"demo-patch","version":"1.0.0","main":"lib/index.js","dsh":{"bundle":{"patch":"./dsh/cordis.patch.yml"}}}""")
            put("package/lib/index.js", script)
            put("package/dsh/cordis.patch.yml", """
                - insert:
                  - id: demo-patch
                    name: demo-patch
                    config:
                      workspace: !!js process.cwd()
                      retries: 4
                      nested:
                        enabled: false
                        label: "nested mode"
            """.trimIndent())
        }
        val conversion = DshPackageCompat.convertIfNeeded(output.toByteArray())
        assertTrue(conversion.converted)
        val plugin = JSONObject(entriesOf(conversion.bytes).getValue("manifest.json"))
            .getJSONArray("sidecarPlugins").getJSONObject(0)
        val config = plugin.getJSONObject("config")
        assertNotNull(config)
        assertFalse(config.has("workspace"))
        assertEquals(4, config.getInt("retries"))
        val nested = config.getJSONObject("nested")
        assertEquals(false, nested.getBoolean("enabled"))
        assertEquals("nested mode", nested.getString("label"))
    }
}
