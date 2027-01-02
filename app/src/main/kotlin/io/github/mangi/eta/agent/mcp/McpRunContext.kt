package io.github.mangi.eta.agent.mcp

import android.content.Context
import android.util.Base64
import io.github.mangi.eta.agent.media.AgentImageCodec
import io.github.mangi.eta.agent.media.RawToolImage
import io.github.mangi.eta.agent.media.ToolImageActivityPayload
import io.github.mangi.eta.agent.media.ToolImageStore
import io.github.mangi.eta.agent.media.hasSupportedImageMagic
import io.github.mangi.eta.agent.model.catalog.AgentToolSchema
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.data.model.McpAuthorizationType
import io.github.mangi.eta.data.model.McpProtocolMode
import io.github.mangi.eta.data.model.McpServerSetting
import io.github.mangi.eta.plugin.EtaKernel
import io.github.mangi.eta.data.model.McpToolDefinition
import io.github.mangi.eta.data.repository.McpServerRepository
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

/** [JSONObject.optString] 对 JSON null 返回字面 "null"，当工具名/查询词用会直接污染请求。 */
private fun JSONObject.optText(key: String): String = if (isNull(key)) "" else optString(key)

internal class McpRunTool(
    val modelName: String,
    val server: McpServerSetting,
    val definition: McpToolDefinition,
    val bearerToken: String?,
    val environment: Map<String, String> = emptyMap(),
    val customHeaders: Map<String, String> = emptyMap(),
    /** URL 查询参数档的密钥；只在本轮内存里，随服务器设置冻结。 */
    val urlKeyValue: String? = null,
    val pluginBinding: EtaKernel.PluginMcpServerBinding? = null,
)

private data class ConfiguredMcpServer(
    val setting: McpServerSetting,
    val pluginBinding: EtaKernel.PluginMcpServerBinding? = null,
)

/** 一台已启用的 MCP 服务器在 initialize 里给出的用法说明，按服务器名归属。 */
internal data class McpServerUsageNote(
    val serverName: String,
    val instructions: String,
)

/**
 * 一次 run 使用冻结的 MCP 工具目录，设置变更从下一次 run 生效。
 *
 * 启用工具数在 [DIRECT_TOOL_LIMIT] 以内时直接展开到模型工具数组；
 * 超出时自动切入 [McpCatalogTools] 目录模式，兼顾 Provider 工具上限与全量可达性。
 */
