package io.github.mangi.eta.agent.terminal

import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/**
 * 在实际命令 Shell 内采样；结果仅描述该进程，不作为后续调用的授权凭据。
 *
 * 两侧问的是各自环境里真该回答的问题：工具说明让模型「Git、Python/Node 脚本、jq/rg/curl、APK 分析显式传 linux」，
 * 探测若在 Linux 里报 toybox/am/pm 在不在，等于每次都不答这一侧真正要用的那几条。
 */
internal object TerminalExecutionProbe {
    private val androidCommands = listOf("sh", "toybox", "busybox", "cmd", "am", "pm", "dumpsys", "settings", "rg", "grep", "find", "python3")

    /**
     * 底座四条两个发行版都该有；`python3/node/npm/jadx` 分别对应 python、node 与 APK 分析三个 profile 的实际可执行入口；
     * `cc/gcc/g++/make/cmake` 是编译工具链档的入口——就绪标记只说明装的时候跑通过一次，
     * 这一条让模型看得见「当前这个 Shell 的 PATH 里到底找不找得到」，两者不是一回事。
     * 比 Android 侧多 5 条 `command -v`（Shell 内建，单次调用内完成），换的是这一档唯一可核对的落地证据。
     */
    private val linuxCommands = listOf(
        "sh", "busybox", "grep", "find", "rg", "git", "curl", "jq",
        "python3", "node", "npm", "jadx", "cc", "gcc", "g++", "make", "cmake",
        "ninja", "pkg-config", "pkgconf",
    )

    private fun commandsFor(environment: TerminalEnvironment): List<String> =
        if (environment.isLinux) linuxCommands else androidCommands

    fun marker(): String = "__ETA_RUNTIME_${UUID.randomUUID().toString().replace("-", "")}"

    fun script(marker: String, environment: TerminalEnvironment): String = """
        printf '$marker:begin\n'
        printf 'uid=%s\n' "${'$'}(id -u 2>/dev/null)"
        printf 'executable=%s\n' "${'$'}(readlink /proc/${'$'}${'$'}/exe 2>/dev/null)"
        if [ -n "${'$'}{KSH_VERSION-}" ]; then printf 'provider=mksh\n';
        elif [ -n "${'$'}{BASH_VERSION-}" ]; then printf 'provider=bash\n';
        elif [ -n "${'$'}{ETA_BUSYBOX-}" ] && [ "${'$'}{ASH_STANDALONE-}" = 1 ]; then printf 'provider=busybox_ash\n';
        else printf 'provider=sh\n'; fi
        for eta_probe_command in ${commandsFor(environment).joinToString(" ")}; do
          command -v "${'$'}eta_probe_command" >/dev/null 2>&1 && printf 'command=%s\n' "${'$'}eta_probe_command"
        done
        unset eta_probe_command
        printf '$marker:end\n'
    """.trimIndent()

    data class Output(
        val text: String,
        val runtime: JSONObject?,
        val metadataBytes: Int,
        val incompleteProbe: Boolean = false,
    )

    /** 探测未收尾：runtime 没读出来，正文里还留着未完成的探测内容。 */
    const val INCOMPLETE_NOTE = "运行环境探测未输出结束标记，runtime 未读取；正文中保留了未完成的探测内容"

    fun extract(text: String, marker: String, identity: ExecutionIdentity, environment: TerminalEnvironment): Output {
        val startToken = "$marker:begin\n"
        val start = text.indexOf(startToken)
        if (text.isNotEmpty() && startToken.startsWith(text)) {
            return Output("", null, text.toByteArray(Charsets.UTF_8).size)
        }
        if (start < 0) return Output(text, null, 0)
        val endToken = "$marker:end"
        val end = text.indexOf(endToken, start + startToken.length)
        if (end < 0) {
            // 命令输出住在 :begin 之后，此处无从切分；删掉会把这条命令的结果一起抹掉，回执仍是成功。
            return Output(text, null, 0, incompleteProbe = true)
        }
        val endExclusive = (end + endToken.length).let { if (text.getOrNull(it) == '\n') it + 1 else it }
        val entries = text.substring(start + startToken.length, end).lineSequence().take(32).toList()
        fun value(key: String): String? = entries.firstOrNull { it.startsWith("$key=") }
            ?.substringAfter('=')?.take(1_024)?.ifBlank { null }
        val observedUid = value("uid")?.toIntOrNull()
        val executable = value("executable")
        val provider = when (executable?.substringAfterLast('/')) {
            "busybox" -> "busybox_ash"
            "mksh" -> "mksh"
            "bash" -> "bash"
            "dash" -> "dash"
            "toybox" -> "toybox_sh"
            else -> value("provider") ?: "unknown"
        }
        val runtime = JSONObject()
            .put("host_identity", identity.wireName)
            .put("uid", observedUid ?: JSONObject.NULL)
            .put("uid_scope", if (environment.isLinux) "guest" else "android")
            .put("shell_provider", provider)
            .put("shell_executable", executable ?: JSONObject.NULL)
            .put("available_commands", JSONArray(entries.filter { it.startsWith("command=") }.map { it.substringAfter('=') }.filter { it in commandsFor(environment) }))
            .put("capability_scope", "当前 Shell 的命令解析结果；不表示具备服务访问权限，也不替代执行前授权检查")
        return Output(
            text = text.take(start) + text.substring(endExclusive),
            runtime = runtime,
            metadataBytes = text.substring(start, endExclusive).toByteArray(Charsets.UTF_8).size,
        )
    }
}
