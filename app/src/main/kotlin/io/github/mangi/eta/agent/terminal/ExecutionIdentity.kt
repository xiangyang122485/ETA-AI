package io.github.mangi.eta.agent.terminal

/**
 * 一条命令实际由谁执行。
 *
 * wireName 是对模型、持久化记录和 UI 的稳定写法；代码里一律用这个枚举，
 * 只在 JSON 边界和拼 Shell 命令时回到字符串。
 */
internal enum class ExecutionIdentity(val wireName: String) {
    /** Eta App 自己的 UID。 */
    USER("user"),

    /** su 提权后的 root。 */
    ROOT("root"),

    /** 本机无线调试 adbd，实测通常是 uid=2000(shell)。 */
    ADB("adb"),
    ;

    companion object {
        val wireNames: List<String> get() = entries.map(ExecutionIdentity::wireName)

        fun parse(raw: String?): ExecutionIdentity? =
            raw?.trim()?.lowercase()?.let { value -> entries.firstOrNull { it.wireName == value } }

        /** 身份是模型给的自由文本：认不出来就报参数错误，绝不默认成别的身份。 */
        fun require(raw: String?): ExecutionIdentity =
            parse(raw) ?: throw IllegalArgumentException("identity 仅支持 ${wireNames.joinToString("/")}")
    }
}
