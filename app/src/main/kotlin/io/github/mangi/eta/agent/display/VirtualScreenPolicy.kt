package io.github.mangi.eta.agent.display

import io.github.mangi.eta.data.model.DEFAULT_VIRTUAL_SCREEN_RESOLUTION_SCALE
import io.github.mangi.eta.data.model.VirtualScreenSettings
import io.github.mangi.eta.data.model.normalizeVirtualScreenResolutionScale

/**
 * 虚拟屏的判据：全是纯函数，好测，也方便把规矩讲清楚。
 *
 * [AdbDisplayHolder] 只提供设备侧的原语；"什么时候该建、什么时候该关、要不要续期"这三条判断
 * 全部收在这里。之所以抽出来，是因为这三条里每一条都对应一次真机上的取舍，写死在流程里就没人会去核对。
 */
internal object VirtualScreenPolicy {

    /** 续期允许把窗口缩到多短：窗口用掉四分之三才续下一次。
     *  再密就是为"可能还在用"这块屏每几秒发一条 adb 命令；再稀就要损失自动清理的准确度。 */
    private const val RENEW_AT_FRACTION = 4

    /**
     * 一次运行期间真正发给设备侧的保活秒数。
     *
     * 「用完即弃」不能拿 0 去续期：续期的作用是"这块屏还在被用"，发 0 等于一边用一边把屏抽掉。
     * 这一档也不是用户看到的"闲置窗口"——那个是运行结束时生效的 0。它只兜一件事：代理连着几分钟
     * 只跑命令、一次树都没取时，屏不能中途消失。既然屏跟 Eta 进程绑死（主人一没 ≤500ms 收屏）、
     * 运行结束又立刻收，这个下限放大到 5 分钟不欠用户任何东西，放大它换的是运行中途的稳定。
     */
    const val IN_RUN_MINIMUM_HOLD_SECONDS = 300

    fun effectiveHoldSeconds(settings: VirtualScreenSettings): Int =
        maxOf(settings.holdSeconds, IN_RUN_MINIMUM_HOLD_SECONDS)

    /**
     * 这一档是不是「用完即弃」。
     *
     * 判据只看用户存的那一档，不看 [effectiveHoldSeconds]：运行中我们确实给了他 90 秒的窗口，
     * 但那是为了让一次运行不被 deadline 打断，不是他把屏买下来了。运行一结束就该照他说的收。
     */
    fun isDiscardAfterRun(settings: VirtualScreenSettings): Boolean = settings.holdSeconds <= 0

    /**
     * 该不该续期。
     *
     * 判据只有一条：**这块屏剩下的窗口，还够不够它该够的长度**。设备侧 `hold N` 是"重置成 now+N"，
     * 所以续期不需要精确计时，只需要在窗口被用掉四分之三之前补满。
     *
     * 这里**不看心跳**，是量出来的：唯一的调用方 `onDisplayInUse` 是在"刚在这块屏上取到一棵树"之后
     * 被叫到的，屏活着这件事有直接证据；而账本里那份快照的 `updated_epoch_ms` 只在每 15 秒的看门狗里
     * 刷新一次，拿 8 秒的心跳窗口去判它，实测会在四分之三的场合把一块正在被用的屏读成"心跳断了"，
     * 于是既不续期也不报警——屏就在代理干活干到一半时到期消失（d75 就是这么没的）。
     * 心跳只用来判"要不要重建"，那条判据在 [reconcile] 和看门狗里。
     *
     * 档位改了也必须续：设置从"20 分钟"改成"10 分钟"，不续的话这块屏还要按老规矩多活 10 分钟。
     */
    fun needsRenew(
        state: AdbDisplayState?,
        settings: VirtualScreenSettings,
        nowEpochMs: Long,
    ): Boolean {
        val holding = state ?: return false
        if (!holding.isHolding) return false
        val windowMs = effectiveHoldSeconds(settings) * 1000L
        return holding.deadlineEpochMs - nowEpochMs < windowMs - windowMs / RENEW_AT_FRACTION
    }

