package io.github.mangi.eta.plugin

import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EtapUnsupportedTrustMetadataTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `repository demo without trust metadata still loads`() {
        val loaded = EtapPackageLoader.load(demoArchive())

        assertEquals("eta.demo.kit", loaded.manifest.id)
        assertEquals("demo_text_stats", loaded.tools.single().name)
        assertEquals("eta.demo.style-guide", loaded.skills.single().id)
        assertEquals("eta.demo.kit.reading-card", loaded.uiPages.single().id)
    }

    @Test
    fun `package root rejects unsupported trust metadata`() {
        assertTrustMetadataRejected("package root") { it }
    }

    @Test
    fun `manifest rejects unsupported trust metadata`() {
        assertTrustMetadataRejected("manifest") { it.getJSONObject("manifest") }
    }

    private fun assertTrustMetadataRejected(layer: String, target: (JSONObject) -> JSONObject) {
        val fields = listOf(
            "publisher" to JSONObject().put("id", "example.publisher"),
            "Publisher_ID" to "example.publisher",
            "signer" to "example.signer",
            "signed-by" to "example.signer",
            "signature" to JSONObject.NULL,
            "signatures" to JSONArray(),
            "SIGNATURE-ALGORITHM" to "example",
            "trust" to false,
            "trustRoot" to JSONObject(),
            "trust_schema" to JSONObject(),
            "key" to "",
            "KEYS" to JSONArray(),
            "key_id" to "example-key",
            "public-key" to "example-public-key",
            "privateKey" to "example-private-key",
            "signingKey" to JSONObject(),
            "verification_key" to JSONObject(),
            "certificate" to JSONObject.NULL,
            "certificate-chain" to JSONArray(),
            "rotation" to JSONObject(),
            "keyRotation" to JSONObject(),
            "revocation" to JSONObject(),
            "revocation_list" to JSONArray(),
            "revoked" to false,
        )
        val demo = demoArchive()
        fields.forEach { (field, value) ->
            val archive = rewriteDemoManifest(demo) { target(it).put(field, value) }
            val failure = runCatching { EtapPackageLoader.load(archive) }.exceptionOrNull()
            val context = "$layer field '$field'"
            assertTrue("$context must be rejected, got $failure", failure is IllegalArgumentException)
            assertEquals(context, "ETAP_TRUST_METADATA_UNSUPPORTED", failure?.message)
        }
    }

    private fun rewriteDemoManifest(demo: File, edit: (JSONObject) -> Unit): File {
        val archive = temporaryFolder.newFile()
        ZipFile(demo).use { source ->
            ZipOutputStream(archive.outputStream()).use { output ->
                source.entries().asSequence().forEach { entry ->
                    output.putNextEntry(ZipEntry(entry.name))
                    source.getInputStream(entry).use { input ->
                        if (entry.name == "manifest.json") {
                            val root = JSONObject(input.readBytes().toString(Charsets.UTF_8))
                            edit(root)
                            output.write(root.toString().toByteArray(Charsets.UTF_8))
                        } else {
                            input.copyTo(output)
                        }
                    }
                    output.closeEntry()
                }
            }
        }
        return archive
    }

    private fun demoArchive(): File = generateSequence(File(requireNotNull(System.getProperty("user.dir"))).canonicalFile) {
        it.parentFile
    }.map { File(it, "samples/plugins/eta-demo-kit.etap") }.firstOrNull { it.isFile }
        ?: throw AssertionError("Repository sample samples/plugins/eta-demo-kit.etap was not found")
}
