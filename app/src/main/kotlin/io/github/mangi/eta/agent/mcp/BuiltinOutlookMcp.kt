package io.github.mangi.eta.agent.mcp

import io.github.mangi.eta.agent.model.provider.AgentHttpClient
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.data.model.McpToolDefinition
import java.io.IOException
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

internal class GraphResponse(
    val status: Int,
    val body: String,
) {
    val successful: Boolean get() = status in 200..299

    val json: JSONObject?
        get() = body.takeIf { it.isNotBlank() }?.let { runCatching { JSONObject(it) }.getOrNull() }
}

internal class GraphHttpException(
    val status: Int,
    val detail: String = "",
) : IOException("Microsoft Graph HTTP $status")

/** 单测替换这一层即可覆盖 URL、方法、请求体，而不真的连 Graph。 */
internal interface GraphMailTransport {
    fun execute(
        method: String,
        url: String,
        accessToken: String,
        jsonBody: String? = null,
        prefer: String? = null,
    ): GraphResponse
}

internal object OkHttpGraphMailTransport : GraphMailTransport {
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    override fun execute(
        method: String,
        url: String,
        accessToken: String,
        jsonBody: String?,
        prefer: String?,
    ): GraphResponse {
        val builder = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $accessToken")
            .header("Accept", "application/json")
        prefer?.let { builder.header("Prefer", it) }
        val body = jsonBody?.toRequestBody(jsonMediaType)
        builder.method(method.uppercase(), body)
        AgentHttpClient.toolClient.newCall(builder.build()).execute().use { response ->
            val text = response.body.string().orEmpty().take(MAX_BODY_CHARS)
            return GraphResponse(response.code, text)
        }
    }

    private const val MAX_BODY_CHARS = 2_000_000
}

/**
 * 内置 Outlook 邮件工具：直接用 Microsoft Graph 访问登录账号，不经过 Node 运行时。
 *
 * 工具名固定加 `outlook_` 前缀，避免与其他服务器里的 list/search 工具混淆；
 * 所有写操作都标 `destructive`，由设置页启用前的审批门拦一次。
 */
internal object BuiltinOutlookMcp {
    const val PROTOCOL_VERSION = "2025-06-18"
    const val GRAPH_BASE = "https://graph.microsoft.com/v1.0"

    const val USAGE_NOTE =
        "Outlook 邮箱由 Microsoft Graph 直接访问：时间均为 ISO 8601（UTC），" +
            "邮件 id 只在当前账号内有效；搜索使用 Graph 的 KQL 语法（如 from:、subject:、hasAttachment:true）。"

    private const val MAX_BODY_CHARS = 20_000
    private const val MAX_TOP = 50
    private const val LIST_SELECT =
        "id,subject,from,toRecipients,receivedDateTime,isRead,bodyPreview,hasAttachments"
    private const val READ_SELECT =
        "id,subject,from,toRecipients,ccRecipients,receivedDateTime,isRead,hasAttachments,body"

