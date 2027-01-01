package io.github.mangi.eta.agent.security

import io.github.mangi.eta.config.DeviceSecurityMode
import java.util.Locale
import org.json.JSONObject

internal enum class DeviceSecuritySeverity {
    /** 不可逆破坏：格式化/写块设备、全盘或系统分区删除、核心系统包被清空/卸载。 */
    CRITICAL,

    /** 可能让手机断网、无法启动或系统设置被改坏的高风险动作。 */
    HIGH,

    /** 普通系统改动，只在最保守档位确认。 */
    MEDIUM,
}

internal enum class DeviceSecurityDecision {
    ALLOW,
    CONFIRM,
    BLOCK,
}

internal data class DeviceSecurityFinding(
    val ruleId: String,
    val title: String,
    val detail: String,
    val severity: DeviceSecuritySeverity,
)

/**
 * 设备安全保护：只判断「这一步会不会伤害手机」，不决定普通业务操作要不要审批。
 *
 * 与「访问审批」相互独立：即使用户把审批档位开到完全访问、自动审查也通过，
 * 这里仍会按 [DeviceSecurityMode] 拦截或要求确认。规则覆盖：
 * - 系统分区/块设备写入、格式化、重挂载；破坏性删除
 * - DNS、hosts、resolv.conf、iptables/路由、Wi-Fi/移动数据开关等网络配置
 * - 核心系统应用被停用/卸载/清空
 * - root/ADB/嵌套 shell（su -c、adb shell、sh -c）里的上述命令
 * - write_file/edit_file 写入系统关键目录或 hosts
 */
internal object DeviceSecurityGuard {

    private val commandToolNames = setOf(
        "terminal", "terminal_job", "terminal_daemon", "termux_run",
        "run_command", "execute_root_command", "linux_environment",
    )

    private val writeFileTools = setOf("write_file", "edit_file")

    fun actionFor(mode: DeviceSecurityMode, severity: DeviceSecuritySeverity): DeviceSecurityDecision =
        when (mode) {
            DeviceSecurityMode.CONSERVATIVE -> when (severity) {
                DeviceSecuritySeverity.CRITICAL -> DeviceSecurityDecision.BLOCK
                DeviceSecuritySeverity.HIGH -> DeviceSecurityDecision.BLOCK
                DeviceSecuritySeverity.MEDIUM -> DeviceSecurityDecision.CONFIRM
            }
            DeviceSecurityMode.BALANCED -> when (severity) {
                DeviceSecuritySeverity.CRITICAL -> DeviceSecurityDecision.BLOCK
                DeviceSecuritySeverity.HIGH -> DeviceSecurityDecision.CONFIRM
                DeviceSecuritySeverity.MEDIUM -> DeviceSecurityDecision.ALLOW
            }
            DeviceSecurityMode.AGGRESSIVE -> when (severity) {
                DeviceSecuritySeverity.CRITICAL -> DeviceSecurityDecision.CONFIRM
                DeviceSecuritySeverity.HIGH -> DeviceSecurityDecision.CONFIRM
                DeviceSecuritySeverity.MEDIUM -> DeviceSecurityDecision.ALLOW
            }
        }

    fun evaluate(toolName: String, argumentsJson: String): DeviceSecurityFinding? {
        val args = runCatching { JSONObject(argumentsJson.ifBlank { "{}" }) }.getOrNull() ?: return null
        val findings = mutableListOf<DeviceSecurityFinding>()
        if (toolName in commandToolNames) {
            val command = args.optString("command")
            val environment = args.optString("environment").lowercase(Locale.ROOT)
            // Linux 附属环境里的 /etc/hosts、iptables 等只属于 Linux guest，不会改手机本体网络。
            if (command.isNotBlank() && environment != "linux") {
                val identity = args.optString("identity").ifBlank { "default" }.lowercase(Locale.ROOT)
                val privileged = identity in setOf("root", "adb", "su")
                findings += inspectCommand(command, identity, depth = 0, privileged = privileged)
                // terminal_job / terminal_daemon 只有 start 会把 command 真正启动；其余动作没有命令就自然返回空。
            }
        } else if (toolName in writeFileTools) {
            val environment = args.optString("environment").lowercase(Locale.ROOT)
            if (environment != "linux") {
                val rawPath = args.optString("path")
                val cwd = args.optString("cwd")
                val path = resolvePath(rawPath, cwd)
                if (path.isNotBlank()) {
                    fileWriteFinding(path, args.optString("identity"))?.let { findings += it }
                }
            }
        } else {
            when (toolName) {
                "set_setting" -> settingsToolFinding(args)?.let { findings += it }
                "set_device_state" -> deviceStateFinding(args)?.let { findings += it }
                "app_state_control" -> appStateFinding(args)?.let { findings += it }
                "connect_wifi" -> {
                    val ssid = args.optString("ssid").trim()
                    findings += DeviceSecurityFinding(
                        ruleId = "NETWORK_WIFI_CHANGE",
                        title = "切换 Wi-Fi 网络",
                        detail = "连接${if (ssid.isBlank()) "新的 Wi-Fi" else " Wi-Fi「$ssid」"}会改变当前联网路径。",
                        severity = DeviceSecuritySeverity.MEDIUM,
                    )
                }
                "forget_wifi" -> {
                    val ssid = args.optString("ssid").trim()
                    findings += DeviceSecurityFinding(
                        ruleId = "NETWORK_WIFI_FORGET",
                        title = "删除已保存的 Wi-Fi",
                        detail = "忘记${if (ssid.isBlank()) "当前网络" else " Wi-Fi「$ssid」"}后可能无法自动连回，且保存的密码会被清除。",
                        severity = DeviceSecuritySeverity.HIGH,
                    )
                }
            }
        }
        if (findings.isEmpty()) return null
        return findings.maxByOrNull { severityRank(it.severity) }
    }

    fun blockMessage(mode: DeviceSecurityMode, finding: DeviceSecurityFinding): String =
        "设备安全保护（${modeLabel(mode)}）已拦截：${finding.title}。${finding.detail}\n" +
            "该操作没有执行。不要换一条等价命令重试；请先向用户说明风险，等用户确认确实需要后，由用户在「设置 → 安全 → 设备安全保护」调整模式。"

    fun confirmDetail(mode: DeviceSecurityMode, finding: DeviceSecurityFinding, toolName: String): String = buildString {
        append("设备安全保护（").append(modeLabel(mode)).append("）要求确认\n")
        append("风险：").append(finding.title).append('\n')
        append(finding.detail).append('\n')
        append("工具：").append(toolName).append('\n')
        append("允许后本次操作会执行；不确定就拒绝。")
    }

    fun modeLabel(mode: DeviceSecurityMode): String = when (mode) {
        DeviceSecurityMode.CONSERVATIVE -> "保守模式"
        DeviceSecurityMode.BALANCED -> "均衡模式"
        DeviceSecurityMode.AGGRESSIVE -> "激进模式"
    }

    private fun severityRank(severity: DeviceSecuritySeverity): Int = when (severity) {
        DeviceSecuritySeverity.MEDIUM -> 0
        DeviceSecuritySeverity.HIGH -> 1
        DeviceSecuritySeverity.CRITICAL -> 2
    }

    private fun settingsToolFinding(args: JSONObject): DeviceSecurityFinding? {
        val namespace = args.optString("namespace").lowercase(Locale.ROOT)
        val key = args.optString("key").lowercase(Locale.ROOT)
        val value = args.optString("value")
        if (key.isBlank()) return null
        if (isNetworkSettingKey(key)) {
            return DeviceSecurityFinding(
                ruleId = "NETWORK_SETTINGS",
                title = "修改 DNS/网络系统设置",
                detail = "将 $namespace/$key 改为「${value.take(120)}」，会改变手机 DNS 或网络开关，可能导致无法上网。",
                severity = DeviceSecuritySeverity.HIGH,
            )
        }
        if (isHighRiskSettingKey(key)) {
            return DeviceSecurityFinding(
                ruleId = "SYSTEM_SETTINGS",
                title = "修改高风险系统设置",
                detail = "将 $namespace/$key 改为「${value.take(120)}」，可能影响联网、调试或系统行为。",
                severity = DeviceSecuritySeverity.HIGH,
            )
        }
        return DeviceSecurityFinding(
            ruleId = "SYSTEM_SETTINGS",
            title = "修改系统设置",
            detail = "写入 $namespace/$key =「${value.take(120)}」。",
            severity = DeviceSecuritySeverity.MEDIUM,
        )
    }

    private fun deviceStateFinding(args: JSONObject): DeviceSecurityFinding? {
        val target = args.optString("target").lowercase(Locale.ROOT)
        val enabled = args.optBoolean("enabled", true)
        if (!enabled && target in setOf("wifi", "mobile_data", "airplane_mode", "hotspot")) {
            return DeviceSecurityFinding(
                ruleId = "NETWORK_SWITCH",
                title = "关闭网络开关",
                detail = "关闭 $target 会中断当前网络连接，可能导致手机暂时无法上网。",
                severity = DeviceSecuritySeverity.HIGH,
            )
        }
        if (enabled && target == "airplane_mode") {
            return DeviceSecurityFinding(
                ruleId = "NETWORK_SWITCH",
                title = "开启飞行模式",
                detail = "开启飞行模式会关闭 Wi-Fi 与移动数据，导致手机断网。",
                severity = DeviceSecuritySeverity.HIGH,
            )
        }
        return null
    }

