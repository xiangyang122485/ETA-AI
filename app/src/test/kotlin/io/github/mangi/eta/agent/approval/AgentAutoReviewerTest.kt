package io.github.mangi.eta.agent.approval

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentAutoReviewerTest {
    @Test
    fun parsesBatchVerdictsAndToleratesCodeFences() {
        val parsed = AgentAutoReviewer.parseVerdicts(
            """```json
            {"verdicts":[
              {"index":2,"risk":"medium","userApproval":"indirect","rationale":"要改系统设置，代理自行决定","outcome":"deny"},
              {"index":1,"risk":"low","userApproval":"direct","rationale":"用户明确要看目录","outcome":"allow"}
            ]}
            ```""",
            expectedCount = 2,
        )
        val verdicts = (parsed as AgentAutoReviewParse.Ok).verdicts
        assertEquals(listOf(1, 2), verdicts.map { it.index })
        assertEquals(AgentAutoReviewDecision.ALLOW, verdicts[0].outcome)
        assertEquals(AgentAutoReviewRisk.MEDIUM, verdicts[1].risk)
        assertEquals(AgentAutoReviewRelation.INDIRECT, verdicts[1].userApproval)
        assertEquals(AgentAutoReviewDecision.DENY, verdicts[1].outcome)
    }

    @Test
    fun rejectsMalformedOrIncompleteVerdicts() {
        assertTrue(AgentAutoReviewer.parseVerdicts("not json", 1) is AgentAutoReviewParse.Error)
        assertTrue(AgentAutoReviewer.parseVerdicts("""{"verdicts":[]}""", 1) is AgentAutoReviewParse.Error)
        assertTrue(
            AgentAutoReviewer.parseVerdicts(
                """{"verdicts":[{"index":1,"risk":"high","userApproval":"direct","rationale":"","outcome":"allow"}]}""",
                1,
            ) is AgentAutoReviewParse.Error,
        )
        assertTrue(
            AgentAutoReviewer.parseVerdicts(
                """{"verdicts":[{"index":1,"risk":"low","userApproval":"forbidden","rationale":"用户禁止","outcome":"allow"}]}""",
                1,
                strict = true,
            ) is AgentAutoReviewParse.Error,
        )
        assertTrue(
            AgentAutoReviewer.parseVerdicts(
                """{"verdicts":[{"index":1,"risk":"low","userApproval":"direct","rationale":"ok","outcome":"allow"},{"index":1,"risk":"low","userApproval":"direct","rationale":"dup","outcome":"allow"}]}""",
                2,
            ) is AgentAutoReviewParse.Error,
        )
    }

    @Test
    fun promptCarriesTrustedUserMessagesAndAllPendingCalls() {
        val messages = AgentAutoReviewer.buildMessages(
            AgentAutoReviewInput(
                pendingCalls = listOf(
                    AgentAutoReviewCall(1, "execute_shell", """{"command":"rm -rf /sdcard/tmp/demo"}"""),
                    AgentAutoReviewCall(2, "read_file", """{"path":"/sdcard/tmp/demo/a.txt"}"""),
                ),
                trustedUserMessages = listOf("先看看目录", "把 /sdcard/tmp/demo 删掉"),
                contextMessages = listOf("定时任务提示（不可授权）：每周清理临时目录"),
                recentAssistantMessages = listOf("我先列一下目录内容"),
            ),
            strict = true,
        )
        assertEquals(2, messages.length())
        val system = messages.getJSONObject(0).getString("content")
        val user = messages.getJSONObject(1).getString("content")
        assertTrue(system.contains("DSH auto-permission reviewer"))
        assertTrue(system.contains("DeepSeek 严格规则"))
        assertTrue(system.contains("只输出一个 JSON 对象"))
        assertTrue(user.contains("把 /sdcard/tmp/demo 删掉"))
        assertTrue(user.contains("execute_shell"))
        assertTrue(user.contains("rm -rf /sdcard/tmp/demo"))
        assertTrue(user.contains("read_file"))
        assertTrue(user.contains("不可信"))
        assertTrue(user.contains("定时任务提示"))
    }

    @Test
    fun safeCallsMatchDshStyleReadOnlyRule() {
        assertTrue(AgentAutoReviewer.isSafeCall("read_file"))
        assertTrue(AgentAutoReviewer.isSafeCall("list_directory"))
        assertTrue(AgentAutoReviewer.isSafeCall("ask_user"))
        assertFalse(AgentAutoReviewer.isSafeCall("execute_shell"))
        assertFalse(AgentAutoReviewer.isSafeCall("write_file"))
        assertFalse(AgentAutoReviewer.isSafeCall("plugin_demo_image"))
        assertFalse(AgentAutoReviewer.isSafeCall("wifi_credentials"))
        assertFalse(AgentAutoReviewer.isSafeCall("get_clipboard"))
        assertTrue(AgentAutoReviewer.usesStrictRules("deepseek-chat"))
        assertFalse(AgentAutoReviewer.usesStrictRules("gpt-4o"))
    }
}