package io.github.mangi.eta.ui.state

import android.content.Context
import io.github.mangi.eta.ui.model.ComposerReferenceUi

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


/** 按会话持久化目标模式的目标文本与输入框快速引用（Skill / 插件）。 */
internal object AgentSessionExtrasStore {
    private const val PREFS_NAME = "eta_agent_session_extras"
    private const val KEY_GOAL_PREFIX = "goal:"
    private const val KEY_REFS_PREFIX = "refs:"

    fun getGoal(context: Context, conversationId: String): String =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_GOAL_PREFIX + conversationId, "").orEmpty()

    fun setGoal(context: Context, conversationId: String, goal: String) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (goal.isBlank()) prefs.edit().remove(KEY_GOAL_PREFIX + conversationId).apply()
        else prefs.edit().putString(KEY_GOAL_PREFIX + conversationId, goal).apply()
    }

    fun getReferences(context: Context, conversationId: String): List<ComposerReferenceUi> =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getStringSet(KEY_REFS_PREFIX + conversationId, emptySet()).orEmpty()
            .mapNotNull { raw ->
                val parts = raw.split('\u001f')
                if (parts.size < 3) null else ComposerReferenceUi(parts[0], parts[1], parts[2])
            }
            .sortedWith(compareBy<ComposerReferenceUi> { it.kind }.thenBy { it.name })

    fun setReferences(context: Context, conversationId: String, refs: List<ComposerReferenceUi>) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (refs.isEmpty()) {
            prefs.edit().remove(KEY_REFS_PREFIX + conversationId).apply()
        } else {
            val encoded = refs.map { "${it.kind}\u001f${it.id}\u001f${it.name}" }.toSet()
            prefs.edit().putStringSet(KEY_REFS_PREFIX + conversationId, encoded).apply()
        }
    }
}
