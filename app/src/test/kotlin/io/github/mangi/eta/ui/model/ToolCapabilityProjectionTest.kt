package io.github.mangi.eta.ui.model

import io.github.mangi.eta.agent.tool.AgentToolCapabilities
import io.github.mangi.eta.agent.tool.AgentToolRequirements
import io.github.mangi.eta.agent.tool.RootRequirement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolCapabilityProjectionTest {
    private fun card(id: String) = ToolItemUi(id, id, id)

    @Test fun currentDeviceKeepsAppIdentityToolsAndHidesToolsWithoutAChannel() {
        val groups = listOf(ToolGroupUi("device", "设备",
            listOf(card("terminal"), card("set_setting"), card("wifi_credentials"), card("observe_screen"))))
        // 没有特权通道时，"要一条通道"的工具（set_setting、wifi_credentials）先藏起来。
        assertEquals(listOf("terminal", "observe_screen"),
            projectToolGroups(groups, false, false, true).single().tools.map { it.id })
        // adb 开着就够了：两条标签写的是"必须 root"，但实测 settings put 和特权网络接口走 shell 都能成。
        assertEquals(listOf("terminal", "set_setting", "wifi_credentials", "observe_screen"),
            projectToolGroups(groups, false, true, true).single().tools.map { it.id })
        // 通道状态不改变卡片本身：查看全部时原样返回。
        assertEquals(groups, projectToolGroups(groups, true, false, true))
    }

    @Test fun viewingAllDoesNotMutateSourceOrChangeToolOrder() {
        val groups = listOf(ToolGroupUi("root", "增强", listOf(card("wifi_credentials"))))
        assertTrue(projectToolGroups(groups, false, false, false).isEmpty())
        assertEquals(groups, projectToolGroups(groups, true, false, false))
        assertTrue(projectToolGroups(groups, false, false, false).isEmpty())
    }

    @Test fun browserCardsReferToTheRealBrowserTool() {
        listOf("browser_use", "browser_read", "browser_interact", "browser_screenshot").forEach { id ->
            assertEquals("browser_use", actualToolName(id))
            assertEquals(AgentToolRequirements.find("browser_use"), toolCardRequirement(id))
        }
    }

    @Test fun ordinaryPermissionsDoNotHideDiscoverableTools() {
        assertTrue(visibleOnCurrentDevice("observe_screen", false, false))
        assertTrue(visibleOnCurrentDevice("search_notification_history", false, false))
        // 读通知历史靠的是应用自己的监听权限，不是特权通道：adb 关掉时它照样该露出来。
        assertTrue(visibleOnCurrentDevice("recent_notifications", false, false))
        assertEquals(RootRequirement.PARTIAL, toolCardRequirement("terminal").rootRequirement)
        assertFalse(visibleOnCurrentDevice("search_coloros_memories", true, false))
    }

    @Test fun missingOrdinaryPermissionOpensPermissionsBeforePartialPrivilegedBenefits() {
        val capabilities = AgentToolCapabilities(adbAvailable = false, notificationsAllowed = false)
        assertEquals(AgentToolsAction.OpenPermissions, toolCardAction("recent_notifications", capabilities))
        assertEquals(AgentToolsAction.OpenEnhancements, toolCardAction("terminal", capabilities))
        assertEquals(AgentToolsAction.OpenBrowser, toolCardAction("browser_read", capabilities))
        assertEquals(AgentToolsAction.OpenWebToolsSettings, toolCardAction("web_search", capabilities))
        assertEquals(AgentToolsAction.OpenWebToolsSettings, toolCardAction("fetch_url", capabilities))
        // 特权通道开着也补不上"本机没有这个来源"：说明卡仍然指向增强页，说清它为什么不能用。
        assertEquals(AgentToolsAction.OpenEnhancements,
            toolCardAction("search_coloros_memories", capabilities.copy(adbAvailable = true, colorOs = false)))
    }

    @Test(expected = IllegalArgumentException::class)
    fun unknownCardCannotSilentlyAcquireCapabilityDefaults() {
        toolCardRequirement("unknown")
    }
}