internal class McpRunSnapshot(
    val tools: List<McpRunTool>,
    val truncated: Boolean = false,
) {
    private val byModelName = tools.associateBy(McpRunTool::modelName)

    val usesCatalogMode: Boolean get() = tools.size > DIRECT_TOOL_LIMIT

    fun resolve(modelName: String): McpRunTool? = byModelName[modelName]

    fun serverSummaries(): List<Pair<String, Int>> {
        val counts = LinkedHashMap<String, Int>()
        tools.forEach { tool ->
            counts[tool.server.name] = (counts[tool.server.name] ?: 0) + 1
        }
        return counts.entries.map { it.key to it.value }
    }

    fun appendModelTools(destination: JSONArray) {
        if (usesCatalogMode) {
            McpCatalogTools.appendSchemas(this, destination)
            return
        }
        tools.forEach { tool ->
            val description = buildString {
                append("Tool from MCP server '").append(tool.server.name).append("'")
                tool.definition.description.trim().takeIf { it.isNotBlank() }?.let {
                    append(". ").append(it)
                }
            }
            destination.put(
                AgentToolSchema.function(
                    name = tool.modelName,
                    description = description,
                    parameters = parseSchemaObject(tool.definition.inputSchemaJson),
                ),
            )
        }
        val payload = JSONObject()
            .put("ok", true)
            .put("total", matched.size)
            .put("offset", offset)
            .put("returned", page.size)
            .put("has_more", hasMore)
            .put("servers", servers)
            .put("how_to_call", DIRECTORY_HOW_TO_CALL)
        // 不带过滤时额外给一份紧凑原名索引：46 条工具的目录里，模型先看到名字就不会再猜。
        if (terms.isEmpty() && serverFilter.isEmpty() && offset == 0) {
            val index = JSONObject()
            var truncated = false
            page.groupBy { it.server.name }.forEach { (serverName, serverTools) ->
                index.put(
                    serverName,
                    JSONArray(serverTools.take(MAX_DIRECTORY_INDEX_NAMES).map { it.definition.name }),
                )
                if (serverTools.size > MAX_DIRECTORY_INDEX_NAMES) truncated = true
            }
            payload.put("name_index", index)
            if (truncated) {
                payload.put(
                    "name_index_note",
                    "每台服务器最多列出 $MAX_DIRECTORY_INDEX_NAMES 个原名；用 query/server 查其余名称",
                )
            }
        }
        if (hasMore) {
            payload.put("next_offset", nextOffset)
                .put(
                    "message",
                    "还有 ${matched.size - nextOffset} 条未显示；传 offset=$nextOffset 继续翻页，" +
                        "或用 query/server 缩小范围",
                )
        }
        return AgentModelClient.ToolResult(content = payload.toString())
    }

    private fun firstLine(text: String): String = text.trim()
        .lineSequence()
        .firstOrNull { it.isNotBlank() }
        .orEmpty()
        .take(MAX_DIRECTORY_SUMMARY_CHARS)

    /**
     * 一次取多个工具的参数 schema。模型要做多步任务时，逐个查会多出好几轮往返；
     * 名字仍按原名/完整名/标题回找，找不到的放进 unknown，已经找到的照常返回。
     */
    private fun directoryBatchResult(names: JSONArray): AgentModelClient.ToolResult {
        val requested = (0 until names.length())
            .mapNotNull { index -> names.optString(index).trim().takeIf { it.isNotEmpty() } }
            .distinct()
            .take(MAX_DIRECTORY_BATCH)
        val found = JSONArray()
        val unknown = JSONArray()
        val ambiguous = JSONArray()
        requested.forEach { name ->
            val candidates = looseCandidates(name)
            when {
                candidates.size == 1 -> found.put(toolDetail(candidates.single()))
                candidates.size > 1 -> ambiguous.put(
                    JSONObject()
                        .put("name", name)
                        .put(
                            "candidates",
                            JSONArray(candidates.take(MAX_LISTED_TOOLS).map { it.modelName }),
                        ),
                )
                else -> unknown.put(name)
            }
        }
        val payload = JSONObject()
            .put("ok", unknown.length() == 0 && ambiguous.length() == 0)
            .put("tools", found)
        if (ambiguous.length() > 0) {
            // 重名时 resolveLoose 返回 null，之前会被当成"未匹配"，模型就继续猜名字。
            payload.put("ambiguous", ambiguous)
                .put("message", "部分名称匹配到多个工具，请改用 ambiguous.candidates 里的完整名称")
        }
        if (unknown.length() > 0) {
            payload.put("unknown", unknown)
                .put("message", "部分名称未匹配；先用 mcp_tools 不带 name 查目录，或带 query 缩小范围")
        }
        return AgentModelClient.ToolResult(content = payload.toString())
    }

    private fun toolDetail(tool: McpRunTool): JSONObject = JSONObject()
        .put("ok", true)
        .put("name", tool.modelName)
        .put("server", tool.server.name)
        .put("tool", tool.definition.name)
        .put("title", tool.definition.title.ifBlank { tool.definition.name })
        .put("description", tool.definition.description.take(MAX_DIRECTORY_DESCRIPTION_CHARS))
        .put("parameters", runCatching { JSONObject(tool.definition.inputSchemaJson) }
            .getOrElse { JSONObject() })
        .put("how_to_call", "用 mcp_call 调用，name 填 \"${tool.modelName}\"，arguments 按 parameters 构造")

    private fun directoryFailure(code: String, message: String): AgentModelClient.ToolResult =
        AgentModelClient.ToolResult(
            content = JSONObject()
                .put("ok", false)
                .put("code", code)
                .put("message", message)
                .toString(),
        )

    private fun directoryListSchema(indexNote: String = ""): JSONObject = JSONObject()
        .put("type", "function")
        .put(
            "function",
            JSONObject()
                .put("name", DIRECTORY_LIST_TOOL)
                .put(
                    "description",
                    buildString {
                        if (indexNote.isNotBlank()) append(indexNote).append('\n')
                        append(
                            "列出本轮可调用的 MCP 工具。不带参数一次列出全部「名称 + 原名 + 标题 + 一句话说明」；" +
                                "结果特别大时可传 offset/limit 分页。传 name 返回该工具的参数 schema，传 names 可一次取多个；" +
                                "name 也接受服务器里的工具原名。可用 server/query 过滤，" +
                                "query 支持空格分隔的多个关键词（每个词都要命中）。",
                        )
                    },
                )
                .put(
                    "parameters",
                    JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject()
                                .put("name", JSONObject().put("type", "string").put("description", "工具名（取自本工具返回的 name，也可用工具原名）"))
                                .put(
                                    "names",
                                    JSONObject()
                                        .put("type", "array")
                                        .put("items", JSONObject().put("type", "string"))
                                        .put("description", "一次取多个工具的参数 schema（最多 $MAX_DIRECTORY_BATCH 个）"),
                                )
                                .put("server", JSONObject().put("type", "string").put("description", "按服务器名过滤"))
                                .put("query", JSONObject().put("type", "string").put("description", "按名称或说明里的关键词过滤"))
                                .put("offset", JSONObject().put("type", "integer").put("description", "翻页起点，取上一次返回的 next_offset"))
                                .put(
                                    "limit",
                                    JSONObject().put("type", "integer")
                                        .put("description", "可选，限制本页条数；省略则返回全部剩余条目"),
                                ),
                        ),
                ),
        )

    private fun directoryCallSchema(): JSONObject = JSONObject()
        .put("type", "function")
        .put(
            "function",
            JSONObject()
                .put("name", DIRECTORY_CALL_TOOL)
                .put(
                    "description",
                    "按名称调用本轮可用的 MCP 工具（包括 mcp_tools 列出的大目录服务器工具）。" +
                        "arguments 是传给该工具的参数对象。",
                )
                .put(
                    "parameters",
                    JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject()
                                .put("name", JSONObject().put("type", "string").put("description", "工具名，取自 mcp_tools 的返回"))
                                .put("arguments", JSONObject().put("type", "object").put("description", "按 mcp_tools name 查询得到的 parameters 构造")),
                        )
                        .put("required", JSONArray().put("name")),
                ),
        )

    companion object {
        val EMPTY = McpRunSnapshot(emptyList())

        const val DIRECT_TOOL_LIMIT = 64
        const val MAX_SNAPSHOT_TOOLS = 4_096

        suspend fun load(): McpRunSnapshot {
            val loaded = mutableListOf<Pair<McpServerSetting, String?>>()
            val now = System.currentTimeMillis()
            McpServerRepository.enabledServers().forEach { configured ->
                val bearerToken = runCatching {
                    McpOAuthManager.resolveAccessToken(configured)
                }.getOrElse { failure ->
                    if (failure is McpOAuthException) {
                        AndroidAgentLogger.warn(
                            "MCP OAuth token unavailable for run: serverId=${configured.id} code=${failure.code}",
                        )
                    }
                    null
                }
                val needsRefresh = configured.lastProtocolVersion == null ||
                    configured.lastProtocolVersion == McpProtocolMode.LATEST &&
                    (configured.toolsExpireAt == null || configured.toolsExpireAt <= now)
                val canAttemptRefresh = configured.authorizationType != McpAuthorizationType.OAUTH ||
                    !bearerToken.isNullOrBlank()
                val server = if (needsRefresh && canAttemptRefresh) {
                    runCatching {
                        McpServerManager.discover(
                            server = configured,
                            bearerToken = bearerToken,
                            onUnauthorizedRefresh = { rejected ->
                                McpOAuthManager.refreshOnUnauthorized(configured, rejected)
                            },
                        ).also {
                            McpServerRepository.update(it)
                        }
                    }.getOrNull()
                        ?: if (configured.tools.isNotEmpty()) configured else return@forEach
                } else {
                    activeTools.forEach { tool ->
                        val modelName = modelToolName(server.id, tool.name)
                        McpToolLabels.remember(modelName, server.name, tool)
                        projected += McpRunTool(
                            modelName = modelName,
                            server = server,
                            definition = tool,
                            bearerToken = request.bearerToken,
                            environment = request.environment,
                            customHeaders = request.customHeaders,
                            urlKeyValue = request.urlKeyValue,
                            pluginBinding = request.pluginBinding,
                        )
                    }
                    instructionSources.getOrPut(server.id) {
                        server.name to server.serverInstructions?.takeIf { it.isNotBlank() }
                    }
                }
                loaded += server to bearerToken
            }
            val snapshot = fromServers(loaded)
            if (snapshot.usesCatalogMode) {
                AndroidAgentLogger.info(
                    "MCP run tools catalog mode: enabled=${snapshot.tools.size} " +
                        "servers=${snapshot.serverSummaries().size} direct_limit=$DIRECT_TOOL_LIMIT",
                )
            }
            if (snapshot.truncated) {
                AndroidAgentLogger.warn(
                    "MCP run tools snapshot truncated at safety limit=$MAX_SNAPSHOT_TOOLS",
                )
            }
            return snapshot
        }

        internal fun fromServers(entries: List<Pair<McpServerSetting, String?>>): McpRunSnapshot {
            val projected = mutableListOf<McpRunTool>()
            var truncated = false
            entries.forEach { (server, bearerToken) ->
                server.activeTools.forEach { tool ->
                    if (projected.size >= MAX_SNAPSHOT_TOOLS) {
                        truncated = true
                        return@forEach
                    }
                    projected += McpRunTool(
                        modelName = modelToolName(server.id, tool.name),
                        server = server,
                        definition = tool,
                        bearerToken = bearerToken,
                    )
                }
            }
            return McpRunSnapshot(projected, truncated = truncated)
        }

        internal fun parseSchemaObject(rawSchema: String): JSONObject =
            runCatching { JSONObject(rawSchema) }.getOrElse { JSONObject().put("type", "object") }

        private fun modelToolName(serverId: String, toolName: String): String {
            val serverPart = serverId.filter(Char::isLetterOrDigit).take(8).ifBlank { "server" }
            val normalized = toolName
                .replace(Regex("[^A-Za-z0-9_-]"), "_")
                .trim('_')
                .take(30)
                .ifBlank { "tool" }
            val digest = MessageDigest.getInstance("SHA-256")
                .digest("$serverId\u0000$toolName".toByteArray())
                .take(4)
                .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
            return "mcp_${serverPart}_${normalized}_$digest"
        }
    }
}

