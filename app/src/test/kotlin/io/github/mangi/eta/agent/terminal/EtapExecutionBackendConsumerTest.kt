package io.github.mangi.eta.agent.terminal

import io.github.mangi.eta.core.AgentLogger
import io.github.mangi.eta.plugin.EtaPlugin
import io.github.mangi.eta.plugin.EtapExecutionBackendDeclaration
import io.github.mangi.eta.plugin.EtapExecutionBackendExecutor
import io.github.mangi.eta.plugin.EtapExecutionBackendRequest
import io.github.mangi.eta.plugin.EtapExecutionBackendResult
import io.github.mangi.eta.plugin.MemoryPluginStateStore
import io.github.mangi.eta.plugin.PluginCapability
import io.github.mangi.eta.plugin.PluginHost
import io.github.mangi.eta.plugin.PluginManifest
import io.github.mangi.eta.plugin.PluginRuntime
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder

class EtapExecutionBackendConsumerTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun terminalAndFileToolsUseSelectedBackendAndRejectUnavailableOrRevokedBindings() {
        val host = PluginHost(
            store = MemoryPluginStateStore(),
            grantedCapabilities = setOf(
                PluginCapability.FILES,
                PluginCapability.TERMINAL,
                PluginCapability.EXECUTION_BACKEND,
            ),
            requireExplicitCapabilityGrants = true,
        )
        val ownerId = "backend.owner"
        host.register(
            PluginManifest(
                id = ownerId,
                name = "Backend owner",
                version = "1",
                runtime = PluginRuntime.BUILTIN,
                capabilities = setOf(
                    PluginCapability.FILES,
                    PluginCapability.TERMINAL,
                    PluginCapability.EXECUTION_BACKEND,
                ),
            ),
            object : EtaPlugin {},
        )
        host.startAll()
        host.grantCapabilities(
            ownerId,
            setOf(PluginCapability.FILES, PluginCapability.TERMINAL, PluginCapability.EXECUTION_BACKEND),
        )
        host.enable(ownerId, manual = true)
        val generation = requireNotNull(host.activationGeneration(ownerId))
        val requests = mutableListOf<EtapExecutionBackendRequest>()
        val registration = host.registerExecutionBackend(
            ownerId,
            generation,
            EtapExecutionBackendDeclaration(
                backendId = "test.backend",
                label = "Test backend",
                supportsWorkspace = true,
                fileOperations = setOf("read"),
                supportsCommand = true,
            ),
            EtapExecutionBackendExecutor { request ->
                requests += request
                EtapExecutionBackendResult.Success("backend-result")
            },
        )
        assertNotNull(registration)

        val controller = RootShellTerminalController(
            logger = TestLogger,
            executionBackend = { backendId, request, ownerId, generation ->
                host.executeExecutionBackend(backendId, request, ownerId, generation)
            },
        )
        try {
            val localFile = temporaryFolder.newFile("host-default.txt").apply { writeText("host-default") }
            val localResult = JSONObject(controller.fileTool("read_file", JSONObject().put("path", localFile.path)))
            assertTrue(localResult.toString(), localResult.getBoolean("ok"))
            assertEquals("host-default", localResult.getString("content"))
            assertTrue(requests.isEmpty())

            val fileResult = controller.fileTool(
                "read_file",
                JSONObject().put("backend_id", "test.backend").put("path", "docs/readme.txt"),
            )
            assertEquals("backend-result", fileResult)
            assertEquals("read", requests.single().operation)
            assertEquals("docs/readme.txt", requests.single().relativePath)

            val commandResult = controller.executeTool(
                "terminal",
                JSONObject().put("command", "pwd").put("backend_id", "test.backend"),
            )
            assertEquals("BACKEND_COMMAND_DENIED", JSONObject(commandResult).getString("code"))
            assertEquals(1, requests.size)

            val unavailable = JSONObject(controller.fileTool(
                "read_file",
                JSONObject().put("backend_id", "missing.backend").put("path", "docs/readme.txt"),
            ))
            assertEquals("BACKEND_UNAVAILABLE", unavailable.getString("code"))
            assertEquals(1, requests.size)

            host.disable(ownerId)
            assertFalse(host.executeExecutionBackend(
                "test.backend",
                EtapExecutionBackendRequest("android", operation = "read", relativePath = "x"),
            ) is EtapExecutionBackendResult.Success)
            host.enable(ownerId, manual = true)
            assertFalse(host.executeExecutionBackend(
                "test.backend",
                EtapExecutionBackendRequest("android", operation = "read", relativePath = "x"),
            ) is EtapExecutionBackendResult.Success)
        } finally {
            controller.closeAll()
            host.stopAll()
        }
    }

    @Test
    fun hostBackendRequiresRequestPathAndDoesNotTrustPayloadPath() {
        val workspace = temporaryFolder.newFolder("workspace")
        File(workspace, "allowed.txt").writeText("workspace file")
        File(temporaryFolder.root, "outside.txt").writeText("outside file")
        val controller = RootShellTerminalController(
            logger = TestLogger,
            rootAvailable = { false },
            executionContext = TerminalExecutionContext(
                linuxEnvironment = TerminalEnvironment.ALPINE,
                linuxRootfsPath = null,
                userWorkspacePath = workspace.absolutePath,
            ),
        )
        val declaration = EtapExecutionBackendDeclaration(
            backendId = "file.backend",
            label = "File backend",
            supportsWorkspace = true,
            fileOperations = setOf("read"),
            supportsCommand = false,
        )
        try {
            val missingPath = controller.executeHostBackend(
                "owner",
                1,
                declaration,
                EtapExecutionBackendRequest(
                    workspaceId = "android",
                    operation = "read",
                    payload = JSONObject().put("path", File(temporaryFolder.root, "outside.txt").absolutePath).toString(),
                ),
            )
            assertEquals("BACKEND_PATH_REQUIRED", (missingPath as EtapExecutionBackendResult.Failure).code)

            val result = controller.executeHostBackend(
                "owner",
                1,
                declaration,
                EtapExecutionBackendRequest(
                    workspaceId = "android",
                    relativePath = "allowed.txt",
                    operation = "read",
                    payload = JSONObject().put("path", File(temporaryFolder.root, "outside.txt").absolutePath).toString(),
                ),
            )
            assertEquals("workspace file", JSONObject((result as EtapExecutionBackendResult.Success).value).getString("content"))
        } finally {
            controller.close()
        }
    }

    @Test
    fun executorResultIsDiscardedWhenBindingIsRevokedDuringExecution() {
        val calls = AtomicInteger()
        val broker = io.github.mangi.eta.plugin.EtapExecutionBackendBroker()
        val executor = EtapExecutionBackendExecutor {
            calls.incrementAndGet()
            broker.revoke("owner", 2)
            EtapExecutionBackendResult.Success("late")
        }
        val declaration = EtapExecutionBackendDeclaration(
            backendId = "late.backend",
            label = "Late backend",
            supportsWorkspace = true,
            fileOperations = setOf("read"),
            supportsCommand = false,
        )
        broker.register("owner", 2, declaration, executor)
        val result = broker.execute(
            "late.backend",
            EtapExecutionBackendRequest("android", relativePath = "x", operation = "read"),
        )
        assertEquals(1, calls.get())
        assertEquals("BACKEND_REVOKED", (result as EtapExecutionBackendResult.Failure).code)
    }

    private object TestLogger : AgentLogger {
        override fun debug(message: () -> String) = Unit
        override fun info(message: String) = Unit
        override fun warn(message: String) = Unit
        override fun error(message: String, throwable: Throwable?) = Unit
    }
}
