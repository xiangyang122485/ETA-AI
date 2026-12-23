package io.github.mangi.eta.debug

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.display.DisplayManager
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.Display
import android.view.Surface
import android.view.WindowManager
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import android.util.SparseArray
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import io.github.mangi.eta.agent.accessibility.AgentAccessibilityService
import io.github.mangi.eta.agent.accessibility.AgentDisplayTarget
import io.github.mangi.eta.agent.adb.AdbAccess
import io.github.mangi.eta.agent.adb.AdbException
import io.github.mangi.eta.agent.adb.AdbProtocol
import io.github.mangi.eta.agent.adb.AdbStream
import io.github.mangi.eta.agent.device.AdbPrivilegedCommandChannel
import io.github.mangi.eta.agent.device.AndroidDisplaySizeParser
import io.github.mangi.eta.agent.device.BoundedRootCommandExecutor
import io.github.mangi.eta.agent.device.ShellDeviceController
import io.github.mangi.eta.agent.display.AdbDisplayHolder
import io.github.mangi.eta.agent.display.AdbDisplayHost
import io.github.mangi.eta.agent.display.AdbDisplayState
import io.github.mangi.eta.agent.display.MirrorSurfaceBroker
import io.github.mangi.eta.agent.display.VirtualScreenCapture
import io.github.mangi.eta.agent.display.VirtualScreenCoordinator
import io.github.mangi.eta.agent.display.VirtualScreenPolicy
import io.github.mangi.eta.agent.ime.AgentImeGuard
import io.github.mangi.eta.agent.runtime.AgentScreenAwakeLease
import io.github.mangi.eta.agent.terminal.DetachedTaskSupervisor
import io.github.mangi.eta.agent.terminal.RootShellTerminalController
import io.github.mangi.eta.agent.terminal.TerminalEnvironment
import io.github.mangi.eta.agent.terminal.TerminalExecutionContext
import io.github.mangi.eta.agent.terminal.TerminalRuntime
import io.github.mangi.eta.agent.tool.device.LogcatQuery
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.data.model.VirtualScreenSettings
import io.github.mangi.eta.data.repository.VirtualScreenSettingsRepository
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 回答「无障碍到底看得见哪块屏」。这个问题在 PC 侧问不到：Android 16 上 UiAutomation 已经不在
 * shell 可见的类路径里，设备自带的 uiautomator runtest 又因为 android.test.* 被删而跑不起来，
 * 只有借 Eta 自己那个常驻服务才读得到 windows 按 displayId 的真实分布。
 *
 * 入口必须是 Activity 不能是 Service：vivo 会静默丢掉后台 startService，而 start-foreground-service
 * 那条路要求 5 秒内调 startForeground()，做不到就直接把进程 main 线程打死（连带无障碍一起掉线）。
 * am start 是实测唯一被稳定兑现的触发方式，还能用 --display 指定落在哪块屏上。
 *
 * am start --display 58 -n io.github.mangi.eta.dev/io.github.mangi.eta.debug.GuiSelfCheckActivity \
 *   --ei display 58 --es needle WLAN --ez click true
 *
 * `--es settext <字> --es pkg <目标包> --ez seat false`：跳过占位，直接对目标屏上的可编辑节点
 * 做一次 ACTION_SET_TEXT。这一条要证明的是「代理填字不需要输入法」——成立的话整套座位仲裁可以删掉。
 *
 * am start --display 63 -n io.github.mangi.eta.dev/io.github.mangi.eta.debug.GuiSelfCheckActivity \
 *   --ei display 63 --es pkg com.tongyi.intl --es settext helloqwen --ez seat false
 *
 * `--ez prodtap true --ei tapx <x> --ei tapy <y>`：直接调生产 `ShellDeviceController.tap()`，
 * 走完整那道「点中可编辑节点才抢输入法座位」的闸。探针自己的 performAction 绕过了它，测不到。
 * 坐标给 `-1` 则只列出目标屏的可编辑节点并判断命中，不注入任何点击。
 *
 * `--ez adbterm true`：只跑 adb 执行身份在**工具层**的验收（`terminal` / `terminal_job` /
 * `terminal_daemon` / 文件工具都交给生产那个 `RootShellTerminalController`）。这一段不取树、
 * 不截图、不碰输入法，也完全不注入输入，所以跟主屏无关。
 *
 * `--ez adboff true`：把执行身份临时关掉，验证 `ADB_REQUIRED` 那道拒绝确实是拒绝而不是偷偷降级，
 * 随后立刻重新开启并重连。这条会改设置，所以只在明确要测负路径时单独跑。
 *
 * `--ez adbstdin true`：判别 stdin 那条流上「退出码回不来」到底卡在哪一段（子进程读输入 vs 我们发过 WRTE）。
 *
 * `--ez screenlease true [--ez leaseskip true] [--ei leasesec 45]`：拿生产那同一把屏幕保活锁，
 * 按 2.5s 节拍记 `isInteractive`/0 号屏状态。skip 是不拿锁的负对照；脚本负责把自动熄屏时间调短再调回来。
 */
class GuiSelfCheckActivity : Activity() {

