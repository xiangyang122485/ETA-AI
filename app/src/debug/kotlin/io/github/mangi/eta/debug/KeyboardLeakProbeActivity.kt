package io.github.mangi.eta.debug

import android.app.Activity
import android.os.Bundle
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import io.github.mangi.eta.agent.ime.AgentImeGuard
import java.io.File

/**
 * 键盘泄漏探针：在**自己这块屏**上放一个真输入框，直接叫一次软键盘。
 *
 * 为什么不用现成的界面去点：这台 ROM 上 shell 的注入与改设置被 vivo 的安全开关一起管着
 * （关掉时 `settings put`、`appops set`、`pm grant` 全都返回 0 却什么都没做），无障碍也可能没连上，
 * 于是「点到输入框」这条路随时可能整条断掉。这个探针只依赖 `am start --display`——实测唯一
 * 稳定兑现的触发方式——所以它能在无障碍缺席时单独回答那个关键问题：
 * **选中隐形输入法之后，虚拟屏上的输入框拿焦点还会不会把键盘弹到 0 号屏。**
 *
 * 读数不在这里：进程里看不到别的屏的窗口，只有 PC 侧 `dumpsys input_method` /
 * `dumpsys window windows` 量得到 `mInputShown` 与输入法窗口的 `mDisplayId`。这里只负责
 * 保持窗口存活（hold 秒），把「键盘要出来了」这件事钉在一个可观测的时间窗里。
 *
 * am start --display 63 -n io.github.mangi.eta.dev/io.github.mangi.eta.debug.KeyboardLeakProbeActivity --ei hold 12
 */
class KeyboardLeakProbeActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val marker = System.nanoTime().toString()
        val out = File(filesDir, OUT_FILE)
        val holdSeconds = intent?.getIntExtra(EXTRA_HOLD, DEFAULT_HOLD_SECONDS) ?: DEFAULT_HOLD_SECONDS
        val editor = EditText(this).apply {
            hint = "eta keyboard leak probe"
            inputType = android.text.InputType.TYPE_CLASS_TEXT
        }
        setContentView(editor)
        editor.requestFocus()
        window.decorView.postDelayed({
            val manager = getSystemService(InputMethodManager::class.java)
            // SHOW_FORCED：探针不是用户点的，隐式请求会被系统当成"用户没打算打字"而拒绝。
            val shown = runCatching {
                manager?.showSoftInput(editor, InputMethodManager.SHOW_FORCED)
            }.getOrNull()
            val accepting = runCatching { manager?.isAcceptingText }.getOrNull()
            // 让位判据的两个方向都要量：自己（在虚拟屏上）该判成 true，一个没在这块屏上的包该判成 false。
            // 只验一个方向等于没验——判据反了就是"用户打字时拿到隐形键盘"，比泄漏更难发现。
            val mine = AgentImeGuard.isAgentDisplayEditor(this, packageName)
            val stranger = AgentImeGuard.isAgentDisplayEditor(this, "com.android.settings")
            write(
                out,
                "marker=$marker seat=${AgentImeGuard.currentIme(this)}" +
                    " shown=$shown accepting=$accepting hold=$holdSeconds" +
                    " editor_on_agent=$mine editor_elsewhere=$stranger",
            )
        }, FOCUS_SETTLE_MS)
        window.decorView.postDelayed({ finish() }, holdSeconds * 1_000L)
    }

    private fun write(file: File, text: String) {
        runCatching { file.writeText(text) }
    }

    companion object {
        private const val OUT_FILE = "keyboard-leak.txt"
        private const val EXTRA_HOLD = "hold"
        private const val DEFAULT_HOLD_SECONDS = 12
        private const val FOCUS_SETTLE_MS = 400L
    }
}