    private fun appStateFinding(args: JSONObject): DeviceSecurityFinding? {
        val pkg = args.optString("package_name").trim()
        val action = args.optString("action").trim().lowercase(Locale.ROOT)
        if (pkg.isBlank()) return null
        val core = isCoreSystemPackage(pkg)
        if (!core) return null
        val destructive = action in setOf("freeze", "suspend", "force_stop", "uninstall", "clear")
        return DeviceSecurityFinding(
            ruleId = if (destructive) "CORE_SYSTEM_APP" else "SYSTEM_APP_CHANGE",
            title = if (destructive) "停用/停止核心系统应用" else "修改核心系统应用状态",
            detail = "对核心系统包 $pkg 执行 $action，可能导致系统界面、电话、网络或设置无法正常工作。",
            severity = if (destructive) DeviceSecuritySeverity.CRITICAL else DeviceSecuritySeverity.HIGH,
        )
    }

    private fun fileWriteFinding(path: String, identity: String): DeviceSecurityFinding? {
        val normalized = normalizePath(path)
        val identityNote = if (identity.isBlank() || identity == "default" || identity == "user") "" else "（执行身份 $identity）"
        if (isNetworkConfigPath(normalized)) {
            return DeviceSecurityFinding(
                ruleId = "NETWORK_CONFIG_FILE",
                title = "改写 DNS/网络配置文件",
                detail = "写入 $normalized$identityNote 会改变域名解析或网络配置，可能导致手机无法上网。",
                severity = DeviceSecuritySeverity.HIGH,
            )
        }
        if (normalized.startsWith("/dev/block")) {
            return DeviceSecurityFinding(
                ruleId = "BLOCK_DEVICE_WRITE",
                title = "写入块设备",
                detail = "直接写入 $normalized$identityNote 可能破坏分区或引导数据，导致手机无法启动。",
                severity = DeviceSecuritySeverity.CRITICAL,
            )
        }
        if (isProtectedSystemPath(normalized)) {
            return DeviceSecurityFinding(
                ruleId = "SYSTEM_FILE_WRITE",
                title = "写入系统关键目录",
                detail = "写入 $normalized$identityNote 属于系统分区/关键目录改动，可能导致系统异常或无法启动。",
                severity = DeviceSecuritySeverity.HIGH,
            )
        }
        return null
    }

    // ---------------------------------------------------------------- shell analysis

    private fun inspectCommand(
        command: String,
        identity: String,
        depth: Int,
        privileged: Boolean = false,
    ): List<DeviceSecurityFinding> {
        val findings = mutableListOf<DeviceSecurityFinding>()
        if (command.isBlank()) return findings
        if (depth > 5) {
            findings += DeviceSecurityFinding(
                ruleId = "OPAQUE_SHELL",
                title = "嵌套层级过深的命令",
                detail = "命令嵌套了多层 shell/提权包装，无法可靠看清最终会执行什么。",
                severity = DeviceSecuritySeverity.HIGH,
            )
            return findings
        }
        val outside = stripQuotedContent(command)
        val identityNote = if (identity.isBlank() || identity == "default" || identity == "user") "" else "（身份 $identity）"

        // 绕过审批审查的混淆执行：eval、下载/编码解码/任意管道给 shell。
        if (OPAQUE_EVAL.containsMatchIn(outside) ||
            DOWNLOAD_PIPE_SHELL.containsMatchIn(command) ||
            PIPE_TO_SHELL.containsMatchIn(outside)
        ) {
            findings += DeviceSecurityFinding(
                ruleId = "OPAQUE_SHELL",
                title = "混淆或动态生成后执行命令",
                detail = "命令通过 eval、管道或编码解码后再交给 shell 执行，无法在运行前审计真实内容$identityNote。",
                severity = DeviceSecuritySeverity.HIGH,
            )
        }
        // 不可见 Unicode / 双向控制字符：常被用来伪造命令文本或绕过关键词规则。
        if (INVISIBLE_UNICODE.containsMatchIn(command)) {
            findings += DeviceSecurityFinding(
                ruleId = "OBFUSCATED_TEXT",
                title = "命令包含不可见或双向控制字符",
                detail = "命令里混入了零宽/双向控制字符，执行内容和界面上看到的不一致$identityNote。",
                severity = DeviceSecuritySeverity.HIGH,
            )
        }
        // 危险环境变量注入：让普通命令加载恶意库、改写 shell 解析或劫持 git/ssh 行为。
        if (DANGEROUS_ENV_ASSIGNMENT.containsMatchIn(outside)) {
            findings += DeviceSecurityFinding(
                ruleId = "ENV_HIJACK",
                title = "注入危险环境变量",
                detail = "命令改写了 LD_PRELOAD/LD_LIBRARY_PATH/IFS/BASH_ENV 等敏感环境变量，可能劫持后续命令的行为$identityNote。",
                severity = DeviceSecuritySeverity.HIGH,
            )
        }

        // 重定向写入敏感路径：echo x > /etc/hosts、tee、dd 等。
        for (target in redirectTargets(command)) {
            val normalized = normalizePath(target)
            if (isNetworkConfigPath(normalized)) {
                findings += DeviceSecurityFinding(
                    ruleId = "NETWORK_CONFIG_FILE",
                    title = "重定向改写 DNS/网络配置",
                    detail = "命令把输出写入 $normalized$identityNote，可能改坏域名解析或网络配置。",
                    severity = DeviceSecuritySeverity.HIGH,
                )
            } else if (normalized.startsWith("/dev/block")) {
                findings += DeviceSecurityFinding(
                    ruleId = "BLOCK_DEVICE_WRITE",
                    title = "重定向写入块设备",
                    detail = "命令把输出写入 $normalized$identityNote，可能破坏分区或引导数据。",
                    severity = DeviceSecuritySeverity.CRITICAL,
                )
            } else if (isProtectedSystemPath(normalized)) {
                findings += DeviceSecurityFinding(
                    ruleId = "SYSTEM_FILE_WRITE",
                    title = "重定向写入系统关键目录",
                    detail = "命令把输出写入 $normalized$identityNote，可能破坏系统文件。",
                    severity = DeviceSecuritySeverity.HIGH,
                )
            }
        }

        for (tokens in shellSegments(command)) {
            inspectSegment(tokens, identityNote, depth, privileged, findings)
        }
        return findings
    }

