package io.github.mangi.eta.agent.ime

import android.annotation.SuppressLint
import android.inputmethodservice.InputMethodService
import android.os.SystemClock
import android.view.View
import android.view.inputmethod.EditorInfo
import io.github.mangi.eta.core.AndroidAgentLogger

/**
 * 只占位、不出图的输入法。
 *
 * 它存在的理由是在真机上量到的一条 ROM 行为：虚拟屏里的输入框一拿焦点，输入法窗口固定挂在
 * 0 号屏——`dumpsys input_method` 的 `mDisplayIdToShowIme` 恒为 0，加 `SUPPORTS_TOUCH` /
 * `TRUSTED` / `OWN_FOCUS` / `SHOULD_SHOW_SYSTEM_DECORATIONS` 任何一种建屏 flag 都不改。
 * 于是用户的主屏会凭空弹出键盘，这是「不许碰主屏」唯一堵不住的破口。
 *
 * 输入法窗口挂在**哪块屏**改不了，但那个窗口里**画什么**由"当时被选中的输入法"决定——
 * 选中我们这一个，主屏就什么也看不见；代理写字仍走无障碍 `ACTION_SET_TEXT`，不经过输入法。
 */
class AgentImeService : InputMethodService() {

    /** `onStartInput` 先于任何"要键盘"发生，所以判据要拿得住这一次的属性。 */
    private var lastEditor: EditorInfo? = null

    /** 0 尺寸视图：即使被 FLAG_FORCE_TRANSIENT 之类强行 show，也占不到一个像素。 */
    override fun onCreateInputView(): View = View(this)

    /** 被 IMMS 绑起来＝刚坐上输入法位，重放窗口从这一刻算，不管是谁把座位换给我们的。 */
    override fun onCreate() {
        super.onCreate()
        AgentImeGuard.markSeated()
    }

    // 故意不调 super：super 会按系统自己的判断返回"该显示"，于是主屏给我们的输入视图留出一块高度，
    // 这个输入法的设计前提就是永远不出图（lint 的 MissingSuperCall 在这里是误报，改了会把键盘弹回主屏）。
    @SuppressLint("MissingSuperCall")
    override fun onEvaluateInputViewShown(): Boolean = false

    override fun onEvaluateFullscreenMode(): Boolean = false

    override fun onStartInput(attribute: EditorInfo?, restarting: Boolean) {
        lastEditor = attribute
    }

    /**
     * 只在**真的有人要键盘**的那一刻裁决，不能放在 `onStartInput`：
     * 换输入法的瞬间 IMMS 会把新输入法绑到"当前目标"上（实测是主屏那个还留着焦点的
     * `com.qoder.mobile/MainActivity` 输入框），于是刚坐上去就被自己的让位逻辑踢下来，
     * 豆包上位、键盘照样弹到主屏——比不做还糟。
     */
    override fun onShowInputRequested(flags: Int, configChange: Boolean): Boolean {
        // minSdk 就是 33，currentInputEditorInfo 一直在——原来那层 SDK_INT 判断的 else 分支永远走不到。
        val editor = currentInputEditorInfo ?: lastEditor
        if (AgentImeGuard.isAgentDisplayEditor(this, editor?.packageName)) {
            // 代理屏自己要的键盘：我们"显示"，但视图是 0 尺寸，所以主屏什么也不会出现。
            return true
        }
        AgentImeGuard.handBack(this, AndroidAgentLogger, SystemClock.elapsedRealtime())
        return false
    }
}
