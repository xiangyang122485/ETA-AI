package io.github.mangi.eta.plugin

import android.content.Context
import android.content.ContextWrapper
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.model.provider.AgentProviderClient
import io.github.mangi.eta.agent.model.provider.ProviderEvent
import io.github.mangi.eta.agent.model.provider.ProviderRequest
import io.github.mangi.eta.agent.model.provider.ProviderResponse
import io.github.mangi.eta.agent.model.provider.openai.OpenAiChatCompletionsProvider
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.agent.runtime.ipc.AgentEvent
import java.io.File
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class EtapPluginResultCommitBoundaryTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun oldResultIsRejectedWhenGrantChangesBeforeExecutorReturns() =
        assertOldResultNotCommitted(revokeOnToolFinished = false)

    @Test
    fun oldResultIsRejectedWhenGrantChangesAfterExecutionButBeforeAppend() =
        assertOldResultNotCommitted(revokeOnToolFinished = true)

    private fun assertOldResultNotCommitted(revokeOnToolFinished: Boolean) {
        EtaKernel.shutdown()
        val app = RuntimeEnvironment.getApplication()
        val filesRoot = temporaryFolder.newFolder("plugin-commit")
        val preferencePrefix = "plugin-commit-${UUID.randomUUID()}"
        val context = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = filesRoot
            override fun getSharedPreferences(name: String, mode: Int) =
                app.getSharedPreferences("$preferencePrefix-$name", mode)
        }

        try {
            checkNotNull(EtaKernel.install(context))
            val manifest = samplePackage().inputStream().use { EtaKernel.installEtapPackage(it) }
            val host = checkNotNull(EtaKernel.pluginHost())
            host.grantCapabilities(manifest.id, manifest.capabilities)
            host.enable(manifest.id, manual = true)
            val oldBinding = EtaKernel.agentToolBindings(host).single { it.contribution.name == "demo_text_stats" }
            val provider = ScriptedProvider(oldBinding.modelName)
            val executions = mutableListOf<String>()
            val transcripts = mutableListOf<List<AgentModelClient.ConversationMessage>>()
            var revoked = false
            fun revokeAndReenable() {
                host.revokeCapabilities(manifest.id, setOf(PluginCapability.AGENT_TOOLS))
                assertFalse(EtaKernel.isCurrentAgentToolBinding(oldBinding, host))
                host.grantCapabilities(manifest.id, setOf(PluginCapability.AGENT_TOOLS))
                host.enable(manifest.id, manual = true)
                val replacement = EtaKernel.agentToolBindings(host).single { it.modelName == oldBinding.modelName }
                assertNotEquals(oldBinding.activationGeneration, replacement.activationGeneration)
                assertTrue(EtaKernel.isCurrentAgentToolBinding(replacement, host))
                revoked = true
            }

            val result = AgentModelClient.complete(
                config = AgentModelClient.ModelConfig(
                    baseUrl = "https://example.invalid/v1", apiKey = "fixture", model = "fixture-model",
                    systemPrompt = "", browserTools = false, autoCompactionEnabled = false,
                ),
                prompt = "Use the fixture tool.",
                provider = provider,
                additionalTools = EtaKernel.agentToolSchemas(host),
                toolExecutor = AgentModelClient.ToolExecutor { call ->
                    executions += call.id
                    if (!revokeOnToolFinished) revokeAndReenable()
                    AgentModelClient.ToolResult(JSONObject().put("ok", true).put("value", OLD_RESULT).toString())
                },
                onEvent = { event ->
                    if (revokeOnToolFinished && event is AgentEvent.ToolFinished && event.toolCallId == CALL_ID) {
                        revokeAndReenable()
                    }
                },
                onTranscript = { transcripts += it },
            )

            assertEquals(listOf(CALL_ID), executions)
            assertTrue("fixture must revoke the generation", revoked)
            assertEquals(2, provider.requests.size)
            assertTrue(provider.toolNames[0].contains(oldBinding.modelName))
            assertFalse(provider.toolNames[1].contains(oldBinding.modelName))
            val feedback = provider.requests[1].let { messages ->
                (0 until messages.length()).map(messages::getJSONObject).single {
                    it.optString("role") == "tool" && it.optString("tool_call_id") == CALL_ID
                }
            }
            assertFalse("provider saw old tool result", OLD_RESULT in feedback.getString("content"))
            assertEquals("PLUGIN_TOOL_UNAVAILABLE", JSONObject(feedback.getString("content")).optString("code"))
            assertTrue(transcripts.isNotEmpty())
            assertTrue("published transcript contains old tool result", transcripts.flatten().none { OLD_RESULT in it.content })
            assertTrue("final transcript contains old tool result", result.transcript.none { OLD_RESULT in it.content })
        } finally {
            EtaKernel.shutdown()
        }
    }

    private fun samplePackage(): File = generateSequence(File(requireNotNull(System.getProperty("user.dir"))).canonicalFile) {
        it.parentFile
    }.map { File(it, "samples/plugins/eta-demo-kit.etap") }.first { it.isFile }

    private class ScriptedProvider(private val toolName: String) : AgentProviderClient {
        override val id = "plugin-commit-fixture"
        override val capabilities = OpenAiChatCompletionsProvider.capabilities
        val requests = mutableListOf<JSONArray>()
        val toolNames = mutableListOf<List<String>>()

        override fun complete(request: ProviderRequest, runController: AgentRunController,
            onEvent: (ProviderEvent) -> Unit): ProviderResponse {
            requests += JSONArray(request.messages.toString())
            toolNames += (0 until request.tools.length()).map {
                request.tools.getJSONObject(it).getJSONObject("function").getString("name")
            }
            val assistant = JSONObject().put("role", "assistant")
            when (requests.size) {
                1 -> assistant.put("content", "").put("finish_reason", "tool_calls")
                    .put("tool_calls", JSONArray().put(JSONObject().put("id", CALL_ID).put("type", "function")
                        .put("function", JSONObject().put("name", toolName)
                            .put("arguments", """{"text":"fixture"}"""))))
                2 -> assistant.put("content", "Finished.").put("finish_reason", "stop")
                else -> error("Unexpected request ${requests.size}")
            }
            return ProviderResponse(assistant)
        }
    }

    private companion object {
        const val CALL_ID = "plugin-commit-call"
        const val OLD_RESULT = "old-generation-commit-fixture"
    }
}
