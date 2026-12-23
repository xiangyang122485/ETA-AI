package io.github.mangi.eta.agent.tool

import android.app.Application
import io.github.mangi.eta.agent.approval.AgentApprovalOutcome
import io.github.mangi.eta.agent.browser.BrowserAssistance
import io.github.mangi.eta.agent.browser.BrowserAssistanceCoordinator
import io.github.mangi.eta.agent.display.VirtualScreenCoordinator
import io.github.mangi.eta.agent.device.ShellDeviceController
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.runtime.AgentHandoverToolGate
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.agent.runtime.GuiControlCoordinator
import io.github.mangi.eta.core.AgentLogger
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class AgentLocalToolsHandoverTest {
    @Test
    fun handoverOpeningDuringMoveWaitIsCheckedBeforeDispatch() {
        val phase = field("parkPhase")
        val previous = phase.get(null)
        val handshakeLock = field("handshakeLock").get(null)
        val open = AtomicBoolean(false)
        val actions = AtomicInteger()
        val result = AtomicReference<AgentModelClient.ToolResult?>()
        val failure = AtomicReference<Throwable?>()
        val gate = gate(open)
        val call = AgentModelClient.ToolCall("press", "press_key", """{"key":"BACK"}""")
        assertNull(gate.beforeTool(call))
        val tools = tools(gate) { actions.incrementAndGet(); ToolExecutionDecision.Reject("ACTION_REACHED", "test boundary") }
        val thread = Thread {
            try { result.set(tools.execute(call)) } catch (t: Throwable) { failure.set(t) }
        }
        try {
            synchronized(handshakeLock) {
                phase.set(null, phase.type.enumConstants.single { it.toString() == "MOVING" })
            }
            thread.start()
            val deadline = System.nanoTime() + 5_000_000_000L
            var waiting = false
            while (System.nanoTime() < deadline && thread.isAlive) {
                waiting = thread.state == Thread.State.TIMED_WAITING &&
                    thread.stackTrace.any { it.methodName == "beginDisplayAction" }
                if (waiting) break
                Thread.yield()
            }
            assertTrue("tool must reach the actual migration wait", waiting)
            open.set(true)
            synchronized(handshakeLock) {
                phase.set(null, phase.type.enumConstants.single { it.toString() == "IDLE" })
            }
            thread.join(5_000)
            assertFalse(thread.isAlive)
            failure.get()?.let { throw AssertionError("tool failed", it) }
            assertEquals("USER_MARKED_DONE", JSONObject(checkNotNull(result.get()).content).getString("code"))
            assertEquals(0, actions.get())
        } finally {
            synchronized(handshakeLock) { phase.set(null, previous) }
            if (thread.isAlive) { thread.interrupt(); thread.join(5_000) }
            tools.close()
        }
    }

    @Test
    fun handoverOpeningDuringPreparationIsCheckedAgainBeforeTheAction() {
        val open = AtomicBoolean(false)
        val gate = gate(open)
        var preparations = 0
        tools(gate) {
            preparations++
            open.set(true)
            ToolExecutionDecision.Allow
        }.use { tools ->
            val call = AgentModelClient.ToolCall("press", "press_key", """{"key":"BACK"}""")
            assertNull(gate.beforeTool(call))
            val result = tools.execute(call)
            assertEquals("USER_MARKED_DONE", JSONObject(result.content).getString("code"))
            assertEquals(1, preparations)
        }
    }

    @Test
    fun noHandoverKeepsTheNormalDispatchPath() {
        val gate = gate(AtomicBoolean(false))
        tools(gate) { ToolExecutionDecision.Reject("ACTION_REACHED", "test boundary") }.use { tools ->
            val result = tools.execute(AgentModelClient.ToolCall("press", "press_key", """{"key":"BACK"}"""))
            assertEquals("ACTION_REACHED", JSONObject(result.content).getString("code"))
        }
    }

    /**
     * 用户本人处理登录/验证码期间，执行侧必须真的停手：不是只停浏览器，而是任何工具都不许进入分发。
     *
     * 这一条防的是"某个入口忘了查状态"——屏障放在 `execute` 最先处，读屏幕、读文件、动剪贴板都走同一条路。
     */
    @Test
    fun humanAssistanceBlocksEveryToolBeforeItCanReachTheAction() {
        val gate = gate(AtomicBoolean(false))
        var preparations = 0
        tools(gate) {
            preparations++
            ToolExecutionDecision.Reject("ACTION_REACHED", "test boundary")
        }.use { tools ->
            val assistance = BrowserAssistance("assist-1", "handover-local", "session-1", "登录")
            assertTrue(BrowserAssistanceCoordinator.begin(assistance))
            try {
                listOf("observe_screen", "press_key", "browser_devtools", "read_file").forEach { name ->
                    val result = tools.execute(AgentModelClient.ToolCall("t", name, "{}"))
                    val json = JSONObject(result.content)
                    assertEquals("用户处理私密步骤时 $name 必须停在执行之前", "USER_ASSISTANCE_ACTIVE", json.optString("code"))
                    assertFalse(json.getBoolean("executed"))
                }
                assertEquals("一次真实执行都不许发生", 0, preparations)
            } finally {
                BrowserAssistanceCoordinator.finish(assistance.id, completed = true)
                BrowserAssistanceCoordinator.forget(assistance.id)
            }
            val resumed = tools.execute(AgentModelClient.ToolCall("press", "press_key", """{"key":"BACK"}"""))
            assertEquals("用户点完成后代理必须恢复执行", "ACTION_REACHED", JSONObject(resumed.content).getString("code"))
        }
    }

    private fun gate(open: AtomicBoolean) = AgentHandoverToolGate(
        "handover-local", { false }, currentEpisode = { 1L.takeIf { open.get() } },
        awaitAnswer = { AgentApprovalOutcome.DENY }, resume = { error("must not resume") },
        end = { open.set(false) }, endedEpisode = { -1L },
    )

    private fun tools(gate: AgentHandoverToolGate, prepare: (String) -> ToolExecutionDecision) = AgentLocalTools(
        context = RuntimeEnvironment.getApplication(), logger = NoOpLogger,
        browserRunId = "handover-local", privilegedAvailable = { true }, rootAvailable = { false },
        guiControl = GuiControlCoordinator().openRun("handover-local", AgentRunController()),
        beforeToolExecution = { name -> if (name == "press_key") prepare(name) else ToolExecutionDecision.Allow },
        beforeToolDispatch = gate::beforeTool,
        screenObservationProvider = {
            ShellDeviceController.Observation(
                content = """{"ok":true,"observation_id":"before-move","tool":"observe_screen"}""",
                image = null,
                elementObservation = ShellDeviceController.ElementObservation(
                    id = "before-move", source = ShellDeviceController.ElementSource.ACCESSIBILITY,
                    packageName = "example.app", windowId = 1, nodes = emptyList(),
                    maxNodes = 60, truncated = false,
                ),
                coordinateSpace = null,
            )
        },
    ).also { tools ->
        val observation = tools.execute(AgentModelClient.ToolCall("observe", "observe_screen", "{}"))
        assertTrue(JSONObject(observation.content).getBoolean("ok"))
    }

    private fun field(name: String) = VirtualScreenCoordinator::class.java.getDeclaredField(name).apply {
        isAccessible = true
    }

    private object NoOpLogger : AgentLogger {
        override fun debug(message: () -> String) = Unit
        override fun info(message: String) = Unit
        override fun warn(message: String) = Unit
        override fun error(message: String, throwable: Throwable?) = Unit
    }
}
