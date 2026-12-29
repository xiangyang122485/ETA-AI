package io.github.mangi.eta.agent.model.provider.openai

import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.data.model.OpenAiEndpointMode
import io.github.mangi.eta.data.model.ProviderTypes
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class FastModeRequestTest {
    private fun config(fastMode: Boolean) = AgentModelClient.ModelConfig(
        providerId = "openai",
        baseUrl = "https://api.openai.com/v1",
        apiKey = "sk-test",
        model = "gpt-5.2",
        systemPrompt = "fixture",
        providerType = ProviderTypes.OPENAI_COMPATIBLE,
        openAiEndpointMode = OpenAiEndpointMode.CHAT_COMPLETIONS,
        fastMode = fastMode,
    )

    @Test
    fun chatCompletionsCarriesServiceTierOnlyWhenFastModeEnabled() {
        val messages = JSONArray().put(org.json.JSONObject().put("role", "user").put("content", "hi"))
        val fast = OpenAiChatCompletionsProvider.buildRequestJson(config(true), messages, JSONArray())
        assertEquals("fast", fast.getString("service_tier"))
        val normal = OpenAiChatCompletionsProvider.buildRequestJson(config(false), messages, JSONArray())
        assertFalse(normal.has("service_tier"))
    }

    @Test
    fun responsesCarriesServiceTierOnlyWhenFastModeEnabled() {
        val messages = JSONArray().put(org.json.JSONObject().put("role", "user").put("content", "hi"))
        val fast = OpenAiResponsesProvider.buildRequestJson(config(true), messages, JSONArray())
        assertEquals("fast", fast.getString("service_tier"))
        val normal = OpenAiResponsesProvider.buildRequestJson(config(false), messages, JSONArray())
        assertFalse(normal.has("service_tier"))
    }
}
