package io.github.mangi.eta.plugin

import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EtapUiAstBoundaryRegressionTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `real repository package remains loadable`() {
        val loaded = EtapPackageLoader.load(samplePackage())
        assertEquals("eta.demo.kit.reading-card", loaded.uiPages.single().id)
        assertTrue(loaded.uiPages.single().resolvedSections().single().getString("text").isNotBlank())
    }

    @Test
    fun `loader rejects unknown nodes fields nested payloads large text duplicate keys and missing features`() {
        val cases = listOf<(JSONObject) -> Unit>(
            { manifest -> pageSpec(manifest).getJSONArray("sections").put(JSONObject().put("kind", "unknown")) },
            { manifest -> pageSpec(manifest).getJSONArray("sections").put(
                JSONObject().put("kind", "text").put("text", "text").put("extra", true),
            ) },
            { manifest -> pageSpec(manifest).put("unknown", true) },
            { manifest -> pageSpec(manifest).getJSONArray("sections")
                .put(JSONObject().put("kind", "text").put("key", "duplicate.section").put("text", "x"))
                .put(JSONObject().put("kind", "text").put("key", "duplicate.section").put("text", "y")) },
            { manifest -> pageSpec(manifest).getJSONArray("sections").put(
                JSONObject().put("kind", "text").put("text", "x".repeat(EtapPackageLoader.MAX_UI_TEXT_LENGTH + 1)),
            ) },
            { manifest -> pageSpec(manifest).getJSONArray("sections").put(
                JSONObject().put("kind", "button").put("feature", "unknown.feature"),
            ) },
        )
        cases.forEach { mutate ->
            val manifest = sampleManifest()
            mutate(manifest)
            assertTrue(runCatching { EtapPackageLoader.load(packageWithManifest(manifest.toString())) }.isFailure)
        }

        val depth = EtapPackageLoader.MAX_JSON_DEPTH + 1
        val nestedValue = "{\"nested\":".repeat(depth) + "null" + "}".repeat(depth)
        val deeplyNested = sampleManifest().toString().replace("\"version\":1", "\"version\":$nestedValue")
        assertTrue(runCatching { EtapPackageLoader.load(packageWithManifest(deeplyNested)) }.isFailure)
        val duplicateKey = sampleManifest().toString().replace(
            "\"version\":1",
            "\"version\":1,\"version\":1",
        )
        assertTrue(runCatching { EtapPackageLoader.load(packageWithManifest(duplicateKey)) }.isFailure)
    }

    @Test
    fun `loaded package revalidation rejects mutated AST and illegal feature references`() {
        val loaded = EtapPackageLoader.load(samplePackage())
        val page = loaded.uiPages.single()
        val unknownNode = JSONObject(page.spec.toString())
            .put("sections", JSONArray().put(JSONObject().put("kind", "group")))
        assertTrue(runCatching {
            EtapPackageLoader.validateLoadedPackage(loaded.copy(uiPages = listOf(page.copy(spec = unknownNode))))
        }.isFailure)

        val badReference = JSONObject(page.spec.toString())
            .put("sections", JSONArray().put(JSONObject().put("kind", "button").put("feature", "missing.feature")))
        assertTrue(runCatching {
            EtapPackageLoader.validateLoadedPackage(loaded.copy(uiPages = listOf(page.copy(spec = badReference))))
        }.isFailure)

        val badType = JSONObject(page.spec.toString())
            .put("sections", JSONArray().put(JSONObject().put("kind", "text").put("key", 7).put("text", "valid")))
        assertTrue(runCatching {
            EtapPackageLoader.validateLoadedPackage(loaded.copy(uiPages = listOf(page.copy(spec = badType))))
        }.isFailure)
    }

    private fun pageSpec(manifest: JSONObject): JSONObject = manifest.getJSONArray("uiPages")
        .getJSONObject(0).getJSONObject("spec")

    private fun sampleManifest(): JSONObject {
        ZipInputStream(samplePackage().inputStream()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: error("manifest.json missing")
                if (entry.name == "manifest.json") return JSONObject(zip.readBytes().toString(Charsets.UTF_8))
            }
        }
    }

    private fun samplePackage(): File {
        var candidate = File(requireNotNull(System.getProperty("user.dir"))).canonicalFile
        repeat(8) {
            val file = File(candidate, "samples/plugins/eta-demo-kit.etap")
            if (file.isFile) return file
            candidate = candidate.parentFile ?: error("sample ETAP package not found")
        }
        error("sample ETAP package not found")
    }

    private fun packageWithManifest(manifest: String): File {
        val output = ByteArrayOutputStream()
        ZipInputStream(samplePackage().inputStream()).use { input ->
            ZipOutputStream(output).use { zip ->
                while (true) {
                    val entry = input.nextEntry ?: break
                    zip.putNextEntry(ZipEntry(entry.name))
                    if (entry.name == "manifest.json") zip.write(manifest.toByteArray(Charsets.UTF_8))
                    else zip.write(input.readBytes())
                    zip.closeEntry()
                }
            }
        }
        return temporaryFolder.newFile("ui-ast-${UUID.randomUUID()}.etap").apply {
            writeBytes(output.toByteArray())
        }
    }
}
