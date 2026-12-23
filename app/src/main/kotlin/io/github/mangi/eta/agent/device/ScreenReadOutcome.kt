package io.github.mangi.eta.agent.device

import org.json.JSONObject

/**
 * 「窗口树/前台窗口没读到」与「读到了，屏上确实没有」分成两种回执。
 *
 * 两条通道（Root 与 adb shell）原先把读失败写成空列表和空的 `package` 字段，模型据此判断
 * 「屏幕上没有可交互节点」「前台没有应用」，于是重复等待或用旧坐标重试点击。Root 侧
 * `observe` 里已经用 `source=unavailable` 表达过同一件事（见 RootShellDeviceController 的虚拟屏分支），
 * 这份把该口径统一到读失败的三个出口，并让两条通道共用同一句措辞。
 */
internal object ScreenReadNotes {
    const val TREE_BACKEND_MISSING = "没有可用的执行身份，窗口树未读取"
    const val TREE_AGENT_DISPLAY = "uiautomator 不支持按屏号取树，代理屏的窗口树未读取；主屏的窗口树不会顶替它"
    const val FOCUS_BACKEND_MISSING = "没有可用的执行身份，前台窗口未读取"
    const val FOCUS_NO_LINE = "dumpsys window 有输出，其中没有当前焦点窗口行"

    fun treeDumpFailed(exitCode: Int, outputChars: Int): String =
        "uiautomator dump 未产出窗口树（返回码 $exitCode，输出 $outputChars 字符），本次窗口树未读取"

    fun focusReadFailed(exitCode: Int, outputChars: Int): String =
        "dumpsys window 未取到窗口行（返回码 $exitCode，输出 $outputChars 字符），前台窗口未读取"
}

/** 前台窗口的四种读取结果；读不到时不写 `package`，空字符串会被当成一条「前台包名为空」的读数。 */
internal object FocusWindowRead {
    fun channelUnavailable(): JSONObject =
        base("unavailable", ScreenReadNotes.FOCUS_BACKEND_MISSING)

    fun commandFailed(source: String, exitCode: Int, outputChars: Int): JSONObject =
        base(source, ScreenReadNotes.focusReadFailed(exitCode, outputChars)).put("read_status", "command_failed")

    fun noFocusedWindowLine(source: String): JSONObject =
        base(source, ScreenReadNotes.FOCUS_NO_LINE).put("read_status", "no_focused_window")

    fun focused(source: String, rawLine: String, component: String, packageName: String): JSONObject =
        JSONObject()
            .put("source", source)
            .put("raw", rawLine.take(240))
            .put("component", component)
            .put("package", packageName)

    private fun base(source: String, note: String): JSONObject =
        JSONObject().put("source", source).put("note", note)
}
