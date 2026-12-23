package io.github.mangi.eta.agent.display

import android.content.Context
import android.os.Process
import io.github.mangi.eta.agent.accessibility.AgentDisplayTarget
import io.github.mangi.eta.agent.device.PrivilegedShell
import io.github.mangi.eta.agent.adb.AdbException
import io.github.mangi.eta.agent.device.DeviceToolContract
import org.json.JSONObject

/**
 * 设备侧那块屏在 App 这边的账本：谁在守、守到哪一秒、屏号是多少。
 *
 * 唯一信息来源是持有者每 2 秒重写的 `status` 文件，而 App 进程读不了 `/data/local/tmp`
 * （SELinux: shell_data_file），所以每一条都要过 Eta 自己的 adb 会话。也就是说这个类同时是
 * "adb 身份好不好用"的探针：连不上时它给的是明确错误码，不会假装屏还在。
 */
internal data class AdbDisplayState(
    val state: String,
    val pid: Int,
    val displayId: Int,
    val name: String,
    val width: Int,
    val height: Int,
    val densityDpi: Int,
    /** 1=框架认它可信，0=建出来了但不可信，-1=读不出来。不可信就不能对用户承诺"键盘不回主屏"。 */
    val trusted: Int,
    /** 截止时刻（epoch 毫秒）：持有者到点自己 release。0 = 已收尾，不是"永不关闭"。 */
    val deadlineEpochMs: Long,
    val updatedEpochMs: Long,
    val flagsApplied: Int,
    val flagsSkipped: String,
    val error: String,
    /** 1 = 持有者**主动拒绝**了这次关闭：屏里的 App 搬不出去，而主动关闭宁可保留屏（见 AdbTaskHandoff）。 */
    val sinkRefused: Boolean = false,
    /**
     * 屏里 App 的声音有没有真被按住，持有者**实测**回来的：
     * `off` 功能没起 / `idle` 屏里没 App / `pending` 推了还没测到 / `silent` 全静音 / `leaky` 还在出声。
     * 只有 leaky 才是"没按住"，其余都不能当成对用户承诺过的证据。
     */
    val audio: String = "",
    /** 被推了静音的包名，`+` 连接。 */
    val audioMuted: String = "",
    /** `leak:` 还在出声的包、`unconfirmed:` 认不出 uid 的包，空格分隔；干净时为空。 */
    val audioDetail: String = "",
    /**
     * 屏里那个 App 此刻是不是被降载到了用户主屏上。
     *
     * 这是设备侧回读到的事实（任务真的挂在 0 号屏上才算 true），不是"命令发出去了"。
     * true 的时候整块虚拟屏对 App 侧要当成"没有屏"：动作、涟漪、输入法都跟着那个 App 搬到主屏去。
     */
    val parked: Boolean = false,
    val parkTask: Int = 0,
    val parkPackage: String = "",
    /**
     * 出画面此刻接着谁（设备侧回读，不是我们发了什么命令）：
     * `sink`＝持有者自己的空面；`pending`＝正在换；`stream`＝观看页那块面；`failed`＝换失败。
     *
     * 空 = 这一版持有者没报这个字段（旧持有者/PC 探针），调用方不许把空当成任何一种结论。
     */
    val surface: String = "",
    /** 换面失败的原话（设备侧）；空 = 没失败过。 */
    val surfaceError: String = "",
    /**
     * 最近一次搬运的结论：屏里**没有 App 可搬**（代理还没拉起任何东西）。
     *
     * 和 [parkError] 分开是因为要办的事不同：这个是"还没到时候"，不该把他带去看那块空屏，
     * 也不该报成故障。只有设备侧明确回读成这个结论时才为 true。
     */
    val parkEmpty: Boolean = false,
    /** 最近一次搬不动的原因，设备侧原话；空 = 这一世没搬失败过。 */
    val parkError: String = "",
    /**
     * 持有者**已经消费**的最后一条命令（`park`/`unpark`/`hold`/`stop`）。
     *
     * 回执要认这个而不是认时间戳：状态文件每 2 秒被心跳重写一次，只比时间戳会把上一轮留下的
     * [parkError] 当成本次的回执——于是"重试一次其实会成功的搬运"被报成失败，而他主屏上的幕布还盖着。
     * 空 = 这一世还没消费过任何命令。
     */
    val applied: String = "",
    /**
     * 持有者退出时 `releaseVirtualDisplay` 的原始异常，空 = 屏真的关掉了。
     *
     * 非空就是"这块屏还挂在设备上、但已经没有活着的持有者"：这时候谁都不能对用户说已关闭，
     * 而 App 这一侧也再没有命令通道能关它——只能如实讲，让他决定去 adb 里处理。
     */
    val releaseFailed: String = "",
    /** 屏里此刻有哪些 App（ATMS 根任务名，`+` 连接；含 Eta 自身）。空 = 屏里没有任务。 */
    val packages: Set<String> = emptySet(),
) {
    val isHolding: Boolean get() = state == "holding"

    /** 心跳还在不在：轮询周期 2 秒，给三个周期的余量，超过就当持有者已经死了。 */
    fun isAlive(nowEpochMs: Long = System.currentTimeMillis()): Boolean =
        isHolding && nowEpochMs - updatedEpochMs < ALIVE_WINDOW_MS

    /** 还剩多久自动关；屏已经不在就是 0，界面据此决定显示倒计时还是"没有屏"。 */
    fun remainingMillis(nowEpochMs: Long = System.currentTimeMillis()): Long =
        if (!isHolding) 0L else (deadlineEpochMs - nowEpochMs).coerceAtLeast(0L)

    /**
     * 屏里 App 的静音结论，给**代理**看的观测块；用户界面上一个字都不显示，代理是它唯一的读者。
     *
     * 值来自持有者按 uid 实测 AudioFlinger 的增益，不是"命令发出去了"：所以只有 `silent` 能说是按住，
     * `leaky` 必须明说还在出声，`pending` 只能说没验过。屏不在、或持有者压根没写这个结论时返回 null，
     * 调用方就整个字段不出现——缺证据不等于静音，这一条不能靠默认值蒙过去。
     */
    fun audioObservation(): JSONObject? {
        if (!isHolding || audio.isBlank()) return null
        return JSONObject()
            .put("display_id", displayId)
            .put("status", audio)
            .put("muted", audioMuted)
            .put("detail", audioDetail)
            .put(
                "meaning",
                when (audio) {
                    "silent" -> "该屏上的应用经实测未发声"
                    "leaky" -> "该屏上的应用仍在发声，不应视为已静音：$audioDetail"
                    "pending" -> "已下发静音指令，尚未经实测确认：$audioDetail"
                    "idle" -> "该屏当前没有应用"
                    else -> "虚拟屏静音未启用"
                },
            )
    }

    companion object {
        const val ALIVE_WINDOW_MS = 8_000L

        /** 出画面接在观看页那块面上；其余取值见 [surface]。 */
        const val SURFACE_STREAM = "stream"
        const val SURFACE_FAILED = "failed"

        fun parse(raw: String): AdbDisplayState? {
            val json = runCatching { JSONObject(raw.trim()) }.getOrNull() ?: return null
            if (json.optInt("version") != AdbDisplayHost.PROTOCOL_VERSION) return null
            return AdbDisplayState(
                state = json.optString("state"),
                pid = json.optInt("pid"),
                displayId = json.optInt("display_id", -1),
                name = json.optString("name"),
                width = json.optInt("width"),
                height = json.optInt("height"),
                densityDpi = json.optInt("density_dpi"),
                trusted = json.optInt("trusted", -1),
                deadlineEpochMs = json.optLong("deadline_epoch_ms"),
                updatedEpochMs = json.optLong("updated_epoch_ms"),
                flagsApplied = json.optInt("flags_applied"),
                flagsSkipped = json.optString("flags_skipped"),
                error = json.optString("error"),
                sinkRefused = json.optInt("sink_refused") == 1,
                audio = json.optString("audio"),
                audioMuted = json.optString("audio_muted"),
                audioDetail = json.optString("audio_detail"),
                parked = json.optInt("parked") == 1,
                parkTask = json.optInt("park_task"),
                parkPackage = json.optString("park_package"),
                parkEmpty = json.optInt("park_empty") == 1,
                parkError = json.optString("park_error"),
                applied = json.optString("applied"),
                releaseFailed = json.optString("release_failed"),
                surface = json.optString("surface"),
                surfaceError = json.optString("surface_error"),
                packages = json.optString("packages").split('+').filter { it.isNotBlank() }.toSet(),
            )
        }
    }
}

