package io.github.mangi.eta.agent.subagent

import android.content.Context
import io.github.mangi.eta.data.db.EtaDatabase

/**
 * 把会话/定时任务绑定的角色解析成一段系统提示。
 *
 * 角色提示只改变工作方式与表达；工具/技能/MCP 白名单另行收窄，不会放大权限。
 * 绑定丢失（角色被删）时静默降级为普通会话。
 */
internal object RoleBindingRunContext {
    fun guidanceFor(roleId: String): String? =
        SubagentProfileCatalog.get(roleId)?.let(::guidanceFor)

    fun guidanceFor(profile: SubagentProfile): String? {
        if (profile.builtin) return null
        return buildString {
            append("【会话角色：").append(profile.displayName).append("】\n")
            append("在本会话中你就是「").append(profile.displayName)
            append("」：自我介绍、被问到名字或身份时都按这个角色回答，不要自称其他名字。\n")
            append("以下设定约束工作方式与表达，不改变真实工具权限、安全边界与执行事实。\n\n")
            append(profile.roleInstruction)
        }
    }

    /** 会话绑定的角色档案；角色被删或解绑时返回 null。 */
    suspend fun profileForConversation(context: Context, conversationId: String): SubagentProfile? =
        runCatching {
            val roleId = EtaDatabase.get(context).conversationDao().roleId(conversationId)
                ?: return null
            SubagentProfileCatalog.get(roleId)
        }.getOrNull()

    suspend fun guidanceForConversation(context: Context, conversationId: String): String? =
        runCatching {
            val roleId = EtaDatabase.get(context).conversationDao().roleId(conversationId)
                ?: return null
            guidanceFor(roleId)
        }.getOrNull()
}
