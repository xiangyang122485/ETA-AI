package io.github.mangi.eta.agent.model

import io.github.mangi.eta.agent.approval.AgentApprovalPolicy
import io.github.mangi.eta.config.AgentApprovalMode
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentSensitiveTranscriptTest {
    @Test
    fun memoryToolArgumentsAndResultsAreAlwaysSensitive() {
        assertTrue(AgentSensitiveToolPolicy.isSensitive("memory_get"))
        assertTrue(AgentSensitiveToolPolicy.isSensitive("memory_write"))
        assertTrue(AgentSensitiveToolPolicy.isSensitive("search_coloros_memories"))
        assertTrue(AgentSensitiveToolPolicy.isSensitive("search_notification_history"))
        assertTrue(AgentSensitiveToolPolicy.isSensitive("recent_app_activity"))
        assertTrue(AgentSensitiveToolPolicy.isSensitive("get_health_summary"))
        assertTrue(AgentSensitiveToolPolicy.isSensitive("search_personal_orders"))
        assertTrue(AgentSensitiveToolPolicy.isSensitive("search_bills"))
        assertTrue(AgentSensitiveToolPolicy.isSensitive("mcp_server_search_deadbeef"))
        assertTrue(AgentSensitiveToolPolicy.isSensitive("plugin_0123456789abcdef_demo_tool"))
        assertTrue(AgentSensitiveToolPolicy.isPrivateAtRest("plugin_0123456789abcdef_demo_tool"))
        // 剪贴板就是用户刚复制的东西（密码、验证码、地址），审批里已被当作 CLIPBOARD_READ，
        // 落盘口径必须和短信/通知一致：内容不进持久会话。
        assertTrue(AgentSensitiveToolPolicy.isSensitive("get_clipboard"))
    }

    @Test
    fun documentReadingStaysInPersistentSession() {
        // 用户 2026-11-03 拍板：读文档是日常能力，不该每次都要重新读一遍，正文允许落进会话。
        // 这条断言的作用是让"再把它塞回敏感名单"必须是一次有意识的改动。
        assertFalse(AgentSensitiveToolPolicy.isSensitive("read_document"))
        assertFalse(AgentSensitiveToolPolicy.isPrivateAtRest("read_document"))
        // 生成文档同样不进敏感名单：写出去的正文本来就是模型这一轮给进来的，回执里只有路径与字节数。
        assertFalse(AgentSensitiveToolPolicy.isSensitive("write_document"))
        assertFalse(AgentSensitiveToolPolicy.isPrivateAtRest("write_document"))
        // 就地改文档同样只在回执里留条目名、命中数与字节数；被替换的正文不进这条回执。
        assertFalse(AgentSensitiveToolPolicy.isSensitive("edit_document"))
        assertFalse(AgentSensitiveToolPolicy.isPrivateAtRest("edit_document"))
    }

    @Test
    fun currentContextCoordinatesStayOutOfPersistentSession() {
        // get_current_context 的结果里带着最近位置的经纬度（约 1 米精度），和 get_current_location 同源，
        // 不该明文落盘；但它在自动审批里只是"看一眼时间"，不能因此每次都弹确认。
        assertTrue(AgentSensitiveToolPolicy.isPrivateAtRest("get_current_context"))
        assertFalse(
            AgentApprovalPolicy.requiresApproval(
                AgentApprovalMode.AUTO,
                AgentApprovalPolicy.categoryOf("get_current_context"),
            ),
        )
    }

    @Test
    fun sensitiveToolArgumentsAndResultAreRemovedTogether() {
        val callId = "call_sensitive"
        val messages = JSONArray()
            .put(
                JSONObject()
                    .put("role", "assistant")
                    .put("content", JSONObject.NULL)
                    .put(
                        "tool_calls",
                        JSONArray().put(
                            JSONObject()
                                .put("id", callId)
                                .put("type", "function")
                                .put(
                                    "function",
                                    JSONObject()
                                        .put("name", "set_setting")
                                        .put(
                                            "arguments",
                                            """{"namespace":"global","key":"demo","value":"敏感值"}""",
                                        ),
                                ),
                        ),
                    ),
            )
            .put(
                JSONObject()
                    .put("role", "tool")
                    .put("tool_call_id", callId)
                    .put("content", """{"ok":true,"password":"secret-value"}"""),
            )

        val encoded = AgentConversationCodec.transcript(
            messages = messages,
            startIndex = 0,
            sensitiveToolCallIds = setOf(callId),
        ).joinToString { it.content + it.toolCallsJson }

        assertFalse(encoded.contains("敏感值"))
        assertFalse(encoded.contains("secret-value"))
        assertTrue(encoded.contains("redacted"))
        assertTrue(encoded.contains("未写入持久会话"))
    }

    @Test
    fun retiredRuntimeProbeDataIsRedactedWhenEncodingTranscript() {
        val messages = JSONArray(
            """[
                {"role":"assistant","tool_calls":[{"id":"legacy-probe","type":"function",
                    "function":{"name":"runtime_probe","arguments":"{\\\"source\\\":\\\"synthetic-probe-input\\\"}"}}]},
                {"role":"tool","tool_call_id":"legacy-probe","content":"synthetic-probe-output"}
            ]""",
        )
        val transcript = AgentConversationCodec.transcript(messages, 0).joinToString { it.content + it.toolCallsJson }

        assertFalse(transcript.contains("synthetic-probe-input"))
        assertFalse(transcript.contains("synthetic-probe-output"))
        assertTrue(transcript.contains("redacted"))
        assertTrue(transcript.contains("未写入持久会话"))
    }

    @Test
    fun currentContextCoordinatesAreRedactedWithoutExplicitIds() {
        // 旧会话里已经落过盘的坐标也要在重新编码时被认出来：不传 id，只靠工具名自动加进脱敏集合。
        val callId = "call_context"
        val messages = JSONArray()
            .put(
                JSONObject()
                    .put("role", "assistant")
                    .put("content", JSONObject.NULL)
                    .put(
                        "tool_calls",
                        JSONArray().put(
                            JSONObject()
                                .put("id", callId)
                                .put("type", "function")
                                .put(
                                    "function",
                                    JSONObject()
                                        .put("name", "get_current_context")
                                        .put("arguments", "{}"),
                                ),
                        ),
                    ),
            )
            .put(
                JSONObject()
                    .put("role", "tool")
                    .put("tool_call_id", callId)
                    .put("content", """{"datetime":"2026-10-29T03:20:00+08:00","location":{"latitude":31.23042,"longitude":121.4737}}"""),
            )

        val encoded = AgentConversationCodec.transcript(messages, 0).joinToString { it.content + it.toolCallsJson }

        assertFalse(encoded.contains("31.23042"))
        assertFalse(encoded.contains("121.4737"))
        assertTrue(encoded.contains("未写入持久会话"))
    }
}
