package io.github.mangi.eta.agent.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import io.github.mangi.eta.agent.model.provider.AgentModelClient

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AgentReflectionGuardTest {
    private fun call(name: String, args: String, id: String = "call-1") =
        AgentModelClient.ToolCall(id = id, name = name, argumentsJson = args)

    @Test
    fun `coordinate jitter within two pixels is the same action`() {
        val first = call("tap", """{"x":100,"y":200,"observation_id":"o1"}""")
        val second = call("tap", """{"x":101,"y":199,"observation_id":"o2"}""")
        assertTrue(AgentReflectionGuard.isSameAction(first, second))
    }

    @Test
    fun `different targets are different actions`() {
        val first = call("tap", """{"x":100,"y":200}""")
        val second = call("tap", """{"x":300,"y":200}""")
        assertFalse(AgentReflectionGuard.isSameAction(first, second))
    }

    @Test
    fun `element taps ignore the observation id but keep the index`() {
        val first = call("tap_element", """{"observation_id":"o1","index":7}""")
        val second = call("tap_element", """{"observation_id":"o2","index":7}""")
        val other = call("tap_element", """{"observation_id":"o1","index":8}""")
        assertTrue(AgentReflectionGuard.isSameAction(first, second))
        assertFalse(AgentReflectionGuard.isSameAction(first, other))
    }

    @Test
    fun `step batches compare nested coordinates with tolerance`() {
        val first = call("do_steps", """{"steps":[{"tool":"tap","args":{"x":10,"y":20}}]}""")
        val second = call("do_steps", """{"steps":[{"tool":"tap","args":{"x":11,"y":20}}]}""")
        val other = call("do_steps", """{"steps":[{"tool":"tap","args":{"x":40,"y":20}}]}""")
        assertTrue(AgentReflectionGuard.isSameAction(first, second))
        assertFalse(AgentReflectionGuard.isSameAction(first, other))
    }

    @Test
    fun `non gui tools do not participate`() {
        val first = call("shell", """{"cmd":"ls"}""")
        val second = call("shell", """{"cmd":"ls"}""")
        assertFalse(AgentReflectionGuard.isSameAction(first, second))
    }

    @Test
    fun `failure streaks remind once at threshold and reset after success`() {
        val tracker = AgentReflectionGuard.FailureStreakTracker()
        assertNull(tracker.record("terminal", false))
        assertNull(tracker.record("terminal", false))
        assertEquals(3, tracker.record("terminal", false))
        assertNull(tracker.record("terminal", false))
        assertNull(tracker.record("terminal", true))
        assertNull(tracker.record("terminal", false))
        assertNull(tracker.record("terminal", false))
        assertEquals(3, tracker.record("terminal", false))
    }

    @Test
    fun `write and commit failures name the direct write path`() {
        val message = AgentReflectionGuard.failureReminderMessage(1, "terminal", 3)
        assertTrue(message, message.contains("write_file"))
        assertTrue(message, message.contains("base64"))
        assertTrue(message, message.contains("连续失败 3 次"))

        val generic = AgentReflectionGuard.failureReminderMessage(1, "read_file", 3)
        assertFalse(generic, generic.contains("base64"))
    }

    @Test
    fun `failure and unchanged screens are ineffective`() {
        assertTrue(AgentReflectionGuard.isIneffective(AgentModelClient.ToolResult("""{"ok":false,"code":"TARGET_NOT_FOUND"}""")))
        assertTrue(
            AgentReflectionGuard.isIneffective(
                AgentModelClient.ToolResult("""{"ok":true,"after":{"change_verdict":"same"}}"""),
            ),
        )
        assertFalse(
            AgentReflectionGuard.isIneffective(
                AgentModelClient.ToolResult("""{"ok":true,"after":{"change_verdict":"changed"}}"""),
            ),
        )
        assertFalse(
            AgentReflectionGuard.isIneffective(
                AgentModelClient.ToolResult("""{"ok":true,"after":{"change_verdict":"unknown"}}"""),
            ),
        )
        assertFalse(AgentReflectionGuard.isIneffective(AgentModelClient.ToolResult("""{"ok":true}""")))
    }
}
