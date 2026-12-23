package io.github.mangi.eta.agent.device

import android.view.Display
import io.github.mangi.eta.core.AgentLogger
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 坐标兜底动作必须落在代理屏上。不带屏参数的 `input` 永远打在 0 号屏，
 * 而节点动作失败时这条路径是模型唯一的操作手段——漏掉 -d 就是拿用户正在看的主屏当靶子。
 */
class AgentDisplayScopeContractTest {
    private val controller = ShellDeviceController(
        NoOpLogger,
        shellBackend = { NoShellDeviceBackend },
    )

    @Test
    fun `prefixes every input command with the agent display id`() {
        assertEquals("input -d 61 tap 30 40", controller.scopedInput("input tap 30 40", 61))
        assertEquals("input -d 61 keyevent 4", controller.scopedInput("input keyevent 4", 61))
        assertEquals(
            "input -d 61 swipe 1 2 3 4 300",
            controller.scopedInput("input swipe 1 2 3 4 300", 61),
        )
    }

    @Test
    fun `keeps today's semantics when no agent display is adopted`() {
        assertEquals("input tap 30 40", controller.scopedInput("input tap 30 40", null))
    }

    @Test
    fun `does not pin commands to the main display`() {
        assertEquals("input tap 30 40", controller.scopedInput("input tap 30 40", Display.DEFAULT_DISPLAY))
    }

    @Test
    fun `leaves non input commands untouched`() {
        assertEquals("screencap -p", controller.scopedInput("screencap -p", 61))
    }

    /**
     * 开 App 也归代理屏管：无障碍侧取树不许从代理屏回落到主屏，App 落在 0 号屏就是代理看不见、
     * 用户却得替它腾地方。反过来，没有代理屏时命令必须和今天一字不差——虚拟屏是实验开关，
     * 关着的时候不许改变任何行为。
     */
    @Test
    fun `routes launches onto the agent display only when there is one`() {
        assertEquals("am start --display 61 -n 'com.x/.Main'", controller.startOnDisplay("com.x/.Main", 61))
        assertEquals("am start -n com.x/.Main", controller.startOnDisplay("com.x/.Main", null))
        assertEquals("am start -n com.x/.Main", controller.startOnDisplay("com.x/.Main", Display.DEFAULT_DISPLAY))
    }

    @Test
    fun `quotes the component so a crafted package cannot break out of the command`() {
        assertEquals("am start --display 61 -n 'a'\\''b'", controller.startOnDisplay("a'b", 61))
    }

    /**
     * `open_uri` 也归代理屏管，但**链接本身不能丢**：只按解析出的组件名开会变成"浏览器开了，
     * 却没开在那个网址上"。没有代理屏时保持公开 API 今天的语义（调用方照旧 startActivity）。
     */
    @Test
    fun `keeps the uri data while routing open_uri onto the agent display`() {
        assertEquals(
            "am start --display 61 -a android.intent.action.VIEW -d 'https://example.com/a?b=1&c=2'",
            controller.startViewOnDisplay("https://example.com/a?b=1&c=2", 61),
        )
        assertEquals(
            "am start -a android.intent.action.VIEW -d 'https://x'",
            controller.startViewOnDisplay("https://x", null),
        )
        assertEquals(
            "am start -a android.intent.action.VIEW -d 'https://x'",
            controller.startViewOnDisplay("https://x", Display.DEFAULT_DISPLAY),
        )
    }

    @Test
    fun `quotes the uri so a crafted link cannot break out of the command`() {
        assertEquals(
            "am start --display 61 -a android.intent.action.VIEW -d 'a'\\''b;rm -rf /'",
            controller.startViewOnDisplay("a'b;rm -rf /", 61),
        )
    }

    /**
     * 模型看到的落点说法只许有一份：上游画布那对词（`main`/`virtual`）就是权威写法，
     * observe_screen、launch_app、open_uri 的 `canvas` 列都由它生成。
     * 代理屏活着报 virtual，没有代理屏或落点就是 0 号屏时报 main——把 0 号屏说成 virtual 会让模型
     * 以为自己在后台屏里操作，接着不去申请回主屏。
     */
    @Test
    fun `labels the landing display with the canvas vocabulary the prompt promises`() {
        assertEquals("virtual", controller.canvasLabel(61))
        assertEquals("main", controller.canvasLabel(null))
        assertEquals("main", controller.canvasLabel(Display.DEFAULT_DISPLAY))
        assertEquals("main", controller.canvasLabel(-1))
    }

    private object NoOpLogger : AgentLogger {
        override fun debug(message: () -> String) = Unit
        override fun info(message: String) = Unit
        override fun warn(message: String) = Unit
        override fun error(message: String, throwable: Throwable?) = Unit
    }
}
