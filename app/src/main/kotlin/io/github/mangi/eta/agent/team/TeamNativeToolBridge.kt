package io.github.mangi.eta.agent.team

import android.content.Context
import org.json.JSONObject

/**
 * 内置插件原生工具的运行时桥接。
 *
 * 工具 schema 与处理器由 core.agent_team / core.super_agent 内置插件通过 agent.tools 贡献；
 * 真正执行需要当前会话上下文，由 Agent Runtime 在调用插件工具时写入线程局部变量，不挂全局 Context。
 */
internal object TeamNativeToolBridge {
    data class SessionContext(
        val appContext: Context,
        val scopeKey: String,
        val conversationId: String?,
        val teamToolsEnabled: Boolean,
        val superAgentMode: Boolean,
    )

    private val current = ThreadLocal<SessionContext?>()

    fun currentSession(): SessionContext? = current.get()

    fun <T> withSession(session: SessionContext, block: () -> T): T {
        val previous = current.get()
        current.set(session)
        return try {
            block()
        } finally {
            if (previous == null) current.remove() else current.set(previous)
        }
    }

    fun executeAgentTeam(argumentsJson: String): String {
        val session = current.get() ?: return errorJson("team", "TEAM_CONTEXT_MISSING", "缺少团队会话上下文，agent_team 只能在运行中的会话里调用。")
        if (!session.teamToolsEnabled) {
            return errorJson("team", "TEAM_MODE_DISABLED", "智能体团队模式未开启；先在加号面板的 Agent 模式里开启，或从 Super Agent 入口启动任务。")
        }
        val args = runCatching { JSONObject(argumentsJson.ifBlank { "{}" }) }.getOrNull()
            ?: return errorJson("team", "INVALID_ARGUMENT", "agent_team 参数不是合法 JSON。")
        return AgentTeamToolCatalog.execute(session.appContext, session.scopeKey, session.conversationId, args).content
    }

    fun executeSuperAgent(argumentsJson: String): String {
        val session = current.get() ?: return errorJson("super_agent", "SUPER_AGENT_CONTEXT_MISSING", "缺少 Super Agent 会话上下文，super_agent 只能在运行中的会话里调用。")
        if (!session.superAgentMode) {
            return errorJson("super_agent", "SUPER_AGENT_DISABLED", "当前会话不是进行中的 Super Agent 任务；如需使用请先开启 Super Agent 模式或从 Super Agent 页面新建任务。")
        }
        val args = runCatching { JSONObject(argumentsJson.ifBlank { "{}" }) }.getOrNull()
            ?: return errorJson("super_agent", "INVALID_ARGUMENT", "super_agent 参数不是合法 JSON。")
        return SuperAgentToolCatalog.execute(session.appContext, session.conversationId, args).content
    }

    private fun errorJson(scope: String, code: String, message: String): String =
        JSONObject().put("ok", false).put("scope", scope).put("code", code).put("message", message).toString()
}