    val TOOLS: List<McpToolDefinition> = listOf(
        tool(
            name = "outlook_list_folders",
            title = "列出邮件文件夹",
            description = "列出 Outlook 邮箱的文件夹及其邮件总数、未读数。",
            schema = JSONObject()
                .put("type", "object")
                .put("properties", JSONObject()),
            readOnly = true,
        ),
        tool(
            name = "outlook_list_messages",
            title = "列出邮件",
            description = "按接收时间倒序列出某个文件夹（默认收件箱）的邮件摘要，不返回正文。",
            schema = JSONObject()
                .put("type", "object")
                .put(
                    "properties",
                    JSONObject()
                        .put(
                            "folder",
                            JSONObject()
                                .put("type", "string")
                                .put("description", "文件夹 id 或 well-known 名称，默认 inbox"),
                        )
                        .put("top", JSONObject().put("type", "integer").put("description", "返回条数，默认 20，最多 50"))
                        .put("skip", JSONObject().put("type", "integer").put("description", "跳过条数，默认 0")),
                ),
            readOnly = true,
        ),
        tool(
            name = "outlook_search_messages",
            title = "搜索邮件",
            description = "用 Graph KQL 搜索整个邮箱，返回邮件摘要。",
            schema = JSONObject()
                .put("type", "object")
                .put(
                    "properties",
                    JSONObject()
                        .put("query", JSONObject().put("type", "string").put("description", "搜索表达式，如 from:a@b.com 或 subject:账单"))
                        .put("top", JSONObject().put("type", "integer").put("description", "返回条数，默认 10，最多 50")),
                )
                .put("required", JSONArray().put("query")),
            readOnly = true,
        ),
        tool(
            name = "outlook_read_message",
            title = "读取邮件",
            description = "读取一封邮件的完整内容（含正文），可指定纯文本或 HTML。",
            schema = JSONObject()
                .put("type", "object")
                .put(
                    "properties",
                    JSONObject()
                        .put("id", JSONObject().put("type", "string").put("description", "邮件 id，来自列表或搜索结果"))
                        .put(
                            "format",
                            JSONObject()
                                .put("type", "string")
                                .put("description", "text 或 html，默认 text"),
                        ),
                )
                .put("required", JSONArray().put("id")),
            readOnly = true,
        ),
        tool(
            name = "outlook_send_message",
            title = "发送邮件",
            description = "发送一封新邮件。收件人可填一个地址，或用英文逗号分隔多个。",
            schema = JSONObject()
                .put("type", "object")
                .put(
                    "properties",
                    JSONObject()
                        .put("to", JSONObject().put("type", "string").put("description", "收件人地址，多个用英文逗号分隔"))
                        .put("cc", JSONObject().put("type", "string").put("description", "抄送地址，多个用英文逗号分隔"))
                        .put("bcc", JSONObject().put("type", "string").put("description", "密送地址，多个用英文逗号分隔"))
                        .put("subject", JSONObject().put("type", "string").put("description", "邮件主题"))
                        .put("body", JSONObject().put("type", "string").put("description", "邮件正文"))
                        .put("html", JSONObject().put("type", "boolean").put("description", "正文是否为 HTML，默认 false")),
                )
                .put("required", JSONArray().put("to")),
            readOnly = false,
        ),
        tool(
            name = "outlook_reply_message",
            title = "回复邮件",
            description = "回复一封已有邮件，可选择回复全部。",
            schema = JSONObject()
                .put("type", "object")
                .put(
                    "properties",
                    JSONObject()
                        .put("id", JSONObject().put("type", "string").put("description", "要回复的邮件 id"))
                        .put("comment", JSONObject().put("type", "string").put("description", "回复正文"))
                        .put("reply_all", JSONObject().put("type", "boolean").put("description", "是否回复全部，默认 false")),
                )
                .put("required", JSONArray().put("id")),
            readOnly = false,
        ),
    )

    fun call(
        name: String,
        arguments: JSONObject,
        accessToken: String,
        transport: GraphMailTransport,
    ): JSONObject = when (name) {
        "outlook_list_folders" -> listFolders(accessToken, transport)
        "outlook_list_messages" -> listMessages(arguments, accessToken, transport)
        "outlook_search_messages" -> searchMessages(arguments, accessToken, transport)
        "outlook_read_message" -> readMessage(arguments, accessToken, transport)
        "outlook_send_message" -> sendMessage(arguments, accessToken, transport)
        "outlook_reply_message" -> replyMessage(arguments, accessToken, transport)
        else -> throw IllegalArgumentException("未知的 Outlook 工具：$name")
    }

    private fun listFolders(token: String, transport: GraphMailTransport): JSONObject {
        val response = transport.execute(
            "GET",
            endpoint("/me/mailFolders", "top" to "100", "\$select" to "id,displayName,totalItemCount,unreadItemCount"),
            token,
        )
        val json = response.requireOk()
        val values = json.optJSONArray("value") ?: JSONArray()
        val folders = JSONArray()
        for (index in 0 until values.length()) {
            val folder = values.optJSONObject(index) ?: continue
            folders.put(
                JSONObject()
                    .put("id", folder.optString("id"))
                    .put("name", folder.optString("displayName"))
                    .put("total", folder.optInt("totalItemCount"))
                    .put("unread", folder.optInt("unreadItemCount")),
            )
        }
        return JSONObject().put("ok", true).put("folders", folders)
    }

