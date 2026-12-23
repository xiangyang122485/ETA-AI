package io.github.mangi.eta.ui.app

import io.github.mangi.eta.ui.components.pane.PluginHomeShortcut
import io.github.mangi.eta.ui.components.pane.activePluginHomeShortcuts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginHomeShortcutSlotTest {
    @Test
    fun onlyCurrentWellFormedGenerationBoundDataEntriesAreReturned() {
        val current = PluginHomeShortcut("demo.plugin", 4, "demo.plugin.home", "demo.plugin.open", "Open workspace", "A safe summary")
        val stale = current.copy(id = "demo.plugin.stale", ownerGeneration = 3)
        val duplicate = current.copy(title = "Ignored duplicate")
        val badPage = current.copy(id = "demo.plugin.other", pageId = "../settings")
        val tooLong = current.copy(id = "demo.plugin.long", summary = "x".repeat(121))
        val invalid = current.copy(id = "invalid id")
        val calls = mutableListOf<Pair<String, Long>>()

        val result = activePluginHomeShortcuts(
            listOf(current, stale, duplicate, badPage, tooLong, invalid),
        ) { owner, generation ->
            calls += owner to generation
            generation == 4L
        }

        assertEquals(listOf(current), result)
        assertTrue(calls.contains("demo.plugin" to 3L))
        assertTrue(calls.contains("demo.plugin" to 4L))
    }

    @Test
    fun noEntriesAreVisibleWhenOwnersAreInactive() {
        val entry = PluginHomeShortcut("demo.plugin", 1, "demo.plugin.home", "demo.plugin.open", "Open")
        assertTrue(activePluginHomeShortcuts(listOf(entry)) { _, _ -> false }.isEmpty())
        assertTrue(activePluginHomeShortcuts(emptyList()) { _, _ -> true }.isEmpty())
    }
}
