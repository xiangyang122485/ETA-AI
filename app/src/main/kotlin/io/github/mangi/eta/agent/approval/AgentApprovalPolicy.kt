package io.github.mangi.eta.agent.approval

import io.github.mangi.eta.agent.model.AgentBrowserDevtoolsToolCatalog
import io.github.mangi.eta.agent.model.AgentFridaToolCatalog
import io.github.mangi.eta.agent.model.AgentMainScreenReturnToolCatalog
import io.github.mangi.eta.agent.model.AgentSensitiveToolPolicy
import io.github.mangi.eta.agent.model.catalog.AgentPhoneToolCatalog
import io.github.mangi.eta.agent.model.catalog.AgentTerminalToolCatalog
import io.github.mangi.eta.agent.model.AgentToolHumanLabels
import io.github.mangi.eta.config.AgentApprovalMode
import io.github.mangi.eta.core.boundedAt
import io.github.mangi.eta.plugin.PluginToolRisk
import java.net.URI

/**
 * 审批的判据：全是纯函数。
 *
 * 自动审批这一档说的是"检测到潜在风险才问"，所以风险线必须写成能核对的规则，而不是让流程里
 * 凭感觉判断。[requiresApproval] 是唯一入口，档位与类别在这里对账。
 */
internal enum class AgentApprovalCategory {
    COMMAND,
    FILE_READ,
    FILE_WRITE,
    PERSONAL_DATA,
    SEARCH,
    NETWORK,
    SYSTEM_SETTING,
    EXTERNAL_ACTION,

    /**
     * 手电筒、NFC、亮度、铃声、闹钟开关这类基础设备动作：可逆、不删除东西，
     * 自动审批和「每次询问」都不该为它停一次。真正的系统设置与跨应用操作仍走 [SYSTEM_SETTING]。
     */
    BASIC_ACTION,

    /** 读用户刚复制的东西：单独一档，自动审批不拦，「每次询问」照问。 */
    CLIPBOARD_READ,

    /** 把代理虚拟屏里的应用搬到用户自己那块屏上——他要"我们允许了才能干"的那一条。 */
    MAIN_SCREEN_RETURN,

    /**
     * 应用已经搬到用户主屏上、这一轮停在两次动作之间等他答复。
     *
     * 单独一类是因为它要的两个词跟审批不一样：「继续」/「结束」，而不是「允许」/「拒绝」。
     * 它不由工具名推出来（[categoryOf] 永远不会返回它），只由交接状态产生。
     */
    HANDOVER_RESUME,

    /** 规则没覆盖到，但代理自己判断这一步有风险、主动来问。 */
    MODEL_RISK,

    /** 用户审阅并批准一个精确的 ETAP 包、其能力清单和安装启用动作。 */
    EXTENSION_INSTALL,

    /**
     * 以用户名义对外发消息（短信）。发出去就收不回来，所以自动审批档也强制确认；
     * 完全访问档仍然按"一次都不问"执行——那是用户明确关掉审批的选择。
     */
    OUTGOING_MESSAGE,

    /**
     * 撤销模型自己积累的进化记录。它是模型写的、又要用户点头才能动的东西：
     * 自动档与「每次询问」都问，完全访问档不问。
     */
    EVOLUTION_WRITE,

    /**
     * 对一个应用做动态注入：重打包、安装克隆包、启动进程、改写运行时状态或执行脚本。
     * 后果落在"另一个应用的进程里"，收不回来，自动档也必须问。
     */
    DYNAMIC_INSTRUMENT,

    /**
     * 调用 MCP 服务器里明确声明只读（`readOnlyHint=true`）的工具：看一眼，不动东西。
     * 自动档不打断；「每次询问」仍照问。
     */
    MCP_READ,

    /**
     * 调用 MCP 服务器的写操作：服务器没声明只读（没注解也按此处理），或明说会改数据。
     * 这类工具改的是服务器自己的系统/账户/文件，Eta 看不到也收不回，自动档也必须问。
     */
    MCP_WRITE,

    /**
     * 在 Agent 内置浏览器里执行任意 JavaScript（DevTools Console）。
     * 脚本以当前页面的登录态运行，能读 Cookie、发起带身份的请求，后果不在 Eta 的检查范围里；
     * 自动档必须问，「每次询问」照问，完全访问档不问。
     */
    BROWSER_SCRIPT,

