package io.github.mangi.eta.agent.model

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentStaleToolResultProjectionTest {
    private fun user(): JSONObject = JSONObject().put("role", "user").put("content", "整理这次任务")

    private fun assistant(vararg callIds: String): JSONObject = JSONObject()
        .put("role", "assistant")
        .put("content", "ok")
        .put(
            "tool_calls",
            JSONArray().also { calls ->
                callIds.forEach { id ->
                    calls.put(
                        JSONObject()
                            .put("id", id)
                            .put("type", "function")
                            .put("function", JSONObject().put("name", "terminal").put("arguments", "{}")),
                    )
                }
            },
        )

    private fun result(id: String, content: String): JSONObject = JSONObject()
        .put("role", "tool")
        .put("tool_call_id", id)
        .put("content", content)

    private fun oversized(id: String): JSONObject =
        result(id, """{"ok":true,"stdout":""" + "x".repeat(30_000) + """}""")

    /** 10 个大结果＝约 300k 字符，超过 120k 预算；最近 6 个应保持原样。 */
    private fun longHistory(): JSONArray = JSONArray().also { messages ->
        messages.put(user())
        for (index in 0 until 10) {
            messages.put(assistant("call-$index"))
            messages.put(oversized("call-$index"))
        }
        messages.put(assistant())
    }

    @Test
    fun withoutHistoryRetrievalNothingIsTouched() {
        val messages = longHistory()
        assertSame(messages, AgentStaleToolResultProjection.project(messages, retrievalAvailable = false))
    }

    @Test
    fun smallHistoryStaysByteIdentical() {
        val messages = JSONArray()
            .put(user())
            .put(assistant("call-1"))
            .put(result("call-1", """{"ok":true,"stdout":"${"y".repeat(2_000)}"}"""))
            .put(assistant())
        assertSame(messages, AgentStaleToolResultProjection.project(messages, retrievalAvailable = true))
    }

    @Test
    fun elidesOldLargeResultsAndKeepsRecentOnes() {
        val messages = longHistory()

        val projected = AgentStaleToolResultProjection.project(messages, retrievalAvailable = true)
        assertNotSame(messages, projected)
        assertEquals(messages.length(), projected.length())

        // 前 4 个结果（call-0..3）被收缩；后 6 个原样保留。
        for (index in 0 until 4) {
            val original = messages.getJSONObject(2 + index * 2)
            val elided = projected.getJSONObject(2 + index * 2)
            assertEquals(original.optString("tool_call_id"), elided.getString("tool_call_id"))
            assertEquals("tool", elided.getString("role"))
            val content = elided.getString("content")
            val total = original.getString("content").length
            assertTrue(content.contains("[Older tool result shortened to save context: terminal, $total characters in total"))
            assertTrue(content.contains("conversation_history"))
            assertTrue(content.contains("not a tool failure"))
            // 首段原样保留，状态与开头字段还能读到。
            assertTrue(content.startsWith("""{"ok":true,"stdout":xxx"""))
            assertTrue(original.getString("content").length > content.length * 10)
        }
        for (index in 4 until 10) {
            assertSame(messages.getJSONObject(2 + index * 2), projected.getJSONObject(2 + index * 2))
        }
        // 助理消息与用户消息从不改写。
        assertSame(messages.getJSONObject(0), projected.getJSONObject(0))
        for (index in 1 until messages.length() - 1 step 2) {
            assertSame(messages.getJSONObject(index), projected.getJSONObject(index))
        }
        assertSame(messages.getJSONObject(messages.length() - 1), projected.getJSONObject(messages.length() - 1))
    }

    @Test
    fun keepsTheInFlightToolChainUntouched() {
        val messages = longHistory()
        // 最后一条 assistant 之后回传的结果属于正在进行的工具链，带签名，一个字节都不能改。
        messages.put(oversized("call-inflight"))

        val projected = AgentStaleToolResultProjection.project(messages, retrievalAvailable = true)

        assertSame(messages.getJSONObject(messages.length() - 1), projected.getJSONObject(messages.length() - 1))
    }

    @Test
    fun keepsUiSnapshotsImagesAndAlreadyShortenedResults() {
        val messages = JSONArray().put(user())
        messages.put(assistant("call-ui", "call-img", "call-note", "call-obs"))
        messages.put(
            result(
                "call-ui",
                JSONObject().put("ok", true).put("ui_nodes", JSONArray()).toString() + "z".repeat(200_000),
            ),
        )
        messages.put(result("call-img", "data:image/png;base64," + "A".repeat(200_000)))
        messages.put(
            result(
                "call-note",
                "[Older tool result shortened to save context: terminal, 30000 characters in total." + "q".repeat(200_000),
            ),
        )
        messages.put(
            result(
                "call-obs",
                JSONObject().put("ok", true).put("observation_id", "obs-1").toString() + "o".repeat(200_000),
            ),
        )
        messages.put(assistant())

        val projected = AgentStaleToolResultProjection.project(messages, retrievalAvailable = true)

        for (index in 2..5) assertSame(messages.getJSONObject(index), projected.getJSONObject(index))
    }

    @Test
    fun keepsFailedResultsIntact() {
        val messages = JSONArray().put(user()).put(assistant())
        val failed = JSONObject().put("role", "tool").put("tool_call_id", "call-f").put(
            "content",
            JSONObject().put("ok", false).put("tool", "terminal").put("code", "COMMAND_FAILED")
                .put("stderr", "x".repeat(30_000)).toString(),
        )
        messages.put(failed)
        repeat(6) { index ->
            messages.put(
                JSONObject().put("role", "tool").put("tool_call_id", "call-$index").put(
                    "content",
                    JSONObject().put("ok", true).put("tool", "terminal").put("output", "y".repeat(30_000)).toString(),
                ),
            )
        }
        messages.put(assistant())

        val projected = AgentStaleToolResultProjection.project(messages, retrievalAvailable = true)

        assertSame(failed, projected.getJSONObject(2))
    }

    @Test
    fun keepsResultsWithoutAnOkFlagIntact() {
        val messages = JSONArray().put(user()).put(assistant())
        val unknown = JSONObject().put("role", "tool").put("tool_call_id", "call-u").put(
            "content",
            "plain output without a status flag\n" + "z".repeat(30_000),
        )
        messages.put(unknown)
        repeat(6) { index ->
            messages.put(
                JSONObject().put("role", "tool").put("tool_call_id", "call-$index").put(
                    "content",
                    JSONObject().put("ok", true).put("tool", "terminal").put("output", "y".repeat(30_000)).toString(),
                ),
            )
        }
        messages.put(assistant())

        val projected = AgentStaleToolResultProjection.project(messages, retrievalAvailable = true)

        assertSame(unknown, projected.getJSONObject(2))
    }

    @Test
    fun keepsNonZeroExitSignalsEvenWithOkTrue() {
        val messages = JSONArray().put(user()).put(assistant())
        val exitFailure = JSONObject().put("role", "tool").put("tool_call_id", "call-e").put(
            "content",
            JSONObject().put("ok", true).put("tool", "terminal").put("output", "o".repeat(30_000))
                .put("exit_code", 2).toString(),
        )
        messages.put(exitFailure)
        repeat(6) { index ->
            messages.put(
                JSONObject().put("role", "tool").put("tool_call_id", "call-$index").put(
                    "content",
                    JSONObject().put("ok", true).put("tool", "terminal").put("output", "y".repeat(30_000)).toString(),
                ),
            )
        }
        messages.put(assistant())

        val projected = AgentStaleToolResultProjection.project(messages, retrievalAvailable = true)

        assertSame(exitFailure, projected.getJSONObject(2))
    }

    @Test
    fun keepsTheTailOfLongSuccessfulResults() {
        val messages = JSONArray().put(user()).put(assistant())
        messages.put(
            JSONObject().put("role", "tool").put("tool_call_id", "call-t").put(
                "content",
                JSONObject().put("ok", true).put("tool", "terminal")
                    .put("output", "head-start " + "m".repeat(30_000) + " FINAL-LINE-42").toString(),
            ),
        )
        repeat(6) { index ->
            messages.put(
                JSONObject().put("role", "tool").put("tool_call_id", "call-$index").put(
                    "content",
                    JSONObject().put("ok", true).put("tool", "terminal").put("output", "y".repeat(30_000)).toString(),
                ),
            )
        }
        messages.put(assistant())

        val projected = AgentStaleToolResultProjection.project(messages, retrievalAvailable = true)

        val shortened = projected.getJSONObject(2).getString("content")
        assertTrue(shortened, shortened.contains("\"ok\":true"))
        assertTrue(shortened, shortened.contains("FINAL-LINE-42"))
        assertTrue(shortened, shortened.length < 2_000)
    }

    @Test
    fun startsShrinkingWhenTheWindowLeavesLittleRoom() {
        val messages = JSONArray().put(user()).put(assistant())
        messages.put(result("call-big", """{"ok":true,"stdout":""" + "数".repeat(30_000) + """}"""))
        for (index in 0 until 6) messages.put(result("call-$index", """{"ok":true,"stdout":""" + "s".repeat(1_000) + """}"""))
        messages.put(assistant())

        // 约 36k 字符（≈31.5k token）：旧字符线不触发；64k 窗口只剩 16k 水位，应开始切。
        val projected = AgentStaleToolResultProjection.project(
            messages,
            retrievalAvailable = true,
            contextWindowTokens = 64_000,
        )

        assertNotSame(messages, projected)
        assertFalse(projected.getJSONObject(2).getString("content").contains("数".repeat(1_000)))
    }

    @Test
    fun englishHistoryBelowTheTokenBudgetStaysWhole() {
        val messages = JSONArray().put(user()).put(assistant())
        messages.put(result("call-a", """{"ok":true,"stdout":""" + "a".repeat(60_000) + """}"""))
        messages.put(result("call-b", """{"ok":true,"stdout":""" + "b".repeat(60_000) + """}"""))
        for (index in 0 until 6) messages.put(result("call-$index", """{"ok":true,"stdout":""" + "s".repeat(1_000) + """}"""))
        messages.put(assistant())

        // 约 126k 字符但只有 ≈32k token：高于旧字符线（120k 字符），低于 48k token 水位。
        val projected = AgentStaleToolResultProjection.project(
            messages,
            retrievalAvailable = true,
            contextWindowTokens = null,
        )

        assertSame(messages, projected)
    }

    @Test
    fun unknownWindowStillUsesTheDefaultWaterLevel() {
        val messages = JSONArray().put(user()).put(assistant())
        messages.put(result("call-a", """{"ok":true,"stdout":""" + "a".repeat(30_000) + """}"""))
        messages.put(result("call-b", """{"ok":true,"stdout":""" + "b".repeat(30_000) + """}"""))
        messages.put(result("call-c", """{"ok":true,"stdout":""" + "c".repeat(30_000) + """}"""))
        for (index in 0 until 6) messages.put(result("call-$index", """{"ok":true,"stdout":""" + "s".repeat(1_000) + """}"""))
        messages.put(assistant())

        // 约 96k 字符 ≈ 24k token，低于 48k 水位：不切。
        val projected = AgentStaleToolResultProjection.project(
            messages,
            retrievalAvailable = true,
            contextWindowTokens = null,
        )

        assertSame(messages, projected)
    }

    @Test
    fun unknownToolNamesStillProduceARetrievableNote() {
        val messages = JSONArray().put(user())
        messages.put(JSONObject().put("role", "assistant").put("content", "ok"))
        val orphan = """{"ok":true,"stdout":""" + "w".repeat(200_000) + """}"""
        messages.put(result("orphan", orphan))
        for (index in 0 until 6) messages.put(oversized("call-$index"))
        messages.put(assistant())

        val projected = AgentStaleToolResultProjection.project(messages, retrievalAvailable = true)

        val shown = projected.getJSONObject(2).getString("content")
        assertTrue(
            "实际内容: " + shown.take(300),
            shown.contains("[Older tool result shortened to save context: unknown, ${orphan.length} characters in total"),
        )
        assertFalse(shown.contains("w".repeat(1_000)))
    }

    @Test
    fun transientObservationsDoNotCountTowardTheBudget() {
        val messages = JSONArray().put(user()).put(assistant())
        messages.put(result("call-old", """{"ok":true,"stdout":""" + "a".repeat(30_000) + """}"""))
        repeat(6) { index ->
            messages.put(result("call-$index", """{"ok":true,"stdout":""" + "s".repeat(1_000) + """}"""))
        }
        messages.put(assistant())
        // 临时观察不会随下一次请求发送；把它算进水位会误削本可保留的旧结果。
        messages.put(
            JSONObject().put("role", "user")
                .put("content", "x".repeat(200_000))
                .put("_eta_observation", true),
        )

        val projected = AgentStaleToolResultProjection.project(messages, retrievalAvailable = true)

        assertSame(messages, projected)
    }
}