    // 这里从主线程起 Thread 是刻意为之：探针内部要等无障碍的跨屏查询 post 回主线程，
    // 若整段直接跑在 onCreate 里就会自己 join 死自己（见下方同一处注释）。
    @SuppressLint("ThreadConstraint")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 只为在虚拟屏里造一个"有内容在变"的窗口：换面之后合成器肯不肯往新面出帧，靠它来判别。
        // 纯色窗口，几秒后自己收掉；不写结果文件、不跑任何探针（探针本体跑在主屏那一个实例里）。
        if (intent?.getBooleanExtra(EXTRA_VISIBLE, false) == true) {
            val ms = (intent?.getIntExtra(EXTRA_VISIBLE_MS, 6_000) ?: 6_000).coerceIn(500, 20_000)
            if (intent?.getBooleanExtra(EXTRA_SCROLL, false) == true) {
                // 可滚动的长列表：拖动探针要在这里量"目标应用什么时候收到移动事件"。
                // 每行一个编号，滚到哪儿一眼看得出来；触摸事件全记进 [DragTrace]。
                val label = android.widget.TextView(this).apply {
                    text = (0 until 300).joinToString("\n") { "row $it" }
                    textSize = 26f
                    setTextColor(0xFF202020.toInt())
                    setPadding(24, 24, 24, 24)
                }
                val scrollView = android.widget.ScrollView(this).apply {
                    setBackgroundColor(0xFFFFFFFF.toInt())
                    addView(label)
                    setOnTouchListener { _, event ->
                        DragTrace.onTouch(event)
                        false
                    }
                }
                DragTrace.scrollView = java.lang.ref.WeakReference(scrollView)
                setContentView(scrollView)
                android.os.Handler(mainLooper).postDelayed({ finish() }, ms.toLong())
                return
            }
            val animate = intent?.getBooleanExtra(EXTRA_ANIMATE, false) == true
            if (animate) {
                // 每帧都动：量的是这条管道能跟住多少帧，而不是"内容变一下能到一帧"。
                val bar = android.view.View(this).apply { setBackgroundColor(0xFF3355FF.toInt()) }
                val root = android.widget.FrameLayout(this).apply {
                    setBackgroundColor(0xFFF5F5F5.toInt())
                    addView(bar, android.widget.FrameLayout.LayoutParams(160, 160))
                }
                setContentView(root)
                val ticker = object : Runnable {
                    var x = 0
                    override fun run() {
                        x = (x + 12) % 600
                        bar.translationX = x.toFloat()
                        bar.postOnAnimation(this)
                    }
                }
                bar.postOnAnimation(ticker)
                android.os.Handler(mainLooper).postDelayed(
                    { bar.removeCallbacks(ticker); finish() },
                    ms.toLong(),
                )
                return
            }
            val label = android.widget.TextView(this).apply {
                setBackgroundColor(0xFFF5F5F5.toInt())
                text = "mirror probe window"
            }
            setContentView(label)
            // 每 200ms 改一次字：只有内容真的变化，合成器才会重绘这块虚拟屏。
            val ticker = object : Runnable {
                var ticks = 0
                override fun run() {
                    ticks++
                    label.text = "mirror probe tick=$ticks"
                    label.postDelayed(this, 200)
                }
            }
            label.post(ticker)
            android.os.Handler(mainLooper).postDelayed({ label.removeCallbacks(ticker); finish() }, ms.toLong())
            return
        }
        // 探针自己不许抢焦点：否则它一启动就把目标屏变成前台，测到的永远是"代理屏正在被用"这一种状态。
        window.setFlags(
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM,
        )
        // 结果必须同时落文件：这台 ROM 上应用进程的日志会被 logcat 吞掉（pid 一条都进不去），
        // 只有 files/ 里的东西能用 run-as 稳定读回来。marker 用来证明这份结果不是上一次的残留。
        // 探针卡住时也要看得见卡在哪一步：结果只在最后一次性写盘，卡死就等于只剩 "status=running"
        // 四个字（#19 那轮验证就为此白等了八分钟，什么也没测出来）。这里每 3 秒把当前进度刷进
        // 同一个文件，读数的人按 status/outcome 分辨"进度快照"还是"完整结果"。
        val marker = System.nanoTime().toString()
        val out = File(filesDir, OUT_FILE)
        val writeLock = Any()
        write(out, "marker=$marker status=running\n")
        val flusherStop = AtomicBoolean(false)
        Thread {
            while (!flusherStop.get()) {
                synchronized(writeLock) {
                    if (!flusherStop.get()) {
                        liveReport?.let { write(out, "marker=$marker status=running\n$it\n${stackSnapshot()}") }
                    }
                }
                Thread.sleep(3_000)
            }
        }.start()
        val display = intent?.getIntExtra(EXTRA_DISPLAY, -1) ?: -1
        val needle = intent?.getStringExtra(EXTRA_NEEDLE)?.takeIf { it.isNotEmpty() }
        val click = intent?.getBooleanExtra(EXTRA_CLICK, false) ?: false
        val setText = intent?.getStringExtra(EXTRA_SETTEXT)?.takeIf { it.isNotEmpty() }
        val targetPackage = intent?.getStringExtra(EXTRA_PKG)?.takeIf { it.isNotEmpty() }
        val useProductionPath = intent?.getBooleanExtra(EXTRA_PRODUCTION, false) ?: false
        val takeSeat = intent?.getBooleanExtra(EXTRA_SEAT, true) ?: true
        val prodTap = if (intent?.getBooleanExtra(EXTRA_PRODTAP, false) == true) {
            val x = intent?.getIntExtra(EXTRA_TAP_X, -1) ?: -1
            val y = intent?.getIntExtra(EXTRA_TAP_Y, -1) ?: -1
            if (x >= 0 && y >= 0) x to y else -1 to -1
        } else {
            null
        }
        val adbTerminal = intent?.getBooleanExtra(EXTRA_ADBTERM, false) ?: false
        val adbOff = intent?.getBooleanExtra(EXTRA_ADBOFF, false) ?: false
        val adbStdin = intent?.getBooleanExtra(EXTRA_ADBSTDIN, false) ?: false
        val adbWire = intent?.getBooleanExtra(EXTRA_ADBWIRE, false) ?: false
        val localSock = intent?.getBooleanExtra(EXTRA_LOCALSOCK, false) ?: false
        val localSockName = intent?.getStringExtra(EXTRA_LOCALSOCK_NAME)?.takeIf { it.isNotEmpty() }
            ?: "eta-ls-1"
        val localSockKill = intent?.getStringExtra(EXTRA_LOCALSOCK_KILL)?.takeIf { it.isNotEmpty() }
            ?: "kill"
        val adbDisplay = intent?.getBooleanExtra(EXTRA_ADBDISPLAY, false) ?: false
        val mirrorSurface = intent?.getBooleanExtra(EXTRA_MIRROR_SURFACE, false) ?: false
        val mirrorDrag = intent?.getBooleanExtra(EXTRA_MIRROR_DRAG, false) ?: false
        val vdLifecycle = intent?.getBooleanExtra(EXTRA_VD_LIFECYCLE, false) ?: false
        val vdReconcile = intent?.getBooleanExtra(EXTRA_VD_RECONCILE, false) ?: false
        val screenLease = intent?.getBooleanExtra(EXTRA_SCREEN_LEASE, false) ?: false
        val leaseSkip = intent?.getBooleanExtra(EXTRA_LEASE_SKIP, false) ?: false
        val leaseSeconds = intent?.getIntExtra(EXTRA_LEASE_SECONDS, 45) ?: 45
        // 自检必须整体跑在子线程：无障碍的跨屏窗口查询要 post 回主线程执行，
        // 而 onCreate 就在主线程——主线程一边等结果一边被占着，等于自己 join 死自己。
        Thread {
            val text = runCatching {
                when {
                    adbTerminal -> adbTerminalProbe()
                    adbOff -> adbDisabledProbe()
                    adbStdin -> adbStdinProbe()
                    adbWire -> adbStdinWireProbe()
                    localSock -> localSocketProbe(localSockName, localSockKill)
                    adbDisplay -> adbDisplayProbe()
                    mirrorSurface -> mirrorSurfaceProbe()
                    mirrorDrag -> mirrorDragProbe()
                    vdLifecycle -> virtualScreenLifecycleProbe()
                    vdReconcile -> vdReconcileProbe()
                    screenLease -> screenLeaseProbe(leaseSeconds, leaseSkip)
                    else -> runCheck(display, needle, click, setText, targetPackage, useProductionPath, takeSeat, prodTap)
                }
            }.fold(
                onSuccess = { "marker=$marker outcome=completed\n$it" },
                onFailure = { throwable ->
                    "marker=$marker outcome=crashed\n${Log.getStackTraceString(throwable)}"
                },
            )
            flusherStop.set(true)
            liveReport = null
            synchronized(writeLock) { write(out, text) }
            Log.i(TAG, text)
        }.start()
        finish()
    }

    private fun write(file: File, text: String) {
        runCatching { file.writeText(text) }
            .onFailure { Log.e(TAG, "cannot write $file", it) }
    }

    /** 进度快照：探针把当前那份 StringBuilder 挂在这里，看门狗线程每 3 秒抄一份进同一个文件。 */
    @Volatile
    private var liveReport: StringBuilder? = null

    /**
     * 进程内所有线程的当前栈，只留"停在 Eta 自己代码里"的那些。
     *
     * 探针卡死时进度文件里只剩一句 status=running，等于什么也没测（#19 那轮为此白等八分钟）。
     * 有了这份栈就不用猜：卡在哪一行、是不是在等一把别人没还的锁，一眼看得见。
     */
    private fun stackSnapshot(): String = runCatching {
        Thread.getAllStackTraces().entries
            .mapNotNull { (thread, frames) ->
                val mine = frames.filter { it.className.startsWith("io.github.mangi") }
                    .take(5)
                    .joinToString(" <= ") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }
                if (mine.isBlank()) null else "[${thread.name} ${thread.state}] $mine"
            }
            .joinToString("\n", prefix = "--- stacks ---\n")
            .take(4_000)
    }.getOrDefault("")

    /**
     * 「虚拟屏的出画面换到这一页的面上」这条链的验收：真建一块屏 → 把一块 SurfaceTexture 挂进 broker →
     * 请持有者换面 → 数这块面上真到了多少帧 → 收回面 → 关屏。全程不碰代理、不占主屏。
     *
     * 判据要两条一起看：账本 `surface:stream` 只证明持有者换面的 binder 调用没抛；
     * `onFrameAvailable` 的次数才证明虚拟屏的画面真的合成到了这块面上。只有前者就是
     * "受理了但没画面"，而这正是这条路最可能的失败方式。
     *
     * am start -n io.github.mangi.eta.dev/io.github.mangi.eta.debug.GuiSelfCheckActivity \
     *   --ez mirrorsurface true --ei holdsec 90
     */
    private fun mirrorSurfaceProbe(): String {
        val report = StringBuilder()
        liveReport = report
        val holdSeconds = intent?.getIntExtra(EXTRA_HOLD_SECONDS, 90) ?: 90
        report.appendLine(
            "adb enabled=${AdbAccess.isEnabled} connected=${AdbAccess.isConnected} " +
                "principal=${AdbAccess.state.value.principal}",
        )
        report.appendLine("ledgerBefore=${AdbDisplayHolder.readState()}")
        val size = AndroidDisplaySizeParser.parse(AdbAccess.execute("wm size", 5_000, 512).stdout)
        val density = Regex("""(?m)^\s*(?:Override|Physical) density:\s*(\d+)\s*$""")
            .find(AdbAccess.execute("wm density", 5_000, 512).stdout)
            ?.groupValues?.get(1)?.toIntOrNull()
        if (size == null || density == null) {
            report.appendLine("ABORT 主屏尺寸或密度读不到 size=$size density=$density")
            return report.toString()
        }
        val startAt = SystemClock.elapsedRealtime()
        val started = AdbDisplayHolder.start(applicationContext, size.first, size.second, density, holdSeconds)
        report.appendLine(
            "start ok=${started.ok} code=${started.errorCode} error=${started.error.take(200)} " +
                "waitedMs=${SystemClock.elapsedRealtime() - startAt}",
        )
        val state = AdbDisplayHolder.readState()
        report.appendLine("ledger=$state")
        if (state?.isHolding != true) {
            report.appendLine("ABORT 没建出屏，换面这条链不用测了")
            report.appendLine("hostLog=" + AdbDisplayHolder.tailLog(20).replace("\n", " | "))
            return report.toString()
        }

        // 取帧端必须挂在一个真实的图形上下文上：不挂的话缓冲还不回去，队列一满合成器就停投递，
        // 数出来永远只有第一帧（上一轮就是这么误判成"没有画面在动"的）。生产那条是 TextureView
        // 在渲染线程里消费，等价于这里。
        val sink = GlFrameSink(state.width, state.height)
        val frames = sink.frames
        if (sink.producer == null) {
            report.appendLine("ABORT 取帧端没建起来 err=${sink.error}")
            AdbDisplayHolder.stop()
            return report.toString()
        }
        val surface = sink.producer!!
        try {
            val identity = VirtualScreenCoordinator.identityFor(state) ?: return report.toString()
            val offer = MirrorSurfaceBroker.offer(surface, state.width, state.height, identity)
            report.appendLine(
                "offer token=${offer.token.take(8)}… size=${state.width}x${state.height} " +
                    "surfaceBefore=${AdbDisplayHolder.readState()?.surface}",
            )
            val offerAt = SystemClock.elapsedRealtime()
            report.appendLine("offerWritten=${AdbDisplayHolder.offerSurface(offer.token)}")
            var live = false
            var failure = ""
            while (SystemClock.elapsedRealtime() - offerAt < 12_000) {
                val now = AdbDisplayHolder.readState()
                if (now?.surface == AdbDisplayState.SURFACE_STREAM) {
                    live = true
                    break
                }
                if (now?.surface == AdbDisplayState.SURFACE_FAILED) {
                    failure = now.surfaceError
                    break
                }
                Thread.sleep(250)
            }
            report.appendLine(
                "attach live=$live failed=${failure.ifBlank { "none" }} " +
                    "waitedMs=${SystemClock.elapsedRealtime() - offerAt} " +
                    "surface=${AdbDisplayHolder.readState()?.surface}",
            )
            // 兜底不许被换面弄坏：面挂上之后，观看页那条截屏路必须照样能出一帧。
            val fallback = VirtualScreenCapture.capture(
                applicationContext,
                state.displayId,
                expectedIdentity = identity,
            )
            report.appendLine(
                "fallbackCapture hasFrame=${fallback.hasFrame} source=${fallback.source} " +
                    "error=${fallback.error.ifBlank { "none" }}",
            )
            // 三秒真实帧：持有者说换了还不够，得看到画面真的喂到了这块面上。
            val sinkBefore = readSinkFrames()
            val framesBefore = frames.get()
            val windowAt = SystemClock.elapsedRealtime()
            Thread.sleep(3_000)
            val frameCount = frames.get() - framesBefore
            report.appendLine(
                "frames windowMs=${SystemClock.elapsedRealtime() - windowAt} count=$frameCount " +
                    "sinkFrames=$sinkBefore->${readSinkFrames()} " +
                    "surface=${AdbDisplayHolder.readState()?.surface} " +
                    "live_ok=${live && frameCount > 0}",
            )
            // 屏里没东西更新时合成器可能整段不出帧，光看 0 分不清"面没接上"和"没内容可画"。
            // 在屏里开一个每帧都在动的窗口，按秒数 10 秒：这条管道能跟上多少帧、会不会一顿一顿，
            // 只有连续的逐秒采样说得清（总数一样的两轮，可能是匀速，也可能是卡住两次再连补）。
            if (live) {
                val launch = AdbAccess.execute(
                    "am start --display ${state.displayId} -n " +
                        "$packageName/io.github.mangi.eta.debug.GuiSelfCheckActivity" +
                        " --ez $EXTRA_VISIBLE true --ez $EXTRA_ANIMATE true" +
                        " --ei $EXTRA_VISIBLE_MS 12000",
                    15_000,
                    2_048,
                )
                report.appendLine(
                    "contentWindow launch=${launch.stdout.trim().take(80)} " +
                        "refresh=${AgentDisplayTarget.find(applicationContext)?.refreshRate}",
                )
                sink.resetGaps()
                val contentAt = SystemClock.elapsedRealtime()
                val contentBefore = frames.get()
                val perSecond = StringBuilder()
                var previous = contentBefore
                for (second in 1..10) {
                    Thread.sleep(1_000)
                    val now = frames.get()
                    perSecond.append(now - previous).append(' ')
                    previous = now
                }
                val total = frames.get() - contentBefore
                val span = SystemClock.elapsedRealtime() - contentAt
                val sinkAfter = readSinkFrames()
                report.appendLine(
                    "contentFrames windowMs=$span count=$total avg_fps=${total * 1000 / span} " +
                        "maxGapMs=${sink.maxGapMs.get()} per_second=$perSecond" +
                        "sinkFrames=$sinkBefore->$sinkAfter " +
                        "surface=${AdbDisplayHolder.readState()?.surface}",
                )
                // 让那个窗口先自灭、任务清空，再关屏：release 会把残留任务甩到 0 号屏。
                Thread.sleep(3_000)
            }

            MirrorSurfaceBroker.clear(offer.token)
            val dropAt = SystemClock.elapsedRealtime()
            val dropped = AdbDisplayHolder.dropSurface()
            var backToSink = false
            while (SystemClock.elapsedRealtime() - dropAt < 8_000) {
                if (AdbDisplayHolder.readState()?.surface == AdbDisplayHost.SURFACE_SINK) {
                    backToSink = true
                    break
                }
                Thread.sleep(200)
            }
            report.appendLine(
                "drop written=$dropped backToSink=$backToSink " +
                    "waitedMs=${SystemClock.elapsedRealtime() - dropAt} " +
                    "surface=${AdbDisplayHolder.readState()?.surface} frames_total=${frames.get()}",
            )
        } finally {
            sink.close()
        }

        val stopAt = SystemClock.elapsedRealtime()
        val stopped = AdbDisplayHolder.stop()
        var final: AdbDisplayState? = AdbDisplayHolder.readState()
        while (SystemClock.elapsedRealtime() - stopAt < 20_000) {
            final = AdbDisplayHolder.readState()
            if (final?.isHolding != true) break
            Thread.sleep(300)
        }
        report.appendLine(
            "stop=$stopped waitedMs=${SystemClock.elapsedRealtime() - stopAt} ledgerAfter=$final",
        )
        report.appendLine("hostLog=" + AdbDisplayHolder.tailLog(30).replace("\n", " | "))
        return report.toString()
    }

    /**
     * 「拖动跟不跟手」的验收：在虚拟屏里放一个可滚动的长列表，用**生产那条**连续拖动
     * （[AgentAccessibilityService.beginMirrorDrag] + 逐帧 [AgentAccessibilityService.MirrorDragSession.move]
     * + 抬手收尾）走一条 1.5 秒的竖划，然后看目标窗口收到的触摸事件：
     *
     * - 移动事件是**散布在整个 1.5 秒里**（跟手），还是全挤在抬手之后几十毫秒里（回放）；
     * - 相邻两个移动事件的最大间隔（断没断、一顿一顿有多严重）；
     * - 列表最后滚了多远（真的动了，不是只看见事件）。
     *
     * 拖动这一路不经过界面，只经过"开始拖动 / 喂位置 / 收尾"这三个接口，所以这里量到的
     * 就是观看页手指拖动会走的那条链——除了 Compose 那层 4 行的胶水。
     */
    private fun mirrorDragProbe(): String {
        val report = StringBuilder()
        liveReport = report
        val holdSeconds = intent?.getIntExtra(EXTRA_HOLD_SECONDS, 120) ?: 120
        report.appendLine("ledgerBefore=${AdbDisplayHolder.readState()}")
        val size = AndroidDisplaySizeParser.parse(AdbAccess.execute("wm size", 5_000, 512).stdout)
        val density = Regex("""(?m)^\s*(?:Override|Physical) density:\s*(\d+)\s*$""")
            .find(AdbAccess.execute("wm density", 5_000, 512).stdout)
            ?.groupValues?.get(1)?.toIntOrNull()
        if (size == null || density == null) {
            report.appendLine("ABORT 主屏尺寸或密度读不到 size=$size density=$density")
            return report.toString()
        }
        val started = AdbDisplayHolder.start(applicationContext, size.first, size.second, density, holdSeconds)
        report.appendLine("start ok=${started.ok} code=${started.errorCode} error=${started.error.take(160)}")
        val state = AdbDisplayHolder.readState()
        report.appendLine("ledger=$state")
        if (state?.isHolding != true) {
            report.appendLine("ABORT 没建出屏，拖动这条链不用测了")
            report.appendLine("hostLog=" + AdbDisplayHolder.tailLog(20).replace("\n", " | "))
            return report.toString()
        }
        try {
            val service = AgentAccessibilityService.current()
            report.appendLine("accessibility=${service != null} display=${state.displayId}")
            if (service == null) return report.toString()

            DragTrace.clear()
            val launch = AdbAccess.execute(
                "am start --display ${state.displayId} -n " +
                    "$packageName/io.github.mangi.eta.debug.GuiSelfCheckActivity" +
                    " --ez $EXTRA_VISIBLE true --ez $EXTRA_SCROLL true --ei $EXTRA_VISIBLE_MS 25000",
                15_000,
                2_048,
            )
            report.appendLine("scrollWindow launch=${launch.stdout.trim().take(70)}")
            var targetAt = 0L
            val targetDeadline = SystemClock.elapsedRealtime() + 8_000
            while (SystemClock.elapsedRealtime() < targetDeadline) {
                if (DragTrace.hasTarget()) {
                    targetAt = SystemClock.elapsedRealtime()
                    break
                }
                Thread.sleep(100)
            }
            report.appendLine("scrollWindow attached=${targetAt > 0}")
            if (targetAt == 0L) {
                report.appendLine("ABORT 目标窗口没起来")
                return report.toString()
            }
            // 窗口刚挂上时可能还在做首帧布局，稍等一下再拖，量到的才是拖动本身。
            Thread.sleep(1_200)
            DragTrace.clear()
            val scrollBefore = DragTrace.scrollY()

            val fromY = state.height * 0.72f
            val toY = state.height * 0.30f
            val x = state.width * 0.5f
            val session = service.beginMirrorDrag(state.displayId, x, fromY)
            if (session == null) {
                report.appendLine("ABORT beginMirrorDrag 返回 null（这条链在这台机上不可用）")
                return report.toString()
            }
            val finished = CountDownLatch(1)
            val ok = java.util.concurrent.atomic.AtomicBoolean(false)
            val detail = java.util.concurrent.atomic.AtomicReference("")
            val segments = AtomicInteger(0)
            val dragMs = java.util.concurrent.atomic.AtomicLong(0)
            session.onFinished = { okFlag, why, count, elapsed ->
                ok.set(okFlag)
                detail.set(why)
                segments.set(count)
                dragMs.set(elapsed)
                finished.countDown()
            }
            val dragStartedAt = SystemClock.elapsedRealtime()
            val steps = (intent?.getIntExtra(EXTRA_DRAG_STEPS, DRAG_PROBE_STEPS) ?: DRAG_PROBE_STEPS)
                .coerceIn(10, 400)
            for (index in 1..steps) {
                val due = dragStartedAt + index * DRAG_PROBE_STEP_MS
                while (SystemClock.elapsedRealtime() < due) Thread.sleep(1)
                val t = index / steps.toFloat()
                session.move(x, fromY + (toY - fromY) * t)
            }
            val feedMs = SystemClock.elapsedRealtime() - dragStartedAt
            val abort = intent?.getBooleanExtra(EXTRA_DRAG_ABORT, false) == true
            val reported: Boolean
            if (abort) {
                // 谁都不来收尾（页面被销毁、协程被取消而没回调）：会话自己的兜底闸必须把手指松开。
                report.appendLine("dragAbort 不收尾，等会话自己松手")
                reported = finished.await(25, TimeUnit.SECONDS)
            } else {
                session.end()
                reported = finished.await(5, TimeUnit.SECONDS)
            }
            Thread.sleep(700)

            val events = DragTrace.snapshot()
            val down = events.firstOrNull { it[0] == 0L }
            val moves = events.filter { it[0] == 2L }
            val up = events.lastOrNull { it[0] == 1L }
            val maxGap = moves.map { it[1] }.zipWithNext { a, b -> b - a }.maxOrNull() ?: 0L
            val gaps = moves.map { it[1] }.zipWithNext { a, b -> b - a }
            val moveSpan = if (moves.size >= 2) moves.last()[1] - moves.first()[1] else 0L
            report.appendLine(
                "drag feedMs=$feedMs steps=$steps reported=$reported ok=${ok.get()} " +
                    "detail=${detail.get().ifBlank { "none" }} " +
                    "segments=${segments.get()} dragMs=${dragMs.get()}",
            )
            report.appendLine(
                "touch down=${down != null} moves=${moves.size} up=${up != null} " +
                    "downToFirstMoveMs=${if (down != null && moves.isNotEmpty()) moves.first()[1] - down[1] else -1} " +
                    "moveSpanMs=$moveSpan maxMoveGapMs=$maxGap " +
                    "gapsOver40=${gaps.count { it > 40 }} gapsOver80=${gaps.count { it > 80 }} " +
                    "lastMoveToUpMs=${if (up != null && moves.isNotEmpty()) up[1] - moves.last()[1] else -1}",
            )
            report.appendLine(
                "scroll before=$scrollBefore after=${DragTrace.scrollY()} " +
                    "moved=${DragTrace.scrollY() - scrollBefore} dy=${(toY - fromY).toInt()}",
            )
        } finally {
            val stopAt = SystemClock.elapsedRealtime()
            AdbDisplayHolder.stop()
            var final: AdbDisplayState? = AdbDisplayHolder.readState()
            while (SystemClock.elapsedRealtime() - stopAt < 20_000) {
                final = AdbDisplayHolder.readState()
                if (final?.isHolding != true) break
                Thread.sleep(300)
            }
            report.appendLine("stop waitedMs=${SystemClock.elapsedRealtime() - stopAt} ledgerAfter=$final")
            report.appendLine("hostLog=" + AdbDisplayHolder.tailLog(20).replace("\n", " | "))
        }
        return report.toString()
    }

    /** 持有者那块"自己兜底的面"一共收到过多少帧。只用来判别换面到底有没有把合成器的输出带走。 */
    private fun readSinkFrames(): Int? =
        Regex("\"sink_frames\":(\\d+)")
            .find(
                AdbAccess.execute(
                    "cat ${AdbDisplayHost.DIRECTORY}/${AdbDisplayHost.STATUS_FILE}",
                    5_000,
                    16_384,
                ).stdout,
            )
            ?.groupValues?.get(1)?.toIntOrNull()

    /**
     * Eta 自己建虚拟屏这条链的验收：读主屏尺寸 → 起持有者 → 等回执 → 续保活 →（可选）关屏，
     * 全程只走 Eta 自己的 adb 会话，PC 一个字符都不碰建屏。
     *
     * 为什么要单独跑这一版：探测期那几块屏（eta-vdH、eta-vdT）都是人在 PC 上敲 vd8.sh 起的，
     * 只证明"这条路走得通"，证明不了产品代码里的引号拼接、认领判断、超时与终态回读对得上。
     *
     * am start --display 66 -n io.github.mangi.eta.dev/io.github.mangi.eta.debug.GuiSelfCheckActivity \
     *   --ez adbdisplay true --ei holdsec 180 --ez stophost true
     */
    private fun adbDisplayProbe(): String {
        val report = StringBuilder()
        liveReport = report
        val access = AdbAccess.state.value
        val who = AdbAccess.execute("id -u", 5_000, 128)
        report.appendLine(
            "adb enabled=${AdbAccess.isEnabled} connected=${AdbAccess.isConnected} " +
                "principal=${access.principal} endpoint=${access.endpoint} detail=${access.detail.take(90)}",
        )
        // 建屏用的是哪条身份，得在结论里自证：connected 只是上一次连接的快照，命令实测才算。
        report.appendLine("id -u outcome=${if (who.ok) "completed" else "failed"} stdout=${who.stdout.trim()} err=${who.errorCode}")
        val size = AndroidDisplaySizeParser.parse(AdbAccess.execute("wm size", 5_000, 512).stdout)
        val density = Regex("""(?m)^\s*(?:Override|Physical) density:\s*(\d+)\s*$""")
            .find(AdbAccess.execute("wm density", 5_000, 512).stdout)
            ?.groupValues?.get(1)?.toIntOrNull()
        if (size == null || density == null) {
            report.appendLine("ABORT 主屏尺寸或密度读不到 size=$size density=$density")
            return report.toString()
        }
        report.appendLine("main=${size.first}x${size.second}@$density")
        report.appendLine("before=${AdbDisplayHolder.readState()}")

        val holdSeconds = intent?.getIntExtra(EXTRA_HOLD_SECONDS, 180) ?: 180
        val startedAt = SystemClock.elapsedRealtime()
        val outcome = AdbDisplayHolder.start(applicationContext, size.first, size.second, density, holdSeconds)
        report.appendLine(
            "start ok=${outcome.ok} launched=${outcome.launched} " +
                "elapsedMs=${SystemClock.elapsedRealtime() - startedAt} " +
                "code=${outcome.errorCode} error=${outcome.error.take(300)}",
        )
        report.appendLine("state=${outcome.state ?: AdbDisplayHolder.readState()}")

        // 续保活要真的落到设备侧的 deadline 上，否则「闲置自动关」这条链是空的。
        // 断言只能比"重置后的窗口对不对"：`hold N` 的语义是把窗口重置成 now+N（闲置计时就是这个意思），
        // 拿它跟旧 deadline 比大小会误判——上一轮测试留了个 505s 的窗口，420s 的续期本该缩短它。
        // 也必须等过持有者的 2s 轮询再回读：命令文件是"下一 tick 才消费"的，写完就读等于没读。
        val renewSeconds = holdSeconds + 120
        val before = AdbDisplayHolder.readState()
        val extended = AdbDisplayHolder.extend(renewSeconds)
        Thread.sleep(HOST_TICK_WAIT_MS)
        val after = AdbDisplayHolder.readState()
        val remainingMs = (after?.deadlineEpochMs ?: 0L) - System.currentTimeMillis()
        report.appendLine(
            "extend ok=$extended renew=$renewSeconds " +
                "deadlineBefore=${before?.deadlineEpochMs} deadlineAfter=${after?.deadlineEpochMs} " +
                "remainingMs=$remainingMs " +
                "reset_ok=${after != null && kotlin.math.abs(remainingMs - renewSeconds * 1000L) < 5_000} " +
                "commandConsumed=" +
                AdbAccess.execute(
                    "ls ${AdbDisplayHost.DIRECTORY}/${AdbDisplayHost.COMMAND_FILE} 2>/dev/null",
                    5_000,
                    128,
                ).stdout.isBlank(),
        )
        report.appendLine(
            "displays=" +
                AdbAccess.execute("dumpsys SurfaceFlinger --display-id", 8_000, 4_096).stdout.trim().replace("\n", " | "),
        )
        if (intent?.getBooleanExtra(EXTRA_STOP_HOST, false) == true) {
            val stopAt = SystemClock.elapsedRealtime()
            report.appendLine("stop=${AdbDisplayHolder.stop()} elapsedMs=${SystemClock.elapsedRealtime() - stopAt}")
            report.appendLine("afterStop=${AdbDisplayHolder.readState()}")
        } else {
            report.appendLine("host 继续守着这块屏（到点自己 release）；要当场收屏就带 stophost=true 再跑一次")
        }
        report.appendLine("hostLog=" + AdbDisplayHolder.tailLog(20).replace("\n", " | "))
        return report.toString()
    }

    /**
     * 屏幕保活锁的验收：证明「系统到点自动熄屏」这件事在真机上压不压得住。
     *
     * 这一段不建虚拟屏、不取树、不注入动作，只拿生产那同一把 `AgentScreenAwakeLease`，按固定节拍
     * 记录 `isInteractive` 与 0 号屏状态。判据只认带时间戳的连续采样：
     * 负路径（`--ez leaseskip true`，不拿锁）必须在 timeout 之后出现 interactive=false，
     * 正路径（不 skip）在同一段时间里必须全程 interactive=true。两条一起才算数——只测正路径，
     * 分不清"锁压住了"和"系统压根没打算灭"。
     *
     * 脚本负责把 screen_off_timeout 调短再调回来；探针只读不写设置，也不点任何东西。
     */
    private fun screenLeaseProbe(seconds: Int, skip: Boolean): String {
        val report = StringBuilder()
        liveReport = report
        val app = applicationContext
        val power = app.getSystemService(PowerManager::class.java)
        val displays = app.getSystemService(DisplayManager::class.java)
        fun state(tag: String) {
            val display = displays?.getDisplay(Display.DEFAULT_DISPLAY)
            report.appendLine(
                "sample $tag t=${SystemClock.elapsedRealtime() / 1000}s " +
                    "interactive=${power?.isInteractive} display0=${display?.state}",
            )
        }
        report.appendLine(
            "leaseskip=$skip seconds=$seconds timeout=" + runCatching {
                Settings.System.getInt(app.contentResolver, Settings.System.SCREEN_OFF_TIMEOUT)
            }.getOrElse { "err=${it.javaClass.simpleName}" },
        )
        state("before")
        val lease = AgentScreenAwakeLease(app)
        val acquired = if (skip) false else lease.acquire()
        report.appendLine("acquire=$acquired")
        val startedAt = SystemClock.elapsedRealtime()
        while (SystemClock.elapsedRealtime() - startedAt < seconds * 1000L) {
            Thread.sleep(LEASE_SAMPLE_MS)
            state(if (skip) "no-lease" else "leased")
        }
        lease.release()
        report.appendLine("released")
        repeat(2) {
            Thread.sleep(LEASE_SAMPLE_MS)
            state("after-release")
        }
        return report.toString()
    }

    /**
     * 生命周期层的验收：设置改动 → 策略层读到 → 一次运行把屏建出来 → 真的用屏触发续期 →
     * 关屏清账，全程不注入任何输入。
     *
     * 上一版探针（`adbdisplay`）验的是**原语**：命令能不能落到设备侧。这一版验的是**接线**——
     * 设置流有没有进策略层、运行开始这个信号有没有真的换成一块屏、`find()` 有没有把续期发出去。
     * 这几处接错的坏法都是"用户在设置页点了开关但什么都没发生"，只有从 App 侧跑才看得见。
     *
     * 它会临时把「启用虚拟屏」打开并改闲置档位，跑完按原值还原（还原前后的值都打印出来）。
     * 带 `--ei vdidlemin 0` 会多测一条：运行结束时「用完即弃」有没有真的把屏收掉。
     *
     * am start --display 66 -n io.github.mangi.eta.dev/io.github.mangi.eta.debug.GuiSelfCheckActivity \
     *   --ez vdlifecycle true --ei vdidlemin 10 --ez stophost true
     */
    private fun virtualScreenLifecycleProbe(): String {
        val report = StringBuilder()
        liveReport = report
        val app = applicationContext
        val previous = runBlocking { VirtualScreenSettingsRepository.settings() }
        val idleMinutes = intent?.getIntExtra(EXTRA_VD_IDLE_MIN, 10) ?: 10
        val visibleName: (Display?) -> String = { display ->
            display?.let { AgentDisplayTarget.displayName(it) ?: "?" } ?: "无"
        }
        report.appendLine(
            "adb enabled=${AdbAccess.isEnabled} connected=${AdbAccess.isConnected} " +
                "principal=${AdbAccess.state.value.principal}",
        )
        report.appendLine("settingsBefore=$previous")
        report.appendLine("ledgerBefore=${AdbDisplayHolder.readState()}")
        val stray = AgentDisplayTarget.peek(app)
        report.appendLine(
            "visible eta-vd id=${stray?.displayId ?: -1} name=${visibleName(stray)} " +
                "（账本外的一块屏会让建屏被 DISPLAY_STRAY_SCREEN 拒绝，这是设计：不许出现第二块）",
        )

        runBlocking {
            VirtualScreenSettingsRepository.update { it.copy(enabled = true, idleTimeoutMinutes = idleMinutes) }
        }
        // 设置是经 Flow 进策略层的，先等它落到 coordinator 自己那份快照，否则测的是"还没生效"。
        val wiredAt = SystemClock.elapsedRealtime()
        while (SystemClock.elapsedRealtime() - wiredAt < 6_000) {
            val wired = VirtualScreenCoordinator.settingsState.value
            if (wired.enabled && wired.idleTimeoutMinutes == idleMinutes) break
            Thread.sleep(200)
        }
        report.appendLine(
            "settingsWired=${VirtualScreenCoordinator.settingsState.value} " +
                "waitedMs=${SystemClock.elapsedRealtime() - wiredAt}",
        )

        VirtualScreenCoordinator.onRunStarted()
        val ensureAt = SystemClock.elapsedRealtime()
        var state: AdbDisplayState? = null
        while (SystemClock.elapsedRealtime() - ensureAt < 30_000) {
            state = VirtualScreenCoordinator.displayState.value
            if (state?.isHolding == true || VirtualScreenCoordinator.noticeState.value.isNotBlank()) break
            Thread.sleep(400)
        }
        report.appendLine(
            "ensure waitedMs=${SystemClock.elapsedRealtime() - ensureAt} state=$state " +
                "notice=${VirtualScreenCoordinator.noticeState.value}",
        )
        if (state?.isHolding != true) {
            report.appendLine("ABORT 没建出屏，后面的认领/续期/关屏都不用测了")
            restoreSettings(report, previous)
            report.appendLine("hostLog=" + AdbDisplayHolder.tailLog(20).replace("\n", " | "))
            return report.toString()
        }

        // App 进程（不是 shell）看得见这块屏才算数：无障碍就是从这个名字为 Eta 的进程取树的。
        val seen = AgentDisplayTarget.find(app)
        report.appendLine(
            "appSees id=${seen?.displayId ?: -1} name=${visibleName(seen)} " +
                "size=${seen?.let { AgentDisplayTarget.size(it) }} trusted=${state.trusted} " +
                "flags=${state.flagsApplied} skipped=${state.flagsSkipped}",
        )

        // 续期判据不能被"窗口刚建满"这一步测到：满窗口本来就不该发命令。所以先把窗口压成 60 秒
        // 模拟"用得差不多了"（等一个 2s tick 让设备侧真的认账），再让 find() 走一次真实用屏。
        // 压完要等过热路径节流（15 秒），否则 onDisplayInUse 会被自己的时间戳挡掉，测出假阴性。
        val shrunk = AdbDisplayHolder.extend(60)
        Thread.sleep(HOST_TICK_WAIT_MS)
        val beforeRenew = AdbDisplayHolder.readState()
        // 上面那次 find() 已经把热路径节流刷满了，等它过去再继续，否则会测出"续期没生效"的假阴性。
        Thread.sleep(ACTIVITY_FLOOR_WAIT_MS)
        val renewAt = SystemClock.elapsedRealtime()
        AgentDisplayTarget.find(app)
        // 命令写完要等持有者下一轮轮询才消费；同时 renew 是发在后台协程里的，多给一点余量。
        Thread.sleep(HOST_TICK_WAIT_MS + 1_500)
        val afterRenew = AdbDisplayHolder.readState()
        val remainingMs = (afterRenew?.deadlineEpochMs ?: 0L) - System.currentTimeMillis()
        val wantedMs = VirtualScreenPolicy.effectiveHoldSeconds(
            VirtualScreenCoordinator.settingsState.value,
        ) * 1_000L
        report.appendLine(
            "renew shrinkOk=$shrunk shrinkDeadline=${beforeRenew?.deadlineEpochMs} " +
                "renewDeadline=${afterRenew?.deadlineEpochMs} remainingMs=$remainingMs " +
                "wantedMs=$wantedMs waitedMs=${SystemClock.elapsedRealtime() - renewAt} " +
                "renew_ok=" +
                (afterRenew != null && beforeRenew != null &&
                    afterRenew.deadlineEpochMs > beforeRenew.deadlineEpochMs &&
                    remainingMs in 1..wantedMs)
        )

        // 「用完即弃」（0 分钟）这一档承诺的是"运行一结束屏就没了"。窗口在运行中被推成了 90 秒
        // 下限，所以只能靠 onRunFinished 收屏；这条断言测的就是那个下限没有把用户的档位吃掉。
        val discardAfterRun = VirtualScreenPolicy.isDiscardAfterRun(VirtualScreenCoordinator.settingsState.value)
        var runFinished = false
        if (discardAfterRun) {
            val finishedAt = SystemClock.elapsedRealtime()
            VirtualScreenCoordinator.onRunFinished()
            runFinished = true
            var gone = false
            while (SystemClock.elapsedRealtime() - finishedAt < 20_000) {
                gone = AgentDisplayTarget.peek(app) == null && AdbDisplayHolder.readState()?.isAlive() != true
                if (gone) break
                Thread.sleep(300)
            }
            report.appendLine(
                "discardAfterRun=$gone waitedMs=${SystemClock.elapsedRealtime() - finishedAt} " +
                    "visibleAfter=${visibleName(AgentDisplayTarget.peek(app))} " +
                    "ledger=${AdbDisplayHolder.readState()}",
            )
        }

        if (intent?.getBooleanExtra(EXTRA_STOP_HOST, false) == true) {
            val closedAt = SystemClock.elapsedRealtime()
            val closed = runBlocking { VirtualScreenCoordinator.closeNow() }
            report.appendLine(
                "close=$closed waitedMs=${SystemClock.elapsedRealtime() - closedAt} " +
                    "notice=${VirtualScreenCoordinator.noticeState.value}",
            )
            report.appendLine("ledgerAfterClose=${AdbDisplayHolder.readState()} visibleAfter=${visibleName(AgentDisplayTarget.peek(app))}")
            report.appendLine(
                "surfaceFlinger=" +
                    AdbAccess.execute("dumpsys SurfaceFlinger --display-id", 8_000, 4_096)
                        .stdout.trim().replace("\n", " | "),
            )
        } else {
            report.appendLine(
                "没带 stophost：注意还原设置这一步本身就会收屏（开关关掉⇒必须关屏），" +
                    "只有原来「启用虚拟屏」就是开着的才会留给闲置窗口",
            )
        }
        if (!runFinished) VirtualScreenCoordinator.onRunFinished()
        restoreSettings(report, previous)
        report.appendLine("hostLog=" + AdbDisplayHolder.tailLog(20).replace("\n", " | "))
        return report.toString()
    }

    /**
     * 开机对齐（reconcile）的验收：冷启动之后，策略层的账本、设备侧实况、App 看得见的那块屏对不对得上。
     *
     * 屏已经跟主人绑死，所以"账本之外还有一块 eta-vd 屏"只剩两种来路：上一个版本留下的、PC 上手工
     * 起的探针。reconcile 对这两种的承诺是——开关开着就认领（界面上的屏号是真的），开关关着就收掉
     * （关了开关就真没有屏）。只有从**新进程**里测才作数，所以配套脚本先 force-stop 再起这块屏、
     * 再冷启动本探针；这里只带时间戳打印三份读数，自己既不建屏也不关屏。
     *
     * 认领（屏由脚本起好）：am start -n io.github.mangi.eta.dev/…GuiSelfCheckActivity --ez vdreconcile true
     * 关闭（同一条屏，开关改成关）：… --ez vdreconcile true --ez vdenabled false
     *
     * `vdenabled` 会**留在设置里**不还原：这条测的就是用户亲手关开关的效果，脚本要用它做后一半的
     * 起点；测完由脚本再写回 true。
     */
    private fun vdReconcileProbe(): String {
        val report = StringBuilder()
        liveReport = report
        val app = applicationContext
        val previous = runBlocking { VirtualScreenSettingsRepository.settings() }
        val wanted = intent?.takeIf { it.hasExtra(EXTRA_VD_ENABLED) }?.getBooleanExtra(EXTRA_VD_ENABLED, false)
        report.appendLine(
            "adb enabled=${AdbAccess.isEnabled} connected=${AdbAccess.isConnected} settings=$previous " +
                "switchTo=${wanted ?: "不改"}",
        )
        if (wanted != null) {
            runBlocking { VirtualScreenSettingsRepository.update { it.copy(enabled = wanted) } }
        }
        val sampledAt = SystemClock.elapsedRealtime()
        var tracked: AdbDisplayState? = null
        var ledger: AdbDisplayState? = null
        var visible: Display? = null
        var settled = false
        while (!settled && SystemClock.elapsedRealtime() - sampledAt < RECONCILE_BUDGET_MS) {
            tracked = VirtualScreenCoordinator.displayState.value
            ledger = AdbDisplayHolder.readState()
            visible = AgentDisplayTarget.peek(app)
            report.appendLine(
                "sample waitedMs=${SystemClock.elapsedRealtime() - sampledAt} " +
                    "coordinator=${tracked?.let { "${it.state}#${it.displayId}" } ?: "无"} " +
                    "ledger=${ledger?.let { "${it.state}#${it.displayId}" } ?: "无"} " +
                    "visible=${visible?.displayId ?: -1} " +
                    "notice=${VirtualScreenCoordinator.noticeState.value}",
            )
            // 认领要的是"策略层跟设备侧指着同一块屏"；关闭要的是"设备上真的没有屏了"。
            // 没屏可对时也算对齐完了：账本空 + 设备空是一致的空，这才是"关了开关就真没有屏"。
            val adopted = tracked?.isHolding == true && visible?.displayId == tracked.displayId
            val empty = visible == null && ledger?.isAlive() != true
            settled = if (wanted == false) empty else adopted || empty
            if (!settled) Thread.sleep(RECONCILE_SAMPLE_MS)
        }
        report.appendLine(
            "settled=${if (settled) "yes" else "no(等过 ${RECONCILE_BUDGET_MS}ms)"} " +
                "expect=${if (wanted == false) "关屏" else "认领"} " +
                "adopted=${tracked?.isHolding == true && visible?.displayId == tracked.displayId} " +
                "closed=${visible == null && ledger?.isAlive() != true} " +
                "settingsNow=${runBlocking { VirtualScreenSettingsRepository.settings() }}",
        )
        report.appendLine("hostLog=" + AdbDisplayHolder.tailLog(8).replace("\n", " | "))
        return report.toString()
    }

    /** 探针必须把改过的设置还回去：这台手机是他日常在用的，不是实验台。 */
    private fun restoreSettings(report: StringBuilder, previous: VirtualScreenSettings) {
        runBlocking { VirtualScreenSettingsRepository.update { previous } }
        var settled = VirtualScreenCoordinator.settingsState.value
        val until = SystemClock.elapsedRealtime() + 6_000
        while (settled != previous && SystemClock.elapsedRealtime() < until) {
            Thread.sleep(200)
            settled = VirtualScreenCoordinator.settingsState.value
        }
        report.appendLine("settingsRestored=$settled matches=${settled == previous}")
    }

    /**
     * adb 执行身份在**工具层**的验收：命令全部交给生产那个 `RootShellTerminalController`。
     *
     * 自己在探针里拼一条 `adb shell` 只能证明协议层通，证明不了 terminal 工具真的按
     * identity=adb 走，更证明不了那几条设计好的拒绝会拦下来。这一段不注入任何输入。
     */
    private fun adbTerminalProbe(): String {
        val report = StringBuilder()
        val state = AdbAccess.state.value
        report.appendLine(
            "adb enabled=${AdbAccess.isEnabled} connected=${AdbAccess.isConnected}" +
                " principal=${state.principal} endpoint=${state.endpoint} detail=${state.detail.take(90)}",
        )
        val app = applicationContext
        val controller = RootShellTerminalController(
            logger = AndroidAgentLogger,
            executionContext = TerminalExecutionContext(TerminalEnvironment.ALPINE, null),
            backgroundJobs = TerminalRuntime.backgroundJobs(app),
            detachedSupervisor = DetachedTaskSupervisor(
                AndroidAgentLogger,
                DetachedTaskSupervisor.defaultRecordsFile(app),
            ),
        )
        // 折叠空白：一份结果要靠 adb shell 一行行 grep，报告里夹原始换行会把后面几条顶掉。
        fun call(label: String, block: () -> String) {
            val began = System.currentTimeMillis()
            val outcome = runCatching(block).fold(
                onSuccess = { it.replace(Regex("\\s+"), " ") },
                onFailure = { "CRASH=${it.javaClass.simpleName} msg=${it.message?.replace(Regex("\\s+"), " ")}" },
            )
            // 端点跟着打印：一次自检里端口若换了，说明这条命令之前发生过重连（现场 mDNS 要 6 秒），
            // 文件工具那 20 秒预算就是被这种重连吃掉的——不记这一笔只能靠猜。
            report.appendLine(
                "$label ms=${System.currentTimeMillis() - began} endpoint=${AdbAccess.state.value.endpoint} $outcome",
            )
        }
        val name = "selfcheck-${System.nanoTime()}.txt"
        val path = "/data/local/tmp/eta-adb/$name"
        // 一次 exec 里同时问出 uid、工作目录属主、以及 shell 身份能不能真的写进去：
        // 默认工作区是 adb 自己 mkdir 出来的，属主必须是 shell，换 App 身份预先建目录反而会把权限搞错。
        call("exec") {
            controller.executeTool(
                "terminal",
                JSONObject()
                    .put("action", "exec")
                    .put("identity", "adb")
                    .put("timeout_ms", 25_000)
                    .put("command", "id -u; id -nU; pwd; ls -ld .; echo hi > $name; ls -l $name; rm -f $name"),
            )
        }
        // 退出码必须原样传回来：把失败洗成 ok=true，代理就永远以为命令成功了。
        call("exit3") {
            controller.executeTool(
                "terminal",
                JSONObject().put("action", "exec").put("identity", "adb").put("command", "echo boom; exit 3"),
            )
        }
        // 「结果超载不丢内容」只有真机能证：留档活在进程里，第二次调用换不回同一份就等于把输出丢了。
        // 长度交给命令自己造（seq 1 4000 ≈ 18893 字 > 一页 16000），不让模型手写正文——
        // 上一轮就是栽在这：叫它写 2400 个 EtaProbe 它只吐 376 个，截断那条分支压根没走到。
        var pagedId = ""
        call("page1") {
            val json = JSONObject(
                controller.executeTool(
                    "terminal",
                    JSONObject()
                        .put("action", "exec")
                        .put("identity", "adb")
                        .put("command", "seq 1 4000"),
                ),
            )
            pagedId = json.optString("output_id")
            val body = json.optString("stdout")
            // stdout_truncated 是"分页没读完 或 抓取被削掉"共用的旗子，别把它当抓取上限的信号读；
            // 只有 output_capped 才表示那一段真读不回来了。
            "ok=${json.optBoolean("ok")} id=$pagedId chars=${json.opt("stdout_chars")}" +
                " more=${json.opt("stdout_has_more")} next=${json.opt("next_stdout_offset")}" +
                " pageChars=${body.length} capFlag=${json.opt("output_capped")}" +
                " head=${body.take(9)} tail=${body.takeLast(9)}"
        }
        call("page2") {
            val json = JSONObject(
                controller.executeTool(
                    "terminal",
                    JSONObject()
                        .put("action", "read_output")
                        .put("output_id", pagedId)
                        .put("offset", 16_000),
                ),
            )
            val body = json.optString("stdout")
            "ok=${json.optBoolean("ok")} code=${json.optString("code")} id=${json.optString("output_id")}" +
                " off=${json.opt("stdout_offset")} more=${json.opt("stdout_has_more")}" +
                " next=${json.opt("next_stdout_offset")} midline=${json.opt("stdout_starts_midline")}" +
                " note=${json.optString("page_note").take(6)} pageChars=${body.length} head=${body.take(9)}"
        }
        // 抓取上限（256 KB）真被撞到的那一种：分页读不回来，必须单独立旗，
        // 否则代理会以为"接着续读就能拿全"，而那段其实已经在设备侧被丢掉了。
        call("page_cap") {
            val json = JSONObject(
                controller.executeTool(
                    "terminal",
                    JSONObject()
                        .put("action", "exec")
                        .put("identity", "adb")
                        .put("command", "seq 1 60000"),
                ),
            )
            "ok=${json.optBoolean("ok")} capFlag=${json.opt("output_capped")}" +
                " capStreams=${json.opt("output_capped_streams")} chars=${json.opt("stdout_chars")}" +
                " more=${json.opt("stdout_has_more")} id=${json.optString("output_id")} idLen=${json.optString("output_id").length}"
        }
        // 日志的续读只能真机量：一页装得下多少行取决于这台机器此刻的缓冲区，沙箱造不出"确实超过一页"。
        // 执行器按生产那条同样接线（adb 通道 + 512 KB），否则测的不是同一个东西。
        // 只打印计数与游标，一行正文都不落文件——日志里可能有他的数据。
        call("logcat_page") {
            val executor = BoundedRootCommandExecutor(
                AndroidAgentLogger,
                rootAvailable = { AdbAccess.isEnabled },
                channel = AdbPrivilegedCommandChannel,
            )
            try {
                val query = LogcatQuery { executor.execute(it, maxOutputBytes = 512 * 1024) }
                val first = query.execute(JSONObject().put("max_lines", 2).put("scan_lines", 2_000))
                val second = query.execute(
                    JSONObject()
                        .put("max_lines", 2)
                        .put("scan_lines", 2_000)
                        .put("offset_lines", first.optInt("next_offset_lines", 2)),
                )
                "ok=${first.optBoolean("ok")}/${second.optBoolean("ok")}" +
                    " matched=${first.opt("matched_lines")} scanned=${first.opt("scanned_lines")}" +
                    " p1count=${first.opt("count")} off1=${first.opt("offset_lines")}" +
                    " more1=${first.opt("has_more")} next1=${first.opt("next_offset_lines")}" +
                    " p2count=${second.opt("count")} off2=${second.opt("offset_lines")}" +
                    " more2=${second.opt("has_more")} next2=${second.opt("next_offset_lines")}" +
                    " line1Chars=${first.optJSONArray("lines")?.optString(0)?.length}" +
                    " line2Chars=${second.optJSONArray("lines")?.optString(0)?.length}"
            } finally {
                executor.close()
            }
        }
        call("open") {
            controller.executeTool("terminal", JSONObject().put("action", "open").put("identity", "adb"))
        }
        call("linuxenv") {
            controller.executeTool(
                "terminal",
                JSONObject()
                    .put("action", "exec").put("identity", "adb").put("environment", "linux").put("command", "id"),
            )
        }
        call("job") {
            controller.executeTool(
                "terminal_job",
                JSONObject().put("action", "start").put("identity", "adb").put("command", "sleep 1"),
            )
        }
        call("daemon") {
            controller.executeTool(
                "terminal_daemon",
                JSONObject().put("action", "start").put("identity", "adb").put("command", "sleep 1"),
            )
        }
        // 文件工具与 terminal 共用同一套身份判定，但 adb 走的是另一条后端，单独走一遍写/读/列。
        // 两条裸 stdin：write_file / statPage 都卡满 20 秒预算，而不带 stdin 的命令都在 300ms 内返回，
        // 所以要先把"是 stdin 这条路有问题"还是"是文件工具自己的编排有问题"分开。
        val stdinPath = "/data/local/tmp/eta-adb/stdin-$name"
        call("stdin_cat") {
            val began = System.currentTimeMillis()
            val result = AdbAccess.execute(
                "cat > $stdinPath",
                timeoutMillis = 8_000,
                maxOutputBytes = 4_096,
                input = "piped-by-adb\n".toByteArray(),
            )
            "ms=${System.currentTimeMillis() - began} ok=${result.ok} exit=${result.exitCode}" +
                " code=${result.errorCode} timedOut=${result.timedOut} out=${result.stdout.take(40)}"
        }
        call("stdin_shs") {
            val result = AdbAccess.execute(
                "sh -s",
                timeoutMillis = 8_000,
                maxOutputBytes = 4_096,
                input = "echo from-stdin; id -u\n".toByteArray(),
            )
            "ok=${result.ok} exit=${result.exitCode} code=${result.errorCode}" +
                " timedOut=${result.timedOut} out=${result.stdout.take(60)}"
        }
        call("stdin_file_write") {
            controller.fileTool(
                "write_file",
                JSONObject().put("identity", "adb").put("path", "$stdinPath.txt").put("content", "written-by-adb\n"),
            )
        }
        call("stdin_cleanup") {
            controller.executeTool(
                "terminal",
                JSONObject()
                    .put("action", "exec")
                    .put("identity", "adb")
                    .put("command", "ls -l $stdinPath* ; rm -f $stdinPath $stdinPath.txt"),
            )
        }
        call("file_write") {
            controller.fileTool(
                "write_file",
                JSONObject().put("identity", "adb").put("path", path).put("content", "written-by-adb\n"),
            )
        }
        call("file_read") {
            controller.fileTool("read_file", JSONObject().put("identity", "adb").put("path", path))
        }
        call("file_list") {
            controller.fileTool(
                "list_directory",
                JSONObject().put("identity", "adb").put("path", "/data/local/tmp/eta-adb"),
            )
        }
        call("cleanup") {
            controller.executeTool(
                "terminal",
                JSONObject().put("action", "exec").put("identity", "adb").put("command", "rm -f $path; ls $path"),
            )
        }
        return report.toString()
    }

    /**
     * 判别 adb shell v2 的 stdin 到底卡在哪一段。
     *
     * 上一轮实测：带 stdin 的命令 stdout 回来了、退出码在整整 20 秒里一次都没出现，
     * 而不带 stdin 的命令 120~360ms 就带着 exit_code 返回。所以必须把"子进程在读输入"
     * 和"我们发过 WRTE"这两件事分开——`echo hi` 根本不碰 stdin，若它也要等到超时，
     * 卡住的就是协议交换本身，不是 EOF 语义。
     */
    private fun adbStdinProbe(): String {
        val report = StringBuilder()
        val dir = "/data/local/tmp/eta-adb"
        val probeFile = "$dir/stdin-probe.txt"
        fun raw(label: String, command: String, input: ByteArray?, timeoutMs: Long = 6_000) {
            val began = System.currentTimeMillis()
            val result = runCatching { AdbAccess.execute(command, timeoutMs, 4_096, input) }.getOrNull()
            report.appendLine(
                "raw $label ms=${System.currentTimeMillis() - began} ok=${result?.ok}" +
                    " exit=${result?.exitCode} code=${result?.errorCode} timedOut=${result?.timedOut}" +
                    " out=${result?.stdout?.replace(Regex("\\s+"), " ")?.take(40)}" +
                    " err=${result?.stderr?.replace(Regex("\\s+"), " ")?.take(40)}",
            )
        }
        raw("no_input", "echo hi", null)
        raw("input_but_child_ignores", "echo hi", "x\n".toByteArray())
        raw("input_exit_7", "exit 7", "z\n".toByteArray())
        raw("input_head1", "head -1", "a\nb\n".toByteArray())
        raw("input_cat", "cat > $probeFile", "y\n".toByteArray())
        // 这条把范围切死：cat 后面接一句 echo。收到 AFTER_EOF 就说明那个长度为 0 的 stdin 包
        // 真的让子进程读到了 EOF（那么丢的只是退出码）；什么都收不到就是 EOF 根本没送到，
        // 子进程还挂在读输入上——文件里那个 "y" 只证明数据到了，不证明流关了。
        raw("cat_then_echo", "cat > $probeFile; echo AFTER_EOF", "y\n".toByteArray())
        // 上一步真的写进去了没有：这条不带 stdin，若它 300ms 返回 "y"，
        // 就说明命令本身跑完了，只是退出码没能穿过 stdin 那条流回来。
        raw("no_input_readback", "cat $probeFile", null)
        val removed = runCatching { AdbAccess.execute("rm -f $probeFile", 6_000, 256) }.getOrNull()
        report.appendLine("raw cleanup ok=${removed?.ok} exit=${removed?.exitCode} code=${removed?.errorCode}")
        return report.toString()
    }

    /**
     * 问这台 adbd：stdin 的 EOF 到底怎么写才算数。
     *
     * 判别链：`cat > f; echo AFTER_EOF` 一个字节都不回，说明子进程还挂在读 stdin 上
     * （文件里那个 "y" 只证明数据到了，不证明流关了）；而 `head -1` 这种自己会退出的命令
     * 40ms 就带着退出码回来了。所以 EOF 这个长度为 0 的 0 号包在当前写法下没生效。
     * 这里直接用 `openService` + `sendPacket` 摆几种发法，让真机来定哪一种算 EOF。
     */
    private fun adbStdinWireProbe(): String {
        val report = StringBuilder()
        val stamp = System.nanoTime()
        val files = LinkedHashMap<String, String>()
        fun attempt(
            label: String,
            target: String? = null,
            windowMs: Long = 3_000,
            send: (AdbStream) -> Unit,
        ) {
            val file = "/data/local/tmp/eta-adb/wire-$stamp-$label.txt"
            files[label] = file
            val service = target ?: (AdbProtocol.SHELL_V2_RAW_PREFIX + "cat > $file; echo AFTER_EOF")
            val session = AdbAccess.acquireSession()
            if (session == null) {
                report.appendLine("wire $label outcome=no_session")
                return
            }
            val stream = runCatching { session.openService(service) }.getOrElse {
                report.appendLine("wire $label outcome=open_failed msg=${it.message?.take(70)}")
                return
            }
            val text = StringBuilder()
            var exit = -1
            var unknown = -1
            val began = System.currentTimeMillis()
            runCatching {
                send(stream)
                val deadline = System.currentTimeMillis() + windowMs
                while (System.currentTimeMillis() < deadline) {
                    val frame = stream.poll((deadline - System.currentTimeMillis()).coerceAtLeast(1))
                    if (frame == null) {
                        if (stream.ended) break
                        continue
                    }
                    when (frame) {
                        is AdbStream.Frame.Stdout -> text.append(String(frame.bytes))
                        is AdbStream.Frame.Stderr -> text.append("[E]").append(String(frame.bytes))
                        is AdbStream.Frame.Exit -> exit = frame.code
                        is AdbStream.Frame.Unknown -> if (unknown < 0) unknown = frame.id
                    }
                    if (exit >= 0) break
                }
            }.onFailure { text.append("[X]").append(it.javaClass.simpleName).append(' ').append(it.message?.take(50)) }
            runCatching { stream.close() }
            // eof= 这一列才是答案：cat 走完才会打印 AFTER_EOF，退出码是否回来单独看 exit=。
            report.appendLine(
                "wire $label ms=${System.currentTimeMillis() - began} exit=$exit unknown=$unknown" +
                    " eof=${text.contains("AFTER_EOF")} out=${text.replace(Regex("\\s+"), " ").take(40)}",
            )
        }
        // 对照：同一条 openService 路，命令不读 stdin。这条必须回 WIRE_OK + exit=0，
        // 否则其余各条的"什么都没回"说明的是这条路不通，而不是 EOF 语义不通。
        attempt("control_echo", AdbProtocol.SHELL_V2_RAW_PREFIX + "echo WIRE_OK") {}
        val data = "y\n".toByteArray()
        // 参考客户端（PC 上的 adb，同一台 adbd 能把 EOF 送到）在 stdin 读完时往流上写的是
        // `04 00000000`，也就是 id=4、长度 0；我们发的是 id=0、长度 0。把 id 摆开逐条试，
        // 让真机说清 EOF 认的是哪个字段——ms=15000 的那条还顺带量出 adbd 对这个形状回不回 A_OKAY。
        attempt("data_then_id0_len0") { stream ->
            stream.sendPacket(AdbStream.SHELL_V2_STDIN, data)
            stream.sendPacket(0, ByteArray(0))
        }
        attempt("data_then_id4_len0") { stream ->
            stream.sendPacket(AdbStream.SHELL_V2_STDIN, data)
            stream.sendPacket(4, ByteArray(0))
        }
        attempt("data_then_id1_len0") { stream ->
            stream.sendPacket(AdbStream.SHELL_V2_STDIN, data)
            stream.sendPacket(1, ByteArray(0))
        }
        attempt("data_then_id9_len0") { stream ->
            stream.sendPacket(AdbStream.SHELL_V2_STDIN, data)
            stream.sendPacket(9, ByteArray(0))
        }
        // 数据也用 id=4 发：若 adbd 只看长度不看 id，这条的内容会进文件、EOF 也会到。
        attempt("data_as_id4_then_id4_len0") { stream ->
            stream.sendPacket(4, data)
            stream.sendPacket(4, ByteArray(0))
        }
        attempt("id4_len0_only") { stream -> stream.sendPacket(4, ByteArray(0)) }
        // 每条的文件字节数：2 = adbd 剥掉了 shell v2 包头（stdin 走协议），7 = 它把包头皮一起写给了子进程。
        val sizes = StringBuilder()
        for ((label, path) in files) {
            sizes.append("echo ").append(label).append("=\$(wc -c < $path 2>/dev/null); ")
        }
        val listing = runCatching { AdbAccess.execute(sizes.toString(), 15_000, 4_096) }.getOrNull()
        report.appendLine(
            "wire sizes ok=${listing?.ok} out=${listing?.stdout?.replace(Regex("\\s+"), " ")?.take(400)}",
        )
        val removed = runCatching {
            AdbAccess.execute("rm -f " + files.values.joinToString(" "), 8_000, 256)
        }.getOrNull()
        report.appendLine("wire cleanup ok=${removed?.ok} exit=${removed?.exitCode} code=${removed?.errorCode}")
        return report.toString()
    }

    /**
     * 问这台 adbd：`localabstract:` 这条双向裸字节通道到底成不成立。
     *
     * 这是「用连接态代替账本心跳」的前提，而前提由这几个数决定，缺一个都不能动持有者：
     * 1. **没人监听时多快给准话**。要的是明确的拒绝；如果它要等 10 秒超时，判活就把故障拖成了停顿。
     * 2. **对端死亡后 `ended` 多快为真**，而且要分两种死法量：只关那条 socket（进程还活着，
     *    量的是纯 adbd 的反应）和整个进程没了（崩掉 SIGKILL ／ 正常 System.exit 各一遍）。
     *    几百毫秒才有意义——和心跳同一个量级就等于没有。
     * 3. **一条流的死会不会连累同连接的兄弟流、会不会带崩整条 adb 连接**。terminal 和文件工具
     *    都指望着这条连接；如果看一个屏的死活要把它们一起搭进去，那比账本心跳更糟。
     *
     * 分帧也在同一次里验：发出去的字节必须逐位回来。多出 5 个字节（shell v2 的 id+长度包头）
     * 就说明发送侧的分帧判据把这条服务当成了 shell，那样对端永远等不到它认识的握手。
     *
     * 前置：设备侧先起好监听（测试用的本地监听端 EchoProbe），探针只连它。
     * am start -n io.github.mangi.eta.dev/io.github.mangi.eta.debug.GuiSelfCheckActivity \
     *   --ez localsock true --es lsname eta-ls-2 --es lskill kill
     */
    private fun localSocketProbe(socketName: String, killMode: String): String {
        val report = StringBuilder()
        liveReport = report
        val session = AdbAccess.acquireSession()
        if (session == null) {
            report.appendLine("localsock outcome=no_session")
            return report.toString()
        }
        fun roundTrip(stream: AdbStream, payload: ByteArray, budgetMs: Long): Pair<ByteArray, Long> {
            val began = System.currentTimeMillis()
            stream.write(payload)
            val got = java.io.ByteArrayOutputStream()
            val deadline = began + budgetMs
            while (got.size() < payload.size && System.currentTimeMillis() < deadline) {
                val frame = stream.poll((deadline - System.currentTimeMillis()).coerceAtLeast(1))
                if (frame is AdbStream.Frame.Stdout) got.write(frame.bytes, 0, frame.bytes.size)
                else if (frame == null && stream.ended) break
            }
            return got.toByteArray() to System.currentTimeMillis() - began
        }

        // 负路径先行：这个名字一定没人监听。它必须失败，而且要快地、说得清为什么地失败。
        val absent = "eta-absent-$socketName"
        val absentBegan = System.currentTimeMillis()
        runCatching { session.openLocalSocket(absent) }
            .onSuccess {
                report.appendLine("absent outcome=opened(BUG) ms=${System.currentTimeMillis() - absentBegan}")
                runCatching { it.close() }
            }
            .onFailure {
                report.appendLine(
                    "absent outcome=refused ms=${System.currentTimeMillis() - absentBegan} " +
                        "type=${it.javaClass.simpleName} code=${(it as? AdbException)?.code} " +
                        "msg=${it.message?.take(70)}",
                )
            }

        val began = System.currentTimeMillis()
        val first = runCatching { session.openLocalSocket(socketName) }.getOrElse {
            report.appendLine(
                "localsock outcome=open_failed ms=${System.currentTimeMillis() - began} " +
                    "type=${it.javaClass.simpleName} msg=${it.message?.take(80)}",
            )
            return report.toString()
        }
        report.appendLine("open ms=${System.currentTimeMillis() - began} remoteId=${first.remoteId}")

        // 什么都没发的情况下先听 300ms：上一轮这里量到「发 7 字节、对端读到 31 字节」，
        // 多出来的 24 字节是 `17 03 03 00 13` 开头的 TLS 记录形状。这一列分清两种可能——
        // 开流那一刻就有人往这条 socket 上推东西，还是我们自己的写把它带上了。
        val unsolicited = java.io.ByteArrayOutputStream()
        val silence = System.currentTimeMillis()
        while (System.currentTimeMillis() - silence < 300) {
            val frame = first.poll(50)
            if (frame is AdbStream.Frame.Stdout) unsolicited.write(frame.bytes, 0, frame.bytes.size)
        }
        report.appendLine("unsolicited bytes=${unsolicited.size()} head=${headOf(unsolicited.toByteArray())}")

        for ((label, payload) in listOf(
            "ascii" to "PING-1\n".toByteArray(),
            // 0x00 与 >0x7F 都要有：只要有任何一层按文本处理，这段就不可能原样回来。
            "binary" to ByteArray(1024) { (it % 256).toByte() },
            // 远大于协商前的保守值 4096：这条量的是分片续写 + 每片等 A_OKAY 的总代价。
            "large" to ByteArray(70_000) { (it % 251).toByte() },
        )) {
            val (got, ms) = runCatching { roundTrip(first, payload, 8_000) }
                .getOrDefault(ByteArray(0) to -1L)
            report.appendLine(
                "rtt $label sent=${payload.size} got=${got.size} same=${got.contentEquals(payload)} " +
                    "ms=$ms head=${headOf(got)}",
            )
        }

        // 复用同一条 adb 连接开第二条流，并且两条都要真能同时收发动数据：
        // 持有者要的是「控制流＋数据流」并存，只开得上不算数。
        val second = runCatching { session.openLocalSocket(socketName) }.getOrNull()
        report.appendLine("mux2 opened=${second != null} ids=${first.localId}/${second?.localId}")
        if (second != null) {
            // 交替各打一发：串行的设备侧服务（单线程 accept）会把这条测成假阴性，
            // 上一轮 same=false 就是这么来的，所以这里两条都得在对方还开着的时候回得来。
            val a = runCatching { roundTrip(second, "SECOND\n".toByteArray(), 4_000) }.getOrDefault(ByteArray(0) to -1L)
            val b = runCatching { roundTrip(first, "STILL-1\n".toByteArray(), 4_000) }.getOrDefault(ByteArray(0) to -1L)
            val c = runCatching { roundTrip(second, "SECOND-2\n".toByteArray(), 4_000) }.getOrDefault(ByteArray(0) to -1L)
            report.appendLine(
                "mux2 both=" +
                    "${a.first.contentEquals("SECOND\n".toByteArray())}/${b.first.contentEquals("STILL-1\n".toByteArray())}" +
                    "/${c.first.contentEquals("SECOND-2\n".toByteArray())} ms=${a.second}/${b.second}/${c.second}",
            )
            // 只关这一条连接、进程继续听：量的是纯 adbd 对 socket 死亡的反应，不含进程回收。
            val socketCloseMs = awaitEnded(second, "CLOSE\n".toByteArray(), 5_000)
            report.appendLine("peerSocketClose ended_ms=$socketCloseMs secondEnded=${second.ended}")
            // 兄弟那条不能被连累：判活要用它，就必须确认一条流的死不会带走另一条。
            val survived = runCatching { roundTrip(first, "STILL-2\n".toByteArray(), 4_000) }
                .getOrDefault(ByteArray(0) to -1L)
            report.appendLine(
                "siblingSurvives ok=${survived.first.contentEquals("STILL-2\n".toByteArray())} ms=${survived.second}",
            )
            runCatching { second.close() }
        }

        // 进程死亡：killMode 选崩掉（KILL=SIGKILL 自己）还是正常退出（BYE=System.exit）。
        // 两个数都得有——真实持有者两种死法都会发生，而账本心跳对这两种一视同仁地看不出来。
        val deathMs = awaitEnded(first, if (killMode == "exit") "BYE\n".toByteArray() else "KILL\n".toByteArray(), 5_000)
        report.appendLine("peerProcessExit mode=$killMode ended_ms=$deathMs ended=${first.ended}")
        runCatching { first.close() }

        // 死了以后再开同一个名字：这条路本身也是判活手段之一，量的是"去敲一次门"的代价。
        val reopenBegan = System.currentTimeMillis()
        val reopen = runCatching { session.openLocalSocket(socketName) }
        report.appendLine(
            "reopenAfterDeath opened=${reopen.isSuccess} ms=${System.currentTimeMillis() - reopenBegan} " +
                "code=${(reopen.exceptionOrNull() as? AdbException)?.code}",
        )
        runCatching { reopen.getOrNull()?.close() }

        // 这条 adb 连接的其余用途还得活着：terminal 与文件工具都指望着它没被一条流的死亡带走。
        val survivor = runCatching { AdbAccess.execute("echo AFTER_LISTENER_GONE", 8_000, 256) }.getOrNull()
        report.appendLine(
            "sessionAfterPeerExit ok=${survivor?.ok} exit=${survivor?.exitCode} " +
                "code=${survivor?.errorCode} out=${survivor?.stdout?.trim()?.take(40)}",
        )
        return report.toString()
    }

    /** 前 10 字节的有符号十进制：够看出形状（文本？TLS 记录头？adb 帧头？），又不会把报告刷满。 */
    private fun headOf(bytes: ByteArray): String =
        bytes.take(10).joinToString(",") { it.toString() }.let { if (bytes.size > 10) "$it,…" else it }

    /** 往流上发一个让对端收尾的负载，然后量 `ended` 多快翻真；返回 -1 表示预算内没看见它死。 */
    private fun awaitEnded(stream: AdbStream, payload: ByteArray, budgetMs: Long): Long {
        val began = System.currentTimeMillis()
        runCatching { stream.write(payload) }.onFailure { return -1L }
        while (System.currentTimeMillis() - began < budgetMs) {
            stream.poll(20)
            if (stream.ended) return System.currentTimeMillis() - began
        }
        return -1L
    }

    /**
     * `ADB_REQUIRED` 的负路径：关掉执行身份后 terminal 必须明确拒绝，而不是悄悄退回 App 身份。
     *
     * 这条会动设置开关，所以单独跑，跑完立刻开回来并重连；结束行会把最终状态写进报告。
     */
    private fun adbDisabledProbe(): String {
        val report = StringBuilder()
        val before = AdbAccess.state.value
        report.appendLine("adboff before enabled=${AdbAccess.isEnabled} principal=${before.principal}")
        AdbAccess.setEnabled(this, false)
        val controller = RootShellTerminalController(
            logger = AndroidAgentLogger,
            executionContext = TerminalExecutionContext(TerminalEnvironment.ALPINE, null),
        )
        val refused = runCatching {
            controller.executeTool(
                "terminal",
                JSONObject().put("action", "exec").put("identity", "adb").put("command", "id -u"),
            )
        }.fold(onSuccess = { it.replace(Regex("\\s+"), " ") }, onFailure = { "CRASH=${it.javaClass.simpleName}" })
        report.appendLine("adboff refused=$refused")
        AdbAccess.setEnabled(this, true)
        // 重连靠现场 mDNS 发现端口（它自己给的上界是 6 秒），所以这里留到 20 秒。
        var round = 0
        while (!AdbAccess.isConnected && round < 100) {
            Thread.sleep(AWAIT_INTERVAL_MS)
            round++
        }
        val after = AdbAccess.state.value
        report.appendLine(
            "adboff restored enabled=${AdbAccess.isEnabled} connected=${AdbAccess.isConnected}" +
                " principal=${after.principal} rounds=$round detail=${after.detail.take(90)}",
        )
        return report.toString()
    }

    private fun runCheck(
        display: Int,
        needle: String?,
        click: Boolean,
        setText: String?,
        targetPackage: String?,
        useProductionPath: Boolean,
        takeSeat: Boolean,
        prodTap: Pair<Int, Int>?,
    ): String {
        val service = awaitService()
            ?: return "outcome=no_service AgentAccessibilityService 未连接（去设置里打开无障碍后重试）"

        val report = StringBuilder()
        val allWindows = service.windows.orEmpty()
        val byDisplay = allWindows.groupBy { it.displayId }
        report.appendLine("windows=${allWindows.size} displays=${byDisplay.keys.sorted()}")
        byDisplay.toSortedMap().forEach { (displayId, list) ->
            report.appendLine("display=$displayId count=${list.size}")
            list.forEach { window ->
                val root = window.root
                val bounds = root?.let { r -> Rect().also { r.getBoundsInScreen(it) } }
                report.appendLine(
                    "  win type=${window.typeName()} active=${window.isActive} focused=${window.isFocused}" +
                        " pkg=${root?.packageName} children=${root?.childCount ?: -1} bounds=$bounds"
                )
            }
        }
        if (display < 0) return report.toString()

        report.append(apiProbe(service))
        // 生产路径自己走的树：captureNodeSnapshot 现在会按 AgentDisplayTarget 的策略挑 eta-vd 屏。
        // 这一行才是 P1.5 的验收——探针自己的反射只能证明「框架能做到」，不能证明 Eta 在用。
        val production = service.captureNodeSnapshot(MAX_PRODUCTION_NODES)
        report.appendLine(
            "production_tree id=${production?.id} display=${production?.displayId}" +
                " pkg=${production?.packageName} window=${production?.windowId}" +
                " nodes=${production?.nodes?.size ?: -1} truncated=${production?.truncated}"
        )
        production?.nodes?.take(6)?.forEach { node ->
            report.appendLine(
                "  node#${node.index} pkg=${node.packageName} text=${node.text.take(24)}" +
                    " clickable=${node.clickable} bounds=${node.bounds}"
            )
        }
        setText?.let { wanted ->
            report.append(setTextProbe(service, display, targetPackage, wanted, production, useProductionPath))
        }
        // 生产 tap() 的完整链路，含「点中可编辑节点才去抢输入法座位」这道闸。
        // 探针自己的 performAction 绕过了它，所以那一发证明不了这道闸到底拦不拦得住。
        prodTap?.let { (tapX, tapY) ->
            // 先把「这一发到底算不算点在输入框上」写进报告：坐标偏了的话，
            // 生产闸根本不会触发，看到「没反应」也别当成闸失效。
            val editables = production?.nodes.orEmpty().filter { it.editable }
            editables.take(6).forEach { node ->
                report.appendLine(
                    "  edit#${node.index} pkg=${node.packageName} bounds=${node.bounds}" +
                        " focused=${node.focused} pwd=${node.password}"
                )
            }
            val hitsHere = editables.any { it.bounds.contains(tapX, tapY) }
            val imeBefore = service.windows.orEmpty()
                .count { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
            val seatBefore = AgentImeGuard.currentIme(this)
            report.appendLine(
                "prodtap pre at=($tapX,$tapY) editables=${editables.size}" +
                    " hits_here=$hitsHere ime_windows=$imeBefore seat=$seatBefore"
            )
            // 坐标给 -1 就只列不点：先确认输入框真实位置，再决定往哪一下按闸。
            val began = System.currentTimeMillis()
            val tapped = if (tapX < 0 || tapY < 0) {
                Result.success("dry-run")
            } else {
                runCatching {
                    ShellDeviceController(AndroidAgentLogger, context = this).tap(tapX, tapY)
                }
            }
            report.appendLine(
                "prodtap at=($tapX,$tapY) ms=${System.currentTimeMillis() - began}" +
                    " err=${tapped.exceptionOrNull()?.javaClass?.simpleName}" +
                    " result=${tapped.getOrNull()?.replace(Regex("\\s+"), " ")}"
            )
            Thread.sleep(1_500)
            report.appendLine(
                "prodtap witness ime_windows=$imeBefore->" +
                    "${service.windows.orEmpty().count { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }}" +
                    " seat=$seatBefore->${AgentImeGuard.currentIme(this)}"
            )
        }
        val shotBegan = System.currentTimeMillis()
        val shot = runCatching { service.captureScreenshotExcludingOverlays() }
        report.appendLine(
            "production_shot ms=${System.currentTimeMillis() - shotBegan}" +
                " err=${shot.exceptionOrNull()?.javaClass?.simpleName}" +
                " bitmap=${shot.getOrNull()?.bitmap?.width ?: -1}x${shot.getOrNull()?.bitmap?.height ?: -1}" +
                " complete=${shot.getOrNull()?.complete} windows=" +
                "${shot.getOrNull()?.capturedWindows ?: -1}/${shot.getOrNull()?.expectedWindows ?: -1}" +
                " missing=${shot.getOrNull()?.missingWindowIds} codes=${shot.getOrNull()?.failureCodes}"
        )
        // identity=adb 的最小闭环：以 adb 身份自报 uid、自己写再读回一个文件。
        // 不注入任何输入，所以这一步不会碰到主屏。
        val uid = runCatching { AdbAccess.execute("id -u", timeoutMillis = 6_000) }
        val marker = "adb_rw_${System.nanoTime()}"
        val path = "/data/local/tmp/eta-selfcheck.txt"
        val rw = runCatching {
            AdbAccess.execute("echo $marker > $path && cat $path && rm -f $path", timeoutMillis = 6_000)
        }
        report.appendLine(
            "adb_identity uid=${uid.getOrNull()?.stdout?.trim() ?: "err"} ok=${uid.getOrNull()?.ok}" +
                " code=${uid.getOrNull()?.errorCode}" +
                " rw_ok=${rw.getOrNull()?.ok} rw=${rw.getOrNull()?.stdout?.trim()}" +
                " rw_err=${rw.getOrNull()?.stderr?.take(60) ?: "err"}"
        )
        // 输入法隔离闭环：让守护自己走一遍「顶上隐形键盘」，只看本地读到的当前输入法变没变。
        // 这一步只动 default_input_method，不注入任何输入，所以不会碰主屏。
        // seat=false 时整段跳过——那是"代理不叫键盘"这条路线的前提：全程不换座位。
        val guardBefore = AgentImeGuard.currentIme(this)
        val seat = if (takeSeat) {
            AgentImeGuard.ensureSelected(this, AndroidAgentLogger).toString()
        } else {
            "skipped"
        }
        report.appendLine(
            "ime_guard ours=${AgentImeGuard.imeId(this)} before=$guardBefore" +
                " after=${AgentImeGuard.currentIme(this)} seat=$seat" +
                " editor_on_agent=${AgentImeGuard.isAgentDisplayEditor(this, packageName)}",
        )
        val (route, roots) = displayRoots(service, allWindows, display)
        report.appendLine(
            "target display=$display needle=$needle roots=${roots.size}" +
                " via=$route pkgs=${roots.map { it.packageName }.distinct()}"
        )
        // 隐藏 API getRootInActiveWindowInDisplay 在 d61 实测返回的是 0 号屏的活动树，
        // 所以它只能当对照样本留着，提醒后来人别拿它按屏取树。
        val hidden = runCatching {
            AccessibilityService::class.java
                .getMethod("getRootInActiveWindowInDisplay", Int::class.javaPrimitiveType)
                .invoke(service, display) as? AccessibilityNodeInfo
        }.getOrNull()
        report.appendLine(
            "hidden_rooter display=$display pkg=${hidden?.packageName} window=${hidden?.windowId}" +
                " matches_target=${hidden != null && roots.any { it.windowId == hidden.windowId }}"
        )
        val visited = intArrayOf(0)
        val hits = if (needle == null) emptyList() else roots.flatMap { collect(it, needle, 0, visited) }
        val clickables = roots.flatMap { collectClickable(it, 0, visited) }
        report.appendLine("needle hits=${hits.size} visited=${visited[0]} clickable_nodes=${clickables.size}")
        val probes = if (hits.isNotEmpty()) hits else clickables
        probes.take(8).forEach { report.appendLine("  ${describe(it)}") }
        if (!click) return report.toString()

        // 命中的节点本身往往不可点：Compose 把 clickable 标在父容器上，所以要往上找祖先。
        val victim = probes.asSequence()
            .mapNotNull { node ->
                generateSequence(node) { it.parent }
                    .take(MAX_ANCESTOR_HOPS)
                    .firstOrNull { it.isClickable }
            }
            .firstOrNull()
        if (victim == null) {
            report.appendLine("action=click outcome=no_clickable_node probes=${probes.size}")
            return report.toString()
        }
        report.appendLine("victim: ${describe(victim)}")
        val began = System.currentTimeMillis()
        val delivered = victim.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        report.appendLine(
            "action=click outcome=${if (delivered) "delivered" else "rejected"}" +
                " ms=${System.currentTimeMillis() - began} text=${victim.text} desc=${victim.contentDescription}"
        )
        Thread.sleep(SETTLE_MS)
        val (afterRoute, after) = displayRoots(service, service.windows.orEmpty(), display)
        report.appendLine(
            "after click: roots=${after.size} via=$afterRoute" +
                " pkg=${after.firstOrNull()?.packageName} children=${after.firstOrNull()?.childCount ?: -1}"
        )
        return report.toString()
    }

    /**
     * 「代理填字到底需不需要输入法」——这一条决定要不要留整套座位仲裁。
     * 全程不点输入框、不换座位：直接对目标屏上的可编辑节点做一次 ACTION_SET_TEXT。
     * 成立的话，虚拟屏上的输入动作跟输入法彻底无关，主屏键盘既不会被弹出来，也不会被我们抢走。
     *
     * 靶子取自 displayRoots（那块屏上所有窗口），而不是生产快照的活动窗口：
     * 这个探针 Activity 自己就叠在目标屏上，用活动窗口取树只会取到探针自己的空树。
     */
    private fun setTextProbe(
        service: AgentAccessibilityService,
        display: Int,
        targetPackage: String?,
        wanted: String,
        production: AgentAccessibilityService.NodeSnapshot?,
        useProductionPath: Boolean,
    ): String {
        val sb = StringBuilder()
        val seatBefore = AgentImeGuard.currentIme(this)
        val imeWindowCount = { service.windows.orEmpty().count { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD } }
        val imeBefore = imeWindowCount()
        val (route, roots) = displayRoots(service, service.windows.orEmpty(), display)
        val visited = intArrayOf(0)
        val editables = roots.flatMap { collectEditable(it, 0, visited) }
            .filter { targetPackage == null || it.packageName?.toString() == targetPackage }
        sb.appendLine(
            "settext wanted=\"$wanted\" via=$route roots=${roots.size}" +
                " editable_nodes=${editables.size} visited=${visited[0]}" +
                " ime_windows_before=$imeBefore seat_before=$seatBefore" +
                " production_pkg=${production?.packageName} production_display=${production?.displayId}",
        )
        editables.take(6).forEach { node ->
            val bounds = Rect().also { node.getBoundsInScreen(it) }
            sb.appendLine(
                "  edit class=${node.className} text=${node.text} hint=${node.hintText} " +
                    "focused=${node.isFocused} pwd=${node.isPassword} bounds=$bounds pkg=${node.packageName}",
            )
        }
        val victim = editables.firstOrNull { !it.isPassword } ?: editables.firstOrNull()
        if (victim == null && !useProductionPath) {
            sb.appendLine("settext outcome=NO_EDITABLE_NODE")
            return sb.toString()
        }
        if (victim == null) {
            // 走到这里说明探针自己的扫描没找到靶子，但生产路径要自己取树，让它跑完再判。
            sb.appendLine("settext note=no_editable_node_in_probe_scan")
        }
        val began = System.currentTimeMillis()
        val args = android.os.Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, wanted)
        }
        // production=true 走的是发货代码里那条兜底（input_text 找不到聚焦节点时调它），
        // 探针自己 performAction 只能证明"框架允许"，证明不了 Eta 在用。
        val delivered = if (useProductionPath) {
            val outcome = runCatching { service.inputTextUniqueEditable(wanted) }
            "production ok=${outcome.getOrNull()?.ok} code=${outcome.getOrNull()?.code}" +
                " method=${outcome.getOrNull()?.method} msg=${outcome.getOrNull()?.message}"
        } else {
            runCatching {
                victim?.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            }.getOrElse { throwable -> "throw ${throwable.javaClass.simpleName}" }
        }
        val ms = System.currentTimeMillis() - began
        // 回读要重新取树：SET_TEXT 之后旧节点对象可能是缓存的快照，拿它读等于读自己写的值。
        // 更要紧的是量出「无障碍树什么时候才反映这次写入」——Compose 可能延迟很久，
        // 那个数决定了生产路径该不该等、等多久才敢报成功。
        val pollBegan = System.currentTimeMillis()
        var settledMs = -1L
        var afterTexts: List<String> = emptyList()
        var round = 0
        // 用 while 不用 repeat：repeat 里的 return@repeat 只是"本次迭代结束"，
        // 拿它当 break 会把每次轮询的耗时都记成最后一次，量出来的数全是假的。
        while (round < READBACK_ROUNDS) {
            round++
            val visitedAfter = intArrayOf(0)
            val (_, rootsAfter) = displayRoots(service, service.windows.orEmpty(), display)
            afterTexts = rootsAfter.flatMap { collectEditable(it, 0, visitedAfter) }
                .map { it.text?.toString().orEmpty() }
            if (afterTexts.any { it == wanted }) {
                settledMs = System.currentTimeMillis() - pollBegan
                break
            }
            Thread.sleep(READBACK_INTERVAL_MS)
        }
        sb.appendLine("settext delivered=$delivered write_ms=$ms")
        sb.appendLine(
            "settext readback=${afterTexts.map { it.take(40) }} equal=${afterTexts.any { it == wanted }}" +
                " write_ms=$ms tree_settled_ms=$settledMs" +
                " focused_after=${editables.firstOrNull()?.isFocused} ime_windows_after=${imeWindowCount()}" +
                " seat_after=${AgentImeGuard.currentIme(this)}" +
                " seat_untouched=${seatBefore == AgentImeGuard.currentIme(this)}",
        )
        return sb.toString()
    }

    /** 一棵树里所有可编辑节点，顺序即屏幕遍历顺序；深度和节点数都要有上界，别把探针占死。 */
    private fun collectEditable(
        node: AccessibilityNodeInfo?,
        depth: Int,
        visited: IntArray,
    ): List<AccessibilityNodeInfo> {
        if (node == null || depth > MAX_DEPTH || ++visited[0] > MAX_NODES) return emptyList()
        val out = mutableListOf<AccessibilityNodeInfo>()
        if (node.isEditable && node.isVisibleToUser && node.isEnabled) out += node
        var child = 0
        while (child < node.childCount && out.size < MAX_CLICKABLE_REPORTED) {
            out += collectEditable(node.getChild(child), depth + 1, visited)
            child++
        }
        return out
    }

    /**
     * 取指定屏的节点树。getWindows() 在这台 ROM 上只给 0 号屏，所以先问公开的
     * getWindowsOnAllDisplays()（按屏分桶），它缺席才退回老的按 displayId 过滤，
     * 最后才是隐藏方法——隐藏方法不可信，见 hidden_rooter 那行。
     */
    private fun displayRoots(
        service: AccessibilityService,
        windows: List<AccessibilityWindowInfo>,
        display: Int,
    ): Pair<String, List<AccessibilityNodeInfo>> {
        val scoped = (windowsOnDisplay(service, display) ?: windows.filter { it.displayId == display })
            .mapNotNull { it.root }
        if (scoped.isNotEmpty()) return "windowsOnAllDisplays(displayId=$display)" to scoped

        val found = LinkedHashMap<Any?, AccessibilityNodeInfo>()
        val trace = StringBuilder()
        for (name in PER_DISPLAY_ROOTERS) {
            val method = AccessibilityService::class.java.methods.firstOrNull {
                it.name == name && it.parameterCount == 1
            }
            if (method == null) {
                trace.append("$name=absent ")
                continue
            }
            val outcome = runCatching { method.invoke(service, display) as? AccessibilityNodeInfo }
            val node = outcome.getOrNull()
            trace.append(
                if (node == null) {
                    "$name=none(${outcome.exceptionOrNull()?.javaClass?.simpleName ?: "null"}) "
                } else {
                    "$name=pkg=${node.packageName} children=${node.childCount} windowId=${node.windowId} "
                }
            )
            node?.let { found[it.windowId] = it }
        }
        if (found.isNotEmpty()) return trace.toString().trim() to found.values.toList()

        // 最后兜底：按窗口 id 问「当前活动窗口」的树，它不保证落在指定屏，所以路由里标清楚。
        val active = runCatching { service.rootInActiveWindow }.getOrNull()
        if (active != null) {
            trace.append("rootInActiveWindow=pkg=${active.packageName} children=${active.childCount} ")
            return "${trace.toString().trim()} [未证实属于 display=$display]" to listOf(active)
        }
        return trace.toString().trim() to emptyList()
    }

    /** 公开 API 的返回是 SparseArray(List(WindowInfo))，key 才是 displayId。取不到返回 null，让调用方降级。 */
    @Suppress("UNCHECKED_CAST")
    private fun windowsOnDisplay(
        service: AccessibilityService,
        display: Int,
    ): List<AccessibilityWindowInfo>? = runCatching<List<AccessibilityWindowInfo>?> {
        val raw = AccessibilityService::class.java.getMethod("getWindowsOnAllDisplays")
            .invoke(service) as? SparseArray<Any?> ?: return@runCatching null
        (0 until raw.size())
            .filter { raw.keyAt(it) == display }
            .flatMap { (raw.valueAt(it) as? List<AccessibilityWindowInfo>).orEmpty() }
    }.getOrNull()

    /**
     * 框架里到底有没有「跨屏取窗口」的口子，只能在设备上反射确认：
     * 本机 SDK 的 android.jar 用 javap 读不出类，而 vivo  framework 又可能和 AOSP 不一致。
     */
    private fun apiProbe(service: AgentAccessibilityService): String {
        val sb = StringBuilder()
        // 键盘弹到主屏是因为 IME 窗口的落位：先量清这台 ROM 到底让不让副屏承载 IME。
        sb.appendLine("ime_flags=" + runCatching {
            val found = DisplayManager::class.java.fields
                .filter { it.name.contains("IME", ignoreCase = true) }
                .joinToString("; ") { "${it.name}=0x${Integer.toHexString(it.getInt(null))}" }
            found.ifBlank { "这台 ROM 的 DisplayManager 里没有 IME 相关 flag" }
        }.getOrElse { "error:${it.javaClass.simpleName}" })
        runCatching {
            val manager = getSystemService(DisplayManager::class.java)
            val infoClass = Class.forName("android.view.DisplayInfo")
            val getter = Display::class.java.getMethod("getDisplayInfo", infoClass)
            val readers = listOf("canHostIme", "canHostTasks", "isTrusted").mapNotNull { name ->
                runCatching { infoClass.getMethod(name) to name }.getOrNull()
            }
            manager.displays.forEach { item ->
                val info = runCatching { infoClass.getConstructor().newInstance() }.getOrNull() ?: return@forEach
                runCatching { getter.invoke(item, info) }
                val values = readers.joinToString(" ") { (method, name) ->
                    "$name=${runCatching { method.invoke(info) }.getOrElse { "?" }}"
                }
                sb.appendLine("display_capability id=${item.displayId} $values")
            }
        }.onFailure { sb.appendLine("display_capability=error:${it.javaClass.simpleName}:${it.message}") }
        // 「后台屏」这个前提能不能成立，先看 Eta 自己看不看得见那块屏：
        // 屏是 uid 2000 建的，普通 App 的 DisplayManager 视野未必包含它。
        sb.appendLine(
            "display_manager=" + runCatching {
                val manager = getSystemService(DisplayManager::class.java)
                manager.displays.joinToString("; ") { display ->
                    val name = runCatching {
                        Display::class.java.getMethod("getName").invoke(display) as? String
                    }.getOrNull()
                    "id=${display.displayId} state=${display.state} name=$name size=${display.width}x${display.height}"
                }
            }.getOrElse { "error:${it.javaClass.simpleName}" }
        )
        val declared = AccessibilityService::class.java.declaredMethods
            .filter { it.name.contains("Window", true) || it.name.contains("Display", true) }
            .map { "${it.name}/${it.parameterCount}" }
            .sorted()
        sb.appendLine("a11y_methods=$declared")
        val cross = AccessibilityService::class.java.methods.firstOrNull {
            it.name == "getWindowsOnAllDisplays" && it.parameterCount == 0
        }
        if (cross == null) {
            sb.appendLine("cross_display_api=absent")
            return sb.toString()
        }
        sb.appendLine(
            "cross_display_api=present -> " + runCatching {
                val raw = cross.invoke(service)
                if (raw is SparseArray<*>) {
                    val perDisplay = (0 until raw.size()).associate { index ->
                        val value = raw.valueAt(index)
                        val windows = (value as? List<*>)?.filterIsInstance<AccessibilityWindowInfo>()
                        raw.keyAt(index) to (windows?.size ?: "?${value?.javaClass?.simpleName}")
                    }
                    "SparseArray(size=${raw.size()}) perDisplay=$perDisplay"
                } else {
                    "raw=${raw?.javaClass?.name ?: "null"}"
                }
            }.getOrElse { "error:${it.javaClass.simpleName}:${it.message}" }
        )
        // 无参那个取的是「当前活动窗口」，这台机器上它给的是虚拟屏里的 Eta，不是主屏应用。
        sb.appendLine(
            "no_arg_root=" + runCatching {
                val root = service.rootInActiveWindow
                if (root == null) "null" else {
                    // getDisplayId() 在 android.jar 里不可见，只能反射问框架。
                    val displayId = runCatching {
                        AccessibilityNodeInfo::class.java.getMethod("getDisplayId").invoke(root)
                    }.getOrNull()
                    "pkg=${root.packageName} displayId=$displayId children=${root.childCount} windowId=${root.windowId}"
                }
            }.getOrElse { "error:${it.javaClass.simpleName}" }
        )
        return sb.toString()
    }

    /** 进程可能是被这次启动才拉起来的，无障碍那一刻还没绑上，给它一点时间。 */
    private fun awaitService(): AgentAccessibilityService? {
        repeat(AWAIT_ROUNDS) { round ->
            AgentAccessibilityService.current()?.let { return it }
            if (round < AWAIT_ROUNDS - 1) Thread.sleep(AWAIT_INTERVAL_MS)
        }
        return null
    }

    private fun collect(
        node: AccessibilityNodeInfo?,
        needle: String,
        depth: Int,
        visited: IntArray,
    ): List<AccessibilityNodeInfo> {
        if (node == null || depth > MAX_DEPTH || ++visited[0] > MAX_NODES) return emptyList()
        val matches = node.text?.toString().orEmpty().contains(needle) ||
            node.contentDescription?.toString().orEmpty().contains(needle)
        val children = (0 until node.childCount).flatMap { collect(node.getChild(it), needle, depth + 1, visited) }
        return if (matches) listOf(node) + children else children
    }

    private fun describe(node: AccessibilityNodeInfo): String {
        val bounds = Rect().also { node.getBoundsInScreen(it) }
        return "clickable=${node.isClickable} class=${node.className} text=${node.text}" +
            " desc=${node.contentDescription} bounds=$bounds pkg=${node.packageName} windowId=${node.windowId}"
    }

    /** 整棵树里有哪些能点的节点——没有 needle 时也用它来挑靶子。 */
    private fun collectClickable(
        node: AccessibilityNodeInfo?,
        depth: Int,
        visited: IntArray,
    ): List<AccessibilityNodeInfo> {
        if (node == null || depth > MAX_DEPTH || ++visited[0] > MAX_NODES) return emptyList()
        val out = mutableListOf<AccessibilityNodeInfo>()
        if (node.isClickable) out += node
        var child = 0
        while (child < node.childCount && out.size < MAX_CLICKABLE_REPORTED) {
            out += collectClickable(node.getChild(child), depth + 1, visited)
            child++
        }
        return out
    }

    private fun AccessibilityWindowInfo.typeName(): String = when (type) {
        AccessibilityWindowInfo.TYPE_APPLICATION -> "APPLICATION"
        AccessibilityWindowInfo.TYPE_INPUT_METHOD -> "IME"
        AccessibilityWindowInfo.TYPE_SYSTEM -> "SYSTEM"
        AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY -> "A11Y_OVERLAY"
        else -> "OTHER($type)"
    }

    private companion object {
        const val TAG = "EtaGuiSelfCheck"
        const val EXTRA_DISPLAY = "display"
        const val EXTRA_NEEDLE = "needle"
        const val EXTRA_CLICK = "click"
        const val EXTRA_SETTEXT = "settext"
        const val EXTRA_PKG = "pkg"
        const val EXTRA_PRODUCTION = "production"
        const val EXTRA_SEAT = "seat"
        const val EXTRA_PRODTAP = "prodtap"
        const val EXTRA_TAP_X = "tapx"
        const val EXTRA_TAP_Y = "tapy"
        const val EXTRA_ADBTERM = "adbterm"
        const val EXTRA_ADBOFF = "adboff"
        const val EXTRA_ADBSTDIN = "adbstdin"
        const val EXTRA_ADBWIRE = "adbwire"
        const val EXTRA_LOCALSOCK = "localsock"
        const val EXTRA_LOCALSOCK_NAME = "lsname"
        const val EXTRA_LOCALSOCK_KILL = "lskill"
        const val EXTRA_ADBDISPLAY = "adbdisplay"
        const val EXTRA_MIRROR_SURFACE = "mirrorsurface"
        const val EXTRA_VD_LIFECYCLE = "vdlifecycle"
        const val EXTRA_VD_IDLE_MIN = "vdidlemin"
        const val EXTRA_VD_RECONCILE = "vdreconcile"
        const val EXTRA_SCREEN_LEASE = "screenlease"
        const val EXTRA_LEASE_SKIP = "leaseskip"
        const val EXTRA_LEASE_SECONDS = "leasesec"
        const val EXTRA_VD_ENABLED = "vdenabled"
        const val EXTRA_HOLD_SECONDS = "holdsec"
        const val EXTRA_STOP_HOST = "stophost"
        const val EXTRA_VISIBLE = "visible"
        const val EXTRA_VISIBLE_MS = "visiblems"
        const val EXTRA_ANIMATE = "animate"
        const val EXTRA_SCROLL = "scroll"
        const val EXTRA_MIRROR_DRAG = "mirrordrag"
        const val EXTRA_DRAG_STEPS = "dragsteps"
        const val EXTRA_DRAG_ABORT = "dragabort"

        /** 拖动探针喂位置的节拍：16ms 一格，跟屏幕刷新一致；1.5 秒一次竖划。 */
        const val DRAG_PROBE_STEP_MS = 16L
        const val DRAG_PROBE_STEPS = 94

        /** 策略层热路径自检的最短间隔是 15 秒；探针等它过去才谈得上"这一次用屏有没有触发续期"。 */
        const val ACTIVITY_FLOOR_WAIT_MS = 15_500L

        /** 开机对齐要先重连 adb 再 `cat` 一次账本，给 12 秒够它跑完；对不上就带时间戳留着取证。 */
        const val RECONCILE_BUDGET_MS = 12_000L
        const val RECONCILE_SAMPLE_MS = 1_500L

        // 遍历跑在子线程，但一次自检不能把进程占住不放，仍然要有上界。
        const val MAX_DEPTH = 40
        const val MAX_NODES = 4000
        const val MAX_CLICKABLE_REPORTED = 12
        const val MAX_ANCESTOR_HOPS = 6
        const val MAX_PRODUCTION_NODES = 60
        const val SETTLE_MS = 600L
        /** 写入后等无障碍树反映出来的上限：20 × 150ms = 3s，够看清 Compose 到底拖多久。 */
        const val READBACK_ROUNDS = 20
        const val READBACK_INTERVAL_MS = 150L
        const val AWAIT_ROUNDS = 10
        const val AWAIT_INTERVAL_MS = 200L

        /** 持有者的命令文件按 2s 一轮消费，回读至少要越过一轮。 */
        const val HOST_TICK_WAIT_MS = 2_600L
        const val OUT_FILE = "gui-selfcheck.txt"

        /** 保活采样节拍：比系统 30s 的测试 timeout 细一档，灭没灭看得出来，又不会把报告刷爆。 */
        const val LEASE_SAMPLE_MS = 2_500L

        /** 框架里「按屏取一棵树」的入口，按可信度排序；都是反射调，缺席就跳过。 */
        val PER_DISPLAY_ROOTERS = listOf(
            "getRootInActiveWindowInDisplay",
            "getRootInActiveWindow",
        )
    }
}

