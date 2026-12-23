package io.github.mangi.eta.agent.model

import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.model.format.AgentTraceFormatter
import io.github.mangi.eta.agent.model.provider.AgentProviderClient
import io.github.mangi.eta.agent.model.provider.EndpointKind
import io.github.mangi.eta.agent.model.provider.ProviderCapabilities
import io.github.mangi.eta.agent.model.provider.ProviderEvent
import io.github.mangi.eta.agent.model.provider.ProviderRequest
import io.github.mangi.eta.agent.model.provider.ProviderResponse
import io.github.mangi.eta.agent.runtime.AgentRunController
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentPromptConsumerRefreshTest {
    @Test
    fun providerRequestDropsRevokedPromptContributionBeforeSend() {
        var revoked = false
        val messages = JSONArray().put(
            JSONObject().put("role", "system").put("content", "BASELINE\nPLUGIN_SENTINEL"),
        ).put(AgentConversationCodec.userTextMessage("完成任务"))
        val provider = object : AgentProviderClient {
            override val id = "prompt-consumer-refresh"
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
                assertFalse(request.messages.toString().contains("PLUGIN_SENTINEL"))
                return ProviderResponse(JSONObject().put("role", "assistant").put("content", "完成"))
            }
        }
        val loop = AgentLoop(
            config = AgentModelClient.ModelConfig(
                baseUrl = "https://example.invalid/v1",
                apiKey = "fixture",
                model = "fixture",
                systemPrompt = "",
                terminalTools = false,
                browserTools = false,
                deviceDirectTools = false,
                deviceSensitiveReadTools = false,
                deviceSensitiveActionTools = false,
            ),
            messages = messages,
            tools = JSONArray(),
            provider = provider,
            toolExecutor = AgentModelClient.ToolExecutor { error("No tools expected") },
            runController = AgentRunController(),
            traceFormatter = AgentTraceFormatter(),
            onEvent = {},
            refreshSystemMessages = {
                revoked = true
                messages.getJSONObject(0).put("content", "BASELINE")
            },
        )

        loop.run()

        assertTrue(revoked)
        assertFalse(messages.toString().contains("PLUGIN_SENTINEL"))
    }
}