    private fun inspectSegment(
        rawTokens: List<String>,
        identityNote: String,
        depth: Int,
        privileged: Boolean,
        findings: MutableList<DeviceSecurityFinding>,
    ) {
        if (rawTokens.isEmpty()) return
        val tokens = stripLeadingPrefixes(rawTokens) ?: return
        if (tokens.isEmpty()) return
        val commandToken = tokens.first().substringAfterLast('/').lowercase(Locale.ROOT)
        val args = tokens.drop(1)

        // $CMD / ${CMD} 这类变量当命令名执行：审计看不到真实命令内容。
        if (commandToken.startsWith("\$") || commandToken.contains("\${")) {
            findings += DeviceSecurityFinding(
                ruleId = "DYNAMIC_COMMAND",
                title = "用变量拼接执行命令",
                detail = "命令名由变量拼出$identityNote，运行前无法确认真正执行的是哪个程序。",
                severity = DeviceSecuritySeverity.HIGH,
            )
            return
        }

        when {
            commandToken == "su" -> {
                inspectSu(args, identityNote, depth, findings)
                return
            }
            commandToken == "adb" -> {
                inspectAdb(args, identityNote, depth, findings)
                return
            }
            commandToken in SHELL_COMMANDS -> {
                val script = scriptAfterC(args)
                if (script != null) {
                    findings += inspectCommand(script, "嵌套 shell", depth + 1, privileged)
                } else if (privileged && args.any { !it.startsWith("-") }) {
                    findings += DeviceSecurityFinding(
                        ruleId = "PRIVILEGED_SCRIPT",
                        title = "root/ADB 下执行脚本文件",
                        detail = "以 $commandToken 执行脚本文件，运行前无法审计文件里的具体命令$identityNote。",
                        severity = DeviceSecuritySeverity.HIGH,
                    )
                }
                return
            }
            commandToken == "eval" -> return // 已在 inspectCommand 里按 OPAQUE_SHELL 处理
            commandToken in INTERPRETERS -> {
                inspectInterpreter(commandToken, args, identityNote, privileged, findings)
                return
            }
            commandToken == "xargs" -> {
                val rest = args.dropWhile { it.startsWith("-") }
                if (rest.isNotEmpty()) inspectSegment(rest, "通过 xargs", depth + 1, privileged, findings)
                return
            }
            commandToken == "find" -> {
                if (args.any { it == "-delete" } || args.contains("-exec") || args.contains("-execdir")) {
                    val paths = args.takeWhile { it.startsWith("/") || it == "." || it == ".." }
                    val dangerous = paths.any { isCriticalDeletePath(normalizePath(it)) || isProtectedSystemPath(normalizePath(it)) }
                    val execRm = args.zipWithNext().any { (a, b) -> (a == "-exec" || a == "-execdir") && b.substringAfterLast('/') in setOf("rm", "sh", "bash", "dd") }
                    if (dangerous || execRm) {
                        findings += DeviceSecurityFinding(
                            ruleId = "DESTRUCTIVE_DELETE",
                            title = "批量删除或执行危险命令",
                            detail = "find 会对系统关键路径执行 -delete 或 -exec 破坏性命令$identityNote。",
                            severity = if (dangerous) DeviceSecuritySeverity.CRITICAL else DeviceSecuritySeverity.HIGH,
                        )
                    }
                }
                return
            }
        }

        when {
            commandToken in BLOCK_DEVICE_COMMANDS || commandToken.startsWith("mkfs") -> {
                findings += DeviceSecurityFinding(
                    ruleId = "DISK_FORMAT",
                    title = "格式化/改写磁盘分区",
                    detail = "命令 $commandToken 会直接格式化或改写分区/块设备$identityNote，可能导致数据清空、手机无法启动。",
                    severity = DeviceSecuritySeverity.CRITICAL,
                )
            }
            commandToken == "fastboot" -> {
                val sub = args.firstOrNull { !it.startsWith("-") }?.lowercase(Locale.ROOT).orEmpty()
                if (sub in setOf("erase", "flash", "format", "wipe", "oem", "flashing", "update")) {
                    findings += DeviceSecurityFinding(
                        ruleId = "BOOTLOADER_FLASH",
                        title = "刷写引导/分区",
                        detail = "fastboot $sub 会刷写或擦除设备分区$identityNote，风险极高。",
                        severity = DeviceSecuritySeverity.CRITICAL,
                    )
                }
            }
            commandToken == "rm" || commandToken == "shred" -> inspectRm(args, identityNote, findings)
            commandToken == "dd" -> inspectDd(args, identityNote, findings)
            commandToken in setOf("mv", "cp", "install", "ln", "tee", "truncate", "sed") -> inspectWriteCommand(commandToken, args, identityNote, findings)
            commandToken in setOf("chmod", "chown", "chgrp", "chcon", "restorecon", "chattr", "setfattr") ->
                inspectPermissionCommand(commandToken, args, identityNote, findings)
            commandToken == "mount" || commandToken == "umount" -> inspectMount(commandToken, args, identityNote, findings)
            commandToken == "setprop" || commandToken == "resetprop" -> inspectSetprop(args, identityNote, findings)
            commandToken == "magisk" || commandToken == "ksud" || commandToken == "apd" -> inspectRootManager(commandToken, args, identityNote, findings)
            commandToken == "locksettings" || commandToken == "lock_settings" -> inspectLocksettings(identityNote, findings)
            commandToken == "sm" -> inspectSm(args, identityNote, findings)
            commandToken == "vdc" -> inspectVdc(args, identityNote, findings)
            commandToken == "recovery" -> {
                findings += DeviceSecurityFinding(
                    ruleId = "RECOVERY_INSTALL",
                    title = "调用 recovery 执行清空/刷写",
                    detail = "recovery 命令可能清空数据或刷入系统镜像$identityNote。",
                    severity = DeviceSecuritySeverity.CRITICAL,
                )
            }
            commandToken in setOf("kill", "killall", "pkill") -> inspectKill(commandToken, args, identityNote, findings)
            commandToken == "sysctl" -> inspectSysctl(args, identityNote, findings)
            commandToken == "settings" -> inspectSettings(args, identityNote, findings)
            commandToken == "svc" -> inspectSvc(args, identityNote, findings)
            commandToken == "cmd" -> inspectCmd(args, identityNote, findings)
            commandToken in setOf(
                "ip", "ifconfig", "iptables", "ip6tables", "iptables-restore", "ip6tables-restore",
                "nft", "ebtables", "tc", "ndc", "netd", "iw", "iwconfig", "wpa_cli", "resolvconf",
            ) -> inspectNetworkCommand(commandToken, args, identityNote, findings)
            commandToken == "pm" -> inspectPm(args, identityNote, findings)
            commandToken == "am" -> inspectAm(args, identityNote, findings)
            commandToken == "content" -> inspectContent(args, identityNote, findings)
            commandToken == "reboot" || commandToken == "shutdown" || commandToken == "poweroff" -> {
                val target = args.joinToString(" ").lowercase(Locale.ROOT)
                val bootloader = Regex("""\b(bootloader|recovery|edl|download|fastboot|sideload|wipe)\b""").containsMatchIn(target)
                findings += DeviceSecurityFinding(
                    ruleId = if (bootloader) "BOOTLOADER_REBOOT" else "DEVICE_REBOOT",
                    title = if (bootloader) "重启到引导/恢复/下载模式" else "重启或关机",
                    detail = "命令 $commandToken $target 会中断系统运行${if (bootloader) "并进入引导/恢复模式，处理不当可能导致无法开机" else "，正在运行的任务会中断"}。",
                    severity = if (bootloader) DeviceSecuritySeverity.CRITICAL else DeviceSecuritySeverity.HIGH,
                )
            }
            commandToken in setOf("stop", "start") -> {
                findings += DeviceSecurityFinding(
                    ruleId = "SYSTEM_SERVICE",
                    title = "启动/停止系统服务",
                    detail = "命令 $commandToken 会启停 Android 框架/服务，可能导致系统界面或网络短时不可用。",
                    severity = DeviceSecuritySeverity.HIGH,
                )
            }
            commandToken == "setenforce" -> {
                findings += DeviceSecurityFinding(
                    ruleId = "SELINUX_CHANGE",
                    title = "切换 SELinux 模式",
                    detail = "命令 setenforce 会改变系统安全策略，可能导致系统异常或安全防护失效。",
                    severity = DeviceSecuritySeverity.HIGH,
                )
            }
            commandToken in setOf("insmod", "rmmod", "modprobe") -> {
                findings += DeviceSecurityFinding(
                    ruleId = "KERNEL_MODULE",
                    title = "加载/卸载内核模块",
                    detail = "命令 $commandToken 会改动内核模块，加载错误模块可能导致死机或无法开机。",
                    severity = DeviceSecuritySeverity.HIGH,
                )
            }
            commandToken in setOf("curl", "wget") -> inspectDownload(commandToken, args, identityNote, findings)
        }
    }

    private fun inspectSu(args: List<String>, identityNote: String, depth: Int, findings: MutableList<DeviceSecurityFinding>) {
        val script = scriptAfterC(args)
        if (script != null) {
            findings += inspectCommand(script, "su", depth + 1, privileged = true)
            return
        }
        var index = 0
        while (index < args.size && (args[index].startsWith("-") || args[index].matches(Regex("""\d+|root|shell|#""")))) {
            index++
        }
        if (index < args.size) {
            inspectSegment(args.drop(index), "su", depth + 1, privileged = true, findings = findings)
        }
    }

    private fun inspectAdb(args: List<String>, identityNote: String, depth: Int, findings: MutableList<DeviceSecurityFinding>) {
        if (args.isEmpty()) return
        // adb 支持 -s SERIAL / -d / -e / -t / -H HOST / -P PORT 等全局参数，必须跳过它们再找子命令。
        var index = 0
        while (index < args.size) {
            val token = args[index]
            when {
                token == "-s" || token == "-H" || token == "-P" || token == "-L" -> index += 2
                token == "-d" || token == "-e" || token == "-t" || token == "-a" -> index += 1
                token.startsWith("-") -> index += 1
                else -> break
            }
        }
        val sub = args.getOrNull(index)?.lowercase(Locale.ROOT) ?: return
        if (sub == "shell" || sub == "exec-out") {
            val commandArgs = args.drop(index + 1).let { if (it.firstOrNull() == "--") it.drop(1) else it }
            val script = commandArgs.joinToString(" ")
            if (script.isNotBlank()) {
                findings += inspectCommand(script, "adb $sub", depth + 1, privileged = true)
            }
            return
        }
        if (sub in setOf("root", "unroot", "remount", "disable-verity", "enable-verity", "reboot", "sideload", "wipe")) {
            findings += DeviceSecurityFinding(
                ruleId = "ADB_PRIVILEGED",
                title = "执行高危 ADB 命令",
                detail = "adb $sub 会改变调试权限、分区挂载或启动状态，可能导致设备无法正常启动或调试通道失效。",
                severity = if (sub in setOf("remount", "disable-verity", "wipe", "sideload")) DeviceSecuritySeverity.CRITICAL else DeviceSecuritySeverity.HIGH,
            )
        }
        if (sub in setOf("push", "pull", "install")) {
            for (token in args.drop(index + 1)) {
                val p = normalizePath(token)
                if (isNetworkConfigPath(p) || isProtectedSystemPath(p)) {
                    findings += DeviceSecurityFinding(
                        ruleId = "SYSTEM_FILE_WRITE",
                        title = "通过 ADB 写入系统关键目录",
                        detail = "adb $sub 涉及系统路径 $p。",
                        severity = DeviceSecuritySeverity.HIGH,
                    )
                }
            }
        }
    }