    private fun listMessages(
        arguments: JSONObject,
        token: String,
        transport: GraphMailTransport,
    ): JSONObject {
        val folder = arguments.optString("folder").trim().ifBlank { "inbox" }
        val top = topOf(arguments, default = 20)
        val skip = arguments.optInt("skip", 0).coerceAtLeast(0)
        val response = transport.execute(
            "GET",
            endpointSegments(
                listOf("me", "mailFolders", folder, "messages"),
                "\$top" to top.toString(),
                "\$skip" to skip.toString(),
                "\$orderby" to "receivedDateTime desc",
                "\$select" to LIST_SELECT,
            ),
            token,
        )
        return messageListResult(response.requireOk())
    }

    private fun searchMessages(
        arguments: JSONObject,
        token: String,
        transport: GraphMailTransport,
    ): JSONObject {
        val query = arguments.optString("query").trim()
        if (query.isEmpty()) throw IllegalArgumentException("搜索需要 query")
        val top = topOf(arguments, default = 10)
        val escaped = "\"" + query.replace("\"", "\\\"") + "\""
        val response = transport.execute(
            "GET",
            endpoint("/me/messages", "\$search" to escaped, "\$top" to top.toString(), "\$select" to LIST_SELECT),
            token,
        )
        return messageListResult(response.requireOk())
    }

    private fun readMessage(
        arguments: JSONObject,
        token: String,
        transport: GraphMailTransport,
    ): JSONObject {
        val id = arguments.optString("id").trim()
        if (id.isEmpty()) throw IllegalArgumentException("读取邮件需要 id")
        val format = arguments.optString("format").trim().lowercase()
        val html = format == "html"
        val response = transport.execute(
            "GET",
            endpointSegments(
                listOf("me", "messages", id),
                "\$select" to READ_SELECT,
            ),
            token,
            prefer = if (html) null else "outlook.body-content-type=\"text\"",
        )
        val json = response.requireOk()
        val body = json.optJSONObject("body")?.optString("content").orEmpty()
        val overflow = body.length > MAX_BODY_CHARS
        return JSONObject()
            .put("ok", true)
            .put("id", json.optString("id"))
            .put("subject", json.optString("subject"))
            .put("from", senderOf(json.optJSONObject("from")))
            .put("to", recipientsOf(json.optJSONArray("toRecipients")))
            .put("cc", recipientsOf(json.optJSONArray("ccRecipients")))
            .put("received", json.optString("receivedDateTime"))
            .put("isRead", json.optBoolean("isRead"))
            .put("body_type", if (html) "html" else "text")
            .put("body", if (overflow) body.take(MAX_BODY_CHARS) else body)
            .put("truncated", overflow)
    }

    private fun sendMessage(
        arguments: JSONObject,
        token: String,
        transport: GraphMailTransport,
    ): JSONObject {
        val to = addresses(arguments.opt("to"))
        if (to.isEmpty()) throw IllegalArgumentException("发送邮件至少需要一个收件人")
        val html = arguments.optBoolean("html", false)
        val message = JSONObject()
            .put("subject", arguments.optString("subject"))
            .put(
                "body",
                JSONObject()
                    .put("contentType", if (html) "HTML" else "Text")
                    .put("content", arguments.optString("body")),
            )
            .put("toRecipients", recipientArray(to))
        addresses(arguments.opt("cc")).takeIf { it.isNotEmpty() }?.let {
            message.put("ccRecipients", recipientArray(it))
        }
        addresses(arguments.opt("bcc")).takeIf { it.isNotEmpty() }?.let {
            message.put("bccRecipients", recipientArray(it))
        }
        val payload = JSONObject()
            .put("message", message)
            .put("saveToSentItems", true)
        transport.execute("POST", endpoint("/me/sendMail"), token, jsonBody = payload.toString())
            .requireOk()
        return JSONObject().put("ok", true).put("message", "邮件已发送")
    }

