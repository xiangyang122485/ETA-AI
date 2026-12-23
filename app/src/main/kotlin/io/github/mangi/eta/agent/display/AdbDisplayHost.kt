package io.github.mangi.eta.agent.display

import android.content.AttributionSource
import android.hardware.display.IVirtualDisplayCallback
import android.hardware.display.VirtualDisplayConfig
import android.graphics.SurfaceTexture
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.view.Display
import android.view.Surface
import io.github.mangi.eta.agent.accessibility.AgentDisplayTarget
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.system.exitProcess
import org.json.JSONObject

/**
 * 设备侧虚拟屏持有者：由 Eta 自己的 adb 会话以 shell(2000) 身份起、脱离那条 socket 独立存活的一个
 * app_process 进程。启动方式（探测期实测同形态，见 HANDOFF §四·一一）：
 *
 * ```
 * nohup setsid env CLASSPATH=<base.apk> app_process /system/bin io.github.mangi.eta.agent.display.AdbDisplayHost \
 *   720 1600 320 1200 eta-vd-main 12345 io.github.mangi.eta.dev \
 *   </dev/null >/data/local/tmp/eta-vd/host.log 2>&1 &
 * ```
 *
 * 最后两个参数是被绑定的 Eta 进程：pid + 包名。给得出就绑（App 侧建屏一律给），pid<=0 表示不绑，
 * 留给 PC 侧手工探针——那条路走的是"只受 deadline 管"的老行为。
 *
 * 为什么要绕这一层，而不是在 App 进程里直接建屏：无 root 的机器上只有 shell 身份同时握着
 * PUBLIC/TRUSTED 这几面旗（App 身份建出来的是私有屏，输入法照样回主屏），而 shell 身份又活不过
 * App 手里那条 socket——`adb shell` 的普通子进程在流关闭时会被 adbd 连带收掉。`nohup setsid` +
 * 全重定向能把进程留在 shell 名下，实测探测屏连着活了 2 小时，且 PC 端 `adb kill-server` 也带不走。
 *
 * 为什么不走公开的 `DisplayManager.createVirtualDisplay(...)`：那条签名要么带隐藏 callback，要么需要
 * Context，而 app_process + shell 身份下 `ActivityThread.systemMain()` 实测抛
 * InvocationTargetException（同一行代码在 root 下起得来，PhoneCommandMain 就在用）。所以沿用探测期
 * 验证过的反射路径拿 `IDisplayManager`；callback 只 extends 框架的 `IVirtualDisplayCallback.Stub`，
 * 编译期靠 `app/libs/eta-hidden-stub.jar`（compileOnly，不进 APK），运行期由 boot classpath 那份真
 * Stub 接管 onTransact——探测日志里的 `[cb] onResumed` 就是这条链走通的证据。
 *
 * 屏名必须落在 [AgentDisplayTarget.NAME_PREFIX] 之下：无障碍侧只按这个名字前缀认领副屏，名字不对
 * 等于屏建出来没人用。持有者干的是"建屏 + 守着它 + 按命令文件收尾 + 应用户要求把屏里的 App 搬到
 * 主屏、用户一走就搬回来"这一件事；什么时候建、多久没用到该关、界面上怎么显示，全部由 App 侧决定
 * （见 AdbDisplayHolder）。
 *
 * 为什么"搬 App"这件事只能在持有者这里做：`am display move-stack` 要的是根任务号，而只有 shell 身份
 * 读得出 `getAllRootTaskInfos`（App 身份一条都过不了）；更要紧的是"用户走了没有"必须一直有人看——
 * App 侧的协程会被挂起，那种时候把用户的 App 留在他主屏上就是失职。
 */
internal object AdbDisplayHost {

    /** 给 host.log 用的一行结论，形状与 PhoneCommandMain 的 MARKER 对齐，方便人肉排查。 */
    const val RESULT_MARKER = "ETA_DISPLAY_RESULT:"

    /** 命令与状态文件的落点。全在 shell 自己的目录下：App 进程读不了（SELinux: shell_data_file），
     *  只能经它自己的 adb 会话 cat/write——这正好也是"谁在控制这块屏"的唯一入口。 */
    const val DIRECTORY = "/data/local/tmp/eta-vd"
    const val STATUS_FILE = "status"
    const val COMMAND_FILE = "command"
    const val LOG_FILE = "host.log"

    const val PROTOCOL_VERSION = 1

    /**
     * 只在"参数读不出来"时兜底的一档，不是任何一档用户可见的默认值——界面上的默认是「用完即弃」(0)，
     * 由 App 侧算好传下来。留一个有限时长是因为：负数、空、非数字都是我们这侧写错了参数，
     * 那种屏不该永远挂在别人手机上。上限防一个写错的数字把屏焊死。
     */
    const val DEFAULT_HOLD_SECONDS = 1_200
    const val MAX_HOLD_SECONDS = 12 * 3_600

    /**
     * 检查 Eta 进程还在不在的节拍：500ms。
     *
     * 这块屏与 Eta 深度绑定——Eta 一没，屏必须跟着没，用户不会接受"手机上还挂着一块没人认领的屏"。
     * 屏本身绑不到 Eta 进程上（建屏的是 shell 身份的持有者，框架只认创建者死亡），所以绑的是持有者：
     * 它在设备本地读 `/proc/<etaPid>`，不依赖 adb 还连着。500ms 是"立马"和"别把手机 IO 占住"的折中，
     * 实测销毁延迟写进 HANDOFF。
     *
     * 主循环节拍降到 150ms（见 [COMMAND_POLL_INTERVAL_MS]）之后，这一条的实际最坏延迟变成
     * 500+150=650ms，比原来多一截；换回来的是降载命令不用等半秒才生效。
     */
    private const val OWNER_CHECK_INTERVAL_MS = 500L

    /**
     * 主循环节拍：150ms。原来一条 500ms 的节拍同时管着"查主人""收命令""看守降载"，
     * 降载要在用户眼皮底下半秒内动起来，只能把命令这一头单独加密。
     * 每轮只做一次文件 stat 和几次比时间戳，没有 adb、没有 fork。
     */
    private const val COMMAND_POLL_INTERVAL_MS = 150L

    /**
     * 降载看守的节拍：500ms，一次是一条 `getAllRootTaskInfos` binder 调用（不 fork）。
     * 连续 [PARK_AWAY_TICKS] 轮认定"他走了"才动手，为的是不拿一次抖动就把正在看的 App 藏起来。
     */
    private const val PARK_WATCH_INTERVAL_MS = 500L
    private const val PARK_AWAY_TICKS = 2

    /** 刚搬过去就立刻回读，可见性可能还没稳：这段时间内一律不判定"已离开"。 */
    private const val PARK_GRACE_MS = 1_500L

    /** 降载期间由持有者自己往前推的保活窗口——他在看这块屏，就不能按闲置收掉。 */
    private const val PARK_RENEW_MS = 60_000L

    /**
     * 一次降载最多守 20 分钟。到点先把他正在看的 App 搬回屏里、再按正常窗口收尾。
     * 上限是必须的：App 侧协程会被挂起，"用户走了"这件事只有持有者自己看得见，
     * 判据要是哪天失灵，没有上限就等于把一块屏焊在他的手机上。
     */
    private const val PARK_MAX_MS = 20L * 60_000L

