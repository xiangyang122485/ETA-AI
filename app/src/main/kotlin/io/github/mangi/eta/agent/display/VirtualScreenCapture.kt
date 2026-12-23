package io.github.mangi.eta.agent.display

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.SystemClock
import android.view.Display
import io.github.mangi.eta.agent.accessibility.AgentAccessibilityService
import io.github.mangi.eta.agent.accessibility.AgentDisplayTarget
import io.github.mangi.eta.agent.device.PrivilegedShell
import io.github.mangi.eta.core.AndroidAgentLogger
import java.util.concurrent.ConcurrentHashMap

/**
 * 用户看代理那块屏的取帧入口，两条路：
 *
 * 1. 无障碍按屏号截屏（[AgentAccessibilityService.captureDisplayFrame]）——不 fork、不占 adb，
 *    代理的连接一点不让；这是首选。
 * 2. 一次 `screencap -d <稳定 id> -p`——兜底，仍然留着：低版本、截图被拒的机型、无障碍 momentarily
 *    不在的时候，靠它这一页才不会整块黑掉。代价是一次 fork 加一条 adb 命令，和代理抢同一条连接。
 *
 * 抓屏那条的稳定 id 只能按屏名从 `dumpsys SurfaceFlinger --display-id` 里解析——`screencap -d` 要的是
 * SurfaceFlinger 的稳定 id，不是 DisplayManager 的小 id，猜一个就会拍到别人的屏上。这与代理
 * 回退截图（`ShellDeviceController.shellScreenshotCommand`）是同一口径，两处各写一份迟早会分叉，
 * 所以这里也照同样的规则来：解析不到就一帧都不给。
 *
 * 拿不到帧时返回的是原因，不是上一帧：界面宁可写"这一帧没拿到"，也不能拿旧画面或主屏画面充数。
 */
internal object VirtualScreenCapture {

    private const val SCREENCAP_TIMEOUT_MS = 4_000L
    private const val DUMPSYS_TIMEOUT_MS = 5_000L
    private const val MAX_PNG_BYTES = 12 * 1024 * 1024
    private const val MAX_DUMPSYS_BYTES = 64 * 1024
    private const val DECODE_SAMPLE_SIZE = 2

    /** 每十帧记一条节拍：这一页实际到多少帧、走的哪条取帧路。 */
    private const val RATE_SAMPLE_FRAMES = 10

    const val SOURCE_ACCESSIBILITY = "accessibility"
    const val SOURCE_SCREEN_CAP = "screencap"

    private val DISPLAY_ID_IN_LINE = Regex("""Display (\d+)""")

    /** 屏号 → SurfaceFlinger 稳定 id。重建出来的屏号一定变，所以按号缓存不会串到旧屏。 */
    private val stableIds = ConcurrentHashMap<VirtualDisplayIdentity, String>()

    /** 界面按这些标记选文案，不去猜截图为什么没给这一帧。 */
    const val ERROR_THROTTLED = "throttled"
    const val ERROR_NO_ACCESSIBILITY = "no_accessibility"

    /**
     * 这块屏上此刻没有它自己的 App——不是"没拍到"，是"没东西可拍"。
     *
     * 屏里没有 App 的时候，这块屏拿去合成的是**整块主屏**（见 [AgentDisplayTarget.hasApplicationWindow]），
     * 拍下来既不是这块屏，还白占一次全局截图门、把代理的观察挤掉。
     */
    const val ERROR_EMPTY = "empty"

    /**
     * 帧率账本的锁与窗口。
     *
     * 记的是"这十帧实际花了多久"，不是单帧耗时——单帧快不代表连拍不被限流，而限流比例正是
     * "这条路能不能撑得起镜像"的判据。屏号一换（重建出来的屏号一定变）就重开一本，免得旧屏的账混进来。
     */
    private val rateLock = Any()
    private var rateDisplayId = -1
    private var rateFrames = 0
    private var rateThrottled = 0
    private var rateElapsedMs = 0L
    private var rateStartedAt = 0L
    private var rateSource = ""

    /** 一帧的三种结果：有画面、没屏、有屏但这一帧拿不到（[error] 给人看）。[source] 是实际走的那条路。 */
    internal data class Frame(
        val displayId: Int,
        val bitmap: Bitmap?,
        val error: String,
        val source: String = "",
        /** 拍这一帧时屏里那个 App 的包名；读不到就是 null（不代表屏里没有 App）。 */
        val appPackage: String? = null,
        val identity: VirtualDisplayIdentity? = null,
    ) {
        val hasFrame: Boolean get() = bitmap != null
    }

