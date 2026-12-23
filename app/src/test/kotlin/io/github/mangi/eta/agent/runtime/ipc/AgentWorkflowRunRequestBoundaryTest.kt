package io.github.mangi.eta.agent.runtime.ipc

import com.sun.net.httpserver.HttpServer
import io.github.mangi.eta.agent.model.AgentWorkflowBinding
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.runtime.AgentRunCancelledException
import io.github.mangi.eta.agent.runtime.AgentRuntimePolicy
import io.github.mangi.eta.agent.runtime.AgentRuntimeRunExecutor
import io.github.mangi.eta.agent.runtime.AgentRuntimeSession
import io.github.mangi.eta.agent.runtime.GuiControlCoordinator
import io.github.mangi.eta.agent.runtime.archive.AgentRunCheckpointStore
import io.github.mangi.eta.agent.terminal.TerminalRuntime
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.data.datastore.SettingsDataStore
import io.github.mangi.eta.data.db.EtaDatabase
import io.github.mangi.eta.data.repository.AgentMemoryRepository
import io.github.mangi.eta.data.repository.McpServerRepository
import io.github.mangi.eta.data.repository.ProviderRepository
import io.github.mangi.eta.plugin.EtaKernel
import io.github.mangi.eta.plugin.EtapPackageLoader
import io.github.mangi.eta.plugin.MemoryPluginStateStore
import io.github.mangi.eta.plugin.PluginCapability
import io.github.mangi.eta.plugin.PluginHost
import io.github.mangi.eta.ui.model.AgentChatHomeUiState
import io.github.mangi.eta.ui.state.AgentConversationPersistence
import io.github.mangi.eta.ui.state.AgentConversationStore
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AgentWorkflowRunRequestBoundaryTest {
    @get:Rule val temporaryFolder = TemporaryFolder()
    private val context = RuntimeEnvironment.getApplication()
    private val runIds = mutableListOf<String>()
    private val owner = "test.workflow.selected"
    private val otherOwner = "test.workflow.other"
    private val workflow = "workflow.selected"
    private val otherWorkflow = "workflow.other"
    private val conversationId = "workflow-conversation"
    private val grant = setOf(PluginCapability.AGENT_WORKFLOW)

    @Before fun setUp() {
        EtaDatabase.closeForTests()
        context.deleteDatabase("eta.db")
        Prefs.initLocal(context)
        SettingsDataStore.init(context)
        AgentMemoryRepository.init(context)
        McpServerRepository.init(context)
        ProviderRepository.init(context)
        TerminalRuntime.initialize(context)
    }

    @After fun tearDown() {
        runIds.forEach { AgentRunCheckpointStore.remove(context, it) }
        EtaDatabase.closeForTests()
    }

    @Test fun restoredBindingReachesRuntimeAndStaleOrRevokedWorkflowFallsBackToHostModel() {
        data class Call(val owner: String, val generation: Long, val priorCalls: Int)
        val calls = mutableListOf<Call>()
        val modelBodies = CopyOnWriteArrayList<JSONObject>()
        var behavior = "normal"
        var cancelledByRevoke = false
        lateinit var host: PluginHost
        host = PluginHost(
            store = MemoryPluginStateStore(), grantedCapabilities = grant,
            requireExplicitCapabilityGrants = true, pluginFilesDir = temporaryFolder.root,
            isolatedScriptExecutor = { id, generation, script, payload, cancelled ->
                val prior = JSONObject(payload).getJSONObject("workflowState").optInt("calls")
                calls += Call(id, generation, prior)
                when (behavior) {
                    "revoke" -> {
                        host.revokeCapabilities(id, grant)
                        cancelledByRevoke = cancelled()
                        throw AgentRunCancelledException()
                    }
                    "replace-generation" -> {
                        host.disable(id)
                        host.enable(id, manual = true)
                        """{"instruction":"stale-guidance","toolNames":[],"state":{"stale":true}}"""
                    }
                    "crash" -> error("fixture script failure")
                    else -> JSONObject().put("instruction", "guidance-$script")
                        .put("state", JSONObject().put("calls", prior + 1)).toString()
                }
            },
        )
        val hostField = EtaKernel::class.java.getDeclaredField("host").apply { isAccessible = true }
        val previousHost = hostField.get(EtaKernel)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/chat/completions") { exchange ->
            modelBodies += JSONObject(exchange.requestBody.use { it.readBytes().toString(Charsets.UTF_8) })
            val bytes = ("data: {\"choices\":[{\"delta\":{\"content\":\"host reply\"},\"finish_reason\":\"stop\"}]}\n\n" +
                "data: [DONE]\n\n").toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "text/event-stream")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        try {
            host.registerInstalledPackage(EtapPackageLoader.load(archive(owner, workflow, "selected")))
            host.registerInstalledPackage(EtapPackageLoader.load(archive(otherOwner, otherWorkflow, "other")))
            host.startAll()
            for (id in listOf(owner, otherOwner)) {
                host.grantCapabilities(id, grant)
                host.enable(id, manual = true)
            }
            hostField.set(EtaKernel, host)
            server.start()
            val executor = AgentRuntimeRunExecutor(
                context = context,
                currentPermissions = { AgentRuntimePolicy.Permissions(terminalTools = false, browserTools = false, subagentTools = true) },
                snapshotRequest = { it }, guiControl = GuiControlCoordinator(),
                onAcceptedEvent = { _, _ -> }, persistArtifacts = { _, _, _ -> },
            )
            val persistence = AgentConversationPersistence()
            val conversation = AgentChatHomeUiState(messages = emptyList(), input = "", isStreaming = false, thinkingEnabled = false)
            fun saveBinding(id: String?, updatedAt: Long) = runBlocking {
                persistence.save(context, AgentConversationStore.Snapshot(
                    conversationId, mapOf(conversationId to conversation.copy(workflowId = id)),
                    mapOf(conversationId to "Workflow test"), mapOf(conversationId to updatedAt),
                ))
            }
            fun savedStates(): JSONObject = runBlocking {
                JSONObject(checkNotNull(EtaDatabase.get(context).conversationDao().workflowStatesJson(conversationId)))
            }
            fun runRestoredBinding(expected: String?): JSONObject {
                val restored = AgentConversationStore.load(context).conversationsById.getValue(conversationId)
                val runId = "workflow-run-${runIds.size}"
                runIds += runId
                val outgoing = AgentRuntimeWire.RunRequest(
                    runId = runId, prompt = "Run the workflow fixture", images = emptyList(),
                    config = AgentModelClient.ModelConfig(
                        baseUrl = "http://127.0.0.1:${server.address.port}", apiKey = "fixture",
                        model = "fixture", systemPrompt = "", autoCompactionEnabled = false,
                        terminalTools = false, browserTools = false, deviceDirectTools = false, subagentTools = true,
                    ),
                    handoff = AgentRuntimeWire.EntryHandoff(runId, AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE, conversationId),
                    workflowId = AgentWorkflowBinding.forRun(restored.workflowId, host.activeAgentWorkflowDescriptors()),
                )
                val incoming = AgentRuntimeWire.incomingRunRequestFromBundle(AgentRuntimeWire.toBundle(outgoing, emptyList()))
                    .use { it.materializeText() }
                assertEquals(
                    AgentWorkflowBinding.forRun(expected, host.activeAgentWorkflowDescriptors()),
                    incoming.workflowId,
                )
                val result = executor.execute(AgentRuntimeSession(runId, operation = incoming.operation), incoming).result
                assertTrue(result.error.orEmpty(), result.ok)
                assertEquals("host reply", result.content)
                return modelBodies.last()
            }

            saveBinding(workflow, 1)
            assertTrue(runRestoredBinding(workflow).toString().contains("guidance-selected"))
            val first = calls.single()
            assertEquals(owner, first.owner)
            assertEquals(0, first.priorCalls)
            val firstKey = "$owner/$workflow/${first.generation}"
            assertEquals(1, savedStates().getJSONObject(firstKey).getInt("calls"))

            saveBinding(workflow, 2)
            assertEquals(1, savedStates().getJSONObject(firstKey).getInt("calls"))
            runRestoredBinding(workflow)
            assertEquals(1, calls.last().priorCalls)
            assertEquals(2, savedStates().getJSONObject(firstKey).getInt("calls"))

            behavior = "revoke"
            val fallback = runRestoredBinding(workflow)
            assertTrue(cancelledByRevoke)
            assertFalse(fallback.toString().contains("guidance-"))
            val afterRevoke = calls.size
            assertFalse(runRestoredBinding(workflow).toString().contains("guidance-"))
            assertEquals(afterRevoke, calls.size)
            assertTrue(calls.all { it.owner == owner })

            host.grantCapabilities(owner, grant)
            host.enable(owner, manual = true)
            behavior = "replace-generation"
            val staleFallback = runRestoredBinding(workflow)
            val stale = calls.last()
            assertTrue(stale.generation > first.generation)
            assertEquals(0, stale.priorCalls)
            assertFalse(staleFallback.toString().contains("stale-guidance"))
            assertEquals(fallback.optJSONArray("tools")?.toString(), staleFallback.optJSONArray("tools")?.toString())
            assertFalse(savedStates().has("$owner/$workflow/${stale.generation}"))

            behavior = "crash"
            assertFalse(runRestoredBinding(workflow).toString().contains("guidance-"))
            assertTrue(calls.last().generation > stale.generation)
            assertEquals(0, calls.last().priorCalls)

            host.grantCapabilities(owner, grant)
            host.enable(owner, manual = true)
            behavior = "normal"
            saveBinding(null, 3)
            val automatic = runRestoredBinding(null).toString()
            assertTrue(automatic.contains("guidance-selected"))
            assertTrue(automatic.contains("guidance-other"))
            assertEquals(setOf(owner, otherOwner), calls.takeLast(2).map { it.owner }.toSet())
            assertEquals(2, savedStates().getJSONObject(firstKey).getInt("calls"))
        } finally {
            hostField.set(EtaKernel, previousHost)
            host.stopAll()
            server.stop(0)
        }
    }

    private fun archive(id: String, workflowId: String, script: String): File {
        val manifest = JSONObject().put("id", id).put("name", id).put("version", "1.0.0")
            .put("runtime", "JS").put("capabilities", JSONArray().put(PluginCapability.AGENT_WORKFLOW))
        val definition = JSONObject().put("manifest", manifest).put("workflows", JSONArray().put(
            JSONObject().put("id", workflowId).put("script", "hooks/workflow.js"),
        ))
        return temporaryFolder.newFile("$id.etap").also { file ->
            ZipOutputStream(file.outputStream()).use { zip ->
                for ((name, text) in listOf("manifest.json" to definition.toString(), "hooks/workflow.js" to script)) {
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(text.toByteArray(Charsets.UTF_8))
                    zip.closeEntry()
                }
            }
        }
    }
}