    /**
     * 在页面登录态里发起请求。GET/HEAD 只读，仍走「访问网址」那一类；
     * POST/PUT/PATCH/DELETE 可能改服务器数据或账号状态，自动档也必须问。
     */
    BROWSER_REQUEST,

    /**
     * 代理请求用户本人完成一步私密操作（登录、密码、验证码、账号找回等）。
     *
     * 它不走 [AgentApprovalPolicy.requiresApproval]：这不是"准不准代理动手"，而是把页面交给用户，
     * 代理在用户完成前对所有工具停读。完全访问档也一样交给用户。
     */
    USER_ASSISTANCE,
    PLUGIN_READ_ONLY,
    PLUGIN_ACTION,
    PLUGIN_HIGH_RISK,

    /**
     * 设备安全保护要求确认：改 DNS、系统分区、核心系统应用等可能伤害手机的操作。
     * 它由 [io.github.mangi.eta.agent.security.DeviceSecurityGuard] 单独判定，
     * 与普通访问审批分开，即使完全访问或自动审查通过也会先经过这一关。
     */
    DEVICE_SECURITY,
}

/**
 * MCP 工具在审批里的归类依据：来自服务器 `tools/list` 里的 annotations。
 *
 * 服务器可以不声明；没声明就不能假设它只读，按写操作处理——这与设置页开关用同一道边界
 * （`readOnlyHint != true` 就提示"可能修改数据"）。
 */
internal data class McpToolApprovalInfo(
    val serverName: String,
    val toolName: String,
    val toolTitle: String = "",
    val readOnlyHint: Boolean? = null,
)

internal object AgentApprovalPolicy {

    /** 走 shell 的工具名；预览与判级都要用它。 */
    val commandToolNames: Set<String> get() = COMMAND_TOOLS

    /**
     * 一次工具调用动到了用户的什么东西。屏幕上的点击、滑动、取节点不在这里——那是代理干活的手，
     * 每一次都问会让「每次询问」这一档没法用，也会让正在跑的任务停在原地等手指。
     *
     * [mcp] 是本轮快照里这条 MCP 工具的归属与注解；传了它就不再落到按名字猜的那条兜底线上。
     */
    fun categoryOf(
        toolName: String,
        mcp: McpToolApprovalInfo? = null,
        browserAction: String? = null,
        pluginRisk: PluginToolRisk? = null,
    ): AgentApprovalCategory? = when {
        pluginRisk != null -> when (pluginRisk) {
            PluginToolRisk.READ_ONLY -> AgentApprovalCategory.PLUGIN_READ_ONLY
            PluginToolRisk.ACTION -> AgentApprovalCategory.PLUGIN_ACTION
            PluginToolRisk.HIGH_RISK -> AgentApprovalCategory.PLUGIN_HIGH_RISK
        }
        mcp != null && mcp.readOnlyHint == true -> AgentApprovalCategory.MCP_READ
        mcp != null -> AgentApprovalCategory.MCP_WRITE
        toolName == AgentBrowserDevtoolsToolCatalog.TOOL_NAME && browserAction == "eval" -> AgentApprovalCategory.BROWSER_SCRIPT
        toolName == AgentBrowserDevtoolsToolCatalog.TOOL_NAME && browserAction == "request" -> AgentApprovalCategory.BROWSER_REQUEST
        // 下载只往公共下载目录落一份文件，与其它出网/写文件动作同级；「每次询问」档照问。
        toolName == AgentBrowserDevtoolsToolCatalog.TOOL_NAME && browserAction == "download" -> AgentApprovalCategory.NETWORK
        toolName in AgentMainScreenReturnToolCatalog.names -> AgentApprovalCategory.MAIN_SCREEN_RETURN
        toolName == "send_sms" -> AgentApprovalCategory.OUTGOING_MESSAGE
        toolName == "evolution_delete" -> AgentApprovalCategory.EVOLUTION_WRITE
        // 基础开关先于 system_setting / personal_data 判定：它们可逆，不该每次都问。
        toolName in BASIC_DEVICE_ACTION_TOOLS -> AgentApprovalCategory.BASIC_ACTION
        // 注入类动作动的是别的应用进程：自动档也问。
        toolName == AgentFridaToolCatalog.INSTRUMENT_NAME -> AgentApprovalCategory.DYNAMIC_INSTRUMENT
        // 只读观察按读文件对待：自动档不打断，「每次询问」照问。
        toolName == AgentFridaToolCatalog.READ_ONLY_NAME -> AgentApprovalCategory.FILE_READ
        toolName in COMMAND_TOOLS -> AgentApprovalCategory.COMMAND
        toolName in FILE_WRITE_TOOLS -> AgentApprovalCategory.FILE_WRITE
        toolName in FILE_READ_TOOLS -> AgentApprovalCategory.FILE_READ
        toolName in SYSTEM_SETTING_TOOLS -> AgentApprovalCategory.SYSTEM_SETTING
        toolName in NETWORK_TOOLS -> AgentApprovalCategory.NETWORK
        toolName in SEARCH_TOOLS -> AgentApprovalCategory.SEARCH
        toolName in EXTERNAL_ACTION_TOOLS -> AgentApprovalCategory.EXTERNAL_ACTION
        // 剪贴板单列一类：他 2026-10-27 把它从自动档的风险线里摘出去，但「每次询问」那一档仍然要问，
        // 所以不能并进 PERSONAL_DATA（那一类还covering 通讯录、短信这些）。
        toolName in CLIPBOARD_READ_TOOLS -> AgentApprovalCategory.CLIPBOARD_READ
        AgentSensitiveToolPolicy.isSensitive(toolName) -> AgentApprovalCategory.PERSONAL_DATA
        else -> null
    }

