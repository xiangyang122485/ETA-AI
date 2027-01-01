package io.github.mangi.eta.agent.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SystemPromptRegistryTest {
    @Test
    fun pluginSectionShadowsHostAndFallsBackInNextScope() {
        val first = SystemPromptRegistry("preset:first", SystemPromptRegistry.nextGeneration())
        first.registerHost("custom_slot", 500, "HOST")
        first.registerPlugin(
            name = "custom_slot",
            order = 501,
            text = "PLUGIN",
            complete = false,
            ownerId = "fixture.owner",
            ownerGeneration = 7,
            preserveHostOrder = true,
        )
        assertEquals("PLUGIN", first.orderedEntries().single().text)

        // 插件卸载/重装后的下一次装配只重建注册表，不保留旧插件文本。
        val next = SystemPromptRegistry("preset:first", SystemPromptRegistry.nextGeneration())
        next.registerHost("custom_slot", 500, "HOST")
        assertEquals("HOST", next.orderedEntries().single().text)
        assertTrue(first.presetGeneration < next.presetGeneration)
    }

    @Test
    fun presetOverridesStayInsideTheirOwnScopeAndCanBlockSections() {
        val first = SystemPromptRegistry("preset:first", SystemPromptRegistry.nextGeneration())
        first.registerHost(AgentPromptSegmentIds.CORE, 100, "CORE")
        first.applyPresetOverride(AgentPromptSegmentIds.CORE, "PRESET_CORE")
        assertEquals("PRESET_CORE", first.entry(AgentPromptSegmentIds.CORE)?.text)

        val second = SystemPromptRegistry("preset:second", SystemPromptRegistry.nextGeneration())
        second.registerHost(AgentPromptSegmentIds.CORE, 100, "CORE")
        second.applyPresetOverride(AgentPromptSegmentIds.CORE, "")
        assertNull(second.entry(AgentPromptSegmentIds.CORE)?.text)
        assertTrue(second.orderedEntries().isEmpty())
        assertEquals("PRESET_CORE", first.entry(AgentPromptSegmentIds.CORE)?.text)
    }

    @Test
    fun conflictingCompleteSectionsFailInsteadOfPickingLast() {
        val registry = SystemPromptRegistry("preset:first", SystemPromptRegistry.nextGeneration())
        registry.registerPlugin(
            name = "one",
            order = 1,
            text = "ONE",
            complete = true,
            ownerId = "a",
            ownerGeneration = 1,
            preserveHostOrder = false,
        )
        registry.registerPlugin(
            name = "two",
            order = 2,
            text = "TWO",
            complete = true,
            ownerId = "b",
            ownerGeneration = 1,
            preserveHostOrder = false,
        )
        val failure = assertThrows(SystemPromptConflictException::class.java) { registry.resolveComplete() }
        assertTrue(failure.message.orEmpty().contains("one"))
        assertTrue(failure.message.orEmpty().contains("two"))
    }

    @Test
    fun toolGuidanceSectionsFollowVisibleToolSet() {
        val registry = SystemPromptRegistry("preset:first", SystemPromptRegistry.nextGeneration())
        registry.registerHost(
            AgentPromptSegmentIds.TERMINAL,
            1000,
            "TERMINAL_GUIDANCE",
            toolId = PromptToolIds.TERMINAL,
        )
        registry.registerHost(
            AgentPromptSegmentIds.SCREEN,
            130,
            "SCREEN_GUIDANCE",
            toolId = PromptToolIds.DEVICE_DIRECT,
        )
        registry.registerHost(AgentPromptSegmentIds.CORE, 100, "CORE")

        val withoutTerminal = registry.orderedEntries(setOf(PromptToolIds.DEVICE_DIRECT)).map { it.name }
        assertFalse(AgentPromptSegmentIds.TERMINAL in withoutTerminal)
        assertTrue(AgentPromptSegmentIds.SCREEN in withoutTerminal)
        assertTrue(AgentPromptSegmentIds.CORE in withoutTerminal)

        val withTerminal = registry.orderedEntries(setOf(PromptToolIds.TERMINAL)).map { it.name }
        assertTrue(AgentPromptSegmentIds.TERMINAL in withTerminal)
        assertFalse(AgentPromptSegmentIds.SCREEN in withTerminal)
    }
}
