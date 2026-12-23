package io.github.mangi.eta.agent.display

import android.content.Context
import android.graphics.Point
import android.view.Display
import io.github.mangi.eta.agent.accessibility.AgentAccessibilityService
import io.github.mangi.eta.agent.accessibility.AgentDisplayTarget
import io.github.mangi.eta.core.AndroidAgentLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 把用户在映射屏画面上的一下手势送回那块虚拟屏。
 *
 * 走的是无障碍自己的手势派发，并且**显式带屏号**：与代理动作用的是同一条通道、同一套按屏号
 * 落点的机制，所以不需要 root，也不需要 adb `input` 那条命令——那一头要和代理抢同一条连接。
 *
 * 三条硬规矩，都是"宁可不动，也不动错地方"：
 * 1. 屏号取自**这一帧画面当初拍自哪块屏**，不是此刻重算的。看着看着屏被收掉之后再派发，
 *    重算会退到 0 号屏，等于把用户没点过的东西点在他自己的主屏上。
 * 2. 落在画面黑边上的触点直接丢（见 [MirrorTouchMapping]）。
 * 3. 系统不认这次派发就照实说，不做任何"退回主屏点一下"的尝试。
 */
internal object MirrorTouchController {

    /** 注入的结论。界面按这些标记选文案，不自己猜手势为什么没动。 */
    internal enum class Outcome {
        DISPATCHED,
        NO_FRAME,
        STALE_DISPLAY,
        OUT_OF_PICTURE,
        NO_ACCESSIBILITY,
        REJECTED,
    }

    /**
     * 一次注入的结论。[point] 只在 [Outcome.DISPATCHED] 时有值——它带着落点属于哪块屏，
     * 是为了让"起终点必须出自同一块屏"这条判据能在一次调用里说完。
     */
    internal data class Result(
        val outcome: Outcome,
        val detail: String = "",
        val displayId: Int = -1,
        val point: MirrorTouchMapping.Point? = null,
    )

    /** 取景框在界面上的实际大小（像素）。 */
    internal data class Box(val width: Float, val height: Float)

    /**
     * 点一下。无障碍手势没有独立的"长按"接口，一次足够久的同点停留就是应用看到的长按，
     * 所以 [holdMs] 由调用方给：短点 50ms，长按 600ms 起。
     * [action] 只影响「操作记录」里那一行写的名字，派发本身一模一样。
     */
    suspend fun tap(
        context: Context,
        picture: MirrorViewPicture?,
        box: Box,
        touchX: Float,
        touchY: Float,
        holdMs: Long,
        action: String = "tap",
    ): Result = withContext(Dispatchers.IO) {
        val placed = place(context, picture, box, touchX, touchY)
        val point = placed.point
        if (placed.outcome != Outcome.DISPATCHED || point == null) return@withContext placed
        val service = AgentAccessibilityService.current()
            ?: return@withContext Result(Outcome.NO_ACCESSIBILITY)
        report(
            service.mirrorTap(placed.displayId, point.x, point.y, holdMs.coerceIn(1L, 3_000L)),
            action,
            placed.displayId,
            point,
        )
    }

    /**
     * 手指按下去并开始拖动：从这里起，这一拖是**连续**送回去的——手指挪到哪儿，那块屏上就跟着滑到哪儿，
     * 抬手才收尾（见 [AgentAccessibilityService.MirrorDragSession]）。
     *
     * 以前是"抬手之后把整条路线回放一遍"：画面要等手指离开才动，用起来就是拖完一跳、根本不跟手。
     * 无障碍手势本身没有边走边改的接口，所以那边拆成一小段一小段接力；这里只负责三件事：
     * 起点换算、把后续每一帧的手指位置换算过去、把结论记进「操作记录」。
     *
     * 与 [tap] 同一套前提：画面还在、拍它的那块屏还在、起点落在画面里。缺一条就一笔都不派发。
     * 返回 null 表示这一拖没有派发；除了"点在黑边上"（本来就不算一下），失败都记进了「操作记录」。
     */
    fun beginDrag(
        context: Context,
        picture: MirrorViewPicture?,
        box: Box,
        touchX: Float,
        touchY: Float,
    ): Drag? {
        val target = picture ?: return null
        // 只认"这幅画面来自的那块屏还在"：按这一帧的屏号认，不按"第一块 eta-vd"。
        // 设备上可能同时挂着别的 eta-vd 屏（探针/残留），按名字挑第一块会把动作送到另一块屏上。
        val display = AgentDisplayTarget.findById(context, target.displayId, target.identity)
        val size = display?.let { if (it.displayId == target.displayId) displayRealSize(it) else null }
        if (size == null || size.x <= 0 || size.y <= 0) {
            recordDragFailure(Outcome.STALE_DISPLAY, target.displayId)
            return null
        }
        val mapPoint: (Float, Float) -> MirrorTouchMapping.Point? = { x, y ->
            MirrorTouchMapping.map(
                touchX = x,
                touchY = y,
                boxWidth = box.width,
                boxHeight = box.height,
                frameWidth = target.width,
                frameHeight = target.height,
                targetWidth = size.x,
                targetHeight = size.y,
            )
        }
        val start = mapPoint(touchX, touchY) ?: return null
        val service = AgentAccessibilityService.current() ?: run {
            recordDragFailure(Outcome.NO_ACCESSIBILITY, target.displayId)
            return null
        }
        val session = service.beginMirrorDrag(target.displayId, start.x, start.y) ?: run {
            recordDragFailure(Outcome.REJECTED, target.displayId)
            return null
        }
        session.onFinished = { ok, detail, segments, durationMs ->
            AndroidAgentLogger.debug {
                "Mirror drag display=${target.displayId} segments=$segments durationMs=$durationMs " +
                    "ok=$ok detail=${detail.ifBlank { "none" }}"
            }
            if (ok) {
                VirtualScreenCoordinator.noteMirrorTouch(
                    target.displayId,
                    "drag segments=$segments from=${start.x.toInt()},${start.y.toInt()}",
                )
            }
            MirrorActionLog.record(
                MirrorActionActor.MANUAL,
                "drag",
                ok,
                mirrorScreenTargetFor(target.displayId),
            )
        }
        return Drag(target.displayId, session, mapPoint)
    }

