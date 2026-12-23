package io.github.mangi.eta.agent.accessibility

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AccessibilityAdbBindingTest {
    @Test
    fun `component list is written as one quoted argument`() {
        val value = "a.B/.S:io.github.mangi.eta/" +
            "io.github.mangi.eta.agent.accessibility.AgentAccessibilityService"

        assertEquals(
            "settings --user 0 put secure enabled_accessibility_services " +
                "'$value'",
            accessibilityServiceWriteCommand(value),
        )
    }

    @Test
    fun `single quotes in the value do not break out of the shell argument`() {
        assertEquals(
            "settings --user 0 put secure enabled_accessibility_services 'a'\\''b'",
            accessibilityServiceWriteCommand("a'b"),
        )
    }

    @Test
    fun `read command targets the same user namespace`() {
        assertEquals(
            "settings --user 0 get secure enabled_accessibility_services",
            accessibilityServiceReadCommand(),
        )
    }

    @Test
    fun `watchdog rebinds only when adb is connected and the service stayed enabled`() {
        assertTrue(
            shouldWatchdogRebind(
                adbConnected = true,
                serviceAvailable = false,
                enabledInSettings = true,
            ),
        )
    }

    @Test
    fun `watchdog leaves a healthy service alone`() {
        assertFalse(
            shouldWatchdogRebind(
                adbConnected = true,
                serviceAvailable = true,
                enabledInSettings = true,
            ),
        )
    }

    @Test
    fun `watchdog does not fight a manual disable`() {
        assertFalse(
            shouldWatchdogRebind(
                adbConnected = true,
                serviceAvailable = false,
                enabledInSettings = false,
            ),
        )
    }

    @Test
    fun `watchdog stays idle without adb`() {
        assertFalse(
            shouldWatchdogRebind(
                adbConnected = false,
                serviceAvailable = false,
                enabledInSettings = true,
            ),
        )
    }
}