    /** 一次 `am display move-stack` 从 fork 到回来的预算，以及搬完之后回读落点的窗口。 */
    private const val MOVE_TIMEOUT_MS = 4_000L
    private const val MOVE_VERIFY_MS = 1_500L

    /** 状态文件的重写节拍：App 侧靠这份心跳判断持有者活着，2 秒够用且不产生持续写盘。 */
    private const val STATUS_WRITE_INTERVAL_MS = 2_000L

    /**
     * 屏里 App 换没换人的检查节拍：1 秒。
     *
     * 一次就是一条 `getAllRootTaskInfos` binder 调用，不 fork 进程，所以能跟得住代理的动作速度；
     * 真换人了才下发音量参数（一次 fork `pm list` + `settings get` + 几条 setParameters）。
     */
    private const val AUDIO_RECONCILE_INTERVAL_MS = 1_000L

    /**
     * 实测"到底压住没有"的节拍：3 秒。
     *
     * 每一轮都要 fork 一个 `dumpsys media.audio_flinger` 再读上百 K，不能跟 reconcile 一个节拍，
     * 否则一块屏挂二十分钟就是上千次 fork。3 秒的代价是状态里的 silent/leaky 最多滞后 3 秒。
     */
    private const val AUDIO_PROBE_INTERVAL_MS = 3_000L

    /** 认定"上一个持有者还活着"的窗口：留四个心跳的余量，误判成活着最多让屏多挂几秒，误判成死了会建出第二块屏。 */
    private const val HOLDER_ALIVE_WINDOW_MS = 8_000L

    /** 建屏时报给框架的归属包名，与状态文件里的 uid 一起构成"这块屏是谁建的"。 */
    private const val OWNER_PACKAGE = "com.android.shell"

    /** 取观看页面那条路上，我们自己这一侧的调用身份。 */
    private const val SHELL_PACKAGE = "com.android.shell"

    /** 出画面此刻接着谁：持有者自己的空面 / 正在换 / 观看页那块面 / 换失败。 */
    const val SURFACE_SINK = "sink"
    const val SURFACE_PENDING = "pending"
    const val SURFACE_STREAM = "stream"
    const val SURFACE_FAILED = "failed"

    /** 这台机（vivo 测试机 / Android 16）实测可用的组合 = 0x14441。缺哪面旗如实记进状态，不假装成功。 */
    private val REQUIRED_FLAGS =
        listOf(
            "PUBLIC",
            "SUPPORTS_TOUCH",
            "TRUSTED",
            "OWN_FOCUS",
            "STEAL_TOP_FOCUS_DISABLED",
        )

    private fun flagValue(name: String): Int =
        runCatching {
            Class.forName("android.hardware.display.DisplayManager")
                .getField("VIRTUAL_DISPLAY_FLAG_$name")
                .getInt(null)
        }.getOrDefault(0)

    /**
     * 实验用的第 8 个参数：在实测可用的那组旗之上再叠几面（旗名逗号分隔，或直接给 0x 十六进制）。
     *
     * 只给 PC 侧那条 `app_process` 探针路径用，App 自己起的持有者永远不传，默认一位都不叠。
     * 要它是因为"熄屏后这块屏跟主屏同组、一起被打灭"这个结论需要一个能换显示组的口子来验。
     */
    private fun extraFlagsOf(arguments: Array<String>): Int {
        val raw = arguments.getOrNull(7)?.takeIf { it.isNotBlank() && it != "0" } ?: return 0
        if (raw.startsWith("0x")) return raw.toIntOrNull(16) ?: 0
        return raw.split(',').fold(0) { acc, name -> acc or flagValue(name.trim()) }
    }

    private val STATE_HOLDING = "holding"
    private val STATE_STOPPED = "stopped"
    private val STATE_EXPIRED = "expired"
    private val STATE_OWNER_GONE = "owner_gone"
    private val STATE_ERROR = "error"
    private val STATE_ALREADY_RUNNING = "already_running"

