package io.github.mangi.eta.agent.evolution

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EvolutionSkillDraftStoreTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private val file get() = File(temporary.root, "skill-drafts.jsonl")

    private fun candidate(name: String = "daily-report") =
        EvolutionSkillCandidate(name, "汇总日报", listOf("取日志", "摘报错"))

    @Test
    fun draftedSkillSurvivesReplay() {
        val store = EvolutionSkillDraftStore(file, nowMillis = { 42L }, newId = { "draft_1" })

        val outcome = store.remember(candidate(), "run-9", listOf("run:run-9"), emptySet())

        val draft = (outcome as EvolutionDraftResult.Drafted).draft
        assertEquals("draft_1", draft.id)
        assertEquals("daily-report", draft.skillId)
        assertEquals(listOf("run:run-9"), draft.evidenceRefs)

        val restored = EvolutionSkillDraftStore(file).all().single()
        assertEquals(draft, restored)
    }

    @Test
    fun anInstalledSkillWithTheSameNameIsNotTakenOver() {
        val store = EvolutionSkillDraftStore(file)

        val outcome = store.remember(candidate(), "run-9", emptyList(), setOf("daily-report"))

        assertTrue(outcome is EvolutionDraftResult.Rejected)
        assertTrue(
            "拒收原因要说明是同名技能：${(outcome as EvolutionDraftResult.Rejected).reason}",
            outcome.reason.contains("daily-report"),
        )
        assertEquals(0, store.all().size)
        assertFalse("拒收不应写盘", file.exists())
    }

    /** 同一条流程再次起草时按更新处理，id 不变，撤销过的记录也会回到生效。 */
    @Test
    fun theSameNameUpdatesTheExistingDraft() {
        var nextId = 0
        val store = EvolutionSkillDraftStore(file, nowMillis = { 1L }, newId = { "draft_${++nextId}" })
        val first = (store.remember(candidate(), "run-1", emptyList(), emptySet()) as EvolutionDraftResult.Drafted)
        store.revoke(first.draft.id)

        val second = store.remember(
            EvolutionSkillCandidate("daily-report", "新的说明", listOf("只取未读")),
            "run-2",
            emptyList(),
            setOf("daily-report"),
        )

        val draft = (second as EvolutionDraftResult.Drafted).draft
        assertTrue(second.updated)
        assertEquals(first.draft.id, draft.id)
        assertEquals("新的说明", draft.summary)
        assertEquals(EvolutionStatus.Active, draft.status)
        assertEquals(1, store.all().size)
    }

    @Test
    fun revokedStatusSurvivesReplayAndCanBeRestored() {
        val store = EvolutionSkillDraftStore(file, nowMillis = { 1L }, newId = { "draft_1" })
        val draft = (store.remember(candidate(), "run-1", emptyList(), emptySet()) as EvolutionDraftResult.Drafted).draft

        store.revoke(draft.id)

        assertEquals(EvolutionStatus.Revoked, EvolutionSkillDraftStore(file).get(draft.id)!!.status)
        val restored = EvolutionSkillDraftStore(file)
        assertNotNull(restored.activate(draft.id))
        assertEquals(EvolutionStatus.Active, EvolutionSkillDraftStore(file).get(draft.id)!!.status)
        assertNull("不存在的 id 不该造出记录", restored.activate("missing"))
    }

    @Test
    fun markdownCarriesFrontmatterAndNumberedSteps() {
        val store = EvolutionSkillDraftStore(file, nowMillis = { 1L }, newId = { "draft_1" })
        val draft = (store.remember(
            EvolutionSkillCandidate("daily\nreport", "汇总日报", listOf("取日志\n只看报错", "摘报错")),
            "run-1",
            listOf("run:run-1"),
            emptySet(),
        ) as EvolutionDraftResult.Drafted).draft

        val markdown = draft.toSkillMarkdown()

        assertTrue("frontmatter 必须可被技能解析器识别：$markdown", markdown.startsWith("---\n"))
        assertTrue("技能名要压成单行：$markdown", markdown.contains("name: daily report\n"))
        assertTrue("起草记录要能在 metadata 里核对：$markdown", markdown.contains("eta-draft-id: draft_1"))
        assertTrue("来源运行要留下：$markdown", markdown.contains("eta-source-run: run-1"))
        assertTrue("步骤要有序号：$markdown", markdown.contains("1. 取日志 只看报错"))
        assertTrue("步骤要有序号：$markdown", markdown.contains("2. 摘报错"))
    }
}
