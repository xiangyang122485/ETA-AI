package io.github.mangi.eta.agent.model

import io.github.mangi.eta.agent.function.GuiFunction
import io.github.mangi.eta.agent.function.GuiFunctionSteps
import io.github.mangi.eta.agent.function.GuiFunctionStore
import io.github.mangi.eta.agent.tool.AgentToolCapabilities
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import io.github.mangi.eta.agent.model.catalog.AgentToolCatalog

/**
 * 固化流程的模型侧形状：保存/管理两条入口的形状与 do_steps 一致，
 * 每个已保存流程各占一条 `gui_macro_<id>` 工具，说明里带成功率与恢复规则数。
 */
class AgentGuiFunctionToolCatalogTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun everySavedFunctionBecomesAMacroTool() {
        val store = GuiFunctionStore(directory = { File(temporaryFolder.root, "gui") })
        store.save(sampleFunction("open-settings", "Open settings"))
        store.save(sampleFunction("send-message", "Send message"))

        val macros = AgentGuiFunctionToolCatalog.macroTools(store)
        assertEquals(2, macros.length())
        val functions = (0 until macros.length()).map { macros.getJSONObject(it).getJSONObject("function") }
        assertEquals(
            setOf("gui_macro_open_settings", "gui_macro_send_message"),
            functions.map { it.getString("name") }.toSet(),
        )
        val openSettings = functions.single { it.getString("name") == "gui_macro_open_settings" }
        val description = openSettings.getString("description")
        assertTrue(description.contains("Open settings"))
        assertTrue(description.contains("Past successes 0/0"))
        assertTrue(description.contains("1 recovery rules learned"))
        assertTrue(description.contains("设置"))
        val parameters = openSettings.getJSONObject("parameters")
        assertTrue(parameters.getJSONObject("properties").has("skip_anchor"))
        assertFalse(parameters.getBoolean("additionalProperties"))
    }

    @Test
    fun saveAndManageShareTheDoStepsStepContract() {
        val catalog = AgentToolCatalog.build(
            terminalTools = true,
            browserTools = true,
            capabilities = AgentToolCapabilities(adbAvailable = true),
        )
        val full = catalog.names()
        assertTrue(AgentGuiFunctionToolCatalog.SAVE in full)
        assertTrue(AgentGuiFunctionToolCatalog.MANAGE in full)

        val save = function(catalog, AgentGuiFunctionToolCatalog.SAVE)
        val parameters = save.getJSONObject("parameters")
        assertEquals(listOf("name"), parameters.getJSONArray("required").asStrings())
        val steps = parameters.getJSONObject("properties").getJSONObject("steps")
        assertEquals(GuiFunctionSteps.MAX_STEPS, steps.getInt("maxItems"))
        assertEquals(
            listOf("tap", "long_press", "scroll", "swipe", "type_text", "press_key", "wait"),
            steps.getJSONObject("items").getJSONObject("properties")
                .getJSONObject("action").getJSONArray("enum").asStrings(),
        )
        assertTrue(parameters.getJSONObject("properties").has("from_trajectory"))

        val manage = function(catalog, AgentGuiFunctionToolCatalog.MANAGE)
        val actions = manage.getJSONObject("parameters").getJSONObject("properties")
            .getJSONObject("action").getJSONArray("enum").asStrings()
        assertEquals(
            listOf("list", "get", "delete", "record_recovery", "trajectory", "clear_trajectory"),
            actions,
        )
        val recoverySteps = manage.getJSONObject("parameters").getJSONObject("properties")
            .getJSONObject("steps")
        assertEquals(GuiFunctionSteps.MAX_RECOVERY_STEPS, recoverySteps.getInt("maxItems"))
    }

    @Test
    fun macroToolsAreAlwaysInTheCatalog() {
        val names = AgentToolCatalog.build(
            terminalTools = true,
            browserTools = true,
            capabilities = AgentToolCapabilities(adbAvailable = true),
        ).names()
        // 撤掉按组加载后宏的保存与管理随时可用；具体宏仍以动态工具追加，不受这里影响。
        assertTrue(AgentGuiFunctionToolCatalog.SAVE in names)
        assertTrue(AgentGuiFunctionToolCatalog.MANAGE in names)
    }

    private fun sampleFunction(id: String, name: String): GuiFunction = GuiFunction(
        id = id,
        name = name,
        description = "打开设置并进入搜索",
        targetApp = "com.android.settings",
        startAnchor = listOf("设置"),
        steps = GuiFunctionSteps.sanitize(
            JSONArray().put(JSONObject().put("action", "tap").put("find", "搜索")),
        ).steps,
        recovery = listOf(
            io.github.mangi.eta.agent.function.GuiRecoveryRule(
                failureCode = "TARGET_NOT_FOUND",
                stepIndex = 0,
                stepAction = "tap",
                stepFind = "搜索",
                steps = GuiFunctionSteps.sanitize(
                    JSONArray().put(JSONObject().put("action", "press_key").put("button", "BACK")),
                ).steps,
                learnedAt = 1L,
            ),
        ),
        createdAt = 1L,
        updatedAt = 1L,
        runs = 0,
        successes = 0,
        lastFailure = "",
    )

    private fun JSONArray.names(): Set<String> = (0 until length()).mapTo(linkedSetOf()) {
        getJSONObject(it).getJSONObject("function").getString("name")
    }

    private fun function(tools: JSONArray, name: String): JSONObject =
        (0 until tools.length())
            .map { tools.getJSONObject(it).getJSONObject("function") }
            .single { it.getString("name") == name }

    private fun JSONArray.asStrings(): List<String> = (0 until length()).map(::getString)
}