/**
 * 探针的取帧端：把 SurfaceTexture 挂在一个真实的图形上下文上再取帧。
 *
 * 为什么非挂不可：不挂上下文时 `updateTexImage` 会失败，缓冲一个都还不回去，队列一满合成器就
 * 停止投递——上一轮探针因此只数到 1 帧，看上去像"画面不流动"。生产那条路是 `TextureView`
 * 在渲染线程里消费，等价于这里的挂载，所以这个探针量到的帧数才有可比性。
 */
private class GlFrameSink(width: Int, height: Int) {
    val frames = AtomicInteger(0)
    /** 相邻两帧之间最长的一次等待（ms）。只统计 [resetGaps] 之后的窗口。 */
    val maxGapMs = java.util.concurrent.atomic.AtomicLong(0)
    private val lastFrameAt = java.util.concurrent.atomic.AtomicLong(0)
    var error: String = ""
        private set
    var producer: Surface? = null
        private set

    fun resetGaps() {
        lastFrameAt.set(0)
        maxGapMs.set(0)
    }

    private val thread = HandlerThread("mirror-gl-sink").apply { start() }
    private val ready = CountDownLatch(1)
    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var surface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var texture: SurfaceTexture? = null

    init {
        Handler(thread.looper).post { setup(width, height) }
        ready.await(8, TimeUnit.SECONDS)
    }

