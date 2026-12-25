package io.github.mangi.eta.plugin

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DshPackageCompatTest {
    private fun zip(vararg entries: Pair<String, String>): ByteArray {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            entries.forEach { (name, text) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(text.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }
        return output.toByteArray()
    }

    @Test
    fun `single entry cordis plugin is embedded as compatible sidecar module`() {
        val script = "export const name = 'demo';\n" +
            "export function apply(ctx) { ctx.tools.register({ name: 'demo_tool', execute() { return {}; } }); }"
        val source = zip(
            "package/package.json" to """{"name":"demo-dsh-plugin","version":"1.0.0","main":"lib/index.js","dsh":{"bundle":{}}}""",
            "package/lib/index.js" to script,
        )
        val conversion = DshPackageCompat.convertIfNeeded(source)
        assertTrue(conversion.converted)
        assertTrue(conversion.sidecarEmbedded)
        val entries = LinkedHashMap<String, String>()
        ZipInputStream(ByteArrayInputStream(conversion.bytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                entries[entry.name] = zip.readBytes().toString(Charsets.UTF_8)
            }
        }
        assertTrue(entries.keys.contains("sidecar/module.mjs"))
        val etap = JSONObject(entries.getValue("manifest.json"))
        val manifest = etap.getJSONObject("manifest")
        assertEquals("dsh.demo-dsh-plugin", manifest.getString("id"))
        assertTrue(manifest.getJSONArray("capabilities").toString().contains(PluginCapability.SIDECAR_PLUGIN))
        val plugin = etap.getJSONArray("sidecarPlugins").getJSONObject(0)
        assertEquals("dsh.demo-dsh-plugin.cordis", plugin.getString("id"))
        assertEquals("sidecar/module.mjs", plugin.getString("entry"))
        assertEquals("cordis", plugin.getString("compat"))
        assertEquals(EtapPackageLoader.MAX_SIDECAR_TIMEOUT_MS, plugin.getInt("timeoutMs"))
        // 转换后的 ETAP 必须通过加载器，侧车插件脚本和权限能力一起生效。
        val file = java.io.File.createTempFile("dsh-compat-", ".etap")
        try {
            file.writeBytes(conversion.bytes)
            val loaded = EtapPackageLoader.load(file)
            assertEquals("cordis", loaded.sidecarPlugins.single().compat)
            assertTrue(loaded.sidecarPlugins.single().script.contains("apply(ctx)"))
        } finally {
            file.delete()
        }
    }

    @Test
    fun `declarative dsh plugin without cordis entry stays skills only`() {
        val source = zip(
            "package.json" to """{"name":"skills-only-dsh","version":"1.0.0","keywords":["dsh-plugin"]}""",
            "skills/demo/SKILL.md" to "---\nname: demo\ndescription: Demo skill\n---\nUse the demo skill.",
        )
        val conversion = DshPackageCompat.convertIfNeeded(source)
        assertTrue(conversion.converted)
        assertFalse(conversion.sidecarEmbedded)
        assertEquals(1, conversion.skillCount)
        val entries = LinkedHashMap<String, String>()
        ZipInputStream(ByteArrayInputStream(conversion.bytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                entries[entry.name] = zip.readBytes().toString(Charsets.UTF_8)
            }
        }
        assertFalse(entries.keys.contains("sidecar/module.mjs"))
        assertFalse(entries.getValue("manifest.json").contains("sidecarPlugins"))
    }
}
