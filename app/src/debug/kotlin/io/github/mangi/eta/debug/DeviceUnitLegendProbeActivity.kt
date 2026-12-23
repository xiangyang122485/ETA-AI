package io.github.mangi.eta.debug

import android.app.Activity
import android.app.NotificationManager
import android.media.AudioManager
import android.os.Bundle
import android.provider.Settings
import io.github.mangi.eta.agent.device.AdbPrivilegedCommandChannel
import io.github.mangi.eta.agent.device.BoundedRootCommandExecutor
import io.github.mangi.eta.agent.device.RootAccess
import io.github.mangi.eta.agent.tool.device.AgentStructuredDeviceTools
import io.github.mangi.eta.agent.tool.VolumeWrite
import io.github.mangi.eta.core.AndroidAgentLogger
import java.io.File
import org.json.JSONObject

/**
 * 单位与档位口径探针：在**装机进程内**调这四条工具，把模型真正看见的那份 JSON 的列名与档位读数落进一个文件。
 *
 * 为什么还要这么跑一次：#149 那批改动（`min_level`/`max_level`/`level_unit_note`、`before_mode`/`after_mode`/
 * `expected_mode`、`band_name`/`security_name`/`hotspot_code_note`）离机单测全绿，但单测喂的是夹具；
 * 这些列在真机上是否**真的长出来**、读回来的数字是不是本机那套档位，只有装机才答得出。
 * 走模型那一轮要占他的额度、还要在主屏点输入框，所以照 #138 那条已经跑通的路子：
 * 只依赖 `am start`，直接构造与生产同一条执行器（[AdbPrivilegedCommandChannel]），不碰界面也不碰模型。
 *
 * 落盘的只有列名、布尔判据与本机档位数字。**热点名称与口令、闹钟标签一律不写**——
 * 热点那一条只记 `has_ssid`/`has_password` 这种"有没有"，值一个字都不落。
 *
 * 两条会改状态的路径自带还原：音量按当前档位换算成 percent 发一遍，跑完用**系统命令**把原档位写回并核对
 * （App 内那条写不回去，见 [volumeLattice]）；
 * 勿扰按 alarms → off 的顺序各设一次，结束正落回装机前的"关闭"，最后再读一次系统档位自证。
 *
 * am start --display 63 -n io.github.mangi.eta.dev/io.github.mangi.eta.debug.DeviceUnitLegendProbeActivity
 * 读数：run-as io.github.mangi.eta.dev cat files/device-units.txt
 * 只量音量两条门的逐档实测：加 `--ez lattice true`，读数在 `files/device-volume-lattice.txt`。
 */
class DeviceUnitLegendProbeActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val lattice = intent?.getBooleanExtra(EXTRA_LATTICE, false) == true
        Thread {
            val lines = runCatching { if (lattice) volumeLattice() else probe() }
                .getOrElse { listOf("probe_failed=${it.javaClass.simpleName}:${it.message}") }
            runCatching {
                File(filesDir, if (lattice) LATTICE_OUT_FILE else OUT_FILE).writeText(lines.joinToString("\n") + "\n")
            }
            runOnUiThread { finish() }
        }.start()
    }

    /**
     * 本机音量档位的真实格距：`set_volume` 把 percent 线性换算成索引，2026-10-30 装机实测写 49 读回 50。
     *
     * 到底是"某些索引根本不认"还是"写下去会被圆到相邻档"，只有把这一段索引逐个写一遍再读回才知道。
     * 只碰 STREAM_MEDIA（这条不会像铃声/通知那样叮一声），跑完把原档位写回并核对。
     */
    /**
     * 音量两条门的逐档实测：系统命令门 vs App 内 AudioManager 门。
     *
     * 上一轮（2026-10-30 22:43）只试了 App 内那条：18 个索引逐个写、逐个读回全是 50，而当时把写调用包在
     * `runCatching` 里**没记异常**——所以分不清"系统丢弃"与"抛了异常"。这一轮两条门一起跑：
     * ① 系统命令逐档写，每档都用两条门各读一次（既证门能用，也证 App 内的读数会不会落后于系统）；
     * ② App 内那条写一个离当前档位 7 档的值，异常照抄下来；
     * ③ 最后**一定**用系统命令把原档位写回并核对——用它还原才谈得上还原。
     * 只碰 STREAM_MUSIC（铃声/通知会叮一声），跑完落回原档位。
     */
    private fun volumeLattice(): List<String> = BoundedRootCommandExecutor(
        AndroidAgentLogger,
        rootAvailable = { RootAccess.isGranted },
        channel = AdbPrivilegedCommandChannel,
    ).use { executor ->
        val audio = getSystemService(AudioManager::class.java) ?: return@use listOf("lattice skipped(no audio service)")
        val appOriginal = runCatching { audio.getStreamVolume(AudioManager.STREAM_MUSIC) }.getOrDefault(-1)
        val shellOriginal = shellLevel(executor)
        val min = runCatching { audio.getStreamMinVolume(AudioManager.STREAM_MUSIC) }.getOrDefault(0)
        val max = runCatching { audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC) }.getOrDefault(-1)
        val original = shellOriginal ?: appOriginal
        if (original < 0 || max < min) {
            return@use listOf("lattice skipped(cannot read) app=$appOriginal shell=$shellOriginal min=$min max=$max")
        }
        val out = mutableListOf(
            "lattice stream=media min=$min max=$max app_original=$appOriginal shell_original=$shellOriginal",
        )
        val pairs = LATTICE_SAMPLES.filter { it in min..max }.map { wanted ->
            val write = runCatching { executor.execute(VolumeWrite.writeCommand(AudioManager.STREAM_MUSIC, wanted)) }
            LatticeRow(
                wanted = wanted,
                shell = shellLevel(executor),
                app = runCatching { audio.getStreamVolume(AudioManager.STREAM_MUSIC) }.getOrDefault(-1),
                error = write.exceptionOrNull()?.javaClass?.simpleName
                    ?: write.getOrNull()?.takeIf { !it.ok }?.let { "rc=${it.exitCode} code=${it.errorCode}" },
            )
        }
        out += "lattice shell_door " + pairs.joinToString(" ") { "${it.wanted}->s${it.shell}/a${it.app}" }
        out += "lattice shell_exact=${pairs.count { it.shell == it.wanted }} of=${pairs.size}" +
            " app_disagree=${pairs.count { it.app != it.shell }}" +
            " write_errors=${pairs.count { it.error != null }} first_error=${pairs.firstOrNull { it.error != null }?.error ?: "-"}"
        // App 内那条门：写一个明显不同的档位，把异常原样记下来——上一轮缺的就是这一格。
        val offTarget = (original + 7).coerceIn(min, max)
        val appAttempt = runCatching { audio.setStreamVolume(AudioManager.STREAM_MUSIC, offTarget, 0) }
        val appAfterAttempt = runCatching { audio.getStreamVolume(AudioManager.STREAM_MUSIC) }.getOrDefault(-1)
        out += "lattice app_door wrote=$offTarget app_read=$appAfterAttempt shell_read=${shellLevel(executor)}" +
            " failure=${appAttempt.exceptionOrNull()?.let { "${it.javaClass.simpleName}:${it.message}" } ?: "none"}"
        runCatching { executor.execute(VolumeWrite.writeCommand(AudioManager.STREAM_MUSIC, original)) }
        val restoredShell = shellLevel(executor)
        val restoredApp = runCatching { audio.getStreamVolume(AudioManager.STREAM_MUSIC) }.getOrDefault(-1)
        out += "lattice final=$original restored_shell=$restoredShell restored_app=$restoredApp" +
            " ok=${restoredShell == original}"
        out
    }

    private fun probe(): List<String> = BoundedRootCommandExecutor(
        AndroidAgentLogger,
        rootAvailable = { RootAccess.isGranted },
        channel = AdbPrivilegedCommandChannel,
    ).use { executor ->
        val tools = AgentStructuredDeviceTools(
            context = this,
            logger = AndroidAgentLogger,
            root = executor,
            rootAvailable = { true },
            colorOs = { false },
        )
        val out = mutableListOf(
            "channel=${AdbPrivilegedCommandChannel.name} root=${runCatching { RootAccess.isGranted }.getOrNull()}",
        )
        out += soundState(tools)
        out += hotspot(tools)
        out += volume(tools, executor)
        out += disturb(tools)
        out += finalState()
        out
    }

    /** `get_sound_state`：每条流都得带 `min_level`/`max_level`，否则模型只能按 0 到 100 猜。 */
    private fun soundState(tools: AgentStructuredDeviceTools): List<String> {
        val json = call(tools, "get_sound_state", JSONObject()) ?: return listOf("sound returned nothing")
        val out = mutableListOf(columns("get_sound_state", json, SOUND_KEYS))
        val note = json.optString("disturb_numbering_note")
        out += "sound_notes numbering=${note.isNotEmpty()} measured_pair=${MEASURED_PAIR in note}" +
            " stream_unit=${json.optString("stream_level_unit_note").isNotEmpty()}" +
            " dnd_mode=${json.has("do_not_disturb_mode")} dnd_number=${json.opt("do_not_disturb")}"
        val streams = json.optJSONObject("streams")
        STREAM_NAMES.forEach { name ->
            val row = streams?.optJSONObject(name)
            if (row == null) {
                out += "stream=$name absent"
                return@forEach
            }
            val level = row.optInt("level", -1)
            val minReadable = row.opt("min_level") is Int
            val min = row.optInt("min_level", -1)
            val max = row.optInt("max_level", -1)
            out += "stream=$name level=$level min=${row.opt("min_level")} max=$max" +
                " min_readable=$minReadable in_range=${minReadable && level in min..max}" +
                " plain_0_100_assumption_wrong=${max != 100 || (minReadable && min != 0)}"
        }
        return out
    }

    /** `get_hotspot`：只记列在不在、频段与加密的数字与档位名配没配上；名称与口令的值不落盘。 */
    private fun hotspot(tools: AgentStructuredDeviceTools): List<String> {
        val json = call(tools, "get_hotspot", JSONObject()) ?: return listOf("hotspot returned nothing")
        val out = mutableListOf(columns("get_hotspot", json, HOTSPOT_KEYS))
        out += "hotspot enabled=${json.opt("enabled")} withheld=${json.has("credentials_withheld")}" +
            " has_ssid=${json.has("ssid")} has_password=${json.has("password")}" +
            " band=${json.opt("band")} band_name=${json.has("band_name")}" +
            " security=${json.opt("security")} security_name=${json.has("security_name")}" +
            " code_note=${json.has("hotspot_code_note")} notice=${json.has("notice")}" +
            " code=${json.optString("code", "-")}"
        return out
    }

    /**
     * `set_volume`：写入**之前**先把三处读数取齐，再让工具按换算出的 percent 写一遍，跑完核对能回到原值。
     *
     * percent 是整数、档位也是整数索引，换算两头都向下取整，所以"把当前档位原样发回去"在本机不是空操作
     * （实测 50 → 33% → 49）。这一格因此只证 `after` 落在 `expected` 上、以及还原走得动，不假装零副作用。
     *
     * 还原必须走系统命令那条门：App 内 `setStreamVolume` 在本机后台进程里被系统丢弃（见 [volumeLattice]），
     * 用它还原等于没还原。
     */
    private fun volume(tools: AgentStructuredDeviceTools, executor: BoundedRootCommandExecutor): List<String> {
        val audio = getSystemService(AudioManager::class.java) ?: return listOf("volume skipped(no audio service)")
        val before = runCatching { audio.getStreamVolume(AudioManager.STREAM_MUSIC) }.getOrDefault(-1)
        val min = runCatching { audio.getStreamMinVolume(AudioManager.STREAM_MUSIC) }.getOrNull() ?: 0
        val max = runCatching { audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC) }.getOrDefault(-1)
        // 三处读数必须都是写入之前的：探针 App 内、系统命令、工具自己报的 before（后一格要等它返回才拿得到，但取的是写之前那一次）。
        val shellBefore = shellLevel(executor)
        val percent = if (before < 0 || max <= min) 0 else (((before - min) * 100.0) / (max - min)).toInt().coerceIn(0, 100)
        val json = call(tools, "set_volume", JSONObject().put("stream", "media").put("percent", percent))
            ?: return listOf("set_volume returned nothing")
        val out = mutableListOf(columns("set_volume", json, VOLUME_KEYS))
        val toolBefore = json.optInt("before", -2)
        val toolAfter = json.optInt("after", -2)
        val expected = json.optInt("expected", -2)
        val shellAfter = shellLevel(executor)
        var restored = before < 0 || shellAfter == before
        if (!restored) {
            runCatching { executor.execute(VolumeWrite.writeCommand(AudioManager.STREAM_MUSIC, before)) }
            restored = shellLevel(executor) == before
        }
        out += "volume media app_before=$before shell_before=$shellBefore tool_before=$toolBefore sent_percent=$percent" +
            " expected=$expected tool_after=$toolAfter shell_after=$shellAfter" +
            " tool_min=${json.opt("min_level")} tool_max=${json.opt("max_level")}" +
            " channel=${json.optString("write_channel", "-")} unit_note=${json.optString("level_unit_note").isNotEmpty()}" +
            " channel_note=${json.optString("write_channel_note").isNotEmpty()}" +
            " ok=${json.optBoolean("ok")} code=${json.optString("code", "-")}" +
            " exact_landing=${toolAfter == expected && shellAfter == expected}" +
            " restored=$restored same_axis=${before == shellBefore && before == toolBefore}"
        return out
    }

    /** 系统命令读回来的媒体档位；**用生产那份解析器**读，这样探针证的就是模型真正看见的那条路。读不出就 null，不猜。 */
    private fun shellLevel(executor: BoundedRootCommandExecutor, stream: Int = AudioManager.STREAM_MUSIC): Int? =
        runCatching { VolumeWrite.parseLevel(executor.execute(VolumeWrite.readCommand(stream)).stdout) }.getOrNull()

    /**
     * `set_do_not_disturb`：按 alarms → off 各设一次（结束落回装机前的关闭）。
     *
     * 这一条要证的正是 #149 抓到的那个坑：判定与档位名必须同在一根轴上，而 `zen_mode` 那套内部编号
     * 必须**按本机实测对照**才对得上——`alarms` 是公开 4、内部 3；`off` 是公开 1、内部 0。
     */
    private fun disturb(tools: AgentStructuredDeviceTools): List<String> {
        val out = mutableListOf<String>()
        for (step in DISTURB_WALK) {
            val json = call(tools, "set_do_not_disturb", JSONObject().put("mode", step.mode))
            if (json == null) {
                out += "dnd[${step.mode}] returned nothing"
                continue
            }
            out += columns("set_do_not_disturb[${step.mode}]", json, DND_KEYS)
            val after = json.optInt("after", -1)
            val zenAfter = json.optInt("zen_mode_after", -1)
            out += "dnd[${step.mode}] ok=${json.optBoolean("ok")} status=${json.optString("status", "-")}" +
                " before=${json.opt("before")} after=$after expected=${json.opt("expected")}" +
                " public_match=${after == step.publicFilter}" +
                " before_mode=${json.opt("before_mode")} after_mode=${json.opt("after_mode")} expected_mode=${json.opt("expected_mode")}" +
                " name_match=${json.optString("after_mode") == step.mode}" +
                " zen_before=${json.opt("zen_mode_before")} zen_after=$zenAfter zen_match=${zenAfter == step.zenMode}" +
                " numbering_note=${json.optString("disturb_numbering_note").contains(MEASURED_PAIR)}" +
                " code=${json.optString("code", "-")}"
        }
        return out
    }

    /** 探针自己收的尾：勿扰必须还是装机前那一档，媒体音量必须回到原档位。 */
    private fun finalState(): List<String> {
        val filter = runCatching { getSystemService(NotificationManager::class.java)?.currentInterruptionFilter }.getOrNull()
        val zen = runCatching { Settings.Global.getInt(contentResolver, "zen_mode", -1) }.getOrDefault(-1)
        val media = getSystemService(AudioManager::class.java)?.let { audio ->
            runCatching { audio.getStreamVolume(AudioManager.STREAM_MUSIC) }.getOrNull()
        }
        return listOf("final filter=$filter mode=${modeName(filter)} zen=$zen media_level=$media")
    }

    private fun modeName(filter: Int?): String? = when (filter) {
        1 -> "off"
        2 -> "priority"
        3 -> "silent"
        4 -> "alarms"
        else -> null
    }

    private fun call(tools: AgentStructuredDeviceTools, name: String, args: JSONObject): JSONObject? =
        runCatching { tools.execute(name, JSONObject(args.toString()))?.content }
            .getOrNull()?.let { runCatching { JSONObject(it) }.getOrNull() }

    /** 直接报"这一批约定要落地的列里，这份结果缺了哪几列"——缺列就是改动没真跑进模型可见的那份 JSON。 */
    private fun columns(tool: String, json: JSONObject, expected: List<String>): String {
        val missing = expected.filterNot { json.has(it) }
        return "columns=$tool ok=${json.optBoolean("ok")} code=${json.optString("code", "-")}" +
            " expected=${expected.size} missing=${missing.joinToString("+").ifEmpty { "-" }}" +
            " keys=${json.keys().asSequence().sorted().joinToString("+")}"
    }

    private data class DisturbStep(val mode: String, val publicFilter: Int, val zenMode: Int)

    /** 逐档实测的一行：请求的索引、系统命令读回的、App 内读回的，以及写命令本身的毛病（没有就 null）。 */
    private data class LatticeRow(val wanted: Int, val shell: Int?, val app: Int, val error: String?)

    private companion object {
        const val OUT_FILE = "device-units.txt"
        const val LATTICE_OUT_FILE = "device-volume-lattice.txt"
        const val EXTRA_LATTICE = "lattice"

        /** 关键在 45–55 这一段：装机那轮就是"写 49 读回 50"，要看这是格距还是别毛病。 */
        val LATTICE_SAMPLES = listOf(0, 10, 25, 40, 45, 46, 47, 48, 49, 50, 51, 52, 55, 60, 75, 100, 125, 150)

        /** 说明串里那条实测对照的关键词：结果里带的必须是本机量出来的那一张，不是旧那句"没有公开定义"。 */
        const val MEASURED_PAIR = "2=全部静音"

        val STREAM_NAMES = listOf("media", "ring", "notification", "alarm", "voice_call", "system")

        val SOUND_KEYS = listOf(
            "ok", "tool", "ringer_mode", "do_not_disturb", "do_not_disturb_mode",
            "disturb_numbering_note", "streams", "stream_level_unit_note",
        )
        val HOTSPOT_KEYS = listOf("ok", "tool", "enabled")
        val VOLUME_KEYS = listOf(
            "ok", "tool", "before", "after", "expected", "command_accepted", "changed", "verified", "status",
            "stream", "percent", "level", "min_level", "max_level", "level_unit_note",
            "write_channel", "write_channel_note",
        )
        val DND_KEYS = listOf(
            "ok", "tool", "before", "after", "expected", "verified", "status", "mode",
            "before_mode", "after_mode", "expected_mode", "zen_mode_before", "zen_mode_after", "disturb_numbering_note",
        )

        /** 走完这两档：公开档位与本机内部编号都按 2026-10-30 量到的对照钉住；结束落回"关闭"，与装机前一致。 */
        val DISTURB_WALK = listOf(
            DisturbStep("alarms", publicFilter = 4, zenMode = 3),
            DisturbStep("off", publicFilter = 1, zenMode = 0),
        )
    }
}