    private fun setup(width: Int, height: Int) {
        try {
            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            val version = IntArray(2)
            check(EGL14.eglInitialize(display, version, 0, version, 1)) { "eglInitialize" }
            val configs = arrayOfNulls<EGLConfig>(1)
            val count = IntArray(1)
            check(
                EGL14.eglChooseConfig(
                    display,
                    intArrayOf(
                        EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                        EGL14.EGL_RED_SIZE, 8,
                        EGL14.EGL_GREEN_SIZE, 8,
                        EGL14.EGL_BLUE_SIZE, 8,
                        EGL14.EGL_ALPHA_SIZE, 8,
                        EGL14.EGL_NONE,
                    ),
                    0,
                    configs,
                    0,
                    1,
                    count,
                    0,
                ) && count[0] > 0,
            ) { "eglChooseConfig" }
            context = EGL14.eglCreateContext(
                display,
                configs[0],
                EGL14.EGL_NO_CONTEXT,
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE),
                0,
            )
            check(context != EGL14.EGL_NO_CONTEXT) { "eglCreateContext" }
            // 先无默认帧缓冲地挂上上下文，纹理名才生得出来；面要用这个纹理名才建得起来。
            check(
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, context),
            ) { "eglMakeCurrent(bootstrap)" }
            val names = IntArray(1)
            GLES20.glGenTextures(1, names, 0)
            val created = SurfaceTexture(names[0])
            created.setDefaultBufferSize(width, height)
            surface = EGL14.eglCreateWindowSurface(
                display,
                configs[0],
                created,
                intArrayOf(EGL14.EGL_NONE),
                0,
            )
            check(surface != EGL14.EGL_NO_SURFACE) { "eglCreateWindowSurface" }
            check(EGL14.eglMakeCurrent(display, surface, surface, context)) { "eglMakeCurrent" }
            created.setOnFrameAvailableListener(
                {
                    runCatching { created.updateTexImage() }
                    frames.incrementAndGet()
                    val now = SystemClock.elapsedRealtime()
                    val previous = lastFrameAt.getAndSet(now)
                    if (previous > 0) {
                        maxGapMs.accumulateAndGet(now - previous) { a, b -> if (a > b) a else b }
                    }
                },
                Handler(thread.looper),
            )
            texture = created
            producer = Surface(created)
        } catch (t: Throwable) {
            error = "${t::class.java.simpleName}: ${t.message}"
        } finally {
            ready.countDown()
        }
    }

    fun close() {
        Handler(thread.looper).post {
            runCatching { producer?.release() }
            runCatching { texture?.release() }
            if (display != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(
                    display,
                    EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_CONTEXT,
                )
                if (surface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, surface)
                if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
                EGL14.eglTerminate(display)
            }
            thread.quitSafely()
        }
    }
}

/**
 * 拖动探针的观测点：目标窗口收到的每一个触摸事件，以及那个窗口滚到了哪儿。
 *
 * 只用来判别「移动事件是不是散布在整个拖动过程里」——这是"跟手"在输入层的定义。
 * 全部在同一个进程里，所以直接静态传递；探针和那个窗口同时只存在一个，不会串。
 */
private object DragTrace {

    /** [actionMasked, eventTime, y] 三个一组的原始记录。 */
    private val events = java.util.concurrent.CopyOnWriteArrayList<LongArray>()

    @Volatile
    var scrollView: java.lang.ref.WeakReference<android.widget.ScrollView>? = null

    fun onTouch(event: android.view.MotionEvent) {
        events.add(longArrayOf(event.actionMasked.toLong(), event.eventTime, event.y.toLong()))
    }

    fun clear() {
        events.clear()
    }

    fun hasTarget(): Boolean = scrollView?.get() != null

    fun scrollY(): Int = scrollView?.get()?.scrollY ?: -1

    fun snapshot(): List<LongArray> = events.toList()
}