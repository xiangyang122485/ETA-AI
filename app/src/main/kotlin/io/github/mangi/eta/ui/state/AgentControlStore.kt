package io.github.mangi.eta.ui.state

import android.content.Context

/** 按会话持久化已启用的插件 Agent 控制项 id（插件 owner 命名空间）。 */
internal object AgentControlStore {
    private const val PREFS_NAME = "eta_agent_controls"

    fun get(context: Context, conversationId: String): Set<String> =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getStringSet(conversationId, emptySet())
            .orEmpty()
            .toSet()

    fun set(context: Context, conversationId: String, ids: Set<String>) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (ids.isEmpty()) {
            prefs.edit().remove(conversationId).apply()
        } else {
            prefs.edit().putStringSet(conversationId, ids).apply()
        }
    }

    fun remove(context: Context, conversationId: String) {
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().remove(conversationId).apply()
    }
}