    private fun replyMessage(
        arguments: JSONObject,
        token: String,
        transport: GraphMailTransport,
    ): JSONObject {
        val id = arguments.optString("id").trim()
        if (id.isEmpty()) throw IllegalArgumentException("回复邮件需要 id")
        val action = if (arguments.optBoolean("reply_all", false)) "replyAll" else "reply"
        val payload = JSONObject().put("comment", arguments.optString("comment"))
        transport.execute(
            "POST",
            endpointSegments(listOf("me", "messages", id, action)),
            token,
            jsonBody = payload.toString(),
        ).requireOk()
        return JSONObject().put("ok", true).put("message", "回复已发送")
    }

    private fun messageListResult(json: JSONObject): JSONObject {
        val values = json.optJSONArray("value") ?: JSONArray()
        val messages = JSONArray()
        for (index in 0 until values.length()) {
            val message = values.optJSONObject(index) ?: continue
            messages.put(
                JSONObject()
                    .put("id", message.optString("id"))
                    .put("subject", message.optString("subject"))
                    .put("from", senderOf(message.optJSONObject("from")))
                    .put("to", recipientsOf(message.optJSONArray("toRecipients")))
                    .put("received", message.optString("receivedDateTime"))
                    .put("isRead", message.optBoolean("isRead"))
                    .put("preview", message.optString("bodyPreview"))
                    .put("hasAttachments", message.optBoolean("hasAttachments")),
            )
        }
        return JSONObject().put("ok", true).put("count", messages.length()).put("messages", messages)
    }

    private fun GraphResponse.requireOk(): JSONObject {
        if (successful) return json ?: JSONObject()
        val detail = json?.optJSONObject("error")?.optString("message").orEmpty()
        throw GraphHttpException(status, detail.take(200))
    }

    private fun topOf(arguments: JSONObject, default: Int): Int =
        arguments.optInt("top", default).coerceIn(1, MAX_TOP)

    private fun addresses(raw: Any?): List<String> = when (raw) {
        is JSONArray -> (0 until raw.length())
            .mapNotNull { raw.optString(it).trim().takeIf(String::isNotEmpty) }
        is String -> raw.split(',', ';').map(String::trim).filter(String::isNotEmpty)
        else -> emptyList()
    }

    private fun recipientArray(addresses: List<String>): JSONArray = JSONArray().also { array ->
        addresses.forEach { address ->
            array.put(JSONObject().put("emailAddress", JSONObject().put("address", address)))
        }
    }

    private fun senderOf(node: JSONObject?): String {
        val email = node?.optJSONObject("emailAddress") ?: return ""
        val address = email.optString("address")
        val name = email.optString("name")
        return if (name.isBlank() || name == address) address else "$name <$address>"
    }

    private fun recipientsOf(array: JSONArray?): List<String> {
        if (array == null) return emptyList()
        return (0 until array.length()).mapNotNull { index ->
            val email = array.optJSONObject(index)?.optJSONObject("emailAddress")
            val address = email?.optString("address").orEmpty()
            val name = email?.optString("name").orEmpty()
            when {
                address.isBlank() -> null
                name.isBlank() || name == address -> address
                else -> "$name <$address>"
            }
        }
    }

    private fun endpoint(path: String, vararg query: Pair<String, String>): String {
        val builder = (GRAPH_BASE + path).toHttpUrl().newBuilder()
        query.forEach { (name, value) -> builder.addQueryParameter(name, value) }
        return builder.build().toString()
    }

    /** 邮件与文件夹 id 可能带 `/`、`+` 等字符，逐段编码后再拼查询参数。 */
    private fun endpointSegments(
        segments: List<String>,
        vararg query: Pair<String, String>,
    ): String {
        val builder = GRAPH_BASE.toHttpUrl().newBuilder()
        segments.forEach(builder::addPathSegment)
        query.forEach { (name, value) -> builder.addQueryParameter(name, value) }
        return builder.build().toString()
    }

    private fun tool(
        name: String,
        title: String,
        description: String,
        schema: JSONObject,
        readOnly: Boolean,
    ) = McpToolDefinition(
        name = name,
        title = title,
        description = description,
        inputSchemaJson = schema.toString(),
        readOnlyHint = readOnly,
        destructiveHint = !readOnly,
        idempotentHint = readOnly,
        openWorldHint = true,
    )
}