    @JvmStatic
    fun main(arguments: Array<String>) {
        exemptHiddenApis()
        val width = arguments.intAt(0)
        val height = arguments.intAt(1)
        val densityDpi = arguments.intAt(2)
        val holdSeconds = normalizeHoldSeconds(arguments.intAt(3, DEFAULT_HOLD_SECONDS))
        val name = arguments.drop(4).firstOrNull { it.startsWith(AgentDisplayTarget.NAME_PREFIX) }
            ?: "${AgentDisplayTarget.NAME_PREFIX}-main"
        val ownerPid = arguments.getOrNull(5)?.trim()?.toIntOrNull() ?: 0
        val ownerPackage = arguments.getOrNull(6)?.takeIf { it.isNotBlank() }.orEmpty()
        val directory = File(DIRECTORY).also { it.mkdirs() }
        val statusFile = File(directory, STATUS_FILE)
        val holderPid = Process.myPid()

        // 先看有没有活着的持有者：有就是认领，绝不再建第二块。
        val live = runningHolderPid(statusFile)
        if (live != null) {
            val text = status(STATE_ALREADY_RUNNING, holderPid = live).toString()
            println(RESULT_MARKER + text)
            System.out.flush()
            exitProcess(0)
        }

        // Eta 可能在"发出建屏命令"和"这个进程起来"之间就被杀了。那种屏一建出来就是没人认领的屏，
        // 用户只会看到手机上多出一块来路不明的显示，所以一进门先查一次，别急着建。
        if (!ownerAlive(ownerPid, ownerPackage)) {
            val orphan = status(STATE_OWNER_GONE, holderPid = holderPid, name = name)
                .put("display_id", -1)
                .put("deadline_epoch_ms", 0L)
            statusFile.writeAtomically(orphan)
            println(RESULT_MARKER + orphan)
            System.out.flush()
            exitProcess(0)
        }
        val started =
            runCatching {
                createDisplay(name, width, height, densityDpi, extraFlagsOf(arguments))
            }
        if (started.isFailure) {
            val failed =
                status(STATE_ERROR, holderPid = holderPid, width = width, height = height, dpi = densityDpi, name = name)
                    .put("error", started.exceptionOrNull()?.describe() ?: "建屏失败")
            statusFile.writeAtomically(failed)
            println(RESULT_MARKER + failed)
            System.out.flush()
            exitProcess(1)
        }
        val display = started.getOrThrow()
        // 建屏参数只是"请求值"，框架未必照单全收。密度被忽略时，像素缩小而 dp 宽度没缩，
        // 屏里所有 App 的排版就会成倍放大——这里回读实际 DisplayInfo，不一致就按
        // `wm density -d <id> <dpi>` 的同一条路强制校正一次，并把真实几何落进状态。
        val geometry = settleDisplayGeometry(display.displayId, width, height, densityDpi)
        // 出画面这一档：只有 App 起的那条路（给了包名）才有"观看页"可接；PC 侧探针保持只写状态。
        val authority = ownerPackage.takeIf { it.isNotBlank() }
            ?.let { it + VirtualScreenSurfaceProvider.AUTHORITY_SUFFIX }
        val surfaces = authority?.let {
            SurfaceBridge(
                manager = display.manager,
                callback = display.callback,
                sink = display.surface,
                authority = it,
            )
        }
        // 音频这条能力搭不起来时屏照常建：缺的是"屏里不许出声"，不是显示。
        val audio = runCatching { VdAppVolume.start() }.getOrNull()
        // 音量的死亡恢复只能放在进程外：shutdown hook 在 SIGTERM 下不执行（2026-11-16 实测），
        // 而这份静音只活在音频服务内存里。看门狗靠自己那根 stdin 管道感知宿主死亡。
        val watchdog = audio?.let { runCatching { VdAudioWatchdog.start(directory, it.snapshot()) }.getOrNull() }
        val park = Park()
        var deadline = deadlineFor(holdSeconds, System.currentTimeMillis())
        // 最近一条**已消费**的命令，随状态一起落盘：App 那侧等的是"这条 park 生效了"，不是
        // "状态文件变新了"——心跳也在写新状态，光比时间戳会把上一轮失败的 park_error 当成本轮回执。
        var appliedCommand = ""
        // 屏里此刻有哪些 App（ATMS 根任务）。读失败沿用上一轮：一次抖动不该让通知抹掉目标应用。
        var lastPackages: Set<String> = emptySet()
        var lastPackageCheck = 0L
        val holding: () -> JSONObject = {
            status(STATE_HOLDING, holderPid, geometry.width, geometry.height, geometry.densityDpi, name)
                .put("requested_width", width)
                .put("requested_height", height)
                .put("requested_density_dpi", densityDpi)
                .put("density_corrected", if (geometry.densityCorrected) 1 else 0)
                .put("display_id", display.displayId)
                .put("applied", appliedCommand)
                .put("trusted", display.trustedFlag)
                .put("flags_applied", display.appliedFlags)
                .put("flags_skipped", display.skippedFlags.joinToString("+"))
                .put("deadline_epoch_ms", deadline)
                .put("audio", audio?.stateLabel ?: "off")
                .put("audio_muted", (audio?.mutedPackages ?: emptyList()).joinToString("+"))
                .put("audio_detail", audio?.detailLabel ?: "")
                .put("packages", lastPackages.joinToString("+"))
                .put("parked", if (park.active) 1 else 0)
                .put("park_task", park.taskId)
                .put("park_package", park.packageName)
                .put("park_empty", if (park.empty) 1 else 0)
                .put("park_error", park.error)
                .put("surface", surfaces?.mode ?: SURFACE_SINK)
                .put("surface_error", surfaces?.error.orEmpty())
                .put("sink_frames", display.sinkFrames())
        }
        println(RESULT_MARKER + holding())
        System.out.flush()
        // 建成第一件事是落盘，不是等下一轮心跳：App 那边每 400ms cat 一次这份 status 等屏号，
        // 等心跳会把"屏已经可用"压到 2 秒之后——实测建屏本身 ~900ms，别让记账把它拖成 3 秒。
        statusFile.writeAtomically(holding())

        var finalState = STATE_EXPIRED
        var finalReason = AdbTaskHandoff.ReleaseReason.DEADLINE_EXPIRED
        var sunk: AdbTaskHandoff.Sink? = null
        var lastWrite = System.currentTimeMillis()
        var lastOwnerCheck = 0L
        var lastParkCheck = 0L
        var lastAudioCheck = 0L
        var lastAudioProbe = 0L
        var lastSurfaceMode = surfaces?.mode.orEmpty()
        while (true) {
            val now = System.currentTimeMillis()
            // 深度绑定的那一条：Eta 一没，这块屏跟着没。读 /proc 是设备本地的判断，adb 断开、
            // App 被 force-stop、进程崩掉，全走这条路，不等任何人来递 stop。
            if (now - lastOwnerCheck >= OWNER_CHECK_INTERVAL_MS) {
                lastOwnerCheck = now
                if (!ownerAlive(ownerPid, ownerPackage)) {
                    finalState = STATE_OWNER_GONE
                    finalReason = AdbTaskHandoff.ReleaseReason.OWNER_GONE
                    break
                }
            }
            val command = File(directory, COMMAND_FILE).takeIf { it.exists() }?.readCommand()
            if (command != null) {
                appliedCommand = command
                val surfaceToken = surfaceTokenOf(command)
                when {
                    command == "stop" -> {
                        // 他正看着的那个 App 先回屏里，才轮得到关屏：顺序反了，release 会把它留在
                        // 他正在看的屏幕上，而这块屏是我们应他要求搬来的。搬不回去就照"安置不动
                        // 就不关屏"同一条规矩把这次关闭顶回去，把决定权交回界面。
                        if (park.active && !unparkApp(park, display.displayId)) {
                            deadline = System.currentTimeMillis() + AdbTaskHandoff.REFUSE_HOLD_MS
                            statusFile.writeAtomically(
                                holding().put("sink_refused", 1).put("error", park.error),
                            )
                            lastWrite = System.currentTimeMillis()
                            println(RESULT_MARKER + "park_refused " + park.error)
                            System.out.flush()
                            continue
                        }
                        // 主动要求的关闭可以先试安置、再决定关不关：搬不动就这一次不关（见 AdbTaskHandoff）。
                        val attempt = AdbTaskHandoff.sinkTasksOff(display.displayId)
                        if (AdbTaskHandoff.releaseAction(AdbTaskHandoff.ReleaseReason.COMMAND_STOP, attempt) ==
                            AdbTaskHandoff.Action.REFUSE
                        ) {
                            val detail = (attempt as AdbTaskHandoff.Sink.Failed).detail
                            File(directory, COMMAND_FILE).delete()
                            deadline = System.currentTimeMillis() + AdbTaskHandoff.REFUSE_HOLD_MS
                            statusFile.writeAtomically(
                                holding().put("sink_refused", 1).put("error", detail),
                            )
                            println(RESULT_MARKER + "sink_refused " + detail)
                            System.out.flush()
                            continue
                        }
                        sunk = attempt
                        finalState = STATE_STOPPED
                        finalReason = AdbTaskHandoff.ReleaseReason.COMMAND_STOP
                        break
                    }
                    command == "park" || command == "unpark" -> {
                        if (command == "park") parkApp(park, display.displayId) else unparkApp(park, display.displayId)
                        // 降载是要在用户眼皮底下动的事：回执立刻落盘，不等 2 秒心跳——
                        // 界面那头的幕布正盖着等这一步，多等一秒他就多被挡一秒。
                        statusFile.writeAtomically(holding())
                        lastWrite = System.currentTimeMillis()
                    }
                    surfaceToken != null -> {
                        // 空令牌 = 收回画面（页面走了），否则是"去这个令牌下拿面"。
                        // 换面本身在 SurfaceBridge 自己的线程上做，这里只递话，绝不阻塞主循环。
                        if (surfaceToken.isEmpty()) surfaces?.release() else surfaces?.request(surfaceToken)
                    }
                    command.startsWith("hold") -> {
                        val seconds = command.removePrefix("hold").trim().toIntOrNull()
                        if (seconds != null) {
                            deadline = deadlineFor(seconds, System.currentTimeMillis())
                        }
                    }
                }
            }
            if (park.active && now - lastParkCheck >= PARK_WATCH_INTERVAL_MS) {
                lastParkCheck = now
                when (watchPark(park, display.displayId, now)) {
                    // 他在看这块屏：闲置窗口不能收它，由持有者自己往前推，上限见 PARK_MAX_MS。
                    ParkWatch.KEEP -> deadline = maxOf(deadline, now + PARK_RENEW_MS)
                    ParkWatch.RETURN -> {
                        unparkApp(park, display.displayId)
                        statusFile.writeAtomically(holding())
                        lastWrite = System.currentTimeMillis()
                    }
                    ParkWatch.UNKNOWN -> Unit
                }
            }
            if (now - lastPackageCheck >= AUDIO_RECONCILE_INTERVAL_MS) {
                lastPackageCheck = now
                // null = 这一轮没读到任务清单，沿用上一轮：一次读失败不该让通知抹掉目标应用，
                // 也不该让屏里的 App 突然出声。
                AdbTaskHandoff.displayPackages(display.displayId)?.let { lastPackages = it }
            }
            if (audio != null && now - lastAudioCheck >= AUDIO_RECONCILE_INTERVAL_MS) {
                lastAudioCheck = now
                // 降载到主屏的那一个仍然归这块屏管声音：它在谁的屏上不重要，"从这块屏出去的 App
                // 不许出声"才重要。漏了这一条，他主屏上会突然响，而这条静音没人会替他恢复。
                val changed = audio.reconcile(if (park.active) lastPackages + park.packageName else lastPackages)
                // 压住没有不靠返回值（rc=0 会说谎），靠这条 App 有没有仍在出声的媒体轨。
                // 刚换过人时立刻量一次：新进屏的那个正等着被验，等 3 秒节拍就给它 3 秒出声的机会。
                if (changed) watchdog?.sync(audio.snapshot())
                if (changed || now - lastAudioProbe >= AUDIO_PROBE_INTERVAL_MS) {
                    lastAudioProbe = now
                    audio.probe()
                }
            }
            if (now >= deadline) break
            // 换面的结论（stream/failed）一出来就要落盘：App 那侧正等这份回执决定
            // "显示这块面"还是"退回逐帧截屏"，等到 2 秒心跳就白等两秒。
            val surfaceMode = surfaces?.mode
            if (surfaceMode != null && surfaceMode != lastSurfaceMode) {
                lastSurfaceMode = surfaceMode
                statusFile.writeAtomically(holding())
                lastWrite = now
            }
            // 心跳 2 秒才写一次盘：节拍拆开，"立马收屏"才不用拿持续写盘来换。
            if (now - lastWrite >= STATUS_WRITE_INTERVAL_MS) {
                statusFile.writeAtomically(holding())
                lastWrite = now
            }
            Thread.sleep(COMMAND_POLL_INTERVAL_MS)
        }
        // 撤之前最后一轮的实测结论先记下来：退出之后想知道"这块屏关的时候到底是不是静音的"只有这一份。
        val audioNote = audio?.let { "${it.stateLabel} ${it.detailLabel}".trim() } ?: "off"
        // 先恢复音量再搬任务：这条静音只是音频服务内存里的一个参数，**不随本进程死亡回收**。
        // 顺序反了，任务沉回主屏那一刻就是哑的，而且没人会知道是我们干的。
        // 主动 stop 那一条例外：拒绝关闭的判定要拿"搬得动搬不动"当依据，所以先试搬、撤静音跟在后面，
        // 代价是任务落回主屏到恢复之间有一小段静音（一次 binder 调用那么长）。
        // 撤静音的结果也要落盘：这份参数只活在音频服务内存里，本进程一死再没人推第二次，
        // 没撤掉的那几个包名会一直哑在他主屏上，而没人知道是我们干的。
        // 这一句自己也要诚实：`stop()` 抛异常时一个包名都撤不了，只把返回值当结论就会把
        // "整批没撤成"记成 `audio_restore_failed=`（空）——那是这份账里最不该有的一种假话。
        val audioStop = runCatching { audio?.stop() }
        val audioUnrestored = audioStop.getOrNull().orEmpty() +
            listOfNotNull(audioStop.exceptionOrNull()?.describe()?.let { "crash:$it" })
        // 撤完才送走看门狗：留着状态文件而本进程已死，它会把同一个值再推一遍（无害但多余）。
        watchdog?.close()
        // 到期与主人死亡也走同一条：先把他正看着的那个 App 搬回屏里，下面的安置才有东西可搬。
        // 这两条没有拒绝的余地（持有者一退出屏就归零），搬不回去就照实留在 park_error 里。
        if (park.active) unparkApp(park, display.displayId)
        // 关屏前必须把屏里的 App 安置出去：直接 release 会把这些 task 甩到 0 号屏、置成 visible=true
        // 并抢走主屏焦点与软键盘目标（实测 1.8 秒内发生）。沉到主屏任务栈最底部是唯一同时满足
        // 「进程不许自毁」和「不许跳到主屏」的做法。到期与主人死亡没有拒绝的余地——屏必须有活着的
        // 持有者，这时候搬不动也照样得 release，但原因会照实写进 status 与 host.log。
        val sink = sunk ?: AdbTaskHandoff.sinkTasksOff(display.displayId)
        val sinkNote = when (sink) {
            is AdbTaskHandoff.Sink.Moved ->
                "sunk=" + sink.taskIds.joinToString("+") +
                    if (sink.stagingLeftover.isBlank()) "" else " staging_leftover=${sink.stagingLeftover}"
            is AdbTaskHandoff.Sink.Failed -> "sink_failed=" + sink.detail
            AdbTaskHandoff.Sink.NothingToMove -> "sunk=none"
        }
        // release 失败不拦退出，但必须留下原话：这时候屏还挂在设备上而持有者已经死了，
        // 界面上"已关闭"那句就不能说——没有这一行，这种屏只能等他自己在设置里发现。
        // 换面那条也要先收：把观看页那块面还回去，再关屏。
        surfaces?.close()
        val releaseFailure = runCatching { display.release() }.exceptionOrNull()?.describe().orEmpty()
        statusFile.writeAtomically(
            status(finalState, holderPid, geometry.width, geometry.height, geometry.densityDpi, name)
                .put("requested_width", width)
                .put("requested_height", height)
                .put("requested_density_dpi", densityDpi)
                .put("density_corrected", if (geometry.densityCorrected) 1 else 0)
                .put("display_id", display.displayId)
                .put("trusted", display.trustedFlag)
                .put("flags_applied", display.appliedFlags)
                .put("flags_skipped", display.skippedFlags.joinToString("+"))
                .put("deadline_epoch_ms", 0L)
                .put("packages", lastPackages.joinToString("+"))
                .put("sink", sinkNote)
                .put("park_error", park.error)
                .put("audio_at_exit", audioNote)
                .put("audio_restore_failed", audioUnrestored.joinToString("+"))
                .put("release_failed", releaseFailure)
                .put("surface", surfaces?.mode ?: SURFACE_SINK)
                .put("sink_frames", display.sinkFrames())
        )
        println(
            RESULT_MARKER + finalState + " " + sinkNote +
                " release=" + (releaseFailure.ifBlank { "ok" }) +
                " audio_restore_failed=" +
                (if (audioUnrestored.isEmpty()) "none" else audioUnrestored.joinToString("+")),
        )
        System.out.flush()
        exitProcess(0)
    }