    /**
     * 抓当前代理屏的一帧。必须在 IO 线程上调用：两条路都可能阻塞。
     *
     * [expectedDisplayId] 只认账本上这块屏：观看页的画面必须来自它声明的那块屏，设备上别的
     * eta-vd 屏（测试探针、残留）一块都不许混进来——按名字找"第一块"会把别人的画面给用户，
     * 而账本说"没有屏"时那种画面还会让整页看起来像在正常工作。
     *
     * 先用无障碍那条：一次按屏号截屏，不 fork、不占 adb，代理的连接一点不让。它给不出画面才退回
     * `screencap -d` 那条老路——兜底不能默认关，低版本与截图被拒的机型都靠它。
     *
     * 但**撞上限不许换路**：那一头返回的是"这一帧没有"，不是"这条路坏了"。这时候去发 adb 命令，
     * 就是我们自己的观看节奏抢代理的连接，正是这条改动要避免的事。
     *
     * 用 [AgentDisplayTarget.findById] 而不是 `peek`：用户盯着这块屏看就是"它正在被用"，
     * 让策略层顺手续期，免得看着看着屏被闲置收掉。
     *
     * [sampleSize] 两条路都用：抓屏那条是解码时缩样，无障碍那条是拿到整屏图之后缩——虚拟屏的尺寸
     * 照抄主屏（`wm size` 读来的），一帧就是十 MB 级，缩到半尺寸既省内存也让两条路的画面对齐。
     */
    fun capture(
        context: Context,
        expectedDisplayId: Int?,
        sampleSize: Int = DECODE_SAMPLE_SIZE,
        expectedIdentity: VirtualDisplayIdentity? = null,
    ): Frame {
        if (expectedDisplayId == null) {
            return Frame(Display.DEFAULT_DISPLAY, null, ERROR_NO_DISPLAY)
        }
        val identity = expectedIdentity ?: VirtualScreenCoordinator.identityFor(VirtualScreenCoordinator.displayState.value)
            ?: return Frame(expectedDisplayId, null, ERROR_NO_DISPLAY)
        val display = AgentDisplayTarget.findById(context, expectedDisplayId, identity)
            ?: return Frame(expectedDisplayId, null, ERROR_NO_DISPLAY, identity = identity)
        val startedAt = SystemClock.elapsedRealtime()
        val service = AgentAccessibilityService.current()
            ?: return Frame(
                display.displayId, null, ERROR_NO_ACCESSIBILITY, identity = identity,
            )
        // 空屏一帧都不拍：屏里没有 App 的时候，这块屏合成出来的是整块主屏（见 hasApplicationWindow）。
        // 这一步必须在截图之前——拍完再判断，那道全局截图门已经白占了。
        val appWindow = AgentDisplayTarget.applicationWindowOf(service, display.displayId)
            ?: return Frame(display.displayId, null, ERROR_EMPTY, identity = identity)
        // 包名是"回到应用主页"要用的那份记忆：窗口在、但 root 偶尔读不到时它是 null，
        // 那时画面照给，只是这一帧不更新记忆。
        val appPackage = AgentDisplayTarget.packageNameOf(appWindow)
        if (VirtualScreenCoordinator.identityFor(VirtualScreenCoordinator.displayState.value) != identity) {
            return Frame(display.displayId, null, ERROR_NO_DISPLAY, identity = identity)
        }
        val frame = runCatching { service.captureDisplayFrame(display.displayId) }.getOrNull()
        if (frame == null) {
            return screenCap(display, sampleSize, startedAt, "display_frame_call_failed", appPackage, identity)
        }
        val taken = frame.bitmap
        if (taken != null) {
            noteRate(display.displayId, SOURCE_ACCESSIBILITY, SystemClock.elapsedRealtime() - startedAt, false)
            return Frame(display.displayId, shrink(taken, sampleSize), "", SOURCE_ACCESSIBILITY, appPackage, identity)
        }
        if (frame.throttled) {
            noteRate(display.displayId, SOURCE_ACCESSIBILITY, SystemClock.elapsedRealtime() - startedAt, true)
            return Frame(display.displayId, null, ERROR_THROTTLED, SOURCE_ACCESSIBILITY, appPackage, identity)
        }
        return screenCap(display, sampleSize, startedAt, "display_frame_failed", appPackage, identity)
    }