    /** 一次进行中的拖动。界面每帧把手指位置喂进来，抬手时收尾；都不阻塞界面线程。 */
    internal class Drag internal constructor(
        val displayId: Int,
        private val session: AgentAccessibilityService.MirrorDragSession,
        private val mapPoint: (Float, Float) -> MirrorTouchMapping.Point?,
    ) {
        @Volatile private var closed = false

        fun move(touchX: Float, touchY: Float) {
            if (closed) return
            // 拖出画面（黑边）就不再更新位置：手势停在最后一个画面内的点上，不夹到边缘去。
            val point = mapPoint(touchX, touchY) ?: return
            session.move(point.x, point.y)
        }

        fun end() {
            if (closed) return
            closed = true
            session.end()
        }

        fun cancel() {
            if (closed) return
            closed = true
            session.cancel()
        }
    }

    private fun recordDragFailure(outcome: Outcome, displayId: Int) {
        AndroidAgentLogger.debug { "Mirror drag not dispatched display=$displayId reason=$outcome" }
        MirrorActionLog.record(MirrorActionActor.MANUAL, "drag", ok = false, target = mirrorScreenTargetFor(displayId))
    }

    /**
     * 一次注入的回执。成了要留下**换算之后的落点**：无障碍回 true 只证明系统受理了这一笔手势，
     * 证不了界面真的动了——晨测时要把这一行的坐标和那一帧画面对起来看。
     * 同时把"用户在这块屏上动过手"报给 [VirtualScreenCoordinator]，代理看得见这一条它自己看不出来的事实。
     * 失败的那一笔也要进「操作记录」：用户关掉列表是因为它一次都没出现过，不是因为系统没受理。
     */
    private fun report(
        outcome: AgentAccessibilityService.NodeActionResult,
        action: String,
        displayId: Int,
        from: MirrorTouchMapping.Point,
    ): Result = if (outcome.ok) {
        VirtualScreenCoordinator.noteMirrorTouch(displayId, "$action at=${from.x},${from.y}")
        MirrorActionLog.record(MirrorActionActor.MANUAL, action, ok = true, target = mirrorScreenTargetFor(displayId))
        Result(Outcome.DISPATCHED, displayId = displayId, point = from)
    } else {
        AndroidAgentLogger.debug { "Mirror $action not dispatched display=$displayId code=${outcome.code}" }
        MirrorActionLog.record(MirrorActionActor.MANUAL, action, ok = false, target = mirrorScreenTargetFor(displayId))
        Result(Outcome.REJECTED, outcome.code, displayId)
    }

    /**
     * 一幅画面 + 取景框内的触点 → 那块屏的真实像素。
     *
     * 三个前提缺一不可：画面还在、拍它的那块屏还在、触点落在画面里而不是黑边上。
     * 任何一环不成立都返回带结论的 [Result]，调用方必须能把原因念出来。
     *
     * [MirrorViewPicture] 让这条判据不再绑死在截屏位图上：推流那一档没有位图，画面尺寸就是
     * 这块屏自己声明的宽高——"这一下属于哪块屏"照样按屏号核，一步都不松。
     */
    private fun place(
        context: Context,
        picture: MirrorViewPicture?,
        box: Box,
        touchX: Float,
        touchY: Float,
    ): Result {
        val target = picture ?: return Result(Outcome.NO_FRAME)
        // 只认"这幅画面来自的那块屏还在"：按屏号认回同一块屏，而不是按名字挑第一块 eta-vd。
        // 重建之后的屏号一定变，号对不上就是另一块屏了。
        val display = AgentDisplayTarget.findById(context, target.displayId, target.identity)
        if (display == null) {
            return Result(Outcome.STALE_DISPLAY)
        }
        val size = displayRealSize(display)
        if (size.x <= 0 || size.y <= 0) return Result(Outcome.STALE_DISPLAY)
        val point = MirrorTouchMapping.map(
            touchX = touchX,
            touchY = touchY,
            boxWidth = box.width,
            boxHeight = box.height,
            frameWidth = target.width,
            frameHeight = target.height,
            targetWidth = size.x,
            targetHeight = size.y,
        ) ?: return Result(Outcome.OUT_OF_PICTURE)
        return Result(outcome = Outcome.DISPATCHED, displayId = display.displayId, point = point)
    }

    /** 那块虚拟屏的真实像素尺寸；读不到就当这一帧不能操作，不猜。 */
    @Suppress("DEPRECATION")
    private fun displayRealSize(display: Display): Point = Point().also { display.getRealSize(it) }
}