    /**
     * 保活秒数收成合法档：0 就是 0（"用完即弃"，下一轮检查就到期），负数是传参写错、退回默认档，
     * 正数只受 12 小时上限保护——防一个写错的数字把屏焊死在设备上。
     */
    fun normalizeHoldSeconds(raw: Int): Int =
        if (raw < 0) DEFAULT_HOLD_SECONDS else raw.coerceAtMost(MAX_HOLD_SECONDS)

    /** 截止时刻。`hold N` 续期走同一条，语义是"重置成 now+N"，不是取最大值。 */
    fun deadlineFor(holdSeconds: Int, nowEpochMs: Long): Long =
        nowEpochMs + normalizeHoldSeconds(holdSeconds) * 1000L

    /**
     * 本进程豁免隐藏 API 名单。建屏那条链一直是直接过的，但关屏前搬任务要碰
     * `ActivityTaskManager.getService` / `getAllRootTaskInfos`，屏里静音要碰 `AudioSystem.setParameters`
     * 这几条隐藏接口；豁免只作用于本进程，装不上也不拦停——建屏和安置各自会照实失败并留日志。
     */

    /**
     * Eta 进程还在不在。
     *
     * 比对 cmdline 而不只看 `/proc/<pid>` 在不在：持有者一活就是几十分钟，这期间系统完全可能把同一个
     * pid 发给别的进程，只查目录会让那块屏被误判成"主人还在"而一直挂着。
     * pid<=0 表示不绑定（PC 侧手工起的探针用），照旧只受 deadline 管。
     */
    private fun ownerAlive(pid: Int, packageName: String): Boolean {
        if (pid <= 0) return true
        val cmdline = runCatching { File("/proc/$pid/cmdline").readText() }.getOrNull() ?: return false
        val processName = cmdline.takeWhile { it.code != 0 }
        return packageName.isBlank() || processName == packageName
    }
    /**
     * 已经有一个持有者在守屏时不要建第二块：两块的输入法座位会互相顶，用户看到的是屏名重复出现。
     *
     * 认的是心跳而不是 pid 目录——同一行 `/proc/<pid>` 完全可能已经被系统发给别的进程，只查目录会把
     * 死持有者当活的、把该建的屏拒掉。App 侧建屏前会先把 status 删掉，所以这条路只挡"设备侧并发起"
     * 和探针误操作；App 那一侧的重复建屏由 `AdbDisplayHolder.launch()` 的 eta-vd 屏检查负责。
     */
    private fun runningHolderPid(statusFile: File): Int? {
        val text = runCatching { statusFile.readText() }.getOrNull() ?: return null
        val json = runCatching { JSONObject(text) }.getOrNull() ?: return null
        if (json.optString("state") != STATE_HOLDING) return null
        val pid = json.optInt("pid")
        if (pid <= 0 || pid == Process.myPid()) return null
        val alive = System.currentTimeMillis() - json.optLong("updated_epoch_ms") < HOLDER_ALIVE_WINDOW_MS
        return if (alive) pid else null
    }

