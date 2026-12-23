package io.github.mangi.eta.debug

import android.app.Activity
import android.os.Bundle
import android.os.SystemClock
import io.github.mangi.eta.agent.adb.AdbAccess
import io.github.mangi.eta.agent.device.AdbPrivilegedCommandChannel
import io.github.mangi.eta.agent.device.BoundedRootCommandExecutor
import io.github.mangi.eta.agent.device.DeviceToolContract
import io.github.mangi.eta.agent.device.RootAccess
import io.github.mangi.eta.agent.tool.device.AgentStructuredDeviceTools
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.DeviceLocalTime
import java.io.File
import java.time.Instant
import org.json.JSONObject

/**
 * 系统管理写路径探针：在 App 进程内按工具路由真跑 set_setting / app_state_control / get_logcat。
 *
 * 为什么必须开这个口子：PC 侧 adb 已经量出「保护设置能写」「第三方能冻结、预装应用被拒」
 * 「停止后进程被杀又被拉起」，但工具是在 Eta 自己的 adb 通道里跑的——通道、错误分流与读回
 * 都是另一段代码。只有走 `AgentStructuredDeviceTools.execute`，才能证明模型那一轮拿到的是同一结论。
 *
 * 只写结构性字段：设置键是探针自造的，值也是合成的；日志只记条数不落正文；应用固定用预装打印服务
 * （不是他正在看的前台应用），跑完 `pm default-state` 还原并回读。
 *
 * am start --display 63 -n io.github.mangi.eta.dev/io.github.mangi.eta.debug.SystemManagementProbeActivity
 * 读数：run-as io.github.mangi.eta.dev cat files/system-management-probe.txt
 */
class SystemManagementProbeActivity : Activity() {

