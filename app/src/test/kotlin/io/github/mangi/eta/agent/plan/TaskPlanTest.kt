package io.github.mangi.eta.agent.plan

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskPlanTest {
    private fun items(vararg pairs: Pair<String, String>): String =
        JSONArray().also { array ->
            pairs.forEach { (title, status) ->
                array.put(JSONObject().put("title", title).put("status", status))
            }
        }.toString()

    private fun newTool(): TaskPlanTool = TaskPlanTool(TaskPlanStore(context = null, conversationId = null))

    @Test
    fun `update stores ordered steps and reports counts`() {
        val result = JSONObject(
            newTool().execute(
                JSONObject()
                    .put("action", "update")
                    .put("items", JSONArray(items("收集信息" to "done", "执行操作" to "doing", "核对结果" to "pending"))),
            )
        )
        assertTrue(result.getBoolean("ok"))
        val plan = result.getJSONObject("plan")
        val counts = plan.getJSONObject("counts")
        assertEquals(1, counts.getInt("done"))
        assertEquals(1, counts.getInt("doing"))
        assertEquals(1, counts.getInt("pending"))
        assertEquals(0, counts.getInt("blocked"))
        assertEquals("p1", plan.getJSONArray("items").getJSONObject(0).getString("id"))
        assertTrue(result.getString("render").contains("[x] 收集信息"))
    }

    @Test
    fun `read returns the stored plan and clear removes it`() {
        val tool = newTool()
        tool.execute(JSONObject().put("action", "update").put("items", JSONArray(items("步骤一" to "pending"))))
        val read = JSONObject(tool.execute(JSONObject().put("action", "read")))
        assertEquals(1, read.getJSONObject("plan").getJSONArray("items").length())
        tool.execute(JSONObject().put("action", "clear"))
        val empty = JSONObject(tool.execute(JSONObject().put("action", "read")))
        assertTrue(empty.isNull("plan"))
    }

    @Test
    fun `snapshot marks unfinished until every step is done`() {
        val snapshot = PlanSnapshot.parse(
            JSONObject()
                .put("items", JSONArray(items("a" to "done", "b" to "blocked")))
                .toString(),
        )!!
        assertTrue(snapshot.unfinished)
        assertFalse(PlanSnapshot.parse(JSONObject().put("items", JSONArray(items("a" to "done"))).toString())!!.unfinished)
        assertNull(PlanSnapshot.parse(""))
        assertNull(PlanSnapshot.parse("not json"))
    }

    @Test
    fun `allows large plans without a fixed item cap`() {
        val tool = newTool()
        val many = JSONArray().also { array ->
            repeat(200) { index ->
                array.put(JSONObject().put("title", "任务 $index").put("status", "pending"))
            }
        }
        val result = JSONObject(tool.execute(JSONObject().put("action", "update").put("items", many)))
        assertTrue(result.getBoolean("ok"))
        val stored = result.getJSONObject("plan").getJSONArray("items")
        assertEquals(200, stored.length())
        val parsed = PlanSnapshot.parse(result.getJSONObject("plan").toString())!!
        assertEquals(200, parsed.items.size)
    }

    @Test
    fun `rejects malformed plans`() {
        val tool = newTool()
        val failures = listOf(
            JSONObject().put("action", "update").put("items", JSONArray()),
            JSONObject().put("action", "update")
                .put("items", JSONArray(items("x" to "unknown"))),
            JSONObject().put("action", "update")
                .put("items", JSONArray(items("x".repeat(TaskPlanStore.MAX_TITLE_CHARS + 1) to "pending"))),
            JSONObject().put("action", "nope"),
        )
        failures.forEach { args ->
            val failed = runCatching { tool.execute(args) }.exceptionOrNull()
            assertTrue("expected failure for $args", failed is IllegalArgumentException)
        }
    }
}
