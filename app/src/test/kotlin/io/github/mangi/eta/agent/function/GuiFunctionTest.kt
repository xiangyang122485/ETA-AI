package io.github.mangi.eta.agent.function

import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 固化流程的持久化与清洗：什么能存、什么必须拦下、重放时靠什么定位。
 */
class GuiFunctionTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun idsBecomeToolNamesAndSurviveARoundTrip() {
        assertEquals("open-settings", GuiFunctionStore.slugify("Open Settings"))
        // 中文名在工具名里没有位置：退化成时间戳兜底，不丢流程本身。
        assertTrue(GuiFunctionStore.slugify("打开设置").startsWith("fn-"))
        assertEquals("gui_macro_open_settings", GuiFunctionStore.toolNameOf("open-settings"))
        assertEquals("open-settings", GuiFunctionStore.idOfToolName("gui_macro_open_settings"))
        assertNull(GuiFunctionStore.idOfToolName("do_steps"))
        assertNull(GuiFunctionStore.idOfToolName("gui_macro_"))
        // toolNameOf 把 '-' 换成 '_'，所以 "bad__id" 反解成 "bad--id" 不是合法 id。
        assertNull(GuiFunctionStore.idOfToolName("gui_macro_bad__id"))
    }

    @Test
    fun stepsLoseTheirIndexAndKeepTheDurableFacts() {
        val raw = JSONArray()
            .put(
                JSONObject()
                    .put("action", "tap")
                    .put("index", 7)
                    .put("find", "下一步")
                    .put("expect", "确认订单")
                    .put("timeout_ms", 99_999),
            )
            .put(JSONObject().put("action", "type_text").put("find", "搜索").put("text", "咖啡"))
            .put(
                JSONObject()
                    .put("action", "swipe")
                    .put("x1", 100).put("y1", 900).put("x2", 100).put("y2", 200)
                    .put("coordinate_space", "screen"),
            )
        val sanitized = GuiFunctionSteps.sanitize(raw)
        assertNull(sanitized.error)
        assertEquals(3, sanitized.steps.size)
        val tap = sanitized.steps[0]
        assertFalse("序号不能跨观察重放", tap.has("index"))
        assertEquals("下一步", tap.getString("find"))
        assertEquals("确认订单", tap.getString("expect"))
        assertEquals(30_000, tap.getInt("timeout_ms"))
        assertEquals(100, sanitized.steps[2].getInt("x1"))
        // 拖拽没有坐标口径就不知道点在哪个空间，必须拦下而不是猜一个。
        val unreachableSwipe = GuiFunctionSteps.sanitize(
            JSONArray().put(
                JSONObject().put("action", "swipe").put("x1", 1).put("y1", 2).put("x2", 3).put("y2", 4),
            ),
        )
        assertEquals(0, unreachableSwipe.steps.size)
        assertTrue(unreachableSwipe.error!!.contains("coordinate_space"))
    }

    @Test
    fun invalidStepsAreRejectedBeforeTheyCanBeSaved() {
        assertNotNull(
            GuiFunctionSteps.sanitize(JSONArray().put(JSONObject().put("action", "tap"))).error,
        )
        assertNotNull(
            GuiFunctionSteps.sanitize(
                JSONArray().put(JSONObject().put("action", "type_text").put("find", "输入框")),
            ).error,
        )
        assertNotNull(
            GuiFunctionSteps.sanitize(JSONArray().put(JSONObject().put("action", "press_key"))).error,
        )
        assertNotNull(
            GuiFunctionSteps.sanitize(JSONArray().put(JSONObject().put("action", "explode"))).error,
        )
        assertEquals(0, GuiFunctionSteps.sanitize(JSONArray()).steps.size)
        assertNotNull(GuiFunctionSteps.sanitize(JSONArray(), maxSteps = 0).error)
    }

    @Test
    fun savedFunctionRoundTripsThroughJson() {
        val function = sampleFunction()
        val decoded = GuiFunction.fromJson(function.toJson())
        assertNotNull(decoded)
        decoded!!
        assertEquals(function.id, decoded.id)
        assertEquals(function.targetApp, decoded.targetApp)
        assertEquals(function.startAnchor, decoded.startAnchor)
        assertEquals(function.steps.size, decoded.steps.size)
        assertEquals("打开设置", decoded.steps[0].getString("find"))
        assertEquals(1, decoded.recovery.size)
        assertEquals("TARGET_NOT_FOUND", decoded.recovery[0].failureCode)
        assertEquals(2, decoded.recovery[0].steps.size)
    }

    @Test
    fun malformedJsonIsRejectedInsteadOfCrashingTheListing() {
        val json = sampleFunction().toJson().put("id", "../evil")
        assertNull(GuiFunction.fromJson(json))
        val emptySteps = sampleFunction().toJson().put("steps", JSONArray())
        assertNull(GuiFunction.fromJson(emptySteps))
    }

    @Test
    fun storePersistsRunsAndLearnedRecoveryRules() {
        val dir = File(temporaryFolder.root, "functions/gui")
        val store = GuiFunctionStore(directory = { dir }, clock = { 1_000L })
        store.save(sampleFunction())

        assertEquals(1, store.list().size)
        val recorded = store.recordRun("open-settings", success = true)!!
        assertEquals(1, recorded.runs)
        assertEquals(1, recorded.successes)

        val rule = GuiRecoveryRule(
            failureCode = "NO_EFFECT",
            stepIndex = 0,
            stepAction = "tap",
            stepFind = "设置",
            steps = listOf(JSONObject().put("action", "press_key").put("button", "BACK")),
            learnedAt = 2_000L,
        )
        val learned = store.addRecoveryRule("open-settings", rule)!!
        assertEquals(2, learned.recovery.size)
        // 同一形状再学一次只替换，不叠加。
        assertEquals(2, store.addRecoveryRule("open-settings", rule)!!.recovery.size)
        assertTrue(store.delete("open-settings"))
        assertEquals(0, store.list().size)
    }

    @Test
    fun storeSkipsBrokenFilesAndTrajectoryOnlyKeepsWhatWasRecorded() {
        val dir = File(temporaryFolder.root, "functions/gui").also { it.mkdirs() }
        File(dir, "broken.json").writeText("{not json")
        File(dir, "BAD NAME.json").writeText("{}")
        val store = GuiFunctionStore(directory = { dir }, clock = { 1_000L })
        assertEquals(0, store.list().size)

        val recorder = GuiTrajectoryRecorder(maxSteps = 3)
        repeat(4) { index ->
            recorder.record(
                JSONObject().put("action", "tap").put("find", "目标$index"),
                "com.example.app",
            )
        }
        recorder.record(JSONObject().put("action", "tap").put("find", "另一屏"), "com.other.app")
        val snapshot = recorder.snapshot()
        // 环形缓冲只留最后 3 步：目标0 已被挤掉。
        assertEquals(3, snapshot.steps.size)
        assertEquals("目标2", snapshot.steps.first().getString("find"))
        assertEquals("另一屏", snapshot.steps.last().getString("find"))
        // 轨迹记的是第一段所属应用：保存成函数时 target_app 默认取它。
        assertEquals("com.example.app", snapshot.packageName)
        recorder.clear()
        assertEquals(0, recorder.size())
    }

    @Test
    fun startAnchorIsPickedFromTheFirstScreenOnly() {
        val recorder = GuiTrajectoryRecorder()
        recorder.record(
            JSONObject().put("action", "tap").put("find", "设置"),
            "com.example.app",
            anchor = listOf("首页", "首页", " 推荐 "),
        )
        // 第二步之后界面已经变了：再给锚也不能覆盖起点。
        recorder.record(
            JSONObject().put("action", "tap").put("find", "通用"),
            "com.example.app",
            anchor = listOf("设置"),
        )
        val snapshot = recorder.snapshot()
        assertEquals(listOf("首页", "推荐"), snapshot.anchor)
        recorder.clear()
        assertTrue(recorder.snapshot().anchor.isEmpty())
    }

    @Test
    fun startAnchorCandidatesSkipSystemBarsPasswordsAndNoise() {
        val picked = GuiStartAnchors.pick(
            listOf(
                GuiStartAnchors.Candidate("17:31", ownWindow = false, password = false),
                GuiStartAnchors.Candidate("5G", ownWindow = false, password = false),
                GuiStartAnchors.Candidate("设置", ownWindow = true, password = false),
                GuiStartAnchors.Candidate("12345", ownWindow = true, password = false),
                GuiStartAnchors.Candidate("••••", ownWindow = true, password = true),
                GuiStartAnchors.Candidate("  网络与互联网  ", ownWindow = true, password = false),
                GuiStartAnchors.Candidate("设置", ownWindow = true, password = false),
                GuiStartAnchors.Candidate("已连接的设备", ownWindow = true, password = false),
                GuiStartAnchors.Candidate("应用", ownWindow = true, password = false),
            ),
        )
        // 状态栏的时钟与纯数字进不了锚；重复项只留一次；最多取 3 条。
        assertEquals(listOf("设置", "网络与互联网", "已连接的设备"), picked)
    }

    @Test
    fun recoveryRuleMatchesTheFailureItWasLearnedFrom() {
        val rule = GuiRecoveryRule(
            failureCode = "TARGET_NOT_FOUND",
            stepIndex = 2,
            stepAction = "tap",
            stepFind = "提交",
            steps = listOf(JSONObject().put("action", "tap").put("find", "关闭")),
            learnedAt = 0L,
        )
        assertTrue(rule.matches("TARGET_NOT_FOUND", 2, "tap", "提交订单"))
        assertFalse(rule.matches("NO_EFFECT", 2, "tap", "提交订单"))
        assertFalse(rule.matches("TARGET_NOT_FOUND", 3, "tap", "提交订单"))
        assertFalse(rule.matches("TARGET_NOT_FOUND", 2, "scroll", "提交订单"))
        assertFalse(rule.matches("TARGET_NOT_FOUND", 2, "tap", "别的目标"))
        val wildcard = rule.copy(failureCode = "*", stepIndex = -1, stepAction = "", stepFind = "")
        assertTrue(wildcard.matches("EXPECT_TIMEOUT", 5, "type_text", "任意目标"))
    }

    private fun sampleFunction(): GuiFunction = GuiFunction(
        id = "open-settings",
        name = "Open settings",
        description = "打开设置并进入搜索",
        targetApp = "com.android.settings",
        startAnchor = listOf("设置"),
        steps = GuiFunctionSteps.sanitize(
            JSONArray()
                .put(JSONObject().put("action", "tap").put("find", "打开设置"))
                .put(JSONObject().put("action", "tap").put("find", "搜索")),
        ).steps,
        recovery = listOf(
            GuiRecoveryRule(
                failureCode = "TARGET_NOT_FOUND",
                stepIndex = 0,
                stepAction = "tap",
                stepFind = "打开设置",
                steps = GuiFunctionSteps.sanitize(
                    JSONArray()
                        .put(JSONObject().put("action", "tap").put("find", "关闭"))
                        .put(JSONObject().put("action", "tap").put("find", "打开设置")),
                ).steps,
                learnedAt = 1_000L,
            ),
        ),
        createdAt = 1_000L,
        updatedAt = 1_000L,
        runs = 0,
        successes = 0,
        lastFailure = "",
    )
}
