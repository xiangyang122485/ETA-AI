package io.github.mangi.eta.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey
import io.github.mangi.eta.data.model.McpDiscoveryTruncation
import io.github.mangi.eta.data.model.McpProcessHost
import io.github.mangi.eta.data.model.McpServerSetting
import io.github.mangi.eta.data.model.McpToolDefinition
import io.github.mangi.eta.data.model.McpTransportKind
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.SetSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/** Outlook 内置连接器记录的地址；Graph 根路径本身不是 MCP 端点。 */
private const val GRAPH_MAIL_ENDPOINT = "https://graph.microsoft.com/v1.0"

@Entity(tableName = "mcp_servers")
internal data class McpServerEntity(
    @PrimaryKey val id: String,
    val name: String,
    val url: String,
    @ColumnInfo(name = "transport", defaultValue = "'http'") val transport: String,
    @ColumnInfo(name = "command_line", defaultValue = "''") val command: String,
    @ColumnInfo(name = "process_host", defaultValue = "'native'") val processHost: String,
    val enabled: Boolean,
    @ColumnInfo(name = "protocol_mode") val protocolMode: String,
    @ColumnInfo(name = "authorization_type") val authorizationType: String,
    @ColumnInfo(name = "custom_header_names_json", defaultValue = "'[]'")
    val customHeaderNamesJson: String,
    @ColumnInfo(name = "url_key_param", defaultValue = "''") val urlKeyParam: String = "",
    @ColumnInfo(name = "tools_json") val toolsJson: String,
    @ColumnInfo(name = "enabled_tool_names_json") val enabledToolNamesJson: String,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "sort_order") val sortOrder: Int,
    @ColumnInfo(name = "last_refreshed_at") val lastRefreshedAt: Long?,
    @ColumnInfo(name = "last_protocol_version") val lastProtocolVersion: String?,
    @ColumnInfo(name = "tools_expire_at") val toolsExpireAt: Long?,
    @ColumnInfo(name = "server_instructions") val serverInstructions: String? = null,
    @ColumnInfo(name = "last_sync_error") val lastSyncError: String? = null,
    @ColumnInfo(name = "last_sync_error_at") val lastSyncErrorAt: Long? = null,
    @ColumnInfo(name = "tools_truncation_reason") val toolsTruncationReason: String? = null,
)

private val mcpJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}

internal fun McpServerSetting.toEntity(): McpServerEntity = McpServerEntity(
    id = id,
    name = name,
    url = url,
    transport = transport,
    command = command,
    processHost = processHost,
    enabled = enabled,
    protocolMode = protocolMode,
    authorizationType = authorizationType,
    customHeaderNamesJson = mcpJson.encodeToString(
        ListSerializer(String.serializer()),
        customHeaderNames,
    ),
    urlKeyParam = urlKeyParam,
    toolsJson = mcpJson.encodeToString(ListSerializer(McpToolDefinition.serializer()), tools),
    enabledToolNamesJson = mcpJson.encodeToString(SetSerializer(String.serializer()), enabledToolNames),
    createdAt = createdAt,
    sortOrder = sortOrder,
    lastRefreshedAt = lastRefreshedAt,
    lastProtocolVersion = lastProtocolVersion,
    toolsExpireAt = toolsExpireAt,
    serverInstructions = serverInstructions,
    lastSyncError = lastSyncError,
    lastSyncErrorAt = lastSyncErrorAt,
    toolsTruncationReason = toolsTruncationReason?.wireValue,
)

internal fun McpServerEntity.toDomain(): McpServerSetting = McpServerSetting(
    id = id,
    name = name,
    url = url,
    transport = when {
        transport == McpTransportKind.STDIO -> McpTransportKind.STDIO
        transport == McpTransportKind.SSE -> McpTransportKind.SSE
        // 内置服务器（Outlook/Graph）也走进程内实现，读回时必须保留，
        // 否则会被当成远程 HTTP 去连，报「SSE 端点没有返回事件流」。
        transport == McpTransportKind.BUILTIN -> McpTransportKind.BUILTIN
        // 旧版本把 Outlook 存成过 http；Graph 根地址不是 MCP 端点，按内置读回即可自愈。
        url.trim().trimEnd('/').equals(GRAPH_MAIL_ENDPOINT, ignoreCase = true) ->
            McpTransportKind.BUILTIN
        else -> McpTransportKind.HTTP
    },
    command = command,
    // 以后版本写进来的宿主名这一版不认识时按安卓原生读回；这一档不依赖任何附加环境，设置页里再选一次即可。
    processHost = if (processHost == McpProcessHost.LINUX) McpProcessHost.LINUX else McpProcessHost.NATIVE,
    enabled = enabled,
    protocolMode = protocolMode,
    authorizationType = authorizationType,
    customHeaderNames = runCatching {
        mcpJson.decodeFromString(ListSerializer(String.serializer()), customHeaderNamesJson)
    }.getOrDefault(emptyList()),
    urlKeyParam = urlKeyParam,
    tools = runCatching {
        mcpJson.decodeFromString(ListSerializer(McpToolDefinition.serializer()), toolsJson)
    }.getOrDefault(emptyList()),
    enabledToolNames = runCatching {
        mcpJson.decodeFromString(SetSerializer(String.serializer()), enabledToolNamesJson)
    }.getOrDefault(emptySet()),
    createdAt = createdAt,
    sortOrder = sortOrder,
    lastRefreshedAt = lastRefreshedAt,
    lastProtocolVersion = lastProtocolVersion,
    toolsExpireAt = toolsExpireAt,
    serverInstructions = serverInstructions,
    lastSyncError = lastSyncError,
    lastSyncErrorAt = lastSyncErrorAt,
    toolsTruncationReason = McpDiscoveryTruncation.fromWireValue(toolsTruncationReason),
)
