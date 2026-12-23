package io.github.mangi.eta.agent.runtime

import io.github.mangi.eta.agent.approval.AgentApprovalOutcome
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class AgentHandoverToolGateTest {
    @Test
    fun endingHandoverSkipsRemainingCallsAndLaterBatches() {
        var open = true
        var executions = 0
        val gate = AgentHandoverToolGate(
            "run-a", { false }, currentEpisode = { 1L.takeIf { open } },
            awaitAnswer = { AgentApprovalOutcome.DENY }, resume = { error("must not resume") },
            end = { open = false }, endedEpisode = { -1L },
        )
        val results = listOf("wait", "press_key", "terminal").mapIndexed { index, name ->
            gate.beforeTool(call(index, name)) ?: run {
                executions++
                AgentModelClient.ToolResult("{}")
            }
        }
        assertEquals("No action after the user completed this run", 0, executions)
        results.forEach { assertEquals("USER_MARKED_DONE", JSONObject(it.content).getString("code")) }
    }

    @Test
    fun unconfirmedReturnDoesNotDispatchToolsOrRetryTheSameAnswer() {
        var attempts = 0
        val gate = AgentHandoverToolGate(
            "run-a", { false }, currentEpisode = { 1L },
            awaitAnswer = { AgentApprovalOutcome.ALLOW }, resume = { attempts++; false }, end = {},
            endedEpisode = { -1L },
        )
        val first = gate.beforeTool(call(1, "press_key"))
        assertEquals("HANDOVER_RETURN_UNCONFIRMED", first?.let { JSONObject(it.content).optString("code") })
        assertFalse(JSONObject(checkNotNull(first).content).getBoolean("ok"))
        assertEquals("HANDOVER_RETURN_UNCONFIRMED", gate.beforeTool(call(2, "terminal"))?.let {
            JSONObject(it.content).optString("code")
        })
        assertEquals(1, attempts)
    }

    @Test
    fun confirmedReturnAllowsNormalExecution() {
        var open = true
        var attempts = 0
        val gate = AgentHandoverToolGate(
            "run-a", { false }, currentEpisode = { 1L.takeIf { open } },
            awaitAnswer = { AgentApprovalOutcome.ALLOW },
            resume = { attempts++; open = false; true }, end = {}, endedEpisode = { -1L },
        )
        assertNull(gate.beforeTool(call(1, "observe_screen")))
        assertNull(gate.beforeTool(call(2, "tap")))
        assertEquals(1, attempts)
    }

    @Test
    fun endingSharedHandoverStopsALateExistingRunButNotANewRun() {
        var open = true
        var ended = -1L
        fun gate(runId: String) = AgentHandoverToolGate(
            runId, { false }, currentEpisode = { 12L.takeIf { open } },
            awaitAnswer = { AgentApprovalOutcome.DENY }, resume = { error("must not resume") },
            end = { ended = it; open = false }, endedEpisode = { ended },
        )
        val first = gate("first")
        val late = gate("late")
        assertEquals("USER_MARKED_DONE", JSONObject(checkNotNull(first.beforeTool(call(1, "wait"))).content).getString("code"))
        assertEquals("USER_MARKED_DONE", JSONObject(checkNotNull(late.beforeTool(call(2, "press_key"))).content).getString("code"))
        assertNull(gate("new").beforeTool(call(3, "observe_screen")))
    }

    @Test
    fun unansweredHandoverDoesNotPromptOrDispatchAgain() {
        var attempts = 0
        val gate = AgentHandoverToolGate(
            "run-a", { false }, currentEpisode = { 1L },
            awaitAnswer = { attempts++; AgentApprovalOutcome.NOT_ANSWERED },
            resume = { error("must not resume") }, end = {}, endedEpisode = { -1L },
        )
        repeat(2) { index ->
            assertEquals("HANDOVER_NOT_ANSWERED", JSONObject(checkNotNull(gate.beforeTool(call(index, "tap"))).content).getString("code"))
        }
        assertEquals(1, attempts)
    }

    @Test
    fun cancellationWhileWaitingDoesNotResumeEvenIfTheAnswerWasAllow() {
        var cancelled = false
        val gate = AgentHandoverToolGate(
            "run-a", { cancelled }, currentEpisode = { 1L },
            awaitAnswer = { cancelled = true; AgentApprovalOutcome.ALLOW },
            resume = { error("must not resume") }, end = {}, endedEpisode = { -1L },
        )
        assertEquals("RUN_CANCELLED", JSONObject(checkNotNull(gate.beforeTool(call(1, "tap"))).content).getString("code"))
    }

    @Test
    fun endingUsesTheAnsweredEpisodeInsteadOfTheLatestEpisode() {
        var episode = 41L
        var ended = -1L
        val gate = AgentHandoverToolGate(
            "run-a", { false }, currentEpisode = { episode },
            awaitAnswer = { episode = 42L; AgentApprovalOutcome.DENY },
            resume = { error("must not resume") }, end = { ended = it }, endedEpisode = { -1L },
        )
        gate.beforeTool(call(1, "tap"))
        assertEquals(41L, ended)
        assertEquals(42L, episode)
    }

    @Test
    fun aHandoverAnswerThatSkippedTheToolIsNotReportedAsSuccessful() {
        listOf(
            AgentApprovalOutcome.DENY,
            AgentApprovalOutcome.NOT_ANSWERED,
            AgentApprovalOutcome.CANCELLED,
        ).forEach { outcome ->
            val gate = AgentHandoverToolGate(
                "run-a", { false }, currentEpisode = { 1L },
                awaitAnswer = { outcome }, resume = { error("must not resume") }, end = {},
                endedEpisode = { -1L },
            )
            val content = JSONObject(checkNotNull(gate.beforeTool(call(1, "tap"))).content)
            assertEquals("$outcome never reached the tool", false, content.getBoolean("ok"))
            assertEquals("$outcome never reached the tool", false, content.getBoolean("executed"))
            assertEquals(outcome.name, content.getString("handover"))
        }
    }

    private fun call(index: Int, name: String) = AgentModelClient.ToolCall("call-$index", name, "{}")
}
