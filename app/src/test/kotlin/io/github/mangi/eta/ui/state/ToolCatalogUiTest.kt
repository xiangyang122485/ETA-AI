package io.github.mangi.eta.ui.state

import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Document
import top.yukonga.miuix.kmp.icon.symbol.GlobalVpn
import top.yukonga.miuix.kmp.icon.symbol.Maintenance
import top.yukonga.miuix.kmp.icon.symbol.MoreConnections
import top.yukonga.miuix.kmp.icon.symbol.Search
import io.github.mangi.eta.agent.model.catalog.AgentToolCatalog
import io.github.mangi.eta.agent.tool.AgentToolCapabilities
import io.github.mangi.eta.agent.tool.RootRequirement
import io.github.mangi.eta.agent.tool.ToolAccessMap
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.overlay.toolDisplayNameResource
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.ui.components.iconForTool
import io.github.mangi.eta.ui.model.actualToolName
import io.github.mangi.eta.ui.model.projectToolGroups
import io.github.mangi.eta.ui.model.toolCardRequirement
import io.github.mangi.eta.ui.screens.mcp.collapseDescriptionPreview
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ToolCatalogUiTest {
    @Test
    fun everyRuntimeToolAndDisplayedCardHasASpecificIcon() {
        val tools = AgentToolCatalog.build(
            terminalTools = true,
            browserTools = true,
            deviceSensitiveReadTools = true,
            deviceSensitiveActionTools = true,
            skillGitHubDiscovery = true,
            skillGitHubInstall = true,
            memoryTools = true,
            capabilities = AgentToolCapabilities(adbAvailable = true, lsposedAvailable = true),
        )
        val runtimeNames = (0 until tools.length()).map {
            tools.getJSONObject(it).getJSONObject("function").getString("name")
        }
        val cardIds = buildToolsState(RuntimeEnvironment.getApplication()).groups
            .flatMap { it.tools }.map { it.id }
        (runtimeNames + cardIds).distinct().forEach { name ->
            assertNotEquals(name, MiuixIcons.Symbol.Maintenance, iconForTool(name))
        }
    }

    @Test
    fun hostedSearchNamesAndDynamicMcpNamesUseTheirToolIcons() {
        assertEquals(MiuixIcons.Symbol.Search, iconForTool("网页搜索"))
        assertEquals(iconForTool("网页搜索"), iconForTool("web_search"))
        assertEquals(MiuixIcons.Symbol.GlobalVpn, iconForTool("browser_use"))
        assertEquals(MiuixIcons.Symbol.Document, iconForTool("fetch_url"))
        assertEquals(MiuixIcons.Symbol.MoreConnections, iconForTool("mcp_server_search_012345"))
        assertEquals(MiuixIcons.Symbol.Maintenance, iconForTool("unknown_tool"))
    }

    @Test
    fun publicWebCardsHaveNamesAndStayInTheWebGroup() {
        val web = buildToolsState(RuntimeEnvironment.getApplication()).groups.first { it.id == "web" }
        assertTrue(web.tools.map { it.id }.containsAll(listOf("web_search", "fetch_url", "browser_use")))
        assertEquals(R.string.tool_web_search, toolDisplayNameResource("web_search"))
        assertEquals(R.string.tool_fetch_url, toolDisplayNameResource("fetch_url"))
    }

    @Test
    fun terminalToolsExposeSeparateLifecyclesInTheSameGroup() {
        val terminal = buildToolsState(RuntimeEnvironment.getApplication()).groups.first { it.id == "terminal" }
        assertTrue(terminal.tools.map { it.id }.containsAll(listOf("terminal", "terminal_job", "terminal_daemon")))
        assertEquals(R.string.tool_terminal_job, toolDisplayNameResource("terminal_job"))
        assertEquals(R.string.tool_terminal_daemon, toolDisplayNameResource("terminal_daemon"))
        assertEquals(R.string.tool_subagent, toolDisplayNameResource("subagent"))
        assertEquals(R.string.tool_subagent_profile, toolDisplayNameResource("subagent_profile"))
        assertEquals(R.string.tool_ui_read_pictures_ae993b, toolDisplayNameResource("read_image"))
        assertEquals(R.string.tool_ui_show_image, toolDisplayNameResource("show_image"))
    }

    @Test
    fun personalQueriesAndNativeOperationsHaveSeparateGroups() {
        val group = buildToolsState(RuntimeEnvironment.getApplication()).groups.first { it.id == "personal_data" }
        assertEquals(
            listOf("personal_search", "personal_activity", "read_credentials", "read_personal_item", "summarize_bills"),
            group.tools.map { it.id },
        )
        assertTrue(group.tools.none { it.id == "personal_context" || it.id == "create_note" })
        val operations = buildToolsState(RuntimeEnvironment.getApplication()).groups.first { it.id == "device_direct" }
        assertEquals(
            listOf("device_info", "device_control", "calendar", "alarm", "note"),
            operations.tools.map { it.id },
        )
        assertEquals(RootRequirement.REQUIRED, toolCardRequirement("read_credentials").rootRequirement)
        assertEquals(RootRequirement.REQUIRED, toolCardRequirement("note").rootRequirement)
        assertTrue(toolCardRequirement("note").colorOs)
        assertEquals(RootRequirement.REQUIRED, toolCardRequirement("search_bills").rootRequirement)
        assertTrue(toolCardRequirement("search_bills").colorOs)
    }

    @Test
    fun everyDisplayedCardHasExplicitMetadataAndKeepsItsOriginalOrder() {
        val groups = buildToolsState(RuntimeEnvironment.getApplication()).groups
        val allCards = groups.flatMap { it.tools }
        allCards.forEach { toolCardRequirement(it.id) }
        assertEquals(allCards.size, allCards.map { it.id }.distinct().size)
        assertEquals(groups, projectToolGroups(groups, true, false, false))

        val ordinaryCards = projectToolGroups(groups, false, false, false).flatMap { it.tools }
        assertTrue(ordinaryCards.isNotEmpty())
        // 这台机器能做到什么，看归属表和 ColorOS 标签；rootRequirement 那个旧标签是照着有 su 的机器写的，不作数。
        assertEquals(allCards.filter { card ->
            ToolAccessMap.visible(actualToolName(card.id), false) && !toolCardRequirement(card.id).colorOs
        }, ordinaryCards)
        // 特权通道打开了只多出一批"要一条通道"的工具；本机没有来源的那些（含 ColorOS 专属），
        // 任何档位都不该露出来——所以第四参仍按"非 ColorOS 设备"投影。
        val privilegedCards = projectToolGroups(groups, false, true, false).flatMap { it.tools }
        assertEquals(allCards.filter { card ->
            ToolAccessMap.visible(actualToolName(card.id), true) && !toolCardRequirement(card.id).colorOs
        }, privilegedCards)
        assertTrue(privilegedCards.size > ordinaryCards.size)
        assertTrue(privilegedCards.map { it.id }.containsAll(ordinaryCards.map { it.id }))
        // wifi_credentials 现在有真通道（uid 2000 的特权接口），开通道就该露出来；
        // 健康摘要已改走 App 内的 Health Connect（用户授权，不需要 adb），两个档位都在，是否可用由运行时能力表决定。
        assertTrue(privilegedCards.any { it.id == "wifi_credentials" })
        assertTrue(privilegedCards.any { it.id == "get_health_summary" })
        assertTrue(ordinaryCards.any { it.id == "get_health_summary" })
        assertTrue(privilegedCards.any { ToolAccessMap.privilegedRequired(it.id) })
    }

    @Test
    fun disabledToolsAreOmittedFromModelCatalogAndPersistInPrefs() {
        val context = RuntimeEnvironment.getApplication()
        Prefs.initLocal(context)
        Prefs.setToolsEnabled(listOf("read_sms_code", "tap_area"), false)
        assertFalse(Prefs.isToolEnabled("read_sms_code"))
        assertFalse(Prefs.isToolEnabled("tap"))
        assertFalse(Prefs.isToolEnabled("tap_area"))
        assertTrue(Prefs.isToolEnabled("list_alarms"))

        val tools = AgentToolCatalog.build(
            terminalTools = true,
            browserTools = true,
            deviceDirectTools = true,
            deviceSensitiveReadTools = true,
            deviceSensitiveActionTools = true,
            // fork 的特权通道只认 adb（root 入口已关），能力齐全要显式打开它。
            capabilities = AgentToolCapabilities(rootAvailable = true, lsposedAvailable = true, adbAvailable = true),
            disabledTools = Prefs.disabledTools(),
        )
        val names = (0 until tools.length()).map {
            tools.getJSONObject(it).getJSONObject("function").getString("name")
        }.toSet()
        assertFalse("read_credentials" in names)
        assertFalse("read_sms_code" in names)
        assertFalse("tap" in names)
        assertFalse("tap_area" in names)
        assertTrue("alarm" in names)
        assertTrue("tap_element" in names)

        Prefs.setToolsEnabled(listOf("read_credentials", "tap_area"), true)
        assertTrue(Prefs.isToolEnabled("read_credentials"))
        assertTrue(Prefs.isToolEnabled("read_sms_code"))
        assertTrue(Prefs.isToolEnabled("tap"))
    }

    @Test
    fun mcpDescriptionPreviewCollapsesHeadingsAndBulletLines() {
        val raw = """
            # Search Tool
            - First capability
            * Second capability
        """.trimIndent()
        assertEquals(
            "Search Tool · First capability · Second capability",
            collapseDescriptionPreview(raw),
        )
    }
}