internal class McpToolExecutor(
    private val snapshot: McpRunSnapshot,
    context: Context? = null,
) : AgentModelClient.ToolExecutor, AutoCloseable {
    private val appContext: Context? = context?.applicationContext
    private val lifecycleLock = Any()
    private val clients = mutableMapOf<String, McpClientHandle>()
    private val consecutiveFailures = mutableMapOf<String, Int>()
    private val stoppedServers = mutableSetOf<String>()
    private var closed = false

    override fun execute(toolCall: AgentModelClient.ToolCall): AgentModelClient.ToolResult {
        if (snapshot.usesCatalogMode) {
            when (toolCall.name) {
                McpCatalogTools.SEARCH_TOOL -> return executeCatalogSearch(toolCall.argumentsJson)
                McpCatalogTools.CALL_TOOL -> return executeCatalogCall(toolCall.argumentsJson)
            }
        }
        val tool = snapshot.resolve(toolCall.name) ?: return failure(
            code = "UNKNOWN_MCP_TOOL",
            message = "MCP 工具未在本次运行中启用",
        )
        val pluginBinding = tool.pluginBinding
        if (pluginBinding != null && !isPluginBindingActive(pluginBinding)) {
            return failure("PLUGIN_DISABLED", "MCP 工具所属插件已停用")
        }
        val arguments = runCatching { JSONObject(toolCall.argumentsJson.ifBlank { "{}" }) }
            .getOrElse { return failure("INVALID_ARGUMENT", "MCP 工具参数不是 JSON object") }
        return invokeTool(tool, arguments)
    }

    fun contains(toolName: String): Boolean =
        snapshot.resolve(toolName) != null ||
            (snapshot.usesCatalogMode && McpCatalogTools.isMetaTool(toolName))

    override fun close() {
        val closing = synchronized(lifecycleLock) {
            if (closed) return
            closed = true
            clients.values.toList().also { clients.clear() }
        }
        closing.forEach { runCatching { it.close() } }
    }

    private fun executeCatalogSearch(argumentsJson: String): AgentModelClient.ToolResult {
        if (synchronized(lifecycleLock) { closed }) {
            return failure("MCP_EXECUTOR_CLOSED", "MCP 工具执行器已关闭")
        }
        val args = runCatching { JSONObject(argumentsJson.ifBlank { "{}" }) }
            .getOrElse { return failure("INVALID_ARGUMENT", "搜索参数不是 JSON object") }
        return AgentModelClient.ToolResult(content = McpCatalogTools.search(snapshot, args).toString())
    }

    private fun executeCatalogCall(argumentsJson: String): AgentModelClient.ToolResult {
        val args = runCatching { JSONObject(argumentsJson.ifBlank { "{}" }) }
            .getOrElse { return failure("INVALID_ARGUMENT", "调用参数不是 JSON object") }
        val targetName = args.optString("tool").trim()
        if (targetName.isEmpty()) {
            return failure("INVALID_ARGUMENT", "缺少必填参数 tool，请先通过 ${McpCatalogTools.SEARCH_TOOL} 查询")
        }
        val serverFilter = args.optString("server").trim().takeIf(String::isNotEmpty)
        val toolArguments = when (val raw = args.opt("arguments")) {
            null, JSONObject.NULL -> JSONObject()
            is JSONObject -> raw
            else -> return failure("INVALID_ARGUMENT", "参数 arguments 必须是 JSON object")
        }
        return when (val resolution = McpCatalogTools.resolveTarget(snapshot, targetName, serverFilter)) {
            is McpCatalogTools.Resolution.Matched -> invokeTool(resolution.tool, toolArguments)
            is McpCatalogTools.Resolution.Ambiguous -> AgentModelClient.ToolResult(
                content = McpCatalogTools.ambiguousPayload(resolution.candidates).toString(),
            )
            McpCatalogTools.Resolution.NotFound -> failure(
                code = "UNKNOWN_MCP_TOOL",
                message = "未找到已启用的 MCP 工具，请先调用 ${McpCatalogTools.SEARCH_TOOL} 确认名称",
            )
        }
    }

    private fun invokeTool(tool: McpRunTool, arguments: JSONObject): AgentModelClient.ToolResult {
        if (tool.server.authorizationType == McpAuthorizationType.OAUTH && tool.bearerToken.isNullOrBlank()) {
            return failure(
                code = "MCP_OAUTH_REAUTH_REQUIRED",
                message = "MCP 服务器「${tool.server.name}」的 OAuth 授权已失效或未完成，请前往「设置 → MCP 服务器」重新授权",
            )
        }
        return runCatching {
            val client = synchronized(lifecycleLock) {
                if (closed) return failure("MCP_EXECUTOR_CLOSED", "MCP 工具执行器已关闭")
                clients[tool.server.id] ?: McpHttpClient(
                    server = tool.server,
                    bearerToken = tool.bearerToken,
                    onUnauthorizedRefresh = if (tool.server.authorizationType == McpAuthorizationType.OAUTH) {
                        { rejected -> McpOAuthManager.refreshOnUnauthorized(tool.server, rejected) }
                    } else {
                        null
                    },
                ).also { clients[tool.server.id] = it }
            }
            adaptResult(tool, client.callTool(tool.definition, arguments))
        }.getOrElse { failure ->
            when {
                failure is McpOAuthException && failure.requiresReauthorization -> failure(
                    code = "MCP_OAUTH_REAUTH_REQUIRED",
                    message = "MCP 服务器「${tool.server.name}」的 OAuth 授权已过期，请前往「设置 → MCP 服务器」重新授权",
                )
                failure is McpHttpStatusException && isOAuthAuthFailure(tool.server, failure) -> failure(
                    code = "MCP_OAUTH_REAUTH_REQUIRED",
                    message = "MCP 服务器「${tool.server.name}」需要重新完成 OAuth 授权，请前往「设置 → MCP 服务器」重新授权",
                )
                else -> failure("MCP_CALL_FAILED", "MCP 工具调用失败")
            }
        }
        return adaptResult(tool, raw)
    }

    private fun isOAuthAuthFailure(server: McpServerSetting, failure: McpHttpStatusException): Boolean {
        if (server.authorizationType != McpAuthorizationType.OAUTH) return false
        if (failure.code == 401) return true
        if (failure.code == 403) {
            val challenge = failure.wwwAuthenticate?.let { McpOAuthClient.parseBearerChallenge(it.lines()) }
            return challenge?.error == "insufficient_scope"
        }
        return false
    }

    /**
     * 一次连接或调用失败：作废这台服务器在本轮的连接，并记一次连续失败。
     *
     * 作废是恢复的前提——stdio 的下一次调用会换一个干净进程，HTTP 会重新握手；
     * 抱着坏连接重试只会每次再等满一次超时。连续失败到上限后本轮不再碰这台服务器，
     * 其它服务器与后续轮次都不受影响。
     */
    private fun recordFailure(tool: McpRunTool, cause: Exception): AgentModelClient.ToolResult {
        val (attempts, closing) = synchronized(lifecycleLock) {
            val client = clients.remove(tool.server.id)
            val count = (consecutiveFailures[tool.server.id] ?: 0) + 1
            consecutiveFailures[tool.server.id] = count
            if (count >= MAX_CONSECUTIVE_FAILURES) stoppedServers += tool.server.id
            count to client
        }
        closing?.let { runCatching { it.close() } }
        AndroidAgentLogger.warn(
            "MCP tool call failed: server=${tool.server.id}, tool=${tool.definition.name}, " +
                "attempts=$attempts, reason=${cause.safeLogType()}"
        )
        return if (attempts >= MAX_CONSECUTIVE_FAILURES) {
            stoppedFailure(tool, attempts)
        } else {
            // 只说「调用失败」时，模型分不清是所选运行环境里没有这条命令、命令写错还是服务器自己报错。
            failure(
                code = "MCP_CALL_FAILED",
                message = "MCP 工具调用失败（本轮这台服务器第 $attempts 次）",
                detail = cause.message,
            )
        }
    }

    private fun stoppedFailure(tool: McpRunTool, attempts: Int = MAX_CONSECUTIVE_FAILURES) =
        failure(
            code = "MCP_SERVER_UNAVAILABLE",
            message = "MCP 服务器「${tool.server.name}」在本轮已连续失败 $attempts 次，已停止重试。" +
                "请把这一点告诉用户，或在没有这台服务器的情况下继续；不要重复调用它的工具。",
        )

    private fun adaptResult(tool: McpRunTool, result: JSONObject): AgentModelClient.ToolResult {
        val resultType = result.optString("resultType")
        if (resultType == "input_required") {
            return failure(
                code = "MCP_INPUT_REQUIRED_UNSUPPORTED",
                message = "当前版本暂不支持 MCP 工具在执行中请求补充输入",
            )
        }
        if (tool.server.lastProtocolVersion == McpProtocolMode.LATEST && resultType != "complete") {
            return failure(
                code = "MCP_RESULT_TYPE_UNSUPPORTED",
                message = "MCP 工具返回了不支持的结果类型",
            )
        }
        val content = result.optJSONArray("content") ?: JSONArray()
        val textItems = JSONArray()
        val rawImages = mutableListOf<RawToolImage>()
        var textBytes = 0
        var imageBytes = 0
        var truncated = false
        var omittedItems = 0

        fun collectEncodedImage(mimeType: String, base64Data: String) {
            if (!mimeType.startsWith("image/", ignoreCase = true) || base64Data.isBlank()) {
                omittedItems += 1
                return
            }
            if (rawImages.size >= MAX_IMAGES_PER_CALL) {
                omittedItems += 1
                return
            }
            val decoded = runCatching { Base64.decode(base64Data, Base64.DEFAULT) }.getOrNull()
            if (
                decoded == null ||
                decoded.isEmpty() ||
                decoded.size > MAX_SINGLE_IMAGE_BYTES ||
                imageBytes + decoded.size > MAX_IMAGE_BYTES ||
                !decoded.hasSupportedImageMagic()
            ) {
                omittedItems += 1
                return
            }
            rawImages += RawToolImage(
                bytes = decoded,
                mimeHint = mimeType,
            )
            imageBytes += decoded.size
        }

        for (index in 0 until content.length()) {
            val item = content.optJSONObject(index) ?: continue
            when (item.optString("type")) {
                "text" -> {
                    val text = item.optText("text")
                    val remaining = MAX_TEXT_BYTES - textBytes
                    if (remaining > 0) {
                        val bounded = text.takeUtf8Bytes(remaining)
                        textItems.put(bounded)
                        textBytes += bounded.toByteArray().size
                        if (bounded.length < text.length) truncated = true
                    } else if (text.isNotEmpty()) {
                        truncated = true
                    }
                }
                "image" -> {
                    collectEncodedImage(
                        mimeType = item.optString("mimeType"),
                        base64Data = item.optString("data"),
                    )
                }
                "resource" -> {
                    val resource = item.optJSONObject("resource")
                    val resourceText = resource?.optString("text").orEmpty()
                    val resourceBlob = resource?.optString("blob").orEmpty()
                    val resourceMime = resource?.optString("mimeType").orEmpty()
                    val remaining = MAX_TEXT_BYTES - textBytes
                    when {
                        resourceText.isNotBlank() && remaining > 0 -> {
                            val bounded = resourceText.takeUtf8Bytes(remaining)
                            textItems.put(bounded)
                            textBytes += bounded.toByteArray().size
                            if (bounded.length < resourceText.length) truncated = true
                        }
                        resourceBlob.isNotBlank() && resourceMime.startsWith("image/", ignoreCase = true) -> {
                            collectEncodedImage(
                                mimeType = resourceMime,
                                base64Data = resourceBlob,
                            )
                        }
                        resource?.has("blob") == true || resourceText.isNotBlank() -> {
                            omittedItems += 1
                        }
                    }
                }
                "resource_link" -> {
                    val uri = item.optString("uri")
                    if (uri.isNotBlank()) {
                        val label = item.optText("name").ifBlank { item.optText("title") }
                        val rendered = if (label.isBlank()) uri else "$label: $uri"
                        val remaining = MAX_TEXT_BYTES - textBytes
                        if (remaining > 0) {
                            val bounded = rendered.takeUtf8Bytes(remaining)
                            textItems.put(bounded)
                            textBytes += bounded.toByteArray().size
                            if (bounded.length < rendered.length) truncated = true
                        } else {
                            truncated = true
                        }
                    } else {
                        omittedItems += 1
                    }
                }
                "audio" -> omittedItems += 1
                else -> omittedItems += 1
            }
        }

        val savedItems = if (appContext != null && rawImages.isNotEmpty()) {
            ToolImageStore.saveBatch(appContext, rawImages).also { persisted ->
                if (persisted.size < rawImages.size) {
                    omittedItems += rawImages.size - persisted.size
                }
            }
        } else {
            emptyList()
        }
        val modelImages = buildModelImages(
            rawImages = if (appContext != null) emptyList() else rawImages,
            savedItems = savedItems,
        )
        val displayPayload = if (savedItems.isNotEmpty()) {
            ToolImageActivityPayload(
                sourceKind = ToolImageActivityPayload.SOURCE_MCP,
                serverName = tool.server.name,
                toolName = tool.definition.name,
                toolTitle = tool.definition.title,
                images = savedItems,
            )
        } else {
            null
        }

        val payload = JSONObject()
            .put("ok", !result.optBoolean("isError", false))
            .put("server", tool.server.name)
            .put("tool", tool.definition.name)
            .put("content", textItems)
        if (displayPayload != null) {
            payload.put(
                "display_note",
                "工具返回的图片已直接以图片卡片渲染在用户聊天界面中，无需输出 Markdown 图片链接或本地路径。",
            )
        }
        result.opt("structuredContent")?.takeUnless { it == JSONObject.NULL }?.let { structured ->
            val encoded = structured.toString()
            if (encoded.toByteArray().size <= MAX_STRUCTURED_BYTES) {
                payload.put("structured_content", structured)
            } else {
                truncated = true
            }
        }
        if (truncated) payload.put("truncated", true)
        if (omittedItems > 0) payload.put("omitted_items", omittedItems)
        if (result.optBoolean("isError", false)) payload.put("code", "MCP_TOOL_ERROR")
        return AgentModelClient.ToolResult(
            content = payload.toString(),
            images = modelImages,
            command = displayPayload?.encode(),
        )
    }

    private fun buildModelImages(
        rawImages: List<RawToolImage>,
        savedItems: List<ToolImageActivityPayload.ToolImageItem>,
    ): List<AgentModelClient.ModelImage> {
        if (savedItems.isNotEmpty()) {
            return savedItems.mapNotNull { item ->
                val file = File(item.filePath)
                if (item.bytes > MODEL_PASSTHROUGH_IMAGE_BYTES) {
                    AgentImageCodec.fromToolFile(file, source = "mcp")
                } else {
                    runCatching {
                        AgentImageCodec.fromBytes(
                            bytes = file.readBytes(),
                            source = "mcp",
                            mimeHint = item.mimeType,
                        )
                    }.getOrNull()
                }
            }
        }
        return rawImages.map { raw ->
            val mime = ToolImageStore.sniffMimeType(raw.bytes) ?: raw.mimeHint
            AgentModelClient.ModelImage(
                reference = "data:$mime;base64,${Base64.encodeToString(raw.bytes, Base64.NO_WRAP)}",
                mimeType = mime,
                bytes = raw.bytes.size,
                source = "mcp",
            )
        }
    }

    private fun failure(code: String, message: String): AgentModelClient.ToolResult =
        AgentModelClient.ToolResult(
            content = JSONObject()
                .put("ok", false)
                .put("code", code)
                .put("message", message)
                .apply {
                    detail?.trim()?.takeIf { it.isNotEmpty() }?.let { put("detail", it.take(200)) }
                }
                .toString(),
            sensitive = true,
        )

    private companion object {
        const val MAX_TEXT_BYTES = 64 * 1024
        const val MAX_STRUCTURED_BYTES = 64 * 1024
        const val MAX_SINGLE_IMAGE_BYTES = ToolImageStore.MAX_SINGLE_IMAGE_BYTES
        const val MAX_IMAGE_BYTES = 8 * 1024 * 1024
        const val MAX_IMAGES_PER_CALL = 8
        const val MODEL_PASSTHROUGH_IMAGE_BYTES = 1_536 * 1024L
    }
}

