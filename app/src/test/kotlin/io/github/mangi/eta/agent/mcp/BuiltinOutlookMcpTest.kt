package io.github.mangi.eta.agent.mcp

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class BuiltinOutlookMcpTest {

    @Test
    fun toolCatalogIsCompleteAndParsable() {
        val tools = BuiltinOutlookMcp.TOOLS
        assertEquals(6, tools.size)
        assertEquals(
            setOf(
                "outlook_list_folders",
                "outlook_list_messages",
                "outlook_search_messages",
                "outlook_read_message",
                "outlook_send_message",
                "outlook_reply_message",
            ),
            tools.map { it.name }.toSet(),
        )
        tools.forEach { tool ->
            val schema = JSONObject(tool.inputSchemaJson)
            assertEquals("object", schema.optString("type"))
            assertTrue("${tool.name} 缺少说明", tool.description.isNotBlank())
        }
        assertTrue(tools.filter { it.name.startsWith("outlook_list_") }.all { it.readOnlyHint == true })
        assertTrue(tools.first { it.name == "outlook_send_message" }.readOnlyHint == false)
    }

    @Test
    fun searchAndSendValidateRequiredArguments() {
        expectIllegalArgument {
            BuiltinOutlookMcp.call("outlook_search_messages", JSONObject(), "t", FakeTransport())
        }
        expectIllegalArgument {
            BuiltinOutlookMcp.call("outlook_send_message", JSONObject(), "t", FakeTransport())
        }
        expectIllegalArgument {
            BuiltinOutlookMcp.call("outlook_read_message", JSONObject(), "t", FakeTransport())
        }
    }

    @Test
    fun listClampsTopAndKeepsFolderSegment() {
        val transport = FakeTransport()
        transport.responder = { GraphResponse(200, """{"value":[]}""") }
        BuiltinOutlookMcp.call(
            "outlook_list_messages",
            JSONObject().put("folder", "inbox").put("top", 999).put("skip", 5),
            "token",
            transport,
        )
        val url = transport.calls.single().url
        assertTrue(url.contains("/mailFolders/inbox/messages"))
        assertTrue(url.contains("top=50"))
        assertTrue(url.contains("skip=5"))
        assertTrue(url.contains("orderby=receivedDateTime"))
    }

    @Test
    fun searchEscapesQuotesInQuery() {
        val transport = FakeTransport()
        transport.responder = { GraphResponse(200, """{"value":[]}""") }
        BuiltinOutlookMcp.call(
            "outlook_search_messages",
            JSONObject().put("query", "a \"b\"").put("top", 99),
            "token",
            transport,
        )
        val url = transport.calls.single().url
        assertTrue(url.contains("%24search=%22a"))
        assertTrue(url.contains("%5C%22b%5C%22"))
        assertTrue(url.contains("top=50"))
    }

    @Test
    fun sendBuildsRecipientsAndBodyType() {
        val transport = FakeTransport()
        transport.responder = { GraphResponse(202, "") }
        BuiltinOutlookMcp.call(
            "outlook_send_message",
            JSONObject()
                .put("to", "a@x.com, b@y.com")
                .put("cc", "c@z.com")
                .put("subject", "周报")
                .put("body", "<p>hi</p>")
                .put("html", true),
            "token",
            transport,
        )
        val call = transport.calls.single()
        assertEquals("POST", call.method)
        assertTrue(call.url.endsWith("/me/sendMail"))
        val payload = JSONObject(requireNotNull(call.jsonBody))
        assertTrue(payload.getBoolean("saveToSentItems"))
        val message = payload.getJSONObject("message")
        assertEquals("周报", message.getString("subject"))
        assertEquals("HTML", message.getJSONObject("body").getString("contentType"))
        val to = message.getJSONArray("toRecipients")
        assertEquals(2, to.length())
        assertEquals(
            "b@y.com",
            to.getJSONObject(1).getJSONObject("emailAddress").getString("address"),
        )
        assertEquals(
            "c@z.com",
            message.getJSONArray("ccRecipients").getJSONObject(0)
                .getJSONObject("emailAddress").getString("address"),
        )
    }

    @Test
    fun replyAllUsesReplyAllPath() {
        val transport = FakeTransport()
        transport.responder = { GraphResponse(202, "") }
        BuiltinOutlookMcp.call(
            "outlook_reply_message",
            JSONObject().put("id", "AAMk+/==").put("comment", "收到").put("reply_all", true),
            "token",
            transport,
        )
        val call = transport.calls.single()
        assertEquals("POST", call.method)
        assertTrue(call.url.contains("/me/messages/"))
        assertTrue(call.url.endsWith("/replyAll"))
        assertEquals("收到", JSONObject(requireNotNull(call.jsonBody)).getString("comment"))
    }

    @Test
    fun readTruncatesLongBody() {
        val transport = FakeTransport()
        val body = "x".repeat(20_001)
        transport.responder = {
            GraphResponse(
                200,
                JSONObject()
                    .put("id", "m1")
                    .put("subject", "长邮件")
                    .put("receivedDateTime", "2026-01-01T00:00:00Z")
                    .put("isRead", true)
                    .put("body", JSONObject().put("content", body))
                    .toString(),
            )
        }
        val result = BuiltinOutlookMcp.call(
            "outlook_read_message",
            JSONObject().put("id", "m1"),
            "token",
            transport,
        )
        assertEquals(20_000, result.getString("body").length)
        assertTrue(result.getBoolean("truncated"))
        assertEquals("text", result.getString("body_type"))
        assertEquals("outlook.body-content-type=\"text\"", transport.calls.single().prefer)
    }

    @Test
    fun clientRefreshesTokenOnceAfterUnauthorized() {
        val transport = FakeTransport()
        var calls = 0
        transport.responder = {
            calls += 1
            if (calls == 1) {
                GraphResponse(401, """{"error":{"message":"expired"}}""")
            } else {
                GraphResponse(200, """{"value":[]}""")
            }
        }
        val client = BuiltinOutlookMcpClient(
            bearerToken = "old",
            tokenRefresher = { rejected ->
                assertEquals("old", rejected)
                "new"
            },
            transport = transport,
        )
        val tool = BuiltinOutlookMcp.TOOLS.first { it.name == "outlook_list_messages" }
        val result = client.callTool(tool, JSONObject())
        assertFalse(result.getBoolean("isError"))
        assertEquals(2, transport.calls.size)
        assertEquals("old", transport.calls[0].accessToken)
        assertEquals("new", transport.calls[1].accessToken)
    }

    @Test
    fun clientExplainsMissingGraphScopes() {
        val transport = FakeTransport()
        transport.responder = { GraphResponse(403, """{"error":{"message":"denied"}}""") }
        val client = BuiltinOutlookMcpClient(bearerToken = "token", transport = transport)
        val tool = BuiltinOutlookMcp.TOOLS.first { it.name == "outlook_list_folders" }
        val result = client.callTool(tool, JSONObject())
        assertTrue(result.getBoolean("isError"))
        val text = result.getJSONArray("content").getJSONObject(0).getString("text")
        assertTrue(text.contains("Mail.ReadWrite"))
        assertTrue(text.contains("403"))
    }

    private fun expectIllegalArgument(block: () -> Unit) {
        try {
            block()
        } catch (_: IllegalArgumentException) {
            return
        }
        fail("应当抛出 IllegalArgumentException")
    }

    private class FakeTransport : GraphMailTransport {
        data class Call(
            val method: String,
            val url: String,
            val accessToken: String,
            val jsonBody: String?,
            val prefer: String?,
        )

        val calls = mutableListOf<Call>()
        var responder: (Call) -> GraphResponse = { GraphResponse(200, "{}") }

        override fun execute(
            method: String,
            url: String,
            accessToken: String,
            jsonBody: String?,
            prefer: String?,
        ): GraphResponse {
            val call = Call(method, url, accessToken, jsonBody, prefer)
            calls += call
            return responder(call)
        }
    }
}