    private fun status(
        state: String,
        holderPid: Int,
        width: Int = 0,
        height: Int = 0,
        dpi: Int = 0,
        name: String = "",
    ): JSONObject =
        JSONObject()
            .put("version", PROTOCOL_VERSION)
            .put("state", state)
            .put("pid", holderPid)
            .put("uid", Process.myUid())
            .put("name", name)
            .put("width", width)
            .put("height", height)
            .put("density_dpi", dpi)
            .put("updated_epoch_ms", System.currentTimeMillis())

    /** 回读出来的屏几何；[densityCorrected] 只用于诊断（是否走过强制校正）。 */
    private data class DisplayGeometry(
        val width: Int,
        val height: Int,
        val densityDpi: Int,
        val densityCorrected: Boolean = false,
    )

    /**
     * 建屏后的几何校正。
     *
     * 只认回读值：`VirtualDisplayConfig` 里的密度在部分 OEM 上会被忽略，而 App 侧是按
     * "像素与密度一起缩"算的几何——密度没落地，屏里 App 就会按主屏密度排版，看起来整体放大。
     * 校正走 `IWindowManager.setForcedDisplayDensityForUser`，等价于 `wm density -d <id> <dpi>`，
     * 只作用于这块新屏，不碰主屏；失败不拦建屏，如实留给日志。
     */
    private fun settleDisplayGeometry(
        displayId: Int,
        width: Int,
        height: Int,
        densityDpi: Int,
    ): DisplayGeometry {
        val requested = DisplayGeometry(width, height, densityDpi)
        val before = readDisplayGeometry(displayId) ?: return requested
        if (kotlin.math.abs(before.densityDpi - densityDpi) <= 2) return before
        val forced = runCatching { forceDisplayDensity(displayId, densityDpi) }.isSuccess
        val after = readDisplayGeometry(displayId) ?: before
        println(
            "density check: requested=${width}x$height@$densityDpi " +
                "before=${before.width}x${before.height}@${before.densityDpi} " +
                "after=${after.width}x${after.height}@${after.densityDpi} forced=$forced",
        )
        return after.copy(
            densityCorrected = forced && kotlin.math.abs(after.densityDpi - densityDpi) <= 2,
        )
    }

    /** 读这块屏真正生效的像素与密度（`getRealMetrics` 会带上 Override density）。 */
    private fun readDisplayGeometry(displayId: Int): DisplayGeometry? =
        runCatching {
            val managerClass = Class.forName("android.hardware.display.DisplayManagerGlobal")
            val global = managerClass.getDeclaredMethod("getInstance").invoke(null)
            val getRealDisplay = managerClass
                .getDeclaredMethod("getRealDisplay", Int::class.javaPrimitiveType)
                .apply { isAccessible = true }
            val display = getRealDisplay.invoke(global, displayId) as? Display ?: return@runCatching null
            val metrics = android.util.DisplayMetrics()
            @Suppress("DEPRECATION")
            display.getRealMetrics(metrics)
            if (metrics.widthPixels <= 0 || metrics.heightPixels <= 0 || metrics.densityDpi <= 0) {
                null
            } else {
                DisplayGeometry(metrics.widthPixels, metrics.heightPixels, metrics.densityDpi)
            }
        }.getOrNull()

    /** 与 `wm density <dpi> -d <displayId>` 同一条 WMS 调用；只改这一块屏的密度。 */
    private fun forceDisplayDensity(displayId: Int, densityDpi: Int) {
        val binder = Class.forName("android.os.ServiceManager")
            .getMethod("getService", String::class.java)
            .invoke(null, android.content.Context.WINDOW_SERVICE) as? android.os.IBinder ?: return
        val windowManager = Class.forName("android.view.IWindowManager\$Stub")
            .getMethod("asInterface", android.os.IBinder::class.java)
            .invoke(null, binder) ?: return
        val method = windowManager.javaClass.methods.firstOrNull { candidate ->
            candidate.name == "setForcedDisplayDensityForUser" && candidate.parameterTypes.size == 3
        } ?: return
        method.invoke(windowManager, displayId, densityDpi, 0)
    }

