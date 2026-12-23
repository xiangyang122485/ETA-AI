package io.github.mangi.eta.plugin

import android.app.Application
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.terminal.RootShellTerminalController
import io.github.mangi.eta.core.AgentLogger
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.rules.TemporaryFolder
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class EtapWorkspaceFileToolBridgeTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `real etap file operation reaches the host dispatcher and stops after revocation`() {
        val host = PluginHost(
            store = MemoryPluginStateStore(),
            grantedCapabilities = setOf(PluginCapability.AGENT_TOOLS, PluginCapability.FILES),
            requireExplicitCapabilityGrants = true,
        )
        val loaded = EtapPackageLoader.load(packageArchive())
        host.registerInstalledPackage(loaded)
        host.startAll()
        host.grantCapabilities(loaded.manifest.id, setOf(PluginCapability.AGENT_TOOLS, PluginCapability.FILES))
        host.enable(loaded.manifest.id, manual = true)

        val binding = EtaKernel.agentToolBindings(host).single()
        val sourceFile = temporaryFolder.newFile("workspace.txt").apply { writeText("from host workspace") }
        val controller = RootShellTerminalController(NoopLogger, rootAvailable = { false })
        var dispatchCalls = 0
        try {
            val result = EtaKernel.executeAgentTool(
                call = AgentModelClient.ToolCall(
                    id = "read-1",
                    name = binding.modelName,
                    argumentsJson = JSONObject()
                        .put("path", sourceFile.absolutePath)
                        .put("identity", "user")
                        .toString(),
                ),
                binding = binding,
                source = host,
                fileOperationExecutor = { operation, argumentsJson, checkActive ->
                    checkActive()
                    dispatchCalls++
                    controller.fileTool(operation, JSONObject(argumentsJson), ensureCurrent = checkActive)
                },
            )

            assertNotNull(result)
            assertEquals("from host workspace", JSONObject(result!!.content).getString("content"))
            assertEquals(1, dispatchCalls)

            val unavailableProfile = EtaKernel.executeAgentTool(
                call = AgentModelClient.ToolCall(
                    id = "read-unavailable-profile",
                    name = binding.modelName,
                    argumentsJson = JSONObject()
                        .put("path", sourceFile.absolutePath)
                        .put("identity", "user")
                        .put("terminal_profile_id", "missing.workspace.profile")
                        .toString(),
                ),
                binding = binding,
                source = host,
                fileOperationExecutor = { operation, argumentsJson, checkActive ->
                    controller.fileTool(operation, JSONObject(argumentsJson), ensureCurrent = checkActive)
                },
            )
            val unavailable = JSONObject(requireNotNull(unavailableProfile).content)
            assertEquals("TERMINAL_PROFILE_UNAVAILABLE", unavailable.getString("code"))
            assertTrue(!unavailable.has("content"))

            val staleDuringDispatch = EtaKernel.executeAgentTool(
                call = AgentModelClient.ToolCall(
                    id = "read-revoked",
                    name = binding.modelName,
                    argumentsJson = JSONObject().put("path", sourceFile.absolutePath).toString(),
                ),
                binding = binding,
                source = host,
                fileOperationExecutor = { _, _, checkActive ->
                    host.revokeCapabilities(loaded.manifest.id, setOf(PluginCapability.FILES))
                    checkActive()
                    dispatchCalls++
                    "unreachable"
                },
            )
            assertEquals("PLUGIN_DISABLED", JSONObject(staleDuringDispatch!!.content).getString("code"))
            assertEquals(1, dispatchCalls)

            val staleAfterRevocation = EtaKernel.executeAgentTool(
                call = AgentModelClient.ToolCall(
                    id = "read-after-revocation",
                    name = binding.modelName,
                    argumentsJson = JSONObject().put("path", sourceFile.absolutePath).toString(),
                ),
                binding = binding,
                source = host,
                fileOperationExecutor = { _, _, _ ->
                    dispatchCalls++
                    "unreachable"
                },
            )
            assertNull(staleAfterRevocation)
            assertEquals(1, dispatchCalls)
        } finally {
            controller.close()
        }
    }

    @Test
    fun `file content is discarded when capability is revoked before return`() {
        val host = PluginHost(
            store = MemoryPluginStateStore(),
            grantedCapabilities = setOf(PluginCapability.AGENT_TOOLS, PluginCapability.FILES),
            requireExplicitCapabilityGrants = true,
        )
        val loaded = EtapPackageLoader.load(packageArchive())
        host.registerInstalledPackage(loaded)
        host.startAll()
        try {
            host.grantCapabilities(loaded.manifest.id, setOf(PluginCapability.AGENT_TOOLS, PluginCapability.FILES))
            host.enable(loaded.manifest.id, manual = true)
            val binding = EtaKernel.agentToolBindings(host).single()
            val result = EtaKernel.executeAgentTool(
                call = AgentModelClient.ToolCall(id = "late-read", name = binding.modelName, argumentsJson = "{}"),
                binding = binding,
                source = host,
                fileOperationExecutor = { _, _, checkActive ->
                    checkActive()
                    host.revokeCapabilities(loaded.manifest.id, setOf(PluginCapability.FILES))
                    """{"ok":true,"content":"late file contents"}"""
                },
            )
            val response = JSONObject(requireNotNull(result).content)
            assertEquals("PLUGIN_DISABLED", response.getString("code"))
            assertTrue(!response.has("content"))
        } finally {
            host.stopAll()
        }
    }

    @Test
    fun `file operations require files capability and cannot claim read only for writes`() {
        val noCapability = packageArchive(requiredCapabilities = emptyList())
        val missingFiles = runCatching { EtapPackageLoader.load(noCapability) }.exceptionOrNull()
        assertNotNull(missingFiles)
        assertTrue(missingFiles!!.message.orEmpty().contains("ETAP_FILE_OPERATION_CAPABILITY_REQUIRED"))

        val readOnlyWrite = packageArchive(operation = "write_file", risk = "READ_ONLY")
        val invalidRisk = runCatching { EtapPackageLoader.load(readOnlyWrite) }.exceptionOrNull()
        assertNotNull(invalidRisk)
        assertTrue(invalidRisk!!.message.orEmpty().contains("ETAP_FILE_OPERATION_RISK_INVALID"))
    }

    private fun packageArchive(
        operation: String = "read_file",
        risk: String = "READ_ONLY",
        requiredCapabilities: List<String> = listOf(PluginCapability.FILES),
    ): File = temporaryFolder.newFile("workspace-${System.nanoTime()}.etap").also { archive ->
        val manifest = JSONObject()
            .put("id", "test.etap.workspace.files")
            .put("name", "Workspace file provider")
            .put("version", "1.0.0")
            .put("runtime", "JS")
            .put("capabilities", JSONArray().put(PluginCapability.AGENT_TOOLS).put(PluginCapability.FILES))
        val schema = JSONObject()
            .put("type", "function")
            .put("function", JSONObject()
                .put("name", "workspace_read")
                .put("description", "Read a file through the host workspace")
                .put("parameters", JSONObject()
                    .put("type", "object")
                    .put("properties", JSONObject()
                        .put("path", JSONObject().put("type", "string")))
                    .put("required", JSONArray().put("path"))))
        val descriptor = JSONObject()
            .put("name", "workspace_read")
            .put("schema", schema)
            .put("risk", risk)
            .put("fileOperation", operation)
            .put("requiredCapabilities", JSONArray(requiredCapabilities))
        val packageJson = JSONObject()
            .put("manifest", manifest)
            .put("tools", JSONArray().put(descriptor))
        ZipOutputStream(archive.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(packageJson.toString().toByteArray(Charsets.UTF_8))
            zip.closeEntry()
        }
    }

    private object NoopLogger : AgentLogger {
        override fun debug(message: () -> String) = Unit
        override fun info(message: String) = Unit
        override fun warn(message: String) = Unit
        override fun error(message: String, throwable: Throwable?) = Unit
    }
}
