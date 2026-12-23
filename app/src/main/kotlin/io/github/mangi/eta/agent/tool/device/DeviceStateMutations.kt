package io.github.mangi.eta.agent.tool.device

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.wifi.WifiManager
import io.github.mangi.eta.agent.device.BoundedRootCommandExecutor
import io.github.mangi.eta.agent.device.DeviceToolContract
import io.github.mangi.eta.core.DeviceLocalTime
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import io.github.mangi.eta.core.AgentLogger
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject
import io.github.mangi.eta.agent.tool.VolumeWrite

/** 系统写操作与读回验证共用同一用户和同一状态口径。 */
internal class DeviceStateMutations(
    private val context: Context,
    private val logger: AgentLogger? = null,
    private val executeRoot: (String) -> BoundedRootCommandExecutor.Result,
) {
    fun setSetting(args: JSONObject): String {
        val userId = DeviceToolContract.appUserId(context)
        DeviceToolContract.userScopeError(args, userId)?.let { return it.toString() }
        val namespace = args.optString("namespace").lowercase(Locale.ROOT)
        val key = args.optString("key")
        if (!DeviceToolContract.validSetting(namespace, key)) return invalid("设置命名空间或键格式无效")
        val value = args.optString("value")
        if (!args.has("value") || value.length > 2_000) return invalid("必须提供不超过 2000 字的设置值")
        val readCommand = "settings --user $userId get ${DeviceToolContract.quote(namespace)} ${DeviceToolContract.quote(key)}"
        val before = readSetting(readCommand)
        val result = executeRoot("settings --user $userId put ${DeviceToolContract.quote(namespace)} " +
            "${DeviceToolContract.quote(key)} ${DeviceToolContract.quote(value)}")
        val after = readSetting(readCommand)
        if (namespace == "system" && key in ROTATION_LOG_KEYS) {
            logger?.info(
                "Agent device mutation action=set_setting namespace=$namespace key=$key " +
                    "before=${before ?: "null"} after=${after ?: "null"} expected=$value ok=${result.ok}"
            )
        }
        return mutation("set_setting", userId, if (namespace == "global") "device" else "app_user", before, after, value, result)
            .put("namespace", namespace).put("key", key).toString()
    }

    fun setDeviceState(args: JSONObject): String {
        val userId = DeviceToolContract.appUserId(context)
        DeviceToolContract.userScopeError(args, userId)?.let { return it.toString() }
        val target = args.optString("target").lowercase(Locale.ROOT)
        val enabled = args.opt("enabled") as? Boolean ?: return invalid("enabled 必须是布尔值")
        if (target !in setOf("wifi", "bluetooth")) {
            return SystemStateControls(context, logger, executeRoot).set(target, enabled).toString()
        }
        val command = when (target) {
            "wifi" -> "cmd wifi set-wifi-enabled ${if (enabled) "enabled" else "disabled"}"
            "bluetooth" -> "cmd bluetooth_manager ${if (enabled) "enable" else "disable"}"
            else -> return invalid("不支持的设备状态")
        }
        val before = readDeviceState(target)
        val result = executeRoot(command)
        val after = readDeviceState(target)
        return mutation("set_device_state", userId, "device", before, after, enabled, result)
            .put("target", target).toString()
    }

    fun appStateControl(args: JSONObject): String {
        val userId = DeviceToolContract.appUserId(context)
        DeviceToolContract.userScopeError(args, userId)?.let { return it.toString() }
        val packageName = args.optString("package_name")
        if (packageName == "android" || !DeviceToolContract.validPackageName(packageName)) {
            return DeviceToolContract.failure("INVALID_PACKAGE", "包名格式无效").toString()
        }
        val action = args.optString("action").lowercase(Locale.ROOT)
        // 预装应用在 Android 17 的 adb shell 身份下必被 PackageManagerService 拒绝（本机实测原文 no root permission）。
        // 这条已经明确放弃：不再发注定失败的冻结命令，直接说清边界，把模型引到仍然有效的 force_stop。
        if (action == "freeze" && isSystemPackage(packageName)) {
            return DeviceToolContract.failure(
                "SYSTEM_APP_FREEZE_UNSUPPORTED",
                "预装系统应用不支持冻结：当前执行身份发出的该操作由系统拒绝，重复执行结果不变；停止运行请使用 force_stop。",
            ).put("package_name", packageName).put("action", action).put("system_app", true).toString()
        }
        // 挂起与冻结是同一条门（都是 PackageManagerService 拒绝预装包，本机实测原文同样是 no root permission），
        // 但能压住预装后台的其实是下面那条后台运行权限，所以这里把模型直接引到那条，而不是让它再试一次。
        if (action == "suspend" && isSystemPackage(packageName)) {
            return DeviceToolContract.failure(
                "SYSTEM_APP_SUSPEND_UNSUPPORTED",
                "预装系统应用不支持挂起：当前执行身份发出的该操作由系统拒绝，重复执行结果不变；" +
                    "限制后台运行请使用 restrict_background（对预装应用同样生效），停止运行请使用 force_stop。",
            ).put("package_name", packageName).put("action", action).put("system_app", true).toString()
        }
        if (action == "restrict_background" || action == "allow_background") {
            return backgroundControl(packageName, userId, action)
        }
        val command = when (action) {
            "force_stop" -> "am force-stop --user $userId ${DeviceToolContract.quote(packageName)}"
            "freeze" -> "pm disable-user --user $userId ${DeviceToolContract.quote(packageName)}"
            "unfreeze" -> "pm enable --user $userId ${DeviceToolContract.quote(packageName)}"
            "suspend" -> "pm suspend --user $userId ${DeviceToolContract.quote(packageName)}"
            "unsuspend" -> "pm unsuspend --user $userId ${DeviceToolContract.quote(packageName)}"
            else -> return invalid("不支持的应用状态动作")
        }
        val suspendedAction = action == "suspend" || action == "unsuspend"
        val before = readApplicationState(packageName, action)
            ?: return DeviceToolContract.failure(
                "APP_STATE_UNAVAILABLE",
                if (suspendedAction) "该应用在当前用户的挂起状态读取失败：可能未安装、对 Eta 不可见，或查询被系统拒绝；本次未执行任何修改"
                else "该应用在当前用户的状态读取失败：可能未安装、对 Eta 不可见，或查询被系统拒绝；本次未执行任何修改",
            ).put("user_id", userId).toString()
        val startedAt = System.currentTimeMillis()
        val result = executeRoot(command)
        val after = readApplicationState(packageName, action)
        val report = mutation(
            "app_state_control", userId, "app_user", before, after,
            // 期望的读回值：冻结与解除挂起的目标是 false，其余是 true。
            action != "freeze" && action != "unsuspend", result,
        )
            .put("package_name", packageName).put("action", action)
            .put("state_field", if (action == "force_stop") "stopped" else if (suspendedAction) "suspended" else "enabled")
        // stopped 位读回 false 有两种事故：请求被系统忽略，或进程被杀后又被常驻/绑定服务拉起。
        // 只有系统自己的退出账能区分，所以把证据一并交回，而不是笼统报“未确认”。
        if (action == "force_stop" && result.ok && after == false) {
            forceStopEvidence(packageName, userId, startedAt)?.let { evidence ->
                val running = evidence.runningPids
                report.put("process_killed", true)
                    .put("killed_pid", evidence.pid)
                    .put("killed_at", evidence.atLocal)
                    .put("running_pids", running?.let { JSONArray(it) } ?: JSONObject.NULL)
                    .put("vivo_stopped", evidence.vivoStopped ?: JSONObject.NULL)
                    .put("code", if (!running.isNullOrEmpty()) "PROCESS_KILLED_THEN_RESTARTED" else "PROCESS_KILLED_NOT_STOPPED")
                    .put("message", forceStopMessage(evidence))
            }
        }
        return report.toString()
    }

    private fun isSystemPackage(packageName: String): Boolean = try {
        val flags = context.packageManager.getApplicationInfo(packageName, PackageManager.ApplicationInfoFlags.of(0L)).flags
        flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
    } catch (_: PackageManager.NameNotFoundException) {
        false
    } catch (_: SecurityException) {
        false
    }

    /**
     * 用 `dumpsys activity exit-info` 证明这次停止真的杀过进程，再用 `pidof` 说明它现在是否又起来了。
     *
     * 证据只认系统写的退出账：`reason=10 (USER REQUESTED)` + `subreason=21 (FORCE STOP)`，且时间必须落在
     * 本工具刚发出的那条命令附近。更早的 FORCE STOP 记录不能拿来冒充这一次；没有就返回 null，
     * 让调用方保持“未确认”。
     */
    private fun forceStopEvidence(
        packageName: String,
        userId: Int,
        since: Long,
    ): ForceStop? {
        val dump = executeRoot("dumpsys activity exit-info ${DeviceToolContract.quote(packageName)}")
        if (!dump.ok) return null
        val killed = newestForceStop(
            dump.stdout, packageName, userId,
            since - EXIT_CLOCK_SLACK_MS, System.currentTimeMillis() + EXIT_CLOCK_SLACK_MS,
        ) ?: return null
        val pidof = executeRoot("pidof ${DeviceToolContract.quote(packageName)}")
        val running = when {
            // 读不到就交 null，绝不把"没查到"讲成"没有进程"。
            pidof.timedOut -> null
            pidof.exitCode == 0 -> pidof.stdout.split(WHITESPACE).mapNotNull(String::toIntOrNull).distinct().ifEmpty { null }
            pidof.exitCode == 1 -> emptyList()
            else -> null
        }
        // 只有"进程已经不在了、stopped 却没置位"这一种形状需要归因，才多花一次系统账读取。
        val vivoStopped = if (running != null && running.isEmpty()) readVivoStopped(packageName, userId) else null
        return ForceStop(killed.pid, DeviceLocalTime.of(killed.atMillis, DeviceLocalTime.Unit.MILLISECONDS), running, vivoStopped)
    }

    private fun newestForceStop(
        dump: String,
        packageName: String,
        userId: Int,
        notBefore: Long,
        notAfter: Long,
    ): Killed? {
        var newest: Killed? = null
        dump.split("ApplicationExitInfo #").drop(1).forEach { record ->
            val timestamp = EXIT_TIMESTAMP.find(record) ?: return@forEach
            val reason = EXIT_REASON.find(record) ?: return@forEach
            if (timestamp.groupValues[3].toIntOrNull() != userId) return@forEach
            if (reason.groupValues[1] != packageName) return@forEach
            if (reason.groupValues[2].toIntOrNull() != 10 || reason.groupValues[3].toIntOrNull() != 21) return@forEach
            val at = runCatching {
                LocalDateTime.parse(timestamp.groupValues[1], EXIT_TIME)
                    .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
            }.getOrNull() ?: return@forEach
            if (at !in notBefore..notAfter) return@forEach
            if (newest == null || at > newest.atMillis) {
                newest = Killed(timestamp.groupValues[2].toIntOrNull() ?: return@forEach, at)
            }
        }
        return newest
    }

    private fun forceStopMessage(evidence: ForceStop): String = when {
        evidence.runningPids == null ->
            "停止命令已执行；系统退出记录显示进程 ${evidence.pid} 于 ${evidence.atLocal} 结束。" +
                "当前进程状态本次读取失败，系统停止标记（stopped）未变化。" +
                "结果未确认：先读取一次当前状态再决定后续操作，不要直接重复执行停止。"
        evidence.runningPids.isNotEmpty() ->
            "停止命令已执行；系统退出记录显示进程 ${evidence.pid} 于 ${evidence.atLocal} 结束，" +
                "该应用随后重新启动（当前进程 ${evidence.runningPids.joinToString()}），系统停止标记（stopped）未变化。" +
                "该现象与该应用存在常驻服务或被其他应用绑定相符；重复执行停止不改变结果。" +
                "第三方应用使用冻结（freeze）或挂起（suspend）；预装系统应用两者均不可用，只能限制后台运行（restrict_background）。"
        else ->
            "停止命令已执行；系统退出记录显示进程 ${evidence.pid} 于 ${evidence.atLocal} 结束，" +
                "当前无该应用进程，系统停止标记（stopped）未变化。" + vivoStoppedNote(evidence.vivoStopped)
    }

    /**
     * vivo_stopped 的三种取值各对应一个结论，句子结构固定为「取值 → 结论 → 后续操作」。
     *
     * 这些串会原样转述给用户：只用中性陈述句和与结果字段同名的标识（stopped、vivo_stopped），
     * 不用比喻、不用拟人，也不写系统内部写法。
     */
    private fun vivoStoppedNote(vivoStopped: Boolean?): String = when (vivoStopped) {
        true ->
            "厂商停止记录（vivo_stopped）取值 true：本机以该记录将应用记为已停止，" +
                "标准停止标记未变化属于本机的记录方式，本次停止已生效，无需重复执行。"
        false ->
            "厂商停止记录（vivo_stopped）取值 false：两套记录都没有本次停止，系统也未说明停止标记未变化的原因。" +
                "先读取一次当前状态再决定后续操作，不要直接重复执行停止。"
        null ->
            "厂商停止记录（vivo_stopped）本次读取失败，无法确认该应用由哪套记录记为停止。" +
                "先读取一次当前状态再决定后续操作，不要直接重复执行停止。"
    }

    private data class ForceStop(val pid: Int, val atLocal: String, val runningPids: List<Int>?, val vivoStopped: Boolean?)

    private data class Killed(val pid: Int, val atMillis: Long)

    fun setVolume(args: JSONObject): String {
        val userId = DeviceToolContract.appUserId(context)
        DeviceToolContract.userScopeError(args, userId)?.let { return it.toString() }
        val streamName = args.optString("stream").lowercase(Locale.ROOT)
        val stream = when (streamName) {
            "media" -> AudioManager.STREAM_MUSIC
            "alarm" -> AudioManager.STREAM_ALARM
            "ring" -> AudioManager.STREAM_RING
            "notification" -> AudioManager.STREAM_NOTIFICATION
            "voice_call" -> AudioManager.STREAM_VOICE_CALL
            "system" -> AudioManager.STREAM_SYSTEM
            else -> return invalid("不支持的音量通道")
        }
        val percent = args.optInt("percent", -1)
        if (percent !in 0..100) return invalid("percent 必须在 0 到 100 之间")
        val audio = context.getSystemService(AudioManager::class.java)
            ?: return DeviceToolContract.failure("AUDIO_SERVICE_UNAVAILABLE", "系统音频服务不可用").toString()
        return try {
            val min = audio.getStreamMinVolume(stream)
            val max = audio.getStreamMaxVolume(stream).coerceAtLeast(min)
            val requested = (min + (max - min) * percent / 100.0).toInt().coerceIn(min, max)
            // 先探一次系统音量命令：读得回来就认这条门。App 内的 setStreamVolume 在本机（vivo 安卓 16）
            // 从后台进程发出去会被系统静默丢弃——调用到了 AudioService、不报错，但档位不动，
            // 而 `cmd audio set-volume` 同一时刻立刻生效。判据与逐档实测都在 VolumeWrite 的注释里。
            val probe = executeRoot(VolumeWrite.readCommand(stream))
            if (probe.ok) {
                val before = VolumeWrite.parseLevel(probe.stdout)
                val write = executeRoot(VolumeWrite.writeCommand(stream, requested))
                val after = VolumeWrite.parseLevel(executeRoot(VolumeWrite.readCommand(stream)).stdout)
                VolumeWrite.report(
                        userId, streamName, percent, min, max, before, after, requested,
                        VolumeWrite.CHANNEL_SHELL, write.ok,
                        commandFailureCode = if (write.ok) null else DeviceMutationResult.failureCodeOf(write),
                    )
                    .toString()
            } else {
                val before = audio.getStreamVolume(stream)
                audio.setStreamVolume(stream, requested, 0)
                VolumeWrite.report(
                        userId, streamName, percent, min, max, before, audio.getStreamVolume(stream),
                        requested, VolumeWrite.CHANNEL_MANAGER, true,
                        probeFailureCode = probe.errorCode.ifBlank { null },
                    )
                    .toString()
            }
        } catch (_: SecurityException) {
            DeviceToolContract.failure("VOLUME_CHANGE_DENIED", "系统拒绝修改该音量通道").toString()
        } catch (_: RuntimeException) {
            DeviceToolContract.failure("VOLUME_CHANGE_FAILED", "音量修改或状态读回失败，结果尚未确认")
                .put("verified", false).toString()
        }
    }

    private fun readSetting(command: String): String? {
        val result = executeRoot(command)
        if (!result.ok || result.truncated) return null
        // settings CLI 用额外换行结束输出；只移除该换行，保留设置值自身的空格和换行。
        return result.stdout.removeSuffix("\n").takeUnless { it == "null" }
    }

    private fun readApplicationState(packageName: String, action: String): Boolean? = try {
        val info = context.packageManager.getApplicationInfo(packageName, PackageManager.ApplicationInfoFlags.of(0L))
        when {
            action == "force_stop" -> info.flags and ApplicationInfo.FLAG_STOPPED != 0
            // 挂起位与停止位是系统同一行代码填进 flags 的，走同一次 binder 读回。
            action == "suspend" || action == "unsuspend" -> info.flags and ApplicationInfo.FLAG_SUSPENDED != 0
            else -> info.enabled
        }
    } catch (_: PackageManager.NameNotFoundException) {
        null
    } catch (_: SecurityException) {
        null
    }

    /**
     * vivo 自己那本"停止账"。
     *
     * 系统停止应用时走两本账之一：正规那本会置位 `ApplicationInfo.FLAG_STOPPED`，vivo 的后台清理只写自己的
     * `vStopped`（本机源码 `ActivityManagerService.forceStopPackage` 按调用参数的 bit0 分流）。所以"进程没了但
     * stopped 没置位"这种形状，只有这一行能归因。读不到返回 null，绝不把"没读到"讲成"没有被清理过"。
     */
    private fun readVivoStopped(packageName: String, userId: Int): Boolean? {
        val result = executeRoot(
            "dumpsys package ${DeviceToolContract.quote(packageName)} | sed -n ${DeviceToolContract.quote("/User $userId:/p")}",
        )
        if (!result.ok || result.truncated) return null
        return VIVO_STOPPED_STATE.find(result.stdout)?.groupValues?.get(1) == "true"
    }

    /**
     * 后台运行权限：本机实测预装与第三方都能写、都能读回、都能还原，是这三条里唯一压得住预装应用的。
     *
     * 读回走 `cmd appops get`，因为它是这条权限自己的账；`ApplicationInfo` 里没有这一位。
     * 只认 `RUN_ANY_IN_BACKGROUND: <mode>` 那一行的第一个词，后面可能跟着时长，不参与判定。
     */
    private fun backgroundControl(packageName: String, userId: Int, action: String): String {
        val target = if (action == "restrict_background") "ignore" else "allow"
        val read = "cmd appops get --user $userId ${DeviceToolContract.quote(packageName)} $BACKGROUND_OP"
        val beforeRead = executeRoot(read)
        val before = appOpMode(beforeRead)
        // 读不到当前档位分两种事故：命令本身失败是通道/权限问题，此时不该再往下改；成功但没有这一行才是真的没记录。
        if (before == null && !beforeRead.ok) {
            return DeviceToolContract.failure(
                "APP_OPS_STATE_UNAVAILABLE",
                "该应用的后台运行权限档位读取失败，本次未修改；该应用可能未安装、权限服务拒绝该查询，或本机不支持该操作项",
            ).put("package_name", packageName).put("action", action).put("exit_code", beforeRead.exitCode).toString()
        }
        val result = executeRoot(
            "cmd appops set --user $userId ${DeviceToolContract.quote(packageName)} $BACKGROUND_OP $target",
        )
        val after = appOpMode(executeRoot(read))
        return mutation("app_state_control", userId, "app_user", before, after, target, result)
            .put("package_name", packageName).put("action", action)
            .put("state_field", "background_mode").put("operation", BACKGROUND_OP)
            .put(
                "mode_note",
                "ignore=系统不再允许该应用在后台运行；allow=明确放开；default=交回系统判定（本工具不写 default，" +
                    "所以这里读到的 default 是它原有的档位）",
            )
            .toString()
    }

    private fun appOpMode(result: BoundedRootCommandExecutor.Result): String? {
        if (!result.ok || result.truncated) return null
        return APP_OP_MODE.find(result.stdout)?.groupValues?.get(1)
    }

    internal fun readDeviceState(target: String): Boolean? = if (target == "wifi") {
        try {
            when (context.applicationContext.getSystemService(WifiManager::class.java)?.wifiState) {
                WifiManager.WIFI_STATE_ENABLED -> true
                WifiManager.WIFI_STATE_DISABLED -> false
                else -> null
            }
        } catch (_: SecurityException) {
            null
        }
    } else {
        val result = executeRoot("dumpsys bluetooth_manager")
        if (result.ok) bluetoothState(result.stdout) else null
    }

    private fun mutation(
        tool: String,
        userId: Int,
        scope: String,
        before: Any?,
        after: Any?,
        expected: Any,
        result: BoundedRootCommandExecutor.Result,
    ): JSONObject = DeviceMutationResult.observed(
        tool, userId, scope, before, after, expected, result.ok,
        failureCode = if (result.ok) null else when {
            result.errorCode.isNotBlank() -> result.errorCode
            result.timedOut -> "ROOT_COMMAND_TIMEOUT"
            else -> "ROOT_COMMAND_FAILED"
        },
    ).put("exit_code", result.exitCode)

    private fun invalid(message: String): String = DeviceToolContract.failure("INVALID_ARGUMENT", message).toString()

    companion object {
        private val ROTATION_LOG_KEYS = setOf("accelerometer_rotation", "user_rotation")

        internal fun bluetoothState(output: String): Boolean? =
            when (Regex("(?m)^\\s*state:\\s*(ON|OFF|10|12)\\s*$").find(output)?.groupValues?.get(1)) {
                "ON", "12" -> true
                "OFF", "10" -> false
                else -> null
            }

        /** vivo 的私有停止账，只在 `dumpsys package` 的 `User <n>:` 这一行里；`ApplicationInfo` 没有对应位。 */
        private val VIVO_STOPPED_STATE = Regex("vStopped=(true|false)")

        /** 本机唯一逐条实测过「系统包与第三方都能写、都能读回」的后台口；其余 appops 项没有跟着做实测就不写进工具面。 */
        private const val BACKGROUND_OP = "RUN_ANY_IN_BACKGROUND"
        private val APP_OP_MODE = Regex("RUN_ANY_IN_BACKGROUND:\\s*(\\w+)")

        /** 退出账的时间列没有时区，按设备本地时间读；本进程与被观察的进程在同一台机器上。 */
        private val EXIT_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS", Locale.ROOT)
        private val EXIT_TIMESTAMP = Regex("""timestamp=(\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}\.\d{3}) pid=(\d+).*?\buser=(\d+)""")
        private val EXIT_REASON = Regex("""process=(\S+) reason=(\d+) \([^)]*\) subreason=(\d+)""")
        private val WHITESPACE = Regex("\\s+")

        /** 命令与退出记录的时间来自同一口时钟，只留一点抖动余量；不能放大到把旧记录算成这一次。 */
        private const val EXIT_CLOCK_SLACK_MS = 2_000L
    }
}
