package io.github.mangi.eta.agent.accessibility

import android.app.Application
import android.content.Context
import io.github.mangi.eta.agent.tool.AgentExecutionScope
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * 熄屏闸的判据：屏在、没降载、但不亮了才算"摸黑"，其余三种情况都必须保持今天的行为。
 *
 * 这条判据是从 2026-10-27 的黑屏实测反推出来的：屏一灭，生产的取树会退回 0 号屏（计算器 34 个
 * 节点 → systemui 3–4 个节点），手势与 screencap 的屏号也一起变回 0。判宽了会拦掉正常用法，
 * 判窄了会把动作打到用户锁着的屏上，所以四个组合逐个钉住。
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [36])
class AgentDisplayDarkTest {
    private val context: Context = RuntimeEnvironment.getApplication()

    @Test
    fun darkOnlyWhenInstalledNotParkedAndOff() {
        assertTrue(agentDisplayIsDark(installed = true, stateOn = false, parked = false))
    }

    @Test
    fun litScreenIsNotDark() {
        assertFalse(agentDisplayIsDark(installed = true, stateOn = true, parked = false))
    }

    @Test
    fun parkedScreenIsNotDark() {
        // 降载时 App 本来就在主屏上，代理的工作面就是主屏，不能把它判成摸黑。
        assertFalse(agentDisplayIsDark(installed = true, stateOn = false, parked = true))
    }

    @Test
    fun noAgentDisplayIsNotDark() {
        assertFalse(agentDisplayIsDark(installed = false, stateOn = false, parked = false))
    }

    @Test
    fun robolectricWithoutVirtualDisplayIsNotDark() {
        // 没有 eta-vd 屏的设备（虚拟屏关闭）必须一切照旧。
        assertFalse(AgentDisplayTarget.isDark(context))
    }

    @Test
    fun gateOnlyCoversScreenTools() {
        // 闸的覆盖面：会落到某块屏上的工具一个不能漏，其余能力一位都不能被牵连。
        listOf(
            "observe_screen", "tap", "tap_area", "tap_element", "long_press",
            "long_press_element", "scroll", "scroll_element", "swipe", "type_text",
            "press_key", "wait_for_text", "open_system_panel", "launch_app", "open_uri",
        ).forEach { assertTrue("$it 必须受熄屏闸约束", it in AgentExecutionScope.screenToolNames) }
        listOf("wait", "terminal", "read_file", "memory_get", "fetch_url", "return_to_main_screen")
            .forEach { assertFalse("$it 不该受熄屏闸约束", it in AgentExecutionScope.screenToolNames) }
    }
}
