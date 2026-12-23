package io.github.mangi.eta.agent.tool

import io.github.mangi.eta.agent.device.BoundedRootCommandExecutor
import io.github.mangi.eta.core.DeviceLocalTime
import java.time.Instant
import java.time.ZoneId
import java.util.regex.Pattern
import org.json.JSONArray
import org.json.JSONObject

/**
 * 用 `dumpsys alarm` 还原"手机上登记了哪些闹钟"。
 *
 * 这是厂商接口之外的第二条路：OPPO 有 `com.oplus.alarmclock.ai`，本机（vivo 测试机）走的是 vivo 自己的时钟
 * `com.android.BBKClock`。2026-10-28 反编译 + `dumpsys package` 核过它到底能不能被我们直接读：
 * - `content://com.android.deskclock/alarm`（`ClockProvider`）**存在但 `exported=false`**，
 *   第三方进程连查询都发不进去——这与权限无关，放开权限也没用。
 * - `content://com.cn.google.AlertClock/alarm`（`AlarmProvider`）**也存在**，但要
 *   `com.android.BBKClock.permission.{READ,WRITE}_ALARM_PROVIDER`， ProtectionLevel 是
 *   `signature|privileged`：普通应用申请不到。
 * 之前这里写成"两个 authority 都不存在"，那是我把一个自己猜的 authority 名（`com.android.bbkclock.…AlarmProvider`）
 * 的 `Could not find provider` 当成了整条路的结论——报错原样读出来才对。
 * 所以这台机上"读闹钟列表"只剩系统登记表这一条路。
 *
 * 2026-10-27 22:45 实测：uid 2000 下整份 `dumpsys alarm` 428 KB / 338 ms，按 `procName` 含 clock 过滤只剩
 * 3 行 1.2 KB，里面正是他设的 09:00 闹钟；另外两条分别是 vivo 替同一个闹钟登记的 08:30 提前提醒和重复段落。
 */