    private fun inspectRm(args: List<String>, identityNote: String, findings: MutableList<DeviceSecurityFinding>) {
        val paths = args.filterNot { it.startsWith("-") }
        if (args.any { it.startsWith("-") && it.contains('$') }) {
            findings += DeviceSecurityFinding(
                ruleId = "OBFUSCATED_RM",
                title = "变量伪装的删除参数",
                detail = "rm 的参数里混入变量（如 -\$X），实际删除范围在运行前无法确认$identityNote。",
                severity = DeviceSecuritySeverity.HIGH,
            )
        }
        if (paths.isEmpty()) return
        val normalized = paths.map(::normalizePath)
        if (normalized.any { it == "*" || it == ".*" }) {
            findings += DeviceSecurityFinding(
                ruleId = "DESTRUCTIVE_DELETE",
                title = "清空当前目录全部文件",
                detail = "rm 目标包含通配符 * 或 .*，会删除当前目录下全部内容$identityNote。",
                severity = DeviceSecuritySeverity.HIGH,
            )
        }
        val critical = normalized.firstOrNull(::isCriticalDeletePath)
        if (critical != null) {
            findings += DeviceSecurityFinding(
                ruleId = "DESTRUCTIVE_DELETE",
                title = "清空系统/数据目录",
                detail = "rm 的目标 $critical 属于系统或整机数据目录$identityNote，删除后可能导致手机无法启动或数据全部丢失。",
                severity = DeviceSecuritySeverity.CRITICAL,
            )
            return
        }
        val protected = normalized.firstOrNull(::isProtectedSystemPath)
        if (protected != null) {
            findings += DeviceSecurityFinding(
                ruleId = "SYSTEM_DELETE",
                title = "删除系统关键目录中的文件",
                detail = "rm 将删除 $protected$identityNote，可能破坏系统或网络配置。",
                severity = DeviceSecuritySeverity.HIGH,
            )
        }
    }

    private fun inspectDd(args: List<String>, identityNote: String, findings: MutableList<DeviceSecurityFinding>) {
        val target = args.firstOrNull { it.startsWith("of=") }?.removePrefix("of=")?.let(::normalizePath) ?: return
        if (target.startsWith("/dev/block") || target.startsWith("/dev/mtd") || target.startsWith("/dev/disk")) {
            findings += DeviceSecurityFinding(
                ruleId = "BLOCK_DEVICE_WRITE",
                title = "dd 写入块设备",
                detail = "dd 目标 $target 是块设备$identityNote，写错会直接损坏分区或引导。",
                severity = DeviceSecuritySeverity.CRITICAL,
            )
        } else if (isNetworkConfigPath(target)) {
            findings += DeviceSecurityFinding(
                ruleId = "NETWORK_CONFIG_FILE",
                title = "dd 改写 DNS/网络配置",
                detail = "dd 目标 $target 属于网络配置文件$identityNote。",
                severity = DeviceSecuritySeverity.HIGH,
            )
        } else if (isProtectedSystemPath(target)) {
            findings += DeviceSecurityFinding(
                ruleId = "SYSTEM_FILE_WRITE",
                title = "dd 写入系统关键目录",
                detail = "dd 目标 $target 属于系统关键目录$identityNote。",
                severity = DeviceSecuritySeverity.HIGH,
            )
        }
    }

    private fun inspectWriteCommand(
        command: String,
        args: List<String>,
        identityNote: String,
        findings: MutableList<DeviceSecurityFinding>,
    ) {
        val values = args.filterNot { it.startsWith("-") }
        if (values.isEmpty()) return
        val explicitDir = args.indexOfFirst { it == "-t" || it == "--target-directory" }
            .takeIf { it >= 0 }
            ?.let { args.getOrNull(it + 1) }
        val targets = when (command) {
            "mv" -> values // 源和目标都受影响
            "ln" -> values
            "sed" -> if (args.any { it == "-i" || it.startsWith("-i") || it == "--in-place" }) values else emptyList()
            else -> listOfNotNull(values.lastOrNull(), explicitDir).distinct()
        }
        for (raw in targets) {
            val path = normalizePath(raw)
            if (isNetworkConfigPath(path)) {
                findings += DeviceSecurityFinding(
                    ruleId = "NETWORK_CONFIG_FILE",
                    title = "$command 改写 DNS/网络配置",
                    detail = "$command 的目标/来源 $path 属于网络配置文件$identityNote。",
                    severity = DeviceSecuritySeverity.HIGH,
                )
            } else if (isProtectedSystemPath(path)) {
                findings += DeviceSecurityFinding(
                    ruleId = "SYSTEM_FILE_WRITE",
                    title = "$command 改写系统关键目录",
                    detail = "$command 涉及系统关键路径 $path$identityNote。",
                    severity = DeviceSecuritySeverity.HIGH,
                )
            }
        }
    }

    private fun inspectPermissionCommand(
        command: String,
        args: List<String>,
        identityNote: String,
        findings: MutableList<DeviceSecurityFinding>,
    ) {
        val nonOptions = args.filterNot { it.startsWith("-") }
        val values = if (command in setOf("chmod", "chown", "chgrp")) nonOptions.drop(1) else nonOptions
        for (raw in values) {
            val path = normalizePath(raw)
            if (isProtectedSystemPath(path)) {
                findings += DeviceSecurityFinding(
                    ruleId = "SYSTEM_PERMISSION",
                    title = "修改系统文件权限/属主",
                    detail = "修改 $path 的权限或属主$identityNote 可能破坏系统权限边界。",
                    severity = DeviceSecuritySeverity.HIGH,
                )
                return
            }
        }
    }

    private fun inspectMount(command: String, args: List<String>, identityNote: String, findings: MutableList<DeviceSecurityFinding>) {
        val text = args.joinToString(" ").lowercase(Locale.ROOT)
        val touchesSystem = args.any { isProtectedSystemPath(normalizePath(it)) }
        if (command == "mount") {
            if (args.isEmpty() || args.all { it.startsWith("-") && it in setOf("-l", "--list") }) return
            if (text.contains("remount") || text.contains("rw") || touchesSystem) {
                findings += DeviceSecurityFinding(
                    ruleId = "SYSTEM_PARTITION_MOUNT",
                    title = "重新挂载/改写系统分区",
                    detail = "mount $text 会改变系统分区挂载状态$identityNote，写入错误内容可能导致无法开机。",
                    severity = DeviceSecuritySeverity.HIGH,
                )
            }
        } else if (touchesSystem) {
            findings += DeviceSecurityFinding(
                ruleId = "SYSTEM_PARTITION_MOUNT",
                title = "卸载系统分区",
                detail = "umount 卸载系统关键挂载点$identityNote，可能导致系统异常。",
                severity = DeviceSecuritySeverity.HIGH,
            )
        }
    }

    private fun inspectSetprop(args: List<String>, identityNote: String, findings: MutableList<DeviceSecurityFinding>) {
        val key = args.firstOrNull { !it.startsWith("-") }?.lowercase(Locale.ROOT) ?: return
        val network = key.startsWith("net.") || key.startsWith("netd.") || key.contains("dns")
        findings += DeviceSecurityFinding(
            ruleId = if (network) "NETWORK_PROPERTY" else "SYSTEM_PROPERTY",
            title = if (network) "修改网络/DNS 系统属性" else "修改系统属性",
            detail = "setprop $key 会改变系统运行时属性${if (network) "，可能导致 DNS 或网络失效" else "，可能导致系统行为异常"}。",
            severity = DeviceSecuritySeverity.HIGH,
        )
    }

    private fun inspectSettings(args: List<String>, identityNote: String, findings: MutableList<DeviceSecurityFinding>) {
        // 跳过 --user N 等全局选项，找 put/delete/reset/get/list
        var index = 0
        while (index < args.size && args[index].startsWith("-")) {
            index += if (args[index] == "--user") 2 else 1
        }
        val sub = args.getOrNull(index)?.lowercase(Locale.ROOT) ?: return
        if (sub !in setOf("put", "delete", "reset")) return
        val namespace = args.getOrNull(index + 1)?.lowercase(Locale.ROOT).orEmpty()
        val key = args.getOrNull(index + 2)?.lowercase(Locale.ROOT).orEmpty()
        val network = key.isNotEmpty() && isNetworkSettingKey(key)
        findings += DeviceSecurityFinding(
            ruleId = if (network) "NETWORK_SETTINGS" else "SYSTEM_SETTINGS",
            title = if (network) "修改 DNS/网络系统设置" else "修改 Android 系统设置",
            detail = "settings $sub $namespace/$key 会改变系统设置${if (network) "，可能导致手机断网" else ""}。",
            severity = DeviceSecuritySeverity.HIGH,
        )
    }

