package io.github.mangi.eta.agent.approval

import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.config.AgentApprovalMode
import io.github.mangi.eta.plugin.PluginToolRisk
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * MCP 工具过审批门时的两个外部可见结果：能不能拦住，以及卡上写了什么。
 *
 * 归类依据来自本轮快照里的服务器注解（见 [McpToolApprovalInfo]），不是工具名——工具名只是
 * `mcp_<server>_<tool>_<hash>`，看不出它是读还是写。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AgentApprovalMcpGateTest {

    @Test
    fun readOnlyMcpToolPassesAutoWithoutACard() {
        val info = McpToolApprovalInfo("文档检索", "search", "检索条目", readOnlyHint = true)
        val result = AgentApprovalCenter.gate(
            mode = AgentApprovalMode.AUTO,
            runId = "run-mcp-read",
            toolCall = AgentModelClient.ToolCall("call-1", "mcp_docs_search_1a2b", """{"query":"x"}"""),
            isCancelled = { false },
            mcpTool = info,
        )
        assertNull("只读 MCP 工具在自动档应直接放行", result)
        assertTrue(AgentApprovalCenter.pending.value.none { it.runId == "run-mcp-read" })
    }

    @Test
    fun writeMcpToolOpensACardThatNamesTheServerAndTool() {
        val info = McpToolApprovalInfo("文档检索", "clear", "清空条目", readOnlyHint = false)
        val results = ConcurrentLinkedQueue<AgentModelClient.ToolResult?>()
        val thread = Thread {
            results.add(
                AgentApprovalCenter.gate(
                    mode = AgentApprovalMode.AUTO,
                    runId = "run-mcp-write",
                    toolCall = AgentModelClient.ToolCall("call-2", "mcp_docs_clear_1a2b", """{"q":"x"}"""),
                    isCancelled = { false },
                    mcpTool = info,
                ),
            )
        }
        thread.start()
        val card = awaitCard("run-mcp-write")
        assertEquals(AgentApprovalCategory.MCP_WRITE, card.category)
        assertEquals("服务器「文档检索」 · 工具「清空条目」 · 参数 q", card.detail)

        AgentApprovalCenter.answer(card.id, true)
        thread.join(TimeUnit.SECONDS.toMillis(20))
        assertFalse("允许后等待线程应已离开审批门", thread.isAlive)
        assertNull("允许后照常执行工具", results.poll())
    }

    @Test
    fun pluginToolsAreApprovedByDeclaredRiskAndShownAsPluginActions() {
        val results = ConcurrentLinkedQueue<AgentModelClient.ToolResult?>()
        val thread = Thread {
            results.add(
                AgentApprovalCenter.gate(
                    mode = AgentApprovalMode.ASK_EVERY,
                    runId = "run-plugin-action",
                    toolCall = AgentModelClient.ToolCall("call-plugin", "plugin_action", """{"target":"device"}"""),
                    isCancelled = { false },
                    pluginName = "设备扩展",
                    pluginRisk = PluginToolRisk.ACTION,
                ),
            )
        }
        thread.start()
        val card = awaitCard("run-plugin-action")
        assertEquals(AgentApprovalCategory.PLUGIN_ACTION, card.category)
        assertEquals("插件「设备扩展」 · 参数 target", card.detail)
        AgentApprovalCenter.answer(card.id, true)
        thread.join(TimeUnit.SECONDS.toMillis(20))
        assertFalse("允许后等待线程应已离开审批门", thread.isAlive)
        assertNull(results.poll())
    }

    @Test
    fun allPluginRiskClaimsRequireApprovalInAutoModeUntilHostCanVerifyEffects() {
        listOf(PluginToolRisk.READ_ONLY, PluginToolRisk.ACTION, PluginToolRisk.HIGH_RISK).forEach { risk ->
            val category = AgentApprovalPolicy.categoryOf("plugin_tool", pluginRisk = risk)
            assertTrue("$risk 由插件声明，自动档仍应确认", AgentApprovalPolicy.requiresApproval(AgentApprovalMode.AUTO, category))
            assertTrue("$risk 在每次询问模式下应确认", AgentApprovalPolicy.requiresApproval(AgentApprovalMode.ASK_EVERY, category))
            assertFalse("完全访问仍遵从用户设置", AgentApprovalPolicy.requiresApproval(AgentApprovalMode.FULL_ACCESS, category))
        }
    }

    @Test
    fun declaredReadOnlyPluginToolsStillRequireApprovalInAskEveryMode() {
        val results = ConcurrentLinkedQueue<AgentModelClient.ToolResult?>()
        val thread = Thread {
            results.add(
                AgentApprovalCenter.gate(
                    mode = AgentApprovalMode.ASK_EVERY,
                    runId = "run-plugin-read",
                    toolCall = AgentModelClient.ToolCall("call-plugin-read", "plugin_read", "{}"),
                    isCancelled = { false },
                    pluginName = "本地查询扩展",
                    pluginRisk = PluginToolRisk.READ_ONLY,
                ),
            )
        }
        thread.start()
        val card = awaitCard("run-plugin-read")
        assertEquals(AgentApprovalCategory.PLUGIN_READ_ONLY, card.category)
        AgentApprovalCenter.answer(card.id, true)
        thread.join(TimeUnit.SECONDS.toMillis(20))
        assertFalse("允许后等待线程应已离开审批门", thread.isAlive)
        assertNull(results.poll())
    }

    private fun awaitCard(runId: String): AgentApprovalRequest {
        val deadline = System.currentTimeMillis() + 5_000L
        while (System.currentTimeMillis() < deadline) {
            AgentApprovalCenter.pending.value.firstOrNull { it.runId == runId }?.let { return it }
            Thread.sleep(20L)
        }
        error("runId=$runId 的审批卡没有出现在待答复队列里")
    }
}
