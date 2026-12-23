package io.github.mangi.eta.agent.mcp

import android.content.Context
import io.github.mangi.eta.data.model.McpAuthorizationType
import io.github.mangi.eta.data.model.McpProtocolMode
import io.github.mangi.eta.data.model.McpServerSetting
import io.github.mangi.eta.data.model.McpToolDefinition
import io.github.mangi.eta.data.model.McpTransportKind
import io.github.mangi.eta.agent.qq.QqBotGateway
import io.github.mangi.eta.data.repository.McpServerRepository
import io.github.mangi.eta.data.repository.QqBotRepository
import io.github.mangi.eta.data.repository.QqTargetType
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject

/** QQ 机器人内置 MCP：状态查询与发消息；发消息必须由模型显式确认。 */
internal object BuiltinQqMcp {
    const val SERVER_ID = "builtin-qq-bot-mcp"
    const val URL = "builtin://qq-bot"
    const val SERVER_NAME = "QQ 机器人"
    const val PROTOCOL_VERSION = "2025-06-18"

    val TOOLS: List<McpToolDefinition> = listOf(
        tool(
            name = "qq_bot_status",
            title = "QQ bot status",
            description = "Read the configured QQ bot mode, whether it is enabled and the last connection or send result.",
            schema = JSONObject().put("type", "object").put("properties", JSONObject()),
            readOnly = true,
        ),
        tool(
            name = "qq_recent_messages",
            title = "Recent QQ messages",
            description = "Read the latest group, private or channel messages received by the official QQ bot gateway " +
                "(the most recent 20). Use it to see what people asked the bot.",
            schema = JSONObject().put("type", "object").put("properties", JSONObject()),
            readOnly = true,
        ),
        tool(
            name = "qq_send_message",
            title = "Send a QQ message",
            description = "Send a text message through the configured QQ bot (official Open Platform or OneBot v11). " +
                "Ask the user before sending; confirm=true is mandatory. " +
                "target_type group/private use group_openid or user openid; channel uses a channel id and is official-only.",
            schema = JSONObject()
                .put("type", "object")
                .put(
                    "properties",
                    JSONObject()
                        .put(
                            "target_type",
                            JSONObject()
                                .put("type", "string")
                                .put("enum", JSONArray().put("group").put("private").put("channel")),
                        )
                        .put("target_id", JSONObject().put("type", "string").put("description", "Group, user or channel id"))
                        .put("message", JSONObject().put("type", "string").put("description", "Message text"))
                        .put(
                            "confirm",
                            JSONObject()
                                .put("type", "boolean")
                                .put("description", "Set true only after the user explicitly agreed to send"),
                        ),
                )
                .put(
                    "required",
                    JSONArray().put("target_type").put("target_id").put("message").put("confirm"),
                ),
            readOnly = false,
        ),
    )

    suspend fun seedIfNeeded(context: Context) {
        val settings = QqBotRepository.settings()
        if (!settings.enabled) return
        if (McpServerRepository.serverById(SERVER_ID) != null) return
        val draft = McpServerSetting(
            id = SERVER_ID,
            name = SERVER_NAME,
            url = URL,
            transport = McpTransportKind.BUILTIN,
            protocolMode = McpProtocolMode.LEGACY,
            authorizationType = McpAuthorizationType.NONE,
        )
        val discovered = McpServerManager.discover(draft, bearerToken = null)
        val added = McpServerRepository.add(discovered, bearerToken = "")
        McpServerRepository.setAllToolsEnabled(added.id, true)
    }

    internal fun call(toolName: String, arguments: JSONObject): JSONObject = when (toolName) {
        "qq_bot_status" -> status()
        "qq_recent_messages" -> recent()
        "qq_send_message" -> send(arguments)
        else -> failure("UNKNOWN_TOOL", "未知的 QQ 机器人工具：$toolName")
    }

    private fun recent(): JSONObject {
        val array = JSONArray()
        QqBotGateway.events.value.take(20).forEach { event ->
            array.put(
                JSONObject()
                    .put("kind", event.kind)
                    .put("sender", event.sender)
                    .put("content", event.content)
                    .put("at", event.at),
            )
        }
        return JSONObject().put("ok", true).put("count", array.length()).put("messages", array)
    }

    private fun status(): JSONObject = runBlocking {
        val settings = QqBotRepository.settings()
        JSONObject()
            .put("ok", true)
            .put("enabled", settings.enabled)
            .put("mode", settings.mode.name.lowercase())
            .put("app_id", settings.appId)
            .put("onebot_url", settings.oneBotBaseUrl)
            .put("status", settings.status)
            .put("last_error", settings.lastError ?: JSONObject.NULL)
            .put("has_secret", QqBotRepository.hasSecret())
    }

    private fun send(arguments: JSONObject): JSONObject = runBlocking {
        if (!arguments.optBoolean("confirm", false)) {
            return@runBlocking failure(
                "CONFIRMATION_REQUIRED",
                "发送消息前必须先征得用户同意，确认后再以 confirm=true 调用",
            )
        }
        val targetType = when (arguments.optString("target_type").lowercase()) {
            "group" -> QqTargetType.GROUP
            "private" -> QqTargetType.PRIVATE
            "channel" -> QqTargetType.CHANNEL
            else -> return@runBlocking failure("INVALID_ARGUMENT", "target_type 必须是 group/private/channel")
        }
        val targetId = arguments.optString("target_id")
        val message = arguments.optString("message")
        if (targetId.isBlank() || message.isBlank()) {
            return@runBlocking failure("INVALID_ARGUMENT", "target_id 与 message 不能为空")
        }
        try {
            val result = QqBotRepository.send(targetType, targetId, message)
            JSONObject().put("ok", true).put("result", result)
        } catch (error: Throwable) {
            failure("QQ_SEND_FAILED", error.message ?: "发送失败")
        }
    }

    fun failure(code: String, message: String): JSONObject =
        JSONObject().put("ok", false).put("code", code).put("message", message)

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

internal class BuiltinQqMcpClient : McpClient {
    override fun discoverTools(): McpToolDiscovery = McpToolDiscovery(
        protocolVersion = BuiltinQqMcp.PROTOCOL_VERSION,
        tools = BuiltinQqMcp.TOOLS,
        cacheTtlMs = null,
        instructions = "QQ bot tools are available after enabling a bot in Device space. Ask before sending messages.",
    )

    override fun callTool(tool: McpToolDefinition, arguments: JSONObject): JSONObject {
        val payload = runCatching { BuiltinQqMcp.call(tool.name, arguments) }
            .getOrElse { error ->
                BuiltinQqMcp.failure("QQ_TOOL_FAILED", error.message ?: error.javaClass.simpleName)
            }
        val failed = !payload.optBoolean("ok", true)
        return JSONObject()
            .put(
                "content",
                JSONArray().put(JSONObject().put("type", "text").put("text", payload.toString())),
            )
            .put("isError", failed)
    }

    override fun close() = Unit
}