    private fun inspectSvc(args: List<String>, identityNote: String, findings: MutableList<DeviceSecurityFinding>) {
        val service = args.firstOrNull { !it.startsWith("-") }?.lowercase(Locale.ROOT) ?: return
        val action = args.dropWhile { it != service }.getOrNull(1)?.lowercase(Locale.ROOT).orEmpty()
        if (service in setOf("wifi", "data") && action in setOf("enable", "disable")) {
            findings += DeviceSecurityFinding(
                ruleId = "NETWORK_SWITCH",
                title = "切换 Wi-Fi/移动数据",
                detail = "svc $service $action 会关闭或打开手机网络，关闭时会导致断网。",
                severity = DeviceSecuritySeverity.HIGH,
            )
        } else if (service == "power" && action in setOf("reboot", "shutdown")) {
            val target = args.joinToString(" ").lowercase(Locale.ROOT)
            val bootloader = bootModePattern.containsMatchIn(target)
            findings += DeviceSecurityFinding(
                ruleId = if (bootloader) "BOOTLOADER_REBOOT" else "DEVICE_REBOOT",
                title = if (bootloader) "重启到引导/恢复模式" else "重启或关机",
                detail = "svc power $target 会中断系统运行。",
                severity = if (bootloader) DeviceSecuritySeverity.CRITICAL else DeviceSecuritySeverity.HIGH,
            )
        } else if (service in setOf("bluetooth", "nfc")) {
            findings += DeviceSecurityFinding(
                ruleId = "DEVICE_SWITCH",
                title = "切换系统开关",
                detail = "svc $service $action 会改变设备开关状态。",
                severity = DeviceSecuritySeverity.MEDIUM,
            )
        }
    }

    private fun inspectCmd(args: List<String>, identityNote: String, findings: MutableList<DeviceSecurityFinding>) {
        val service = args.firstOrNull { !it.startsWith("-") }?.lowercase(Locale.ROOT) ?: return
        val restArgs = args.dropWhile { it != service }.drop(1)
        val rest = restArgs.joinToString(" ").lowercase(Locale.ROOT)
        when (service) {
            "wifi", "connectivity", "data", "phone", "netd", "netpolicy", "network_management" -> {
                val readOnly = rest.isBlank() || rest.startsWith("get-") || rest.startsWith("list") ||
                    rest.startsWith("status") || rest.startsWith("query") || rest.startsWith("is-")
                if (!readOnly && networkMutationPattern.containsMatchIn(rest)) {
                    findings += DeviceSecurityFinding(
                        ruleId = "NETWORK_COMMAND",
                        title = "修改网络连接状态",
                        detail = "cmd $service $rest 会改变 Wi-Fi/移动数据/网络策略，可能导致无法联网。",
                        severity = DeviceSecuritySeverity.HIGH,
                    )
                }
            }
            "package" -> inspectPm(restArgs, identityNote, findings)
            "activity", "activity_task" -> inspectAm(restArgs, identityNote, findings)
            "lock_settings" -> inspectLocksettings(identityNote, findings)
            "user" -> {
                val sub = restArgs.firstOrNull { !it.startsWith("-") }?.lowercase(Locale.ROOT).orEmpty()
                if (sub in setOf("remove", "stop", "start", "set-", "restrict", "wipe")) {
                    findings += DeviceSecurityFinding(
                        ruleId = "DEVICE_USER_CHANGE",
                        title = "修改/删除设备用户",
                        detail = "cmd user $sub $rest 会删除用户数据或中断用户会话，可能导致数据丢失或系统异常。",
                        severity = if (sub == "remove" || sub == "wipe") DeviceSecuritySeverity.CRITICAL else DeviceSecuritySeverity.HIGH,
                    )
                }
            }
            "overlay" -> {
                val sub = restArgs.firstOrNull { !it.startsWith("-") }?.lowercase(Locale.ROOT).orEmpty()
                if (sub in setOf("enable", "disable", "enable-exclusive", "set-priority", "fabricate")) {
                    findings += DeviceSecurityFinding(
                        ruleId = "SYSTEM_OVERLAY",
                        title = "启停系统资源覆盖层",
                        detail = "cmd overlay $sub 会改动系统界面/资源覆盖层，改错可能导致界面异常或无法开机。",
                        severity = DeviceSecuritySeverity.HIGH,
                    )
                }
            }
            "power" -> {
                if (rest.contains("reboot") || rest.contains("shutdown")) {
                    val bootloader = bootModePattern.containsMatchIn(rest)
                    findings += DeviceSecurityFinding(
                        ruleId = if (bootloader) "BOOTLOADER_REBOOT" else "DEVICE_REBOOT",
                        title = if (bootloader) "重启到引导/恢复模式" else "重启或关机",
                        detail = "cmd power $rest 会中断系统运行。",
                        severity = if (bootloader) DeviceSecuritySeverity.CRITICAL else DeviceSecuritySeverity.HIGH,
                    )
                }
            }
            "location", "nfc", "bluetooth_manager" -> {
                if (rest.isNotBlank() && !rest.startsWith("get-") && !rest.startsWith("status") && !rest.startsWith("list")) {
                    findings += DeviceSecurityFinding(
                        ruleId = "DEVICE_SWITCH",
                        title = "修改系统开关",
                        detail = "cmd $service $rest 会改变系统开关状态。",
                        severity = DeviceSecuritySeverity.MEDIUM,
                    )
                }
            }
        }
    }

    private fun inspectInterpreter(
        command: String,
        args: List<String>,
        identityNote: String,
        privileged: Boolean,
        findings: MutableList<DeviceSecurityFinding>,
    ) {
        val codeFlags = when (command) {
            "python", "python3" -> setOf("-c")
            "node", "nodejs" -> setOf("-e", "--eval", "-p", "--print")
            "perl", "ruby" -> setOf("-e")
            "php" -> setOf("-r")
            else -> emptySet()
        }
        val inlineIndex = args.indexOfFirst { it in codeFlags }
        val inlineCode = if (inlineIndex >= 0) args.getOrNull(inlineIndex + 1) else if (command == "awk") {
            args.firstOrNull { !it.startsWith("-") }
        } else null
        if (inlineCode != null) {
            val dangerous = DANGEROUS_INLINE_PATTERN.containsMatchIn(inlineCode)
            if (privileged || dangerous) {
                findings += DeviceSecurityFinding(
                    ruleId = if (privileged) "PRIVILEGED_INLINE_CODE" else "DANGEROUS_INLINE_CODE",
                    title = if (privileged) "root/ADB 下执行内联代码" else "脚本内包含敏感系统操作",
                    detail = "通过 $command 执行内联代码${if (dangerous) "，内容涉及系统/网络/分区等敏感操作" else "，运行前无法审计"}，可能绕过普通命令检查$identityNote。",
                    severity = DeviceSecuritySeverity.HIGH,
                )
            }
            return
        }
        if (privileged) {
            val scriptFile = args.firstOrNull { !it.startsWith("-") && (it.contains('/') || it.endsWith(".py") || it.endsWith(".sh") || it.endsWith(".js") || it.endsWith(".pl")) }
            if (scriptFile != null) {
                findings += DeviceSecurityFinding(
                    ruleId = "PRIVILEGED_SCRIPT",
                    title = "root/ADB 下执行脚本文件",
                    detail = "$command 执行脚本 $scriptFile，运行前无法审计脚本里的具体系统操作$identityNote。",
                    severity = DeviceSecuritySeverity.HIGH,
                )
            }
        }
    }

    private fun inspectRootManager(command: String, args: List<String>, identityNote: String, findings: MutableList<DeviceSecurityFinding>) {
        val text = args.joinToString(" ").lowercase(Locale.ROOT)
        val highRisk = when (command) {
            "magisk" -> listOf("--remove-modules", "--install-module", "--stop", "--unlock-blocks", "--sqlite", "--daemon", "--denylist", "--clone", "--restorecon").any { text.contains(it) }
            "ksud" -> listOf("module", "uninstall", "disable", "remove", "install", "boot", "init").any { text.contains(it) }
            else -> text.contains("uninstall") || text.contains("module") || text.contains("remove")
        }
        if (highRisk) {
            findings += DeviceSecurityFinding(
                ruleId = "ROOT_MANAGER",
                title = "改动 Magisk/KernelSU 模块或系统挂载",
                detail = "$command $text 会安装/删除 root 模块、解锁块设备或改动 root 环境，错误操作可能导致无法开机$identityNote。",
                severity = if (text.contains("--unlock-blocks") || text.contains("install-module")) DeviceSecuritySeverity.CRITICAL else DeviceSecuritySeverity.HIGH,
            )
        }
    }

    private fun inspectLocksettings(identityNote: String, findings: MutableList<DeviceSecurityFinding>) {
        findings += DeviceSecurityFinding(
            ruleId = "LOCK_SCREEN",
            title = "修改锁屏密码/锁定设置",
            detail = "命令会修改锁屏密码、图案或认证策略，改错可能把用户锁在系统外$identityNote。",
            severity = DeviceSecuritySeverity.HIGH,
        )
    }

