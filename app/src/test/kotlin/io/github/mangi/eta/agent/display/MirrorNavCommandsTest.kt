package io.github.mangi.eta.agent.display

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 观看页顶栏菜单那两颗动作的命令拼装。
 *
 * 这几条断言钉的是这一页唯一一条"可能伤到主屏"的路径：命令里必须带屏号，而主屏号（0 和任何负数）
 * 一律拼不出命令。菜单不走无障碍的全局动作——那个不分屏，落点由系统当前的焦点窗口决定。
 */
class MirrorNavCommandsTest {

    @Test
    fun backCarriesTheDisplayNumber() {
        assertEquals(
            "input -d 160 keyevent 4",
            MirrorNavCommands.inputKeyEvent(160, MirrorNavCommands.KEYCODE_BACK),
        )
    }

    @Test
    fun appHomeOpensTheAppsOwnLauncherPageOnThatDisplay() {
        val component = "com.kuaishou.nebula/com.yxcorp.gifshow.HomeActivity"
        val command = MirrorNavCommands.appHome(160, component).orEmpty()
        assertTrue("命令里没有屏号：$command", command.startsWith("am start --display 160 "))
        assertTrue(command.contains("-f 0x14000000"))
        assertTrue(command.contains("-n '$component'"))
        // 不许退成隐式意图：2026-10-27 14:44 设备本地实测，第三方 App 的启动页 filter 里只有
        // MAIN+LAUNCHER、没有 CATEGORY_DEFAULT，`am start … -p <包名>` 一律回
        // `Error: Activity not started, unable to resolve Intent`（exit=1）——那颗按钮按下去没反应
        // 就是这个原因。显式组件才是代理那条能用的写法。
        assertFalse(command.contains("-p "))
        assertFalse(command.contains("android.intent.action.MAIN"))
        assertFalse(command.contains("android.intent.category.LAUNCHER"))
        // 系统桌面那条路已经删了（2026-10-27 实测）：虚拟屏没有自己的桌面，category.HOME 只会把
        // 主屏已有的桌面任务提到前台。这颗要的是"启动 App 看到的那一页"。
        assertFalse(command.contains("android.intent.category.HOME"))
    }

    @Test
    fun anInnerClassActivityNameSurvives() {
        // 系统类 App 的启动页常写成 `包名/.Settings$XxxActivity`：$ 是内部类，不是 shell 变量。
        val command = MirrorNavCommands.appHome(160, "com.android.settings/.Settings\$WifiSettingsActivity").orEmpty()
        assertTrue(command.contains("-n 'com.android.settings/.Settings\$WifiSettingsActivity'"))
    }

    @Test
    fun theMainScreenNeverGetsACommand() {
        assertNull(MirrorNavCommands.inputKeyEvent(MirrorNavCommands.MAIN_DISPLAY, MirrorNavCommands.KEYCODE_BACK))
        assertNull(MirrorNavCommands.inputKeyEvent(-1, MirrorNavCommands.KEYCODE_BACK))
        assertNull(MirrorNavCommands.appHome(MirrorNavCommands.MAIN_DISPLAY, "com.kuaishou.nebula/.HomeActivity"))
        assertNull(MirrorNavCommands.appHome(-7, "com.kuaishou.nebula/.HomeActivity"))
    }

    @Test
    fun aComponentThatIsNotAComponentNeverGetsACommand() {
        assertNull(MirrorNavCommands.appHome(160, ""))
        // 只有包名、没有类名——正是那条走不通的写法会拼出来的东西，这里直接判死。
        assertNull(MirrorNavCommands.appHome(160, "com.kuaishou.nebula"))
        assertNull(MirrorNavCommands.appHome(160, "com.kuaishou.nebula/.Home; input keyevent 3"))
        assertNull(MirrorNavCommands.appHome(160, "com.kuaishou.nebula/.Home Activity"))
        assertNull(MirrorNavCommands.appHome(160, "com.kuaishou.nebula/.Home\ninput keyevent 3"))
        assertNull(MirrorNavCommands.appHome(160, "com.kuaishou.nebula/.Home'Activity"))
    }

