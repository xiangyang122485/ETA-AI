package io.github.mangi.eta.agent.runtime

import android.app.Application
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.core.AppStrings
import io.github.mangi.eta.core.DiagnosticFileLog
import io.github.mangi.eta.data.db.EtaDatabase
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import io.github.mangi.eta.agent.runtime.archive.AgentRunCheckpointStore
import io.github.mangi.eta.agent.runtime.archive.AgentRuntimeResultStore
import io.github.mangi.eta.agent.runtime.ipc.AgentRuntimeWire
import io.github.mangi.eta.agent.runtime.ipc.AgentUiHandoffPayload

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class AgentRuntimePreparationFailureTest {
    @Test
    fun failureWithoutCheckpointIsPersistedBeforeTerminalDelivery() {
        val context = RuntimeEnvironment.getApplication()
        EtaDatabase.closeForTests()
        context.deleteDatabase("eta.db")
        val serviceController = Robolectric.buildService(AgentRuntimeService::class.java).create()
        try {
            val delivered = CountDownLatch(1)
            var storedBeforeDelivery = false
            val request = AgentRuntimeWire.RunRequest(
                runId = "preparation-failed",
                prompt = "测试请求",
                config = AgentModelClient.ModelConfig(baseUrl = "https://example.invalid", apiKey = "test-key", model = "test-model", systemPrompt = ""),
                images = emptyList(),
                handoff = AgentRuntimeWire.EntryHandoff("preparation-failed", AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE, "conversation"),
            )
            val run = RuntimeRunRegistry.Run(request, AgentRuntimeSession(request.runId, resultSink = {
                storedBeforeDelivery = AgentRuntimeResultStore.list(context).any { it.result.runId == request.runId }
                delivered.countDown()
            }))
            AgentRuntimeService::class.java.getDeclaredMethod("failBeforeExecution", RuntimeRunRegistry.Run::class.java, String::class.java).apply {
                isAccessible = true
            }.invoke(serviceController.get(), run, "无法准备请求")
            assertTrue(delivered.await(10, TimeUnit.SECONDS))
            assertTrue(storedBeforeDelivery)
            assertTrue(AgentRunCheckpointStore.list(context).isEmpty())
            assertEquals("无法准备请求", AgentRuntimeResultStore.list(context).single().result.error)
            AgentRuntimeResultStore.remove(context, request.runId)
            assertTrue(AgentRuntimeResultStore.list(context).isEmpty())
        } finally {
            serviceController.destroy()
            EtaDatabase.closeForTests()
        }
    }

    @Test
    fun preparationFailureMessageDistinguishesUnknownCausesWithoutEchoingPayload() {
        // 文案已走资源（中英双语），断言取同一份资源，不能写死某一种语言。
        assertEquals(
            AppStrings.get(R.string.runtime_err_no_model_configured, "请先在 Eta 中配置可用的模型"),
            runtimePreparationFailureMessage(AgentRuntimeService.RuntimeConfigUnavailableException()),
        )
        val message = runtimePreparationFailureMessage(IllegalStateException("private-fixture-payload"))
        assertTrue(message, message.contains("IllegalStateException"))
        assertFalse(message, message.contains("private-fixture-payload"))
    }

    @Test
    fun undecodableHandoffPayloadFallsBackAndLeavesADiagnosticTrace() {
        val context = RuntimeEnvironment.getApplication()
        DiagnosticFileLog.initialize(context)
        val payload = AgentUiHandoffPayload.from("""{"type":"agent_ui_handoff", "conversationId"""")
        assertTrue(payload.conversationId, payload.conversationId.startsWith("{"))
        val log = java.io.File(DiagnosticFileLog.path).takeIf { it.exists() }?.readText().orEmpty()
        assertTrue(log, log.contains("handoff_payload_decode_failed") || log.contains("handoff payload decode failed"))
    }
}