    fun requiresApproval(
        mode: AgentApprovalMode,
        category: AgentApprovalCategory?,
        command: String? = null,
    ): Boolean {
        // 基础设备动作不删除、不改系统设置，任何档位都不值得打断。
        if (category == AgentApprovalCategory.BASIC_ACTION) return false
        return when (mode) {
        // 与引入审批之前完全一致：一次都不问。
        AgentApprovalMode.FULL_ACCESS -> false
        // 问的是"这一类能力动到了你的设备/数据"，屏幕动作仍然连续执行。
        AgentApprovalMode.ASK_EVERY -> category != null
        AgentApprovalMode.AUTO -> when (category) {
            null -> false
            AgentApprovalCategory.COMMAND -> isRiskyCommand(command.orEmpty())
            AgentApprovalCategory.FILE_READ -> false
            AgentApprovalCategory.SEARCH -> false
            // 他 2026-10-27 连着三句放宽定下来的：把内容交给别的 App（开链接、分享）、访问网址、
            // 终端里的 curl/wget、读剪贴板，在自动档都算只读性质的日常动作，不打断。
            // 他 2026-11-09 再放宽写文件：写或改文件在自动档也放行（「每次询问」照问）。
            // 仍然要问：改系统设置与设备状态、读个人信息（通讯录短信那一类）、跨屏搬任务、以用户名义对外发消息。
            AgentApprovalCategory.EXTERNAL_ACTION -> false
            AgentApprovalCategory.NETWORK -> false
            AgentApprovalCategory.CLIPBOARD_READ -> false
            AgentApprovalCategory.FILE_WRITE -> false
            // 以用户名义对外发消息：自动档也问，只有完全访问档不问。
            AgentApprovalCategory.OUTGOING_MESSAGE -> true
            // 撤销进化记录：动了模型自己长期积累的东西，自动档也要用户点头。
            AgentApprovalCategory.EVOLUTION_WRITE -> true
            // 动态注入：安装并启动克隆包、改写目标进程状态，自动档也问。
            AgentApprovalCategory.DYNAMIC_INSTRUMENT,
            AgentApprovalCategory.EXTENSION_INSTALL -> true
            // MCP 只读工具看一眼就走；写操作改的是服务器那边的东西，收不回来。
            AgentApprovalCategory.MCP_READ -> false
            AgentApprovalCategory.MCP_WRITE -> true
            // 只读插件工具与 MCP_READ 同级：自动档直接放行，不在每次调用时打断用户。
            AgentApprovalCategory.PLUGIN_READ_ONLY -> false
            // 会改数据或高风险动作的插件工具，自动档仍然确认。
            AgentApprovalCategory.PLUGIN_ACTION,
            AgentApprovalCategory.PLUGIN_HIGH_RISK -> true
            AgentApprovalCategory.DEVICE_SECURITY -> true
            // 网页脚本带着当前登录态跑，能读 Cookie、发请求：自动档也要用户点头。
            AgentApprovalCategory.BROWSER_SCRIPT -> true
            // 用页面登录态写服务器数据：自动档也要问。
            AgentApprovalCategory.BROWSER_REQUEST -> true
            else -> true
        }
        }
    }

