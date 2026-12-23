package io.github.mangi.eta.ui.state

import android.app.Application
import android.content.Context
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.model.provider.AgentProviderClient
import io.github.mangi.eta.agent.model.provider.EndpointKind
import io.github.mangi.eta.agent.model.provider.ProviderCapabilities
import io.github.mangi.eta.agent.model.provider.ProviderEvent
import io.github.mangi.eta.agent.model.provider.ProviderRequest
import io.github.mangi.eta.agent.model.provider.ProviderResponse
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.data.db.EtaDatabase
import io.github.mangi.eta.plugin.EtapPackageLoader
import io.github.mangi.eta.plugin.MemoryPluginStateStore
import io.github.mangi.eta.plugin.PluginCapability
import io.github.mangi.eta.plugin.PluginHost
import io.github.mangi.eta.ui.model.AgentChatHomeUiState
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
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
@Config(sdk = [36], application = Application::class)
class EtapWorkflowProductionPathTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var host: PluginHost

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        EtaDatabase.closeForTests()
        context.deleteDatabase("eta.db")
        host = PluginHost(
            store = MemoryPluginStateStore(),
            grantedCapabilities = setOf(PluginCapability.AGENT_WORKFLOW),
            requireExplicitCapabilityGrants = true,
            pluginFilesDir = temporaryFolder.root,
            isolatedScriptExecutor = { owner, generation, script, payload, _ ->
                JSONObject()
                    .put("instruction", "$owner/$generation/$script")
                    .put("state", JSONObject().put("seen", JSONObject(payload).getJSONObject("workflowState").optInt("seen") + 1))
                    .toString()
            },
        )
        listOf(
            Triple("test.workflow.selected", "workflow.selected", "selected.js"),
            Triple("test.workflow.duplicate", "workflow.selected", "duplicate.js"),
            Triple("test.workflow.other", "workflow.other", "other.js"),
        ).forEach { (owner, workflowId, script) ->
            host.registerInstalledPackage(EtapPackageLoader.load(archive(owner, workflowId, script)))
            host.grantCapabilities(owner, setOf(PluginCapability.AGENT_WORKFLOW))
            host.enable(owner, manual = true)
        }
    }

    @After
    fun tearDown() {
        host.stopAll()
        EtaDatabase.closeForTests()
        context.deleteDatabase("eta.db")
    }

    @Test
    fun selectedBindingReachesRealAgentLoopAndPersistsThenClears() = runBlocking {
        val requests = mutableListOf<ProviderRequest>()
        val stateUpdates = mutableListOf<String>()
        val provider = fixtureProvider(requests)
        val response = AgentModelClient.complete(
            config = config(),
            prompt = "执行选中的 workflow",
            provider = provider,
            toolExecutor = AgentModelClient.ToolExecutor { error("No tool call expected") },
            workflowId = "test.workflow.selected/workflow.selected",
            workflowDecision = { payload, cancelled ->
                host.agentWorkflowDecision(payload, cancelled, "test.workflow.selected/workflow.selected")
            },
            initialWorkflowStateJson = "{}",
            onWorkflowStateChanged = stateUpdates::add,
        )

        assertEquals("done", response.content)
        assertEquals(1, requests.size)
        assertTrue(requests.single().messages.toString().contains("test.workflow.selected"))
        assertTrue(!requests.single().messages.toString().contains("test.workflow.duplicate"))
        assertTrue(!requests.single().messages.toString().contains("test.workflow.other"))
        assertEquals(1, stateUpdates.size)

        val conversationId = "workflow-production-path"
        val persistence = AgentConversationPersistence()
        val state = AgentChatHomeUiState(
            messages = emptyList(),
            input = "",
            isStreaming = false,
            thinkingEnabled = false,
            workflowId = "test.workflow.selected/workflow.selected",
        )
        persistence.save(
            context,
            AgentConversationStore.Snapshot(
                selectedConversationId = conversationId,
                conversationsById = mapOf(conversationId to state),
                titles = mapOf(conversationId to "workflow"),
                updatedAt = mapOf(conversationId to 1L),
            ),
        )
        EtaDatabase.closeForTests()
        assertEquals("test.workflow.selected/workflow.selected", AgentConversationStore.load(context).conversationsById.getValue(conversationId).workflowId)

        persistence.save(
            context,
            AgentConversationStore.Snapshot(
                selectedConversationId = conversationId,
                conversationsById = mapOf(conversationId to state.copy(workflowId = null)),
                titles = mapOf(conversationId to "workflow"),
                updatedAt = mapOf(conversationId to 2L),
            ),
        )
        EtaDatabase.closeForTests()
        assertEquals(null, AgentConversationStore.load(context).conversationsById.getValue(conversationId).workflowId)
    }

    @Test
    fun nullBindingReachesRealAgentLoopAndAggregatesAllActiveWorkflows() {
        val requests = mutableListOf<ProviderRequest>()
        AgentModelClient.complete(
            config = config(),
            prompt = "自动聚合 workflow",
            provider = fixtureProvider(requests),
            toolExecutor = AgentModelClient.ToolExecutor { error("No tool call expected") },
            workflowId = null,
            workflowDecision = { payload, cancelled -> host.agentWorkflowDecision(payload, cancelled, null) },
        )

        val content = requests.single().messages.toString()
        assertTrue(content.contains("test.workflow.selected"))
        assertTrue(content.contains("test.workflow.duplicate"))
        assertTrue(content.contains("test.workflow.other"))
        assertEquals(3, host.activeAgentWorkflowDescriptors().count { it.workflowId == "workflow.selected" || it.workflowId == "workflow.other" })
    }

    private fun fixtureProvider(requests: MutableList<ProviderRequest>) = object : AgentProviderClient {
        override val id = "etap-workflow-production-fixture"
        override val capabilities = ProviderCapabilities(
            endpoint = EndpointKind.CHAT_COMPLETIONS,
            streamingText = false,
            streamingToolCalls = false,
            imageInput = false,
            toolResultImages = false,
            strictTools = false,
            parallelToolCalls = false,
        )

        override fun complete(
            request: ProviderRequest,
            runController: AgentRunController,
            onEvent: (ProviderEvent) -> Unit,
        ): ProviderResponse {
            requests += request
            return ProviderResponse(JSONObject().put("role", "assistant").put("content", "done").put("finish_reason", "stop"))
        }
    }

    private fun config() = AgentModelClient.ModelConfig(
        baseUrl = "https://example.invalid/v1",
        apiKey = "fixture",
        model = "fixture",
        systemPrompt = "",
        terminalTools = false,
        browserTools = false,
        deviceDirectTools = false,
        subagentTools = false,
    )

    private fun archive(owner: String, workflowId: String, script: String): File =
        temporaryFolder.newFile("$owner.etap").also { file ->
            val manifest = JSONObject()
                .put("id", owner)
                .put("name", owner)
                .put("version", "1.0.0")
                .put("runtime", "JS")
                .put("capabilities", JSONArray().put(PluginCapability.AGENT_WORKFLOW))
            val payload = JSONObject()
                .put("manifest", manifest)
                .put("workflows", JSONArray().put(JSONObject().put("id", workflowId).put("script", "hooks/$script")))
            ZipOutputStream(file.outputStream()).use { zip ->
                listOf("manifest.json" to payload.toString(), "hooks/$script" to script).forEach { (name, body) ->
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(body.toByteArray(Charsets.UTF_8))
                    zip.closeEntry()
                }
            }
        }
}
