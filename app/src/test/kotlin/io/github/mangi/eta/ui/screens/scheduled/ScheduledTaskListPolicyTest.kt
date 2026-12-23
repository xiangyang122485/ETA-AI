package io.github.mangi.eta.ui.screens.scheduled

import io.github.mangi.eta.data.model.ScheduledTask
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScheduledTaskListPolicyTest {
    @Test
    fun ownerLabelSeparatesPluginTasksFromRegularTasks() {
        assertEquals(
            "Plugins · com.example.worker",
            scheduledTaskOwnerLabel(pluginTask(), "Plugins"),
        )
        assertNull(scheduledTaskOwnerLabel(regularTask(), "Plugins"))
    }

    @Test
    fun pluginTaskCanBeDisabledButNotReEnabledFromTheList() {
        val pluginTask = pluginTask()
        val regularTask = regularTask()

        assertTrue(canChangeScheduledTaskEnabled(pluginTask, enabled = false))
        assertFalse(canChangeScheduledTaskEnabled(pluginTask, enabled = true))
        assertTrue(canChangeScheduledTaskEnabled(regularTask, enabled = false))
        assertTrue(canChangeScheduledTaskEnabled(regularTask, enabled = true))
    }

    private fun pluginTask() = ScheduledTask(
        id = "plugin-task",
        name = "Plugin task",
        prompt = "Read status",
        pluginOwnerId = "com.example.worker",
        pluginActivationGeneration = 1,
    )

    private fun regularTask() = ScheduledTask(
        id = "regular-task",
        name = "Regular task",
        prompt = "Summarize status",
    )
}
