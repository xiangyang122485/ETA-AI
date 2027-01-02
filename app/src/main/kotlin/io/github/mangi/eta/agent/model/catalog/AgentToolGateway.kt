package io.github.mangi.eta.agent.model.catalog

import io.github.mangi.eta.agent.model.provider.AgentModelClient
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

/**
 * 融合上游 v4.0.7 的 use_tool 按需工具网关。
 *
 * Fork 已用 ToolCatalogSplit 把冷族按需启用；这里再对目录内低频的内置工具做一层
 * 稳定网关：这些工具不再出现在顶层 Schema，改由固定轻量的 use_tool 检索参数或转发执行。
 * 转发时保留外层调用 id，并继续走原有能力复核、审批与执行管线。
 */
internal object AgentToolGateway {
    const val TOOL_NAME = "use_tool"

    private val DEFERRED_TOOL_NAMES: Set<String> = setOf(
        "browser_use",
        "scheduled_tasks",
        "skills_list",
        "skills_read_resource",
        "skills_list_curated",
        "skills_inspect_github",
        "skills_install_from_github",
        "stat_file",
        "list_directory",
        "glob_files",
        "grep_files",
        "terminal_job",
        "terminal_daemon",
        "search_apps",
        "set_clipboard",
        "get_clipboard",
        "open_system_panel",
        "summarize_bills",
        "app_functions",
        "conversation_history",
        "generate_image",
    )

    data class Wrapped(
        val tools: JSONArray,
        val deferred: Map<String, JSONObject>,
        val direct: Map<String, JSONObject> = emptyMap(),
    )

    fun wrap(source: JSONArray): Wrapped {
        val deferred = linkedMapOf<String, JSONObject>()
        val direct = linkedMapOf<String, JSONObject>()
        val output = JSONArray()
        for (index in 0 until source.length()) {
            val tool = source.optJSONObject(index) ?: continue
            val function = tool.optJSONObject("function") ?: continue
            val name = function.optString("name")
            if (name.isBlank() || name == TOOL_NAME) continue
            if (name in DEFERRED_TOOL_NAMES) deferred[name] = function else direct[name] = function
        }
        // 顶层直接工具保持目录原顺序，网关固定追加在末尾，保证多轮 Prompt Cache 前缀稳定。
        for (index in 0 until source.length()) {
            val tool = source.optJSONObject(index) ?: continue
            val name = tool.optJSONObject("function")?.optString("name").orEmpty()
            if (name.isNotBlank() && name != TOOL_NAME && name !in deferred) output.put(tool)
        }
        if (deferred.isEmpty()) return Wrapped(source, emptyMap(), direct)
        output.put(gatewaySchema())
        return Wrapped(output, deferred, direct)
    }

    /** 返回 null 表示这不是 use_tool 调用，应继续走普通工具管线。 */
    fun handle(
        call: AgentModelClient.ToolCall,
        state: Wrapped,
        delegate: (AgentModelClient.ToolCall) -> AgentModelClient.ToolResult,
    ): AgentModelClient.ToolResult? {
        if (call.name != TOOL_NAME) return null
        val args = runCatching { JSONObject(call.argumentsJson.ifBlank { "{}" }) }.getOrNull()
            ?: return errorResult("INVALID_ARGUMENTS", "$TOOL_NAME arguments must be a valid JSON object")
        return when (args.optString("action").trim().lowercase(Locale.ROOT)) {
            "search", "list", "describe" -> AgentModelClient.ToolResult(search(state, args).toString())
            "call", "execute" -> executeCall(call, state, args, delegate)
            "" -> errorResult("INVALID_ARGUMENTS", "Missing required parameter 'action' (expected: search, call)")
            else -> errorResult("INVALID_ARGUMENTS", "Unsupported action '${args.optString("action")}' (expected: search, call)")
        }
    }

    fun search(state: Wrapped, args: JSONObject): JSONObject {
        val names = mutableListOf<String>()
        args.optJSONArray("names")?.let { array ->
            for (i in 0 until array.length()) array.optString(i).trim().takeIf(String::isNotEmpty)?.let(names::add)
        }
        args.optString("name").trim().takeIf(String::isNotEmpty)?.let(names::add)
        val query = args.optString("query").trim().lowercase(Locale.ROOT)
        val domainFilter = args.optString("domain").trim().lowercase(Locale.ROOT)
        val limit = args.optInt("limit", 6).coerceIn(1, 20)
        val matched: List<Pair<String, JSONObject>> = when {
            names.isNotEmpty() -> names.distinct().mapNotNull { name ->
                state.deferred[name]?.let { name to it }
                    ?: state.direct[name]?.takeUnless { name == TOOL_NAME }?.let { name to it }
            }
            else -> {
                val pool = state.deferred.entries.filter { (name, _) ->
                    domainFilter.isEmpty() || classifyDomain(name) == domainFilter
                }
                if (query.isEmpty()) pool.take(limit).map { it.key to it.value }
                else pool.filter { (name, fn) ->
                    val haystack = (name + " " + fn.optString("description") + " " + fn.optJSONObject("parameters")).lowercase(Locale.ROOT)
                    query.split(' ', '_', '-', '/').filter { it.isNotBlank() }.any { it in haystack }
                }.take(limit).map { it.key to it.value }
            }
        }
        val tools = JSONArray()
        for ((name, fn) in matched) {
            tools.put(
                JSONObject()
                    .put("name", name)
                    .put("domain", classifyDomain(name))
                    .put("description", fn.optString("description"))
                    .put("parameters", fn.optJSONObject("parameters") ?: JSONObject().put("type", "object")),
            )
        }
        return JSONObject()
            .put("ok", true)
            .put("total_deferred", state.deferred.size)
            .put("returned", tools.length())
            .put("tools", tools)
            .apply {
                if (names.isNotEmpty()) {
                    val missing = names.distinct().filter { it !in state.deferred && it != TOOL_NAME && it !in state.direct }
                    if (missing.isNotEmpty()) put("not_found", JSONArray(missing))
                }
            }
    }

