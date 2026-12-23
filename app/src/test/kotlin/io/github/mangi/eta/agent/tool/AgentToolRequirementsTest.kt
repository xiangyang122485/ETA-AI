package io.github.mangi.eta.agent.tool

import io.github.mangi.eta.agent.imagegen.ImageGenToolCatalog
import io.github.mangi.eta.agent.model.catalog.AgentToolCatalog
import io.github.mangi.eta.agent.roleplay.CharacterMemoryTools
import io.github.mangi.eta.agent.terminal.ExecutionIdentity
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentToolRequirementsTest {
    @Test
    fun everyRegisteredToolHasExactlyOneRequirement() {
        val tools = catalog(privileged = true)
            .also { CharacterMemoryTools.appendSchemas(it) }
            .also { ImageGenToolCatalog.appendTo(it) }
        val executionOnly = setOf("input_text", "replace_text", "clear_text", "paste_text")
        // 设备结论不再用于提前撤工具（2026-11-22 起）；这里保留可用的差集计算，
        // 隐藏只由"特权通道没开"这一条产生。
        val hiddenOnThisDevice = AgentToolRequirements.toolNames.filterNot { ToolAccessMap.visible(it, true) }.toSet()
        assertEquals(AgentToolRequirements.toolNames - executionOnly - hiddenOnThisDevice, tools.names())
        executionOnly.forEach { name -> assertFalse("$name 仅保留执行兼容，不再向模型暴露", name in tools.names()) }
        assertEquals(tools.length(), tools.names().size)
        assertFalse(tools.toString().contains("rootRequirement"))
    }

    @Test
    fun ordinaryCatalogDoesNotExposeCharacterMemoryTools() {
        assertTrue(catalog(privileged = true).names().none { it in CharacterMemoryTools.NAMES })
        assertTrue(catalog(privileged = true).names().none { it in ImageGenToolCatalog.names })
    }

    @Test
    fun unknownToolCannotEnterTheModelCatalog() {
        val unknown = JSONArray().put(JSONObject().put("function", JSONObject().put("name", "new_tool")))
        assertThrows(IllegalArgumentException::class.java) {
            AgentToolRequirements.project(unknown, privilegedAvailable = true)
        }
    }

    @Test
    fun projectionWithoutPrivilegedChannelDropsPrivilegedToolsAndNarrowsMixedSchemas() {
        val original = catalog(privileged = true)
        val projected = AgentToolRequirements.project(original, privilegedAvailable = false)
        assertTrue(ToolAccessMap.privilegedReady.isNotEmpty())
        assertTrue(ToolAccessMap.privilegedReady.none { it in projected.names() })
        assertTrue(setOf("terminal", "terminal_job", "terminal_daemon", "read_file", "read_image", "read_media_frames", "observe_screen", "browser_use").all {
            it in projected.names()
        })
        assertEquals("[\"user\"]", projected.properties("terminal").getJSONObject("identity").getJSONArray("enum").toString())
        assertEquals("[\"user\",\"adb\"]", original.properties("terminal").getJSONObject("identity").getJSONArray("enum").toString())
        assertFalse(projected.properties("press_key").getJSONObject("button").getJSONArray("enum").toString().contains("PASTE"))
        assertFalse(projected.toString().contains("/data/local/tmp/eta"))
        assertFalse(projected.properties("read_image").getJSONObject("path").toString().contains("Root"))
        // 抽帧与读图同一条落地路由：没有特权通道时，说明里不许留着"由 adb 读取"这种承诺。
        assertFalse(projected.properties("read_media_frames").getJSONObject("path").toString().contains("adb"))
        assertFalse(projected.properties("read_media_frames").getJSONObject("path").toString().contains("Root"))
    }

    @Test
    fun ordinaryAuthorizationIsIndependentFromPrivilegeAndForegroundIntentsDoNotNeedAccessibility() {
        val restricted = AgentToolCapabilities(
            accessibilityAvailable = false,
            notificationsAllowed = false, usageAllowed = false, locationAllowed = false, colorOs = false,
        )
        val names = restricted.project(catalog(privileged = false)).names()
        assertTrue(setOf("launch_app", "open_uri", "terminal", "browser_use").all { it in names })
        assertTrue(setOf("observe_screen", "wait_for_text", "wait_for_package", "recent_notifications", "app_usage_summary", "get_current_location").none { it in names })
        // 别名与正式名同一条来源：vivo 的便签走它自己的本地接口，ColorOS 那个别名指向同一份数据，
        // 所以两者的原因码必须一致，而且看的是用户给没给令牌，与有没有特权通道无关。
        assertEquals("NOTES_CLI_ACCESS_REQUIRED", restricted.unavailableCode("search_coloros_notes"))
        assertEquals("NOTES_CLI_ACCESS_REQUIRED",
            AgentToolCapabilities(adbAvailable = true, colorOs = false).unavailableCode("search_coloros_notes"))
        assertEquals("NOTIFICATION_ACCESS_REQUIRED", restricted.unavailableCode("recent_notifications"))
        assertEquals(null, restricted.copy(notificationsAllowed = true).unavailableCode("recent_notifications"))
        assertEquals(null, restricted.copy(notificationsAllowed = true).unavailableCode("search_personal_orders"))
        assertEquals(null, restricted.copy(accessibilityAvailable = true).unavailableCode("observe_screen"))
        assertEquals(null, restricted.copy(accessibilityRecoveryAvailable = true).unavailableCode("observe_screen"))
    }

    @Test
    fun healthSummaryNeedsTheHealthConnectGrantRatherThanAnAdbChannel() {
        // 本机 healthconnect.db 读不到；健康摘要是否可用只取决于用户给没给 Health Connect 授权，与 adb 无关。
        assertEquals(
            "HEALTH_CONNECT_PERMISSION_REQUIRED",
            AgentToolCapabilities(adbAvailable = false, healthConnectGranted = false).unavailableCode("get_health_summary"),
        )
        assertNull(AgentToolCapabilities(adbAvailable = false, healthConnectGranted = true).unavailableCode("get_health_summary"))
        // 开了 adb 也不能替代用户授权：两条通道互不相干。
        assertEquals(
            "HEALTH_CONNECT_PERMISSION_REQUIRED",
            AgentToolCapabilities(adbAvailable = true, healthConnectGranted = false).unavailableCode("get_health_summary"),
        )
    }

    @Test
    fun notesToolsFollowTheUserSuppliedCliTokenRatherThanAPrivilegedChannel() {
        // 便签的读/搜/建在 vivo 上走笔记 App 自带的本地 HTTP 服务：那是普通 App 身份的一次本机请求，
        // 差的是用户在便签里生成的令牌，不是一条通道——所以开了 adb 也不该露出来，填了令牌才该露出来。
        val notesTools = listOf("search_notes", "search_coloros_notes", "read_note", "create_note")
        val vivoWithoutToken = AgentToolCapabilities(adbAvailable = true, colorOs = false)
        val vivoWithToken = vivoWithoutToken.copy(notesCliConfigured = true)
        notesTools.forEach { name ->
            assertEquals("$name 不该在没有令牌时摆给模型", "NOTES_CLI_ACCESS_REQUIRED", vivoWithoutToken.unavailableCode(name))
            assertNull("$name 填了令牌就该可用", vivoWithToken.unavailableCode(name))
        }
        // 删除：本地接口的端点表里就没有 DELETE，填了令牌也不许露出来，不能拿"移到回收站"糊过去。
        // 删除：便签的本地接口没有 DELETE 端点，但工具本身不按 ColorOS 判死——vivo 走自己的
        // 本地 CLI（普通身份 + 用户令牌），执行时再由结果给准确原因。
        assertNull(vivoWithToken.unavailableCode("delete_note"))
        // ColorOS 那侧有它自己的 provider 路，不能因为 vivo 缺令牌把它一起削掉。
        notesTools.forEach { name -> assertNull(AgentToolCapabilities(adbAvailable = true).unavailableCode(name)) }
        // 撤掉令牌 = 这几条立刻从模型面前消失。
        val original = catalog(privileged = true)
        assertTrue(original.names().contains("search_notes"))
        assertFalse(vivoWithoutToken.project(original).names().contains("search_notes"))
    }

    @Test
    fun privilegedToolsAndPrivilegedKeysAreDeniedWithoutAdbChannel() {
        assertEquals("ADB_IDENTITY_REQUIRED",
            AgentToolRequirements.privilegedUnavailableCode("press_key", JSONObject().put("button", "PASTE"), false))
        assertEquals("ADB_IDENTITY_REQUIRED",
            AgentToolRequirements.privilegedUnavailableCode("set_setting", JSONObject(), false))
        assertNull(AgentToolRequirements.privilegedUnavailableCode("set_setting", JSONObject(), true))
        assertNull(AgentToolRequirements.privilegedUnavailableCode("terminal", JSONObject(), false))
        // 没有 root 授权时，旧会话还写着 identity=root 要在动手前拒掉并指路 adb。
        assertEquals("ROOT_IDENTITY_CLOSED", AgentToolRequirements.privilegedUnavailableCode(
            "terminal", JSONObject().put("identity", "ROOT"), true))
        assertEquals("ROOT_IDENTITY_CLOSED", AgentToolRequirements.privilegedUnavailableCode(
            "read_file", JSONObject().put("identity", "root"), false))
    }

    @Test
    fun personalIndexSourcesStayVisibleSoOtherDevicesCanUseThem() {
        // 这些来源在 vivo 上找不到，但 ColorOS 上有；不能拿本机实测结果在编译期把它们永远撤下。
        listOf("search_bills", "search_coloros_memories", "read_personal_item", "search_system_memories").forEach { name ->
            assertNull(AgentToolCapabilities(adbAvailable = false).unavailableCode(name))
        }
    }

    @Test
    fun rootIdentityFollowsTheActualRootGrant() {
        assertEquals(
            setOf(ExecutionIdentity.USER, ExecutionIdentity.ADB),
            AgentToolRequirements.availableIdentities(true, rootAvailable = false),
        )
        assertEquals(
            setOf(ExecutionIdentity.USER),
            AgentToolRequirements.availableIdentities(false, rootAvailable = false),
        )
        assertEquals(
            setOf(ExecutionIdentity.USER, ExecutionIdentity.ROOT, ExecutionIdentity.ADB),
            AgentToolRequirements.availableIdentities(true, rootAvailable = true),
        )
        assertEquals(
            setOf(ExecutionIdentity.USER, ExecutionIdentity.ROOT),
            AgentToolRequirements.availableIdentities(false, rootAvailable = true),
        )
        // 有 root 时 identity=root 直接放行，走官方那条 su 链路。
        assertNull(AgentToolRequirements.privilegedUnavailableCode(
            "terminal", JSONObject().put("identity", "root"), privilegedAvailable = true, rootAvailable = true))
    }

    private fun catalog(privileged: Boolean) = AgentToolCatalog.build(
        terminalTools = true, browserTools = true, deviceDirectTools = true,
        deviceSensitiveReadTools = true, deviceSensitiveActionTools = true,
        skillGitHubDiscovery = true, skillGitHubInstall = true, memoryTools = true,
        knowledgeTools = true,
        cloudDriveTools = true,
        // 这两档是"用户给没给凭据"，不是设备能力；本测试测的是注册表与目录投影的边界，
        // 所以按已授权取快照，凭据档单独在下面几组用例里测。
        capabilities = AgentToolCapabilities(
            adbAvailable = privileged,
            notesCliConfigured = true,
            healthConnectGranted = true,
            cloudDrives = setOf("115", "123"),
        ),
        // 注册表是发布边界：进化工具与其余能力一样必须在"全开"快照里露出来，才谈得上逐条对账。
        evolutionTools = true,
    )

    @Test
    fun adbIdentityIsOnlyAdvertisedForSingleCommandsAndOnlyWhenSwitchedOn() {
        fun enumOf(privileged: Boolean, tool: String): String =
            catalog(privileged = privileged).properties(tool).getJSONObject("identity").getJSONArray("enum").toString()

        assertEquals("[\"user\",\"adb\"]", enumOf(privileged = true, tool = "terminal"))
        assertEquals("[\"user\",\"adb\"]", enumOf(privileged = true, tool = "read_file"))
        // 后台任务与守护服务由本地进程承载，即使 adb 已开启也不能声明它。
        assertEquals("[\"user\"]", enumOf(privileged = true, tool = "terminal_job"))
        assertEquals("[\"user\"]", enumOf(privileged = true, tool = "terminal_daemon"))
        // 未开启时模型看不到 adb，也不应在说明里读到 adb 工作区路径。
        assertEquals("[\"user\"]", enumOf(privileged = false, tool = "terminal"))
        assertFalse(catalog(privileged = false).toString().contains("eta-adb"))
    }

    private fun JSONArray.names(): Set<String> = (0 until length()).mapTo(linkedSetOf()) {
        getJSONObject(it).getJSONObject("function").getString("name")
    }

    private fun JSONArray.properties(name: String): JSONObject = (0 until length())
        .map { getJSONObject(it).getJSONObject("function") }
        .single { it.getString("name") == name }.getJSONObject("parameters").getJSONObject("properties")
}
