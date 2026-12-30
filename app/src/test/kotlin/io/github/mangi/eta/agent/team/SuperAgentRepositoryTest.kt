package io.github.mangi.eta.agent.team

import android.app.Application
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
}
