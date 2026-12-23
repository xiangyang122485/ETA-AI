package io.github.mangi.eta.agent.tool

import io.github.mangi.eta.agent.device.BoundedRootCommandExecutor
import org.json.JSONObject
import io.github.mangi.eta.agent.tool.device.DeviceMutationResult

/**
 * `set_volume` 的写门、读回与口径。
 *
 * 抽出来只为有一条写得动判据的地方：真正的判断是"哪扇门的话算数"，而 `DeviceStateMutations` 要系统服务。
 *
 * 本机（vivo，安卓 16）2026-10-30 装机实测：
 * - App 内 `AudioManager.setStreamVolume` 的调用**到了 AudioService**（`dumpsys audio` 的事件日志逐条记着
 *   `setStreamVolume(stream:STREAM_MUSIC index:49 flags:0x0 oldIndex:50) from io.github.mangi.eta.dev`），
 *   没有抛异常，但档位一动不动、后面也没有 `VOLUME_CHANGED`；逐个索引试了 18 次，全一样。
 * - 同一时刻以 ADB 身份跑 `cmd audio set-volume 3 100` 立刻 `sending VOLUME_CHANGED ... index:100 (was:50)`。
 * - 索引量程是连续的：0/1/10/25/40/45/46/49/50/51/55/60/75/100/125/149/150 逐个写逐个读回，**没有一个被圆到相邻档**。
 *   所以"percent 换算出的索引不合法"这个解释已经排除，读回差一档就是没写进去。
 *
 * 丢弃发生在系统侧（同一次 dump 里有 `## Hardening enforcement` 段和 `mHardeningOverride=0`，
 * 安卓 15 起的音频加固也在拦别的 App 的音量调用），但那份日志点名的是别人，不是我们——
 * 所以这里只说"App 内这条路被丢弃"这一条观测到的事实，不把原因写成已证实。
 */
internal object VolumeWrite {

    /** 结果里 `write_channel` 的两个取值：走系统命令，还是走 App 内 AudioManager。 */
    const val CHANNEL_SHELL = "cmd_audio"
    const val CHANNEL_MANAGER = "audio_manager"

    private val LEVEL = Regex("->\\s*(-?\\d+)")

    fun readCommand(stream: Int): String = "cmd audio get-stream-volume $stream"

    fun writeCommand(stream: Int, level: Int): String = "cmd audio set-volume $stream $level"

    /** `cmd audio` 的回执形如 `AudioManager.getStreamVolume(3) -> 50`；认不出数字就当没读到，不许猜。 */
    fun parseLevel(stdout: String): Int? = LEVEL.find(stdout)?.groupValues?.get(1)?.toIntOrNull()

    /**
     * 把"写之前 / 写 / 写之后读回"三段结果拼成给模型看的那一份。
     *
     * 三种没成功要分开：命令本身没被接受、命令接受了但读回还是原档位（本机实测的丢弃就是这种）、
     * 以及压根没读到档位。第三种不许圆成前两种。
     */
    fun report(
        userId: Int,
        streamName: String,
        percent: Int,
        min: Int,
        max: Int,
        before: Int?,
        after: Int?,
        expected: Int,
        channel: String,
        commandAccepted: Boolean,
        /** 写入命令没被接受时执行器给的码；null 才退回笼统的 VOLUME_WRITE_REJECTED。 */
        commandFailureCode: String? = null,
        /** 没走成系统音量命令、退到 App 内接口时，探路那条命令的失败码。 */
        probeFailureCode: String? = null,
    ): JSONObject {
        val moved = after != null && after != before
        val result =
            DeviceMutationResult.observed(
                "set_volume",
                userId,
                "device",
                before,
                after,
                expected,
                commandAccepted,
                failureCode =
                    when {
                        !commandAccepted -> commandFailureCode ?: "VOLUME_WRITE_REJECTED"
                        after == null -> "VOLUME_LEVEL_UNREADABLE"
                        !moved -> "VOLUME_WRITE_IGNORED"
                        else -> "STATE_CHANGE_UNCONFIRMED"
                    },
            )
        result.put("stream", streamName).put("percent", percent).put("level", after ?: JSONObject.NULL)
            .put("min_level", min).put("max_level", max)
            .put("write_channel", channel)
            .put(
                "level_unit_note",
                "before/after/expected 与 level/min_level/max_level 都是系统音量档位（整数索引），不是百分比；" +
                    "要百分比看同一结果里的 percent，最小档位不一定是 0。本机实测 0 到最大档之间的每个整数索引都认，" +
                        "不存在「写下去被圆到相邻档」。",
            )
            .put(
                "write_channel_note",
                "档位与本次写入使用的通道由 write_channel 说明：$CHANNEL_SHELL=系统音量命令（ADB 身份），" +
                    "$CHANNEL_MANAGER=应用内音频接口。本机实测后一条通道在后台进程会被系统静默丢弃；" +
                    "调用可发出且不报错，但档位不变，因此只能以读回结果判定。",
            )
        // 退到 App 内接口不是"没发生"：探路那条命令为什么没走通要留在结果里。
        if (probeFailureCode != null) result.put("shell_channel_failure_code", probeFailureCode)
        if (result.optBoolean("ok")) return result
        if (!result.has("notice")) {
            result.put(
                "notice",
                when (result.optString("code")) {
                    "VOLUME_LEVEL_UNREADABLE" ->
                        "本次未读到该通道的音量档位，无法判断是否修改成功；这不代表音量保持原值，" +
                            "间隔数秒后重新读取该通道档位"
                    "VOLUME_WRITE_REJECTED" ->
                        "系统未接受本次音量修改（命令未通过）；档位是否变化以读回为准，不要直接重复操作"
                    "VOLUME_WRITE_IGNORED" ->
                        "请求已发出且未报错，但读回的档位仍为修改前的取值；本机 App 内音频接口" +
                            "在后台进程修改音量会被系统丢弃（本机实测）。重试同一条调用不会生效：" +
                            "需将 Eta 切换到前台，或改用 ADB 身份通道（write_channel=$CHANNEL_SHELL）"
                    else -> "命令已提交但读回的档位不等于目标档位，先读取当前档位再决定下一步"
                },
            )
        }
        if (probeFailureCode != null) {
            result.put(
                "notice",
                result.optString("notice") +
                    " 另外，这次系统音量命令没能走通（$probeFailureCode），走的是 App 内接口，写入可能被系统丢弃。",
            )
        }
        return result
    }
}
