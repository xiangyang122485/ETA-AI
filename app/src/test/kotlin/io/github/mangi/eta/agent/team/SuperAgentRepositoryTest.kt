package io.github.mangi.eta.agent.team

import android.app.Application
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SuperAgentRepositoryTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @Test
    fun pendingMissionBindsOnLaunchAndBecomesInactiveAfterCompletion() {
        val mission = SuperAgentRepository.createQueued(
            context, "发布检查", "核对发布包并给出报告", 1_000L,
        )
        assertNotNull(mission)
        assertTrue(mission!!.pendingLaunch)
        assertEquals(SuperAgentStatus.PLANNING, mission.status)

        val bound = SuperAgentRepository.bindPendingLaunch(context, "conv-sa-1", "scope-sa-1", 2_000L)
        assertNotNull(bound)
        assertEquals(mission.id, bound!!.id)
        assertEquals("conv-sa-1", bound.conversationId)
        assertEquals("scope-sa-1", bound.scopeKey)
        assertEquals(SuperAgentStatus.RUNNING, bound.status)
        assertFalse(bound.pendingLaunch)

        val active = SuperAgentRepository.findActiveByConversation(context, "conv-sa-1")
        assertNotNull(active)
        assertEquals(mission.id, active!!.id)

        val completed = SuperAgentRepository.update(
            context, mission.id, 3_000L,
            status = SuperAgentStatus.COMPLETED,
            report = "全部通过",
        )
        assertNotNull(completed)
        assertEquals(SuperAgentStatus.COMPLETED, completed!!.status)
        assertNull(SuperAgentRepository.findActiveByConversation(context, "conv-sa-1"))
    }

    @Test
    fun toolTracksPlanQuestionAndReport() {
        val mission = SuperAgentRepository.createQueued(context, "整理资料", "汇总三份材料", 10_000L)!!
        SuperAgentRepository.bindPendingLaunch(context, "conv-sa-2", "scope-sa-2", 10_100L)

        val plan = SuperAgentToolCatalog.execute(
            context, "conv-sa-2",
            JSONObject().put("action", "plan").put("plan", "任务1 资料A；任务2 资料B；任务3 汇总"),
        )
        val planJson = JSONObject(plan.content)
        assertTrue(planJson.getBoolean("ok"))
        assertEquals("running", planJson.getJSONObject("mission").getString("status"))

        val waiting = SuperAgentToolCatalog.execute(
            context, "conv-sa-2",
            JSONObject().put("action", "request_user").put("question", "是否包含内部材料？"),
        )
        assertEquals("waiting_user", JSONObject(waiting.content).getJSONObject("mission").getString("status"))

        val completed = SuperAgentToolCatalog.execute(
            context, "conv-sa-2",
            JSONObject().put("action", "complete").put("report", "已汇总并核验 3 处来源"),
        )
        val completedJson = JSONObject(completed.content)
        assertTrue(completedJson.getBoolean("ok"))
        assertEquals("completed", completedJson.getJSONObject("mission").getString("status"))
        assertEquals("已汇总并核验 3 处来源", completedJson.getJSONObject("mission").getString("report"))

        val missing = SuperAgentToolCatalog.execute(
            context, "conv-not-super-agent",
            JSONObject().put("action", "get"),
        )
        assertEquals("MISSION_NOT_FOUND", JSONObject(missing.content).getString("code"))
    }

    @Test
    fun ensureForConversationCreatesReusesAndDisablesMission() {
        val created = SuperAgentRepository.ensureForConversation(
            context, "conv-sa-3", "scope-sa-3", "把发布说明整理成清单", 20_000L,
        )
        assertNotNull(created)
        assertEquals(SuperAgentStatus.RUNNING, created!!.status)
        assertEquals("conv-sa-3", created.conversationId)

        val reused = SuperAgentRepository.ensureForConversation(
            context, "conv-sa-3", "scope-sa-3", "另一个目标不应覆盖现有任务", 20_100L,
        )
        assertEquals(created.id, reused!!.id)
        assertEquals("把发布说明整理成清单", reused.objective)

        val stopped = SuperAgentRepository.disableForConversation(context, "conv-sa-3", 20_200L)
        assertNotNull(stopped)
        assertEquals(SuperAgentStatus.STOPPED, stopped!!.status)
        assertNull(SuperAgentRepository.findActiveByConversation(context, "conv-sa-3"))
    }

    @Test
    fun missionExposesIsolatedWorkspaceDirectory() {
        val mission = SuperAgentRepository.createQueued(context, "目录测试", "生成测试产物", 30_000L)!!
        assertTrue(mission.workspacePath.isNotBlank())
        val dir = java.io.File(mission.workspacePath)
        assertTrue(dir.isDirectory)
        assertTrue(dir.absolutePath.contains("super-agent/workspaces"))

        val get = JSONObject(
            SuperAgentToolCatalog.execute(
                context, "conv-ws",
                JSONObject().put("action", "get"),
            ).content,
        )
        // 尚未绑定会话时不可用；绑定后 mission.workspace 应可直接返回。
        assertEquals("MISSION_NOT_FOUND", get.getString("code"))
        SuperAgentRepository.bindPendingLaunch(context, "conv-ws", "scope-ws", 30_100L)
        val bound = JSONObject(
            SuperAgentToolCatalog.execute(context, "conv-ws", JSONObject().put("action", "get")).content,
        )
        assertTrue(bound.getBoolean("ok"))
        assertEquals(mission.workspacePath, bound.getJSONObject("mission").getString("workspace"))
    }

    @Test
    fun nativePluginBridgeExecutesSuperAgentToolWithSessionContext() {
        SuperAgentRepository.ensureForConversation(context, "conv-bridge-sa", "scope-bridge-sa", "桥接测试", 40_000L)
        val result = TeamNativeToolBridge.withSession(
            TeamNativeToolBridge.SessionContext(
                appContext = context,
                scopeKey = "scope-bridge-sa",
                conversationId = "conv-bridge-sa",
                teamToolsEnabled = true,
                superAgentMode = true,
            ),
        ) {
            JSONObject(TeamNativeToolBridge.executeSuperAgent(JSONObject().put("action", "get").toString()))
        }
        assertTrue(result.getBoolean("ok"))
        assertEquals("super_agent", result.getString("scope"))
        assertEquals("conv-bridge-sa", SuperAgentRepository.findActiveByConversation(context, "conv-bridge-sa")?.conversationId)

        val disabled = TeamNativeToolBridge.withSession(
            TeamNativeToolBridge.SessionContext(
                appContext = context,
                scopeKey = "scope-bridge-sa",
                conversationId = "conv-bridge-sa",
                teamToolsEnabled = false,
                superAgentMode = false,
            ),
        ) {
            JSONObject(TeamNativeToolBridge.executeSuperAgent(JSONObject().put("action", "get").toString()))
        }
        assertFalse(disabled.getBoolean("ok"))
        assertEquals("SUPER_AGENT_DISABLED", disabled.getString("code"))
    }

    @Test
    fun workItemInboxImportsPlansAndTracksCompletion() {
        SuperAgentRepository.ensureForConversation(context, "conv-wi", "scope-wi", "处理多源工作项", 50_000L)

        val added = JSONObject(
            SuperAgentToolCatalog.execute(
                context, "conv-wi",
                JSONObject().put("action", "add_work_item")
                    .put("source", "manual")
                    .put("title", "修复登录超时")
                    .put("body", "复现步骤：弱网下登录超时"),
            ).content,
        )
        assertTrue(added.getBoolean("ok"))
        val itemId = added.getJSONObject("item").getString("id")
        assertEquals("queued", added.getJSONObject("item").getString("status"))

        val imported = JSONObject(
            SuperAgentToolCatalog.execute(
                context, "conv-wi",
                JSONObject().put("action", "import_work_items")
                    .put("urls", JSONArray(listOf("https://example.feishu.cn/docx/abc123")))
                    .put(
                        "items",
                        JSONArray().put(
                            JSONObject().put("source", "feishu")
                                .put("title", "飞书需求：补充权限说明")
                                .put("body", "来自飞书任务"),
                        ),
                    ),
            ).content,
        )
        assertTrue(imported.getBoolean("ok"))
        assertEquals(2, imported.getInt("processed"))
        assertEquals(2, imported.getJSONArray("items").length())
        assertTrue(imported.getJSONArray("items").toString().contains("飞书"))

        val listed = JSONObject(
            SuperAgentToolCatalog.execute(context, "conv-wi", JSONObject().put("action", "list_work_items")).content,
        )
        assertEquals(3, listed.getJSONObject("counts").getInt("queued"))

        val planned = JSONObject(
            SuperAgentToolCatalog.execute(
                context, "conv-wi",
                JSONObject().put("action", "plan_work_items").put("item_id", itemId),
            ).content,
        )
        assertTrue(planned.getBoolean("ok"))
        assertEquals(1, planned.getInt("planned"))
        val taskId = planned.getJSONArray("tasks").getJSONObject(0).getString("task_id")
        assertEquals("task-1", taskId)

        val snapshot = TeamBoardRepository.snapshot(context, "scope-wi")
        assertEquals("修复登录超时", snapshot!!.board.task(taskId)!!.subject)

        val completed = JSONObject(
            SuperAgentToolCatalog.execute(
                context, "conv-wi",
                JSONObject().put("action", "update_work_item")
                    .put("item_id", itemId).put("status", "completed"),
            ).content,
        )
        assertTrue(completed.getBoolean("ok"))
        assertEquals("completed", completed.getJSONObject("item").getString("status"))

        SuperAgentToolCatalog.execute(
            context, "conv-wi",
            JSONObject().put("action", "request_user").put("question", "是否合并？"),
        )
        val get = JSONObject(
            SuperAgentToolCatalog.execute(context, "conv-wi", JSONObject().put("action", "get")).content,
        )
        assertTrue(get.getJSONObject("mission").getBoolean("pending_approval"))
        assertEquals(0, get.getJSONObject("work_item_counts").getInt("planned"))
        assertEquals(1, get.getJSONObject("work_item_counts").getInt("completed"))
        assertEquals(3, get.getJSONArray("work_items").length())
    }
}