/**
 * 读一次设备侧账本的三种结果——**"没读到"和"读到没有"是两回事**，混成 null 就会拿一次
 * adb 抖动换掉一次真画面（[AdbDisplayHolder.readStateReported]）。
 */
internal sealed interface AdbDisplayRead {
    data class Known(val state: AdbDisplayState) : AdbDisplayRead
    /** 账本文件确实不在：这一刻没有屏。 */
    object Absent : AdbDisplayRead
    /** 命令没跑成（连不上、超时、版本对不上）：这一刻什么都不证明。 */
    object Unknown : AdbDisplayRead
}

/**
 * 起/续/停 adb 侧的虚拟屏持有者，见 [AdbDisplayHost] 的设计说明。
 *
 * 这里刻意不含任何策略：开关开没开、多久没用到该关、界面显示什么，都由调用方决定
 * （#19 的生命周期层）。本类只保证一件事——每条指令都拿到设备侧的**回执**再报成功，
 * 命令被受理不等于屏真在。
 */
internal object AdbDisplayHolder {

    private const val LAUNCH_TIMEOUT_MS = 20_000L
    private const val READY_TIMEOUT_MS = 40_000L
    private const val READY_POLL_INTERVAL_MS = 400L
    private const val STOP_WAIT_MS = 15_000L