internal fun String.takeUtf8Bytes(maxBytes: Int): String {
    if (toByteArray().size <= maxBytes) return this
    var low = 0
    var high = length
    while (low < high) {
        val middle = (low + high + 1) / 2
        if (substring(0, middle).toByteArray().size <= maxBytes) low = middle else high = middle - 1
    }
    return substring(0, low)
}

internal class RoutingToolExecutor(
    private val local: AgentModelClient.ToolExecutor,
    private val mcp: McpToolExecutor,
    private val snapshot: McpRunSnapshot,
) : AgentModelClient.ToolExecutor, AutoCloseable {
    override fun execute(toolCall: AgentModelClient.ToolCall): AgentModelClient.ToolResult =
        when (toolCall.name) {
            McpRunSnapshot.DIRECTORY_LIST_TOOL -> snapshot.directoryResult(toolCall.argumentsJson)
            McpRunSnapshot.DIRECTORY_CALL_TOOL -> callThroughDirectory(toolCall)
            else -> if (snapshot.resolveSnapshotEntry(toolCall.name) != null) {
                mcp.execute(toolCall)
            } else {
                local.execute(toolCall)
            }
        }

    /** mcp_call 只是大目录的入口：找到内层工具后仍走 McpToolExecutor，连接复用与失败计数不变。 */
    private fun callThroughDirectory(toolCall: AgentModelClient.ToolCall): AgentModelClient.ToolResult {
        val arguments = runCatching { JSONObject(toolCall.argumentsJson.ifBlank { "{}" }) }.getOrNull()
            ?: return directoryFailure("INVALID_ARGUMENT", "mcp_call 的参数不是 JSON object")
        val innerName = arguments.optString("name").trim()
        if (innerName.isEmpty()) {
            return directoryFailure(
                "INVALID_ARGUMENT",
                "mcp_call 需要 name；先用 mcp_tools 查工具名与参数",
            )
        }
        val target = snapshot.resolveLoose(innerName)
        if (target == null) {
            val candidates = snapshot.looseCandidates(innerName)
            if (candidates.size > 1) {
                return directoryFailure(
                    "AMBIGUOUS_MCP_TOOL",
                    "「$innerName」匹配到 ${candidates.size} 个 MCP 工具，请改用完整名称之一：" +
                        candidates.take(8).joinToString("、") { it.modelName } + "。",
                )
            }
            val hint = snapshot.unavailableToolHint(innerName)
                ?: "本轮目录里没有名为 $innerName 的 MCP 工具。"
            return directoryFailure(
                "UNKNOWN_MCP_TOOL",
                "$hint 用 mcp_tools 可以列出本轮全部可用名称。",
            )
        }
        val innerArguments = when (val raw = arguments.opt("arguments")) {
            null, JSONObject.NULL -> "{}"
            is JSONObject -> raw.toString()
            is String -> raw.trim().ifEmpty { "{}" }
            else -> return directoryFailure("INVALID_ARGUMENT", "mcp_call 的 arguments 必须是 JSON 对象")
        }
        if (runCatching { JSONObject(innerArguments) }.isFailure) {
            return directoryFailure("INVALID_ARGUMENT", "mcp_call 的 arguments 不是合法 JSON")
        }
        return mcp.execute(toolCall.copy(name = target.modelName, argumentsJson = innerArguments))
    }

    private fun directoryFailure(code: String, message: String): AgentModelClient.ToolResult =
        AgentModelClient.ToolResult(
            content = JSONObject()
                .put("ok", false)
                .put("code", code)
                .put("message", message)
                .toString(),
        )

    override fun close() {
        runCatching { mcp.close() }
        (local as? AutoCloseable)?.let { runCatching { it.close() } }
    }
}