    /**
     * 自动审批的风险线：会删除/挪动文件、改系统设置、动进程或提权的命令。
     *
     * 只在「命令位」上判断：管道、`&&`/`;`、命令替换后的第一段命令名才算数，
     * 普通参数、引号里的文案（例如 `git commit -m "fix kill switch"`）不会误触发。
     * 与自动档放行写文件、放行屏幕操作的口径对齐：`mkdir`/`touch`/`sed -i`/重定向写文件、
     * `am start`、`input tap/keyevent` 不再打断；跨屏命令仍由 [isCrossDisplayMove] 单独拦截。
     */
    fun isRiskyCommand(command: String): Boolean {
        val text = command.trim()
        if (text.isEmpty()) return false
        val outsideQuotes = stripQuotedContent(text)
        if (RISKY_COMMAND.crossDisplay.containsMatchIn(outsideQuotes) ||
            RISKY_COMMAND.moveStack.containsMatchIn(outsideQuotes)
        ) return true
        return shellSegments(text).any { segmentIsRisky(it, depth = 0) }
    }

    /** 把虚拟屏上的任务搬回主屏、或往别的屏注入事件——这正是需要用户点头的那一类。 */
    fun isCrossDisplayMove(command: String): Boolean =
        RISKY_COMMAND.moveStack.containsMatchIn(command.trim()) ||
            RISKY_COMMAND.crossDisplay.containsMatchIn(command.trim())

    /**
     * 落点是不是主屏（0 号屏）。这是「允许请求回退主屏」那一档开关的判据：只有把任务搬回用户正在看的
     * 那块屏、或往主屏注入事件，才归它管；往虚拟屏自己那块搬不算。
     */
    fun movesToMainScreen(command: String): Boolean =
        RISKY_COMMAND.mainScreenLanding.containsMatchIn(command.trim())

    private fun segmentIsRisky(tokens: List<String>, depth: Int): Boolean {
        if (tokens.isEmpty()) return false
        if (depth > 4) return true
        var index = 0
        // 跳过 VAR=value、sudo/time/env 这类前置词，真正执行的命令在后面。
        while (index < tokens.size) {
            val token = tokens[index]
            if (ENV_ASSIGNMENT.matches(token) || token in COMMAND_PREFIXES) {
                index++
                continue
            }
            break
        }
        if (index >= tokens.size) return false
        val command = tokens[index].substringAfterLast('/').lowercase()
        val args = tokens.drop(index + 1)
        if (command in SHELL_COMMANDS) {
            val scriptIndex = args.indexOfFirst { it.startsWith("-") && it.contains('c') }
                .takeIf { it >= 0 }
                ?.let { it + 1 }
            val script = scriptIndex?.let(args::getOrNull)
            if (script.isNullOrBlank()) return false
            return isRiskyCommandNested(script, depth + 1)
        }
        if (command in ALWAYS_RISKY_COMMANDS) return true
        if (command in GUARDED_PATH_COMMANDS) {
            return args.any { isProtectedAbsolutePath(it) }
        }
        val subcommand = args.firstOrNull { !it.startsWith("-") }?.lowercase().orEmpty()
        return when (command) {
            "am" -> subcommand in RISKY_AM_SUBCOMMANDS
            "pm" -> subcommand in RISKY_PM_SUBCOMMANDS
            "settings" -> subcommand in setOf("put", "delete", "reset")
            "content" -> subcommand in setOf("insert", "delete", "update")
            "setprop" -> true
            else -> false
        }
    }