    /** 埋掉上一块屏之后等 SurfaceFlinger 摘掉它的上限；只影响我们自己刚关掉的那块。 */
    private const val STRAY_GONE_WAIT_MS = 2_000L

    /**
     * 降载回执：持有者那一头命令轮询 150ms、一次搬运约 0.4 秒，所以 3 秒是给得出来的；
     * 再长就是在拿用户的屏幕等一个可能永远不会来的回执。
     */
    private const val PARK_RECEIPT_TIMEOUT_MS = 3_000L
    private const val PARK_RECEIPT_POLL_MS = 120L

    /** 屏名带 eta-vd 前缀是无障碍侧认领的唯一条件，写死在这里免得两头对不上。 */
    fun displayName(): String = AgentDisplayTarget.NAME_PREFIX + "-main"

    /** 持有者进程 cmdline 里必然出现的字样：pid 会被复用，只认 `kill -0` 会杀到别人家的进程。 */
    private const val HOST_CMDLINE_MARK = "AdbDisplayHost"

    /** 持有者不会带着这些状态继续守屏，等到它们就可以立刻回报，不必空等 20 秒。 */
    private val TERMINAL_STATES = setOf("error", "already_running", "owner_gone")

    /**
     * 建一块屏并等到它可用。已有活的持有者就直接认领，绝不建第二块——两块 eta-vd 屏会让
     * `AgentDisplayTarget.find()` 只能按顺序挑第一块，代理的动作落到哪块屏上变成随机的。
     */
    fun start(
        context: Context,
        width: Int,
        height: Int,
        densityDpi: Int,
        holdSeconds: Int = AdbDisplayHost.DEFAULT_HOLD_SECONDS,
    ): Outcome {
        val existing = readState()
        if (existing?.isAlive() == true && holderAlive(existing.pid)) {
            return if (existing.width == width && existing.height == height && existing.densityDpi == densityDpi) {
                Outcome(existing, launched = false)
            } else {
                // 尺寸对不上就换屏：留着旧尺寸的屏，坐标换算会一路歪下去。
                stop()
                launch(context, width, height, densityDpi, holdSeconds, replacingDisplayId = existing.displayId)
            }
        }
        // 心跳还热着、持有者却已经不在了：那是一块正在死的屏。认领它，代理就会得到"有屏"的
        // 假象，而系统里那块屏几秒内就消失——10-26 实测，认领之后 8 秒里 launch_app 全落到了
        // 主屏上，代理此后一直在空屏上点。先把它埋掉，再建新的。
        val replacing = existing?.displayId?.takeIf { it >= 0 }
        if (replacing != null) stop()
        return launch(context, width, height, densityDpi, holdSeconds, replacingDisplayId = replacing ?: -1)
    }

