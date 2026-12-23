package io.github.mangi.eta.agent.approval

import io.github.mangi.eta.agent.extension.AgentExtensionToolCatalog
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.config.AgentApprovalMode
import java.util.UUID
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AgentExtensionInstallApprovalTest {

    @Test
    fun installAlwaysOpensACardEvenWhenFullAccessPolicyWouldSkipApproval() {
        // 普通审批在 FULL_ACCESS 下会跳过；安装确认使用无 mode 的专用入口，不能沿用这个豁免。
        assertFalse(
            AgentApprovalPolicy.requiresApproval(
                AgentApprovalMode.FULL_ACCESS,
                AgentApprovalCategory.EXTENSION_INSTALL,
            ),
        )
        withInstallRequest { runId, cancelled, task ->
            val card = awaitCard(runId, task)
            assertEquals(AgentApprovalCategory.EXTENSION_INSTALL, card.category)
            assertEquals(AgentExtensionToolCatalog.NAME, card.toolName)
            assertFalse("未答复时安装请求必须保持等待", task.isDone)
            assertFalse(cancelled.get())

            AgentApprovalCenter.answer(card.id, true)

            assertResult(task, allowed = true, code = "USER_APPROVED")
            assertNoPending(runId)
        }
    }

    @Test
    fun denyReturnsNotAllowedAndRemovesPendingCard() {
        withInstallRequest { runId, _, task ->
            val card = awaitCard(runId, task)

            AgentApprovalCenter.answer(card.id, false)

            assertResult(task, allowed = false, code = "USER_DENIED")
            assertNoPending(runId)
        }
    }

    @Test
    fun cancellationWhileWaitingReturnsNotAllowedAndRemovesPendingCard() {
        withInstallRequest { runId, cancelled, task ->
            awaitCard(runId, task)

            cancelled.set(true)

            assertResult(task, allowed = false, code = "RUN_CANCELLED")
            assertNoPending(runId)
        }
    }

    @Test
    fun cardShowsSortedCapabilitiesAndRealLineBreaks() {
        withInstallRequest { runId, _, task ->
            val card = awaitCard(runId, task)
            assertEquals(
                "安装并启用插件：测试扩展（test.extension.install，v1.2.3）\n" +
                    "插件将声明以下能力：alpha、middle、zeta\n" +
                    "包内文件数：7\n" +
                    "SHA-256：${"a".repeat(64)}\n" +
                    "扩展内容：Agent 工具 hello\n" +
                    "允许后将安装该包、授予所列能力并启用插件；拒绝则不安装、不授权。",
                card.detail,
            )
            assertEquals(6, card.detail.lines().size)
            assertFalse("详情不能显示字面量反斜杠 n", card.detail.contains("\\n"))

            AgentApprovalCenter.answer(card.id, false)
            assertResult(task, allowed = false, code = "USER_DENIED")
            assertNoPending(runId)
        }
    }

    @Test
    fun extensionToolOffersBearerAndBrowserOAuthWithoutApprovalValueField() {
        val properties = AgentExtensionToolCatalog.schema()
            .getJSONObject("function")
            .getJSONObject("parameters")
            .getJSONObject("properties")
        assertTrue(properties.getJSONObject("serverAuth").getJSONArray("enum").toString().contains("bearer"))
        assertTrue(properties.has("serverBearerToken"))
    }

    @Test
    fun mcpBearerApprovalDoesNotExposeTokenValue() {
        val runId = "run-mcp-bearer-${UUID.randomUUID()}"
        val cancelled = AtomicBoolean(false)
        val task = FutureTask<AgentModelClient.ToolResult> {
            AgentApprovalCenter.requestMcpServerAdd(
                runId = runId,
                serverName = "Remote MCP",
                serverTransport = "http",
                serverTarget = "https://mcp.example/mcp",
                browserOAuth = false,
                processHost = "native",
                environmentNames = emptyList(),
                isCancelled = { cancelled.get() },
                hasBearerToken = true,
            )
        }
        val thread = Thread(task, runId).apply { isDaemon = true }
        thread.start()
        try {
            val card = awaitCard(runId, task)
            assertTrue(card.detail.contains("已配置 Bearer 令牌（值不展示）"))
            assertFalse(card.detail.contains("sensitive-token"))
            AgentApprovalCenter.answer(card.id, false)
            assertResult(task, allowed = false, code = "USER_DENIED")
        } finally {
            cancelled.set(true)
            thread.join(TimeUnit.SECONDS.toMillis(5))
            assertFalse("测试结束后审批线程必须退出", thread.isAlive)
            assertNoPending(runId)
        }
    }

    @Test
    fun mcpStdioApprovalShowsHostAndEnvironmentNamesButNotValues() {
        val runId = "run-mcp-approval-${UUID.randomUUID()}"
        val cancelled = AtomicBoolean(false)
        val task = FutureTask<AgentModelClient.ToolResult> {
            AgentApprovalCenter.requestMcpServerAdd(
                runId = runId,
                serverName = "语雀 MCP",
                serverTransport = "stdio",
                serverTarget = "npx -y yuque-mcp",
                browserOAuth = false,
                processHost = "linux",
                environmentNames = listOf("YUQUE_PERSONAL_TOKEN"),
                isCancelled = { cancelled.get() },
            )
        }
        val thread = Thread(task, runId).apply { isDaemon = true }
        thread.start()
        try {
            val card = awaitCard(runId, task)
            assertTrue(card.detail.contains("Linux 附属环境"))
            assertTrue(card.detail.contains("YUQUE_PERSONAL_TOKEN"))
            assertFalse(card.detail.contains("secret-value"))
            AgentApprovalCenter.answer(card.id, false)
            assertResult(task, allowed = false, code = "USER_DENIED")
        } finally {
            cancelled.set(true)
            thread.join(TimeUnit.SECONDS.toMillis(5))
            assertFalse("测试结束后审批线程必须退出", thread.isAlive)
            assertNoPending(runId)
        }
    }

    private fun withInstallRequest(
        block: (String, AtomicBoolean, FutureTask<AgentModelClient.ToolResult>) -> Unit,
    ) {
        val runId = "run-extension-install-${UUID.randomUUID()}"
        val cancelled = AtomicBoolean(false)
        val task = FutureTask<AgentModelClient.ToolResult> {
            AgentApprovalCenter.requestExtensionInstall(
                runId = runId,
                packageId = "test.extension.install",
                packageName = "测试扩展",
                version = "1.2.3",
                capabilities = linkedSetOf("zeta", "alpha", "middle"),
                fileCount = 7,
                packageSha256 = "a".repeat(64),
                contributionSummary = "Agent 工具 hello",
                isCancelled = { cancelled.get() },
            )
        }
        val thread = Thread(task, runId).apply { isDaemon = true }
        thread.start()
        try {
            block(runId, cancelled, task)
        } finally {
            // 即使等卡或断言失败，也让审批循环观察到取消并收走自己的 pending。
            cancelled.set(true)
            thread.join(TimeUnit.SECONDS.toMillis(5))
            assertFalse("测试结束后审批线程必须退出", thread.isAlive)
            assertNoPending(runId)
        }
    }

    private fun awaitCard(
        runId: String,
        task: FutureTask<AgentModelClient.ToolResult>,
    ): AgentApprovalRequest {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline) {
            AgentApprovalCenter.pending.value.firstOrNull { it.runId == runId }?.let { return it }
            if (task.isDone) {
                error("安装请求在弹出审批卡前已返回：${task.get().content}")
            }
            Thread.sleep(20L)
        }
        error("runId=$runId 的安装审批卡没有出现")
    }

    private fun assertResult(
        task: FutureTask<AgentModelClient.ToolResult>,
        allowed: Boolean,
        code: String,
    ) {
        val result = JSONObject(task.get(5, TimeUnit.SECONDS).content)
        assertTrue("ok 表示审批得到了结果，而非允许安装", result.getBoolean("ok"))
        assertEquals(allowed, result.getBoolean("allowed"))
        assertEquals(code, result.getString("code"))
    }

    private fun assertNoPending(runId: String) {
        assertTrue(
            "安装审批结束后必须移除该运行的 pending 卡",
            AgentApprovalCenter.pending.value.none { it.runId == runId },
        )
    }
}