    private fun isRiskyCommandNested(command: String, depth: Int): Boolean {
        val text = command.trim()
        if (text.isEmpty()) return false
        val outsideQuotes = stripQuotedContent(text)
        if (RISKY_COMMAND.crossDisplay.containsMatchIn(outsideQuotes) ||
            RISKY_COMMAND.moveStack.containsMatchIn(outsideQuotes)
        ) return true
        return shellSegments(text).any { segmentIsRisky(it, depth) }
    }

    /** 去掉单双引号里的正文，只留命令骨架做跨屏参数匹配，避免把说明文字当成命令。 */
    private fun stripQuotedContent(text: String): String {
        val out = StringBuilder(text.length)
        var quote: Char? = null
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (quote != null) {
                if (c == '\\' && quote == '"' && i + 1 < text.length) {
                    i += 2
                    out.append(' ')
                    continue
                }
                if (c == quote) quote = null
                out.append(' ')
            } else {
                when (c) {
                    '\'', '"' -> {
                        quote = c
                        out.append(' ')
                    }
                    else -> out.append(c)
                }
            }
            i++
        }
        return out.toString()
    }

    /** 轻量 shell 分段：保留引号内的整段文本（交给递归命令检查），按管道/连接符/子 shell 拆段。 */
    private fun shellSegments(command: String): List<List<String>> {
        val segments = mutableListOf<List<String>>()
        var tokens = mutableListOf<String>()
        val token = StringBuilder()
        var inToken = false
        var quote: Char? = null
        fun flushToken() {
            if (inToken) {
                tokens.add(token.toString())
                token.clear()
                inToken = false
            }
        }
        fun flushSegment() {
            flushToken()
            if (tokens.isNotEmpty()) {
                segments.add(tokens)
                tokens = mutableListOf()
            }
        }
        var i = 0
        while (i < command.length) {
            val c = command[i]
            if (quote != null) {
                when {
                    c == '\\' && quote == '"' && i + 1 < command.length -> {
                        token.append(command[i + 1])
                        i++
                        inToken = true
                    }
                    c == quote -> quote = null
                    else -> token.append(c)
                }
                inToken = true
            } else {
                when (c) {
                    '\'', '"' -> {
                        quote = c
                        inToken = true
                    }
                    '\\' -> {
                        if (i + 1 < command.length) {
                            token.append(command[i + 1])
                            i++
                            inToken = true
                        }
                    }
                    ';', '\n', '|', '&', '(', ')', '`' -> flushSegment()
                    ' ', '\t', '\r' -> flushToken()
                    else -> {
                        token.append(c)
                        inToken = true
                    }
                }
            }
            i++
        }
        flushSegment()
        return segments
    }

    private fun isProtectedAbsolutePath(raw: String): Boolean {
        val path = raw.substringBefore('=').trim()
        if (!path.startsWith("/")) return false
        if (path.startsWith("/data/local/tmp") || path.startsWith("/data/user/") || path.startsWith("/data/data/")) {
            return false
        }
        return PROTECTED_ROOTS.any { root -> path == root || path.startsWith("$root/") }
    }

    private object RISKY_COMMAND {
        val crossDisplay = Regex("""(--display\s+\d+|input\s+-d\s+\d+|displayid\s*[=:]\s*\d+)""", RegexOption.IGNORE_CASE)

        /** 搬任务真正用的那条：`am display move-stack <根任务号> <屏号>`，里面没有 `--display`，所以要单列。 */
        val moveStack = Regex("""\bam\s+display\s+move-stack\b""", RegexOption.IGNORE_CASE)

        val mainScreenLanding = Regex(
            """(\bam\s+display\s+move-stack\s+\S+\s+0(\s|$)|--display\s+0(\s|$)|-d\s+0(\s|$))""",
            RegexOption.IGNORE_CASE,
        )
    }

    private val ENV_ASSIGNMENT = Regex("^[A-Za-z_][A-Za-z0-9_]*=.*")
    private val COMMAND_PREFIXES = setOf("sudo", "env", "nohup", "time", "nice", "command", "exec", "stdbuf")
    private val SHELL_COMMANDS = setOf("sh", "bash", "ash", "zsh", "dash", "mksh")
    private val ALWAYS_RISKY_COMMANDS = setOf(
        "rm", "mv", "dd", "mkfs", "chattr", "shred", "truncate",
        "kill", "pkill", "killall", "monkey", "reboot", "svc",
        "su", "mount", "umount",
    )
    /** 权限/链接操作只看落点：工作目录或 /sdcard 里 chmod +x、ln -s 属于正常开发动作。 */
    private val GUARDED_PATH_COMMANDS = setOf("chmod", "chown", "ln")
    private val PROTECTED_ROOTS = listOf(
        "/system", "/vendor", "/product", "/system_ext", "/odm", "/etc", "/proc", "/sys", "/dev", "/root", "/data",
    )
    private val RISKY_AM_SUBCOMMANDS = setOf("force-stop", "kill", "broadcast", "send")
    private val RISKY_PM_SUBCOMMANDS = setOf("disable", "enable", "uninstall", "clear", "install", "grant", "kill")

    private val COMMAND_TOOLS = AgentTerminalToolCatalog.names + setOf(
        "run_command",
        "execute_root_command",
        "linux_environment",
    )

    private val FILE_WRITE_TOOLS = setOf(
        "write_file", "edit_file", "write_document", "edit_document",
        // 收录只往知识库私有目录落副本，与写文件同级；删除走 PERSONAL_DATA（自动档也问）。
        "knowledge_ingest",
    )

    private val FILE_READ_TOOLS = setOf(
        "read_file",
        "stat_file",
        "list_directory",
        "glob_files",
        "grep_files",
        "search_files",
        "knowledge_search",
        "knowledge_list",
    )

    private val SYSTEM_SETTING_TOOLS =
    setOf("set_setting", "set_device_state", "app_state_control", "connect_wifi", "forget_wifi")

    /** 可逆的基础设备动作：开灯、开 NFC、调亮度、切铃声、开关热点，都不进审批。 */
    private val BASIC_DEVICE_ACTION_TOOLS: Set<String> =
        AgentPhoneToolCatalog.direct + setOf(
            "set_device_state",
            "set_sound_mode",
            "set_do_not_disturb",
            "set_hotspot",
            // 团队任务板与 Super Agent 状态只动 Eta 自己的任务文件，不是设备写操作，任何档位都不打断。
            "agent_team",
            "super_agent",
        )

    /** 只把任意 URL 的抓取算作"送出设备"；内置浏览器与搜索按 [SEARCH] 处理，否则每次上网都要点一次。 */
    private val NETWORK_TOOLS = setOf("fetch_url")

    private val SEARCH_TOOLS = setOf("web_search", "browser_use", "browser_devtools")

    private val EXTERNAL_ACTION_TOOLS = setOf("open_uri")

    private val CLIPBOARD_READ_TOOLS = setOf("get_clipboard")
}

