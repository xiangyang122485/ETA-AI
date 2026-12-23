package io.github.mangi.eta.agent.tool

import android.content.Context
import io.github.mangi.eta.agent.display.VirtualScreenCoordinator
import io.github.mangi.eta.agent.device.ShellDeviceController
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.model.AgentScreenObservationContract
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.agent.runtime.GuiControlCoordinator
import io.github.mangi.eta.core.AgentLogger
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * 屏间迁移把旧坐标作废这一条守卫。
 *
 * 同一个 App 在虚拟屏与主屏上的布局并不重合，任务刚挪过就走旧坐标等于点错地方；这里测的是
 * 「迁移一开始就改代号、这一步被拒并要求重看一屏」，以及它只拦看新界面之前发完的那一批、
 * 不会把代理锁死。另外一条同源的判据也在这里测：用户在映射屏上直接操作过这块屏时，
 * 代理的动作不受影响，但它必须知道界面可能已经不是它看清的那一屏了。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AgentLocalToolsDisplayMoveGuardTest {
    @Test
    fun actionOnAFreshObservationStillTakesTheNormalPath() {
        val tools = tools(
            screenObservationProvider = { observation("o-fresh") },
        )

        tools.observe()
        val result = tools.execute(typeText("hi"))

        assertEquals("ACCESSIBILITY_UNAVAILABLE", JSONObject(result.content).getString("code"))
        tools.close()
    }

    @Test
    fun aMovedDisplayRefusesEveryActionLeftInTheSameBatch() {
        val runId = "move-same-batch"
        val coordinator = GuiControlCoordinator()
        var observations = 0
        tools(
            runId = runId,
            guiControl = coordinator.openRun(runId, AgentRunController()),
            screenObservationProvider = { observation("o-move-${++observations}") },
        ).use { tools ->
            inBatch(runId, 1) { assertTrue(tools.observeInBatch(runId).getBoolean("ok")) }
            inBatch(runId, 2) {
                VirtualScreenCoordinator.invalidateCoordinateFrame("test")
                val refused = tools.executeInBatch(runId, typeText("hi"))
                val alsoRefused = tools.executeInBatch(runId, tap())
                assertEquals("DISPLAY_MOVED", refused.getString("code"))
                assertTrue(refused.has("after"))
                // 同批剩下的动作仍带着旧坐标，即使首个拒绝结果已经附带补偿树，也不能继续执行。
                assertEquals("DISPLAY_MOVED", alsoRefused.getString("code"))
                assertFalse(alsoRefused.has("after"))
                assertEquals(2, observations)
            }
            inBatch(runId, 3) {
                // 迁移守卫不跨批误拦，但补偿树没有恢复 GUI generation，真实 GUI 层仍要求显式观察。
                assertEquals("NO_OBSERVATION", tools.executeInBatch(runId, tap()).getString("code"))
                assertEquals("o-move-3", tools.observeInBatch(runId).getString("observation_id"))
                assertEquals("INVALID_ARGUMENT", tools.executeInBatch(runId, tapWithoutArgs()).getString("code"))
            }
        }
    }

    @Test
    fun aFreshObservationInsideTheRefusedBatchDoesNotReopenIt() {
        val runId = "move-reobserve"
        val coordinator = GuiControlCoordinator()
        tools(
            runId = runId,
            guiControl = coordinator.openRun(runId, AgentRunController()),
            screenObservationProvider = { observation("o-reobserve") },
        ).use { tools ->
            inBatch(runId, 1) { assertTrue(tools.observeInBatch(runId).getBoolean("ok")) }
            inBatch(runId, 3) {
                VirtualScreenCoordinator.invalidateCoordinateFrame("test")
                assertEquals("DISPLAY_MOVED", tools.executeInBatch(runId, typeText("hi")).getString("code"))
                // 同批显式观察本身不拦，但模型还没有看见结果，剩下的旧坐标仍然不能执行。
                assertTrue(tools.observeInBatch(runId).getBoolean("ok"))
                assertEquals("DISPLAY_MOVED", tools.executeInBatch(runId, tapWithoutArgs()).getString("code"))
            }
            inBatch(runId, 1) {
                // 新批次使用有效 GUI 观察，缺参数的 tap 应走普通参数校验，而不是任一道观察守卫。
                assertEquals("INVALID_ARGUMENT", tools.executeInBatch(runId, tapWithoutArgs()).getString("code"))
            }
        }
    }

    @Test
    fun anotherRunsNonGuiBatchCannotReopenARefusedBatchAfterExplicitObservation() {
        val coordinator = GuiControlCoordinator()
        val runA = "move-run-a"
        val runB = "move-run-b"
        var observations = 0
        val actions = mutableListOf<String>()
        tools(
            runId = runA,
            guiControl = coordinator.openRun(runA, AgentRunController()),
            screenObservationProvider = { observation("o-a-${++observations}") },
            beforeToolExecution = { name ->
                if (name == "tap") {
                    actions += name
                    ToolExecutionDecision.Reject("ACTION_REACHED", "动作执行前测试边界")
                } else {
                    ToolExecutionDecision.Allow
                }
            },
        ).use { a ->
            tools(
                runId = runB,
                guiControl = coordinator.openRun(runB, AgentRunController()),
            ).use { b ->
                inBatch(runA, 1) { assertTrue(a.observeInBatch(runA).getBoolean("ok")) }
                inBatch(runA, 4) {
                    VirtualScreenCoordinator.invalidateCoordinateFrame("test-interleaved-move")
                    val first = a.executeInBatch(runA, tap())
                    assertEquals(first.toString(), "DISPLAY_MOVED", first.getString("code"))
                    assertTrue(first.has("after"))
                    assertTrue(actions.isEmpty())

                    // 补偿树不恢复 GUI generation；同批显式观察才同时更新 GUI 与坐标 epoch。
                    // 否则旧实现只会得到 NO_OBSERVATION，掩盖真正的旧坐标穿透。
                    assertEquals("o-a-3", a.observeInBatch(runA).getString("observation_id"))
                    inBatch(runB, 2) {
                        assertEquals("SKILLS_UNAVAILABLE", b.executeInBatch(runB, skillsList()).getString("code"))
                        assertEquals(runA, coordinator.state.value.ownerRunId)
                        val remaining = a.executeInBatch(runA, tap())
                        assertEquals(
                            "B 的非 GUI 批次不能解禁 A 的旧 tap；动作边界=$actions，结果=$remaining",
                            "DISPLAY_MOVED",
                            remaining.getString("code"),
                        )
                        assertFalse(remaining.has("after"))
                        assertEquals("SKILLS_UNAVAILABLE", b.executeInBatch(runB, skillsList()).getString("code"))
                    }
                    val afterB = a.executeInBatch(runA, tap())
                    assertEquals("DISPLAY_MOVED", afterB.getString("code"))
                    assertFalse(afterB.has("after"))
                    assertTrue(actions.isEmpty())
                    assertEquals(3, observations)
                }
                // 只有 A 自己进入新批次才解禁；新观察对应的 GUI 代号仍有效。
                inBatch(runA, 1) {
                    assertEquals("ACTION_REACHED", a.executeInBatch(runA, tap()).getString("code"))
                }
                assertEquals(listOf("tap"), actions)
                assertEquals(3, observations)
            }
        }
    }

    @Test
    fun compensationIsCapturedOncePerOwnBatchEvenWhenAnotherRunStartsABatch() {
        val coordinator = GuiControlCoordinator()
        val runA = "compensation-run-a"
        val runB = "compensation-run-b"
        var observations = 0
        tools(
            runId = runA,
            guiControl = coordinator.openRun(runA, AgentRunController()),
            screenObservationProvider = { observation("o-compensation-${++observations}") },
        ).use { a ->
            tools(
                runId = runB,
                guiControl = coordinator.openRun(runB, AgentRunController()),
            ).use { b ->
                inBatch(runA, 1) { assertTrue(a.observeInBatch(runA).getBoolean("ok")) }
                inBatch(runA, 3) {
                    VirtualScreenCoordinator.invalidateCoordinateFrame("test-first-move")
                    val first = a.executeInBatch(runA, tap())
                    assertEquals("DISPLAY_MOVED", first.getString("code"))
                    assertEquals("o-compensation-2", first.getJSONObject("after").getString("observation_id"))
                    inBatch(runB, 2) {
                        assertEquals("SKILLS_UNAVAILABLE", b.executeInBatch(runB, skillsList()).getString("code"))
                        assertEquals(runA, coordinator.state.value.ownerRunId)
                        // 再迁移一次保证即使拒绝批次判断失效也会走 DISPLAY_MOVED，单独验证补偿去重。
                        VirtualScreenCoordinator.invalidateCoordinateFrame("test-second-move")
                        val remaining = a.executeInBatch(runA, tap())
                        assertEquals("DISPLAY_MOVED", remaining.getString("code"))
                        assertFalse("B 不应让 A 同批再次取补偿树：$remaining", remaining.has("after"))
                        assertEquals(2, observations)
                        assertEquals("SKILLS_UNAVAILABLE", b.executeInBatch(runB, skillsList()).getString("code"))
                    }
                    val afterB = a.executeInBatch(runA, tap())
                    assertEquals("DISPLAY_MOVED", afterB.getString("code"))
                    assertFalse(afterB.has("after"))
                    assertEquals(2, observations)
                }
                inBatch(runA, 2) {
                    // 第一份补偿树早于第二次迁移；A 新批次可以且只能补一次，而不是永久抑制补偿。
                    val next = a.executeInBatch(runA, tap())
                    assertEquals("DISPLAY_MOVED", next.getString("code"))
                    assertEquals("o-compensation-3", next.getJSONObject("after").getString("observation_id"))
                    val remaining = a.executeInBatch(runA, tap())
                    assertEquals("DISPLAY_MOVED", remaining.getString("code"))
                    assertFalse(remaining.has("after"))
                    assertEquals(3, observations)
                }
            }
        }
    }

    @Test
    fun anUnreportedRunsDefaultBatchIsNotAdvancedByAnotherRun() {
        val coordinator = GuiControlCoordinator()
        val runId = "move-unreported-run"
        tools(
            runId = runId,
            guiControl = coordinator.openRun(runId, AgentRunController()),
            screenObservationProvider = { observation("o-unreported") },
        ).use { tools ->
            assertTrue(JSONObject(tools.observe().content).getBoolean("ok"))
            VirtualScreenCoordinator.invalidateCoordinateFrame("test-unreported-move")
            assertEquals("DISPLAY_MOVED", JSONObject(tools.execute(tap()).content).getString("code"))
            assertTrue(JSONObject(tools.observe().content).getBoolean("ok"))
            inBatch("move-other-reported-run", 1) {
                assertEquals("DISPLAY_MOVED", JSONObject(tools.execute(tapWithoutArgs()).content).getString("code"))
            }
            inBatch(runId, 1) {
                assertEquals("INVALID_ARGUMENT", tools.executeInBatch(runId, tapWithoutArgs()).getString("code"))
            }
        }
    }

    /**
     * 用户在映射屏上直接动了手：不拦代理的动作，但这条它自己永远看不出来的事实必须送到它手里。
     */
    @Test
    fun aUserTouchOnTheMirrorReachesTheNextAction() {
        val tools = tools(
            screenObservationProvider = { observation("o-mirror") },
        )
        tools.observe()
        VirtualScreenCoordinator.noteMirrorTouch(157, "tap at=1.0,2.0")

        val result = JSONObject(tools.execute(typeText("hi")).content)

        assertEquals("user_operated_this_display", result.getJSONObject("user_touch").getString("event"))
        assertEquals(1, result.getJSONObject("user_touch").getInt("count"))
        // 只说一次：下一次结果没有新的用户操作，就不该再带这一段。
        assertFalse(JSONObject(tools.execute(typeText("hi")).content).has("user_touch"))
        tools.close()
    }

    @Test
    fun observeScreenIsNeverRefusedByTheGuard() {
        val tools = tools(
            screenObservationProvider = { observation("o-observe") },
        )

        VirtualScreenCoordinator.invalidateCoordinateFrame("test")
        val result = tools.execute(
            AgentModelClient.ToolCall(
                id = "call-observe",
                name = "observe_screen",
                argumentsJson = "{}",
            ),
        )

        assertEquals("o-observe", JSONObject(result.content).getString("observation_id"))
        tools.close()
    }

    /**
     * 代号取在读树之前：读树期间开始的迁移，这份树属于迁移前的屏，必须被拦下来。
     */
    @Test
    fun aMoveThatStartsWhileReadingTheTreeInvalidatesThatObservation() {
        val tools = tools(
            screenObservationProvider = {
                val before = observation("o-race")
                VirtualScreenCoordinator.invalidateCoordinateFrame("test-during-read")
                before
            },
        )

        tools.observe()
        val result = tools.execute(typeText("hi"))

        assertEquals("DISPLAY_MOVED", JSONObject(result.content).getString("code"))
        tools.close()
    }

    @Test
    fun toolsWithoutCoordinatesKeepRunningAfterAMove() {
        val tools = tools(
            screenObservationProvider = { observation("o-non-gui") },
        )
        tools.observe()

        VirtualScreenCoordinator.invalidateCoordinateFrame("test")
        val result = tools.execute(
            AgentModelClient.ToolCall(
                id = "call-context",
                name = "get_current_context",
                argumentsJson = "{}",
            ),
        )

        assertTrue(result.content, !result.content.contains("DISPLAY_MOVED"))
        tools.close()
    }

    private fun typeText(text: String) = AgentModelClient.ToolCall(
        id = "call-type",
        name = "type_text",
        argumentsJson = """{"text":"$text"}""",
    )

    private fun tapWithoutArgs() = AgentModelClient.ToolCall(
        id = "call-tap",
        name = "tap",
        argumentsJson = "{}",
    )

    private fun AgentLocalTools.observe(): AgentModelClient.ToolResult =
        execute(
            AgentModelClient.ToolCall(
                id = "call-observe",
                name = "observe_screen",
                argumentsJson = "{}",
            ),
        )

    private fun tap() = AgentModelClient.ToolCall(
        id = "call-tap",
        name = "tap",
        argumentsJson = """{"x":1,"y":1,"coordinate_space":"screen"}""",
    )

    private fun skillsList() = AgentModelClient.ToolCall("call-skills", "skills_list", "{}")

    private fun inBatch(runId: String, toolCount: Int, block: () -> Unit) {
        VirtualScreenCoordinator.beginToolBatch(runId, toolCount)
        try {
            block()
        } finally {
            VirtualScreenCoordinator.endToolBatch(runId)
        }
    }

    private fun AgentLocalTools.executeInBatch(runId: String, call: AgentModelClient.ToolCall): JSONObject {
        val result = execute(call)
        VirtualScreenCoordinator.noteToolCompleted(runId)
        return JSONObject(result.content)
    }

    private fun AgentLocalTools.observeInBatch(runId: String): JSONObject = executeInBatch(
        runId,
        AgentModelClient.ToolCall("call-observe", "observe_screen", "{}"),
    )

    private fun tools(
        screenObservationProvider: (
            (AgentScreenObservationContract.Options) -> ShellDeviceController.Observation
        )? = null,
        runId: String = "test-run",
        guiControl: GuiControlCoordinator.RunControl? = null,
        beforeToolExecution: (String) -> ToolExecutionDecision = { ToolExecutionDecision.Allow },
    ): AgentLocalTools =
        AgentLocalTools(
            context = RuntimeEnvironment.getApplication() as Context,
            logger = NoOpLogger,
            browserRunId = runId,
            screenObservationProvider = screenObservationProvider,
            guiControl = guiControl,
            beforeToolExecution = beforeToolExecution,
            pluginSkillEntriesProvider = { emptyList() },
            rootAvailable = { false },
            privilegedAvailable = { false },
        )

    private fun observation(observationId: String): ShellDeviceController.Observation {
        val elementObservation = ShellDeviceController.ElementObservation(
            id = observationId,
            source = ShellDeviceController.ElementSource.ACCESSIBILITY,
            packageName = "example.app",
            windowId = 1,
            nodes = emptyList(),
            maxNodes = 60,
            truncated = false,
        )
        val content = JSONObject()
            .put("ok", true)
            .put("tool", "observe_screen")
            .put("observation_id", observationId)
            .put(
                "screenshot",
                JSONObject()
                    .put("requested", false)
                    .put("attached", false),
            )
            .toString()
        return ShellDeviceController.Observation(
            content = content,
            image = null,
            elementObservation = elementObservation,
            coordinateSpace = null,
        )
    }

    private object NoOpLogger : AgentLogger {
        override fun debug(message: () -> String) = Unit
        override fun info(message: String) = Unit
        override fun warn(message: String) = Unit
        override fun error(message: String, throwable: Throwable?) = Unit
    }
}