    @Test
    fun aMissingDisplaySwitchIsJudgedUnsupported() {
        assertTrue(
            MirrorNavCommands.supportsDisplayOption("usage: input ... [-d|--display display-id] keyevent <key>"),
        )
        assertFalse(MirrorNavCommands.supportsDisplayOption("Error in: no arguments"))
        assertFalse(MirrorNavCommands.supportsDisplayOption(""))
    }

    @Test
    fun theBriefKeepsTheReasonAndDropsTheIntentEcho() {
        // 14:31 那三次失败在日志里只剩 `exit=1 out=Starting: Intent {…`：整条 Intent 回显八九十个字，
        // 把 120 字的预算吃干净，真正的 `Error:` 一行都看不见。剔回显是为了下次不用靠猜改代码。
        val output = "Starting: Intent { act=android.intent.action.MAIN " +
            "cat=[android.intent.category.LAUNCHER] pkg=tv.danmaku.bili }\n" +
            "Error: Activity not started, unable to resolve Intent\n"
        val brief = MirrorNavCommands.commandBrief(1, false, "", output)
        assertTrue("回显没被剔掉：$brief", brief.startsWith("exit=1 out=Error: Activity not started"))
        assertFalse("开场白还留在里面：$brief", brief.contains("Starting:"))
    }

    @Test
    fun theBriefStillSaysTimeoutAndErrorCode() {
        assertEquals("exit=0", MirrorNavCommands.commandBrief(0, false, "", ""))
        assertEquals("exit=137 timeout code=TIMEOUT", MirrorNavCommands.commandBrief(137, true, "TIMEOUT", "   "))
        assertEquals(
            "exit=-1 code=UNREACHABLE out=failed to authenticate",
            MirrorNavCommands.commandBrief(-1, false, "UNREACHABLE", "failed to authenticate\n"),
        )
        // 只剔那两种开头发过 Intent 的开场白；别的 `Starting:` 不是它，不许顺手丢掉。
        assertEquals(
            "exit=0 out=Starting: whatever",
            MirrorNavCommands.commandBrief(0, false, "", "Starting: whatever"),
        )
        assertEquals("exit=0", MirrorNavCommands.commandBrief(0, false, "", "Starting: activity { typ=cmp }"))
    }

    /**
     * 这一条钉的不是逻辑，是"这个类装得上"。
     *
     * 2026-10-27 14:54 我把一个编译不过的正则（裸花括号，安卓这套 ICU 正则不认）放成了对象级常量，
     * 于是 MirrorNavController 一被加载就 `ExceptionInInitializerError`，他一按「回到应用主页」整个 App
     * 直接闪退。那次单测全绿——因为单测只喂纯函数，从头到尾没让这个类被初始化过一次。
     * 所以这里显式把这一条路径上的每个类都初始化一遍：以后谁再往类加载期放会抛的东西，先在这里红。
     */
    @Test
    fun everyClassOnThisPathInitializes() {
        for (name in listOf(
            "io.github.mangi.eta.agent.display.MirrorNavController",
            "io.github.mangi.eta.agent.display.MirrorNavCommands",
            "io.github.mangi.eta.agent.display.MirrorNav",
        )) {
            Class.forName(name, true, javaClass.classLoader)
        }
    }

    @Test
    fun menuOrderIsBackThenAppHome() {
        assertEquals(listOf("back", "app_home"), MirrorNav.entries.map { it.actionName })
        assertEquals(MirrorNav.BACK, MirrorNav.ofActionName("back"))
        assertEquals(MirrorNav.APP_HOME, MirrorNav.ofActionName("app_home"))
        // 删掉的那三颗不许换个名字悄悄回来。
        assertNull(MirrorNav.ofActionName("home"))
        assertNull(MirrorNav.ofActionName("recents"))
        assertNull(MirrorNav.ofActionName("menu"))
        assertNull(MirrorNav.ofActionName("tap"))
    }
}