    /**
     * 持有者进程还在不在。
     *
     * [AdbDisplayState.isAlive] 只看状态文件的心跳，而心跳在持有者被杀之后会停在最后一条
     * holding 上，要等心跳窗口过期才判死；这一段里认领它，就是认领一块马上要没的屏。
     *
     * 只有 adb 真的把 `kill -0` 跑完、并且明确回了"没有这个进程"才算死；连不上、超时这些都按
     * 活着处理——判错成死会让 [stop] 直接谎报关闭成功，把一块屏留在设备上没人管。
     *
     * `kill -0` 还只证明"这个号上有人"，不证明那是我们的持有者：pid 会被复用，而 [stop] 接下来
     * 就要对着同一个号下 `kill`。所以再读一次 cmdline 认身份——读不到（权限、进程刚换）按活着处理，
     * 读到但不是 AdbDisplayHost 就是别人家的进程，既不杀它，也不再等它的回执。
     */
    private fun holderAlive(pid: Int): Boolean {
        if (pid <= 0) return false
        val probe = PrivilegedShell.execute("kill -0 $pid 2>/dev/null")
        if (!probe.ok && probe.errorCode.isBlank() && !probe.timedOut) return false
        val cmdline = PrivilegedShell.execute("cat /proc/$pid/cmdline 2>/dev/null").stdout
        return cmdline.isBlank() || cmdline.contains(HOST_CMDLINE_MARK)
    }

    /** 状态文件给出的三种结局里，只有这两种要紧：读到了内容，和**确认没有这份状态**。 */
    private class StatusRead(val state: AdbDisplayState?, val absent: Boolean)

    private fun readStatus(): StatusRead {
        val result = PrivilegedShell.execute("cat ${AdbDisplayHost.DIRECTORY}/${AdbDisplayHost.STATUS_FILE} 2>/dev/null")
        val text = result.stdout.trim()
        if (text.isNotEmpty()) return StatusRead(AdbDisplayState.parse(text), absent = false)
        // 空白有两种截然不同的意思：文件真不在（cat 非零退出、且不是 adb 层的毛病），
        // 和这条命令压根没跑成（连不上、超时）。前者说明屏已经没人认领，后者什么也不能证明。
        return StatusRead(null, absent = result.exitCode != 0 && result.errorCode.isBlank() && !result.timedOut)
    }

    /** 屏确认已经不在了：持有者写下了终态或心跳凉透，进程也没了，而且它没报告 release 被拒。 */
    private fun screenConfirmedGone(state: AdbDisplayState): Boolean =
        !state.isAlive() && state.releaseFailed.isBlank() && !holderAlive(state.pid)

    /** 等我们刚埋掉的那块屏从系统里消失；不是那一块就一秒都不等。 */
    private fun awaitReplacementGone(context: Context, replacingDisplayId: Int) {
        if (replacingDisplayId < 0) return
        val deadline = System.currentTimeMillis() + STRAY_GONE_WAIT_MS
        while (System.currentTimeMillis() < deadline) {
            if (AgentDisplayTarget.peekIgnoringPark(context)?.displayId != replacingDisplayId) return
            Thread.sleep(READY_POLL_INTERVAL_MS)
        }
    }