    /** 这块屏上此刻有没有它自己的 App，以及那个 App 是谁。 */
    internal sealed interface ContentState {
        /**
         * 有应用窗口。[displayId] 是这一眼查的那块屏（记账要按它记），
         * [packageName] 读不到时是 null（窗口在就是窗口在，不能因此判成空屏）。
         */
        data class Present(
            val displayId: Int,
            val packageName: String?,
            val identity: VirtualDisplayIdentity? = null,
        ) : ContentState

        /** 确认没有应用窗口。 */
        data class Absent(val identity: VirtualDisplayIdentity? = null) : ContentState

        /** 这一眼判不出来（无障碍没连上）。 */
        data object Unknown : ContentState
    }

    /**
     * 这块屏上有没有它自己的 App、是哪个。[expectedDisplayId] 与 [capture] 同一口径：只问账本
     * 声明的那块屏。账本没屏（null）或那块屏已经不在了，这一眼判不出来就回 [ContentState.Unknown]，
     * 不拿别的 eta-vd 屏替它回答——那会把一块陌生的空屏说成"这块屏空了"，进而把面交回去。
     *
     * 用 [AgentDisplayTarget.peekById]（不看降载状态）而不是 `peek`：降载中的屏还在设备上，
     * 那时"有没有画面"该由窗口回答（App 已经搬到主屏去了，窗口自然不在这块屏上）。
     */
    fun contentState(
        context: Context,
        expectedDisplayId: Int?,
        expectedIdentity: VirtualDisplayIdentity? = null,
    ): ContentState {
        if (expectedDisplayId == null) return ContentState.Unknown
        val state = VirtualScreenCoordinator.displayState.value ?: return ContentState.Unknown
        if (!state.isHolding || !state.isAlive() || state.displayId != expectedDisplayId) {
            return ContentState.Unknown
        }
        val identity = VirtualScreenCoordinator.identityFor(state)
        if (expectedIdentity != null && identity != expectedIdentity) return ContentState.Unknown
        val display = AgentDisplayTarget.peekById(context, expectedDisplayId) ?: return ContentState.Unknown
        val service = AgentAccessibilityService.current() ?: return ContentState.Unknown
        val window = AgentDisplayTarget.applicationWindowOf(service, display.displayId)
        if (VirtualScreenCoordinator.identityFor(VirtualScreenCoordinator.displayState.value) != identity) {
            return ContentState.Unknown
        }
        val presentWindow = window ?: return ContentState.Absent(identity)
        return ContentState.Present(display.displayId, AgentDisplayTarget.packageNameOf(presentWindow), identity)
    }

    /**
     * 抓屏那条老路。[fallbackReason] 非空说明这一次是无障碍那头顶不住才来的，
     * 每一帧都记一条 debug：真机上一眼就能看出"是不是每次都退到了 adb"。
     */
    private fun screenCap(
        display: Display,
        sampleSize: Int,
        startedAt: Long,
        fallbackReason: String = "",
        appPackage: String? = null,
        identity: VirtualDisplayIdentity? = null,
    ): Frame {
        if (identity == null || VirtualScreenCoordinator.identityFor(VirtualScreenCoordinator.displayState.value) != identity) {
            return Frame(display.displayId, null, ERROR_NO_DISPLAY, identity = identity)
        }
        if (fallbackReason.isNotEmpty()) {
            AndroidAgentLogger.debug {
                "Virtual display capture fell back to screencap display=${display.displayId} " +
                    "reason=$fallbackReason"
            }
        }
        val stableId = stableId(display, identity)
            ?: return Frame(display.displayId, null, ERROR_NO_STABLE_ID, appPackage = appPackage, identity = identity)
        val result = PrivilegedShell.executeBytes(
            "screencap -d $stableId -p",
            SCREENCAP_TIMEOUT_MS,
            MAX_PNG_BYTES,
        )
        if (!result.ok || result.stdout.isEmpty()) {
            // 缓存按 DisplayManager 的屏号，而生成的新旧两块可能拿到同一个号：这时候这份稳定 id 指的
            // 是上一块已经不存在的屏。稳定 id 抓不到就把它踢掉，下一帧重新解析——
            // 让一个认错的号留在缓存里，画面会一直黑到底（或拍到别人的屏）。
            identity?.let { stableIds.remove(it) }
            return Frame(
                display.displayId,
                null,
                result.errorCode.ifBlank { "screencap rc=${result.exitCode} ${result.stderr.take(60)}" },
                appPackage = appPackage,
                identity = identity,
            )
        }
        val bitmap = decode(result.stdout, sampleSize)
            ?: return Frame(display.displayId, null, "PNG 解不出来", appPackage = appPackage, identity = identity)
        noteRate(display.displayId, SOURCE_SCREEN_CAP, SystemClock.elapsedRealtime() - startedAt, false)
        return Frame(display.displayId, bitmap, "", SOURCE_SCREEN_CAP, appPackage, identity)
    }