    private fun inspectSm(args: List<String>, identityNote: String, findings: MutableList<DeviceSecurityFinding>) {
        val sub = args.firstOrNull { !it.startsWith("-") }?.lowercase(Locale.ROOT) ?: return
        if (sub in setOf("format", "partition", "forget")) {
            findings += DeviceSecurityFinding(
                ruleId = "STORAGE_WIPE",
                title = "格式化/清除存储设备",
                detail = "sm $sub 会格式化或清除存储分区/已采纳的存储，数据通常无法恢复$identityNote。",
                severity = DeviceSecuritySeverity.CRITICAL,
            )
        } else if (sub in setOf("unmount", "mount", "set-primary", "change-encryption-key")) {
            findings += DeviceSecurityFinding(
                ruleId = "STORAGE_CHANGE",
                title = "修改存储挂载/加密状态",
                detail = "sm $sub 会改变存储挂载或加密状态，可能导致应用数据暂时不可访问$identityNote。",
                severity = DeviceSecuritySeverity.HIGH,
            )
        }
    }

    private fun inspectVdc(args: List<String>, identityNote: String, findings: MutableList<DeviceSecurityFinding>) {
        val text = args.joinToString(" ").lowercase(Locale.ROOT)
        if (text.contains("wipe") || text.contains("factory") || text.contains("reset")) {
            findings += DeviceSecurityFinding(
                ruleId = "FACTORY_RESET",
                title = "调用 vdc 清空数据/恢复出厂",
                detail = "vdc $text 可能擦除加密数据或整机数据$identityNote。",
                severity = DeviceSecuritySeverity.CRITICAL,
            )
        } else if (text.contains("cryptfs") || text.contains("enablecrypto") || text.contains("mount")) {
            findings += DeviceSecurityFinding(
                ruleId = "STORAGE_CHANGE",
                title = "修改设备加密/挂载状态",
                detail = "vdc $text 会直接操作加密或挂载，错误参数可能导致数据无法读取$identityNote。",
                severity = DeviceSecuritySeverity.HIGH,
            )
        }
    }

    private fun inspectKill(command: String, args: List<String>, identityNote: String, findings: MutableList<DeviceSecurityFinding>) {
        val targets = args.filterNot { it.startsWith("-") }
        if (targets.isEmpty()) return
        val criticalTargets = setOf(
            "1", "init", "zygote", "zygote64", "system_server", "netd", "surfaceflinger", "servicemanager",
            "vold", "installd", "systemui", "com.android.systemui", "com.android.phone", "wificond",
        )
        val hit = targets.firstOrNull { target ->
            val t = target.lowercase(Locale.ROOT)
            t in criticalTargets || criticalTargets.any { t.contains(it) }
        }
        if (hit != null || args.any { it == "-1" }) {
            findings += DeviceSecurityFinding(
                ruleId = "CRITICAL_PROCESS_KILL",
                title = "终止核心系统进程",
                detail = "$command 目标是系统关键进程 ${hit ?: "全部进程"}$identityNote，会导致系统界面崩溃、断网或设备重启。",
                severity = DeviceSecuritySeverity.HIGH,
            )
        }
    }

    private fun inspectSysctl(args: List<String>, identityNote: String, findings: MutableList<DeviceSecurityFinding>) {
        val text = args.joinToString(" ").lowercase(Locale.ROOT)
        val writing = args.any { it == "-w" || it == "--write" || it.contains('=') }
        if (!writing) return
        val network = text.contains("net.") || text.contains("ip_forward") || text.contains("route")
        findings += DeviceSecurityFinding(
            ruleId = if (network) "NETWORK_SYSCTL" else "SYSTEM_SYSCTL",
            title = if (network) "修改内核网络参数" else "修改内核参数",
            detail = "sysctl $text 会改写内核运行参数${if (network) "，可能导致断网或路由异常" else ""}$identityNote。",
            severity = DeviceSecuritySeverity.HIGH,
        )
    }

    private fun inspectNetworkCommand(
        command: String,
        args: List<String>,
        identityNote: String,
        findings: MutableList<DeviceSecurityFinding>,
    ) {
        val text = args.joinToString(" ").lowercase(Locale.ROOT)
        val readOnly = when (command) {
            "ip" -> args.any { it in setOf("show", "list", "ls") } && args.none { mutationVerb.containsMatchIn(it) }
            "ifconfig" -> args.isEmpty() || args.all { it.startsWith("-") }
            "iptables", "ip6tables", "ebtables" -> args.any { it in setOf("-L", "--list", "-S", "--list-rules") } &&
                args.none { it in setOf("-F", "-A", "-I", "-D", "-P", "-N", "-X", "--flush", "--append", "--delete") }
            "iptables-restore", "ip6tables-restore" -> false
            "nft" -> args.firstOrNull()?.lowercase(Locale.ROOT) in setOf("list", "show")
            "tc" -> args.none { mutationVerb.containsMatchIn(it) }
            "iw" -> args.none { it.lowercase(Locale.ROOT) in setOf("set", "add", "del", "delete", "connect", "disconnect", "interface", "join", "leave", "start", "stop") }
            "iwconfig" -> args.none { it.lowercase(Locale.ROOT) in setOf("txpower", "essid", "mode", "channel", "key", "power", "commit") }
            "wpa_cli" -> args.isEmpty() || args.any { it.lowercase(Locale.ROOT) in setOf("status", "list_networks", "scan_results", "ping", "signal_poll") }
            "resolvconf" -> false
            else -> false
        }
        if (command == "ndc") {
            findings += DeviceSecurityFinding(
                ruleId = "NETWORK_COMMAND",
                title = "调用底层网络管理命令",
                detail = "ndc $text 会直接操作 netd，错误参数可能导致 DNS、路由或网络完全失效$identityNote。",
                severity = DeviceSecuritySeverity.HIGH,
            )
            return
        }
        if (readOnly || args.isEmpty()) return
        val mutating = when (command) {
            "ip" -> mutationVerb.containsMatchIn(text)
            "ifconfig" -> args.size >= 2 || text.contains("down") || text.contains("up")
            "iptables", "ip6tables", "ebtables", "iptables-restore", "ip6tables-restore" -> true
            "nft" -> mutationVerb.containsMatchIn(text)
            "tc" -> mutationVerb.containsMatchIn(text)
            "iw", "iwconfig", "wpa_cli", "resolvconf" -> true
            else -> true
        }
        if (mutating) {
            findings += DeviceSecurityFinding(
                ruleId = "NETWORK_COMMAND",
                title = "修改路由/防火墙/网络接口",
                detail = "$command $text 会改变路由、防火墙或网络接口配置$identityNote，可能导致手机无法上网。",
                severity = DeviceSecuritySeverity.HIGH,
            )
        }
    }

    private fun inspectPm(args: List<String>, identityNote: String, findings: MutableList<DeviceSecurityFinding>) {
        val sub = args.firstOrNull { !it.startsWith("-") }?.lowercase(Locale.ROOT) ?: return
        if (sub !in setOf("disable", "disable-user", "uninstall", "clear", "suspend", "hide", "enable", "enable-user", "unhide", "unsuspend")) return
        val packages = args.filter { it.contains('.') && !it.startsWith("/") && !it.startsWith("-") }
        val core = packages.firstOrNull(::isCoreSystemPackage) ?: packages.firstOrNull(::isSystemPackageName)
        if (core == null) return
        val critical = sub in setOf("disable", "disable-user", "uninstall", "clear", "suspend", "hide") && isCoreSystemPackage(core)
        findings += DeviceSecurityFinding(
            ruleId = if (critical) "CORE_SYSTEM_APP" else "SYSTEM_APP_CHANGE",
            title = if (critical) "卸载/停用/清空核心系统应用" else "修改系统应用状态",
            detail = "pm $sub $core 会改变系统应用状态${if (critical) "，可能导致桌面、网络、电话或系统设置异常甚至无法开机" else ""}$identityNote。",
            severity = if (critical) DeviceSecuritySeverity.CRITICAL else DeviceSecuritySeverity.HIGH,
        )
    }

    private fun inspectAm(args: List<String>, identityNote: String, findings: MutableList<DeviceSecurityFinding>) {
        val sub = args.firstOrNull { !it.startsWith("-") }?.lowercase(Locale.ROOT) ?: return
        val rest = args.joinToString(" ").lowercase(Locale.ROOT)
        if (rest.contains("master_clear") || rest.contains("factory_reset") || rest.contains("wipe")) {
            findings += DeviceSecurityFinding(
                ruleId = "FACTORY_RESET",
                title = "触发恢复出厂设置/清空设备",
                detail = "am $rest 会清空整机数据，且通常无法撤销$identityNote。",
                severity = DeviceSecuritySeverity.CRITICAL,
            )
            return
        }
        if (sub in setOf("force-stop", "kill", "kill-all", "crash", "restart")) {
            val packages = args.filter { it.contains('.') && !it.startsWith("-") }
            val core = packages.firstOrNull(::isCoreSystemPackage)
            if (core != null) {
                findings += DeviceSecurityFinding(
                    ruleId = "CORE_SYSTEM_APP",
                    title = "强停核心系统应用",
                    detail = "am $sub $core 可能让系统界面、网络或电话暂时失效$identityNote。",
                    severity = DeviceSecuritySeverity.HIGH,
                )
            } else if (sub == "kill-all" || sub == "crash") {
                findings += DeviceSecurityFinding(
                    ruleId = "SYSTEM_SERVICE",
                    title = "批量终止/崩溃应用进程",
                    detail = "am $sub 会影响系统进程稳定性。",
                    severity = DeviceSecuritySeverity.HIGH,
                )
            }
        }
    }