    private fun launch(
        context: Context,
        width: Int,
        height: Int,
        densityDpi: Int,
        holdSeconds: Int,
        replacingDisplayId: Int = -1,
    ): Outcome {
        // 刚埋掉的那块屏要等 SurfaceFlinger 摘掉它（release 之后还会挂一会儿）；只等我们自己
        // 埋的，别人的屏一秒都不等——那是要报给用户的冲突，不是可以等没的东西。
        awaitReplacementGone(context, replacingDisplayId)
        // 账本上没屏、设备上却有 eta-vd 屏 = 那块屏不是这套流程建的（PC 侧探测、别的改版、上一世留下的）。
        // 这时候再建就是两块同名前缀的屏，而 AgentDisplayTarget 只按顺序挑第一块，代理的落点会变成
        // 随机的——所以宁可拒绝，也不冒这个险。
        // 用 peekIgnoringPark：降载中的那块屏照样挂在设备上，按"没有屏"处理就会建出第二块。
        AgentDisplayTarget.peekIgnoringPark(context)?.let { stray ->
            if (stray.displayId == replacingDisplayId) {
                return Outcome.failure(
                    "DISPLAY_REPLACING",
                    "上一块虚拟屏（${stray.displayId} 号屏）还没完全消失，稍等再试",
                )
            }
            return Outcome.failure(
                "DISPLAY_STRAY_SCREEN",
                "设备上已经有一块 ${AgentDisplayTarget.displayName(stray) ?: "eta-vd"} " +
                    "（${stray.displayId} 号屏）不是本功能建的；先关掉它再开虚拟屏",
            )
        }
        val apk = context.applicationInfo.sourceDir.orEmpty()
        if (apk.isBlank()) return Outcome.failure("DISPLAY_SOURCE_DIR_MISSING", "取不到 APK 路径，无法以 shell 身份起持有者")
        val directory = AdbDisplayHost.DIRECTORY
        val command =
            "mkdir -p $directory && chmod 0777 $directory && rm -f $directory/${AdbDisplayHost.STATUS_FILE} " +
            "$directory/${AdbDisplayHost.COMMAND_FILE}; " +
            "nohup setsid env " + DeviceToolContract.quote("CLASSPATH=$apk") +
            " /system/bin/app_process /system/bin ${AdbDisplayHost::class.java.name}" +
            " $width $height $densityDpi $holdSeconds ${displayName()}" +
            // 后两个参数把这块屏和当前这个 Eta 进程绑死：持有者在设备本地盯着这个 pid，
            // 它一没就自杀收屏。不传就是 PC 侧手工探针，不参与绑定。
            " ${Process.myPid()} ${context.packageName}" +
            " </dev/null >$directory/${AdbDisplayHost.LOG_FILE} 2>&1 & echo LAUNCHED"
        val launched = PrivilegedShell.execute(command, LAUNCH_TIMEOUT_MS)
        if (!launched.ok) {
            // 通道侧的失败（连不上/配对失效/未授权）原样带出去：那是"身份没通"，不是"起屏失败"。
            val code = launched.errorCode
            return Outcome.failure(
                if (code == AdbException.CODE_UNREACHABLE || code == AdbException.CODE_KEY_UNTRUSTED ||
                    code == AdbException.CODE_AUTH_DENIED || code == AdbException.CODE_NO_KEY
                ) code else "DISPLAY_LAUNCH_FAILED",
                launched.stderr.ifBlank { launched.errorCode }.ifBlank { "起持有者没有成功回执" },
            )
        }
        val deadline = System.currentTimeMillis() + READY_TIMEOUT_MS
        var latest: AdbDisplayState? = null
        while (System.currentTimeMillis() < deadline) {
            latest = readState()
            val state = latest
            if (state != null && (state.isHolding || state.state in TERMINAL_STATES)) {
                return when {
                    state.isHolding && state.displayId >= 0 -> Outcome(state, launched = true)
                    // Eta 在"发出命令"和"持有者起来"之间就没了：屏没建出来，也不该建出来。
                    // 单独一个码是给界面用的——"你的应用刚才退出了"和"建屏被拒"是两回事。
                    state.state == "owner_gone" ->
                        Outcome.failure("DISPLAY_OWNER_GONE", "Eta 进程在持有者起来之前已经退出，屏没有建出来")
                    else -> Outcome.failure("DISPLAY_HOST_ERROR", state.error.ifBlank { "持有者回报 ${state.state}" })
                }
            }
            Thread.sleep(READY_POLL_INTERVAL_MS)
        }
        return Outcome.failure(
            "DISPLAY_NOT_READY",
            "等了 ${READY_TIMEOUT_MS / 1000}s 没等到持有者回报屏号；" +
                "设备侧日志：${tailLog().ifBlank { "(host.log 为空)" }}",
        )
    }

    /**
     * 把保活窗口**重置**成 now+seconds（闲置计时的语义），不是取最大值。
     *
     * `seconds = 0` 就是"用完即弃"：deadline 落在当下，持有者下一轮检查（500ms）收屏。运行期间
     * 不许发 0——那样屏会在代理干活干到一半时被自己收掉，见 `VirtualScreenPolicy.effectiveHoldSeconds`。
     *
     * 所以调用方要在"这屏还在被用"这件事真的发生时才续期；拿一个比剩余时间小的值去续，
     * deadline 会往后缩——这不是 bug，是同一个语义的另一面。设备侧下一轮轮询才消费，
     * 写完立刻回读是读不到变化的。
     */
    fun extend(seconds: Int): Boolean =
        PrivilegedShell.execute(
                "mkdir -p ${AdbDisplayHost.DIRECTORY} && printf %s ${DeviceToolContract.quote("hold $seconds")} " +
                    "> ${AdbDisplayHost.DIRECTORY}/${AdbDisplayHost.COMMAND_FILE}",
            )
            .ok

