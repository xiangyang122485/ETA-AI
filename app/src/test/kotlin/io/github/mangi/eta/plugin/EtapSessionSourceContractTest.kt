package io.github.mangi.eta.plugin

import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Additional contract checks for package-owned, static session snapshots. */
class EtapSessionSourceContractTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun sessionSourceRejectsHostIdentityAndUnknownFields() {
        val file = archive(
            JSONObject()
                .put("sourceId", "orders")
                .put("title", "Orders")
                .put("pages", JSONArray().put("page"))
                .put("sessionId", "host-conversation-id"),
        )

        val failure = runCatching { EtapPackageLoader.load(file) }.exceptionOrNull()
        assertTrue(failure is IllegalArgumentException)
        assertTrue(failure?.message.orEmpty().contains("ETAP_PAYLOAD_FIELDS_INVALID"))
    }

    @Test
    fun sessionSourceRejectsLiveProviderFieldsEvenWithValidSnapshotPages() {
        val snapshot = JSONObject()
            .put("sourceId", "orders")
            .put("title", "Orders")
            .put("pages", JSONArray().put("page"))
        for (field in listOf("provider", "endpoint", "cursor", "updatedSince", "delete")) {
            val declaration = JSONObject(snapshot.toString()).put(field, "fixture")
            val failure = runCatching { EtapPackageLoader.load(archive(declaration)) }.exceptionOrNull()
            assertTrue("Expected rejection for $field", failure is IllegalArgumentException)
            assertTrue(failure?.message.orEmpty().contains("ETAP_PAYLOAD_FIELDS_INVALID"))
        }
    }

    @Test
    fun sessionSourceRejectsPageTitleThatExceedsCharacterLimit() {
        val file = archive(
            JSONObject()
                .put("sourceId", "orders")
                .put("title", "订单".repeat(129))
                .put("pages", JSONArray().put("page")),
        )

        val failure = runCatching { EtapPackageLoader.load(file) }.exceptionOrNull()
        assertTrue(failure is IllegalArgumentException)
        assertTrue(failure?.message.orEmpty().contains("ETAP_CONTEXT_TITLE_INVALID"))
    }

    @Test
    fun sessionSourceRejectsInvalidUtf8PageBeforeRegistration() {
        val file = temporaryFolder.newFile("${UUID.randomUUID()}.etap")
        val payload = """{"manifest":{"id":"dev.session.invalidutf8","name":"Invalid UTF8","version":"1.0.0","runtime":"V8","defaultEnabled":false,"maxCrashes":1,"capabilities":["context"]},"context":{"version":1,"sessionSources":[{"sourceId":"orders","title":"Orders","pages":["\ud800"]}]}}"""
        ZipOutputStream(FileOutputStream(file)).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(payload.toByteArray(Charsets.UTF_8))
            zip.closeEntry()
        }

        val failure = runCatching { EtapPackageLoader.load(file) }.exceptionOrNull()
        assertTrue(failure is IllegalArgumentException)
        assertTrue(failure?.message.orEmpty().contains("ETAP_CONTEXT_TEXT_INVALID_UTF8"))
    }

    @Test
    fun sessionSourceRejectsMoreThanEightSnapshotPagesBeforeRegistration() {
        val pages = JSONArray()
        repeat(9) { pages.put("page-$it") }
        val file = archive(
            JSONObject()
                .put("sourceId", "orders")
                .put("title", "Orders")
                .put("pages", pages),
        )

        val failure = runCatching { EtapPackageLoader.load(file) }.exceptionOrNull()
        assertTrue(failure is IllegalArgumentException)
        assertTrue(failure?.message.orEmpty().contains("ETAP_SESSION_SOURCE_INVALID"))
    }

    private fun archive(sessionSource: JSONObject): File {
        val file = temporaryFolder.newFile("${UUID.randomUUID()}.etap")
        val manifest = JSONObject()
            .put("id", "dev.session.contract")
            .put("name", "Session contract")
            .put("version", "1.0.0")
            .put("runtime", "JS")
            .put("defaultEnabled", false)
            .put("maxCrashes", 1)
            .put("capabilities", JSONArray().put(PluginCapability.CONTEXT))
        val payload = JSONObject()
            .put("manifest", manifest)
            .put("context", JSONObject()
                .put("version", 1)
                .put("sessionSources", JSONArray().put(sessionSource)))
        ZipOutputStream(FileOutputStream(file)).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(payload.toString().toByteArray(Charsets.UTF_8))
            zip.closeEntry()
        }
        return file
    }
}
