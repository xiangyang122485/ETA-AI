package io.github.mangi.eta.plugin

import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EtapExecutionBackendCommandDeclarationTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun commandDeclarationIsRejectedEvenWithTerminalCapability() {
        val archive = archive(command = true, terminal = true)
        assertCommandUnsupported { EtapPackageLoader.load(archive) }
    }

    @Test
    fun commandDeclarationWithoutTerminalGetsTheSameDiagnostic() {
        val archive = archive(command = true, terminal = false)
        assertCommandUnsupported { EtapPackageLoader.load(archive) }
    }

    @Test
    fun fileOnlyDeclarationLoadsAndPassesRevalidation() {
        val loaded = EtapPackageLoader.load(archive(command = false, terminal = false))
        EtapPackageLoader.validateLoadedPackage(loaded)

        assertEquals(setOf(PluginCapability.EXECUTION_BACKEND, PluginCapability.FILES), loaded.manifest.capabilities)
        val backend = loaded.executionBackends.single()
        assertEquals("fixture.backend", backend.backendId)
        assertEquals(setOf("read"), backend.fileOperations)
        assertFalse(backend.command)
    }

    @Test
    fun loadedPackageRevalidationRejectsCommandDeclaration() {
        val loaded = EtapPackageLoader.load(archive(command = false, terminal = false))
        val backend = loaded.executionBackends.single().copy(command = true)

        assertCommandUnsupported {
            EtapPackageLoader.validateLoadedPackage(loaded.copy(executionBackends = listOf(backend)))
        }
    }

    private fun assertCommandUnsupported(block: () -> Unit) {
        val failure = runCatching(block).exceptionOrNull() as? IllegalArgumentException
        assertEquals("ETAP_EXECUTION_BACKEND_COMMAND_UNSUPPORTED", failure?.message)
    }

    private fun archive(command: Boolean, terminal: Boolean): File {
        val capabilities = JSONArray().put(PluginCapability.EXECUTION_BACKEND).put(PluginCapability.FILES)
        if (terminal) capabilities.put(PluginCapability.TERMINAL)
        val manifest = JSONObject()
            .put("id", "dev.backend.command.fixture")
            .put("name", "Backend declaration fixture")
            .put("version", "1.0.0")
            .put("runtime", "JS")
            .put("defaultEnabled", false)
            .put("maxCrashes", 1)
            .put("capabilities", capabilities)
        val backend = JSONObject()
            .put("backendId", "fixture.backend")
            .put("label", "Fixture backend")
            .put("aliases", JSONArray().put("fixture"))
            .put("workspace", true)
            .put("fileOperations", JSONArray().put("read"))
            .put("command", command)
        val payload = JSONObject()
            .put("manifest", manifest)
            .put("executionBackends", JSONArray().put(backend))
        return temporaryFolder.newFile("fixture.etap").also { file ->
            ZipOutputStream(file.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("manifest.json"))
                zip.write(payload.toString().toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }
    }
}
