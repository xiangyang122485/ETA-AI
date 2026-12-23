package io.github.mangi.eta.plugin

import android.app.Application
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.model.provider.AgentProviderClient
import io.github.mangi.eta.agent.model.provider.EndpointKind
import io.github.mangi.eta.agent.model.provider.ProviderCapabilities
import io.github.mangi.eta.agent.model.provider.ProviderEvent
import io.github.mangi.eta.agent.model.provider.ProviderRequest
import io.github.mangi.eta.agent.model.provider.ProviderResponse
import io.github.mangi.eta.agent.runtime.AgentRunController
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class EtapWorkflowContributionTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `real etap workflow guidance enters the production agent model request`() {
        val scriptCalls = mutableListOf<String>()
        val host = PluginHost(
            store = MemoryPluginStateStore(),
            grantedCapabilities = setOf(PluginCapability.AGENT_WORKFLOW),
            requireExplicitCapabilityGrants = true,
            isolatedScriptExecutor = { ownerId, generation, script, argumentsJson, isCancelled ->
                assertEquals("test.etap.workflow.production", ownerId)
                assertTrue(generation > 0)
                assertEquals("advisor", script)
                assertFalse(isCancelled())
                scriptCalls += argumentsJson
                JSONObject()
                    .put("instruction", "focus on the requested task")
                    .put("toolNames", JSONArray().put("read_file"))
                    .put("state", JSONObject().put("calls", scriptCalls.size))
                    .toString()
            },
        )
        val loaded = EtapPackageLoader.load(workflowArchive())
        assertEquals(1, loaded.workflows.size)
        host.registerInstalledPackage(loaded)
        host.startAll()
        host.grantCapabilities(loaded.manifest.id, setOf(PluginCapability.AGENT_WORKFLOW))
        host.enable(loaded.manifest.id, manual = true)
        assertEquals(1, host.activeExtensionsWithOwner(ExtensionPoints.AGENT_WORKFLOWS).size)
        val directPayload = JSONObject().put(
            "tools",
            JSONArray().put(JSONObject().put("function", JSONObject().put("name", "read_file"))),
        ).toString()
        val directDecision = host.agentWorkflowDecision(directPayload)!!
        assertEquals("focus on the requested task", directDecision.instruction)
        assertEquals(setOf("read_file"), directDecision.allowedToolNames)
        val workflowStateKey = directDecision.stateUpdates.keys.single()
        assertTrue(workflowStateKey.startsWith("${loaded.manifest.id}/advisor/"))
        assertEquals("{\"calls\":1}", directDecision.stateUpdates[workflowStateKey])
        scriptCalls.clear()
        val provider = CapturingProvider(callHiddenTool = true)
        var executedTools = 0
        var persistedWorkflowState = "{}"

        AgentModelClient.complete(
            config = AgentModelClient.ModelConfig(
                baseUrl = "https://example.invalid/v1",
                apiKey = "test-key",
                model = "test-model",
                contextWindow = 128_000,
                systemPrompt = "",
                browserTools = false,
            ),
            prompt = "Do the requested task",
            provider = provider,
            toolExecutor = AgentModelClient.ToolExecutor { executedTools++; AgentModelClient.ToolResult("unexpected") },
            workflowDecision = { payload, cancelled -> host.agentWorkflowDecision(payload, cancelled) },
            onWorkflowStateChanged = { persistedWorkflowState = it },
        )

        assertEquals(2, scriptCalls.size)
        assertEquals(1, JSONObject(scriptCalls[1]).getJSONObject("workflowState").getInt("calls"))
        assertTrue(scriptCalls.first().contains("Do the requested task"))
        assertTrue(provider.messages.first().toString().contains("focus on the requested task"))
        assertEquals(0, executedTools)
        assertEquals(2, provider.tools.size)
        assertEquals(1, provider.tools.first().length())
        assertEquals(
            "read_file",
            provider.tools.first().getJSONObject(0).getJSONObject("function").getString("name"),
        )
        assertEquals("system", provider.messages.first().getJSONObject(provider.messages.first().length() - 1).getString("role"))

        scriptCalls.clear()
        AgentModelClient.complete(
            config = AgentModelClient.ModelConfig(
                baseUrl = "https://example.invalid/v1",
                apiKey = "test-key",
                model = "test-model",
                contextWindow = 128_000,
                systemPrompt = "",
                browserTools = false,
            ),
            prompt = "Continue in a later run",
            provider = CapturingProvider(),
            toolExecutor = AgentModelClient.ToolExecutor { AgentModelClient.ToolResult("unused") },
            workflowDecision = { payload, cancelled -> host.agentWorkflowDecision(payload, cancelled) },
            initialWorkflowStateJson = persistedWorkflowState,
        )
        assertEquals(2, JSONObject(scriptCalls.first()).getJSONObject("workflowState").getInt("calls"))

        host.revokeCapabilities(loaded.manifest.id, setOf(PluginCapability.AGENT_WORKFLOW))
        assertEquals(null, host.agentWorkflowDecision(directPayload))
        assertEquals(1, scriptCalls.size)
    }

    @Test
    fun `workflow contribution rejects blank scripts`() {
        assertThrows(IllegalArgumentException::class.java) {
            EtapAgentWorkflowContribution("advisor", " ")
        }
    }

    private fun workflowArchive(): File {
        val manifest = JSONObject()
            .put("id", "test.etap.workflow.production")
            .put("name", "Workflow fixture")
            .put("version", "1.0.0")
            .put("runtime", "JS")
            .put("capabilities", JSONArray().put(PluginCapability.AGENT_WORKFLOW))
        val packageJson = JSONObject()
            .put("manifest", manifest)
            .put("workflows", JSONArray().put(JSONObject().put("id", "advisor").put("script", "hooks/workflow.js")))
        return temporaryFolder.newFile("workflow.etap").also { archive ->
            ZipOutputStream(archive.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("manifest.json"))
                zip.write(packageJson.toString().toByteArray(Charsets.UTF_8))
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("hooks/workflow.js"))
                zip.write("advisor".toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }
    }

    private class CapturingProvider(private val callHiddenTool: Boolean = false) : AgentProviderClient {
        override val id = "etap-workflow-test"
        override val capabilities = ProviderCapabilities(
            endpoint = EndpointKind.CHAT_COMPLETIONS,
            streamingText = false,
            streamingToolCalls = false,
            imageInput = false,
            toolResultImages = false,
            strictTools = false,
            parallelToolCalls = false,
        )
        val messages = mutableListOf<JSONArray>()
        val tools = mutableListOf<JSONArray>()
        private var calls = 0

        override fun complete(
            request: ProviderRequest,
            runController: AgentRunController,
            onEvent: (ProviderEvent) -> Unit,
        ): ProviderResponse {
            messages += JSONArray(request.messages.toString())
            tools += JSONArray(request.tools.toString())
            calls++
            val response = if (callHiddenTool && calls == 1) {
                JSONObject()
                    .put("role", "assistant")
                    .put("content", "")
                    .put("finish_reason", "tool_calls")
                    .put("tool_calls", JSONArray().put(
                        JSONObject()
                            .put("id", "hidden-tool-call")
                            .put("type", "function")
                            .put("function", JSONObject().put("name", "write_file").put("arguments", "{}")),
                    ))
            } else {
                JSONObject().put("role", "assistant").put("content", "done").put("finish_reason", "stop")
            }
            return ProviderResponse(response)
        }
    }
}
