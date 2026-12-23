package io.github.mangi.eta.agent.display

import android.content.Context
import io.github.mangi.eta.agent.accessibility.AgentDisplayTarget
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 这一笔是谁动的。界面上必须分开写：用户得知道哪几行不是他自己点的。 */
internal enum class MirrorActionActor {
    AI,
    MANUAL,
}

/**
 * 一条动作落在"哪一块屏"。
 *
 * 屏号 + 持有者 pid 两个一起才认得出是**这一块**：号会被复用，只认号的话，重建之后
 * 上一世那几条记录会原样出现在新屏的列表里。
 */
internal data class MirrorScreenTarget(
    val displayId: Int,
    val holderPid: Int,
)

/** 「操作记录」里的一行，字段和参考版对齐：动作名 / 时间 / 谁 / 成|败。 */
internal data class MirrorActionEntry(
    val actor: MirrorActionActor,
    val action: String,
    val ok: Boolean,
    val target: MirrorScreenTarget,
    val atEpochMs: Long,
)

/**
 * 这一笔实际落点的判定，纯函数——把"记哪一块屏"这条规则单独摆出来才测得动。
 *
 * 只有一种情况记：无障碍/触点算出来的落点屏，和持有者账本里那块**还活着**的屏是同一块。
 * 账本读不到、心跳过期、号对不上（正在降载到主屏、屏刚被收掉、或者那块屏根本不是我们建的）
 * 一律不记——把主屏上的动作冒充成这块虚拟屏的记录，比列表里少一行严重得多。
 */
internal object MirrorScreenTargets {

    fun of(
        landedDisplayId: Int?,
        ledger: AdbDisplayState?,
        nowEpochMs: Long,
    ): MirrorScreenTarget? {
        val displayId = landedDisplayId ?: return null
        if (displayId <= 0) return null
        val state = ledger ?: return null
        if (!state.isHolding) return null
        if (state.displayId != displayId) return null
        if (!state.isAlive(nowEpochMs)) return null
        return MirrorScreenTarget(displayId = displayId, holderPid = state.pid)
    }
}

/**
 * 观看页「操作记录」的账本：只在进程内，留最近 [MAX_ENTRIES] 条，最新在最前。
 *
 * 不落盘也不跨启动：它是"我看着这块屏的这几分钟里发生过什么"，留着下一次看没有意义；
 * 而一旦写盘就得考虑里面全是用户在自己手机上点了什么。
 * [MAX_ENTRIES] 和参考版同上限（它那边也是取最新 100 条），再多就是翻不到的历史而不是能用的现场。
 */
internal object MirrorActionLog {

    const val MAX_ENTRIES = 100

    private val entries = MutableStateFlow<List<MirrorActionEntry>>(emptyList())

    val state: StateFlow<List<MirrorActionEntry>> = entries.asStateFlow()

    /** 目标判不出来就不记（[target] 为 null），所以调用方可以一行写完，不必各自分支。 */
    @Synchronized
    fun record(
        actor: MirrorActionActor,
        action: String,
        ok: Boolean,
        target: MirrorScreenTarget?,
    ) {
        if (target == null) return
        val entry = MirrorActionEntry(actor, action, ok, target, System.currentTimeMillis())
        entries.value = (listOf(entry) + entries.value).take(MAX_ENTRIES)
    }

    /** 只留这一块屏那一生（号 + pid）的记录，界面按当前屏筛。 */
    fun entriesFor(target: MirrorScreenTarget?): List<MirrorActionEntry> =
        if (target == null) emptyList() else entries.value.filter { it.target == target }
}

/**
 * 用户触点那一笔的落点：[landedDisplayId] 必须是**这一帧当初拍自的那块屏**，
 * 由 [MirrorTouchController] 校验过它还活着才传进来。
 */
internal fun mirrorScreenTargetFor(landedDisplayId: Int): MirrorScreenTarget? =
    MirrorScreenTargets.of(
        landedDisplayId = landedDisplayId,
        ledger = VirtualScreenCoordinator.displayState.value,
        nowEpochMs = System.currentTimeMillis(),
    )

/**
 * 代理那一笔的落点。虚拟屏功能没开就直接返回 null：那时候根本不会有这一页，
 * 每条动作都去问一次 DisplayManager 是白花钱。
 */
internal fun agentScreenTarget(context: Context?): MirrorScreenTarget? {
    if (context == null || !VirtualScreenCoordinator.featureEnabled) return null
    // 一律按账本屏号认屏：设备上可能还有别的 eta-vd 屏（探针/残留），按名字挑第一块会把
    // 代理的动作记到另一块屏上。
    val ledger = VirtualScreenCoordinator.displayState.value
    val displayId = if (ledger?.isHolding == true) {
        ledger.displayId
    } else {
        AgentDisplayTarget.peek(context)?.displayId
    } ?: return null
    return mirrorScreenTargetFor(displayId)
}
