package io.github.mangi.eta.agent.approval

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentAutoReviewerTest {
    @Test
    fun parsesStrictJsonAndToleratesCodeFences() {
        val allow = AgentAutoReviewer.parseResult("""```json
            {"decision":"allow","reason":"用户明确要求删除临时目录"}
        ```""")
        assertEquals(AgentAutoReviewDecision.ALLOW, allow?.decision)
        assertEquals("用户明确要求删除临时目录", allow?.reason)

        val ask = AgentAutoReviewer.parseResult("""{"decision":"ask","reason":"用户没有授权重启"}""")
        assertEquals(AgentAutoReviewDecision.ASK, ask?.decision)

        assertNull(AgentAutoReviewer.parseResult("not json"))
        assertNull(AgentAutoReviewer.parseResult("""{"decision":"maybe"}"""))
        assertNull(AgentAutoReviewer.parseResult(""))
    }

    @Test
    fun promptCarriesUserAuthorizationAndPendingOperation() {
        val messages = AgentAutoReviewer.buildMessages(
            AgentAutoReviewInput(
                category = AgentApprovalCategory.COMMAND,
                toolName = "execute_shell",
                argumentsJson = """{"command":"rm -rf /sdcard/tmp/demo"}""",
                latestUserMessage = "把 /sdcard/tmp/demo 删掉",
                recentUserMessages = listOf("先看看目录"),
                recentActivity = listOf("ls /sdcard/tmp/demo"),
            ),
        )
        assertEquals(2, messages.length())
        val system = messages.getJSONObject(0).getString("content")
        val user = messages.getJSONObject(1).getString("content")
        assertTrue(system.contains("DSH auto-review"))
        assertTrue(system.contains("只输出一个 JSON 对象"))
        assertTrue(user.contains("把 /sdcard/tmp/demo 删掉"))
        assertTrue(user.contains("rm -rf /sdcard/tmp/demo"))
        assertTrue(user.contains("ls /sdcard/tmp/demo"))
    }
}