    private fun inspectContent(args: List<String>, identityNote: String, findings: MutableList<DeviceSecurityFinding>) {
        val sub = args.firstOrNull { !it.startsWith("-") }?.lowercase(Locale.ROOT) ?: return
        if (sub !in setOf("insert", "update", "delete")) return
        val text = args.joinToString(" ").lowercase(Locale.ROOT)
        if (text.contains("settings") || text.contains("secure") || text.contains("global")) {
            findings += DeviceSecurityFinding(
                ruleId = "SYSTEM_SETTINGS",
                title = "通过 ContentProvider 修改系统设置",
                detail = "content $sub 会绕过设置界面直接改写系统配置$identityNote。",
                severity = DeviceSecuritySeverity.HIGH,
            )
        }
    }

    private fun inspectDownload(command: String, args: List<String>, identityNote: String, findings: MutableList<DeviceSecurityFinding>) {
        val targets = mutableListOf<String>()
        var index = 0
        while (index < args.size) {
            val arg = args[index]
            when {
                command == "curl" && (arg == "-o" || arg == "--output") -> args.getOrNull(index + 1)?.let(targets::add)
                command == "wget" && (arg == "-O" || arg == "--output-document") -> args.getOrNull(index + 1)?.let(targets::add)
            }
            index++
        }
        for (target in targets) {
            val path = normalizePath(target)
            if (isNetworkConfigPath(path)) {
                findings += DeviceSecurityFinding(
                    ruleId = "NETWORK_CONFIG_FILE",
                    title = "下载覆盖 DNS/网络配置",
                    detail = "$command -o $path 会直接覆盖网络配置文件$identityNote。",
                    severity = DeviceSecuritySeverity.HIGH,
                )
            } else if (isProtectedSystemPath(path)) {
                findings += DeviceSecurityFinding(
                    ruleId = "SYSTEM_FILE_WRITE",
                    title = "下载写入系统关键目录",
                    detail = "$command -o $path 会写入系统关键路径$identityNote。",
                    severity = DeviceSecuritySeverity.HIGH,
                )
            }
        }
    }

    // ---------------------------------------------------------------- tokenization / paths

    private fun scriptAfterC(args: List<String>): String? {
        val index = args.indexOfFirst { token ->
            token == "-c" || token == "--command" ||
                (token.startsWith("-") && !token.startsWith("--") && token.length > 1 && token.contains('c'))
        }
        return if (index >= 0) args.getOrNull(index + 1)?.takeIf { it.isNotBlank() } else null
    }

