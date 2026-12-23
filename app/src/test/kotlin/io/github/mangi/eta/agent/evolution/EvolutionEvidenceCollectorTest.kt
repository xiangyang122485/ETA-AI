package io.github.mangi.eta.agent.evolution

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EvolutionEvidenceCollectorTest {

    private fun collector() = EvolutionEvidenceCollector(runId = "r1", startedAtMillis = 1_000)

    @Test
    fun successResultWithoutOkDefaultsToOk() {
        val c = collector()
        c.recordToolResult("read_file", """{"path":"/a"}""", 12)
        val event = c.build("ok", 2_000).toolEvents.single()
        assertTrue(event.ok)
        assertNull(event.errorCode)
        assertNull(event.exitCode)
        assertEquals(12, event.durationMillis)
    }

    @Test
    fun nonJsonResultIsTreatedAsOkWithoutCodes() {
        val c = collector()
        c.recordToolResult("terminal", "not json", 5)
        c.recordToolResult("terminal", null, 5)
        val events = c.build("ok", 2_000).toolEvents
        assertEquals(2, events.size)
        assertTrue(events.all { it.ok && it.errorCode == null && it.exitCode == null })
    }

    @Test
    fun terminalFailureKeepsExitCodeWithoutErrorCode() {
        val c = collector()
        c.recordToolResult("terminal", """{"ok":false,"exit_code":1}""", 30)
        val evidence = c.build("failed", 2_000)
        val event = evidence.toolEvents.single()
        assertFalse(event.ok)
        assertNull(event.errorCode)
        assertEquals(1, event.exitCode)
        assertEquals(listOf("tool:terminal:exit=1"), evidence.failureKeys())
    }

    @Test
    fun fileFailureKeepsErrorCode() {
        val c = collector()
        c.recordToolResult("read_file", """{"ok":false,"code":"FILE_NOT_FOUND"}""", 8)
        val evidence = c.build("failed", 2_000)
        assertEquals(listOf("tool:read_file:error=FILE_NOT_FOUND"), evidence.failureKeys())
    }

    @Test
    fun nullExitCodeIsNotReadAsZero() {
        val c = collector()
        c.recordToolResult("terminal_job", """{"ok":false,"code":"JOB_NOT_FOUND","exit_code":null}""", 4)
        val event = c.build("failed", 2_000).toolEvents.single()
        assertNull(event.exitCode)
        assertEquals("JOB_NOT_FOUND", event.errorCode)
    }

    @Test
    fun negativeDurationIsClampedToZero() {
        val c = collector()
        c.recordToolResult("terminal", """{"ok":true}""", -50)
        assertEquals(0, c.build("ok", 2_000).toolEvents.single().durationMillis)
    }

    @Test
    fun turnsTrackHighestRound() {
        val c = collector()
        c.roundStarted(1)
        c.roundStarted(3)
        c.roundStarted(2)
        assertEquals(3, c.build("ok", 2_000).turns)
    }

    @Test
    fun approvalWaitsAccumulateCountAndMillis() {
        val c = collector()
        c.approvalWait(60_000)
        c.approvalWait(80_000)
        c.approvalWait(-1)
        val evidence = c.build("ok", 2_000)
        assertEquals(3, evidence.approvalWaits)
        assertEquals(140_000, evidence.approvalWaitMillis)
    }

    @Test
    fun firstUserMessageKeepsFirstNonEmptyAndTruncates() {
        val c = collector()
        c.firstUserMessage("   ")
        c.firstUserMessage("把文件处理一下")
        c.firstUserMessage("后来的话不算第一条")
        val long = "很长的用户原话".repeat(200)
        c.userCorrection(long)
        val evidence = c.build("ok", 2_000)
        assertEquals("把文件处理一下", evidence.firstUserMessage)
        assertEquals(EvolutionRunEvidence.MAX_USER_TEXT_CHARS, evidence.userCorrection!!.length)
    }

    @Test
    fun evidenceIdsCoverEveryRecordedTool() {
        val c = collector()
        c.recordToolResult("terminal", """{"ok":false,"exit_code":1}""", 1)
        c.recordToolResult("read_file", """{"ok":true}""", 1)
        val ids = c.build("failed", 2_000).evidenceIds()
        assertTrue(ids.contains("run:r1"))
        assertTrue(ids.contains("run:r1/tool:terminal"))
        assertTrue(ids.contains("tool:read_file"))
    }

    @Test
    fun buildSnapshotIsIndependentOfLaterRecords() {
        val c = collector()
        c.recordToolResult("terminal", """{"ok":true}""", 1)
        val first = c.build("ok", 2_000)
        c.recordToolResult("terminal", """{"ok":false,"exit_code":1}""", 1)
        assertEquals(1, first.toolEvents.size)
        assertEquals(2, c.build("failed", 3_000).toolEvents.size)
    }
}