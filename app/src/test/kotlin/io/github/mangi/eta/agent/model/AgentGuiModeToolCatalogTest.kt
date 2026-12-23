package io.github.mangi.eta.agent.model

import io.github.mangi.eta.agent.tool.AgentToolCapabilities
import io.github.mangi.eta.agent.runtime.AgentRuntimeRunExecutor
import io.github.mangi.eta.agent.scheduler.ScheduledTaskToolCatalog
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import io.github.mangi.eta.agent.model.catalog.AgentToolCatalog

class AgentGuiModeToolCatalogTest {
    @Test
    fun catalogPublishesTheGuiWorkingSet() {
        val names = build().names()
        // 界面任务的完整需要：看一屏、点、滑、输、按键、等、把应用交给用户、批量执行。
        val expected = setOf(
            "get_current_context", "search_apps", "launch_app", "open_uri", "observe_screen", "release_gui",
            "present_to_user", "return_to_main_screen",
            "tap", "tap_area", "tap_element", "long_press", "long_press_element",
            "swipe", "scroll", "scroll_element", "scroll_find", "set_wheel",
            "type_text", "set_clipboard", "get_clipboard", "press_key", "wait",
            "wait_for_text", "wait_for_package", "open_system_panel",
            "do_steps",
            // 界面阶段同样会遇到只有用户能拍板的分叉，提问入口不能消失。
            "ask_user",
            // 计划账只写 Eta 自己的库，与界面解耦；长任务在界面阶段也要能记进度。
            "task_plan",
        )
        assertTrue("界面工作集缺失：${expected - names}", names.containsAll(expected))
    }

    @Test
    fun catalogPublishesEveryDomainWithoutALoadingStep() {
        val names = build().names()
        // 撤掉按组加载后这些工具必须随时可见：模型不该为了用终端或网页先发一轮 load_tools。
        listOf(
            "terminal", "read_file", "write_file", "grep_files", "web_search", "browser_use",
            "memory_get", "memory_remember", "evolution_status", "skills_list",
            "alarm", "knowledge_search", "gui_function_save", "gui_function_manage",
        ).forEach { name ->
            assertTrue("$name 必须在完整目录里", name in names)
        }
        val alarmActions = build().function("alarm").getJSONObject("parameters").getJSONObject("properties")
            .getJSONObject("action").getJSONArray("enum").let { array ->
                (0 until array.length()).map { array.getString(it) }.toSet()
            }
        assertTrue("alarm 归并工具必须保留创建闹钟入口", "create_alarm" in alarmActions)
        assertTrue("目录里不能再出现按需加载入口", "load_tools" !in names)
    }

    @Test
    fun scheduledTaskManagementIsInjectedOnlyForConversations() {
        // 定时任务已按上游 4.0.0 结构改为运行时注入（scheduled_tasks），不再进基础目录；
        // 执行期必须整条撤下，否则定时任务会递归创建自己。
        fun runTools(manage: Boolean) = AgentRuntimeRunExecutor.buildRunTools(
            mcpTools = build(),
            subagentAllowed = false,
            includeHistoryTool = false,
            includeCharacterMemoryTools = false,
            includeScheduledManageTool = manage,
        ).names()
        assertTrue(
            "scheduled_tasks 必须注入常规对话目录",
            ScheduledTaskToolCatalog.TOOL_MANAGE in runTools(manage = true),
        )
        assertTrue(
            "定时任务执行期不能出现任务创建入口",
            ScheduledTaskToolCatalog.TOOL_MANAGE !in runTools(manage = false),
        )
    }

    @Test
    fun batchExecutorDeclaresItsStepContract() {
        val function = build().function(AgentGuiModeToolCatalog.DO_STEPS)
        val parameters = function.getJSONObject("parameters")
        val steps = parameters.getJSONObject("properties").getJSONObject("steps")

        assertEquals(listOf("steps"), parameters.getJSONArray("required").asStrings())
        assertEquals(AgentGuiModeToolCatalog.MAX_STEPS, steps.getInt("maxItems"))
        val item = steps.getJSONObject("items")
        val properties = item.getJSONObject("properties")
        assertEquals(listOf("action"), item.getJSONArray("required").asStrings())
        assertEquals(
            listOf("tap", "long_press", "scroll", "swipe", "type_text", "press_key", "wait"),
            properties.getJSONObject("action").getJSONArray("enum").asStrings(),
        )
        // 界面会变，序号只对某一次观察有效：说明必须把"变化后只能用 find"写死。
        assertTrue(properties.getJSONObject("find").getString("description").contains("find"))
        assertTrue(properties.getJSONObject("index").getString("description").contains("screen"))
        assertEquals(500, properties.getJSONObject("timeout_ms").getInt("minimum"))
        assertEquals(30_000, properties.getJSONObject("timeout_ms").getInt("maximum"))
        assertTrue(parameters.getJSONObject("properties").getJSONObject("stop_on_no_effect").getBoolean("default"))
    }

    private fun build(): JSONArray = AgentToolCatalog.build(
        terminalTools = true, browserTools = true, deviceDirectTools = true,
        deviceSensitiveReadTools = true, deviceSensitiveActionTools = true,
        skillGitHubDiscovery = true, skillGitHubInstall = true, memoryTools = true,
        knowledgeTools = true, evolutionTools = true,
        capabilities = AgentToolCapabilities(adbAvailable = true),
    )

    private fun JSONArray.names(): Set<String> = (0 until length()).mapTo(linkedSetOf()) {
        getJSONObject(it).getJSONObject("function").getString("name")
    }

    private fun JSONArray.function(name: String) = (0 until length())
        .map { getJSONObject(it) }
        .first { it.getJSONObject("function").getString("name") == name }
        .getJSONObject("function")

    private fun JSONArray.asStrings(): List<String> = (0 until length()).map { getString(it) }
}
