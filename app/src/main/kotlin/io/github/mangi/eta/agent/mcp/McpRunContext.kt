package io.github.mangi.eta.agent.mcp

import android.os.SystemClock
import android.util.Base64
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.safeLogType
import io.github.mangi.eta.data.model.McpAuthorizationType
import io.github.mangi.eta.data.model.McpProtocolMode
import io.github.mangi.eta.data.model.McpServerSetting
import io.github.mangi.eta.plugin.EtaKernel
import io.github.mangi.eta.data.model.McpToolDefinition
import io.github.mangi.eta.data.repository.McpServerRepository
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

/** 一次 run 使用冻结的 MCP 工具目录，设置变更从下一次 run 生效。 */
internal class McpRunSnapshot(
    val tools: List<McpRunTool>,
    /** 与 [tools] 同一批服务器：只含本轮真的有工具可用的服务器，避免把无关说明塞进提示。 */
    val usageNotes: List<McpServerUsageNote> = emptyList(),
    /** 已启用但本轮一条工具都没拿到的服务器，用于解释"为什么目录里没有它"。 */
    val idleServers: List<String> = emptyList(),
) {
    private val byModelName = tools.associateBy(McpRunTool::modelName)

    private fun isToolAvailable(tool: McpRunTool): Boolean =
        tool.pluginBinding == null || EtaKernel.isPluginMcpBindingActive(tool.pluginBinding)

    /**
     * 单服工具数超过 [DIRECT_SCHEMA_LIMIT]，或多台服务器合计超过 [MAX_INLINE_TOOLS]，
     * 就不逐条下发 schema：Gitee 这类服务器一个就上百条，全塞进请求会把每轮输入推到十万 token 量级。
     * 改由 mcp_tools 查目录、mcp_call 按名调用，所有工具仍然可调，只是大目录不再占满上下文。
     */
    private val directoryServerIds: Set<String>
        get() = computeDirectoryServerIds(tools.filter(::isToolAvailable))

    fun resolve(modelName: String): McpRunTool? = byModelName[modelName]?.takeIf(::isToolAvailable)

    fun resolveSnapshotEntry(modelName: String): McpRunTool? = byModelName[modelName]

    /**
     * 模型经常直接写服务器里的工具原名（list_user_repos），或者大小写与目录不一致。
     * 完整目录名还带着服务器前缀和摘要，按字面找不到就会白费一轮；这里允许按原名/标题回找。
     */
    internal fun resolveLoose(rawName: String): McpRunTool? = looseCandidates(rawName).singleOrNull()

    internal fun looseCandidates(rawName: String): List<McpRunTool> {
        val name = rawName.trim()
        if (name.isEmpty()) return emptyList()
        byModelName[name]?.takeIf(::isToolAvailable)?.let { return listOf(it) }
        val byModel = tools.filter { isToolAvailable(it) && it.modelName.equals(name, ignoreCase = true) }
        if (byModel.isNotEmpty()) return byModel
        return tools.filter {
            isToolAvailable(it) && (it.definition.name.equals(name, ignoreCase = true) ||
                it.definition.title.equals(name, ignoreCase = true))
        }
    }

    /**
     * 精确匹配失败后的近似候选：模型常把原名写错一两个词（`github_search_repositories`
     * 与 `search_repositories`），按词命中数量给出真实工具，避免它继续凭记忆猜。
     */
    internal fun fuzzyNameCandidates(rawName: String): List<McpRunTool> {
        val name = rawName.trim()
        if (name.isEmpty()) return emptyList()
        val tokens = name.lowercase()
            .removePrefix("mcp_")
            .split('_', '-', ' ')
            .filter { it.length >= 3 }
            .toSet()
        if (tokens.isEmpty()) return emptyList()
        return tools.filter(::isToolAvailable).mapNotNull { tool ->
            val haystack = buildString {
                append(tool.definition.name).append(' ')
                append(tool.modelName).append(' ')
                append(tool.definition.title)
            }.lowercase()
            val hits = tokens.count(haystack::contains)
            if (hits >= 2 || tool.definition.name.equals(name, ignoreCase = true)) {
                tool to hits
            } else {
                null
            }
        }.sortedByDescending { it.second }
            .take(MAX_FUZZY_CANDIDATES)
            .map { it.first }
    }

    /** 审批门与实际执行共用：mcp_call 要按内层工具名判定读写，否则写工具会绕开审批。 */
    fun resolveRequested(callName: String, argumentsJson: String): McpRunTool? {
        resolve(callName)?.let { return it }
        if (callName != DIRECTORY_CALL_TOOL) return null
        val inner = runCatching {
            JSONObject(argumentsJson.ifBlank { "{}" }).optString("name")
        }.getOrNull().orEmpty()
        return resolveLoose(inner)
    }

    /**
     * 模型点了一个不在本轮目录里的 MCP 工具名时，给出它真正能用的选择。
     * 只说"目录里没有"会让模型继续猜名字；这里把同服务器的真实工具名和空闲服务器一起说清楚。
     */
    fun unavailableToolHint(requested: String): String? {
        val name = requested.trim()
        if (name.isEmpty()) return null
        if (name == DIRECTORY_LIST_TOOL) {
            // 这里说的是"查目录的入口"本身：它永远可用，只是不接受自己当工具名。
            return "「$DIRECTORY_LIST_TOOL」就是查目录的工具，不能再把 $DIRECTORY_LIST_TOOL 填进 name。" +
                "不带 name 调用可列出本轮 MCP 工具（结果多时用 offset/limit 翻页），" +
                "要查参数就填具体工具名。"
        }
        if (name == DIRECTORY_CALL_TOOL) {
            return "「$DIRECTORY_CALL_TOOL」是调用入口，不是 MCP 工具；" +
                "请把要调用的工具名填进 $DIRECTORY_CALL_TOOL 的 name，参数填 arguments。"
        }
        if (looseCandidates(name).isEmpty()) {
            val fuzzy = fuzzyNameCandidates(name)
            if (fuzzy.isNotEmpty()) {
                val listed = fuzzy.joinToString("、") { tool ->
                    "${tool.modelName}（原名 ${tool.definition.name}，服务器「${tool.server.name}」）"
                }
                return if (fuzzy.any { it.server.id in directoryServerIds }) {
                    "「$name」不在本轮目录；最接近的是：$listed。" +
                        "先用 mcp_tools 查参数，再用 mcp_call 调用完整名称；不要继续凭记忆猜。"
                } else {
                    "「$name」不在本轮目录；最接近的是：$listed。" +
                        "请用完整名称重新调用；参数可先用 mcp_tools 查。"
                }
            }
        }
        // 不带 mcp_ 前缀时，模型多半写的是服务器里的工具原名：先按原名/标题回找，
        // 找到就把完整目录名告诉它，避免它继续猜摘要。
        if (!name.startsWith("mcp_")) {
            val candidates = looseCandidates(name)
            if (candidates.isEmpty()) return null
            if (candidates.size == 1) {
                val tool = candidates.single()
                return if (tool.server.id in directoryServerIds) {
                    "「$name」在本轮是大目录里的工具（完整名称 ${tool.modelName}，服务器「${tool.server.name}」）。" +
                        "先用 mcp_tools 查参数，再用 mcp_call 调用；不要直接调用完整名称。"
                } else {
                    "「$name」在本轮的完整名称是 ${tool.modelName}（服务器「${tool.server.name}」，" +
                        "工具原名 ${tool.definition.name}）。请用完整名称重新调用；参数可先用 mcp_tools 查。"
                }
            }
            return "「$name」匹配到 ${candidates.size} 个 MCP 工具：" +
                candidates.take(MAX_LISTED_TOOLS).joinToString("、") { it.modelName } +
                (if (candidates.size > MAX_LISTED_TOOLS) " 等" else "") +
                "。大目录里的工具请用 mcp_tools 查参数后 mcp_call 调用。"
        }
        val serverPart = name.removePrefix("mcp_").substringBefore('_')
        val sameServer = tools.filter { isToolAvailable(it) && it.modelName.startsWith("mcp_${serverPart}_") }
        val matchedServers = sameServer.map { it.server }.distinctBy { it.id }
        if (matchedServers.size > 1) {
            // 模型名里的服务器段只有 8 位，极少数 id 会在这一段撞车；不要把两家工具混在一起点名。
            return "「$name」的前缀同时对应多台服务器（${matchedServers.joinToString("、") { it.name }}）；" +
                "请用 mcp_tools（可带 server/query）确认完整名称，再用 mcp_call 调用。"
        }
        if (sameServer.isNotEmpty()) {
            if (sameServer.first().server.id in directoryServerIds) {
                return "服务器「${sameServer.first().server.name}」本轮共 ${sameServer.size} 个工具，" +
                    "目录太大没有逐条下发。先用 mcp_tools（可带 server/query）查名称与参数，" +
                    "再用 mcp_call 调用；不要直接猜工具名。"
            }
            val listed = sameServer.take(MAX_LISTED_TOOLS).joinToString("、") { tool ->
                val label = McpToolLabels.titleOf(tool.modelName) ?: tool.definition.name
                "$label（${tool.modelName}）"
            }
            val more = if (sameServer.size > MAX_LISTED_TOOLS) " 等 ${sameServer.size} 个" else ""
            return "服务器「${sameServer.first().server.name}」本轮提供的工具：$listed$more。" +
                "请按完整名称从本轮目录里重新调用。"
        }
        val parts = buildList {
            if (idleServers.isNotEmpty()) {
                add("已启用但没有可用工具：${idleServers.joinToString("、")}")
            }
            val availableTools = tools.filter(::isToolAvailable)
            val busy = availableTools.map { it.server.name }.distinct()
            if (busy.isNotEmpty()) {
                val directoryOnly = availableTools.filter { it.server.id in directoryServerIds }
                    .map { it.server.name }.distinct()
                val inline = busy - directoryOnly.toSet()
                if (inline.isNotEmpty()) add("可直接调用：${inline.joinToString("、")}")
                if (directoryOnly.isNotEmpty()) {
                    add("需经 mcp_tools/mcp_call（大目录）：${directoryOnly.joinToString("、")}")
                }
            }
        }
        return if (parts.isEmpty()) {
            "本轮没有启用任何 MCP 工具。"
        } else {
            "本轮 MCP 状态：${parts.joinToString("；")}。请从本轮工具目录里选择工具，不要凭记忆重试名称。"
        }
    }

    fun appendModelTools(destination: JSONArray) {
        tools.filter { isToolAvailable(it) && it.server.id !in directoryServerIds }.forEach { tool ->
            val description = buildString {
                append("MCP 服务器「").append(tool.server.name).append("」提供的工具")
                tool.definition.description.trim().takeIf { it.isNotBlank() }?.let {
                    append("。 ").append(it)
                }
            }
            destination.put(
                JSONObject()
                    .put("type", "function")
                    .put(
                        "function",
                        JSONObject()
                            .put("name", tool.modelName)
                            .put("description", description)
                            // DB 里的 schema 可能是旧数据或被手改过；一条坏 schema 不该让整轮在建目录时抛错。
                            .put(
                                "parameters",
                                runCatching { JSONObject(tool.definition.inputSchemaJson) }
                                    .getOrElse { JSONObject() },
                            ),
                    ),
            )
        }
        if (directoryServerIds.isNotEmpty() || idleServers.isNotEmpty()) {
            destination.put(directoryListSchema(directoryIndexNote()))
            destination.put(directoryCallSchema())
        }
    }

    /**
     * 大目录服务器的名称索引：模型在第一次调用前就该知道真实工具名，
     * 而不是先猜一个（如 github_search_repositories）再吃一轮失败。
     */
    private fun directoryIndexNote(): String {
        val groups = tools.filter { isToolAvailable(it) && it.server.id in directoryServerIds }.groupBy { it.server.name }
        // 本轮还没同步完的服务器也要让模型知道存在：否则它会以为这些能力不存在。
        val pending = if (idleServers.isEmpty()) {
            ""
        } else {
            "已启用但本轮尚未同步完成：${idleServers.joinToString("、")}（后台同步中，" +
                "稍后用 mcp_tools 查询即可看到它们的工具）"
        }
        if (groups.isEmpty()) return pending
        val body = groups.entries.joinToString("；") { (serverName, serverTools) ->
            val sample = serverTools.take(MAX_DIRECTORY_SAMPLE_NAMES)
                .joinToString("、") { it.definition.name }
            "服务器「$serverName」共 ${serverTools.size} 个工具，示例名称：$sample" +
                if (serverTools.size > MAX_DIRECTORY_SAMPLE_NAMES) " 等" else ""
        }
        val suffix = if (pending.isEmpty()) "" else "；$pending"
        return "本轮大目录服务器：$body$suffix。完整名称与参数用 query/server 查询。"
    }

    /**
     * mcp_tools 的回答：不带 name 时给目录（名称 + 标题 + 一句话说明），带 name 时给完整参数 schema。
     * 大目录靠 query/server 过滤，避免一次把上千条倒进上下文。
     */
    fun directoryResult(argumentsJson: String): AgentModelClient.ToolResult {
        val arguments = runCatching { JSONObject(argumentsJson.ifBlank { "{}" }) }.getOrNull()
            ?: return directoryFailure("INVALID_ARGUMENT", "mcp_tools 的参数不是 JSON object")
        val requestedName = arguments.optText("name").trim()
        if (requestedName.isNotEmpty()) {
            val candidates = looseCandidates(requestedName)
            if (candidates.isEmpty()) {
                return directoryFailure(
                    "UNKNOWN_MCP_TOOL",
                    unavailableToolHint(requestedName) ?: "本轮目录里没有名为 $requestedName 的 MCP 工具",
                )
            }
            if (candidates.size > 1) {
                return directoryFailure(
                    "AMBIGUOUS_MCP_TOOL",
                    "「$requestedName」匹配到 ${candidates.size} 个 MCP 工具，请改用完整名称之一：" +
                        candidates.take(MAX_LISTED_TOOLS).joinToString("、") { it.modelName } + "。",
                )
            }
            return AgentModelClient.ToolResult(content = toolDetail(candidates.single()).toString())
        }
        val batchNames = arguments.optJSONArray("names")
        if (batchNames != null && batchNames.length() > 0) {
            return directoryBatchResult(batchNames)
        }
        val serverFilter = arguments.optText("server").trim()
        // 多词查询按"每个词都要出现"匹配：模型习惯写「gitee whoami」，整串 contains 只会返回 0 条，
        // 它就得再猜几轮；拆词后同一句话直接命中。
        val terms = arguments.optText("query").trim().lowercase()
            .split(WHITESPACE).filter { it.isNotEmpty() }
        val matched = tools.filter { tool ->
            if (!isToolAvailable(tool)) return@filter false
            if (serverFilter.isNotEmpty() && !tool.server.name.equals(serverFilter, ignoreCase = true)) {
                return@filter false
            }
            if (terms.isEmpty()) return@filter true
            val haystack = buildString {
                append(tool.server.name).append('\n')
                append(tool.modelName).append('\n')
                append(tool.definition.name).append('\n')
                append(tool.definition.title).append('\n')
                append(tool.definition.description)
            }.lowercase()
            terms.all(haystack::contains)
        }
        if (matched.isEmpty()) {
            return AgentModelClient.ToolResult(
                content = JSONObject()
                    .put("ok", true)
                    .put("total", 0)
                    .put(
                        "message",
                        buildString {
                            append("没有匹配的工具。")
                            if (tools.isNotEmpty()) {
                                append("可用服务器：")
                                append(
                                    tools.groupBy { it.server.name }
                                        .map { (name, list) -> "$name(${list.size})" }
                                        .joinToString("、"),
                                )
                                append("；可传 server 或换个关键词再查。")
                            }
                        },
                    )
                    .put("how_to_call", DIRECTORY_HOW_TO_CALL)
                    .toString(),
            )
        }
        // 与官方一致：默认一次返回全部匹配项，不强制分页；只有模型显式传 limit 才截取一页。
        val offset = arguments.optInt("offset", 0).coerceAtLeast(0)
        val requestedLimit = arguments.optInt("limit", 0)
        val remaining = matched.drop(offset)
        val page = if (requestedLimit > 0) remaining.take(requestedLimit) else remaining
        if (page.isEmpty()) {
            return AgentModelClient.ToolResult(
                content = JSONObject()
                    .put("ok", true)
                    .put("total", matched.size)
                    .put("offset", offset)
                    .put("returned", 0)
                    .put("has_more", false)
                    .put(
                        "message",
                        "offset 已超出范围（total=${matched.size}）；从 offset=0 开始，" +
                            "或用 query/server 缩小范围",
                    )
                    .toString(),
            )
        }
        val nextOffset = offset + page.size
        val hasMore = nextOffset < matched.size
        val servers = JSONArray()
        page.groupBy { it.server.name }.forEach { (serverName, serverTools) ->
            servers.put(
                JSONObject()
                    .put("server", serverName)
                    .put("total", matched.count { it.server.name == serverName })
                    .put(
                        "tools",
                        JSONArray().also { array ->
                            serverTools.forEach { tool ->
                                val entry = JSONObject()
                                    .put("name", tool.modelName)
                                    // 模型最常直接写服务器里的原名；把它一并给出，避免猜名白跑一轮。
                                    .put("tool", tool.definition.name)
                                    .put("title", tool.definition.title.ifBlank { tool.definition.name })
                                    .put("summary", firstLine(tool.definition.description))
                                // 过滤后只剩少量候选时连参数 schema 一起给：
                                // 模型下一轮就能直接 mcp_call，省掉再查一次 schema 的整轮预填。
                                if (terms.isNotEmpty() && page.size <= INLINE_SCHEMA_TOOLS) {
                                    runCatching { JSONObject(tool.definition.inputSchemaJson) }
                                        .onSuccess { entry.put("parameters", it) }
                                }
                                array.put(entry)
                            }
                        },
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

        private fun discoverPluginServer(
            binding: EtaKernel.PluginMcpServerBinding,
            openPluginClient: (McpServerSetting) -> McpClient,
        ): McpServerSetting {
            check(EtaKernel.isPluginMcpBindingActive(binding)) { "MCP plugin was revoked before discovery" }
            val client = openPluginClient(binding.setting)
            val lease = EtaKernel.registerPluginMcpClient(binding, client)
                ?: error("MCP plugin was revoked before discovery registration")
            try {
                val discovery = client.discoverTools()
                check(EtaKernel.isPluginMcpBindingActive(binding)) { "MCP plugin was revoked during discovery" }
                val now = System.currentTimeMillis()
                val refreshed = binding.setting.copy(
                    tools = discovery.tools,
                    enabledToolNames = McpServerManager.enabledToolNamesAfterDiscovery(
                        previousEnabled = emptySet(),
                        firstDiscovery = true,
                        available = discovery.tools.mapTo(mutableSetOf()) { it.name },
                    ),
                    lastRefreshedAt = now,
                    lastProtocolVersion = discovery.protocolVersion,
                    serverInstructions = discovery.instructions,
                    toolsExpireAt = (discovery.cacheTtlMs ?: 24 * 60 * 60 * 1000L).let { ttl ->
                        if (ttl > Long.MAX_VALUE - now) Long.MAX_VALUE else now + ttl
                    },
                )
                check(EtaKernel.isPluginMcpBindingActive(binding)) { "MCP plugin was revoked before result publication" }
                return refreshed
            } finally {
                client.close()
                lease.close()
            }
        }

        suspend fun load(
            isCancelled: () -> Boolean = { false },
            /**
             * 是否在本轮开始前等目录同步完成。
             *
             * 生产路径传 false：运行开始只读本地缓存，服务器连接与同步全部丢到后台，
             * 冷启动或某台服务器慢都不会再拖住模型请求；下一轮自然会用上后台刷新的结果。
             */
            waitForRefresh: Boolean = true,
            discover: (
                McpServerSetting,
                String?,
                Map<String, String>,
                Map<String, String>,
            ) -> McpServerSetting = { server, bearerToken, environment, customHeaders ->
                McpServerManager.discover(server, bearerToken, environment, customHeaders)
            },
            openPluginClient: (McpServerSetting) -> McpClient = { server ->
                McpClientFactory.open(
                    server = server,
                    bearerToken = null,
                    environment = emptyMap(),
                    customHeaders = emptyMap(),
                    tokenRefresher = null,
                    urlKeyValue = null,
                    followRedirects = false,
                )
            },
        ): McpRunSnapshot {
            // 目录不按条数截断：砍掉后半截等于让模型"知道服务器存在却调不到工具"。
            // 大目录由 appendModelTools 改走 mcp_tools/mcp_call，工具本身仍然一条不少。
            // 用户按下停止后不要再逐台同步目录，否则停止要等各服务器各自超时才生效。
            if (isCancelled()) return EMPTY
            val projected = mutableListOf<McpRunTool>()
            val usageNotes = LinkedHashMap<String, McpServerUsageNote>()
            val instructionSources = LinkedHashMap<String, Pair<String, String?>>()
            val idleServers = mutableListOf<String>()
            val now = System.currentTimeMillis()
            val userServers = McpServerRepository.enabledServers().map { ConfiguredMcpServer(it) }
            val userIds = userServers.mapTo(mutableSetOf()) { it.setting.id }
            val pluginServers = EtaKernel.pluginMcpServers()
                .filterNot { it.setting.id in userIds }
                .map { ConfiguredMcpServer(it.setting, it) }
            val contexts = (userServers + pluginServers).map { source ->
                val configured = source.setting
                val pluginBinding = source.pluginBinding
                val bearerToken = if (pluginBinding == null) McpServerRepository.connectToken(configured) else null
                val environment = if (pluginBinding == null && configured.isStdio) {
                    McpServerRepository.environment(configured.id)
                } else {
                    emptyMap()
                }
                val customHeaders = if (pluginBinding == null && !configured.isStdio) {
                    McpServerRepository.headers(configured.id)
                } else {
                    emptyMap()
                }
                val urlKeyValue = if (
                    pluginBinding == null && !configured.isStdio &&
                    configured.authorizationType == McpAuthorizationType.URL_KEY
                ) {
                    McpServerRepository.urlKey(configured.id)
                } else {
                    null
                }
                val needsRefresh = (configured.lastProtocolVersion == null ||
                    configured.toolsExpireAt == null ||
                    configured.toolsExpireAt <= now) &&
                    (pluginBinding != null || !recentlyFailedWithCache(configured, now))
                DiscoveryRequest(
                    configured = configured,
                    bearerToken = bearerToken,
                    environment = environment,
                    customHeaders = customHeaders,
                    urlKeyValue = urlKeyValue,
                    needsRefresh = needsRefresh,
                    pluginBinding = pluginBinding,
                )
            }
            // discover 是阻塞调用：服务器一多，串行会把各自的首包延迟直接相加。
            // 每台各占一个 IO 线程，结果仍按配置顺序回收。
            val resolved = if (!waitForRefresh) {
                // 运行开始不等任何服务器：本轮先用缓存目录，同步在后台完成，下一轮生效。
                // 例外：从未同步成功、手里一条缓存都没有的服务器限时等一次，
                // 否则第一轮必然拿到空目录，模型只能白等一轮"下一轮再看看"。
                val coldStart = contexts.filter {
                    it.needsRefresh && it.configured.tools.isEmpty() &&
                        (it.pluginBinding != null || !recentlyFailedWithoutCache(it.configured, now))
                }
                val coldStartIds = coldStart.mapTo(mutableSetOf()) { it.configured.id }
                val warm = contexts.filterNot { it.configured.id in coldStartIds }
                refreshInBackground(warm, discover)
                if (coldStart.isEmpty()) {
                    contexts.map { request ->
                        if (request.pluginBinding != null && !EtaKernel.isPluginMcpBindingActive(request.pluginBinding)) null
                        else request.configured
                    }
                } else {
                    val coldResults = coroutineScope {
                        coldStart.map { request ->
                            async(Dispatchers.IO) {
                                if (isCancelled()) return@async null
                                discoverWithLimit(
                                    request,
                                    COLD_START_DISCOVERY_TIMEOUT_MS,
                                    discover,
                                    openPluginClient,
                                )
                            }
                        }.awaitAll()
                    }
                    // 结果必须按 contexts 原顺序回填；冷启动失败的插件服务不可退回静态缓存。
                    val byId = coldStart.zip(coldResults).associate { (request, result) ->
                        request.configured.id to result?.let { refreshed ->
                            request.configured.copy(
                                tools = refreshed.tools,
                                enabledToolNames = refreshed.enabledToolNames,
                                lastRefreshedAt = refreshed.lastRefreshedAt,
                                lastProtocolVersion = refreshed.lastProtocolVersion,
                                toolsExpireAt = refreshed.toolsExpireAt,
                                serverInstructions = refreshed.serverInstructions,
                            )
                        }
                    }
                    contexts.map { request ->
                        if (request.pluginBinding != null && !EtaKernel.isPluginMcpBindingActive(request.pluginBinding)) {
                            null
                        } else if (request.configured.id in coldStartIds) {
                            byId[request.configured.id]
                                ?: request.configured.takeIf { request.pluginBinding == null }
                        } else {
                            request.configured
                        }
                    }
                }
            } else coroutineScope {
                contexts.map { request ->
                    async(Dispatchers.IO) {
                        if (isCancelled()) return@async null
                        discoverWithLimit(request, DISCOVERY_TIMEOUT_MS, discover, openPluginClient)
                    }
                }.awaitAll()
            }
            if (isCancelled()) return EMPTY
            resolved.forEachIndexed { index, server ->
                val request = contexts[index]
                if (request.pluginBinding != null && !EtaKernel.isPluginMcpBindingActive(request.pluginBinding)) {
                    return@forEachIndexed
                }
                if (server == null) {
                    idleServers += request.configured.name
                    return@forEachIndexed
                }
                val activeTools = server.activeTools
                if (activeTools.isEmpty()) {
                    idleServers += server.name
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
            }
            // 目录提示要按最终的下发方式生成：逐条下发的不提 mcp_tools，走目录的必须提。
            val directoryIds = computeDirectoryServerIds(projected)
            instructionSources.forEach { (serverId, source) ->
                val (serverName, instructions) = source
                val toolCount = projected.count { it.server.id == serverId }
                val note = buildList {
                    if (serverId in directoryIds) {
                        add(
                            "这台服务器本轮有 $toolCount 个工具，目录太大没有逐条列出。" +
                                "先用 mcp_tools（可带 server=\"$serverName\"、query）查看名称与参数，再用 mcp_call 调用。",
                        )
                    }
                    instructions?.let(::add)
                }.joinToString("\n")
                if (note.isNotEmpty()) usageNotes[serverId] = McpServerUsageNote(serverName, note)
            }
            // 一次运行一行：服务器数 / 工具总数 / 走目录的服务器数，用来区分「连接慢」和「工具太多」。
            AndroidAgentLogger.info(
                "MCP snapshot: servers=${contexts.size}, tools=${projected.size}, " +
                    "directory=${computeDirectoryServerIds(projected).size}, " +
                    "idle=${idleServers.size}",
            )
            return McpRunSnapshot(projected, usageNotes.values.toList(), idleServers)
        }

        /**
         * 单台服务器同步，最多等 [timeoutMs]；超时/失败都退回已有缓存。
         * 失败装进 Result 再返回，避免子任务失败把整轮运行连带取消。
         */
        private suspend fun CoroutineScope.discoverWithLimit(
            request: DiscoveryRequest,
            timeoutMs: Long,
            discover: (McpServerSetting, String?, Map<String, String>, Map<String, String>) -> McpServerSetting,
            openPluginClient: (McpServerSetting) -> McpClient,
        ): McpServerSetting? {
            if (request.pluginBinding != null && !EtaKernel.isPluginMcpBindingActive(request.pluginBinding)) return null
            if (!request.needsRefresh) return request.configured
            val startedAt = SystemClock.elapsedRealtime()
            val worker = async {
                try {
                    val discovered = runInterruptible(Dispatchers.IO) {
                        val binding = request.pluginBinding
                        if (binding == null) {
                            discover(
                                request.configured,
                                request.bearerToken,
                                request.environment,
                                request.customHeaders,
                            )
                        } else {
                            discoverPluginServer(binding, openPluginClient)
                        }
                    }
                    if (request.pluginBinding == null) McpServerRepository.updateDiscovery(discovered)
                    else {
                        check(EtaKernel.isPluginMcpBindingActive(request.pluginBinding)) {
                            "MCP plugin was revoked during discovery"
                        }
                    }
                    Result.success(discovered)
                } catch (failure: CancellationException) {
                    throw failure
                } catch (failure: Exception) {
                    Result.failure(failure)
                }
            }
            try {
                val outcome = withTimeoutOrNull(timeoutMs) { worker.await() }
                if (request.pluginBinding != null && !EtaKernel.isPluginMcpBindingActive(request.pluginBinding)) {
                    return null
                }
                return when {
                    outcome == null -> {
                        worker.cancel()
                        AndroidAgentLogger.warn(
                            "MCP discover timeout: server=${request.configured.id}, " +
                                "name=${request.configured.name}, limit_ms=$timeoutMs",
                        )
                        if (request.pluginBinding == null) {
                            recordSyncFailureQuietly(request.configured.id, java.io.IOException("同步超时"))
                            request.configured.takeIf { it.tools.isNotEmpty() }
                        } else null
                    }
                    outcome.isSuccess -> outcome.getOrThrow()
                    else -> {
                        val failure = outcome.exceptionOrNull() ?: java.io.IOException("同步失败")
                        AndroidAgentLogger.warn(
                            "MCP discover failed: server=${request.configured.id}, " +
                                "type=${failure.safeLogType()}",
                        )
                        if (request.pluginBinding == null) {
                            recordSyncFailureQuietly(request.configured.id, failure)
                            // 用户服务器刷新失败时，保留其数据库缓存；插件服务器没有持久缓存。
                            request.configured.takeIf { it.tools.isNotEmpty() }
                        } else null
                    }
                }
            } finally {
                val elapsed = SystemClock.elapsedRealtime() - startedAt
                if (elapsed >= SLOW_DISCOVERY_LOG_MS) {
                    AndroidAgentLogger.info(
                        "MCP discover slow: server=${request.configured.id}, " +
                            "name=${request.configured.name}, " +
                            "refresh=${request.needsRefresh}, elapsed_ms=$elapsed",
                    )
                }
            }
        }

        /**
         * 目录同步放到后台：同一台服务器同时只跑一次，结果写回数据库，下一轮运行生效。
         * 这样服务器再多、再慢，也只会占用后台线程，不会出现在模型请求的关键路径上。
         */
        private fun refreshInBackground(
            contexts: List<DiscoveryRequest>,
            discover: (McpServerSetting, String?, Map<String, String>, Map<String, String>) -> McpServerSetting,
        ) {
            contexts.filter { it.needsRefresh && it.pluginBinding == null }.forEach { request ->
                val id = request.configured.id
                if (!refreshingServers.add(id)) return@forEach
                refreshScope.launch {
                    try {
                        val refreshed = withTimeoutOrNull(DISCOVERY_TIMEOUT_MS) {
                            runInterruptible {
                                discover(
                                    request.configured,
                                    request.bearerToken,
                                    request.environment,
                                    request.customHeaders,
                                )
                            }
                        }
                        if (refreshed == null) {
                            recordSyncFailureQuietly(id, java.io.IOException("同步超时"))
                        } else {
                            McpServerRepository.updateDiscovery(refreshed)
                        }
                    } catch (failure: CancellationException) {
                        throw failure
                    } catch (failure: Exception) {
                        AndroidAgentLogger.warn(
                            "MCP background discover failed: server=$id, " +
                                "type=${failure.safeLogType()}",
                        )
                        recordSyncFailureQuietly(id, failure)
                    } finally {
                        refreshingServers.remove(id)
                    }
                }
            }
        }

        /** 后台同步用的独立作用域：不随某一次运行取消。 */
        private val refreshScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val refreshingServers = ConcurrentHashMap.newKeySet<String>()

        /**
         * 一台连不上的服务器不该让每一轮运行都在准备阶段等它超时。
         * 上一轮刚失败过、手里又有上次的目录时，本轮先用缓存，把重连让给下一次。
         */
        private fun recentlyFailedWithCache(server: McpServerSetting, now: Long): Boolean {
            val failedAt = server.lastSyncErrorAt ?: return false
            // 目录已过期时仍然重试；只有「缓存还能用」的这段时间才值得省掉这次连接。
            val cacheStillValid = server.tools.isNotEmpty() &&
                (server.toolsExpireAt == null || server.toolsExpireAt > now)
            return cacheStillValid && now - failedAt in 0..FAILURE_BACKOFF_MS
        }

        /**
         * 没有任何缓存、且刚刚同步失败过：冷启动限时等待也要跳过，
         * 否则每次运行都会为一台连不上的服务器多等一个冷启动上限。
         */
        private fun recentlyFailedWithoutCache(server: McpServerSetting, now: Long): Boolean {
            val failedAt = server.lastSyncErrorAt ?: return false
            return server.tools.isEmpty() && now - failedAt in 0..FAILURE_BACKOFF_MS
        }

        private suspend fun recordSyncFailureQuietly(serverId: String, failure: Throwable) {
            AndroidAgentLogger.warnThrottled("agent_mcp_sync_failed:$serverId") {
                "MCP tool sync failed: server=$serverId, reason=${failure.safeLogType()}"
            }
            // 记录失败原因本身不能再把这一轮拖垮：写库失败只影响设置页那行说明。
            runCatching {
                McpServerRepository.recordSyncFailure(serverId, McpServerManager.syncFailureSummary(failure))
            }
        }

        private class DiscoveryRequest(
            val configured: McpServerSetting,
            val bearerToken: String?,
            val environment: Map<String, String>,
            val customHeaders: Map<String, String>,
            val urlKeyValue: String?,
            val needsRefresh: Boolean,
            val pluginBinding: EtaKernel.PluginMcpServerBinding?,
        )

        internal fun modelToolName(serverId: String, toolName: String): String {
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

        private const val MAX_LISTED_TOOLS = 8
        /** 同步失败后的冷却：这段时间内先用缓存目录，不重复等超时。 */
        private const val FAILURE_BACKOFF_MS = 60_000L
        /**
         * 单台服务器同步的硬上限。同步是并行跑的，所以准备阶段的这部分耗时
         * 永远不超过这个值，跟服务器数量无关；超时就用上次缓存。
         */
        private const val DISCOVERY_TIMEOUT_MS = 12_000L
        /**
         * 首次使用（从未同步成功、无缓存）时的冷启动等待上限。
         * 只影响第一轮，且多台并行；没等到就按空闲服务器处理，不会比现在更慢。
         */
        private const val COLD_START_DISCOVERY_TIMEOUT_MS = 3_000L
        /** 超过这个耗时才算「慢同步」，写一行日志便于定位准备阶段卡在哪台服务器。 */
        private const val SLOW_DISCOVERY_LOG_MS = 1_500L
        private const val MAX_FUZZY_CANDIDATES = 5
        /** 大目录工具描述里每个服务器的示例名称条数。 */
        private const val MAX_DIRECTORY_SAMPLE_NAMES = 12
        /** mcp_tools 首次返回时每台服务器最多列出的原名条数。 */
        private const val MAX_DIRECTORY_INDEX_NAMES = 200
        /** 单服逐条下发 schema 的条数上限；超过就只给目录 + mcp_tools/mcp_call。 */
        internal const val DIRECT_SCHEMA_LIMIT = 40
        /** 多台服务器合计的逐条下发上限；超过后全部改走目录，避免总量再次顶爆上下文。 */
        internal const val MAX_INLINE_TOOLS = 80
        /** 单台服务器逐条下发 schema 的字节预算；条数不多但 schema 很大时也会切到目录。 */
        internal const val MAX_INLINE_SERVER_SCHEMA_BYTES = 24 * 1024
        /** 全部服务器合计的字节预算；超过后全部改走目录。 */
        internal const val MAX_INLINE_SCHEMA_BYTES = 48 * 1024
        /** 工具总数超过这个值就整轮懒加载：只给目录与名字索引，schema 按需取。 */
        internal const val LAZY_DIRECTORY_TOOL_COUNT = 40
        /** 服务器台数达到这个值也整轮懒加载：多服务器场景下逐条下发迟早会顶爆上下文。 */
        internal const val LAZY_DIRECTORY_SERVER_COUNT = 3
        /** 大目录的查目录 / 按名调用入口；两者只在存在大目录服务器时进入本轮工具目录。 */
        internal const val DIRECTORY_LIST_TOOL = "mcp_tools"
        internal const val DIRECTORY_CALL_TOOL = "mcp_call"
        private const val MAX_DIRECTORY_SUMMARY_CHARS = 160
        private const val MAX_DIRECTORY_BATCH = 8
        /** 过滤后候选不超过这个数时，连同参数 schema 一起返回，省掉一次"再查 schema"的往返。 */
        private const val INLINE_SCHEMA_TOOLS = 3
        private const val DIRECTORY_HOW_TO_CALL =
            "先按名称查（可带 query/server 缩小范围；结果多时用 offset/limit 翻页），" +
                "再传 name 获取参数 schema，最后用 mcp_call 调用"
        private val WHITESPACE = Regex("\\s+")
        private const val MAX_DIRECTORY_DESCRIPTION_CHARS = 2_000

        internal fun computeDirectoryServerIds(tools: List<McpRunTool>): Set<String> {
            val byServer = tools.groupBy { it.server.id }
            // 服务器只会越加越多：超过这个规模就整轮改走目录（懒加载），
            // 首包只带工具名，schema 用 mcp_tools 按需取，上下文和延迟都不再随服务器数量线性增长。
            if (tools.size > LAZY_DIRECTORY_TOOL_COUNT ||
                byServer.size >= LAZY_DIRECTORY_SERVER_COUNT
            ) {
                return byServer.keys.toSet()
            }
            // 条数不是唯一的膨胀来源：少数工具也可能带几 KB 的参数说明。
            // 按序列化后的实际体积兜底，才能真的把首包 token 压住。
            val oversized = byServer.filterValues { serverTools ->
                serverTools.size > DIRECT_SCHEMA_LIMIT ||
                    serverTools.sumOf { schemaBytes(it) } > MAX_INLINE_SERVER_SCHEMA_BYTES
            }.keys
            val inline = byServer.filterKeys { it !in oversized }
            val inlineTools = inline.values.sumOf { it.size }
            val inlineBytes = inline.values.sumOf { serverTools ->
                serverTools.sumOf { schemaBytes(it) }
            }
            return if (inlineTools > MAX_INLINE_TOOLS || inlineBytes > MAX_INLINE_SCHEMA_BYTES) {
                byServer.keys.toSet()
            } else {
                oversized
            }
        }

        /** 估一条工具 schema 进入请求后的实际字符量，含名称与说明。 */
        private fun schemaBytes(tool: McpRunTool): Int =
            tool.modelName.length +
                tool.definition.description.toByteArray().size +
                tool.definition.inputSchemaJson.toByteArray().size +
                64
    }
}

private class McpClientHandle(
    val client: McpClient,
    val pluginBinding: EtaKernel.PluginMcpServerBinding?,
    private val pluginBindingActive: (EtaKernel.PluginMcpServerBinding) -> Boolean,
) : AutoCloseable {
    private val lock = Any()
    private var closed = false
    private var pluginLease: AutoCloseable? = null

    fun attachPluginLease(lease: AutoCloseable): Boolean {
        val accepted = synchronized(lock) {
            if (closed) false else {
                pluginLease = lease
                true
            }
        }
        if (!accepted) runCatching { lease.close() }
        return accepted
    }

    fun isUsable(): Boolean = synchronized(lock) { !closed } &&
        (pluginBinding == null || pluginBindingActive(pluginBinding))

    override fun close() {
        val lease = synchronized(lock) {
            if (closed) return
            closed = true
            pluginLease.also { pluginLease = null }
        }
        runCatching { client.close() }
        runCatching { lease?.close() }
    }
}

internal class McpToolExecutor(
    private val snapshot: McpRunSnapshot,
    private val isPluginBindingActive: (EtaKernel.PluginMcpServerBinding) -> Boolean = EtaKernel::isPluginMcpBindingActive,
    private val registerPluginClient: (EtaKernel.PluginMcpServerBinding, AutoCloseable) -> AutoCloseable? =
        EtaKernel::registerPluginMcpClient,
    private val openClient: (
        McpServerSetting,
        String?,
        Map<String, String>,
        Map<String, String>,
        String?,
        Boolean,
    ) -> McpClient = { server, bearerToken, environment, customHeaders, urlKeyValue, followRedirects ->
        McpClientFactory.open(
            server = server,
            bearerToken = bearerToken,
            environment = environment,
            customHeaders = customHeaders,
            tokenRefresher = if (server.authorizationType == McpAuthorizationType.OAUTH2) {
                { rejected -> McpServerRepository.freshOAuthToken(server.id, rejected) }
            } else {
                null
            },
            urlKeyValue = urlKeyValue,
            followRedirects = followRedirects,
        )
    },
) : AgentModelClient.ToolExecutor, AutoCloseable {
    private val lifecycleLock = Any()
    private val clients = mutableMapOf<String, McpClientHandle>()
    private val consecutiveFailures = mutableMapOf<String, Int>()
    private val stoppedServers = mutableSetOf<String>()
    private var closed = false

    override fun execute(toolCall: AgentModelClient.ToolCall): AgentModelClient.ToolResult {
        val tool = snapshot.resolveSnapshotEntry(toolCall.name) ?: return failure(
            code = "UNKNOWN_MCP_TOOL",
            message = "MCP 工具未在本次运行中启用",
        )
        val pluginBinding = tool.pluginBinding
        if (pluginBinding != null && !isPluginBindingActive(pluginBinding)) {
            return failure("PLUGIN_DISABLED", "MCP 工具所属插件已停用")
        }
        val arguments = runCatching { JSONObject(toolCall.argumentsJson.ifBlank { "{}" }) }
            .getOrElse { return failure("INVALID_ARGUMENT", "MCP 工具参数不是 JSON object") }
        if (pluginBinding != null && !isPluginBindingActive(pluginBinding)) {
            return failure("PLUGIN_DISABLED", "MCP 工具所属插件已停用")
        }
        if (synchronized(lifecycleLock) { tool.server.id in stoppedServers }) {
            return stoppedFailure(tool)
        }
        val existing = synchronized(lifecycleLock) {
            if (closed) return failure("MCP_EXECUTOR_CLOSED", "MCP 工具执行器已关闭")
            clients[tool.server.id]
        }
        val handle = existing ?: try {
            val created = McpClientHandle(
                openClient(
                    tool.server,
                    tool.bearerToken,
                    tool.environment,
                    tool.customHeaders,
                    tool.urlKeyValue,
                    pluginBinding == null,
                ),
                pluginBinding,
                isPluginBindingActive,
            )
            if (pluginBinding != null) {
                val lease = registerPluginClient(pluginBinding, created)
                    ?: return failure("PLUGIN_DISABLED", "MCP 工具所属插件已停用")
                if (!created.attachPluginLease(lease)) {
                    created.close()
                    return failure("PLUGIN_DISABLED", "MCP 工具所属插件已停用")
                }
            }
            val installed = synchronized(lifecycleLock) {
                if (closed || !created.isUsable() || tool.server.id in clients) false
                else {
                    clients[tool.server.id] = created
                    true
                }
            }
            if (!installed) {
                created.close()
                val winner = synchronized(lifecycleLock) { clients[tool.server.id] }
                if (winner != null && winner.isUsable()) winner
                else return failure("PLUGIN_DISABLED", "MCP 工具所属插件已停用")
            } else created
        } catch (cause: Exception) {
            return recordFailure(tool, cause)
        }
        if (!handle.isUsable()) {
            closeClient(tool.server.id, handle)
            return failure("PLUGIN_DISABLED", "MCP 工具所属插件已停用")
        }
        val callStartNs = System.nanoTime()
        val raw = try {
            handle.client.callTool(tool.definition, arguments)
        } catch (cause: Exception) {
            AndroidAgentLogger.warn(
                "MCP tool call aborted: server=${tool.server.id}, tool=${tool.definition.name}, " +
                    "ms=${(System.nanoTime() - callStartNs) / 1_000_000}, reason=${cause.safeLogType()}",
            )
            if (pluginBinding != null && !isPluginBindingActive(pluginBinding)) {
                closeClient(tool.server.id, handle)
                return failure("PLUGIN_DISABLED", "MCP 工具所属插件已停用")
            }
            return recordFailure(tool, cause)
        }
        if (!handle.isUsable()) {
            closeClient(tool.server.id, handle)
            return failure("PLUGIN_DISABLED", "MCP 工具所属插件已停用；丢弃迟到结果")
        }
        AndroidAgentLogger.info(
            "MCP tool call done: server=${tool.server.id}, tool=${tool.definition.name}, " +
                "ms=${(System.nanoTime() - callStartNs) / 1_000_000}, chars=${raw.toString().length}",
        )
        synchronized(lifecycleLock) {
            consecutiveFailures.remove(tool.server.id)
            stoppedServers.remove(tool.server.id)
        }
        return adaptResult(tool, raw)
    }

    fun contains(toolName: String): Boolean = snapshot.resolve(toolName) != null

    private fun closeClient(serverId: String, expected: McpClientHandle? = null) {
        val closing = synchronized(lifecycleLock) {
            val current = clients[serverId] ?: return
            if (expected != null && current !== expected) return
            clients.remove(serverId)
            current
        }
        runCatching { closing.close() }
    }

    override fun close() {
        val closing = synchronized(lifecycleLock) {
            if (closed) return
            closed = true
            consecutiveFailures.clear()
            stoppedServers.clear()
            clients.values.toList().also { clients.clear() }
        }
        closing.forEach { runCatching { it.close() } }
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
        val images = mutableListOf<AgentModelClient.ModelImage>()
        var textBytes = 0
        var imageBytes = 0
        var truncated = false
        var omittedItems = 0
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
                    val mimeType = item.optString("mimeType")
                    val data = item.optString("data")
                    if (!mimeType.startsWith("image/") || data.isBlank()) {
                        omittedItems += 1
                        continue
                    }
                    val bytes = runCatching { Base64.decode(data, Base64.DEFAULT).size }.getOrNull()
                    if (bytes == null || bytes <= 0 || imageBytes + bytes > MAX_IMAGE_BYTES) {
                        omittedItems += 1
                        continue
                    }
                    images += AgentModelClient.ModelImage(
                        reference = "data:$mimeType;base64,$data",
                        mimeType = mimeType,
                        bytes = bytes,
                        source = "mcp",
                    )
                    imageBytes += bytes
                }
                "resource" -> {
                    val resource = item.optJSONObject("resource")
                    val resourceText = resource?.optText("text").orEmpty()
                    val remaining = MAX_TEXT_BYTES - textBytes
                    if (resourceText.isNotBlank() && remaining > 0) {
                        val bounded = resourceText.takeUtf8Bytes(remaining)
                        textItems.put(bounded)
                        textBytes += bounded.toByteArray().size
                        if (bounded.length < resourceText.length) truncated = true
                    } else if (resource?.has("blob") == true || resourceText.isNotBlank()) {
                        omittedItems += 1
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
        val payload = JSONObject()
            .put("ok", !result.optBoolean("isError", false))
            .put("server", tool.server.name)
            .put("tool", tool.definition.name)
            .put("content", textItems)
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
            images = images,
            sensitive = true,
        )
    }

    private fun failure(
        code: String,
        message: String,
        detail: String? = null,
    ): AgentModelClient.ToolResult =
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

    private fun String.takeUtf8Bytes(maxBytes: Int): String {
        if (toByteArray().size <= maxBytes) return this
        var low = 0
        var high = length
        while (low < high) {
            val middle = (low + high + 1) / 2
            if (substring(0, middle).toByteArray().size <= maxBytes) low = middle else high = middle - 1
        }
        return substring(0, low)
    }

    private companion object {
        /** 官方是 64 KiB；大文件/大 diff 会被切，取更宽松的 512 KiB。 */
        const val MAX_TEXT_BYTES = 512 * 1024
        const val MAX_STRUCTURED_BYTES = 512 * 1024
        const val MAX_IMAGE_BYTES = 2 * 1024 * 1024
        const val MAX_CONSECUTIVE_FAILURES = 3
    }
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
