package io.github.mangi.eta.ui.screens.plugins

import io.github.mangi.eta.plugin.EtapRegistryCandidate
import io.github.mangi.eta.plugin.EtapRegistrySource
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EtapRegistryImportGateTest {
    private fun archive(id: String = "demo.plugin", version: String = "1.2.3"): ByteArray {
        val manifest = """{"manifest":{"id":"$id","name":"Demo","version":"$version","runtime":"JS","defaultEnabled":false,"capabilities":["context"]},"context":{"version":1,"sources":[{"sourceId":"about","title":"About","text":"demo"}]}}"""
        return ByteArrayOutputStream().also { output ->
            ZipOutputStream(output).use { zip ->
                zip.putNextEntry(ZipEntry("manifest.json"))
                zip.write(manifest.toByteArray())
                zip.closeEntry()
            }
        }.toByteArray()
    }

    private fun candidate(bytes: ByteArray = archive(), id: String = "demo.plugin"): EtapRegistryCandidate =
        EtapRegistryCandidate(id, "Demo", "1.2.3", sha256(bytes), EtapRegistrySource("local", "content://catalog/demo.etap", "test"))

    @Test
    fun `matching selected candidate creates a confirmation request bound to exact bytes`() {
        val bytes = archive()
        val request = createEtapRegistryImportRequest(candidate(bytes), bytes)
        assertEquals("demo.plugin", request.candidate.pluginId)
        assertTrue(request.archiveBytes.contentEquals(bytes))
        assertFalse(request.archiveBytes === bytes)
        var installedBytes: ByteArray? = null
        confirmEtapRegistryImport(request, request) { installedBytes = it; "ok" }
        assertTrue(installedBytes!!.contentEquals(bytes))
    }

    @Test
    fun `preflight failure does not produce confirmation request`() {
        val bytes = archive()
        val badDigest = candidate(bytes).copy(archiveDigest = "0".repeat(64))
        val wrongId = candidate(bytes, id = "other.plugin")
        val wrongVersion = candidate(bytes).copy(version = "4.5.6")
        assertFalse(runCatching { createEtapRegistryImportRequest(badDigest, bytes) }.isSuccess)
        assertFalse(runCatching { createEtapRegistryImportRequest(wrongId, bytes) }.isSuccess)
        assertFalse(runCatching { createEtapRegistryImportRequest(wrongVersion, bytes) }.isSuccess)
        var installCalls = 0
        val validRequest = createEtapRegistryImportRequest(candidate(bytes), bytes)
        assertFalse(runCatching {
            confirmEtapRegistryImport(validRequest, null) { installCalls++; it }
        }.isSuccess)
        assertEquals(0, installCalls)
    }

    @Test
    fun `bad manifest version never calls install callback`() {
        val bytes = archive(version = "9.9.9")
        var called = false
        assertTrue(runCatching {
            installEtapRegistryCandidate(bytes, candidate(bytes)) { called = true }
        }.isFailure)
        assertFalse(called)
    }

    @Test
    fun `archive snapshot rejects bytes beyond loader limit`() {
        val stream = ByteArrayInputStream(ByteArray(io.github.mangi.eta.plugin.EtapPackageLoader.MAX_ARCHIVE_BYTES.toInt() + 1))
        assertFalse(runCatching { readEtapArchiveSnapshot(stream) }.isSuccess)
    }

    private fun sha256(bytes: ByteArray): String = java.security.MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
