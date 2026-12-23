package io.github.mangi.eta.agent.model

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentObservationHistoryProjectionTest {
    private fun observe(id: String, texts: List<String>): JSONObject = JSONObject()
        .put("role", "tool")
        .put("tool_call_id", "call-$id")
        .put(
            "content",
            JSONObject()
                .put("ok", true)
                .put("tool", "observe_screen")
                .put("observation_id", id)
                .put(
                    "ui_nodes",
                    JSONArray().also { nodes ->
                        texts.forEachIndexed { index, text ->
                            nodes.put(
                                JSONObject()
                                    .put("index", index)
                                    .put("text", text)
                                    .put("center", JSONObject().put("x", 10 * index).put("y", 20)),
                            )
                        }
                    },
                )
                .toString(),
        )

    private fun tapWithAfter(id: String, texts: List<String>): JSONObject = JSONObject()
        .put("role", "tool")
        .put("tool_call_id", "call-$id")
        .put(
            "content",
            JSONObject()
                .put("ok", true)
                .put("tool", "tap")
                .put(
                    "after",
                    JSONObject()
                        .put("observation_id", id)
                        .put("change_verdict", "changed")
                        .put(
                            "ui_nodes",
                            JSONArray().also { nodes ->
                                texts.forEach { text ->
                                    nodes.put(JSONObject().put("index", 0).put("text", text))
                                }
                            },
                        ),
                )
                .toString(),
        )

    private fun assistant(): JSONObject = JSONObject().put("role", "assistant").put("content", "ok")

    private fun user(): JSONObject = JSONObject().put("role", "user").put("content", "打开设置")

    @Test
    fun keepsLatestSnapshotsAndElidesOlderOnes() {
        val messages = JSONArray()
            .put(user())
            .put(assistant())
            .put(observe("a", listOf("首页", "搜索")))
            .put(assistant())
            .put(observe("b", listOf("设置", "网络")))
            .put(assistant())
            .put(observe("c", listOf("通知", "声音")))
            .put(assistant())

        val projected = AgentObservationHistoryProjection.project(messages)

        val oldest = JSONObject(projected.getJSONObject(2).getString("content"))
        assertFalse(oldest.has("ui_nodes"))
        val elided = oldest.getJSONObject("ui_nodes_elided")
        assertEquals(2, elided.getInt("count"))
        assertEquals("首页", elided.getJSONArray("texts").getString(0))
        assertTrue(elided.getString("note").contains("已过期"))

        for (index in listOf(4, 6)) {
            assertTrue(JSONObject(projected.getJSONObject(index).getString("content")).has("ui_nodes"))
        }
        // 未降级的消息保持原来的对象，不复制也不需要重新序列化。
        assertSame(messages.getJSONObject(4), projected.getJSONObject(4))
        assertSame(messages.getJSONObject(0), projected.getJSONObject(0))
    }

    @Test
    fun elidesAfterNodesInsideActionResults() {
        val messages = JSONArray()
            .put(user())
            .put(assistant())
            .put(tapWithAfter("a", listOf("已发送")))
            .put(assistant())
            .put(tapWithAfter("b", listOf("下一步")))
            .put(assistant())
            .put(tapWithAfter("c", listOf("完成")))

        val projected = AgentObservationHistoryProjection.project(messages)

        val oldestAfter = JSONObject(projected.getJSONObject(2).getString("content")).getJSONObject("after")
        assertFalse(oldestAfter.has("ui_nodes"))
        assertEquals("已发送", oldestAfter.getJSONObject("ui_nodes_elided").getJSONArray("texts").getString(0))
        assertEquals("changed", oldestAfter.getString("change_verdict"))
    }

    @Test
    fun leavesPendingToolChainUntouched() {
        val messages = JSONArray()
            .put(user())
            .put(observe("a", listOf("首页")))
            .put(assistant())
            // 当前批次：assistant 之后回传的结果属于正在进行的工具链，带签名，一个字节都不能改。
            .put(observe("b", listOf("设置")))
            .put(observe("c", listOf("通知")))

        val projected = AgentObservationHistoryProjection.project(messages)

        assertSame(messages.getJSONObject(3), projected.getJSONObject(3))
        assertSame(messages.getJSONObject(4), projected.getJSONObject(4))
        assertFalse(JSONObject(projected.getJSONObject(1).getString("content")).has("ui_nodes"))
    }

    @Test
    fun ignoresMessagesWithoutNodes() {
        val messages = JSONArray()
            .put(user())
            .put(assistant())
            .put(
                JSONObject()
                    .put("role", "tool")
                    .put("tool_call_id", "call-1")
                    .put("content", JSONObject().put("ok", true).put("tool", "terminal").toString()),
            )

        assertSame(messages, AgentObservationHistoryProjection.project(messages))
    }

    @Test
    fun digestSkipsBlankAndDuplicateTexts() {
        val result = AgentObservationHistoryProjection.elide(
            JSONObject()
                .put("ok", true)
                .put(
                    "ui_nodes",
                    JSONArray()
                        .put(JSONObject().put("index", 0).put("desc", "返回"))
                        .put(JSONObject().put("index", 1).put("desc", "返回"))
                        .put(JSONObject().put("index", 2))
                        .put(JSONObject().put("index", 3).put("text", "搜索")),
                )
                .toString(),
        )
        val texts = JSONObject(result!!).getJSONObject("ui_nodes_elided").getJSONArray("texts")
        assertEquals(2, texts.length())
        assertEquals("返回", texts.getString(0))
        assertEquals("搜索", texts.getString(1))
    }
}
