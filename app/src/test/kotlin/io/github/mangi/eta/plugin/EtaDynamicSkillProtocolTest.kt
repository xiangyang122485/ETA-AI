package io.github.mangi.eta.plugin

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class EtaDynamicSkillProtocolTest {
    @Test
    fun `list parser accepts object and array forms and namespaces ids`() {
        val objectForm = JSONObject().put(
            "skills",
            org.json.JSONArray().put(
                JSONObject()
                    .put("id", "guide")
                    .put("name", "Guide")
                    .put("description", "How to use")
                    .put("hasScripts", true)
                    .put("hasReferences", true),
            ),
        ).toString()
        val parsed = EtaDynamicSkillProtocol.parseList("repo", objectForm).single()
        assertEquals("repo.guide", parsed.id)
        assertEquals("guide", parsed.rawId)
        assertEquals("Guide", parsed.name)
        assertTrue(parsed.hasScripts)
        assertTrue(parsed.hasReferences)
        assertFalse(parsed.hasAssets)

        val arrayForm = org.json.JSONArray().put(
            JSONObject().put("id", "other").put("name", "Other"),
        ).toString()
        assertEquals(listOf("repo.other"), EtaDynamicSkillProtocol.parseList("repo", arrayForm).map { it.id })
    }

    @Test
    fun `list parser rejects duplicates invalid ids and oversized batches`() {
        val duplicate = JSONObject().put(
            "skills",
            org.json.JSONArray()
                .put(JSONObject().put("id", "same").put("name", "One"))
                .put(JSONObject().put("id", "same").put("name", "Two")),
        ).toString()
        assertTrue(runCatching { EtaDynamicSkillProtocol.parseList("repo", duplicate) }.isFailure)

        val invalidId = JSONObject().put(
            "skills",
            org.json.JSONArray().put(JSONObject().put("id", "../escape").put("name", "Bad")),
        ).toString()
        assertTrue(runCatching { EtaDynamicSkillProtocol.parseList("repo", invalidId) }.isFailure)

        val tooMany = JSONObject().put(
            "skills",
            org.json.JSONArray().also { array ->
                repeat(EtaDynamicSkillProtocol.MAX_SKILLS_PER_PROVIDER + 1) { index ->
                    array.put(JSONObject().put("id", "skill$index").put("name", "Skill $index"))
                }
            },
        ).toString()
        assertTrue(runCatching { EtaDynamicSkillProtocol.parseList("repo", tooMany) }.isFailure)
    }

    @Test
    fun `read parser requires a bounded body and valid references`() {
        val parsed = EtaDynamicSkillProtocol.parseRead(
            JSONObject()
                .put("name", "Release")
                .put("description", "Checklist")
                .put("body", "# Release")
                .put("references", org.json.JSONArray().put("refs/a.md"))
                .toString(),
        )
        assertEquals("Release", parsed?.name)
        assertEquals("Checklist", parsed?.description)
        assertEquals("# Release", parsed?.body)
        assertEquals(listOf("refs/a.md"), parsed?.references)

        assertNull(EtaDynamicSkillProtocol.parseRead(JSONObject().put("body", " ").toString()))
        assertNull(EtaDynamicSkillProtocol.parseRead("not json"))
        assertNull(
            EtaDynamicSkillProtocol.parseRead(
                JSONObject()
                    .put("body", "x".repeat(EtaDynamicSkillProtocol.MAX_BODY_BYTES + 1))
                    .toString(),
            ),
        )
        assertNull(
            EtaDynamicSkillProtocol.parseRead(
                JSONObject()
                    .put("body", "ok")
                    .put("references", org.json.JSONArray().put(123))
                    .toString(),
            ),
        )
    }
}
