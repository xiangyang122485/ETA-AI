package io.github.mangi.eta.agent.tool

import io.github.mangi.eta.agent.evolution.EvolutionProposalReview
import io.github.mangi.eta.agent.evolution.EvolutionSkillProposal
import io.github.mangi.eta.agent.evolution.EvolutionSuggestionStore
import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EvolutionToolsTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private fun suggestionStore(): EvolutionSuggestionStore =
        EvolutionSuggestionStore(File(temporary.root, "suggestions.jsonl")).also { store ->
            store.remember(
                proposal = PROPOSAL,
                review = REVIEW,
                evidenceRefs = PROPOSAL.evidenceRefs,
                sourceRunId = "r1",
                conversationId = "c1",
                installedSkillKeys = emptySet(),
            )
        }

    private fun tools(store: EvolutionSuggestionStore, enabled: Boolean = true) =
        EvolutionTools(suggestionStore = store, masterEnabled = { enabled })

    @Test
    fun statusListsSuggestionsWithTheirPlanAndReview() {
        val store = suggestionStore()
        val json = JSONObject(tools(store).status(JSONObject()))

        assertTrue(json.getBoolean("ok"))
        assertEquals(1, json.getInt("total"))
        val item = json.getJSONArray("items").getJSONObject(0)
        assertEquals("日志排错流程", item.getString("name"))
        assertEquals(3, item.getJSONArray("steps").length())
        assertTrue(item.getString("review_reason").isNotBlank())
        assertTrue(json.getString("injection").contains("不会注入"))
    }

    @Test
    fun statusFiltersByStateAndPages() {
        val store = suggestionStore()
        val pending = JSONObject(tools(store).status(JSONObject().put("target", "pending")))
        val dismissed = JSONObject(tools(store).status(JSONObject().put("target", "dismissed")))

        assertEquals(1, pending.getInt("total"))
        assertEquals(0, dismissed.getInt("total"))

        val page = JSONObject(
            tools(store).status(JSONObject().put("target", "all").put("limit", 1).put("offset", 0)),
        )
        assertFalse(page.getBoolean("has_more"))
    }

    @Test
    fun dismissMarksTheSuggestionAndReportsNoChangeOnRepeat() {
        val store = suggestionStore()
        val id = store.pending().single().id
        val first = JSONObject(tools(store).delete(JSONObject().put("target", "suggestion").put("id", id)))
        val second = JSONObject(tools(store).delete(JSONObject().put("target", "suggestion").put("id", id)))

        assertTrue(first.getBoolean("changed"))
        assertTrue(first.getBoolean("record_retained"))
        assertFalse(second.getBoolean("changed"))
        assertTrue(second.getBoolean("already_dismissed"))
        assertTrue(store.pending().isEmpty())
        assertEquals(1, store.all().size)
    }

    @Test
    fun dismissRequiresARealIdAndDoesNotTouchSkills() {
        val store = suggestionStore()
        val missing = JSONObject(
            tools(store).delete(JSONObject().put("target", "suggestion").put("id", "missing")),
        )

        assertFalse(missing.getBoolean("ok"))
        assertEquals("NOT_FOUND", missing.getString("code"))
        assertEquals(1, store.pending().size)
    }

    @Test
    fun aDisabledSwitchRefusesDismissAndSaysSo() {
        val store = suggestionStore()
        val id = store.pending().single().id
        val json = JSONObject(
            tools(store, enabled = false).delete(JSONObject().put("target", "suggestion").put("id", id)),
        )

        assertFalse(json.getBoolean("ok"))
        assertEquals("EVOLUTION_DISABLED", json.getString("code"))
        assertEquals(1, store.pending().size)
    }

    @Test
    fun legacyTargetsAreRejectedInsteadOfSilentlyDoingNothing() {
        val json = JSONObject(tools(suggestionStore()).delete(JSONObject().put("target", "lesson").put("id", "l1")))

        assertFalse(json.getBoolean("ok"))
        assertEquals("INVALID_ARGUMENT", json.getString("code"))
    }

    private companion object {
        val PROPOSAL = EvolutionSkillProposal(
            name = "日志排错流程",
            summary = "按顺序读取日志、定位报错并给出修复",
            whenToUse = "需要从应用日志里定位报错原因时",
            whyReusable = "只依赖日志读取与终端命令",
            steps = listOf("读取日志", "筛选错误行", "写出修复建议"),
            evidenceRefs = listOf("run:r1/tool:read_file", "run:r1/tool:terminal"),
            confidence = 0.82,
        )
        val REVIEW = EvolutionProposalReview(
            accepted = true,
            reason = "每一步都有成功证据",
            attribution = "reusable_method",
            confidence = 0.86,
        )
    }
}
