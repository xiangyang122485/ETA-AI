package io.github.mangi.eta.agent.evolution

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EvolutionRunEvidenceTest {

    private fun event(
        name: String = "terminal",
        ok: Boolean = true,
        errorCode: String? = null,
        exitCode: Int? = null,
    ) = EvolutionToolEvent(
        toolName = name,
        ok = ok,
        errorCode = errorCode,
        exitCode = exitCode,
        durationMillis = 100,
    )

    private fun evidence(vararg events: EvolutionToolEvent) = EvolutionRunEvidence(
        runId = "r1",
        status = "failed",
        startedAtMillis = 1_000,
        finishedAtMillis = 2_500,
        turns = 4,
        toolEvents = events.toList(),
        approvalWaits = 2,
        approvalWaitMillis = 140_000,
        userCorrection = "不是让你删掉，是让你先备份",
        firstUserMessage = "把那个文件处理一下",
    )

    @Test
    fun failureKeyPrefersErrorCodeThenExitCode() {
        assertEquals("tool:terminal:error=PROOT_TIMEOUT", EvolutionRunEvidence.failureKey(event(ok = false, errorCode = "PROOT_TIMEOUT", exitCode = 1)))
        assertEquals("tool:terminal:exit=1", EvolutionRunEvidence.failureKey(event(ok = false, exitCode = 1)))
        assertEquals("tool:terminal:failed", EvolutionRunEvidence.failureKey(event(ok = false)))
    }

    @Test
    fun failureKeysAreDistinctAndSkipSuccesses() {
        val keys = evidence(
            event(ok = false, exitCode = 1),
            event(ok = false, exitCode = 1),
            event(ok = false, errorCode = "NO_SUCH_FILE"),
            event(ok = true),
        ).failureKeys()
        assertEquals(listOf("tool:terminal:exit=1", "tool:terminal:error=NO_SUCH_FILE"), keys)
    }

    @Test
    fun evidenceIdsCoverRunAndEveryTool() {
        val ids = evidence(event(name = "terminal"), event(name = "read_file")).evidenceIds()
        assertTrue(ids.contains("run:r1"))
        assertTrue(ids.contains("tool:terminal"))
        assertTrue(ids.contains("run:r1/tool:terminal"))
        assertTrue(ids.contains("tool:read_file"))
        assertFalse(ids.contains("tool:write_file"))
    }

    @Test
    fun promptJsonCarriesCountsAndTruncatedUserText() {
        val json = evidence(
            event(ok = false, exitCode = 2),
            event(ok = true),
            event(name = "read_file", ok = true),
        ).toPromptJson()
        assertEquals("r1", json.getString("run_id"))
        assertEquals(1_500, json.getLong("duration_ms"))
        val terminal = json.getJSONObject("tools").getJSONObject("terminal")
        assertEquals(2, terminal.getInt("calls"))
        assertEquals(1, terminal.getInt("failures"))
        val failure = json.getJSONArray("failures").getJSONObject(0)
        assertEquals("run:r1/tool:terminal", failure.getString("evidence_ref"))
        assertEquals("exit=2", failure.getString("reason"))
        assertEquals(140_000, json.getLong("approval_wait_ms"))
        assertFalse(json.getString("user_correction").isEmpty())
    }

    @Test
    fun longUserTextIsTruncated() {
        val long = "很长的用户原话".repeat(200)
        val json = evidence().copy(userCorrection = long).toPromptJson()
        assertEquals(
            EvolutionRunEvidence.MAX_USER_TEXT_CHARS,
            json.getString("user_correction").length
        )
    }
}
