package io.github.mangi.eta.plugin

import java.io.File
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class EtapRuntimeQuotaTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private fun archive(runtime: String, script: String, storedScript: Boolean = false): File {
        val manifest = JSONObject()
            .put("id", "test.quota")
            .put("name", "Quota")
            .put("version", "1.0.0")
            .put("runtime", runtime)
            .put("defaultEnabled", false)
            .put("maxCrashes", 1)
            .put("capabilities", JSONArray().put(PluginCapability.AGENT_TOOLS))
        val descriptor = JSONObject()
            .put("name", "echo")
            .put("script", "tools/echo.js")
            .put(
                "schema",
                JSONObject()
                    .put("type", "function")
                    .put(
                        "function",
                        JSONObject()
                            .put("name", "echo")
                            .put("parameters", JSONObject().put("type", "object")),
                    ),
            )
        val packageJson = JSONObject()
            .put("manifest", manifest)
            .put("tools", JSONArray().put(descriptor))
        val file = temporaryFolder.newFile("quota-${System.nanoTime()}.etap")
        ZipOutputStream(file.outputStream()).use { zip ->
            fun put(name: String, bytes: ByteArray, stored: Boolean) {
                val entry = ZipEntry(name)
                if (stored) {
                    entry.method = ZipEntry.STORED
                    entry.size = bytes.size.toLong()
                    entry.compressedSize = bytes.size.toLong()
                    entry.crc = CRC32().apply { update(bytes) }.value
                }
                zip.putNextEntry(entry)
                zip.write(bytes)
                zip.closeEntry()
            }
            put("manifest.json", packageJson.toString().toByteArray(Charsets.UTF_8), false)
            put("tools/echo.js", script.toByteArray(Charsets.UTF_8), storedScript)
        }
        return file
    }

    @Test
    fun v8AcceptsScriptAboveLegacyLimit() {
        val script = "JSON.stringify(args)" + " ".repeat(128 * 1024)
        val loaded = EtapPackageLoader.load(archive("V8", script))
        assertEquals(PluginRuntime.V8, loaded.manifest.runtime)
        assertTrue(loaded.tools.single().script!!.length > 128 * 1024)
    }

    @Test
    fun v8AcceptsArchiveAboveLegacyArchiveLimit() {
        val script = "/*" + "x".repeat(4_180_000) + "*/ JSON.stringify(args)"
        val file = archive("V8", script, storedScript = true)
        assertTrue(file.length() > 4L * 1024 * 1024)
        val loaded = EtapPackageLoader.load(file)
        assertEquals(PluginRuntime.V8, loaded.manifest.runtime)
        assertTrue(loaded.tools.single().script!!.length > 3_000_000)
    }

    @Test
    fun v8RejectsScriptAboveV8Limit() {
        val script = " ".repeat(EtapRuntimeQuotas.V8.maxScriptBytes + 1)
        val failure = runCatching { EtapPackageLoader.load(archive("V8", script)) }.exceptionOrNull()
        assertEquals("ETAP_ENTRY_TOO_LARGE", failure?.message)
    }

    @Test
    fun legacyRuntimeNamesAreRejected() {
        val jsFailure = runCatching { EtapPackageLoader.load(archive("JS", "JSON.stringify(args)")) }.exceptionOrNull()
        assertTrue(jsFailure?.message.orEmpty().contains("unknown runtime"))
        val legacyFailure = runCatching {
            PluginManifest.fromJson(
                JSONObject()
                    .put("id", "test.alias")
                    .put("name", "Alias")
                    .put("version", "1.0.0")
                    .put("runtime", "QUICKJS"),
            )
        }.exceptionOrNull()
        assertTrue(legacyFailure?.message.orEmpty().contains("unknown runtime"))
    }

    @Test
    fun packageLimitsAreLayered() {
        assertEquals(32L * 1024 * 1024, EtapRuntimeQuotas.V8.maxArchiveBytes)
        assertEquals(64 * 1024 * 1024, EtapRuntimeQuotas.V8.maxExpandedBytes)
        assertEquals(4 * 1024 * 1024, EtapRuntimeQuotas.V8.maxScriptBytes)
        assertEquals(256, EtapRuntimeQuotas.V8.maxEntries)
        assertTrue(EtapRuntimeQuotas.V8.maxScriptBytes < EtapRuntimeQuotas.V8.maxExpandedBytes)
    }

}