/**
 * 弹窗上要给用户看清的那一行：说人话的动作类别 + 尽量具体的对象。
 *
 * 只搬运必要字段，密钥与长正文不进弹窗；URL 只留主机名，和工具摘要的口径一致。
 * 超出显示预算的那一段点名报数，见 [boundedAt]。
 */
internal object AgentApprovalPreview {

    fun of(toolName: String, argumentsJson: String): String {
        val args = runCatching { org.json.JSONObject(argumentsJson) }.getOrNull() ?: return ""
        return when (toolName) {
            in AgentMainScreenReturnToolCatalog.names -> args.optString("reason").trim().boundedAt(MAX_CHARS)
            // 动态注入的后果跟动作强相关：只报包名看不出是装包、启动还是改写进程。
            in AgentFridaToolCatalog.names -> listOf(
                args.optString("action").ifBlank { "call" },
                args.optString("package").ifBlank { args.optString("id") },
                args.optString("method"),
            ).filter(String::isNotBlank).joinToString(" · ").boundedAt(MAX_CHARS)
            // 这条工具没有 command 字段；审批卡上要看清装的是哪个组件。
            "linux_environment" -> listOf(
                args.optString("action").ifBlank { "status" },
                args.optString("target"),
            ).filter(String::isNotBlank).joinToString(" · ").boundedAt(MAX_CHARS)
            in AgentApprovalPolicy.commandToolNames -> args.optString("command").trim().boundedAt(MAX_CHARS)
            "read_file", "write_file", "edit_file", "stat_file", "write_document", "edit_document" -> args.optString("path").trim().boundedAt(MAX_CHARS)
            "list_directory" -> args.optString("path").trim().boundedAt(MAX_CHARS)
            "glob_files", "grep_files" -> args.optString("pattern").trim().boundedAt(MAX_CHARS)
            "fetch_url" -> hostOf(args.optString("url"))
            // 收录卡上要说清收的是哪一份：本地报路径，网页只留主机；标题有就一并带上。
            "knowledge_ingest" -> listOf(
                args.optString("title").trim(),
                args.optString("path").trim().ifEmpty { hostOf(args.optString("url")) },
            ).filter(String::isNotBlank).joinToString(" · ").boundedAt(MAX_CHARS)
            "knowledge_delete" -> args.optString("id").trim().boundedAt(MAX_CHARS)
            "open_uri" -> schemeOf(args.optString("uri"))
            "browser_use" -> hostOf(args.optString("url"))
            AgentBrowserDevtoolsToolCatalog.TOOL_NAME ->
                when (args.optString("action")) {
                    "eval" -> "在页面中执行：" + args.optString("expression").trim().boundedAt(MAX_CHARS)
                    // 请求卡上只留方法与主机：正文与查询参数可能带他的数据，不进弹窗。
                    "request" -> listOf(
                        args.optString("method").ifBlank { "GET" }.uppercase(),
                        hostOf(args.optString("url")),
                        if (args.optString("body").isEmpty()) "" else "${args.optString("body").length} 字正文",
                    ).filter(String::isNotBlank).joinToString(" · ").boundedAt(MAX_CHARS)
                    // 下载卡上说清"下哪一个"：有 id 报 id，没有就只留主机，签名查询串不进弹窗。
                    "download" -> listOf(
                        "下载",
                        if (args.optLong("media_id", 0L) > 0L) {
                            "媒体 #${args.optLong("media_id", 0L)}"
                        } else {
                            hostOf(args.optString("url"))
                        },
                        args.optString("filename").trim(),
                    ).filter(String::isNotBlank).joinToString(" · ").boundedAt(MAX_CHARS)
                    else -> args.optString("action").trim().boundedAt(MAX_CHARS)
                }
            "web_search" -> args.optString("query").trim().boundedAt(MAX_CHARS)
            "launch_app" ->
                (args.optString("package_name").ifBlank { args.optString("app_name") }).boundedAt(MAX_CHARS)
            "set_setting", "set_device_state" ->
                (args.optString("package_name").ifBlank { args.optString("key") }).boundedAt(MAX_CHARS)
            // 同一条工具现在有三种后果完全不同的动作：只报包名等于让他批一个看不出批的是什么的东西。
            "app_state_control" -> listOf(
                args.optString("package_name").boundedAt(MAX_CHARS),
                args.optString("action").boundedAt(MAX_CHARS),
            ).filter(String::isNotBlank).joinToString(" · ")
            "connect_wifi", "forget_wifi" -> args.optString("ssid").trim().boundedAt(MAX_CHARS)
            "evolution_delete" -> listOf(
                args.optString("target").boundedAt(MAX_CHARS),
                args.optString("id").boundedAt(MAX_CHARS),
            ).filter(String::isNotBlank).joinToString(" · ")
            // 审批卡上只留尾号与字数：号码和正文都不进弹窗。
            "send_sms" ->
                "发给 尾号${args.optString("to").filter(Char::isDigit).takeLast(4)}，${args.optString("text").length} 字"
            // 其余按能力分档的工具：卡片说的是「这一步在干什么」，不是把模型参数原样抄一遍。
            // 原始键值（paging、offset、enabled=true）用户读不懂；动作名与对话记录共用一份。
            else -> {
                val title = AgentToolHumanLabels.titleOf(toolName)
                when {
                    title != null -> humanize(title, args)
                    AgentApprovalPolicy.categoryOf(toolName) == null -> ""
                    else -> summarizeArguments(args)
                }
            }
        }
    }

