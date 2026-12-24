package io.github.mangi.eta.kernel

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EtaAgentMiddlewareTest {
    private fun replace(field: String, value: String) = EtaMiddlewareHandler { _, _ ->
        EtaMiddlewareOutcome.Replace(JSONObject().put(field, value).toString(), "test replace")
    }

    @Test
    fun handlersRunByPriorityAndCanRewritePayloadForLaterStages() {
        val chain = EtaMiddlewareChain()
        val seen = mutableListOf<String>()
        chain.register("plugin.one", "mw.low", EtaMiddlewareStage.BEFORE_MODEL, priority = 1) { _, payload ->
            seen += "low:${JSONObject(payload).getString("prompt")}"
            EtaMiddlewareOutcome.Continue
        }
        chain.register("plugin.two", "mw.high", EtaMiddlewareStage.BEFORE_MODEL, priority = 10) { _, _ ->
            seen += "high"
            EtaMiddlewareOutcome.Replace(JSONObject().put("prompt", "rewritten").toString())
        }
        val result = chain.run(
            EtaMiddlewareStage.BEFORE_MODEL,
            executionId = "run-1",
            payloadJson = JSONObject().put("prompt", "original").toString(),
        )
        assertEquals(listOf("high", "low:rewritten"), seen)
        assertEquals("rewritten", JSONObject(result.payloadJson).getString("prompt"))
        assertEquals(2, result.handlersRun)
        assertTrue(result.outcome is EtaMiddlewareOutcome.Replace)
    }

    @Test
    fun denyAndRetryShortCircuitRemainingHandlers() {
        val chain = EtaMiddlewareChain()
        var laterRan = false
        chain.register("plugin.one", "mw.deny", EtaMiddlewareStage.BEFORE_TOOL, priority = 5) { _, _ ->
            EtaMiddlewareOutcome.Deny("TOOL_BLOCKED", "not allowed")
        }
        chain.register("plugin.two", "mw.later", EtaMiddlewareStage.BEFORE_TOOL, priority = 1) { _, _ ->
            laterRan = true
            EtaMiddlewareOutcome.Continue
        }
        val denied = chain.run(EtaMiddlewareStage.BEFORE_TOOL, "run-2", """{"name":"shell"}""", toolName = "shell")
        assertEquals(false, laterRan)
        assertEquals("TOOL_BLOCKED", (denied.outcome as EtaMiddlewareOutcome.Deny).code)
        assertEquals(1, denied.handlersRun)

        val retryChain = EtaMiddlewareChain()
        retryChain.register("plugin.one", "mw.retry", EtaMiddlewareStage.AFTER_MODEL) { _, _ ->
            EtaMiddlewareOutcome.Retry("transient", 250)
        }
        val retry = retryChain.run(EtaMiddlewareStage.AFTER_MODEL, "run-2", "{}")
        assertEquals(250, (retry.outcome as EtaMiddlewareOutcome.Retry).delayMs)
    }

    @Test
    fun failuresAreIsolatedAndInvalidReplacementDoesNotPoisonPayload() {
        val chain = EtaMiddlewareChain()
        chain.register("plugin.one", "mw.throw", EtaMiddlewareStage.AFTER_TOOL, priority = 9) { _, _ ->
            error("boom")
        }
        chain.register("plugin.two", "mw.badjson", EtaMiddlewareStage.AFTER_TOOL, priority = 8) { _, _ ->
            EtaMiddlewareOutcome.Replace("not-json")
        }
        chain.register("plugin.three", "mw.good", EtaMiddlewareStage.AFTER_TOOL, priority = 1, handler = replace("ok", "true"))
        val result = chain.run(EtaMiddlewareStage.AFTER_TOOL, "run-3", """{"name":"search"}""", toolName = "search")
        assertEquals(3, result.handlersRun)
        assertEquals(2, result.errors.size)
        assertEquals("true", JSONObject(result.payloadJson).getString("ok"))
    }

    @Test
    fun ownerRemovalAndLimitsAreEnforced() {
        val chain = EtaMiddlewareChain(maxHandlers = 2)
        chain.register("plugin.one", "mw.one", EtaMiddlewareStage.BEFORE_RUN) { _, _ -> EtaMiddlewareOutcome.Continue }
        chain.register("plugin.two", "mw.two", EtaMiddlewareStage.BEFORE_RUN) { _, _ -> EtaMiddlewareOutcome.Continue }
        val limit = runCatching {
            chain.register("plugin.three", "mw.three", EtaMiddlewareStage.BEFORE_RUN) { _, _ -> EtaMiddlewareOutcome.Continue }
        }.exceptionOrNull() as EtaMiddlewareValidationException
        assertEquals("MIDDLEWARE_LIMIT", limit.code)
        chain.removeOwner("plugin.one")
        assertEquals(listOf("plugin.two"), chain.snapshot().map { it.ownerId })
        val invalid = runCatching {
            chain.run(EtaMiddlewareStage.BEFORE_RUN, "run-4", "not-json")
        }.exceptionOrNull() as EtaMiddlewareValidationException
        assertEquals("MIDDLEWARE_PAYLOAD_INVALID", invalid.code)
    }
}