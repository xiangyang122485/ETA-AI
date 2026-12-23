package io.github.mangi.eta.agent.evolution

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EvolutionLessonStoreTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private fun store(file: File = File(temporary.root, "evolution.jsonl")) = EvolutionLessonStore(file)

    private fun lesson(
        trigger: String = "一次性安装命令",
        mistake: String = "用 terminal_daemon 轮询日志",
        correction: String = "用 terminal 或 terminal_job 读一次结果",
        evidence: List<String> = listOf("run:1/tool:26"),
        confidence: Double = 0.6,
        id: String = "l_1",
        at: Long = 1_000,
    ) = EvolutionLesson(
        id = id,
        scope = EvolutionScope.Device,
        trigger = trigger,
        mistake = mistake,
        correction = correction,
        evidenceRefs = evidence,
        confidence = confidence,
        hits = 1,
        createdAtMillis = at,
        lastSeenMillis = at,
    )

    @Test
    fun rememberPersistsAcrossReopen() {
        val file = File(temporary.root, "evolution.jsonl")
        store(file).remember(lesson())

        val saved = store(file).get("l_1")

        assertNotNull(saved)
        assertEquals("用 terminal 或 terminal_job 读一次结果", saved!!.correction)
        assertEquals(EvolutionStatus.Active, saved.status)
    }

    @Test
    fun duplicateMergesHitsAndEvidence() {
        val store = store()
        val first = store.remember(lesson())
        val second = store.remember(
            lesson(evidence = listOf("run:2/tool:2"), confidence = 0.9, at = 2_000),
        )

        assertEquals(first.id, second.id)
        assertEquals(2, second.hits)
        assertEquals(listOf("run:1/tool:26", "run:2/tool:2"), second.evidenceRefs)
        assertEquals(0.9, second.confidence, 0.0001)
        assertEquals(2_000, second.lastSeenMillis)
        assertEquals(1, store.all().size)
    }

    @Test
    fun suspendedLessonStaysOutOfActiveUntilReactivated() {
        val store = store()
        store.remember(lesson())

        store.suspend("l_1")
        assertTrue(store.active().isEmpty())
        assertEquals(1, store.all().size)

        store.activate("l_1")
        assertEquals(1, store.active().size)
    }

    @Test
    fun revokedLessonIsNotMergedIntoActiveAgain() {
        val store = store()
        store.remember(lesson())
        store.revoke("l_1")

        val fresh = store.remember(lesson(id = "l_2", at = 2_000))

        assertEquals("l_2", fresh.id)
        assertEquals(EvolutionStatus.Revoked, store.get("l_1")!!.status)
        assertEquals(2, store.all().size)
    }

    @Test
    fun malformedLineDoesNotBreakReplay() {
        val file = File(temporary.root, "evolution.jsonl")
        store(file).remember(lesson())
        file.appendText("{not json\n\n")

        assertNotNull(store(file).get("l_1"))
    }

    @Test
    fun lessonWithoutEvidenceIsRejected() {
        try {
            store().remember(lesson(evidence = emptyList()))
            fail("expected rejection")
        } catch (_: IllegalArgumentException) {
        }
    }
}
