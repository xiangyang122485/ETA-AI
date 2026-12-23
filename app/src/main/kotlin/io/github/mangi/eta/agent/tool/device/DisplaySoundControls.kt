package io.github.mangi.eta.agent.tool.device

import android.app.NotificationManager
import android.content.Context
import android.media.AudioManager
import android.provider.Settings
import io.github.mangi.eta.agent.device.BoundedRootCommandExecutor
import io.github.mangi.eta.agent.device.DeviceToolContract
import io.github.mangi.eta.agent.display.AdbDisplayHolder
import io.github.mangi.eta.agent.phone.PhoneOperation
import io.github.mangi.eta.core.DeviceDisturbLegend
import kotlin.math.abs
import org.json.JSONObject

internal class DisplaySoundControls(
    private val context: Context,
    private val execute: (String) -> BoundedRootCommandExecutor.Result,
) {
    fun sound(): JSONObject {
        val audio = context.getSystemService(AudioManager::class.java)
        val disturbanceFilter =
            context.getSystemService(NotificationManager::class.java)?.currentInterruptionFilter
        return JSONObject()
            .put("ok", audio != null)
            .put("tool", "get_sound_state")
            .put(
                "ringer_mode",
                when (audio?.ringerMode) {
                    0 -> "silent"
                    1 -> "vibrate"
                    2 -> "normal"
                    else -> JSONObject.NULL
                },
            )
            .put("do_not_disturb", disturbanceFilter ?: JSONObject.NULL)
            // 数字是 currentInterruptionFilter 的原始档位，与写通道读回的 zen_mode 不是同一张表；
            // 名字列与说明一起给，模型不必再拿数字猜档位。
            .put(
                "do_not_disturb_mode",
                DeviceDisturbLegend.filterName(disturbanceFilter) ?: JSONObject.NULL,
            )
            .put("disturb_numbering_note", DeviceDisturbLegend.legendNote())
            .put(
                "streams",
                JSONObject().also { streams ->
                    mapOf(
                            "media" to AudioManager.STREAM_MUSIC,
                            "ring" to AudioManager.STREAM_RING,
                            "notification" to AudioManager.STREAM_NOTIFICATION,
                            "alarm" to AudioManager.STREAM_ALARM,
                            "voice_call" to AudioManager.STREAM_VOICE_CALL,
                            "system" to AudioManager.STREAM_SYSTEM,
                        )
                        .forEach { (name, stream) ->
                            if (audio != null)
                                streams.put(
                                    name,
                                    JSONObject()
                                        .put("level", audio.getStreamVolume(stream))
                                        // 最小档位不一定是 0（通话流常有系统下限），不给它就只能按 0 猜。
                                        // 这一格读不到时宁可不给：整条 get_sound_state 不能因为一个附加列崩掉。
                                        .put(
                                            "min_level",
                                            runCatching { audio.getStreamMinVolume(stream) }
                                                .getOrNull() ?: JSONObject.NULL,
                                        )
                                        .put("max_level", audio.getStreamMaxVolume(stream)),
                                )
                        }
                },
            )
            .put(
                "stream_level_unit_note",
                "streams 里的 level/min_level/max_level 是系统音量档位（整数索引），不是百分比；换成百分比要用自己的 min/max，别假设 0 到 100。",
            )
            .also(::virtualScreenAudio)
    }

    /**
     * 屏里 App 的静音结论只走这条观测通道：用户主屏上一点都不显示。
     * adb 不可用、没屏或持有者没写结论时整个字段不存在，工具结果和以前一样。
     */
    private fun virtualScreenAudio(json: JSONObject) {
        val observation = runCatching { AdbDisplayHolder.readState()?.audioObservation() }.getOrNull()
        if (observation != null) json.put("virtual_screen_audio", observation)
    }

    fun display(): JSONObject =
        JSONObject()
            .put("ok", true)
            .put("tool", "get_display_state")
            .put("brightness_percent", brightness() ?: JSONObject.NULL)
            .put(
                "auto_brightness",
                Settings.System.getInt(
                    context.contentResolver,
                    Settings.System.SCREEN_BRIGHTNESS_MODE,
                    0,
                ) == 1,
            )
            .put(
                "auto_rotate",
                Settings.System.getInt(
                    context.contentResolver,
                    Settings.System.ACCELEROMETER_ROTATION,
                    0,
                ) == 1,
            )
            .put(
                "screen_timeout_seconds",
                Settings.System.getLong(
                    context.contentResolver,
                    Settings.System.SCREEN_OFF_TIMEOUT,
                    0,
                ) / 1000,
            )

    fun brightness(args: JSONObject): JSONObject {
        val percent = PhoneOperation.integer(args, "percent", 0, 100).toInt()
        val before =
            brightness()
                ?: return DeviceToolContract.failure("BRIGHTNESS_UNAVAILABLE", "此系统不支持可靠的百分比亮度接口")
        val result = execute("cmd display set-brightness $percent --unit percentage")
        val after = brightness()
        val verified = result.ok && after != null && abs(after - percent) <= 1.0
        return DeviceMutationResult.observed(
                "set_brightness",
                DeviceToolContract.appUserId(context),
                "device",
                before,
                after,
                percent,
                result.ok,
                failureCode = DeviceMutationResult.failureCodeOf(result),
                matchesExpected = verified,
            )
            .put("actual_percent", after ?: JSONObject.NULL)
    }

    fun timeout(args: JSONObject): JSONObject {
        val seconds = PhoneOperation.integer(args, "seconds", 15, 1800)
        val key = Settings.System.SCREEN_OFF_TIMEOUT
        val before = Settings.System.getLong(context.contentResolver, key, -1)
        val result =
            execute(
                "settings --user ${DeviceToolContract.appUserId(context)} put system $key ${seconds * 1000}"
            )
        val after = Settings.System.getLong(context.contentResolver, key, -1)
        return DeviceMutationResult.observed(
                "set_screen_timeout",
                DeviceToolContract.appUserId(context),
                "app_user",
                before,
                after,
                seconds * 1000,
                result.ok,
                failureCode = DeviceMutationResult.failureCodeOf(result),
            )
            // 同一个量在这条链上有两种刻度：系统列存毫秒、入参与读状态都按秒。
            // 不把单位写进结果，模型就会把 after=30000 当成 30000 秒。
            .put(
                "timeout_unit_note",
                "before/after/expected 是系统列 screen_off_timeout 的原始值，单位毫秒；" +
                    "入参 seconds 与 get_sound_state.screen_timeout_seconds 是秒（1 秒=1000）。",
            )
    }

    fun dnd(args: JSONObject): JSONObject {
        val mode = PhoneOperation.text(args, "mode", true, 20)
        val expected =
            DeviceDisturbLegend.filterFor(mode ?: "")
                ?: PhoneOperation.error("INVALID_ARGUMENT", "勿扰模式无效，可选 off/priority/alarms/silent")
        val command =
            DeviceDisturbLegend.commandToken(mode ?: "")
                ?: PhoneOperation.error("INVALID_ARGUMENT", "勿扰模式无效")
        val manager = context.getSystemService(NotificationManager::class.java)
        val zenBefore = Settings.Global.getInt(context.contentResolver, "zen_mode", -1)
        val before = manager?.currentInterruptionFilter
        // 原先这里写的是"当前值等于期望值就不发命令"：判定轴一旦选错（以前拿 android.jar 里没有公开常量的
        // zen_mode 数字当档位表抄，2/3 两档还抄反了），手机其实正处在另一档，
        // 工具一条命令都不发就报"已经是了"。命令本身幂等，多发一次只多一次 shell 往返，
        // 换来的是"读回来的档位确实出自这一次写入"。
        val execution = execute("cmd notification set_dnd $command")
        val after = manager?.currentInterruptionFilter
        val zenAfter = Settings.Global.getInt(context.contentResolver, "zen_mode", -1)
        return DeviceMutationResult.observed(
                "set_do_not_disturb",
                DeviceToolContract.appUserId(context),
                "device",
                before,
                after,
                expected,
                execution.ok,
                // 通道没通时命令根本没发出去；把执行器的码带出去，别压成"未确认"。
                failureCode = DeviceMutationResult.failureCodeOf(execution),
            )
            .put("mode", mode ?: JSONObject.NULL)
            // before/after/expected 现在同在一根轴上（currentInterruptionFilter 的公开档位），
            // 判定才是判得动的；档位名一并给，系统另一套内部编号只当原始诊断值带着走。
            .put("before_mode", DeviceDisturbLegend.filterName(before) ?: JSONObject.NULL)
            .put("after_mode", DeviceDisturbLegend.filterName(after) ?: JSONObject.NULL)
            .put("expected_mode", DeviceDisturbLegend.filterName(expected) ?: JSONObject.NULL)
            .put("zen_mode_before", zenBefore)
            .put("zen_mode_after", zenAfter)
            .put("disturb_numbering_note", DeviceDisturbLegend.legendNote())
    }

    private fun brightness(): Double? {
        val result = execute("cmd display get-brightness --unit percentage")
        return if (result.ok && !result.truncated)
            result.stdout.trim().toDoubleOrNull()?.takeIf { it.isFinite() && it in 0.0..100.0 }
        else null
    }
}
