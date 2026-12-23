package io.github.mangi.eta.plugin

import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EtapExecutionBackendPackageFlowTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun realArchiveRegistersBackendAndConsumerRejectsItAfterDisable() {
        val definition = EtapPackageLoader.load(archive())
        assertEquals(1, definition.executionBackends.size)
        assertEquals("fixture.backend", definition.executionBackends.single().backendId)

        val host = PluginHost(
            store = MemoryPluginStateStore(),
            grantedCapabilities = setOf(
                PluginCapability.EXECUTION_BACKEND,
                PluginCapability.FILES,
            ),
            requireExplicitCapabilityGrants = true,
            executionBackendExecutorFactory = { _, _, declaration ->
                EtapExecutionBackendExecutor { request ->
                    EtapExecutionBackendResult.Success(
                        "${declaration.backendId}:${request.operation ?: "command"}:${request.relativePath ?: request.command}",
                    )
                }
            },
        )
        host.registerInstalledPackage(definition)
        val beforeGrant = host.executeExecutionBackend("fixture.backend", request("read"))
        assertEquals("BACKEND_UNAVAILABLE", (beforeGrant as EtapExecutionBackendResult.Failure).code)
        host.grantCapabilities(
            definition.manifest.id,
            setOf(PluginCapability.EXECUTION_BACKEND, PluginCapability.FILES),
        )
        host.enable(definition.manifest.id, manual = true)

        val result = host.executeExecutionBackend("fixture.backend", request("read"))
        assertEquals("fixture.backend:read:workspace/file.txt", (result as EtapExecutionBackendResult.Success).value)

        host.disable(definition.manifest.id)
        val stale = host.executeExecutionBackend("fixture.backend", request("read"))
        assertEquals("BACKEND_UNAVAILABLE", (stale as EtapExecutionBackendResult.Failure).code)
        val fallback = host.executeExecutionBackend(null, request(null))
        assertEquals("BACKEND_NOT_SELECTED", (fallback as EtapExecutionBackendResult.Failure).code)
    }

    private fun request(operation: String?): EtapExecutionBackendRequest = EtapExecutionBackendRequest(
        workspaceId = "android",
        relativePath = if (operation == null) null else "workspace/file.txt",
        operation = operation,
        command = null,
    )

    private fun archive(): File {
        val file = temporaryFolder.newFile("${UUID.randomUUID()}.etap")
        val manifest = JSONObject()
            .put("id", "dev.backend.fixture")
            .put("name", "Backend fixture")
            .put("version", "1.0.0")
            .put("runtime", "JS")
            .put("defaultEnabled", false)
            .put("maxCrashes", 1)
            .put("capabilities", JSONArray()
                .put(PluginCapability.EXECUTION_BACKEND)
                .put(PluginCapability.FILES))
        val backend = JSONObject()
            .put("backendId", "fixture.backend")
            .put("label", "Fixture backend")
            .put("aliases", JSONArray().put("fixture"))
            .put("workspace", true)
            .put("fileOperations", JSONArray().put("read"))
            .put("command", false)
        val payload = JSONObject()
            .put("manifest", manifest)
            .put("executionBackends", JSONArray().put(backend))
        ZipOutputStream(FileOutputStream(file)).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(payload.toString().toByteArray(Charsets.UTF_8))
            zip.closeEntry()
        }
        return file
    }
}