internal class AlarmDumpTools(
    private val root: BoundedRootCommandExecutor,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
) {
    fun listAlarms(args: JSONObject): String {
        DeviceListPaging.rejectOutOfRange(
            args,
            Bound("offset", 0, DeviceListPaging.MAX_OFFSET),
            Bound("hour", 0, 23),
            Bound("minute", 0, 59),
        )?.let { return error("INVALID_ARGUMENT", it) }
        val window = DeviceListPaging.window(args, DEFAULT_LIMIT, MAX_LIMIT)
        val result = root.execute(REGISTRY_COMMAND, timeoutMillis = QUERY_TIMEOUT_MS, maxOutputBytes = MAX_OUTPUT_BYTES)
        if (!result.ok) return error("CLOCK_DATA_UNAVAILABLE", "系统闹钟登记表暂时读不到")
        val keyword = args.optString("query").trim().lowercase()
        // "grep 命中几行"和"认出几条闹钟"是两件事：前者为空是这一路看不到，后者为空是我们的解析跟不上系统写法。
        // 塌成同一个 `ok=true, items=[]`，模型就会把"读不动"说成"你没设过闹钟"。
        val matchedLines = result.stdout.lineSequence().count { it.isNotBlank() }
        val recognized = result.stdout
            .lineSequence()
            .mapNotNull(::alarmRow)
            .distinctBy { it.optLong("next_fire_epoch_ms") to it.optString("tag") }
            .toList()
        if (matchedLines > 0 && recognized.isEmpty()) {
            return error(
                "CLOCK_ROWS_UNRECOGNIZED",
                "闹钟登记表里有 $matchedLines 行时钟类 App 的条目，但一条都没认成闹钟" +
                    "（多半只剩被滤掉的提前提醒，或系统换了写法），这不能断定没有闹钟",
            )
        }
        val hour = if (args.has("hour")) args.optInt("hour") else null
        val minute = if (args.has("minute")) args.optInt("minute") else null
        val parsed = recognized
            .filter { keyword.isBlank() || it.toString().lowercase().contains(keyword) }
            .filter { hour == null || it.optInt("hour", -1) == hour }
            .filter { minute == null || it.optInt("minute", -1) == minute }
            .sortedBy { it.optLong("next_fire_epoch_ms") }
        val visible = parsed.drop(window.offset).take(window.limit)
        val items = JSONArray()
        visible.forEach { items.put(it) }
        // 整份登记表都在内存里，所以"后面还有没有"这里数得准；抓取本身被截断时也照实算还有。
        val hasMore = window.offset + visible.size < parsed.size || result.truncated
        return DeviceListPaging.page("list_alarms", items, window, hasMore)
            .put("backend", "dumpsys_alarm")
            // 同一个工具在厂商库读得到的机器上回的是原始表列，这一支回的是我们解析过的登记表行；
            // 两种列名不一样，照 #145 的规矩把形状写在结果里，别让模型按另一支的列名猜。
            .put("result_shape", "system_registry_rows")
            .put("freshness", "live")
            .put(
                "notice",
                (if (matchedLines == 0) "这份登记表里没有时钟类 App 登记的闹钟行；" else "") +
                    (if (keyword.isBlank()) "" else "这条路的关键词只能匹配系统登记的标签标识和时钟包名，" +
                        "对不上用户给闹钟写的文字，筛不出来的那条不能说没设过；") +
                    "这条来源是系统闹钟登记表：出现在这里的都是已启用、已登记的闹钟；" +
                    "标签文字、重复星期、稍后提醒和已停用的闹钟看不到，不能据此断定『没有设过』。" +
                    (if (hasMore) "本页没列完，用 next_offset 接着读更晚的闹钟。" else ""),
            )
            .toString()
    }

    /**
     * 登记表里每条时钟登记出现了几次（`tag@origWhen` → 条数），给 `set_alarm` 写后读回用。
     *
     * 返回 null 表示**这条读路此刻不通**（没开特权通道、dumpsys 失败），不等于"闹钟没建起来"；
     * 调用方要把这两种情况分开说。提前提醒行照旧滤掉：它是 vivo 替真闹钟另登记的一条，
     * 留着会把"提前提醒出现了一次"读成"用户的新闹钟登记成功了"。
     *
     * 键里含 `tag`，而 vivo 的 tag 带着用户写的标签文字：这份计数只在内存里比大小，
     * 不许进工具结果、日志或 trace。
     */
    fun registryCounts(): Map<String, Int>? {
        val result = root.execute(REGISTRY_COMMAND, timeoutMillis = QUERY_TIMEOUT_MS, maxOutputBytes = MAX_OUTPUT_BYTES)
        if (!result.ok) return null
        return result.stdout
            .lineSequence()
            .mapNotNull(::registrationKey)
            .groupingBy { it }
            .eachCount()
    }

    private fun registrationKey(line: String): String? {
        val tag = line.group(TAG) ?: return null
        if (PRE_ALERT.any { it in tag }) return null
        val firedAt = line.group(ORIG_WHEN)?.toLongOrNull() ?: return null
        return "$tag@$firedAt"
    }

    /** enabled_only 在这条路上无从判断：没登记的闹钟根本不出现，出现即已启用。 */
    private fun alarmRow(line: String): JSONObject? {
        val tag = line.group(TAG) ?: return null
        // vivo 的提前提醒替真闹钟另登记一条（实测 08:30 对应 09:00 的那个），留下会让人以为多设了一个闹钟。
        if (PRE_ALERT.any { it in tag }) return null
        val firedAt = line.group(ORIG_WHEN)?.toLongOrNull() ?: return null
        val clockPackage = line.group(PROC_NAME) ?: return null
        val at = Instant.ofEpochMilli(firedAt).atZone(zone())
        return JSONObject()
            .put("tag", tag)
            .put("clock_package", clockPackage)
            .put("next_fire_epoch_ms", firedAt)
            // 全树成品时间只有本家这一种写法；JDK 默认 ISO 会在整分钟时省掉秒、还带个 T，
            // 模型同一轮里见到两种格式就会去猜。
            .put("next_fire", DeviceLocalTime.of(firedAt, DeviceLocalTime.Unit.MILLISECONDS))
            .put("hour", at.hour)
            .put("minute", at.minute)
            .put("enabled", true)
            .put("repeat_interval_ms", line.group(REPEAT_INTERVAL)?.toLongOrNull() ?: 0L)
    }

    private fun String.group(pattern: Pattern): String? = pattern.matcher(this).let {
        if (it.find() && it.groupCount() >= 1) it.group(1) else null
    }

    private fun error(code: String, message: String): String =
        JSONObject().put("ok", false).put("code", code).put("message", message).toString()

    private companion object {
        // 过滤放在设备上做：不过滤的整份 dumpsys 实测 428 KB，白占一趟通道。
        const val REGISTRY_COMMAND =
            "dumpsys alarm 2>/dev/null | grep -E 'procName=[A-Za-z0-9._]*[Cc]lock'"
        val TAG = Pattern.compile("tag=(\\S+)")
        val ORIG_WHEN = Pattern.compile("origWhen (\\d+)")
        val REPEAT_INTERVAL = Pattern.compile("repeatInterval (\\d+)")
        val PROC_NAME = Pattern.compile("procName=([A-Za-z0-9._]+)")
        val PRE_ALERT = listOf("pre.alert", "prealert", ".preview")
        const val DEFAULT_LIMIT = 20
        const val MAX_LIMIT = 50
        /** 一次 dumpsys alarm 的温度：6 秒在闹钟条目多或系统繁忙时不够跑完。 */
        const val QUERY_TIMEOUT_MS = 15_000L
        const val MAX_OUTPUT_BYTES = 128 * 1024
    }
}
