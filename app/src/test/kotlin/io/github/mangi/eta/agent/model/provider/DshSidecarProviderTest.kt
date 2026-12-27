package io.github.mangi.eta.agent.model.provider

import io.github.mangi.eta.agent.model.provider.AgentModelClient.ModelConfig
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.data.model.ProviderAuthModes
import io.github.mangi.eta.data.model.ProviderSourceTypes
import io.github.mangi.eta.data.model.ProviderTypes
import io.github.mangi.eta.data.model.ReasoningEffort
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class DshSidecarProviderTest {
    @Test
    fun projectsEtaMessagesAndToolsIntoDshGenerateOptions() {
        val messages = JSONArray()
            .put(JSONObject().put("role", "system").put("content", "You are Eta."))
            .put(JSONObject()
                .put("role", "user")
                .put("content", JSONArray()
                    .put(JSONObject().put("type", "text").put("text", "look"))
                    .put(JSONObject().put("type", "image_url").put("image_url", JSONObject().put("url", "data:image/png;base64,AAA")))))
            .put(JSONObject()
                .put("role", "assistant")
                .put("content", "calling")
                .put("reasoning_content", "think")
                .put("tool_calls", JSONArray().put(JSONObject()
                    .put("id", "call_1")
                    .put("type", "function")
                    .put("function", JSONObject().put("name", "read").put("arguments", "{\"path\":\"a\"}")))))
            .put(JSONObject()
                .put("role", "tool")
                .put("tool_call_id", "call_1")
                .put("content", "file body"))
        val tools = JSONArray().put(JSONObject()
            .put("type", "function")
            .put("function", JSONObject()
                .put("name", "read")
                .put("description", "Read a file")
                .put("parameters", JSONObject().put("type", "object"))))
        val request = ProviderRequest(
            config = config("our-free-model::deepseek-v4.1-flash-free", "our-free-model::deepseek-v4.1-flash-free"),
            messages = messages,
            tools = tools,
        )
        val options = DshRequestProjection.generateOptions(request)
        assertEquals("our-free-model", options.getString("provider"))
        assertEquals("deepseek-v4.1-flash-free", options.getString("model"))
        val projected = options.getJSONArray("messages")
        assertEquals("system", projected.getJSONObject(0).getString("role"))
        val userBlocks = projected.getJSONObject(1).getJSONArray("content")
        assertEquals("text", userBlocks.getJSONObject(0).getString("type"))
        assertEquals("image", userBlocks.getJSONObject(1).getString("type"))
        assertEquals("data:image/png;base64,AAA", userBlocks.getJSONObject(1).getJSONObject("attachment").getString("url"))
        val assistant = projected.getJSONObject(2)
        val assistantBlocks = assistant.getJSONArray("content")
        assertEquals("text", assistantBlocks.getJSONObject(0).getString("type"))
        assertEquals("reasoning", assistantBlocks.getJSONObject(1).getString("type"))
        assertEquals("think", assistantBlocks.getJSONObject(1).getString("text"))
        val call = assistantBlocks.getJSONObject(2)
        assertEquals("tool-call", call.getString("type"))
        assertEquals("call_1", call.getString("id"))
        assertEquals("read", call.getString("name"))
        assertEquals("{\"path\":\"a\"}", call.getString("arguments"))
        val toolResult = projected.getJSONObject(3)
        assertEquals("tool", toolResult.getString("role"))
        assertEquals("call_1", toolResult.getString("toolCallId"))
        assertEquals("file body", toolResult.getJSONArray("content").getJSONObject(0).getString("text"))
        val projectedTool = options.getJSONArray("tools").getJSONObject(0)
        assertEquals("read", projectedTool.getString("name"))
        assertEquals("Read a file", projectedTool.getString("description"))
        assertEquals("object", projectedTool.getJSONObject("parameters").getString("type"))
        assertEquals("off", DshRequestProjection.generateOptions(
            request.copy(config = request.config.copy(reasoningEffort = ReasoningEffort.OFF))
        ).getString("reasoningEffort"))
    }

    @Test
    fun rejectsUnroutedModelAndKeepsCompactionToolFree() {
        val base = ProviderRequest(
            config = config("plain-model", "plain-model"),
            messages = JSONArray().put(JSONObject().put("role", "user").put("content", "hi")),
            tools = JSONArray().put(JSONObject().put("type", "function").put("function", JSONObject().put("name", "read"))),
        )
        assertThrows(AgentModelFailure::class.java) { DshRequestProjection.generateOptions(base) }
        val routed = base.copy(
            config = config("route::model", "route::model"),
            purpose = ProviderRequestPurpose.COMPACTION,
        )
        val options = DshRequestProjection.generateOptions(routed)
        assertFalse(options.has("tools"))
    }

    @Test
    fun assemblesDshChunksIntoEtaAssistantMessage() {
        val events = mutableListOf<ProviderEvent>()
        val assembler = DshStreamAssembler(AgentRunController(), { events += it }, JSONArray())
        assembler.onChunk(JSONObject().put("type", "block-start").put("index", 0).put("blockType", "reasoning"))
        assembler.onChunk(JSONObject().put("type", "reasoning-delta").put("index", 0).put("text", "plan "))
        assembler.onChunk(JSONObject().put("type", "block-start").put("index", 1).put("blockType", "text"))
        assembler.onChunk(JSONObject().put("type", "text-delta").put("index", 1).put("text", "Hel"))
        assembler.onChunk(JSONObject().put("type", "text-delta").put("index", 1).put("text", "lo"))
        assembler.onChunk(JSONObject().put("type", "block-end").put("index", 0)
            .put("block", JSONObject().put("type", "reasoning").put("text", "plan ")))
        assembler.onChunk(JSONObject().put("type", "block-end").put("index", 1)
            .put("block", JSONObject().put("type", "text").put("text", "Hello")))
        assembler.onChunk(JSONObject().put("type", "block-start").put("index", 2).put("blockType", "tool-call"))
        assembler.onChunk(JSONObject().put("type", "tool-call-delta")
            .put("index", 2).put("id", "call_abc").put("name", "read").put("argumentsDelta", "{\"path\":"))
        assembler.onChunk(JSONObject().put("type", "tool-call-delta").put("index", 2).put("argumentsDelta", "\"a\"}"))
        assembler.onChunk(JSONObject().put("type", "usage")
            .put("usage", JSONObject().put("inputTokens", 10).put("outputTokens", 4).put("totalTokens", 14)))
        assembler.onChunk(JSONObject().put("type", "finish").put("reason", JSONObject().put("kind", "tool-calls")))
        assertTrue(assembler.finished)
        assertTrue(events.any { it is ProviderEvent.BlockStart && it.kind == AssistantBlockKind.THINKING })
        assertTrue(events.any { it is ProviderEvent.BlockDelta && it.delta == "lo" })
        assertTrue(events.any { it is ProviderEvent.BlockEnd && it.kind == AssistantBlockKind.TOOL_CALL && it.blockId == "call_abc" })
        assertTrue(events.any { it is ProviderEvent.Usage && it.usage.inputTokens == 10 })
        val message = assembler.buildAssistantMessage()
        assertEquals("Hello", message.getString("content"))
        assertEquals("plan ", message.getString("reasoning_content"))
        assertEquals("tool_calls", message.getString("finish_reason"))
        val call = message.getJSONArray("tool_calls").getJSONObject(0)
        assertEquals("call_abc", call.getString("id"))
        assertEquals("read", call.getJSONObject("function").getString("name"))
        assertEquals("{\"path\":\"a\"}", call.getJSONObject("function").getString("arguments"))
        assertEquals(14, message.getJSONObject("usage").getInt("total_tokens"))
    }

    @Test
    fun mapsDshFailureFinishToEtaFailure() {
        val assembler = DshStreamAssembler(AgentRunController(), {}, JSONArray())
        val failure = assertThrows(AgentModelFailure::class.java) {
            assembler.onChunk(JSONObject().put("type", "finish").put("reason", JSONObject()
                .put("kind", "error")
                .put("failure", JSONObject().put("code", "SERVER").put("message", "upstream overloaded"))))
        }
        assertEquals("SERVER", failure.code)
        assertTrue(failure.retryable)
        assertNotNull(failure.message)
        assertTrue(failure.message!!.contains("upstream overloaded"))
    }

    private fun config(model: String, encoded: String): ModelConfig = ModelConfig(
        providerId = "builtin-dsh-sidecar",
        providerName = "DSH 插件模型",
        providerType = ProviderTypes.OPENAI_COMPATIBLE,
        providerSourceType = "dsh_sidecar",
        baseUrl = "sidecar://dsh-llm",
        apiKey = "",
        authMode = ProviderAuthModes.API_KEY,
        model = encoded,
        systemPrompt = "",
    )
}
