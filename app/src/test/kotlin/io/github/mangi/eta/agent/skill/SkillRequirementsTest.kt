package io.github.mangi.eta.agent.skill

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SkillRequirementsTest {

    @Test
    fun parseListScalarReadsFlowAndBlockLists() {
        assertEquals(
            listOf("com.example.one", "com.example.two"),
            SkillParser.parseListScalar("[com.example.one, com.example.two]"),
        )
        assertEquals(
            listOf("com.example.one", "com.example.two"),
            SkillParser.parseListScalar("  - com.example.one\n  - com.example.two"),
        )
        assertEquals(emptyList<String>(), SkillParser.parseListScalar(null))
        assertEquals(emptyList<String>(), SkillParser.parseListScalar("   "))
    }

    @Test
    fun parseListScalarTrimsQuotesAndRepeatedEntries() {
        assertEquals(
            listOf("com.example.one", "com.example.two"),
            SkillParser.parseListScalar("com.example.one, \"com.example.two\", com.example.one"),
        )
    }

    @Test
    fun missingDeclaredAppBlocksReading() {
        val entry = entry(requiresApps = listOf("com.example.one", "com.example.two"))
        val result = SkillCompatibilityChecker.evaluate(entry) { it == "com.example.one" }
        assertFalse(result.available)
        assertEquals("缺少该 Skill 依赖的应用：com.example.two", result.reason)
    }

    @Test
    fun everyDeclaredAppInstalledIsAvailable() {
        val entry = entry(requiresApps = listOf("com.example.one"))
        assertTrue(SkillCompatibilityChecker.evaluate(entry) { true }.available)
    }

    @Test
    fun noDeclaredAppsNeedsNoLookup() {
        var lookups = 0
        val entry = entry(requiresApps = emptyList())
        assertTrue(
            SkillCompatibilityChecker.evaluate(entry) {
                lookups += 1
                false
            }.available,
        )
        assertEquals(0, lookups)
    }

    @Test
    fun appleMentionInDescriptionDoesNotBlockOnAndroid() {
        val entry = entry(
            requiresApps = emptyList(),
            description = "Works with iOS and Apple HomeKit as well as Android.",
        )
        assertTrue(SkillCompatibilityChecker.evaluate(entry) { true }.available)
    }

    private fun entry(
        requiresApps: List<String>,
        description: String = "Test skill.",
    ): SkillIndexEntry = SkillIndexEntry(
        id = "test-skill",
        name = "test-skill",
        description = description,
        requiresApps = requiresApps,
        rootPath = "/tmp/test-skill",
        skillFilePath = "/tmp/test-skill/SKILL.md",
        hasScripts = false,
        hasReferences = false,
        hasAssets = false,
        hasEvals = false,
    )
}