    /** 第三方那一档的目标包：自带空白包已卸载时，用 `--es third_party_package <pkg>` 现场指定一个可还原的第三方应用。 */
    private val thirdPartyPackage: String
        get() = intent?.getStringExtra(EXTRA_THIRD_PARTY).takeUnless { it.isNullOrEmpty() } ?: DEFAULT_THIRD_PARTY_PACKAGE

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Thread {
            val lines = runCatching { probe() }
                .getOrElse { listOf("probe_failed=${it.javaClass.simpleName}:${it.message}") }
            runCatching { File(filesDir, OUT_FILE).writeText(lines.joinToString("\n") + "\n") }
            runOnUiThread { finish() }
        }.start()
    }

    private fun probe(): List<String> = BoundedRootCommandExecutor(
        AndroidAgentLogger,
        rootAvailable = { RootAccess.isGranted },
        channel = AdbPrivilegedCommandChannel,
    ).use { executor ->
        val tools = AgentStructuredDeviceTools(this, AndroidAgentLogger, executor, { true }, { false })
        val key = "eta_sysmgmt_probe_${System.currentTimeMillis()}"
        val out = mutableListOf(
            "channel=${AdbPrivilegedCommandChannel.name} adb=${AdbAccess.isEnabled}" +
                " root=${runCatching { RootAccess.isGranted }.getOrNull()} uid=${android.os.Process.myUid()}" +
                " system_pkg=$SYSTEM_PACKAGE installed=${installed(SYSTEM_PACKAGE)}",
        )
        try {
            out += guarded("setting") { settingCase(tools, key) }
            out += guarded("freeze") { freezeCase(tools) }
            out += guarded("suspend") { suspendCase(tools, executor) }
            out += guarded("background") { backgroundCase(tools) }
            out += guarded("force_stop") { forceStopCase(tools, executor) }
            out += guarded("logcat") { logcatCase(tools) }
            out += guarded("logcat_deep") { logcatDeepCase(tools) }
        } finally {
            out += guarded("restore") { restore(executor, key) }
        }
        out
    }

    private fun settingCase(tools: AgentStructuredDeviceTools, key: String): List<String> {
        val value = "probe-$key"
        val started = SystemClock.elapsedRealtime()
        val written = call(tools, "set_setting", JSONObject().put("namespace", "secure").put("key", key).put("value", value))
            ?: return listOf("setting route returned nothing")
        val elapsed = SystemClock.elapsedRealtime() - started
        val read = call(tools, "get_setting", JSONObject().put("namespace", "secure").put("key", key))
        return listOf(
            "setting_write ok=${written.opt("ok")} verified=${written.opt("verified")} changed=${written.opt("changed")}" +
                " command_accepted=${written.opt("command_accepted")} code=${written.optString("code", "-")} elapsed_ms=$elapsed",
            "setting_readback ok=${read?.opt("ok")} equals=${read?.optString("value") == value}" +
                " code=${read?.optString("code", "-")}",
            "setting_key=$key",
        )
    }

    private fun freezeCase(tools: AgentStructuredDeviceTools): List<String> {
        if (!installed(SYSTEM_PACKAGE)) return listOf("freeze skipped(no $SYSTEM_PACKAGE)")
        val result = call(tools, "app_state_control", JSONObject().put("package_name", SYSTEM_PACKAGE).put("action", "freeze"))
            ?: return listOf("freeze route returned nothing")
        return listOf(
            "freeze_system ok=${result.opt("ok")} verified=${result.opt("verified")}" +
                " command_accepted=${result.opt("command_accepted")} code=${result.optString("code", "-")}" +
                " system_app=${result.opt("system_app")} before=${result.opt("before")} after=${result.opt("after")}" +
                " state_field=${result.optString("state_field")}" +
                " message_mentions_force_stop=${result.optString("message").contains("force_stop")}",
        )
    }

    private fun forceStopCase(
        tools: AgentStructuredDeviceTools,
        executor: BoundedRootCommandExecutor,
    ): List<String> {
        if (!installed(SYSTEM_PACKAGE)) return listOf("force_stop skipped(no $SYSTEM_PACKAGE)")
        val beforePid = pidof(executor)
        val result = call(tools, "app_state_control", JSONObject().put("package_name", SYSTEM_PACKAGE).put("action", "force_stop"))
            ?: return listOf("force_stop route returned nothing")
        val afterPid = pidof(executor)
        return listOf(
            "force_stop pid_before=$beforePid pid_after=$afterPid ok=${result.opt("ok")}" +
                " verified=${result.opt("verified")} command_accepted=${result.opt("command_accepted")}" +
                " code=${result.optString("code", "-")} before=${result.opt("before")} after=${result.opt("after")}" +
                " state_field=${result.optString("state_field")}",
            "force_stop_evidence process_killed=${result.opt("process_killed")} killed_pid=${result.opt("killed_pid")}" +
                " killed_at=${result.opt("killed_at")} running_pids=${result.opt("running_pids")}" +
                " vivo_stopped=${result.opt("vivo_stopped")} message_chars=${result.optString("message").length}",
        )
    }

    private fun logcatCase(tools: AgentStructuredDeviceTools): List<String> {
        val sample = call(tools, "get_logcat",
            JSONObject().put("max_lines", 10).put("scan_lines", 400).put("buffer", "main"))
        // 反向对照：过滤条件钉死一个不存在的 tag，必须回“样本读得到、只是没命中”，不是“设备没日志”。
        val absent = call(tools, "get_logcat",
            JSONObject().put("tag", "NoSuchTagEta").put("max_lines", 5).put("scan_lines", 200).put("buffer", "main"))
        return listOf(
            "logcat_sample ok=${sample?.opt("ok")} count=${sample?.opt("count")} scanned=${sample?.opt("scanned_lines")}" +
                " matched=${sample?.opt("matched_lines")} code=${sample?.optString("code", "-")}" +
                " truncated=${sample?.opt("truncated")} has_more=${sample?.opt("has_more")}",
            "logcat_absent_tag ok=${absent?.opt("ok")} count=${absent?.opt("count")}" +
                " matched=${absent?.opt("matched_lines")} code=${absent?.optString("code", "-")}" +
                " complete_within_scan=${absent?.opt("complete_within_scan")}",
        )
    }

    private fun logcatDeepCase(tools: AgentStructuredDeviceTools): List<String> {
        val since = DeviceLocalTime.of(Instant.now().minusSeconds(600))
        // 深捞：时间窗 + 排除高频刷屏源 + 缓冲统计；只回结构性计数，不落日志正文。
        val deep = call(tools, "get_logcat", JSONObject()
            .put("since", since).put("scan_lines", 5000).put("max_lines", 5)
            .put("buffer", "main").put("stats", true).put("exclude_tags", "System.err"))
            ?: return listOf("logcat_deep route returned nothing")
        val out = mutableListOf(
            "logcat_deep ok=${deep.opt("ok")} mode=${deep.optString("capture_mode")} since=${deep.optString("since")} " +
                "scanned=${deep.opt("scanned_lines")} matched=${deep.opt("matched_lines")} excluded=${deep.opt("excluded_lines")} " +
                "count=${deep.opt("count")} byte_capped=${deep.opt("capture_byte_capped")} truncated=${deep.opt("truncated")} " +
                "has_more=${deep.opt("has_more")} next=${deep.opt("next_offset_lines")} " +
                "complete=${deep.opt("complete_within_scan")} scan_start=${deep.optString("scan_start")} " +
                "scan_end=${deep.optString("scan_end")} stats_lines=${deep.optJSONArray("buffer_stats")?.length() ?: -1} " +
                "code=${deep.optString("code", "-")}",
        )
        if (deep.optBoolean("has_more") && deep.has("next_offset_lines")) {
            val second = call(tools, "get_logcat", JSONObject()
                .put("since", since).put("scan_lines", 5000).put("max_lines", 5)
                .put("buffer", "main").put("exclude_tags", "System.err")
                .put("offset_lines", deep.optInt("next_offset_lines")))
            out += "logcat_deep_page2 ok=${second?.opt("ok")} offset=${second?.opt("offset_lines")} " +
                "count=${second?.opt("count")} has_more=${second?.opt("has_more")} " +
                "code=${second?.optString("code", "-")}"
        }
        val mine = call(tools, "get_logcat", JSONObject()
            .put("uid", android.os.Process.myUid()).put("scan_lines", 2000).put("max_lines", 5)
            .put("buffer", "main"))
        out += "logcat_uid ok=${mine?.opt("ok")} uid=${mine?.opt("uid")} scanned=${mine?.opt("scanned_lines")} " +
            "matched=${mine?.opt("matched_lines")} count=${mine?.opt("count")} code=${mine?.optString("code", "-")}"
        return out
    }

    /**
     * 挂起：预装包必须被预检挡掉（一条命令都不发），第三方包必须真能挂上再解掉。
     *
     * 读回走 `dumpsys package` 的本用户那一行：本机实测 `pm suspend` 之后 App 侧的
     * `ApplicationInfo.FLAG_SUSPENDED` 仍是 0，用 flags 读永远只能报「未确认」。
     * 所以这一格要看的不是命令发没发，而是 before/after 有没有跟着系统账一起翻。
     */
    private fun suspendCase(
        tools: AgentStructuredDeviceTools,
        executor: BoundedRootCommandExecutor,
    ): List<String> {
        val system = call(tools, "app_state_control", JSONObject().put("package_name", SYSTEM_PACKAGE).put("action", "suspend"))
        val lines = mutableListOf(
            "suspend_system ok=${system?.opt("ok")} code=${system?.optString("code", "-")} system_app=${system?.opt("system_app")}" +
                " command_sent=${system?.has("command_accepted") == true && system.opt("command_accepted") != null}" +
                " message_mentions_background=${system?.optString("message")?.contains("restrict_background")}",
        )
        if (!installed(thirdPartyPackage)) {
            lines += "suspend_third skipped(no $thirdPartyPackage)"
            return lines
        }
        val suspended = call(tools, "app_state_control", JSONObject().put("package_name", thirdPartyPackage).put("action", "suspend"))
        // 工具的读回就是这一位，先把原始 flags 抄下来；再看系统自己那行账，两路不一致就是读法有问题。
        val flagsAfterSuspend = appFlags(thirdPartyPackage)
        // 独立于工具的同源读回：工具的 after 必须和这一眼一致，否则就是解析自己骗了自己。
        val ledgerAfterSuspend = ledgerSuspended(executor, thirdPartyPackage)
        val unsuspended = call(tools, "app_state_control", JSONObject().put("package_name", thirdPartyPackage).put("action", "unsuspend"))
        val flagsAfterUnsuspend = appFlags(thirdPartyPackage)
        val ledgerAfterUnsuspend = ledgerSuspended(executor, thirdPartyPackage)
        val confirm = call(tools, "app_state_control", JSONObject().put("package_name", thirdPartyPackage).put("action", "unsuspend"))
        lines += "suspend_third ok=${suspended?.opt("ok")} verified=${suspended?.opt("verified")} changed=${suspended?.opt("changed")}" +
            " before=${suspended?.opt("before")} after=${suspended?.opt("after")} field=${suspended?.optString("state_field")}" +
            " flags_after_suspend=$flagsAfterSuspend ledger_after_suspend=$ledgerAfterSuspend code=${suspended?.optString("code", "-")}"
        lines += "unsuspend_third ok=${unsuspended?.opt("ok")} before=${unsuspended?.opt("before")}" +
            " after=${unsuspended?.opt("after")} flags_after_unsuspend=$flagsAfterUnsuspend" +
            " ledger_after_unsuspend=$ledgerAfterUnsuspend" +
            " code=${unsuspended?.optString("code", "-")}"
        // 再发一次解挂：状态已经是未挂起，读回必须仍是未挂起，用来排除"读回永远返回同一个值"的假绿。
        lines += "unsuspend_again ok=${confirm?.opt("ok")} before=${confirm?.opt("before")} after=${confirm?.opt("after")}" +
            " changed=${confirm?.opt("changed")} code=${confirm?.optString("code", "-")}"
        return lines
    }

    /** 后台运行权限：唯一实测对预装应用也有效的一条。这里只动打印服务，跑完在 restore 段写回 default 并读回。 */
    private fun backgroundCase(tools: AgentStructuredDeviceTools): List<String> {
        if (!installed(SYSTEM_PACKAGE)) return listOf("background skipped(no $SYSTEM_PACKAGE)")
        val restrict = call(tools, "app_state_control", JSONObject().put("package_name", SYSTEM_PACKAGE).put("action", "restrict_background"))
        val allow = call(tools, "app_state_control", JSONObject().put("package_name", SYSTEM_PACKAGE).put("action", "allow_background"))
        return listOf(
            "background_restrict ok=${restrict?.opt("ok")} verified=${restrict?.opt("verified")}" +
                " before=${restrict?.opt("before")} after=${restrict?.opt("after")} expected=${restrict?.opt("expected")}" +
                " field=${restrict?.optString("state_field")} op=${restrict?.optString("operation")}" +
                " code=${restrict?.optString("code", "-")}",
            "background_allow ok=${allow?.opt("ok")} before=${allow?.opt("before")} after=${allow?.opt("after")}" +
                " code=${allow?.optString("code", "-")}",
        )
    }

    private fun restore(executor: BoundedRootCommandExecutor, key: String): List<String> {
        val deleted = executor.execute("settings --user 0 delete secure ${DeviceToolContract.quote(key)}")
        val remaining = executor.execute("settings --user 0 get secure ${DeviceToolContract.quote(key)}")
        val defaultState = executor.execute("pm default-state --user 0 ${DeviceToolContract.quote(SYSTEM_PACKAGE)}")
        val unsuspend = executor.execute("pm unsuspend --user 0 ${DeviceToolContract.quote(thirdPartyPackage)}")
        // 后台运行权限回到出厂判定档（default），并同源读回一次：只报"我发过还原命令"不算还原。
        val appOpsReset = executor.execute(
            "cmd appops set --user 0 ${DeviceToolContract.quote(SYSTEM_PACKAGE)} RUN_ANY_IN_BACKGROUND default",
        )
        val appOpsNow = executor.execute(
            "cmd appops get --user 0 ${DeviceToolContract.quote(SYSTEM_PACKAGE)} RUN_ANY_IN_BACKGROUND",
        )
        val suspendedNow = executor.execute(
            "dumpsys package ${DeviceToolContract.quote(thirdPartyPackage)} | sed -n '/User 0:/p'",
        )
        val state = executor.execute("dumpsys package ${DeviceToolContract.quote(SYSTEM_PACKAGE)} | sed -n '/User 0:/p'")
        return listOf(
            "restore_setting delete_ok=${deleted.ok} remain=${remaining.stdout.trim().ifEmpty { "-" }}",
            "restore_app default_state_ok=${defaultState.ok} rc=${defaultState.exitCode} pid=${pidof(executor)}",
            "restore_unsuspend ok=${unsuspend.ok} rc=${unsuspend.exitCode} probe_state_line=${suspendedNow.stdout.trim().ifEmpty { "-" }}" +
                " probe_flags=${appFlags(thirdPartyPackage)}",
            "restore_appops reset_ok=${appOpsReset.ok} readback=${appOpsNow.stdout.trim().ifEmpty { "-" }}",
            "restore_app_state ${state.stdout.trim().ifEmpty { "-" }}",
        )
    }

    private fun installed(packageName: String): Boolean = runCatching {
        packageManager.getApplicationInfo(packageName, android.content.pm.PackageManager.ApplicationInfoFlags.of(0L))
    }.isSuccess

    /**
     * 应用侧 binder 读回的原始 flags，外加第 30 位与第 14 位各自的值。
     *
     * 只做记录、不做判断：源码那行是 `flag(packageUserState.isSuspended(), 1073741824)`，
     * 挂起到底写在哪一位、有没有写，拿这一眼十六进制对着它算，别再靠我记的常数。
     */
    private fun appFlags(packageName: String): String = runCatching {
        packageManager.getApplicationInfo(packageName, android.content.pm.PackageManager.ApplicationInfoFlags.of(0L)).flags
    }.map { "0x" + Integer.toHexString(it) + "(bit30=" + ((it ushr 30) and 1) + ",bit14=" + ((it ushr 14) and 1) + ")" }
        .getOrElse { "unreadable:${it.javaClass.simpleName}" }

    /** 不走工具的同源读回：只取系统那行里的 suspended 值，用来核对工具的 before/after 不是自己算出来的。 */
    private fun ledgerSuspended(executor: BoundedRootCommandExecutor, packageName: String): String =
        executor.execute("dumpsys package ${DeviceToolContract.quote(packageName)} | sed -n '/User 0:/p'")
            .stdout.substringAfter("suspended=", "-")
            .take(5)
            .ifEmpty { "-" }

    private fun pidof(executor: BoundedRootCommandExecutor): String {
        val result = executor.execute("pidof ${DeviceToolContract.quote(SYSTEM_PACKAGE)}")
        return when {
            result.exitCode == 0 -> result.stdout.trim().ifEmpty { "-" }
            result.exitCode == 1 && !result.timedOut -> "-"
            else -> "unreadable:${result.exitCode}"
        }
    }

    private fun guarded(label: String, block: () -> List<String>): List<String> =
        runCatching(block).getOrElse { listOf("$label failed=${it.javaClass.simpleName}:${it.message}") }

    private fun call(tools: AgentStructuredDeviceTools, name: String, args: JSONObject): JSONObject? =
        runCatching { tools.execute(name, JSONObject(args.toString()))?.content }
            .getOrNull()?.let { runCatching { JSONObject(it) }.getOrNull() }

    private companion object {
        const val OUT_FILE = "system-management-probe.txt"

        /** 预装打印服务：不是他正在看的前台应用；冻结被拒、停止后又被拉起都在它身上实测过。 */
        const val SYSTEM_PACKAGE = "com.android.bips"

        /** 自己造的空白包（自建的测试用空白包）：第三方包这一档默认用它，它不在时用 intent 现场换一个。 */
        const val DEFAULT_THIRD_PARTY_PACKAGE = "com.example.eta.suspendprobe"
        const val EXTRA_THIRD_PARTY = "third_party_package"
    }
}