package io.github.mangi.eta.agent.tool

import io.github.mangi.eta.agent.context.PersonalSearchTools
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 归属表里的名字必须是执行器真认识的**工具名**，否则这条记录一个字都不生效。
 *
 * 为什么专门测这个：`ToolAccessMap.visible()` 按名字查表，名字写歪一个字母不会报错——它只是**悄悄匹配不上**，
 * 于是那条工具的可见性退回默认分支（`else -> true`）。`AgentToolRequirementsTest` 那几条都是拿注册表去过滤归属表，
 * 归属表里多出来的错名字对它们是隐形的。今天已经吃过一次"以为这条走的是 A，其实走的是 B"的亏（§五十八：
 * `set_alarm` 在 vivo 上走标准意图而不是 OPPO 接口），名字对不上是同一种错，只是更难发现。
 */
class ToolAccessMapCoverageTest {

    @Test
    fun everyNameInTheAccessMapIsARegisteredTool() {
        val entries =
            (ToolAccessMap.publicIdentity + ToolAccessMap.privilegedReady + ToolAccessMap.notOnThisDevice).keys()
        val unknown = entries.filterNot { it in AgentToolRequirements.toolNames }.sorted()
        assertEquals(
            "归属表里有名字对不上任何已注册工具（写歪=这条记录永不生效，工具可见性会悄悄退回默认分支）：$unknown",
            emptyList<String>(),
            unknown,
        )
    }

    @Test
    fun noToolIsClassifiedTwice() {
        // notOnThisDevice 在 visible() 里先判，所以和它重复的名字等于把 publicIdentity／privilegedReady 的结论作废。
        val hidden = ToolAccessMap.notOnThisDevice.keys()
        val clashes =
            (ToolAccessMap.publicIdentity.keys() + ToolAccessMap.privilegedReady.keys())
                .filter { it in hidden }
                .plus(ToolAccessMap.publicIdentity.keys() intersect ToolAccessMap.privilegedReady.keys())
                .sorted()
        assertEquals("同一条工具被归进两档：$clashes", emptyList<String>(), clashes)
    }

    /** 查表按的是 canonical 后的名字（`ToolAccessMap.key`），别名和正式名要当同一条算。 */
    private fun Set<String>.keys(): Set<String> = mapTo(mutableSetOf()) { PersonalSearchTools.canonical(it) }

    @Test
    fun deviceFindingsDoNotHideTools() {
        // 2026-11-22：vivo 上的实测结论只保留为执行失败时的原因码，不再拿它做全局隐藏。
        // 一台机器没有的 authority，换一台（ColorOS 等）可能就有；按本机结论撤下等于替别的设备做决定。
        listOf("search_bills", "search_clipboard_history", "delete_alarm", "delete_note").forEach { name ->
            assertTrue("$name 在 adb 开着时应可见", ToolAccessMap.visible(name, true))
            assertTrue("$name 在 adb 关闭时也不该被隐藏", ToolAccessMap.visible(name, false))
            assertEquals("$name 不该再被提前判死", null, ToolAccessMap.unavailableCode(name, true))
        }
        assertEquals("ADB_IDENTITY_REQUIRED", ToolAccessMap.unavailableCode("get_logcat", false))
        assertEquals(null, ToolAccessMap.unavailableCode("get_logcat", true))
        assertEquals(null, ToolAccessMap.unavailableCode("get_flashlight", true))
        val clockHint = ToolAccessMap.hintForCode("CLOCK_NO_EXTERNAL_ACTION").orEmpty()
        assertTrue(clockHint.contains("SET_ALARM"))
        assertTrue("界面操作" !in clockHint)
    }

    @Test
    fun personalDataToolsFallBackToAppPermissionsWithoutAdb() {
        // 没 adb、也没给运行时权限：不该说"设备不支持"，而是明确告诉用户缺什么。
        assertEquals(
            "PERSONAL_DATA_PERMISSION_REQUIRED",
            ToolAccessMap.unavailableCode("search_contacts", false),
        )
        assertEquals(
            "PERSONAL_DATA_PERMISSION_REQUIRED",
            ToolAccessMap.unavailableCode("search_media", false),
        )
        // 给了对应权限，这几条在 adb 关闭时照样可见、可用。
        assertTrue(ToolAccessMap.visible("search_contacts", false, appReadable = true))
        assertTrue(ToolAccessMap.visible("read_sms_code", false, appReadable = true))
        assertEquals(null, ToolAccessMap.unavailableCode("search_contacts", false, appReadable = true))
        // adb 在时仍然是 adb 优先，不受应用权限影响。
        assertTrue(ToolAccessMap.visible("search_call_history", true))
        // 没有应用身份替代方案的工具，别拿权限安慰用户。
        assertEquals("ADB_IDENTITY_REQUIRED", ToolAccessMap.unavailableCode("get_logcat", false))
        assertEquals(null, ToolAccessMap.unavailableCode("get_logcat", false, appReadable = true))
    }

    @Test
    fun appReadableAcceptsEitherPermissionGroup() {
        val contacts = { permission: String -> permission == "android.permission.READ_CONTACTS" }
        assertTrue(ToolAccessMap.appReadable("search_contacts", contacts))
        assertTrue(!ToolAccessMap.appReadable("search_contacts") { false })
        val media = { permission: String -> permission == "android.permission.READ_MEDIA_IMAGES" }
        assertTrue(ToolAccessMap.appReadable("search_media", media))
        val allFiles = { permission: String -> permission == "android.permission.MANAGE_EXTERNAL_STORAGE" }
        assertTrue(ToolAccessMap.appReadable("search_media", allFiles))
        assertTrue(ToolAccessMap.appReadable("search_files", allFiles))
        assertTrue(!ToolAccessMap.appReadable("search_audio", media))
    }
}