    /** 十帧一条，够判断节奏又不刷屏。 */
    private fun noteRate(
        displayId: Int,
        source: String,
        elapsedMs: Long,
        throttled: Boolean,
    ) {
        val summary: String?
        synchronized(rateLock) {
            if (displayId != rateDisplayId || source != rateSource || rateFrames == 0) {
                rateDisplayId = displayId
                rateStartedAt = SystemClock.elapsedRealtime()
                rateSource = source
                rateFrames = 0
                rateThrottled = 0
                rateElapsedMs = 0L
            }
            rateFrames += 1
            if (throttled) rateThrottled += 1 else rateElapsedMs += elapsedMs
            summary = if (rateFrames < RATE_SAMPLE_FRAMES) {
                null
            } else {
                val span = (SystemClock.elapsedRealtime() - rateStartedAt).coerceAtLeast(1L)
                val taken = rateFrames - rateThrottled
                // 只算真出来的帧：把被弹回的那几次也算进帧率，日志会报出 4，而这一页实际只有 2.1。
                // 报"平均一帧多少毫秒"而不是 fps：整数除法会把 1.9 印成 1，看着像坏了一个数量级（19:07 实测）。
                val line = "Virtual display frames=$rateFrames source=$source throttled=$rateThrottled " +
                    "taken=$taken capture_avg_ms=${if (taken > 0) rateElapsedMs / taken else 0} " +
                    "span_ms=$span frame_ms=${if (taken > 0) span / taken else 0} display=$displayId"
                rateFrames = 0
                rateThrottled = 0
                rateElapsedMs = 0L
                line
            }
        }
        summary?.let(AndroidAgentLogger::info)
    }

    /**
     * 解码时缩样：整屏 ARGB_8888 一帧就是 10 MB，一秒一帧的话 GC 压力全在这个页面上。
     * 看的是"代理在干什么"，不是像素级取证，540×1200 足够。
     */
    private fun decode(bytes: ByteArray, sampleSize: Int): Bitmap? = runCatching {
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply {
            inSampleSize = sampleSize
        })
    }.getOrNull()

    /**
     * 无障碍那一帧给的是整屏尺寸（虚拟屏照抄主屏分辨率，一帧就是十 MB 级），而取景框只有半屏宽：
     * 交给界面之前先缩到与抓屏那条同样的半尺寸，两条路的画面也因此不会对不齐。
     *
     * 源图是这次调用刚在自己进程里解出来、从没进过渲染队列的，所以缩完立刻回收是最安全的回收点——
     * 界面拿到的那张新图才是会被 Compose 画到的，那张由界面自己按旧帧规则处理。
     */
    private fun shrink(frame: Bitmap, sampleSize: Int): Bitmap {
        if (sampleSize <= 1) return frame
        val width = (frame.width / sampleSize).coerceAtLeast(1)
        val height = (frame.height / sampleSize).coerceAtLeast(1)
        if (width == frame.width && height == frame.height) return frame
        val scaled = runCatching { Bitmap.createScaledBitmap(frame, width, height, true) }.getOrNull()
            ?: return frame
        if (scaled !== frame && !frame.isRecycled) frame.recycle()
        return scaled
    }

    private fun stableId(display: Display, identity: VirtualDisplayIdentity?): String? {
        val key = identity ?: return null
        stableIds[key]?.let { return it }
        val name = AgentDisplayTarget.displayName(display) ?: return null
        val dump = PrivilegedShell.execute("dumpsys SurfaceFlinger --display-id", DUMPSYS_TIMEOUT_MS, MAX_DUMPSYS_BYTES)
        if (!dump.ok) return null
        val stable = dump.stdout.lineSequence()
            .filter { it.contains("displayName=\"$name\"") }
            .mapNotNull { DISPLAY_ID_IN_LINE.find(it)?.groupValues?.get(1) }
            .firstOrNull() ?: return null
        stableIds[key] = stable
        return stable
    }

    /** 界面按这两个标记选文案，不去猜 adb 为什么没给屏。 */
    const val ERROR_NO_DISPLAY = "no_display"
    const val ERROR_NO_STABLE_ID = "no_stable_id"
}