    /**
     * 中文动作名 + 只挑用户能核对的对象：查询词、标题、名称、热点名、包名，以及开关的开关状态。
     * 其余参数（分页、偏移、内部 id）不进卡片——它们帮不上「准不准」这个判断。
     */
    private fun humanize(title: String, args: org.json.JSONObject): String {
        val subject = SUBJECT_KEYS.asSequence()
            .map { key -> (args.opt(key) as? String)?.trim().orEmpty() }
            .firstOrNull(String::isNotBlank)
        val state = STATE_KEYS.asSequence()
            .filter(args::has)
            .map { key -> if (args.optBoolean(key)) "开启" else "关闭" }
            .firstOrNull()
        val tail = listOfNotNull(subject, state)
        return (if (tail.isEmpty()) title else title + " · " + tail.joinToString(" · ")).boundedAt(MAX_CHARS)
    }

    /**
     * 连动作名都查不到时的最后兜底：`参数 hour=7 · minute=30`。
     *
     * 只收一层键值：数组报项数、对象不展开，凭据类字段的值不进卡片（参数名仍照实保留，
     * 便于认出这一步在动什么）。整行超出 [MAX_CHARS] 时由 [boundedAt] 点名截断，不静默丢尾部。
     */
    private fun summarizeArguments(args: org.json.JSONObject): String {
        val keys = args.keys().asSequence().toList()
        if (keys.isEmpty()) return ""
        val parts = keys.map { key ->
            val raw = args.opt(key)
            val value = when {
                SENSITIVE_KEY.containsMatchIn(key) -> SECRET_VALUE
                raw == null || raw == org.json.JSONObject.NULL -> ""
                raw is org.json.JSONArray -> "${raw.length()} 项"
                raw is org.json.JSONObject -> "…"
                raw is String -> raw.trim()
                else -> raw.toString()
            }
            "$key=$value"
        }
        return ("参数 " + parts.joinToString(" · ")).boundedAt(MAX_CHARS)
    }