    /**
     * 续期成功后往账本上推窗口：**只许改时间，不许换屏**。
     *
     * 续期是一条异步命令，从发出去到写回账本之间，这块屏可能已经被关掉、被重建（新的屏号与新的持有者），
     * 或者被设备侧的读数刷新过。把发起时那份快照整份写回去，等于用旧的屏号和 pid 盖掉新的：账本从此
     * 指向一块不存在、或不属于本轮的屏，之后的动作会往错的屏上发——而屏号还会被系统复用。
     * 判据因此是"屏号 + 持有者 pid"认人：认不出来就原样返回，宁可不推这一段窗口。
     */
    fun applyRenewedDeadline(
        ledger: AdbDisplayState?,
        extended: AdbDisplayState,
        deadlineEpochMs: Long,
    ): AdbDisplayState? {
        val current = ledger ?: return null
        if (current.displayId != extended.displayId || current.pid != extended.pid) return current
        return current.copy(deadlineEpochMs = deadlineEpochMs)
    }

    /**
     * 账本里有一块活屏、开关却是关着的（不管是刚重启还是刚被关掉），或者开关开着而账本落后了：
     * 把设备侧实况对齐过来。屏已经不在（或 adb 不通）时什么都不做，更不许在这里建屏。
     *
     * 屏已经跟 Eta 进程绑死，主人一没它最多再活半秒，所以这条不该是日常路径；它兜的是账本只在
     * 内存里这件事——重启后清零，而设备上那块屏未必已经走干净（上一版留下的屏、PC 侧手工起的
     * 探针都不认主人）。开机对齐一次，换来"界面上的屏号是真的"和"关了开关就真没有屏"两句承诺。
     *
     * CLOSE 只看账本说不说 holding，不看心跳：账本快照每 15 秒才刷新一次，拿 8 秒的心跳窗口去判，
     * "用户刚把开关关掉"这件事会在四分之三的场合被读成"没有屏要关"。宁可多发一条 stop
     * （[AdbDisplayHolder.stop] 对已经不存在的屏返回成功），也不能把用户明确不许留的屏留下。
     */
    fun reconcile(state: AdbDisplayState?, enabled: Boolean): AdbDisplayReconcile = when {
        state == null -> AdbDisplayReconcile.NONE
        !enabled && state.isHolding -> AdbDisplayReconcile.CLOSE
        state.isAlive() -> AdbDisplayReconcile.ADOPT
        else -> AdbDisplayReconcile.NONE
    }

    /**
     * 主屏几何读数不完整就不建屏。
     *
     * 建一块尺寸不对的屏，代价是代理的坐标换算一路歪下去、点到的位置和用户看到的不是一回事；
     * 宁可不建，也不能建错。
     *
     * [scalePercent] 是用户挑的那一档：像素和密度**一起**缩，dp 尺寸才不变，屏里 App 的排版
     * 才和主屏一致。只缩像素不缩密度就是骗代理——同一棵树会量出两套坐标口径。
     */
    fun geometryOrNull(
        size: Pair<Int, Int>?,
        densityDpi: Int?,
        scalePercent: Int = DEFAULT_VIRTUAL_SCREEN_RESOLUTION_SCALE,
    ): AdbDisplayGeometry? {
        if (size == null || densityDpi == null || densityDpi <= 0) return null
        val percent = normalizeVirtualScreenResolutionScale(scalePercent)
        val width = size.first * percent / 100
        val height = size.second * percent / 100
        val scaledDensity = densityDpi * percent / 100
        // 缩到 0 像素的屏建不出来，也不该建：那等于把"读不到尺寸"伪装成一次成功的建屏。
        if (width <= 0 || height <= 0 || scaledDensity <= 0) return null
        return AdbDisplayGeometry(width, height, scaledDensity)
    }
}

internal data class AdbDisplayGeometry(val width: Int, val height: Int, val densityDpi: Int)
