package io.github.mangi.eta.plugin

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UiPageContributionTest {
    @Test
    fun resolvedSectionsAppliesLiveTargetKeysInOrder() {
        val page = page(
            JSONObject()
                .put("kind", "text")
                .put("key", "base")
                .put("text", "base"),
            JSONObject().put("slotId", "page.body").put("operation", "replace")
                .put("key", "replacement").put("targetKey", "base").put("text", "replacement"),
            JSONObject().put("slotId", "page.body").put("operation", "wrap")
                .put("key", "wrapped").put("targetKey", "replacement").put("text", "wrapper"),
            JSONObject().put("slotId", "page.body").put("operation", "add")
                .put("key", "added").put("text", "added"),
        )

        val resolved = page.resolvedSections()
        assertEquals(listOf("wrapped", "added"), resolved.map { it.getString("key") })
        assertEquals("replacement", resolved[0].getJSONArray("children").getJSONObject(0).getString("text"))
    }

    @Test
    fun resolvedSectionsRejectsUnknownFieldsAndDuplicateKeys() {
        val unknownField = page(JSONObject().put("kind", "text").put("text", "ok").put("extra", true))
        val duplicate = page(
            JSONObject().put("kind", "text").put("key", "same").put("text", "one"),
            JSONObject().put("kind", "text").put("key", "same").put("text", "two"),
        )

        assertTrue(runCatching { unknownField.resolvedSections() }.isFailure)
        assertTrue(runCatching { duplicate.resolvedSections() }.isFailure)
    }

    @Test
    fun resolvedSectionsRejectsUnsupportedVersionAndNonStringSectionKey() {
        val unsupportedVersion = page(JSONObject().put("kind", "text").put("text", "ok")).copy(
            spec = JSONObject().put("version", 1.5).put("sections", JSONArray()
                .put(JSONObject().put("kind", "text").put("text", "ok"))),
        )
        val stringVersion = page(JSONObject().put("kind", "text").put("text", "ok")).copy(
            spec = JSONObject().put("version", "1").put("sections", JSONArray()
                .put(JSONObject().put("kind", "text").put("text", "ok"))),
        )
        val nonStringKey = page(
            JSONObject().put("kind", "text").put("key", 12).put("text", "ok"),
        )

        assertTrue(runCatching { unsupportedVersion.resolvedSections() }.isFailure)
        assertTrue(runCatching { stringVersion.resolvedSections() }.isFailure)
        assertTrue(runCatching { nonStringKey.resolvedSections() }.isFailure)
    }

    @Test
    fun resolvedSectionsRejectsUnknownOperationFieldsAndDeadTargets() {
        val unknownField = page(
            JSONObject().put("slotId", "page.body").put("operation", "add")
                .put("key", "added").put("text", "added").put("unexpected", true),
        )
        val deadTarget = page(
            JSONObject().put("kind", "text").put("key", "base").put("text", "base"),
            JSONObject().put("slotId", "page.body").put("operation", "replace")
                .put("key", "replacement").put("targetKey", "base").put("text", "replacement"),
            JSONObject().put("slotId", "page.body").put("operation", "wrap")
                .put("key", "stale").put("targetKey", "base").put("text", "stale"),
        )

        assertTrue(runCatching { unknownField.resolvedSections() }.isFailure)
        assertTrue(runCatching { deadTarget.resolvedSections() }.isFailure)
    }

    private fun page(vararg entries: JSONObject): UiPageContribution = UiPageContribution(
        id = "demo.page",
        title = "Demo",
        spec = JSONObject().put("version", 1).put("sections", JSONArray()).put("slotOperations", JSONArray()).apply {
            entries.forEach { entry ->
                if (entry.has("operation")) getJSONArray("slotOperations").put(entry)
                else getJSONArray("sections").put(entry)
            }
        },
    )
}