    private fun createDisplay(
        name: String,
        width: Int,
        height: Int,
        densityDpi: Int,
        extraFlags: Int = 0,
    ): HeldDisplay {
        require(width > 0 && height > 0 && densityDpi > 0) { "尺寸参数不完整：$width x $height @ $densityDpi" }
        val managerClass = Class.forName("android.hardware.display.DisplayManagerGlobal")
        val global = managerClass.getDeclaredMethod("getInstance").invoke(null) as Any
        val field = managerClass.getDeclaredField("mDm").apply { isAccessible = true }
        val manager = field.get(global) ?: error("拿不到 IDisplayManager")
        val create =
            manager.javaClass.methods.firstOrNull { method ->
                method.name == "createVirtualDisplay" &&
                    method.parameterTypes.size == 4 &&
                    method.parameterTypes[0] == VirtualDisplayConfig::class.java &&
                    method.parameterTypes[1] == IVirtualDisplayCallback::class.java &&
                    method.parameterTypes[3] == String::class.java
            } ?: error("这台机的 IDisplayManager 没有 createVirtualDisplay(config,callback,projection,owner)")

        var flags = 0
        val skipped = mutableListOf<String>()
        for (flag in REQUIRED_FLAGS) {
            val value = flagValue(flag)
            if (value == 0) skipped += flag else flags = flags or value
        }
        flags = flags or extraFlags
        val sink = SinkTexture()
        val surface = sink.surface
        val config =
            VirtualDisplayConfig.Builder(name, width, height, densityDpi)
                .setSurface(surface)
                .setFlags(flags)
                .build()
        val callback = HostCallback()
        val displayId = create.invoke(manager, config, callback, null, OWNER_PACKAGE) as Int
        if (displayId < 0) error("建屏被拒绝，displayId=$displayId")
        return HeldDisplay(
            manager = manager,
            callback = callback,
            surface = surface,
            texture = sink.texture,
            sinkFrames = { sink.frames.get() },
            displayId = displayId,
            trustedFlag = readTrusted(managerClass, global, displayId),
            appliedFlags = flags,
            skippedFlags = skipped,
        )
    }

    /**
     * 持有者自己的那块空面。它同时是一个判别器：换面之后这个计数还在涨，说明合成器仍往旧面送帧
     * （换面没真生效）；停住不动则说明屏里没有新内容、合成器本来就不出帧。
     * 监听里必须把帧取走，否则队列塞满之后连这个数也会失真。
     */
    private class SinkTexture {
        val frames = AtomicInteger(0)
        private val thread = HandlerThread("host-sink").apply { start() }
        val texture = SurfaceTexture(0)
        val surface = Surface(texture)

        init {
            texture.setOnFrameAvailableListener(
                {
                    runCatching { texture.updateTexImage() }
                    frames.incrementAndGet()
                },
                Handler(thread.looper),
            )
        }
    }

    /**
     * 屏到底是不是可信的，只能回读：旗子写了不等于框架认。这一步失败不拦停，但状态里如实写
     * `-1`（未知），App 侧看到非 1 就该把"输入法不会再回主屏"这句承诺收回去。
     */
    private fun readTrusted(
        managerClass: Class<*>,
        global: Any,
        displayId: Int,
    ): Int =
        runCatching {
            val method = managerClass.getDeclaredMethod("getRealDisplay", Int::class.javaPrimitiveType)
            method.isAccessible = true
            val display = method.invoke(global, displayId) ?: return@runCatching -1
            val trusted = display.javaClass.getMethod("isTrusted").apply { isAccessible = true }
            if (trusted.invoke(display) as Boolean) 1 else 0
        }.getOrDefault(-1)

    /** 命令文件是"写一次算一次"的：读完就删，否则 stop 会在每轮轮询里重复生效。 */
    private fun File.readCommand(): String? =
        runCatching { readText().trim() }.getOrNull()?.takeIf { it.isNotEmpty() }?.also { delete() }

    /**
     * 降载中的那一个 App。只有"搬出去了"和"没搬出去"两种状态，没有"搬了一半"：
     * 每一步都以回读到任务真的在那块屏上为准，回读不成就保持原样。
     */
    private class Park {
        var taskId = 0
        var packageName = ""
        var sinceEpochMs = 0L
        var awayTicks = 0
        var error = ""
        /**
         * 上一次 park 指令读到的结论：屏里没有任何可搬的 App。
         *
         * 单独记一个布尔而不是让 App 去认 [error] 的措辞：这两件事在界面上要分两头办——
         * "还没到时候"是一句提示，"搬不动"才是故障。读的是回读结果，不是命令发没发出去。
         */
        var empty = false
        val active: Boolean get() = taskId > 0
    }

    /** 一轮看守的三种结论：接着守、该收回屏里、这一轮没有证据（什么都不做）。 */
    private enum class ParkWatch { KEEP, RETURN, UNKNOWN }

    /**
     * 降载：把屏里最上面那个 App 搬到用户的主屏上给他看。
     *
     * 只搬一个：他要看的当前就是这一个，其余留在屏里等代理接着用。
     * 搬不成的三种原因——屏里没有 App、`am` 没跑起来、回读不到落点——都照实写进 [Park.error]，
     * 由界面原样递到用户面前；"点了没反应"和"为什么没反应"对人是两件事。
     */
    private fun parkApp(park: Park, displayId: Int) {
        if (park.active) return
        // 读不到清单 ≠ 屏里没有 App：前者只能照实说这次没读到，不能把上一轮的结论翻成"空屏"
        // 去劝用户白等（rootsOn 的约定，见 AdbTaskHandoff）。
        val roots = AdbTaskHandoff.rootsOn(displayId)
        if (roots == null) {
            // 没读到就没有结论：empty 必须落回 false，否则 App 会把这一次读失败报成
            // "屏里还没有 App"，让他白等一个其实没发生的空档。
            park.empty = false
            park.error = "无法读取该屏的任务清单，本次未执行搬运"
            return
        }
        val top = AdbTaskHandoff.topOf(roots)
        // 每一条 park 指令都要重新下结论：上一次是空屏、这一次屏里有 App，就必须翻回来，
        // 否则界面会一直拿到上一回的"还没到时候"。
        // 屏里有东西却分不出哪个在最上面（两个判据都读不到）不算空屏，也不能按清单顺序猜着搬：
        // 猜错就是把用户的另一个 App 甩到他主屏上。
        park.empty = roots.isEmpty()
        if (top == null) {
            park.error =
                if (roots.isEmpty()) "该屏没有可移出的应用" else "无法确定该屏最顶层的任务，本次未执行搬运"
            return
        }
        park.error = ""
        val failure = moveTask(top.taskId, Display.DEFAULT_DISPLAY)
        if (failure != null) {
            park.error = failure
            return
        }
        park.taskId = top.taskId
        park.packageName = top.packageName
        park.sinceEpochMs = System.currentTimeMillis()
        park.awayTicks = 0
    }

    /**
     * 搬回虚拟屏。返回 false = 没搬回去（原因在 [Park.error]）：调用方要么把这次关闭顶回去，
     * 要么照实写进状态，不能假装用户主屏上那个 App 已经不见了。
     *
     * 记着的任务号可能在降载期间被系统换掉——实测那次代理在屏外又拉起了同一个 App，号从 2716 变成
     * 2717，旧号搬回去只得到 `am rc=255`，于是这次降载再也撤销不了、这块屏也永远关不掉。
     * 所以先回读它此刻挂在主屏上的号；这个包名已经不在主屏上时按"没东西可搬"算成搬回——
     * 硬记成失败会让关闭被无限顶回去，把屏留在设备上。
     */
    private fun unparkApp(park: Park, displayId: Int): Boolean {
        if (!park.active) return true
        val taskId = resolveParkTask(park) ?: run {
            clearPark(park)
            return true
        }
        val failure = moveTask(taskId, displayId)
        if (failure != null) {
            park.error = failure
            return false
        }
        clearPark(park)
        return true
    }

