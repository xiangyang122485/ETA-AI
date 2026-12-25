package io.github.mangi.eta.plugin

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EtapPackageRepositoryQuarantineFailureTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private fun archive(): ByteArray {
        val manifest = """{"manifest":{"id":"quarantine.failure","name":"quarantine.failure","version":"1.0.0","runtime":"V8","defaultEnabled":false,"capabilities":["${PluginCapability.AGENT_TOOLS}"]},"tools":[{"name":"echo","schema":{"type":"function","function":{"name":"echo","description":"echo","parameters":{"type":"object","properties":{}}}},"script":"tools/echo.js","risk":"READ_ONLY"}]}"""
        return ByteArrayOutputStream().also { bytes ->
            ZipOutputStream(bytes).use { zip ->
                zip.putNextEntry(ZipEntry("manifest.json"))
                zip.write(manifest.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("tools/echo.js"))
                zip.write("JSON.stringify(args)".toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }.toByteArray()
    }

    @Test
    fun `quarantine callback failure leaves active package and pin untouched`() {
        val directory = temporaryFolder.newFolder("quarantine-callback-failure")
        val repository = EtapPackageRepository(directory)
        val installed = repository.install(ByteArrayInputStream(archive()))
        val packageBytes = installed.file.readBytes()
        val pin = File(directory, "${installed.file.name}.sha256")
        val pinContents = pin.readText(Charsets.US_ASCII)
        val rejected = File(directory, "${installed.file.name}.rejected")
        val failure = IllegalStateException("state cleanup failed")

        val thrown = runCatching {
            repository.quarantine(installed.file) { throw failure }
        }.exceptionOrNull()

        assertEquals(failure, thrown)
        assertTrue(installed.file.isFile)
        assertTrue(installed.file.readBytes().contentEquals(packageBytes))
        assertTrue(pin.isFile)
        assertEquals(pinContents, pin.readText(Charsets.US_ASCII))
        assertFalse(rejected.exists())
        assertTrue(repository.verifyContent(installed.file))
    }
}
