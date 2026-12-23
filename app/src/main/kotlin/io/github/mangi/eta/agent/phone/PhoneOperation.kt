package io.github.mangi.eta.agent.phone

import io.github.mangi.eta.core.DeviceLocalTime
import java.time.ZoneId
import org.json.JSONArray
import org.json.JSONObject

internal class PhoneOperationFailure(val code: String, message: String) : RuntimeException(message)

internal object PhoneOperation {
    val reads =
        setOf(
            "get_night_light",
            "get_mobile_data",
            "get_hotspot",
            "list_calendars",
            "read_calendar_event",
            "search_calendar_events",
            "list_alarms",
            "read_note",
            "wifi_credentials",
            "scan_wifi",
            // 当前剪贴板：App 身份在非焦点下读到的是 null，只有报对身份的 binder 调用才拿得到内容。
            "clipboard_read",
        )
    val writes =
        setOf(
            "set_night_light",
            "set_mobile_data",
            "set_hotspot",
            "set_sound_mode",
            "connect_wifi",
            "forget_wifi",
            "send_sms",
            "create_calendar_event",
            "create_calendar_events",
            "update_calendar_event",
            "delete_calendar_event",
            "set_alarm",
            "update_alarm_time",
            "set_alarm_enabled",
            "delete_alarm",
            "create_note",
            "delete_note",
        )
    val tools = reads + writes + NativePersonalQueries.sources.keys

    fun error(code: String, message: String): Nothing = throw PhoneOperationFailure(code, message)

    fun text(args: JSONObject, key: String, required: Boolean = false, max: Int = 2000): String? {
        if (!args.has(key)) {
            if (required) error("INVALID_ARGUMENT", "缺少 $key")
            return null
        }
        val value = args.opt(key) as? String ?: error("INVALID_ARGUMENT", "$key 必须是文本")
        if (value.codePointCount(0, value.length) > max || '\u0000' in value || required && value.isBlank())
            error("INVALID_ARGUMENT", "$key 为空或超出长度范围")
        return value
    }

    fun integer(args: JSONObject, key: String, min: Long, max: Long, default: Long? = null): Long {
        if (!args.has(key)) return default ?: error("INVALID_ARGUMENT", "缺少 $key")
        val raw = args.opt(key)
        if (raw !is Number) error("INVALID_ARGUMENT", "$key 必须是整数")
        val value =
            try {
                java.math.BigDecimal(raw.toString()).longValueExact()
            } catch (_: ArithmeticException) {
                error("INVALID_ARGUMENT", "$key 必须是整数")
            } catch (_: NumberFormatException) {
                error("INVALID_ARGUMENT", "$key 必须是整数")
            }
        if (value !in min..max) error("INVALID_ARGUMENT", "$key 超出允许范围")
        return value
    }

    fun id(args: JSONObject, key: String): Long {
        val value = text(args, key, true, 19)!!
        if (!Regex("[0-9]{1,19}").matches(value)) error("INVALID_ARGUMENT", "$key 必须是原始记录 ID")
        return value.toLongOrNull()?.takeIf { it > 0 }
            ?: error("INVALID_ARGUMENT", "$key 必须是有效原始记录 ID")
    }

    fun boolean(args: JSONObject, key: String, default: Boolean? = null): Boolean =
        if (!args.has(key)) default ?: error("INVALID_ARGUMENT", "缺少 $key")
        else args.opt(key) as? Boolean ?: error("INVALID_ARGUMENT", "$key 必须是布尔值")

    fun time(args: JSONObject, key: String): Long {
        val instant = DeviceLocalTime.parse(text(args, key, true, 64).orEmpty())
            ?: error("INVALID_ARGUMENT", "$key 认「${DeviceLocalTime.EXAMPLE}」这种写法，也认带时区偏移的 ISO 8601；裸的 epoch 数字不行")
        return try {
            instant.toEpochMilli()
        } catch (_: ArithmeticException) {
            error("INVALID_ARGUMENT", "$key 超出时间范围")
        }
    }

    fun timezone(args: JSONObject): String =
        text(args, "timezone", false, 80)?.also {
            try {
                ZoneId.of(it)
            } catch (_: java.time.DateTimeException) {
                error("INVALID_ARGUMENT", "timezone 无效")
            }
        } ?: ZoneId.systemDefault().id

    fun ok(tool: String) = JSONObject().put("ok", true).put("tool", tool)

    fun changed(tool: String, verified: Boolean) =
        ok(tool)
            .put("ok", verified)
            .put("verified", verified)
            .put("status", if (verified) "verified" else "unconfirmed")
            .also {
                if (!verified)
                    it.put("code", "OPERATION_UNCONFIRMED")
                        .put("message", "请求已提交但结果未确认，请先查询状态，不要重复创建")
            }

    fun failure(code: String, message: String) =
        JSONObject().put("ok", false).put("code", code).put("message", message)

    fun safeList(values: List<JSONObject>) = JSONArray(values)

    /**
     * 本进程豁免隐藏 API：Wi-Fi 特权接口与 SoftApConfiguration 都不在公开名单里。
     *
     * 它是 Wi-Fi 特权网络、热点配置、按 App 媒体音量、建屏这几条能力的**共同前提**，
     * 装不上时四条能力一起降级，而各自下游只会说"读不到/不可用"。所以这里必须留一行：
     * 全吞会让真因永远看不见（照 `AdbDisplayHost` 那份副本的写法，HANDOFF §九十(十)）。
     */
    fun exemptHiddenApis() {
        runCatching {
            val vm = Class.forName("dalvik.system.VMRuntime")
            val runtime = vm.getDeclaredMethod("getRuntime").invoke(null)
            vm.getDeclaredMethod("setHiddenApiExemptions", Array<String>::class.java)
                .apply { isAccessible = true }
                .invoke(runtime, arrayOf("L"))
            println("[hidden] exemptions installed")
        }.onFailure { println("[hidden] exemptions unavailable ${it.javaClass.simpleName}") }
        System.out.flush()
    }
}
