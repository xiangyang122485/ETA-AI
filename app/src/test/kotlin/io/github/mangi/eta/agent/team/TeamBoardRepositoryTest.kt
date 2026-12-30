package io.github.mangi.eta.agent.team

import android.app.Application
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TeamBoardRepositoryTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val scope = "team-test-${System.nanoTime()}"

    @Test
    fun toolCreatesClaimsCompletesAndTracksActor() {
        val create = AgentTeamToolCatalog.execute(
            context = context,
            scopeKey = scope,
            conversationId = "conv-team-1",
            arguments = JSONObject()
                .put("action", "create")
                .put("subject", "收集证据")
                .put("description", "查日志")
                .put("write_scopes", JSONArray(listOf("logs")))
                .put("owner", "worker-a"),
        )
        val created = JSONObject(create.content)
        assertTrue(created.getBoolean("ok"))
        val task = created.getJSONObject("task")
        val taskId = task.getString("id")
        assertEquals(1, task.getInt("revision"))

        val claimed = TeamExecutionContext.withMember("worker-a") {
            AgentTeamToolCatalog.execute(
                context, scope, "conv-team-1",
                JSONObject().put("action", "claim").put("task_id", taskId).put("expected_revision", 1),
            )
        }
        val claimedJson = JSONObject(claimed.content)
        assertTrue(claimedJson.getBoolean("ok"))
        assertEquals("worker-a", claimedJson.getJSONObject("task").getString("owner"))
        assertEquals("in_progress", claimedJson.getJSONObject("task").getString("status"))

        val otherClaim = TeamExecutionContext.withMember("worker-b") {
            AgentTeamToolCatalog.execute(
                context, scope, "conv-team-1",
                JSONObject().put("action", "claim").put("task_id", taskId).put("expected_revision", 2),
            )
        }
        assertFalse(JSONObject(otherClaim.content).getBoolean("ok"))

        val completed = TeamExecutionContext.withMember("worker-a") {
            AgentTeamToolCatalog.execute(
                context, scope, "conv-team-1",
                JSONObject().put("action", "complete").put("task_id", taskId)
                    .put("expected_revision", 2).put("result", "找到根因"),
            )
        }
        val completedJson = JSONObject(completed.content)
        assertTrue(completedJson.getBoolean("ok"))
        assertEquals("completed", completedJson.getJSONObject("task").getString("status"))

        val list = JSONObject(AgentTeamToolCatalog.execute(context, scope, "conv-team-1", JSONObject().put("action", "list")).content)
        assertEquals(1, list.getJSONObject("counts").getInt("completed"))

        val members = JSONObject(AgentTeamToolCatalog.execute(context, scope, "conv-team-1", JSONObject().put("action", "members")).content)
        val memberIds = (0 until members.getJSONArray("members").length()).map {
            members.getJSONArray("members").getJSONObject(it).getString("id")
        }
        assertTrue("lead" in memberIds)
        assertTrue("worker-a" in memberIds)
    }

    @Test
    fun teamMessagesAreDeliveredToRecipientInbox() {
        val sent = AgentTeamToolCatalog.execute(
            context, scope, "conv-team-2",
            JSONObject().put("action", "send_message").put("to", "lead").put("message", "发现阻塞：缺少登录态"),
        )
        assertTrue(JSONObject(sent.content).getBoolean("ok"))
        val leadInbox = JSONObject(
            AgentTeamToolCatalog.execute(context, scope, "conv-team-2", JSONObject().put("action", "inbox")).content,
        )
        assertEquals(1, leadInbox.getJSONArray("messages").length())
        assertEquals("lead", TeamExecutionContext.currentMember())
        assertEquals("发现阻塞：缺少登录态", leadInbox.getJSONArray("messages").getJSONObject(0).getString("message"))

        val workerInbox = TeamExecutionContext.withMember("worker-a") {
            AgentTeamToolCatalog.execute(context, scope, "conv-team-2", JSONObject().put("action", "inbox"))
        }
        assertEquals(0, JSONObject(workerInbox.content).getJSONArray("messages").length())
    }

    @Test
    fun boardSnapshotPersistsConversationBinding() {
        TeamBoardRepository.bindConversation(context, scope, "conv-persist", 100L)
        AgentTeamToolCatalog.execute(
            context, scope, "conv-persist",
            JSONObject().put("action", "create").put("subject", "落盘任务"),
        )
        val snapshot = TeamBoardRepository.snapshot(context, scope)
        assertNotNull(snapshot)
        assertEquals("conv-persist", snapshot!!.conversationId)
        assertEquals(1, snapshot.board.tasks.size)
    }
}