/**
 * 进程内的 MCP 客户端：目录是静态的，调用直接落到 Graph。
 * 令牌由 `McpServerRepository.connectToken` 传入；401 时用同一份刷新器再换一次。
 */
internal class BuiltinOutlookMcpClient(
    bearerToken: String?,
    private val tokenRefresher: ((String?) -> String?)? = null,
    private val transport: GraphMailTransport = OkHttpGraphMailTransport,
    private val controller: AgentRunController = AgentRunController(),
) : McpClient {
    @Volatile
    private var token: String? = bearerToken?.takeIf { it.isNotBlank() }

    override fun discoverTools(): McpToolDiscovery {
        val current = token ?: throw IOException("Outlook 未登录，请重新登录")
        val response = try {
            transport.execute(
                "GET",
                "https://graph.microsoft.com/v1.0/me?\$select=displayName,mail,userPrincipalName",
                current,
            )
        } catch (failure: IOException) {
            throw IOException("无法连接 Microsoft Graph，请检查网络后重试", failure)
        }
        if (!response.successful) {
            throw IOException(describe(GraphHttpException(response.status)))
        }
        return McpToolDiscovery(
            protocolVersion = BuiltinOutlookMcp.PROTOCOL_VERSION,
            tools = BuiltinOutlookMcp.TOOLS,
            cacheTtlMs = null,
            instructions = BuiltinOutlookMcp.USAGE_NOTE,
        )
    }

    override fun callTool(tool: McpToolDefinition, arguments: JSONObject): JSONObject {
        val first = token ?: return failure("Outlook 未登录，请重新登录")
        return try {
            success(BuiltinOutlookMcp.call(tool.name, arguments, first, transport).toString())
        } catch (failure: GraphHttpException) {
            if (failure.status != 401) return failure(describe(failure))
            val refreshed = tokenRefresher?.invoke(first)?.takeIf { it.isNotBlank() }
            if (refreshed == null || refreshed == first) return failure(describe(failure))
            token = refreshed
            try {
                success(BuiltinOutlookMcp.call(tool.name, arguments, refreshed, transport).toString())
            } catch (second: GraphHttpException) {
                failure(describe(second))
            } catch (second: IOException) {
                failure(networkMessage())
            }
        } catch (failure: IOException) {
            failure(networkMessage())
        } catch (failure: IllegalArgumentException) {
            failure(failure.message ?: "参数不正确")
        }
    }

    override fun close() = Unit

    private fun describe(failure: GraphHttpException): String {
        // 状态码和 Graph 的错误码是排查登录/权限问题的关键，且不含邮件内容。
        runCatching {
            AndroidAgentLogger.warn(
                "Outlook Graph error: status=${failure.status}, " +
                    "detail=${failure.detail.take(200)}",
            )
        }
        return when (failure.status) {
            401 -> "Outlook 登录已失效，请重新登录"
            403 -> "Microsoft Graph 拒绝了请求（HTTP 403）；" +
                "请确认已授予 Mail.ReadWrite / Mail.Send 并完成管理员同意"
            404 -> if (failure.detail.contains("MailboxNotEnabled", ignoreCase = true)) {
                "这个账号在当前目录里没有可用的邮箱（常见于访客账号）；" +
                    "请改用 Outlook 邮箱地址重新登录"
            } else {
                "邮件或文件夹不存在（可能已被移动或删除）"
            }
            429 -> "请求过于频繁，请稍后再试"
            else -> buildString {
                append("Microsoft Graph 返回 HTTP ${failure.status}")
                if (failure.detail.isNotBlank()) append("：").append(failure.detail)
            }
        }
    }

    private fun networkMessage(): String = "无法连接 Microsoft Graph，请检查网络后重试"

    private fun success(text: String): JSONObject = JSONObject()
        .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", text)))
        .put("isError", false)

    private fun failure(message: String): JSONObject = JSONObject()
        .put(
            "content",
            JSONArray().put(
                JSONObject().put("type", "text").put(
                    "text",
                    JSONObject().put("ok", false).put("message", message).toString(),
                ),
            ),
        )
        .put("isError", true)
}