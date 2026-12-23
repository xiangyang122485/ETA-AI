package io.github.mangi.eta.agent.display

import android.content.Context
import io.github.mangi.eta.agent.accessibility.AgentAccessibilityService
import io.github.mangi.eta.agent.accessibility.AgentDisplayTarget
import io.github.mangi.eta.core.AndroidAgentLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 把用户在这页上写的字送进**虚拟屏里**那个输入框。
 *
 * 全程不叫软键盘：走的是无障碍"直接改输入框内容"那条，和代理自己用的同一条路、同一个顺序
 * （焦点框优先，整屏只有一个输入框时改那一个，见 [ShellDeviceController] 的 `input_text`）。
 * 所以这一页的输入不去动系统"键盘归哪块屏"的任何设置——那是他划的红线：为了自己点输入框时
 * 键盘跟着走而改全局，代价会落到以后 Agent 在屏里干活上。
 *
 * 一条硬前置：**这一帧拍自的那块屏，此刻必须还是无障碍的目标屏**。无障碍取根节点时，
 * 没有虚拟屏会安静退回主屏的活动窗口——那时候"写进焦点输入框"写的就是他自己在手机上那个框。
 * 所以号对不上就一个字都不写。
 */
internal object MirrorTextController {

    /** 一次写入的结论；界面按这些标记选文案，不自己猜为什么没写进去。 */
    internal enum class Outcome {
        WRITTEN,
        NO_FRAME,
        STALE_DISPLAY,
        NO_TARGET,
        NO_ACCESSIBILITY,
        REJECTED,
    }

    internal data class Result(val outcome: Outcome, val detail: String = "")

    suspend fun insert(
        context: Context,
        displayId: Int?,
        text: String,
        expectedIdentity: VirtualDisplayIdentity? = null,
    ): Result = withContext(Dispatchers.IO) {
        val targetDisplay = displayId ?: return@withContext Result(Outcome.NO_FRAME)
        if (text.isEmpty()) return@withContext Result(Outcome.NO_TARGET)
        // 按这一帧的屏号认回同一块屏；设备上另有 eta-vd 屏时，按名字挑第一块会写进另一块屏。
        val live = AgentDisplayTarget.findById(context, targetDisplay, expectedIdentity)
        if (live == null) {
            return@withContext Result(Outcome.STALE_DISPLAY)
        }
        val service = AgentAccessibilityService.current()
            ?: return@withContext Result(Outcome.NO_ACCESSIBILITY)
        val focused = service.inputTextFocused(text, live.displayId)
        val result = if (focused.code == "NO_FOCUSED_EDITABLE") {
            service.inputTextUniqueEditable(text, live.displayId)
        } else {
            focused
        }
        val outcome = result.describe()
        MirrorActionLog.record(
            actor = MirrorActionActor.MANUAL,
            action = "type_text",
            ok = outcome == Outcome.WRITTEN,
            target = mirrorScreenTargetFor(targetDisplay),
        )
        AndroidAgentLogger.info(
            "Mirror text insert display=$targetDisplay chars=${text.length} outcome=$outcome code=${result.code}",
        )
        Result(outcome, result.message)
    }

    /**
     * 无障碍回给我们的码翻成这一页能说的几种结论。
     *
     * `NO_FOCUSED_EDITABLE` / `AMBIGUOUS_EDITABLE_TARGET` / `NO_OBSERVATION` 都是"这一笔不知道该写给谁"，
     * 不是系统拒绝——用户要的是"先点一下输入框再试"，不是错误码。其余才是真的没落成。
     */
    private fun AgentAccessibilityService.NodeActionResult.describe(): Outcome = when {
        ok -> Outcome.WRITTEN
        code in NO_TARGET_CODES -> Outcome.NO_TARGET
        else -> Outcome.REJECTED
    }

    private val NO_TARGET_CODES = setOf(
        "NO_FOCUSED_EDITABLE",
        "AMBIGUOUS_EDITABLE_TARGET",
        "NO_OBSERVATION",
    )

    /** 参考版那一页的输入框也是这个上限。 */
    const val MAX_CHARS = 20_000
}
