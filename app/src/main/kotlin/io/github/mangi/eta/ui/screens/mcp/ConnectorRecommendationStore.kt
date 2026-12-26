package io.github.mangi.eta.ui.screens.mcp

import android.content.Context
import io.github.mangi.eta.data.model.McpServerSetting
import io.github.mangi.eta.ui.model.ConnectorSuggestionUi
import java.util.concurrent.TimeUnit

/**
 * 对话里的连接器推荐频率控制：既支持用户明确提到服务名/关键词时提示，
 * 也支持模型按能力缺口调用 connector_recommend 后展示。
 * 关键词触发保留 24 小时全局冷却；模型按能力缺口触发时可以接住当前卡片（同一连接器可刷新原因，
 * 不同连接器可直接替换），只按单条连接器 7 天冷却和忽略记录约束。
 */
internal class ConnectorRecommendationStore(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun maybeRecommend(text: String, servers: List<McpServerSetting>): ConnectorSuggestionUi? {
        val prompt = text.trim()
        if (prompt.length < 2) return null
        val now = System.currentTimeMillis()
        val lastShown = prefs.getLong(KEY_LAST_SHOWN, 0L)
        if (lastShown > 0L && now - lastShown < GLOBAL_COOLDOWN_MS) return null
        val endpoints = McpConnectorCatalog.normalizedEndpoints(
            servers.filter { !it.isStdio }.map { it.url }
        )
        val connectedNames = servers.map { it.name }.toSet()
        val resolvedNames = McpConnectorCatalog.ALL.associate { entry ->
            entry.id to (entry.nameRes?.let { appContext.getString(it) } ?: entry.name)
        }
        val match = McpConnectorCatalog.recommendFor(prompt, endpoints, connectedNames, resolvedNames) ?: return null
        val id = match.entry.id
        if (prefs.getBoolean(dismissedKey(id), false)) return null
        val lastForId = prefs.getLong(shownKey(id), 0L)
        if (lastForId > 0L && now - lastForId < ID_COOLDOWN_MS) return null
        val displayName = match.entry.displayName(appContext)
        markShown(id, now)
        return ConnectorSuggestionUi(
            id = id,
            name = displayName,
            matchedTerm = match.term,
            monogram = match.entry.monogram,
            brandColor = match.entry.color,
        )
    }

    /**
     * 模型按能力缺口推荐：校验该连接器还没连接、没被忽略，然后刷新或占用当前固定卡片位。
     * 同一连接器刚展示过（例如用户点名触发过关键词卡片）时允许刷新原因，避免模型推荐被全局冷却吞掉；
     * 不同连接器直接替换当前卡片。不能展示时 [ModelSuggestionResult.suggestion] 为空，按 [ModelSuggestionResult.code] 说明原因。
     */
    fun maybeRecommendFromModel(
        connectorId: String,
        reason: String,
        servers: List<McpServerSetting>,
    ): ModelSuggestionResult {
        val entry = McpConnectorCatalog.byId(connectorId.trim())
            ?: return ModelSuggestionResult(code = "unknown_connector", message = "目录里没有这个连接器 id：$connectorId")
        val displayName = entry.displayName(appContext)
        val endpoints = McpConnectorCatalog.normalizedEndpoints(
            servers.filter { !it.isStdio }.map { it.url }
        )
        val connectedNameHit = servers.any { server ->
            server.name.equals(displayName, ignoreCase = true) ||
                server.name.equals(entry.name, ignoreCase = true) ||
                server.name.equals(entry.id, ignoreCase = true)
        }
        if (connectedNameHit || McpConnectorCatalog.isConnected(entry, endpoints)) {
            return ModelSuggestionResult(
                code = "already_connected",
                message = "$displayName 已经连接，无需再推荐。",
                displayName = displayName,
            )
        }
        val id = entry.id
        if (prefs.getBoolean(dismissedKey(id), false)) {
            return ModelSuggestionResult(
                code = "dismissed",
                message = "用户之前忽略或已处理过 $displayName 的推荐，不要再推荐它。",
                displayName = displayName,
            )
        }
        val now = System.currentTimeMillis()
        val lastForId = prefs.getLong(shownKey(id), 0L)
        val lastId = prefs.getString(KEY_LAST_ID, "").orEmpty()
        val refreshingActiveCard = lastId == id && lastForId > 0L && now - lastForId < ACTIVE_REFRESH_MS
        if (!refreshingActiveCard && lastForId > 0L && now - lastForId < ID_COOLDOWN_MS) {
            return ModelSuggestionResult(
                code = "cooldown",
                message = "最近已经推荐过 $displayName，暂时不重复弹提示。",
                displayName = displayName,
            )
        }
        markShown(id, now)
        val trimmedReason = reason.trim().take(MAX_REASON_CHARS)
        return ModelSuggestionResult(
            suggestion = ConnectorSuggestionUi(
                id = id,
                name = displayName,
                matchedTerm = "",
                reason = trimmedReason,
                monogram = entry.monogram,
                brandColor = entry.color,
            ),
            displayName = displayName,
        )
    }

    private fun markShown(id: String, now: Long) {
        prefs.edit()
            .putLong(KEY_LAST_SHOWN, now)
            .putString(KEY_LAST_ID, id)
            .putLong(shownKey(id), now)
            .apply()
    }

    fun dismiss(id: String) {
        prefs.edit().putBoolean(dismissedKey(id), true).remove(shownKey(id)).apply()
    }

    fun accept(id: String) {
        prefs.edit().putBoolean(dismissedKey(id), true).remove(shownKey(id)).apply()
    }

    private fun dismissedKey(id: String) = "dismissed_$id"
    private fun shownKey(id: String) = "shown_$id"

    private companion object {
        const val PREFS_NAME = "eta_connector_recommendations"
        const val KEY_LAST_SHOWN = "last_shown_at"
        const val KEY_LAST_ID = "last_shown_id"
        const val MAX_REASON_CHARS = 120
        val GLOBAL_COOLDOWN_MS = TimeUnit.HOURS.toMillis(24)
        val ID_COOLDOWN_MS = TimeUnit.DAYS.toMillis(7)
        val ACTIVE_REFRESH_MS = TimeUnit.MINUTES.toMillis(10)
    }
}

/** 模型推荐的结果：成功时带 [suggestion]；否则 [code]/[message] 说明为何没有弹出提示。 */
internal data class ModelSuggestionResult(
    val suggestion: ConnectorSuggestionUi? = null,
    val code: String = "ok",
    val message: String = "",
    val displayName: String = "",
)

/** 模型工具写入的推荐先进入进程内事件流，由聊天状态收集并显示成连接卡片。 */
internal data class ConnectorRecommendationEvent(
    val conversationId: String?,
    val suggestion: ConnectorSuggestionUi,
)

internal object ConnectorRecommendationInbox {
    private val _events = kotlinx.coroutines.flow.MutableSharedFlow<ConnectorRecommendationEvent>(extraBufferCapacity = 4)
    val events: kotlinx.coroutines.flow.SharedFlow<ConnectorRecommendationEvent> = _events

    fun publish(event: ConnectorRecommendationEvent) {
        _events.tryEmit(event)
    }
}
