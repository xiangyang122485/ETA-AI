package io.github.mangi.eta.agent.model

import io.github.mangi.eta.agent.terminal.ExecutionIdentity
import org.json.JSONArray
import org.json.JSONObject

/**
 * identity 参数的枚举与说明只有一个来源：工具目录按该工具支持的身份声明，
 * 每轮投影再按当前实际可用的身份收窄，两者不会写出互相矛盾的文案。
 */
internal object AgentIdentitySchema {
    /** 不走宿主命令的工具只剩 App 身份；root 是否可选由每轮投影按实际授权收窄。 */
    val hostIdentities: List<ExecutionIdentity> = listOf(ExecutionIdentity.USER)
    val commandIdentities: List<ExecutionIdentity> = ExecutionIdentity.entries

    fun json(declared: List<ExecutionIdentity>): JSONObject = JSONObject()
        .put("type", "string")
        .put("enum", JSONArray(declared.map(ExecutionIdentity::wireName)))
        .put("description", description(declared))

    /** declared 是目录声明的上界，available 是本轮真正可选的身份；顺序保持声明顺序。 */
    fun project(declared: List<ExecutionIdentity>, available: Set<ExecutionIdentity>): JSONObject =
        json(declared.filter(available::contains))

    private fun description(identities: List<ExecutionIdentity>): String {
        val privileged = ExecutionIdentity.ADB in identities
        return buildString {
            append("Execution identity for this call; available: ")
            append(identities.joinToString("/") { it.wireName })
            append("; default ")
            append(if (privileged) "adb" else "user")
            append(". ")
            identities.forEach { append(it.note) }
            append("Use adb directly when privilege is needed; Linux resolves per backend (PRoot uses user); an identity never switches automatically.")
        }
    }

    private val ExecutionIdentity.note: String get() = when (this) {
        ExecutionIdentity.USER -> "user is Eta's own UID, bounded by app permissions; "
        ExecutionIdentity.ROOT -> "root needs su, not offered here; "
        ExecutionIdentity.ADB -> "adb runs via the wireless-debugging adbd (uid=2000 shell): system settings, logs, " +
            "/data/local/tmp, but not other apps' private dirs; runtime.uid reports the actual UID; "
    }
}
