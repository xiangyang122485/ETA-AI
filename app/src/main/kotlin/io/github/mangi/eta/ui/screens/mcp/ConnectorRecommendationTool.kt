package io.github.mangi.eta.ui.screens.mcp

import android.content.Context
import io.github.mangi.eta.data.model.McpServerSetting
import io.github.mangi.eta.data.repository.McpServerRepository
import java.util.Locale
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject

/**
 * `connector_recommend` 的执行体：一个工具两个动作，`search` 按能力搜索目录，
 * `suggest` 把未连接条目落成输入框上方的固定连接卡片。
 */
internal class ConnectorRecommendationTool(
    private val context: Context,
    private val conversationId: String? = null,
) {
    fun execute(args: JSONObject): String = when (val action = args.optString("action").trim().lowercase(Locale.ROOT)) {
        "search" -> search(args)
        "suggest" -> suggest(args)
        "" -> throw IllegalArgumentException("action 不能为空")
        else -> throw IllegalArgumentException("未知 action：$action")
    }

    private fun search(args: JSONObject): String {
        val query = args.optString("query").trim()
        require(query.length >= 2) { "query 至少 2 个字符，用一句简短的能力描述" }
        val results = rankConnectors(query, configuredServers(), RESULT_LIMIT)
        val payload = JSONObject()
            .put("ok", true)
            .put("query", query)
            .put("count", results.size)
        if (results.isEmpty()) {
            payload.put("message", "目录里没有明显匹配的未连接条目；不要硬推连接器，可以在正文里说明当前缺少的能力。")
            return payload.toString()
        }
        val array = JSONArray()
        results.forEach { (entry, _) ->
            val auth = runCatching { context.getString(McpConnectorCatalog.authLabel(entry.auth)) }.getOrDefault("")
            array.put(
                JSONObject()
                    .put("connector_id", entry.id)
                    .put("name", entry.displayName(context))
                    .put("category", entry.displayCategory(context))
                    .put("description", entry.displayDescription(context).take(MAX_DESCRIPTION_CHARS))
                    .put("auth", auth)
            )
        }
        payload.put("results", array)
        return payload.toString()
    }

    private fun suggest(args: JSONObject): String {
        val requestedId = args.optString("connector_id").trim()
        val query = args.optString("query").trim()
        val servers by lazy { configuredServers() }
        val connectorId = requestedId.ifEmpty {
            if (query.length >= 2) {
                rankConnectors(query, servers, 1).firstOrNull()?.first?.id.orEmpty()
            } else {
                ""
            }
        }
        require(connectorId.isNotEmpty()) {
            "connector_id 不能为空；可以传 connector_id，或传 query 让工具自动匹配（也可先用 action=search 查明 id）"
        }
        val reason = args.optString("reason").trim()
        if (conversationId.isNullOrBlank()) {
            return JSONObject()
                .put("ok", true)
                .put("suggested", false)
                .put("code", "no_conversation")
                .put("connector_id", connectorId)
                .put("message", "当前运行没有聊天界面，无法展示连接卡片；可以在正文里告诉用户可以到连接器页面连接。")
                .toString()
        }
        val store = ConnectorRecommendationStore(context)
        val result = store.maybeRecommendFromModel(connectorId, reason, servers)
        val suggestion = result.suggestion
        if (suggestion == null) {
            return JSONObject()
                .put("ok", true)
                .put("suggested", false)
                .put("code", result.code)
                .put("connector_id", connectorId)
                .put("name", result.displayName)
                .put("message", result.message)
                .toString()
        }
        ConnectorRecommendationInbox.publish(ConnectorRecommendationEvent(conversationId, suggestion))
        return JSONObject()
            .put("ok", true)
            .put("suggested", true)
            .put("code", "shown")
            .put("connector_id", suggestion.id)
            .put("name", suggestion.name)
            .put(
                "message",
                "已在聊天里展示 ${suggestion.name} 的一键连接卡片。连接器尚未连接；不要声称已连接，也不要停下等用户，继续完成当前能做的部分，并简短说明连接后能做什么。",
            )
            .toString()
    }

    /** 已保存的服务器都算“已配置”，即使暂时停用也不该再劝用户去连接。 */
    private fun configuredServers(): List<McpServerSetting> =
        runCatching { runBlocking { McpServerRepository.servers() } }.getOrDefault(emptyList())

    /**
     * 按名称、id、说明、关键词与分类做轻量相关性排序；只返回尚未连接的条目。
     * 插件贡献的条目沿用自带 description/keywords，内置条目读字符串资源。
     */
    private fun rankConnectors(
        query: String,
        servers: List<McpServerSetting>,
        limit: Int,
    ): List<Pair<McpConnectorEntry, Int>> {
        val endpoints = McpConnectorCatalog.normalizedEndpoints(
            servers.filter { !it.isStdio }.map { it.url }
        )
        val connectedNames = servers.map { it.name.trim().lowercase(Locale.ROOT) }.filter { it.isNotEmpty() }.toSet()
        val normalizedQuery = normalize(query)
        val tokens = normalizedQuery.split(Regex("[\\s,，、/|]+")).filter { it.length >= 2 }
        val compact = normalizedQuery.replace(Regex("\\s+"), "")
        val cjkBigrams = if (compact.any { it.code > 127 }) {
            compact.windowed(2).filter { it.any { ch -> ch.code > 127 } }
        } else {
            emptyList()
        }
        val terms = (tokens + cjkBigrams).filter { it.length >= 2 }.distinct()
        return McpConnectorCatalog.ALL.asSequence()
            .filter { it.id !in GENERIC_IDS }
            .filterNot { entry -> McpConnectorCatalog.isConnected(entry, endpoints) }
            .mapNotNull { entry ->
                val name = entry.displayName(context)
                if (name.trim().lowercase(Locale.ROOT) in connectedNames) return@mapNotNull null
                val description = entry.displayDescription(context)
                val category = entry.displayCategory(context)
                val keywordText = entry.keywords.joinToString(" ")
                val haystack = normalize(
                    "$name ${entry.id} ${entry.id.replace('_', ' ')} $description $keywordText $category"
                )
                var score = 0
                if (compact.length >= 2 && haystack.contains(compact)) score += 12
                if (normalizedQuery.length >= 2 && normalize(name).contains(normalizedQuery)) score += 8
                if (entry.id.equals(normalizedQuery, ignoreCase = true) || name.equals(query, ignoreCase = true)) score += 10
                for (term in terms) {
                    if (normalize(name).contains(term)) score += 6
                    if (entry.keywords.any { keyword ->
                            val normalizedKeyword = normalize(keyword)
                            normalizedKeyword.isNotBlank() &&
                                (normalizedKeyword.contains(term) || term.contains(normalizedKeyword))
                        }
                    ) {
                        score += 4
                    }
                    if (haystack.contains(term)) score += 2
                }
                if (score > 0) entry to score else null
            }
            .sortedWith(compareByDescending<Pair<McpConnectorEntry, Int>> { it.second }.thenBy { it.first.id })
            .take(limit)
            .toList()
    }

    private fun normalize(value: String): String = value.trim().lowercase(Locale.ROOT)

    private companion object {
        const val RESULT_LIMIT = 5
        const val MAX_DESCRIPTION_CHARS = 160
        val GENERIC_IDS = setOf("time", "fetch", "memory", "filesystem", "git")
    }
}