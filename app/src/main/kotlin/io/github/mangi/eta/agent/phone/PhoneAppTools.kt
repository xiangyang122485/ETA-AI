package io.github.mangi.eta.agent.phone

import android.content.Context
import io.github.mangi.eta.agent.device.BoundedRootCommandExecutor
import io.github.mangi.eta.agent.device.DeviceToolContract
import io.github.mangi.eta.agent.notes.VivoNotesCliOperations
import org.json.JSONObject

internal class PhoneAppTools(
    private val context: Context,
    private val root: BoundedRootCommandExecutor,
    private val rootAvailable: () -> Boolean,
    private val colorOs: () -> Boolean,
) {
    fun execute(tool: String, arguments: JSONObject): JSONObject? {
        if (tool !in PhoneOperation.tools) return null
        // vivo 便签自带的本地 HTTP 接口：用户在便签里开了 CLI 并把令牌填进 Eta 才有这条路。
        // 它必须在下面那道 ColorOS 闸门之前，也必须留在本进程里——令牌和唤醒便签服务的 ContentProvider
        // 都属于 App 自己，交给 uid 2000 的 app_process 就两头都读不到，只会回一句"设备不支持"。
        if (VivoNotesCliOperations.handles(context, tool)) {
            return VivoNotesCliOperations(context).execute(tool, arguments)
        }
        val calendar = tool.contains("calendar")
        val system =
            tool in NativePersonalQueries.sources.keys ||
                tool in
                    setOf(
                        "get_night_light",
                        "get_mobile_data",
                        "set_night_light",
                        "set_mobile_data",
                        "get_hotspot",
                        "set_hotspot",
                        "set_sound_mode",
                        "wifi_credentials",
                        "clipboard_read",
                        "scan_wifi",
                        "connect_wifi",
                        "forget_wifi",
                        "send_sms",
                    )
        if (tool == "set_sound_mode" && !rootAvailable())
            return PhoneOperations.execute(context, tool, arguments)
        if (!calendar && !system && !colorOs())
            return if (tool in setOf("set_alarm", "list_alarms")) null
            else PhoneOperation.failure("DEVICE_UNSUPPORTED", "当前设备没有兼容的一方应用接口")
        // 标准 Intent 仍承担显式震动设置；厂商创建接口没有对应参数，不能静默忽略。
        if (tool == "set_alarm" && (arguments.has("vibrate") || !rootAvailable())) return null
        if (calendar && hasCalendarAccess(tool in PhoneOperation.writes))
            return PhoneOperations.execute(context, tool, arguments)
        // ADB 通道不在时，个人数据读取改走应用自己的 ContentResolver：
        // 只要对应的运行时权限已授予，就不该因为“没有 ADB”整条撤下。
        if (!rootAvailable() && tool in NativePersonalQueries.sources.keys &&
            io.github.mangi.eta.agent.tool.ToolAccessMap.appReadable(tool) { permission ->
                context.checkSelfPermission(permission) == android.content.pm.PackageManager.PERMISSION_GRANTED
            }
        ) {
            return PhoneOperations.execute(context, tool, arguments)
        }
        // 便签的本地接口（vivo）没有 DELETE 端点：删除这条只能在 ColorOS 的 provider 上做。
        // 工具本身保持可见，执行时把边界说清楚，而不是回一句"需要 adb"。
        if (!rootAvailable() && !colorOs() && tool == "delete_note") {
            return PhoneOperation.failure(
                "NOTES_NO_DELETE_API",
                "便签的本地接口没有删除端点（可读、可建、可改）；删除需要用户在便签里手动完成。",
            )
        }
        if (!rootAvailable())
            return PhoneOperation.failure(
                if (calendar) "CALENDAR_PERMISSION_REQUIRED" else "ADB_IDENTITY_REQUIRED",
                if (calendar) "请在权限健康页授予日历读取和写入权限"
                else "此一方应用接口需要特权执行身份（本机为 adb 无线调试），当前没有可用通道",
            )
        val request =
            JSONObject()
                .put("version", 1)
                .put("tool", tool)
                .put("user_id", DeviceToolContract.appUserId(context))
                .put("arguments", arguments)
        val command =
            "CLASSPATH=${DeviceToolContract.quote(context.applicationInfo.sourceDir)} app_process /system/bin io.github.mangi.eta.agent.phone.PhoneCommandMain"
        val result =
            root.execute(
                command,
                timeoutMillis = 25000,
                maxOutputBytes = 768 * 1024,
                input = request.toString().toByteArray(Charsets.UTF_8),
            )
        if (!result.ok || result.truncated) {
            // 通道根本没起来（adb 掉线、没配对、进程没起）时这条命令确定没被执行过，所以不算"这个操作失败"：
            // 让调用方继续走普通身份/标准 Intent 那条路。超时和截断不能这样退回——那时写入可能已经落地，
            // 重复执行比报错更糟。
            if (result.errorCode in ChannelNotStarted) return null
            return PhoneOperation.failure(
                    result.errorCode.ifBlank { "PHONE_OPERATION_UNCONFIRMED" },
                    "原生操作通道未返回完整结果，请先核对状态",
                )
                .put("status", if (tool in PhoneOperation.writes) "unconfirmed" else "failed")
                .put("verified", false)
        }
        val payload =
            result.stdout
                .lineSequence()
                .singleOrNull { it.startsWith(PhoneCommandMain.MARKER) }
                ?.removePrefix(PhoneCommandMain.MARKER)
                ?: return PhoneOperation.failure("PHONE_OPERATION_UNCONFIRMED", "未收到可验证的操作结果")
                    .put("status", "unconfirmed")
        return try {
            JSONObject(payload)
        } catch (_: org.json.JSONException) {
            PhoneOperation.failure("PHONE_OPERATION_UNCONFIRMED", "操作结果格式不完整")
                .put("status", "unconfirmed")
        }
    }

    private fun hasCalendarAccess(write: Boolean) =
        io.github.mangi.eta.agent.device.CalendarPermissions.granted(context, write)

    private companion object {
        /** 执行器连命令都没交出去的码：这时退回普通身份路径不会造成重复写入。 */
        val ChannelNotStarted = setOf(
            "ROOT_REQUIRED", "ROOT_UNAVAILABLE", "ROOT_EXECUTOR_CLOSED",
            "ADB_UNREACHABLE", "ADB_AUTH_DENIED", "ADB_KEY_NOT_AUTHORIZED", "ADB_KEY_NOT_PAIRED",
            "ADB_PROTOCOL", "ADB_CLOSED", "ADB_TLS", "ADB_PAIRING_FAILED",
        )
    }
}
