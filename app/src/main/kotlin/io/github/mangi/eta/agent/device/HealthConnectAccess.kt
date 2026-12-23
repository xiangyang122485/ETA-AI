package io.github.mangi.eta.agent.device

import android.content.Context
import android.content.pm.PackageManager
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.SleepSessionRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.request.AggregateRequest
import androidx.health.connect.client.time.TimeRangeFilter
import io.github.mangi.eta.core.DeviceLocalTime
import java.time.Instant
import java.time.temporal.ChronoUnit
import org.json.JSONObject

/**
 * 健康数据的 App 内取数通道。
 *
 * 本机的 healthconnect.db 在 /data/system_ce 下，uid 2000 读不到；shell 也没有 healthconnect 子命令。
 * 唯一合法的路是 App 自己带着用户逐项授予的 READ_* 权限去查。取不到就如实回错误码，不编数据。
 */
internal object HealthConnectAccess {

    val permissions: Set<String> = setOf(
        HealthPermission.getReadPermission(StepsRecord::class),
        HealthPermission.getReadPermission(SleepSessionRecord::class),
        HealthPermission.getReadPermission(HeartRateRecord::class),
    )

    enum class Availability { AVAILABLE, UPDATE_REQUIRED, UNAVAILABLE }

    fun availability(context: Context): Availability = when (HealthConnectClient.getSdkStatus(context)) {
        HealthConnectClient.SDK_AVAILABLE -> Availability.AVAILABLE
        HealthConnectClient.SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED -> Availability.UPDATE_REQUIRED
        else -> Availability.UNAVAILABLE
    }

    /**
     * 同步判断，供能力表每轮读取。
     *
     * 只用来决定"摆不摆到模型眼前"；真正取数前还会用 [HealthConnectClient.permissionController]
     * 复核一次，两边不一致时以复核为准。
     */
    fun granted(context: Context): Boolean =
        availability(context) == Availability.AVAILABLE &&
            permissions.all { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    suspend fun summary(context: Context, days: Int): JSONObject {
        when (availability(context)) {
            Availability.UPDATE_REQUIRED -> return error(
                "HEALTH_CONNECT_UPDATE_REQUIRED",
                "系统的健康连接（Health Connect）版本过旧，请先在应用商店更新它，再授权读取健康数据",
            )
            Availability.UNAVAILABLE -> return error(
                "HEALTH_CONNECT_UNAVAILABLE",
                "这台设备没有健康连接（Health Connect），读不到步数、睡眠和心率",
            )
            Availability.AVAILABLE -> Unit
        }
        val client = runCatching { HealthConnectClient.getOrCreate(context) }.getOrElse {
            return error("HEALTH_CONNECT_UNAVAILABLE", "健康连接（Health Connect）初始化失败${failureHint(it)}，本次未读取")
        }
        val granted = runCatching { client.permissionController.getGrantedPermissions() }.getOrElse {
            return error(
                "HEALTH_CONNECT_UNAVAILABLE",
                "无法读取健康连接的授权状态${failureHint(it)}，本次未读取",
            )
        }
        val missing = permissions - granted
        if (missing.isNotEmpty()) {
            return error(
                "HEALTH_CONNECT_PERMISSION_REQUIRED",
                "还没有授予健康数据读取权限（步数/睡眠/心率），请到 Eta 的「权限」页授权后重试",
            )
        }

        val end = Instant.now()
        val start = end.minus(days.toLong(), ChronoUnit.DAYS)
        val response = runCatching {
            client.aggregate(
                AggregateRequest(
                    metrics = setOf(
                        StepsRecord.COUNT_TOTAL,
                        SleepSessionRecord.SLEEP_DURATION_TOTAL,
                        HeartRateRecord.BPM_AVG,
                        HeartRateRecord.BPM_MIN,
                        HeartRateRecord.BPM_MAX,
                    ),
                    timeRangeFilter = TimeRangeFilter.between(start, end),
                ),
            )
        }.getOrElse {
            // 不带异常文本：健康接口的报错里可能带记录标识。异常简单名留着——它是唯一能把
            // "权限被撤回"（SecurityException）、"服务商没在跑"（binder/RemoteException）
            // 和"这条查询本身不合法"（IllegalArgumentException）分开的线索。
            return error("HEALTH_CONNECT_READ_FAILED", "健康连接读取失败${failureHint(it)}，本次没有拿到数据")
        }

        val summary = JSONObject()
        response[StepsRecord.COUNT_TOTAL]?.let { summary.put("steps", JSONObject().put("count", it)) }
        response[SleepSessionRecord.SLEEP_DURATION_TOTAL]?.let {
            summary.put("sleep", JSONObject().put("duration_ms", it.toMillis()))
        }
        val bpmAvg = response[HeartRateRecord.BPM_AVG]
        val bpmMin = response[HeartRateRecord.BPM_MIN]
        val bpmMax = response[HeartRateRecord.BPM_MAX]
        if (bpmAvg != null || bpmMin != null || bpmMax != null) {
            summary.put(
                "heart_rate",
                JSONObject().apply {
                    bpmAvg?.let { put("avg_bpm", it) }
                    bpmMin?.let { put("min_bpm", it) }
                    bpmMax?.let { put("max_bpm", it) }
                },
            )
        }
        if (summary.length() == 0) {
            return JSONObject()
                .put("ok", true)
                .put("tool", "get_health_summary")
                .put("source", "health_connect")
                .put("result_shape", "health_connect_summary")
                .put("window_days", days)
                .put("summary", summary)
                .put("notice", "授权正常，但这段时间里健康连接没有任何步数、睡眠或心率记录")
        }
        return JSONObject()
            .put("ok", true)
            .put("tool", "get_health_summary")
            .put("source", "health_connect")
            .put("result_shape", "health_connect_summary")
            .put("window_days", days)
            .put("window_start", DeviceLocalTime.of(start))
            .put("window_end", DeviceLocalTime.of(end))
            .put(
                "summary_unit_note",
                "steps.count 是这段时间的总步数（不是记录条数）；sleep.duration_ms 是毫秒；" +
                    "avg_bpm、min_bpm、max_bpm 是次/分。",
            )
            .put("summary", summary)
    }

    /**
     * 只把异常**简单名**拼进给用户/模型看的那句，绝不带 `message`。
     *
     * 空串＝没有异常可指（这条句子里就不塞括号，别写成"失败（）"）。
     * 之所以值得带：这三条 runCatching 各自能盖住的真实原因差别很大——权限被系统撤回、
     * 健康服务商进程没在跑、查询参数不被接受——收口成同一句"初始化失败/读取失败"时，
     * 唯一能区分的就是那个类型名。而 message 里可能带记录标识，那是用户数据，不进这句话。
     */
    internal fun failureHint(failure: Throwable): String =
        failure.javaClass.simpleName.takeIf { it.isNotBlank() }?.let { "（$it）" }.orEmpty()

    private fun error(code: String, message: String): JSONObject = JSONObject()
        .put("ok", false)
        .put("tool", "get_health_summary")
        .put("code", code)
        .put("message", message)
}
