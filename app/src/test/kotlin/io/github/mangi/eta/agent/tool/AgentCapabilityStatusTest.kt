package io.github.mangi.eta.agent.tool

import io.github.mangi.eta.agent.adb.AdbAccess
import io.github.mangi.eta.agent.model.catalog.AgentDeviceToolCatalog
import io.github.mangi.eta.agent.model.catalog.AgentToolCatalog
import io.github.mangi.eta.config.Prefs
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AgentCapabilityStatusTest {

    @Test
    fun snapshotCarriesIdentityPermissionItemsAndCapabilities() {
        val context = RuntimeEnvironment.getApplication()
        Prefs.initLocal(context)
        val snapshot = AgentCapabilityStatus.snapshot(context)

        assertTrue(snapshot.getBoolean("ok"))
        val adb = snapshot.getJSONObject("adb")
        listOf("enabled", "connected", "status", "principal").forEach { key ->
            assertTrue("adb 快照缺字段 $key", adb.has(key))
        }
        // 没有 root 的机器上 root 快照整块不出现；有 su 或已授权时才给模型看。
        val rootState = io.github.mangi.eta.agent.device.RootAccess.state.value
        if (rootState.suPresent || rootState.isGranted) {
            assertTrue(snapshot.getJSONObject("root").has("status"))
        } else {
            assertFalse(snapshot.has("root"))
        }
        assertEquals(
            when {
                rootState.isGranted -> "root"
                AdbAccess.isEnabled -> "adb"
                else -> "none"
            },
            snapshot.getString("privileged_channel"),
        )

        val items = snapshot.getJSONArray("permission_health").let { array ->
            (0 until array.length()).associate { index ->
                val item = array.getJSONObject(index)
                item.getString("item") to item.getString("status")
            }
        }
        listOf(
            "background", "autostart", "overlay", "app_list", "calendar", "notification_policy",
            "location", "notification_history", "usage_access", "accessibility", "notifications", "root",
        ).forEach { id -> assertNotNull("权限健康项缺少 $id", items[id]) }
        items.values.forEach { status ->
            assertTrue("未知状态 $status", status in setOf("available", "missing", "warning", "disabled"))
        }

        val capabilities = snapshot.getJSONObject("capabilities")
        listOf("virtual_screen", "lsposed", "flashlight", "hotspot", "nfc", "night_light", "color_os")
            .forEach { key -> assertTrue("能力快照缺字段 $key", capabilities.has(key)) }
        assertTrue("这台测试机没有 adb，缺席工具必须带原因码", snapshot.getJSONObject("unavailable_tools").length() > 0)
        assertTrue(
            "缺席工具必须带可执行的原因码（设备结论不再用于全局隐藏）",
            snapshot.getJSONObject("unavailable_tools").has("ADB_IDENTITY_REQUIRED"),
        )
    }

    @Test
    fun unavailableToolsGroupRegisteredNamesByReasonAndFollowThePrivilegedChannel() {
        val withoutAdb = AgentToolCapabilities(
            adbAvailable = false,
            lsposedAvailable = false,
            accessibilityAvailable = false,
            notificationsAllowed = false,
            usageAllowed = false,
            locationAllowed = false,
            calendarReadable = false,
            calendarWritable = false,
            healthConnectGranted = false,
        )
        val grouped = AgentCapabilityStatus.unavailableTools(withoutAdb)
        val adbGated = namesFrom(grouped.optJSONArray("ADB_IDENTITY_REQUIRED"))
        assertTrue("没有 adb 时日志读取必须报原因码", "get_logcat" in adbGated)
        assertTrue("无障碍服务不在时界面动作必须报原因码", namesFrom(grouped.optJSONArray("ACCESSIBILITY_UNAVAILABLE")).isNotEmpty())
        assertTrue("没有通知使用权时必须报原因码", namesFrom(grouped.optJSONArray("NOTIFICATION_ACCESS_REQUIRED")).isNotEmpty())
        assertFalse("这份快照自己不该被判缺席", "capability_status" in allNames(grouped))

        grouped.keys().forEach { code -> assertTrue(namesFrom(grouped.optJSONArray(code)).isNotEmpty()) }
        val gated = allNames(grouped)
        gated.forEach { name ->
            assertTrue("原因码分组里出现了未注册工具 $name", name in AgentToolRequirements.toolNames)
        }
        val available = AgentToolRequirements.toolNames.filter { withoutAdb.unavailableCode(it) == null }.toSet()
        assertEquals(
            "每个已注册工具要么可用、要么恰好落在一个原因码下",
            AgentToolRequirements.toolNames,
            available + gated,
        )

        val withAdb = withoutAdb.copy(adbAvailable = true)
        val ready = AgentCapabilityStatus.unavailableTools(withAdb)
        assertTrue("开了 adb，日志读取不该再报 ADB_IDENTITY_REQUIRED", "get_logcat" !in namesFrom(ready.optJSONArray("ADB_IDENTITY_REQUIRED")))
        // adb 只是补上特权通道；缺的是用户授权的那几条仍要如实报着。
        assertTrue(namesFrom(ready.optJSONArray("ACCESSIBILITY_UNAVAILABLE")).isNotEmpty())
    }

    @Test
    fun catalogPublishesTheSnapshotInTheCoreCatalog() {
        val core = AgentToolCatalog.build(
            terminalTools = false,
            browserTools = false,
            capabilities = AgentToolCapabilities(adbAvailable = true),
        ).names()
        assertTrue("模型要能读到为什么某个工具不可用", core.contains("capability_status"))

        val full = AgentToolCatalog.build(
            terminalTools = true,
            browserTools = true,
            deviceDirectTools = true,
            capabilities = AgentToolCapabilities(adbAvailable = true),
        ).names()
        assertTrue(full.contains("capability_status"))

        val deviceOnly = JSONArray()
        AgentDeviceToolCatalog.appendTo(deviceOnly, directTools = false, sensitiveReadTools = false, sensitiveActionTools = false)
        assertFalse(
            "能力快照在核心目录，不再跟着设备组开关走：设备组关着也要能看到",
            deviceOnly.names().contains("capability_status"),
        )
    }

    private fun namesFrom(array: JSONArray?): List<String> =
        array?.let { (0 until it.length()).map { index -> it.getString(index) } }.orEmpty()

    private fun allNames(grouped: JSONObject): Set<String> =
        grouped.keys().asSequence().flatMap { namesFrom(grouped.optJSONArray(it)) }.toSet()

    private fun JSONArray.names(): List<String> =
        (0 until length()).map { getJSONObject(it).getJSONObject("function").getString("name") }
}