    private fun executeCall(
        outer: AgentModelClient.ToolCall,
        state: Wrapped,
        args: JSONObject,
        delegate: (AgentModelClient.ToolCall) -> AgentModelClient.ToolResult,
    ): AgentModelClient.ToolResult {
        val targetName = args.optString("name").trim()
        if (targetName.isEmpty()) return errorResult("INVALID_ARGUMENTS", "action=call requires parameter 'name'")
        if (targetName == TOOL_NAME) return errorResult("INVALID_ARGUMENTS", "Cannot invoke $TOOL_NAME recursively")
        if (targetName !in state.deferred && targetName !in state.direct) {
            return errorResult(
                "TOOL_NOT_AVAILABLE",
                "Extended tool '$targetName' is not available. Use $TOOL_NAME(action=\"search\") to find available tools.",
            )
        }
        val rawArgs = args.opt("arguments")
        val targetArgsJson = when (rawArgs) {
            null, JSONObject.NULL -> "{}"
            is JSONObject -> rawArgs.toString()
            is String -> {
                val trimmed = rawArgs.trim()
                if (trimmed.isEmpty()) "{}"
                else {
                    val parsed = runCatching { JSONObject(trimmed) }.getOrNull()
                        ?: return errorResult("INVALID_ARGUMENTS", "'arguments' must be a valid JSON object")
                    parsed.toString()
                }
            }
            else -> return errorResult("INVALID_ARGUMENTS", "'arguments' must be a JSON object")
        }
        return delegate(outer.copy(name = targetName, argumentsJson = targetArgsJson))
    }

    private fun classifyDomain(name: String): String = when {
        name == "browser_use" -> "browser"
        name == "scheduled_tasks" -> "scheduler"
        name.startsWith("skills_") -> "skills"
        name in setOf("stat_file", "list_directory", "glob_files", "grep_files") -> "files"
        name in setOf("terminal_job", "terminal_daemon") -> "terminal"
        name == "app_functions" -> "app_functions"
        name == "conversation_history" -> "history"
        name == "generate_image" -> "image"
        name.startsWith("mcp_") -> "mcp"
        name in setOf("search_apps", "set_clipboard", "get_clipboard", "open_system_panel", "summarize_bills") -> "device"
        else -> "other"
    }

    private fun gatewaySchema(): JSONObject = AgentToolSchema.function(
        name = TOOL_NAME,
        description = "Search and invoke tools in the extended catalog. " +
            "Use action=\"search\" to inspect parameter schemas (or search by query/domain), " +
            "or action=\"call\" directly when you already know the tool name and arguments.",
        parameters = JSONObject()
            .put("type", "object")
            .put(
                "properties",
                JSONObject()
                    .put(
                        "action",
                        JSONObject()
                            .put("type", "string")
                            .put("enum", JSONArray(listOf("search", "call")))
                            .put("description", "search: find tools and return parameter schemas; call: invoke a tool."),
                    )
                    .put("query", JSONObject().put("type", "string").put("description", "Optional keywords for search."))
                    .put("domain", JSONObject().put("type", "string").put("description", "Optional domain filter for search (e.g. browser, skills, scheduler, files, terminal, device, history, app_functions, image, mcp)."))
                    .put(
                        "names",
                        JSONObject()
                            .put("type", "array")
                            .put("items", JSONObject().put("type", "string"))
                            .put("description", "Optional exact tool names for search to fetch their full schemas."),
                    )
                    .put("limit", JSONObject().put("type", "integer").put("minimum", 1).put("maximum", 20).put("description", "Max tools to return for search (default 6)."))
                    .put("name", JSONObject().put("type", "string").put("description", "Required for call: exact name of the extended tool."))
                    .put(
                        "arguments",
                        JSONObject()
                            .put("type", "object")
                            .put("additionalProperties", true)
                            .put("description", "JSON arguments object for the target tool; omit or pass {} if none."),
                    ),
            )
            .put("required", JSONArray().put("action")),
    )

    fun directCallHint(name: String, state: Wrapped): String? {
        if (name !in state.deferred) return null
        return "Tool '$name' is in the extended catalog. Inspect its schema with $TOOL_NAME(action=\"search\", names=[\"$name\"]) " +
            "or invoke it via $TOOL_NAME(action=\"call\", name=\"$name\", arguments={...})."
    }

    private fun errorResult(code: String, message: String): AgentModelClient.ToolResult =
        AgentModelClient.ToolResult(
            JSONObject().put("ok", false).put("code", code).put("message", message).toString(),
        )
}
