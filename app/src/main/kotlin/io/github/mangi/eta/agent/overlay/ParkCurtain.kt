package io.github.mangi.eta.agent.overlay

import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Point
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.WindowManager
import android.widget.ImageView
import io.github.mangi.eta.agent.accessibility.AgentAccessibilityService
import io.github.mangi.eta.core.AndroidAgentLogger
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 把屏里的 App 搬到主屏那一下的过渡幕布：盖上刚拍下的那一帧，搬运在底下发生，盖完一帧切开露出真画面。
 *
 * 为什么只能由 Eta 自己画这一块幕布：搬运是 `am display move-stack`，App 一落到主屏就是**可见并置顶**，
 * 中间没有任何一帧由系统负责过渡——实测就是"计算器啪地出现在用户眼前"。唯一能盖住它的窗口层级是
 * 浮层，而浮层里只有 [WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY] 不需要悬浮窗授权、
 * 又压得住应用窗口，所以这一块幕布与代理其余光效走的是同一个挂载口径。
 *
 * 三条不能省的规矩：
 * - **只盖 0 号屏**。降载中的 App 就落在 0 号屏，幕布盖到别处等于什么都没遮，还会把虚拟屏的画面糊在用户主屏上。
 * - **`FLAG_NOT_FOCUSABLE`**。幕布一旦可聚焦就会抢走刚搬过来的那个 App 的焦点，软键盘目标跟着跑，
 *   那是把"过渡"做成了"打断"。
 * - **到期必须自己消失**。这一层是整件事里最危险的失败形态：万一协程被取消、淡出没跑起来，
 *   用户主屏底下就扣着一张假画面，谁也搬不动它。所以每一次 attach 都配一条 [CURTAIN_MAX_MS] 的自动收尾，
 *   不指望调用方记得收。
 *
 * 盖与揭都必须**等真事情发生完**再让调用方往下走（[showCovering] / [revealAfter]）。
 * 2026-10-25 23:07 实测那一版是"发出去就睡 120 毫秒"：attach 是 post 到主线程的，那一觉跟它抢，
 * 于是搬运在幕布还没盖严时就发生了；同时代理的浮层要到 400 毫秒一次的心跳才跟到主屏——
 * 用户看到的是"假计算器闪一下 → 真计算器闪一下 → 光效和胶囊再冒出来"三跳。现在盖到不透明才搬，
 * 搬完先把浮层等过来再揭，只剩"假画面 → 真画面"一跳；这一跳不做淡化，两张不一样的画面不会叠在一起。
 *
 * 淡入期间这一层是**可点的**（故意不加 [WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE]）：幕布底下正在搬家，
 * 这时候让用户点进去只会点到还没落定的窗口。它最多存在一秒多，为这几秒的可点性冒"点了一下没反应"的风险是划算的。
 */
internal object ParkCurtain {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var curtain: Active? = null