    /**
     * 降载：让持有者把屏里那个 App 搬到用户主屏上。返回设备侧最后那份状态，`parked` 才是结论。
     * 没搬成时 [AdbDisplayState.parkError] 是它的原话，界面拿去说，不粉饰成"已打开"。
     */
    fun park(): AdbDisplayState? = awaitReceipt("park", expectingParked = true)

    /** 搬回虚拟屏。运行要开始的时候先用它把用户的屏幕还给他。 */
    fun unpark(): AdbDisplayState? = awaitReceipt("unpark", expectingParked = false)

    /**
     * 递一条搬运命令，然后等持有者把状态改过来。
     *
     * 三条口径：一，认回读不认返回值——命令被受理不等于 App 真的换了屏；二，只认**持有者消费过这一条**
     * 的状态（[AdbDisplayState.applied]），光比时间戳不算：状态文件每 2 秒被心跳重写一次，而
     * `park_error` 是留到底的——上一轮失败的原话会被当成本次的回执，于是重试一次其实会成功的搬运
     * 报成失败，界面那头的幕布还盖着他的屏幕；三，等不到就返回最后看到的那份，让调用方照实说"没有回执"
     * ——界面上那层幕布正盖着用户的屏幕，最坏也只能撤掉它，不能为了等回执把人一直关在一张假画面底下。
     */
    private fun awaitReceipt(text: String, expectingParked: Boolean): AdbDisplayState? {
        // 预读拿不到基线就当场收手。写成 `?: 0L` 的时候，`updatedEpochMs > baseline` 恒真，
        // 上一轮留在 applied 里的那条回执会被当成本轮的结果——搬运其实没发生，界面却照着
        // "已搬到主屏"把幕布撤了。读不到基线就等于证不出这一条，只能回"没有回执"。
        val baseline = readState()?.updatedEpochMs ?: return null
        val wrote = PrivilegedShell.execute(
            "mkdir -p ${AdbDisplayHost.DIRECTORY} && printf %s ${DeviceToolContract.quote(text)} " +
                "> ${AdbDisplayHost.DIRECTORY}/${AdbDisplayHost.COMMAND_FILE}",
        ).ok
        if (!wrote) return null
        val deadline = System.currentTimeMillis() + PARK_RECEIPT_TIMEOUT_MS
        var latest: AdbDisplayState? = null
        while (System.currentTimeMillis() < deadline) {
            latest = readState()
            val state = latest
            if (state != null && state.applied == text && state.updatedEpochMs > baseline &&
                (state.parked == expectingParked || state.parkError.isNotBlank())
            ) {
                return state
            }
            Thread.sleep(PARK_RECEIPT_POLL_MS)
        }
        return latest
    }