    /**
     * MCP 工具的卡片：先说是哪台服务器、哪个工具，再列出这次带了哪些参数。
     *
     * 参数值不进来——MCP 的字段没有统一口径可脱敏，路径、正文、凭据都可能混在同一个字符串里；
     * 参数名足够让他认出这一步在干什么，真正要看内容就拒绝后让模型说清楚。
     */
    fun ofMcp(info: McpToolApprovalInfo, argumentsJson: String): String {
        val args = runCatching { org.json.JSONObject(argumentsJson) }.getOrNull()
        val keys = args?.keys()?.asSequence()?.toList().orEmpty()
        return buildString {
            append("服务器「").append(info.serverName).append("」 · 工具「")
            append(info.toolTitle.ifBlank { info.toolName }).append('」')
            if (keys.isNotEmpty()) {
                append(" · 参数 ").append(keys.joinToString("、"))
            }
        }.boundedAt(MAX_CHARS)
    }

    fun ofPlugin(pluginName: String, argumentsJson: String): String {
        val keys = runCatching { org.json.JSONObject(argumentsJson).keys().asSequence().take(8).toList() }
            .getOrDefault(emptyList())
        return buildString {
            append("插件「").append(pluginName).append('」')
            if (keys.isNotEmpty()) append(" · 参数 ").append(keys.joinToString("、"))
        }.boundedAt(MAX_CHARS)
    }

    private fun hostOf(rawUrl: String): String =
        runCatching { URI(rawUrl.trim()).host.orEmpty() }.getOrDefault("").boundedAt(MAX_CHARS)

    /** 能让人核对这次调用在动哪个对象的字段。 */
    private val SUBJECT_KEYS = listOf(
        "query", "keyword", "q", "title", "label", "name", "ssid", "package_name", "app_name", "target", "address",
    )

    /** 开关类字段：值本身就说清是开还是关，比 `enabled=true` 好读。 */
    private val STATE_KEYS = listOf("enabled", "on")

    /** 凭据类参数只报名字，值不进弹窗。 */
    private val SENSITIVE_KEY = Regex(
        """(?i)(pass(word|wd|code)?|pwd|token|secret|cookie|authorization|credential|api[_-]?key)""",
    )
    private const val SECRET_VALUE = "已隐藏"

    private fun schemeOf(rawUri: String): String {
        val value = rawUri.trim()
        val scheme = value.substringBefore(':', "").lowercase()
        return if (scheme.length in 2..16) scheme else ""
    }

    private const val MAX_CHARS = 160
}