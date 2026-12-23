package io.github.mangi.eta.agent.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import io.github.mangi.eta.agent.model.provider.AgentModelFailure

class ProviderHttpErrorClassifierTest {
    @Test
    fun openRouterContextOverflowIsRecognized() {
        val body = """{"error":{"code":400,"message":"This endpoint's maximum context length is 32768 tokens. However you requested 41000 tokens.","metadata":{"provider_name":"fixture"}}}"""
        val failure = AgentModelFailure.http(400, body, includeParameterDetails = true)
        assertEquals("CONTEXT_OVERFLOW", failure.code)
        assertFalse(failure.retryable)
    }

    @Test
    fun openRouterNestedRawMessageIsInspected() {
        val raw = """{"error":{"message":"Input tokens exceed the context window"}}"""
        val body = org.json.JSONObject()
            .put("error", org.json.JSONObject()
                .put("code", 400)
                .put("message", "Provider returned error")
                .put("metadata", org.json.JSONObject().put("raw", raw)))
            .toString()
        val failure = AgentModelFailure.http(400, body, includeParameterDetails = true)
        assertEquals("CONTEXT_OVERFLOW", failure.code)
    }

    @Test
    fun reasoningParameterRejectionExplainsTheNextStepWithoutEchoingProviderText() {
        val body = """{"error":{"type":"invalid_request_error","message":"messages.1.reasoning_content: Extra inputs are not permitted"}}"""
        val failure = AgentModelFailure.http(400, body, includeParameterDetails = true)
        assertEquals("HTTP_400", failure.code)
        val message = failure.message.orEmpty()
        assertTrue(message.contains("思考参数"))
        assertFalse(message.contains("Extra inputs"))
    }

    @Test
    fun toolHistoryRejectionIsClassified() {
        val body = """{"error":{"code":"invalid_request_error","message":"An assistant message with 'tool_calls' must be followed by tool messages responding to each 'tool_call_id'."}}"""
        val failure = AgentModelFailure.http(400, body, includeParameterDetails = true)
        assertTrue(failure.message.orEmpty().contains("工具调用历史"))
    }

    @Test
    fun unknownProviderTextNeverReachesTheUserMessage() {
        val body = """{"error":{"code":"private-key-fixture","message":"private-prompt-fixture"}}"""
        val failure = AgentModelFailure.http(400, body, includeParameterDetails = true)
        assertEquals(AgentModelFailure.http(400, "{}").message, failure.message)
        assertFalse(failure.message.orEmpty().contains("private"))
    }

    @Test
    fun legacyCallersKeepTheOriginalGenericMessage() {
        val body = """{"error":{"code":"invalid_request","param":"input[0].type"}}"""
        assertEquals(
            AgentModelFailure.http(400, "{}").message,
            AgentModelFailure.http(400, body).message,
        )
    }

    @Test
    fun diagnosticTextIsBoundedAndOnlyCarriedAsField() {
        val longText = "x".repeat(2_000)
        val body = """{"error":{"message":"$longText"}}"""
        val failure = AgentModelFailure.http(400, body, includeParameterDetails = true)
        assertEquals(300, failure.diagnostic.orEmpty().substringAfter("msg=").length)
        assertFalse(failure.message.orEmpty().contains("xxxx"))
    }
}