    /**
     * 关屏。先递 `stop` 让持有者自己 release（这条会留下 stopped 终态，日志能对上），
     * 等不到就把持有者进程杀掉——屏随进程一起没，这是框架保证，也是 base 改版唯一在用的手段。
     * 两条都做完仍未消失才报失败，因为那时只剩"用户自己去开发者选项里看"这一条路。
     *
     * 有一种失败不需要走到杀进程：持有者发现屏里的 App 搬不出去而**主动顶回**这次关闭
     * （`sink_refused`）。这时候杀进程等于替用户把 App 甩到主屏，正是他不许的行为，所以立刻回报失败，
     * 把决定权交回界面。
     */
    fun stop(): Boolean {
        // 这里分三条走：读到状态就照常收尾；文件确实不在＝没有要关的东西；命令没跑成（adb 断开、超时）
        // 什么都不证明。旧写法把第三条也归到"已关闭"，于是一条读失败就报成关屏成功，屏还挂在系统里，
        // 下一次建屏又把它当成别人建的野屏——用户看到的是"关掉了却关不掉"。
        val current = when (val read = readStateReported()) {
            is AdbDisplayRead.Known -> read.state
            AdbDisplayRead.Absent -> return true
            AdbDisplayRead.Unknown -> return false
        }
        if (!current.isAlive() && current.displayId < 0) return true
        // 持有者已经死了：命令没人收，屏随进程一起没。不盯着心跳等它过期——建屏那条路要能
        // 立刻往前走，不然就是用户点开屏之后那几秒的真空档。
        if (!holderAlive(current.pid)) return true
        PrivilegedShell.execute(
            "printf %s ${DeviceToolContract.quote("stop")} > ${AdbDisplayHost.DIRECTORY}/${AdbDisplayHost.COMMAND_FILE}",
        )
        val gracefulDeadline = System.currentTimeMillis() + STOP_WAIT_MS
        while (System.currentTimeMillis() < gracefulDeadline) {
            val read = readStatus()
            if (read.absent) return true
            val state = read.state
            if (state != null && screenConfirmedGone(state)) return true
            if (state?.sinkRefused == true) return false
            Thread.sleep(READY_POLL_INTERVAL_MS)
        }
        val pid = current.pid
        if (pid > 0 && holderAlive(pid)) PrivilegedShell.execute("kill $pid")
        val killedDeadline = System.currentTimeMillis() + STOP_WAIT_MS
        while (System.currentTimeMillis() < killedDeadline) {
            val read = readStatus()
            if (read.absent) return true
            val state = read.state
            if (state != null && screenConfirmedGone(state)) return true
            Thread.sleep(READY_POLL_INTERVAL_MS)
        }
        // 走到这里只剩两种：状态一直读不到（adb 断了），或持有者写了终态却报 release 被拒。
        // 两种都不许说"已关闭"——前者我们不知道屏还在不在，后者是明确还在。
        return false
    }

    /** 设备侧现在这块屏的实况；adb 不可用或文件还没落下来时返回 null。 */
    fun readState(): AdbDisplayState? = readStatus().state

    /**
     * 只读、且只回**证得出**的结论：账本读到就给出状态，文件确实不在回 [Absent]，
     * 命令压根没跑成（连不上、超时）回 [Unknown]——那一条什么也不能证明，调用方该保持原状。
     */
    fun readStateReported(): AdbDisplayRead {
        val read = readStatus()
        return when {
            read.state != null -> AdbDisplayRead.Known(read.state)
            read.absent -> AdbDisplayRead.Absent
            else -> AdbDisplayRead.Unknown
        }
    }

    /**
     * 把观看页那块面交给持有者。`token` 来自 [MirrorSurfaceBroker]。
     *
     * 写完只证明命令落进去了：面上没上，看账本的 [AdbDisplayState.surface]——与"命令被受理不等于屏真在"
     * 同一条口径。哪一步没成都不抛，调用方据此退回逐帧截屏（兜底不许静默失效）。
     */
    fun offerSurface(token: String): Boolean = writeCommand("surface $token")

    /** 收回画面：屏回到"代理自己在用、观看页走逐帧截屏"的状态。 */
    fun dropSurface(): Boolean = writeCommand("surface")

    private fun writeCommand(text: String): Boolean =
        PrivilegedShell.execute(
                "mkdir -p ${AdbDisplayHost.DIRECTORY} && printf %s ${DeviceToolContract.quote(text)} " +
                    "> ${AdbDisplayHost.DIRECTORY}/${AdbDisplayHost.COMMAND_FILE}",
            )
            .ok

    /** 排查用：持有者的 stdout 尾部，出错时给到用户面前，免得只剩"建屏失败"三个字。 */
    fun tailLog(lines: Int = 12): String =
        PrivilegedShell.execute("tail -n $lines ${AdbDisplayHost.DIRECTORY}/${AdbDisplayHost.LOG_FILE} 2>/dev/null")
            .stdout
            .trim()

    internal class Outcome(val state: AdbDisplayState?, val launched: Boolean, val error: String = "", val errorCode: String = "") {
        val ok: Boolean get() = state?.isHolding == true && state.displayId >= 0 && error.isBlank()

        companion object {
            fun failure(code: String, message: String): Outcome = Outcome(null, launched = false, error = message, errorCode = code)
        }
    }
}