    /**
     * 现在该搬的那个任务号。旧号还在就照旧号；主屏上同包名换了号就接管新号；
     * 清单整块读不到时仍用旧号——"读不到"不是"任务没了"，那种时候猜一次就可能把他的 App 丢掉。
     */
    private fun resolveParkTask(park: Park): Int? {
        if (AdbTaskHandoff.root(park.taskId) != null) return park.taskId
        val main = AdbTaskHandoff.rootsOn(Display.DEFAULT_DISPLAY) ?: return park.taskId
        return main.filter { it.packageName == park.packageName }
            .maxByOrNull { it.lastActiveEpochMs }
            ?.taskId
            ?.also { park.taskId = it }
    }

    private fun clearPark(park: Park) {
        park.error = ""
        park.taskId = 0
        park.packageName = ""
        park.sinceEpochMs = 0L
        park.awayTicks = 0
        park.empty = false
    }

    /**
     * 降载期间的一轮看守：他在看就替这块屏续命，他走了就判定该收回屏里。
     *
     * 判据是**这个任务在它所在屏上还看不看得见**。本机 2026-10-25 逐态量过：搬过去 visible=true，
     * 用户小白条一滑回到聊天页或桌面那一刻变 false，再搬回去又回屏里。
     * 不用 `getTopComponentNameForDisplay`：这台 vivo 在降载之后照样报搬运之前那个包名，
     * 拿它当判据会把刚搬出来的 App 立刻搬回去。读不到 visible 就返回 UNKNOWN——
     * 宁可这块屏多挂一会儿，也不凭一次猜测把用户正在看的 App 藏起来。
     */
    private fun watchPark(park: Park, displayId: Int, now: Long): ParkWatch {
        if (now - park.sinceEpochMs >= PARK_MAX_MS) return ParkWatch.RETURN
        val recorded = AdbTaskHandoff.root(park.taskId)
        if (recorded != null) return judgePark(park, recorded, now)
        val main = AdbTaskHandoff.rootsOn(Display.DEFAULT_DISPLAY) ?: return ParkWatch.UNKNOWN
        // 换了号的同一个 App：接管新号接着看，别让它一直读成"没有证据"，那样用户走了也收不回来。
        val live = main.filter { it.packageName == park.packageName }
            .maxByOrNull { it.lastActiveEpochMs }
            ?.also { park.taskId = it.taskId }
            // 这个包名已经不在主屏上了——他自己划掉了，或者 App 退出——降载这件事到此为止。
            ?: return ParkWatch.RETURN
        return judgePark(park, live, now)
    }

    private fun judgePark(park: Park, root: AdbTaskHandoff.Root, now: Long): ParkWatch {
        // 已经不挂在主屏上了：他自己从最近任务里拖走了，或者这个 App 退到了后台。降载这件事到此为止。
        if (root.displayId != Display.DEFAULT_DISPLAY) return ParkWatch.RETURN
        return when (root.visible) {
            true -> {
                park.awayTicks = 0
                ParkWatch.KEEP
            }
            null -> ParkWatch.UNKNOWN
            false -> {
                park.awayTicks += 1
                val gone = park.awayTicks >= PARK_AWAY_TICKS && now - park.sinceEpochMs >= PARK_GRACE_MS
                if (gone) ParkWatch.RETURN else ParkWatch.KEEP
            }
        }
    }

