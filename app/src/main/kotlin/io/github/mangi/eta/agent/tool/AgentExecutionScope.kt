package io.github.mangi.eta.agent.tool

import android.content.Context
import android.view.Display
import io.github.mangi.eta.agent.accessibility.AgentDisplayTarget
import io.github.mangi.eta.agent.adb.AdbAccess
import io.github.mangi.eta.agent.display.VirtualScreenCoordinator
import io.github.mangi.eta.agent.device.RootAccess
import org.json.JSONObject

/**
 * 屏幕类工具结果里的执行落点：这次动作打在几号屏、由哪个身份跑的。
 *
 * 只进**工具结果**，不进系统提示也不进工具描述——那两处是请求前缀，抖一个字节就把整段提示缓存
 * 作废（见 [io.github.mangi.eta.agent.model.AgentPromptBuilder] 的会话稳定性约束）。屏号取的是
 * 无障碍取树、手势派发用的同一个入口，身份取内存快照，一次 adb 都不发。
 */
internal object AgentExecutionScope {

    /** 会落到某块屏上的工具。其余工具带上它只是白占模型的上下文。 */
    val screenToolNames: Set<String> = setOf(
        "observe_screen", "tap", "tap_area", "tap_element",
        "long_press", "long_press_element", "scroll", "scroll_element", "scroll_find", "set_wheel", "swipe",
        "type_text", "press_key", "wait_for_text", "open_system_panel",
        "launch_app", "open_uri", "do_steps",
    )

    /**
     * 给能落屏的结果补一段 `execution_scope`；非 JSON、失败结果、无关工具都原样返回。
     *
     * 失败也要带：建屏失败时"我现在还在 0 号屏上"正是模型下一步该怎么走的依据，
     * 只在成功时标注等于把最该说话的那次沉默掉。
     */
    fun annotate(context: Context, toolName: String, content: String): String {
        if (toolName !in screenToolNames) return content
        val json = runCatching { JSONObject(content) }.getOrNull() ?: return content
        val display = AgentDisplayTarget.peek(context)
        val scope = JSONObject()
            .put("display_id", display?.displayId ?: Display.DEFAULT_DISPLAY)
            .put("identity", identity())
            .put("display_phase", VirtualScreenCoordinator.displayPhase())
        return runCatching { json.put("execution_scope", scope).toString() }.getOrDefault(content)
    }

    /** 与 `ShellDeviceBackends.provider()` 的优先级一致：有 root 先认 root，其次 adb。 */
    private fun identity(): String = when {
        RootAccess.isGranted -> "root"
        AdbAccess.isConnected -> "adb"
        else -> "none"
    }
}
