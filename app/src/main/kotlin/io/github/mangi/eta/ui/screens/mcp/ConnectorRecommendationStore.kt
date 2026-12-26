package io.github.mangi.eta.ui.screens.mcp

import android.content.Context
import io.github.mangi.eta.data.model.McpServerSetting
import io.github.mangi.eta.ui.model.ConnectorSuggestionUi
import java.util.concurrent.TimeUnit

/**
 * 对话里的连接器推荐频率控制：只在用户明确提到服务名/关键词、且该服务尚未连接时出现。
 * 全局最多 24 小时一次，同一连接器最多 7 天一次；忽略或去连接后该连接器永久不再推荐。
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
        val displayName = match.entry.name.ifBlank {
            match.entry.nameRes?.let { appContext.getString(it) }.orEmpty()
        }.ifBlank { id }
        prefs.edit()
            .putLong(KEY_LAST_SHOWN, now)
            .putLong(shownKey(id), now)
            .apply()
        return ConnectorSuggestionUi(
            id = id,
            name = displayName,
            matchedTerm = match.term,
        )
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
        val GLOBAL_COOLDOWN_MS = TimeUnit.HOURS.toMillis(24)
        val ID_COOLDOWN_MS = TimeUnit.DAYS.toMillis(7)
    }
}
