package io.github.mangi.eta.ui.state

import android.content.Context
import io.github.mangi.eta.agent.model.AgentPresetCatalog

/** 会话级 Agent 预设绑定：按会话 id 存储轻量映射，不改会话数据库结构。 */
internal object AgentPresetStore {
    private const val PREFS_NAME = "eta_agent_presets"

    fun get(context: Context, conversationId: String): String =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(conversationId, null)
            ?.let { AgentPresetCatalog.find(it).id }
            ?: AgentPresetCatalog.DEFAULT_ID

    fun set(context: Context, conversationId: String, presetId: String) {
        val resolved = AgentPresetCatalog.find(presetId).id
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString(conversationId, resolved).apply()
    }

    fun remove(context: Context, conversationId: String) {
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().remove(conversationId).apply()
    }
}