    /**
     * 把根任务搬到某块屏，走 `am display move-stack`，不走 binder 上那条同名方法。
     *
     * 实测（2026-10-25，同一条 shell 身份的 app_process）：直接反射调
     * `IActivityTaskManager.moveRootTaskToDisplay` 会把调用进程当场打死，host.log 只剩一行 Killed，
     * 任务一动不动；而 `am` 内部走的正是服务端同一个方法，两个方向都搬得动、进程和界面状态都不丢。
     * 成功判据不是 rc=0——那只证明命令被受理——是回读到这个任务确实落在那块屏上。
     * 回读不到有两种写法：**读不出清单**和**清单里没有它**；前者这次不算搬成，也不给用户下结论。
     */
    private fun moveTask(taskId: Int, targetDisplayId: Int): String? {
        val failure = runCatching {
            val process = Runtime.getRuntime().exec(
                arrayOf("/system/bin/sh", "-c", "am display move-stack $taskId $targetDisplayId true"),
            )
            try {
                // 三条管道各是一个 fd：这条命令不写 stdin，stdout 我们也从不读，两头都得当场交回。
                runCatching { process.outputStream.close() }
                if (!process.waitFor(MOVE_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                    process.destroyForcibly()
                    return@runCatching "搬运没有在规定时间里回来"
                }
                val stderr = runCatching { process.errorStream.use { it.readBytes().toString(Charsets.UTF_8) } }
                    .getOrDefault("")
                    .lineSequence()
                    .firstOrNull { it.isNotBlank() }
                    ?.trim()
                    .orEmpty()
                if (process.exitValue() != 0) "am rc=${process.exitValue()} $stderr" else null
            } finally {
                runCatching { process.inputStream.close() }
                runCatching { process.errorStream.close() }
            }
        }.getOrElse { "搬运没跑起来：${it.describe()}" }
        if (failure != null) return failure
        var confirmedAbsent = false
        val verifyDeadline = System.currentTimeMillis() + MOVE_VERIFY_MS
        while (System.currentTimeMillis() < verifyDeadline) {
            // 回读走 rootsOn：它分得出"清单没读出来"（null）和"读到了、里面没有这个任务"（空/不含）。
            // 用 root(taskId) 就只剩一个 null，那种时刻要说的是"我没看见"，不是"它不在那儿"——
            // 后者是给用户和 park_error 的结论，说错一次就可能把一次 binder 抖动记成搬运失败。
            val landed = AdbTaskHandoff.rootsOn(targetDisplayId)
            if (landed != null) {
                if (landed.any { it.taskId == taskId }) return null
                confirmedAbsent = true
            }
            Thread.sleep(80L)
        }
        if (confirmedAbsent) return "搬完了，但回读到它不在 $targetDisplayId 号屏上"
        return "搬完之后一直读不到任务清单，这一趟没能确认它落在哪块屏"
    }

    /**
     * 一条命令是不是"把观看页那块面交过来"：`surface <令牌>`；空令牌 = 收回画面。
     * 返回 null = 不是这一族。单独拆出来，"别把 surfacexxx 当成 surface"这条判据才钉得住。
     */
    fun surfaceTokenOf(command: String): String? = when {
        command == "surface" -> ""
        // 令牌只认第一个词：命令是我们自己写的（`printf %s` 不带换行），多出来的片段一律不算令牌的一部分，
        // 对不上 broker 那份就等于没挂上，失败方向是"照旧截屏"而不是"挂错一块面"。
        command.startsWith("surface ") -> command.removePrefix("surface ").trim().substringBefore(' ')
        else -> null
    }

    /**
     * 出画面换人：把虚拟屏的输出面在"持有者自己的空面"和"观看页那块 TextureView 面"之间换来换去。
     *
     * 为什么要这么一层：换面的接口（`setVirtualDisplaySurface`）要的是建屏时那个回调令牌，它只活在
     * 本进程里；而画面在 App 那一头。App 把面挂在一个一次性令牌下，这里是去取的那一方。
     *
     * 所有 binder 调用都放在自己的线程上：provider 是跨进程的，App 主线程忙的时候这一下要等，
     * 而本进程的主循环还要盯着主人死没死、收 stop 命令，一秒都不能停。
     * 失败只落 [mode]/[error]，不抛——屏照常可用，App 那侧会退回逐帧截屏（兜底不许静默失效）。
     */
    private class SurfaceBridge(
        private val manager: Any,
        private val callback: IVirtualDisplayCallback,
        private val sink: Surface,
        private val authority: String,
    ) {
        @Volatile
        var mode: String = SURFACE_SINK
            private set

        @Volatile
        var error: String = ""
            private set

        private val worker = Executors.newSingleThreadExecutor { Thread(it, "surface-bridge") }
        private var token: String? = null
        private var stream: Surface? = null

        fun request(newToken: String) {
            if (mode == SURFACE_STREAM && token == newToken) return
            token = newToken
            if (mode != SURFACE_STREAM) mode = SURFACE_PENDING
            error = ""
            worker.execute { applyStream(newToken) }
        }

        fun release() {
            token = null
            if (mode == SURFACE_SINK && stream == null) return
            mode = SURFACE_PENDING
            worker.execute { applySink() }
        }

        /** 退出前收尾：先同步把面换回去（紧接着就是 releaseVirtualDisplay，异步那一趟赶不上），再停线程。 */
        fun close() {
            token = null
            runCatching { setSurface(sink) }
            worker.shutdown()
            runCatching { worker.awaitTermination(300L, TimeUnit.MILLISECONDS) }
            stream?.let { runCatching { it.release() } }
            stream = null
        }

        private fun applyStream(expected: String) {
            val fetched = runCatching { fetch(expected) }.getOrElse { failure ->
                fail("fetch", failure)
                return
            }
            runCatching { setSurface(fetched) }
                .onSuccess {
                    stream?.let { runCatching { it.release() } }
                    stream = fetched
                    mode = SURFACE_STREAM
                    println("[surface] live $authority")
                    System.out.flush()
                }
                .onFailure { failure ->
                    runCatching { fetched.release() }
                    fail("apply", failure)
                }
        }

        private fun applySink() {
            runCatching { setSurface(sink) }
                .onSuccess {
                    stream?.let { runCatching { it.release() } }
                    stream = null
                    mode = SURFACE_SINK
                    error = ""
                    println("[surface] sink restored")
                    System.out.flush()
                }
                .onFailure { failure -> fail("restore", failure) }
        }

        private fun fail(stage: String, failure: Throwable) {
            error = failure.summary()
            mode = SURFACE_FAILED
            println("[surface] $stage failed: $error")
            System.out.flush()
        }

        private fun setSurface(target: Surface) {
            manager.javaClass
                .getMethod(
                    "setVirtualDisplaySurface",
                    IVirtualDisplayCallback::class.java,
                    Surface::class.java,
                )
                .invoke(manager, callback, target)
        }

        /**
         * 去 App 的 provider 取那块面。
         *
         * 走 `getContentProviderExternal` 而不走 `ContentResolver.call`：本进程是 app_process，不是
         * 一个注册过的应用，`ContentResolver` 那条路会拿"调用包名 android 对不上 uid 2000"把我们打回来
         * （10-27 实测）。外部 provider 这条路用的是 shell 身份 + 包名，AMS 认。
         */
        private fun fetch(expected: String): Surface {
            val source = AttributionSource.Builder(Process.myUid())
                .setPackageName(SHELL_PACKAGE)
                .build()
            val am = Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null)
            val ref = Binder()
            val holder = am.javaClass.methods.first {
                it.name == "getContentProviderExternal" && it.parameterTypes.size == 4
            }.invoke(am, authority, 0, ref, SHELL_PACKAGE) ?: error("拿不到 $authority 的 provider")
            try {
                val provider = holder.javaClass.getField("provider").get(holder)
                    ?: error("$authority 没有 provider")
                val reply = provider.javaClass.methods.first {
                    it.name == "call" && it.parameterTypes.size == 5
                }.invoke(
                    provider,
                    source,
                    authority,
                    VirtualScreenSurfaceProvider.METHOD_SURFACE,
                    expected,
                    null,
                ) as? Bundle ?: error("$authority 没有交出画面")
                @Suppress("DEPRECATION")
                val surface: Surface? = reply.getParcelable(VirtualScreenSurfaceProvider.KEY_SURFACE)
                return surface ?: error("provider 回包里没有面")
            } finally {
                runCatching {
                    am.javaClass.methods.first {
                        it.name == "removeContentProviderExternal" && it.parameterTypes.size == 2
                    }.invoke(am, authority, ref)
                }
            }
        }

        private fun Throwable.summary(): String =
            generateSequence(this) { it.cause }
                .joinToString(" <- ") {
                    "${it::class.java.simpleName} ${it.message?.replace('\n', ' ') ?: ""}"
                }
                .take(400)
    }

    private class HostCallback : IVirtualDisplayCallback.Stub() {        override fun onPaused() {
            println("[cb] onPaused")
            System.out.flush()
        }

        override fun onResumed() {
            println("[cb] onResumed")
            System.out.flush()
        }

        override fun onStopped() {
            println("[cb] onStopped")
            System.out.flush()
        }
    }

    private class HeldDisplay(
        val manager: Any,
        val callback: IVirtualDisplayCallback,
        val surface: Surface,
        @Suppress("unused") private val texture: SurfaceTexture,
        val sinkFrames: () -> Int,
        val displayId: Int,
        val trustedFlag: Int,
        val appliedFlags: Int,
        val skippedFlags: List<String>,
    ) {
        fun release() {
            manager.javaClass
                .getMethod("releaseVirtualDisplay", IVirtualDisplayCallback::class.java)
                .invoke(manager, callback)
        }
    }

    private fun File.writeAtomically(payload: JSONObject) {
        // 先写临时文件再改名：App 那边是 cat 轮询，半截 JSON 会被读成"状态不明"而误判屏没了。
        val temp = File(parentFile, "$name.tmp")
        val written = runCatching { temp.writeText(payload.toString()) }
        if (written.isFailure) {
            // 这一句必须留在 host.log：写失败时这份 status 停在**上一轮**的内容，App 会把旧心跳
            // 当成当前状态——包括终态那一次（release_failed、sink、audio_restore_failed 全丢）。
            println("[status] write FAILED $name ${written.exceptionOrNull()?.describe()}")
            temp.delete()
            System.out.flush()
            return
        }
        if (!temp.renameTo(this)) {
            println("[status] rename FAILED -> $name still holds the previous round")
            System.out.flush()
            temp.delete()
        }
    }

    private fun Array<String>.intAt(index: Int, default: Int = 0): Int =
        getOrNull(index)?.trim()?.toIntOrNull() ?: default

    private fun Throwable.describe(): String =
        generateSequence(this) { it.cause }
            .joinToString(" <- ") { "${it::class.java.simpleName} ${it.message?.replace('\n', ' ') ?: ""}" }
            .take(400)
}
