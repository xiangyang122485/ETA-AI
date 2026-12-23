package io.github.mangi.eta.agent.display

/**
 * 观看页那颗状态胶囊要说的话。
 *
 * 只列这一页**证得出**的几态：设备侧账本在不在、心跳活不活、画面到没到。参考版
 * （`base(1).apk` 的 `VirtualScreenViewerActivity`）还有一档「任务进行中」，那一档要认的是
 * 代理这一轮有没有在跑；"画面在动"不是它的证据，我们手上也没有那个证据源，所以宁可不写这一档，
 * 也不对着用户把"没人操作"说成"代理在忙"。
 */
internal enum class MirrorViewerStatus {
    /** 设备侧此刻没有屏，代理还没跑过一轮。 */
    NO_DISPLAY,

    /** 账本写着非 holding（已收尾/被拒），界面按没有屏处理。 */
    STOPPED,

    /** 屏还在，但持有者的心跳过期了：它随时可能消失，画面不会再更新。 */
    LOST_HOLDER,

    /**
     * 屏在、持有者活着，但屏里此刻没有它自己的 App：没有画面可给，也不许拿别处的画面充数。
     *
     * 单独一档是因为它和「正在连接」说的不是一件事：后者马上就有画面，这一档是在等代理打开应用。
     */
    EMPTY,

    /** 屏在、持有者活着，第一帧还没到手。 */
    CONNECTING,

    /** 屏在、持有者活着、画面已经出来了。 */
    READY,
}

internal object MirrorViewerStatusOf {

    /**
     * [hasFrame] 认的是"这一页此刻贴着一张画面"，不是"上一帧曾经来过"：
     * 掉帧时页面故意留着旧图（见 VirtualScreenViewerScreen），那种时候状态行仍是 READY，
     * 由下面那行小字去说"这一帧没排上"，胶囊不跟着闪。
     *
     * [empty] 是"这块屏上此刻没有它自己的 App"（页面拿窗口列表判出来的，见
     * [VirtualScreenCapture.contentState]）。它排在持有者死活之后：屏都没人守着了，
     * 说"空闲"等于把"这块屏随时会消失"瞒下来。
     */
    fun of(
        state: AdbDisplayState?,
        nowEpochMs: Long,
        hasFrame: Boolean,
        empty: Boolean = false,
    ): MirrorViewerStatus = when {
        state == null -> MirrorViewerStatus.NO_DISPLAY
        !state.isHolding -> MirrorViewerStatus.STOPPED
        !state.isAlive(nowEpochMs) -> MirrorViewerStatus.LOST_HOLDER
        empty -> MirrorViewerStatus.EMPTY
        !hasFrame -> MirrorViewerStatus.CONNECTING
        else -> MirrorViewerStatus.READY
    }
}