    /**
     * 盖幕并等到它**真的盖住**（attach 完且淡入走到不透明）。返回是否盖住，超时与盖不上都返回 false。
     *
     * 返回 false 也要继续搬——attach 失败时立刻放行，因为根本没有可等的东西；他宁可再看一次突然出现，
     * 也不能因为拍不到/盖不住就搬不成。
     */
    fun showCovering(context: Context, bitmap: Bitmap, timeoutMs: Long): Boolean {
        val cover = Cover(CountDownLatch(1))
        mainHandler.post { showOnMain(context, bitmap, cover) }
        return try {
            cover.settled.await(timeoutMs, TimeUnit.MILLISECONDS) && cover.opaque
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    /**
     * 搬完了：再等 [delayMs] 让浮层跟到新屏，然后整块撤掉露出真画面。没有幕布时什么都不做。
     *
     * 揭幕必须是**一帧直接换过去**，不能淡出。幕布上那张是搬运前虚拟屏的一帧，底下要露出的是 App
     * 到主屏后重新拉起来的画面——两者内容本来就不一样（2026-10-26 12:17 实测：表达式从 12345×67
     * 变成 7+3，状态栏也回来了）。200ms 的交叉淡化就是把两张不同的画面叠着给人看，那正是他说的「闪屏」；
     * 一帧切开，看起来是「App 出来了」，不是「屏幕闪了一下」。
     */
    fun revealAfter(delayMs: Long) {
        mainHandler.post {
            val active = curtain ?: return@post
            active.reveal?.let { mainHandler.removeCallbacks(it) }
            val callback = Runnable { removeNow() }
            active.reveal = callback
            mainHandler.postDelayed(callback, delayMs)
        }
    }

    /** 立刻整块撤掉：搬没搬成都调用它，用户不该对着一张假画面等解释。 */
    fun hide() {
        mainHandler.post { removeNow() }
    }

    private fun showOnMain(context: Context, bitmap: Bitmap, cover: Cover) {
        removeNow()
        val service = AgentAccessibilityService.current()
        val overlayContext = service ?: context
        val overlayType = if (service != null) {
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        } else {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        }
        val windowManager = overlayContext.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            ?: run {
                cover.settled.countDown()
                return
            }
        val view = ImageView(overlayContext).apply {
            setImageBitmap(bitmap)
            scaleType = ImageView.ScaleType.FIT_XY
            alpha = 0f
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            // 位图是整屏的一帧，窗口却按系统栏收缩的话，顶部那一条（实测 107 像素）就是没盖住的：
            // 搬过来的 App 上边缘会先在状态栏下面露出来。和光带用同一口径——真实屏高 + 不避让任何 inset。
            realHeight(windowManager),
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
            setFitInsetsTypes(0)
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
        val deadline = Runnable { removeNow() }
        val attached = runCatching { windowManager.addView(view, params) }.isSuccess
        if (!attached) {
            // 盖不上也要继续搬：他宁可再看一次突然出现，也不能因为拍不到/盖不住就不给他这块屏。
            AndroidAgentLogger.warn("Park curtain attach failed type=" + Integer.toHexString(overlayType))
            cover.settled.countDown()
            return
        }
        val active = Active(windowManager, view, deadline)
        view.addOnLayoutChangeListener { _, left, top, right, bottom, _, _, _, _ ->
            // 幕布少盖住的区域就是搬运过程会漏出来的区域：尺寸和绝对位置一起记，才能分清
            // "窗口被系统栏内缩"和"位图本身小一圈"。
            val onScreen = IntArray(2).also { view.getLocationOnScreen(it) }
            AndroidAgentLogger.info(
                "Park curtain layout=${right - left}x${bottom - top} onScreen=${onScreen[0]},${onScreen[1]}",
            )
        }
        // 硬收尾：淡出的结束回调有可能永远不跑——视图先被系统摘掉、动画被取消、主线程那一帧没排上，
        // 都可能。那种时候这一层就是扣在用户主屏上的一张**可点的假画面**，谁也隔着它点不到东西，
        // 所以这一步不依赖任何动画回调：到点无条件从窗口里摘掉。
        active.hardStop = Runnable { if (curtain === active) remove(active) }
        curtain = active
        mainHandler.postDelayed(deadline, CURTAIN_MAX_MS)
        mainHandler.postDelayed(active.hardStop!!, CURTAIN_MAX_MS + CURTAIN_HARD_SLACK_MS)
        view.animate()
            .alpha(1f)
            .setDuration(CURTAIN_FADE_IN_MS)
            .withEndAction {
                if (curtain === active) {
                    cover.opaque = true
                    AndroidAgentLogger.info(
                        "Park curtain covered display=${view.display?.displayId} alpha=1",
                    )
                }
                cover.settled.countDown()
            }
            .start()
        AndroidAgentLogger.info("Park curtain shown display=${view.display?.displayId} bitmap=${bitmap.width}x${bitmap.height}")
    }

    private fun removeNow() {
        curtain?.let(::remove)
    }

    private fun remove(active: Active) {
        if (curtain === active) curtain = null
        mainHandler.removeCallbacks(active.deadline)
        active.hardStop?.let { mainHandler.removeCallbacks(it) }
        active.reveal?.let { mainHandler.removeCallbacks(it) }
        active.view.animate().cancel()
        runCatching { active.windowManager.removeView(active.view) }
            .onFailure { throwable ->
                AndroidAgentLogger.warn("Park curtain remove failed: type=${throwable.javaClass.simpleName}")
            }
    }

    @Suppress("DEPRECATION")
    private fun realHeight(windowManager: WindowManager): Int = runCatching {
        val point = Point()
        windowManager.defaultDisplay.getRealSize(point)
        point.y
    }.getOrDefault(WindowManager.LayoutParams.MATCH_PARENT)

    private class Active(        val windowManager: WindowManager,
        val view: ImageView,
        val deadline: Runnable,
        var hardStop: Runnable? = null,
        var reveal: Runnable? = null,
    )

    /** [showCovering] 调用方与主线程之间的那一次交接：盖住了才放行。 */
    private class Cover(val settled: CountDownLatch) {
        @Volatile
        var opaque: Boolean = false
    }

    private const val CURTAIN_FADE_IN_MS = 120L

    /** 自动收尾的天花板：搬运回执最长等 3 秒，留 1 秒余量。超过它就是代码写错了，先把幕布撤了再说。 */
    private const val CURTAIN_MAX_MS = 4_000L

    /** 硬收尾在淡出之后再宽限一帧的调度余量。 */
    private const val CURTAIN_HARD_SLACK_MS = 500L
}
