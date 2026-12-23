package io.github.mangi.eta.agent.model.provider

import io.github.mangi.eta.agent.mcp.McpServerUsageNote
import io.github.mangi.eta.agent.model.SignedToolContext
import io.github.mangi.eta.agent.model.provider.gemini.GeminiEphemeralState
import io.github.mangi.eta.agent.model.provider.gemini.GeminiInteractionsProvider
import io.github.mangi.eta.agent.model.provider.openai.OpenAiChatCompletionsProvider
import io.github.mangi.eta.agent.model.provider.AnthropicEphemeralState
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.agent.tool.AgentToolCapabilities
import io.github.mangi.eta.data.model.ProviderTypes
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentRoundCapabilitySnapshotTest {
    @Test
    fun unsignedRequestsUseOneCapabilitySamplePerRoundApartFromExecutionRecheck() {
        var adb = true
        var samples = 0
        val samplesAtRequest = mutableListOf<Int>()
        val samplesAtExecution = mutableListOf<Int>()
        val requests = mutableListOf<Prefix>()
        val provider = provider(OpenAiChatCompletionsProvider.capabilities) { request ->
            samplesAtRequest += samples
            requests += Prefix.capture(request)
            if (requests.size == 1) contextToolCall() else answer()
        }

        AgentModelClient.complete(
            config = config(ProviderTypes.OPENAI_COMPATIBLE),
            prompt = "检查当前能力",
            provider = provider,
            capabilitiesProvider = { samples++; AgentToolCapabilities(adbAvailable = adb) },
            toolExecutor = AgentModelClient.ToolExecutor { call ->
                assertEquals("get_current_context", call.name)
                samplesAtExecution += samples
                adb = false
                AgentModelClient.ToolResult("""{"ok":true}""")
            },
        )

        assertEquals(2, requests.size)
        assertPrivilege(requests[0], true)
        assertPrivilege(requests[1], false)
        assertEquals(listOf(2, 4), samplesAtRequest)
        assertEquals(listOf(3), samplesAtExecution)
    }

    @Test
    fun anthropicPreservesTheSystemAndToolPrefixUntilTheSignedReply() =
        assertSignedPrefix(ProviderTypes.ANTHROPIC, AnthropicMessagesProvider.capabilities)

    @Test
    fun geminiPreservesTheSystemAndToolPrefixUntilTheSignedReply() =
        assertSignedPrefix(ProviderTypes.GEMINI, GeminiInteractionsProvider.capabilities)

    private fun assertSignedPrefix(providerType: String, capabilities: ProviderCapabilities) {
        var adb = true
        var samples = 0
        val samplesAtRequest = mutableListOf<Int>()
        val requests = mutableListOf<Prefix>()
        val pending = mutableListOf<Boolean>()
        val toolResults = mutableListOf<List<String>>()
        val notes = mutableListOf(McpServerUsageNote("fixture", "original-usage-note"))
        val provider = provider(capabilities) { request ->
            samplesAtRequest += samples
            requests += Prefix.capture(request)
            pending += SignedToolContext.hasPendingResponse(request.messages)
            toolResults += (0 until request.messages.length()).map(request.messages::getJSONObject)
                .filter { it.optString("role") == "tool" && it.optString("tool_call_id") == CALL_ID }
                .map { it.getString("content") }
            when (requests.size) {
                1 -> signedContextToolCall(providerType)
                2, 3 -> answer()
                else -> error("Unexpected request ${requests.size}")
            }
        }

        AgentModelClient.complete(
            config = config(providerType),
            prompt = "检查签名延续",
            provider = provider,
            capabilitiesProvider = { samples++; AgentToolCapabilities(adbAvailable = adb) },
            mcpInstructions = notes,
            finalCheckNudge = { "再检查一次当前能力" },
            toolExecutor = AgentModelClient.ToolExecutor {
                adb = false
                notes[0] = McpServerUsageNote("fixture", "updated-usage-note")
                AgentModelClient.ToolResult("""{"ok":true}""")
            },
        )

        assertEquals(3, requests.size)
        assertEquals(listOf(false, true, false), pending)
        assertEquals(listOf("""{"ok":true}"""), toolResults[1])
        assertPrivilege(requests[0], true)
        assertTrue(requests[0].system.any { "original-usage-note" in it })
        assertEquals(requests[0], requests[1])
        assertEquals(samplesAtRequest[0] + 1, samplesAtRequest[1])
        assertEquals(samplesAtRequest[1] + 1, samplesAtRequest[2])
        assertPrivilege(requests[2], false)
        assertTrue(requests[2].system.any { "updated-usage-note" in it })
        assertFalse(requests[2].system.any { "original-usage-note" in it })
    }

    private fun assertPrivilege(prefix: Prefix, expected: Boolean) {
        val tools = JSONArray(prefix.tools)
        assertEquals("ADB-only tool visibility", expected, (0 until tools.length()).any { index ->
            val function = tools.getJSONObject(index).getJSONObject("function")
            if (function.getString("name") != "device_control") return@any false
            val selectors = function.getJSONObject("parameters").getJSONObject("properties")
                .getJSONObject("action").getJSONArray("enum")
            (0 until selectors.length()).any { selectors.getString(it) == "setting" }
        })
        assertEquals("privileged prompt guidance", expected, prefix.system.any {
            "read system-readable files and databases with" in it
        })
        assertEquals("unprivileged prompt guidance", !expected, prefix.system.any {
            "No privileged identity is available in this run" in it
        })
    }

    private fun config(providerType: String) = AgentModelClient.ModelConfig(
        providerType = providerType,
        baseUrl = "https://example.invalid/v1",
        apiKey = "fixture",
        model = "fixture-model",
        systemPrompt = "Fixture system prompt",
        browserTools = false,
        terminalTools = true,
        deviceSensitiveActionTools = true,
        autoCompactionEnabled = false,
    )

    private fun signedContextToolCall(providerType: String): JSONObject = contextToolCall().also { message ->
        when (providerType) {
            ProviderTypes.ANTHROPIC -> AnthropicEphemeralState.attachContentBlocks(message, JSONArray()
                .put(JSONObject().put("type", "thinking").put("thinking", "").put("signature", "fixture-signature"))
                .put(JSONObject().put("type", "tool_use").put("id", CALL_ID)
                    .put("name", "get_current_context").put("input", JSONObject())))
            ProviderTypes.GEMINI -> GeminiEphemeralState.attachSteps(message, JSONArray()
                .put(JSONObject().put("type", "thought").put("signature", "fixture-signature"))
                .put(JSONObject().put("type", "function_call").put("id", CALL_ID)
                    .put("name", "get_current_context").put("arguments", JSONObject())))
            else -> error("Unexpected provider $providerType")
        }
    }

    private fun contextToolCall() = JSONObject().put("role", "assistant").put("content", "")
        .put("finish_reason", "tool_calls").put("tool_calls", JSONArray().put(JSONObject()
            .put("id", CALL_ID).put("type", "function").put("function", JSONObject()
                .put("name", "get_current_context").put("arguments", "{}"))))

    private fun answer() = JSONObject().put("role", "assistant")
        .put("content", "完成").put("finish_reason", "stop")

    private fun provider(providerCapabilities: ProviderCapabilities, respond: (ProviderRequest) -> JSONObject) =
        object : AgentProviderClient {
            override val id = "round-prefix-fixture"
            override val capabilities = providerCapabilities
            override fun complete(request: ProviderRequest, runController: AgentRunController,
                onEvent: (ProviderEvent) -> Unit): ProviderResponse = ProviderResponse(respond(request))
        }

    private data class Prefix(val system: List<String>, val tools: String) {
        companion object {
            fun capture(request: ProviderRequest) = Prefix(
                (0 until request.messages.length()).map(request.messages::getJSONObject)
                    .takeWhile { it.optString("role") == "system" }.map(JSONObject::toString),
                request.tools.toString(),
            )
        }
    }

    private companion object {
        const val CALL_ID = "context-fixture"
    }
}
