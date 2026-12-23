package io.github.mangi.eta.agent.tool.device

import android.content.Context
import io.github.mangi.eta.agent.device.DeviceLocationProvider
import io.github.mangi.eta.core.DeviceLocalTime
import java.time.Clock
import java.time.ZonedDateTime
import java.time.format.TextStyle
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.math.round
import kotlin.math.roundToInt
import org.json.JSONObject

/** 按需提供手机当前采用的时间环境与最近系统位置。 */
internal object DeviceContextTool {
    /**
     * 设置里关掉「允许读取敏感设备信息」时，位置这一半只回这一条状态。
     *
     * 这个工具同时给时间和位置：开关关掉也要答得出"现在几点"，所以不能像
     * get_current_location 那样整个拒掉，只把位置扣下。
     */
    const val STATUS_SENSITIVE_READS_DISABLED = "sensitive_reads_disabled"

    fun current(
        context: Context,
        locationReadable: Boolean,
        clock: Clock = Clock.systemDefaultZone(),
    ): String = current(
        clock,
        if (locationReadable) {
            DeviceLocationProvider.latest(context)
        } else {
            DeviceLocationProvider.Result.Unavailable(STATUS_SENSITIVE_READS_DISABLED)
        },
    )

    internal fun current(
        clock: Clock,
        location: DeviceLocationProvider.Result,
    ): String {
        val localTime = ZonedDateTime.now(clock).truncatedTo(ChronoUnit.SECONDS)
        return JSONObject()
            // 本家写法：ISO 的 `T` 分隔之外，整分钟时还会把秒省掉（16:35 与 16:35:00 同一种时刻两种长相），
            // 模型在同一轮里既看到这一列又看到 `*_local`，就会去猜两种写法是不是两个时间。
            // 偏移按 clock 自己的时区写：同结果里的 `timezone` 是它，换成设备时区两条就对不上了。
            .put("datetime", DeviceLocalTime.of(localTime))
            .put("timezone", localTime.zone.id)
            .put(
                "weekday",
                localTime.dayOfWeek.getDisplayName(TextStyle.FULL, Locale.SIMPLIFIED_CHINESE),
            )
            .put("location", location.toJson())
            .toString()
    }

    private fun DeviceLocationProvider.Result.toJson(): JSONObject = when (this) {
        is DeviceLocationProvider.Result.Available -> JSONObject()
            .put("latitude", latitude.roundCoordinate())
            .put("longitude", longitude.roundCoordinate())
            .put("accuracy_m", accuracyMeters?.roundToInt())
            .put("age_s", ageMillis / 1_000L)

        is DeviceLocationProvider.Result.Unavailable -> JSONObject().put("status", status).apply {
            if (status == STATUS_SENSITIVE_READS_DISABLED) {
                put(
                    "hint",
                    "位置读取已在设置中关闭（允许读取敏感设备信息），本次只返回时间；" +
                        "不要改用其他工具或终端间接读取，直接告知用户需要开启该项。",
                )
            }
        }
    }

    private fun Double.roundCoordinate(): Double =
        round(this * COORDINATE_SCALE) / COORDINATE_SCALE

    private const val COORDINATE_SCALE = 100_000.0
}
