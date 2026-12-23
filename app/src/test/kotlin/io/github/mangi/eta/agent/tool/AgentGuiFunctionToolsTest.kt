package io.github.mangi.eta.agent.tool

import android.content.Context
import io.github.mangi.eta.agent.function.GuiFunctionStore
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.core.AgentLogger
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * 固化流程的两条工具走的是与其它工具同一层执行外壳：保存校验、覆盖保护、读写落盘与恢复规则
 * 都在这里验。宏工具本身会碰设备，不在此测；这里只验"不碰设备就能判定的那一半"。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AgentGuiFunctionToolsTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val context: Context get() = RuntimeEnvironment.getApplication()

    private val logger = object : AgentLogger {
        override fun debug(message: () -> String) = Unit
        override fun info(message: String) = Unit
        override fun warn(message: String) = Unit
        override fun error(message: String, throwable: Throwable?) = Unit
    }

    private lateinit var tools: AgentLocalTools

    @Before
    fun setUp() {
        val root = File(temporaryFolder.root, "functions/gui")
        tools = AgentLocalTools(
            context = context,
            logger = logger,
            guiFunctionStore = GuiFunctionStore(directory = { root }),
            rootAvailable = { false },
            privilegedAvailable = { false },
            isToolEnabled = { true },
        )
    }

    @After
    fun tearDown() {
        tools.close()
    }

    @Test
    fun savingAFlowPublishesAMacroToolName() {
        val result = save(
            name = "Open Settings",
            steps = JSONArray().put(JSONObject().put("action", "tap").put("find", "设置")),
            extra = JSONObject()
                .put("description", "打开系统设置")
                .put("target_app", "com.android.settings")
                .put("start_anchor", JSONArray().put("设置")),
        )

        assertTrue(result.getBoolean("ok"))
        val function = result.getJSONObject("function")
        assertEquals("open-settings", function.getString("id"))
        assertEquals("gui_macro_open_settings", function.getString("tool"))
        assertEquals(1, function.getInt("steps"))
        assertEquals("com.android.settings", function.getString("target_app"))
        assertEquals(1, function.getJSONArray("start_anchor").length())
        assertEquals(0, function.getInt("recovery_rules"))
        // 中文名仍以原文保存，只有工具名退化成 ascii slug。
        assertEquals("Open Settings", function.getString("name"))
    }

    @Test
    fun duplicateNamesNeedAnExplicitOverwrite() {
        save("Send Message", steps(1))
        val duplicate = save("Send Message", steps(1))
        assertEquals("FUNCTION_EXISTS", duplicate.getString("code"))

        val overwritten = save("Send Message", steps(2), JSONObject().put("overwrite", true))
        assertTrue(overwritten.getBoolean("ok"))
        assertEquals(2, overwritten.getJSONObject("function").getInt("steps"))
    }

    @Test
    fun invalidStepsAreRejectedBeforeAnythingIsWritten() {
        val invalid = save(
            name = "Broken Flow",
            steps = JSONArray().put(JSONObject().put("action", "tap")),
        )
        assertEquals("INVALID_STEP", invalid.getString("code"))
        assertTrue(invalid.getString("message").contains("find"))

        val listed = manage("list")
        assertEquals(0, listed.getJSONArray("functions").length())
    }

    @Test
    fun staleIndexIsDroppedSoReplaysRelyOnTextOnly() {
        val result = save(
            name = "Index Safety",
            steps = JSONArray().put(
                JSONObject().put("action", "tap").put("find", "确定").put("index", 7).put("expect", "已保存"),
            ),
        )
        assertTrue(result.getBoolean("ok"))

        val detail = manage("get", JSONObject().put("id", "index-safety"))
        val plan = detail.getJSONObject("function").getJSONArray("step_plan")
        assertEquals(1, plan.length())
        assertEquals("确定", plan.getJSONObject(0).getString("find"))
        assertEquals("已保存", plan.getJSONObject(0).getString("expect"))
        assertFalse(plan.getJSONObject(0).has("index"))
    }

    @Test
    fun managementListsGetsAndDeletes() {
        save("List Me", steps(1))

        val listed = manage("list")
        assertTrue(listed.getBoolean("ok"))
        assertEquals(1, listed.getJSONArray("functions").length())
        assertEquals(
            "gui_macro_list_me",
            listed.getJSONArray("functions").getJSONObject(0).getString("tool"),
        )
        assertEquals(
            "调用 gui_macro_<tool 里的 id> 即可重放。",
            listed.getString("note"),
        )

        val detail = manage("get", JSONObject().put("name", "List Me"))
        assertTrue(detail.getBoolean("ok"))
        assertEquals(1, detail.getJSONObject("function").getJSONArray("step_plan").length())

        val deleted = manage("delete", JSONObject().put("id", "list-me"))
        assertTrue(deleted.getBoolean("ok"))
        assertEquals("list-me", deleted.getString("deleted"))
        assertEquals(0, manage("list").getJSONArray("functions").length())
        assertEquals("FUNCTION_NOT_FOUND", manage("get", JSONObject().put("id", "list-me")).getString("code"))
    }

    @Test
    fun recoveryRulesAreStoredDedupedAndVisible() {
        save("Recover Me", steps(1))

        val recorded = manage("record_recovery", JSONObject().put("id", "recover-me").apply {
            put("failure_code", "TARGET_NOT_FOUND")
            put("step_index", 0)
            put("step_action", "tap")
            put("step_find", "设置")
            put("steps", JSONArray().put(JSONObject().put("action", "tap").put("find", "通用")))
        })
        assertTrue(recorded.getBoolean("ok"))
        assertEquals(1, recorded.getJSONObject("function").getInt("recovery_rules"))

        // 同一处失败再记一次：形状相同，只保留最新一条。
        val twice = manage("record_recovery", JSONObject().put("id", "recover-me").apply {
            put("failure_code", "TARGET_NOT_FOUND")
            put("step_index", 0)
            put("step_action", "tap")
            put("step_find", "设置")
            put("steps", JSONArray().put(JSONObject().put("action", "tap").put("find", "更多设置")))
        })
        assertTrue(twice.getBoolean("ok"))
        assertEquals(1, twice.getJSONObject("function").getInt("recovery_rules"))

        val detail = manage("get", JSONObject().put("id", "recover-me"))
        val recovery = detail.getJSONObject("function").getJSONArray("recovery")
        assertEquals(1, recovery.length())
        assertEquals("TARGET_NOT_FOUND", recovery.getJSONObject(0).getString("failure_code"))
        assertEquals(
            "更多设置",
            recovery.getJSONObject(0).getJSONArray("steps").getJSONObject(0).getString("find"),
        )
    }

    @Test
    fun trajectoryIsEmptyUntilARealActionSucceeds() {
        val preview = manage("trajectory")
        assertTrue(preview.getBoolean("ok"))
        assertEquals(0, preview.getInt("count"))
        assertEquals(0, preview.getJSONArray("steps").length())

        val missing = save(
            name = "No Trace",
            steps = JSONArray(),
            extra = JSONObject().put("from_trajectory", true),
        )
        assertEquals("NO_TRAJECTORY", missing.getString("code"))

        val cleared = manage("clear_trajectory")
        assertTrue(cleared.getBoolean("ok"))
        assertEquals(0, cleared.getInt("cleared"))
    }

    @Test
    fun unknownActionsAndMissingIdsAreRejected() {
        assertEquals("INVALID_ARGUMENT", manage("export").getString("code"))
        assertEquals("FUNCTION_NOT_FOUND", manage("get", JSONObject().put("id", "no-such-flow")).getString("code"))
    }

    @Test
    fun macroWithAnUnknownIdReportsNotFoundInsteadOfDispatching() {
        val result = call("gui_macro_missing_flow", JSONObject())
        assertEquals("FUNCTION_NOT_FOUND", result.getString("code"))
        assertFalse(result.getBoolean("ok"))
    }

    private fun steps(count: Int): JSONArray = JSONArray().also { array ->
        repeat(count) { index ->
            array.put(JSONObject().put("action", "tap").put("find", "步骤$index"))
        }
    }

    private fun save(name: String, steps: JSONArray, extra: JSONObject = JSONObject()): JSONObject =
        call(
            "gui_function_save",
            JSONObject(extra.toString())
                .put("name", name)
                .put("steps", steps),
        )

    private fun manage(action: String, extra: JSONObject = JSONObject()): JSONObject =
        call(
            "gui_function_manage",
            JSONObject(extra.toString()).put("action", action),
        )

    private fun call(name: String, args: JSONObject): JSONObject =
        JSONObject(
            tools.execute(
                AgentModelClient.ToolCall("call-$name", name, args.toString()),
            ).content,
        )
}