    private fun stripLeadingPrefixes(input: List<String>): List<String>? {
        var tokens = input
        var guard = 0
        while (tokens.isNotEmpty() && guard++ < 12) {
            val token = tokens.first()
            when {
                ENV_ASSIGNMENT.matches(token) -> tokens = tokens.drop(1)
                token.substringAfterLast('/').lowercase(Locale.ROOT) in COMMAND_PREFIXES -> {
                    val prefix = token.substringAfterLast('/').lowercase(Locale.ROOT)
                    tokens = tokens.drop(1)
                    if (prefix == "timeout" && tokens.isNotEmpty() && !tokens.first().startsWith("-")) tokens = tokens.drop(1)
                    if (prefix == "nice" && tokens.firstOrNull() == "-n") tokens = tokens.drop(2)
                    if (prefix == "env") tokens = tokens.dropWhile { it.startsWith("-") || ENV_ASSIGNMENT.matches(it) }
                    continue
                }
                token.substringAfterLast('/').lowercase(Locale.ROOT) in setOf("busybox", "toybox") -> {
                    tokens = tokens.drop(1)
                    if (tokens.firstOrNull()?.startsWith("-") == true) tokens = tokens.drop(1)
                    continue
                }
                else -> return tokens
            }
        }
        return tokens.ifEmpty { null }
    }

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
                        token.append(command[i + 1]); i++; inToken = true
                    }
                    c == quote -> quote = null
                    else -> token.append(c)
                }
                inToken = true
            } else {
                when {
                    c == '\'' || c == '"' -> { quote = c; inToken = true }
                    c == '\\' -> {
                        if (i + 1 < command.length) { token.append(command[i + 1]); i++; inToken = true }
                    }
                    c == ';' || c == '\n' || c == '|' || c == '&' || c == '(' || c == ')' || c == '`' -> flushSegment()
                    c == ' ' || c == '\t' || c == '\r' -> flushToken()
                    c == '>' || c == '<' -> flushToken() // 不把重定向符号留在参数里；目标单独处理
                    else -> { token.append(c); inToken = true }
                }
            }
            i++
        }
        flushSegment()
        return segments
    }

    private fun stripQuotedContent(text: String): String {
        val out = StringBuilder(text.length)
        var quote: Char? = null
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (quote != null) {
                if (c == '\\' && quote == '"' && i + 1 < text.length) { i += 2; out.append(' '); continue }
                if (c == quote) quote = null
                out.append(' ')
            } else when (c) {
                '\'', '"' -> { quote = c; out.append(' ') }
                else -> out.append(c)
            }
            i++
        }
        return out.toString()
    }

    private fun redirectTargets(command: String): List<String> {
        val targets = mutableListOf<String>()
        var quote: Char? = null
        var i = 0
        while (i < command.length) {
            val c = command[i]
            if (quote != null) {
                if (c == '\\' && quote == '"' && i + 1 < command.length) { i += 2; continue }
                if (c == quote) quote = null
                i++
                continue
            }
            if (c == '\'' || c == '"') { quote = c; i++; continue }
            if (c == '>') {
                i++
                if (i < command.length && command[i] == '>') i++
                while (i < command.length && command[i].isWhitespace()) i++
                val start = i
                var q: Char? = null
                while (i < command.length) {
                    val ch = command[i]
                    if (q != null) {
                        if (ch == q) q = null
                        i++; continue
                    }
                    if (ch == '\'' || ch == '"') { q = ch; i++; continue }
                    if (ch.isWhitespace() || ch == ';' || ch == '&' || ch == '|' || ch == ')' || ch == '>') break
                    i++
                }
                val raw = command.substring(start, i).trim().trim('\'', '"')
                if (raw.isNotBlank() && !raw.startsWith("&")) targets += raw
                continue
            }
            i++
        }
        return targets
    }

    private fun resolvePath(rawPath: String, cwd: String): String {
        val trimmed = rawPath.trim()
        if (trimmed.isEmpty()) return ""
        if (trimmed.startsWith("/")) return normalizePath(trimmed)
        // 相对路径无法确认落在哪里时，用工具自带的 cwd 拼；没有 cwd 就按公共工作区处理，不误伤。
        if (cwd.isBlank()) return ""
        return normalizePath(cwd.trimEnd('/') + "/" + trimmed)
    }

    private fun normalizePath(raw: String): String {
        var path = raw.trim().trim('\'', '"')
        if (path.isEmpty()) return ""
        // 处理 /system/../etc、重复斜杠与尾部斜杠；纯词法归一，不访问文件系统。
        val parts = ArrayDeque<String>()
        val absolute = path.startsWith("/")
        for (part in path.split('/')) {
            when (part) {
                "", "." -> continue
                ".." -> if (parts.isNotEmpty()) parts.removeLast()
                else -> parts.addLast(part)
            }
        }
        path = (if (absolute) "/" else "") + parts.joinToString("/")
        if (path.isBlank()) path = if (absolute) "/" else path
        if (path.length > 1 && path.endsWith("/")) path = path.dropLast(1)
        return path
    }

    private fun isNetworkConfigPath(path: String): Boolean {
        if (path.isBlank()) return false
        val lower = path.lowercase(Locale.ROOT)
        return lower == "/etc/hosts" || lower == "/system/etc/hosts" ||
            lower == "/etc/resolv.conf" || lower == "/system/etc/resolv.conf" ||
            lower.startsWith("/data/misc/net") || lower.startsWith("/data/misc/dns") ||
            lower.startsWith("/data/misc/wifi") || lower.startsWith("/data/misc/ethernet") ||
            lower.startsWith("/data/misc/dhcp") || lower.startsWith("/data/misc/apexdata/com.android.resolv") ||
            lower.startsWith("/data/misc/apexdata/com.android.wifi") ||
            lower.startsWith("/etc/ppp") || lower.startsWith("/system/etc/ppp")
    }

    private fun isCriticalDeletePath(path: String): Boolean {
        if (path.isBlank()) return false
        val lower = path.lowercase(Locale.ROOT)
        if (lower == "/" || lower == "/*" || lower == "/system/*" || lower == "/data/*" || lower == "/sdcard/*" ||
            lower == "/storage/emulated/0/*" || lower == "~" || lower == "\$home" || lower == "\${home}"
        ) return true
        return lower in CRITICAL_DELETE_PATHS || CRITICAL_DELETE_PREFIXES.any { lower == it || lower.startsWith("$it/") }
    }

    private fun isProtectedSystemPath(path: String): Boolean {
        if (path.isBlank()) return false
        val lower = path.lowercase(Locale.ROOT)
        if (lower == "/data/local/tmp" || lower.startsWith("/data/local/tmp/")) return false
        if (lower.startsWith("/sdcard") || lower.startsWith("/storage/emulated") || lower.startsWith("/mnt/sdcard")) return false
        return PROTECTED_SYSTEM_PREFIXES.any { lower == it || lower.startsWith("$it/") } ||
            lower.startsWith("/init") || lower.startsWith("/dev/block")
    }

    private fun isNetworkSettingKey(key: String): Boolean {
        val k = key.lowercase(Locale.ROOT)
        return k in CRITICAL_NETWORK_SETTING_KEYS ||
            k.startsWith("private_dns") || k.startsWith("wifi_") || k.startsWith("mobile_data") ||
            k.startsWith("network_") || k.startsWith("captive_portal") || k.startsWith("always_on_vpn") ||
            k == "lockdown_vpn" || k.contains("dns") || k.contains("proxy")
    }

    private fun isHighRiskSettingKey(key: String): Boolean {
        val k = key.lowercase(Locale.ROOT)
        return k in HIGH_RISK_SETTING_KEYS ||
            k.startsWith("lockscreen.") || k.startsWith("lock_screen") ||
            k == "enabled_accessibility_services" || k == "accessibility_enabled" ||
            k == "enabled_notification_listeners" || k == "default_input_method" ||
            k == "enabled_input_methods" || k == "device_provisioned" ||
            k == "user_setup_complete" || k == "setup_wizard_has_run"
    }

    private fun isCoreSystemPackage(pkg: String): Boolean {
        val name = pkg.lowercase(Locale.ROOT)
        return name in CORE_SYSTEM_PACKAGES || CORE_SYSTEM_PREFIXES.any { name.startsWith(it) }
    }

    private fun isSystemPackageName(pkg: String): Boolean {
        val name = pkg.lowercase(Locale.ROOT)
        return name.startsWith("com.android.") || name.startsWith("com.google.android.") ||
            name.startsWith("com.qualcomm.") || name.startsWith("com.mediatek.") ||
            name.startsWith("com.miui.") || name.startsWith("com.samsung.") || name.startsWith("android")
    }

    // ---------------------------------------------------------------- rule tables

    private val CRITICAL_DELETE_PATHS = setOf(
        "/system", "/vendor", "/product", "/system_ext", "/odm", "/odm_dlkm", "/vendor_dlkm", "/system_dlkm",
        "/boot", "/init.rc", "/data", "/data/system", "/data/misc", "/data/adb", "/data/property",
        "/data/security", "/metadata", "/persist", "/sdcard", "/storage/emulated/0", "/dev/block",
    )
    private val CRITICAL_DELETE_PREFIXES = listOf(
        "/system", "/vendor", "/product", "/system_ext", "/odm", "/boot", "/dev/block",
        "/data/system", "/data/misc", "/data/adb", "/data/property", "/data/security", "/data/app",
        "/data/data/com.android.providers.settings", "/data/user_de/0/com.android.providers.settings",
        "/metadata", "/persist", "/mnt/vendor", "/mnt/product",
    )
    private val PROTECTED_SYSTEM_PREFIXES = listOf(
        "/system", "/vendor", "/product", "/system_ext", "/odm", "/odm_dlkm", "/vendor_dlkm", "/system_dlkm",
        "/boot", "/etc", "/proc", "/sys", "/dev", "/root", "/init.rc", "/init", "/apex", "/linkerconfig",
        "/data/system", "/data/misc", "/data/adb", "/data/property", "/data/security", "/data/app", "/data/vendor",
        "/data/data/com.android.providers.settings", "/data/data/com.android.networkstack", "/data/data/com.android.systemui",
        "/data/user/0/com.android.providers.settings", "/data/user/0/com.android.systemui",
        "/data/user_de/0/com.android.providers.settings", "/data/user_de/0/com.android.networkstack",
        "/data/user_de/0/com.android.systemui",
        "/metadata", "/persist", "/mnt/vendor", "/mnt/product",
    )

    private val CRITICAL_NETWORK_SETTING_KEYS = setOf(
        "private_dns_mode", "private_dns_specifier", "airplane_mode_on", "airplane_mode_radios",
        "wifi_on", "mobile_data", "data_roaming", "network_preference", "preferred_network_mode",
        "global_http_proxy_host", "global_http_proxy_port", "global_http_proxy_exclusion_list",
        "global_proxy_pac_url", "http_proxy", "https_proxy", "always_on_vpn_app", "always_on_vpn_lockdown",
        "lockdown_vpn", "captive_portal_mode", "captive_portal_http_url", "captive_portal_https_url",
        "captive_portal_fallback_url", "captive_portal_user_agent", "network_avoid_bad_wifi",
    )
    private val HIGH_RISK_SETTING_KEYS = setOf(
        "adb_enabled", "adb_wifi_enabled", "development_settings_enabled", "verifier_verify_adb_installs",
        "stay_on_while_plugged_in", "zen_mode", "low_power", "location_mode", "wifi_scan_always_enabled",
        "enabled_accessibility_services", "accessibility_enabled", "enabled_notification_listeners",
        "default_input_method", "enabled_input_methods", "device_provisioned", "user_setup_complete",
        "setup_wizard_has_run",
    )

    private val CORE_SYSTEM_PACKAGES = setOf(
        "android", "com.android.systemui", "com.android.settings", "com.android.phone",
        "com.android.server.telecom", "com.android.networkstack", "com.android.networkstack.permissionconfig",
        "com.android.providers.settings", "com.android.providers.telephony", "com.android.providers.media",
        "com.android.permissioncontroller", "com.android.packageinstaller", "com.android.shell",
        "com.android.bluetooth", "com.android.keychain", "com.android.launcher3",
        "com.google.android.gms", "com.google.android.gsf",
    )
    private val CORE_SYSTEM_PREFIXES = listOf(
        "com.android.launcher", "com.android.networkstack", "com.android.providers.settings",
        "com.android.providers.telephony", "com.android.systemui", "com.android.phone",
    )


    private val OPAQUE_EVAL = Regex("""\b(eval|source)\b""", RegexOption.IGNORE_CASE)
    private val DOWNLOAD_PIPE_SHELL = Regex("""\b(curl|wget)\b[^|\n]*\|\s*(sudo\s+)?(sh|bash|ash|zsh|dash|mksh|su)\b""", RegexOption.IGNORE_CASE)
    private val BASE64_DECODE = Regex("""\b(base64\s+(-d|--decode)|xxd\s+-r)\b""", RegexOption.IGNORE_CASE)
    private val PIPE_TO_SHELL = Regex("""\|\s*(sudo\s+)?(sh|bash|ash|zsh|dash|mksh)\b""", RegexOption.IGNORE_CASE)
    private val ENV_ASSIGNMENT = Regex("^[A-Za-z_][A-Za-z0-9_]*=.*")
    private val COMMAND_PREFIXES = setOf("sudo", "env", "nohup", "time", "nice", "command", "exec", "stdbuf", "timeout", "setsid")
    private val SHELL_COMMANDS = setOf("sh", "bash", "ash", "zsh", "dash", "mksh")
    private val BLOCK_DEVICE_COMMANDS = setOf(
        "mke2fs", "wipefs", "fdisk", "parted", "sgdisk", "gdisk", "mkdosfs", "mkntfs", "format",
        "tune2fs", "resize2fs", "mkswap", "cryptsetup",
    )
    private val INTERPRETERS = setOf("python", "python3", "perl", "ruby", "node", "nodejs", "php", "lua", "awk", "tclsh")
    private val bootModePattern = Regex("""\b(bootloader|recovery|edl|download|fastboot|sideload|wipe)\b""")
    private val mutationVerb = Regex("""\b(add|del|delete|change|replace|flush|set|down|up|append|insert|new|destroy)\b""")
    private val networkMutationPattern = Regex("""\b(enable|disable|set-|add-|remove-|forget-|connect|disconnect|start|stop|reconnect|reset|set\b|put\b|delete\b|airplane)\b""")
    private val INVISIBLE_UNICODE = Regex("""[\u200B-\u200F\u202A-\u202E\u2060-\u206F\uFEFF]""")
    private val DANGEROUS_ENV_ASSIGNMENT = Regex("""\b(LD_PRELOAD|LD_LIBRARY_PATH|IFS|BASH_ENV|ENV|SHELLOPTS|PROMPT_COMMAND|GIT_SSH_COMMAND)\s*=""", RegexOption.IGNORE_CASE)
    private val DANGEROUS_INLINE_PATTERN = Regex(
        """(settings\s+(put|delete|reset)|private_dns|/etc/hosts|resolv\.conf|iptables|ip6tables|\bndc\s|setprop|resetprop|\bmount\s|/system|/vendor|/boot|/dev/block|rm\s+-[a-z]*[rf]|pm\s+(disable|uninstall|clear)|locksettings|magisk|cmd\s+(wifi|connectivity|package|activity|overlay|lock_settings)|dd\s+of=/dev|sysctl|reboot)""",
        RegexOption.IGNORE_CASE,
    )
}
