package io.github.mangi.eta.debug

import android.app.Activity
import android.os.Bundle
import io.github.mangi.eta.agent.plan.PlanStatus
import io.github.mangi.eta.agent.plan.TaskPlanStore
import io.github.mangi.eta.agent.runtime.ipc.AgentEvent
import io.github.mangi.eta.agent.runtime.archive.AgentRunCheckpointStore
import io.github.mangi.eta.agent.runtime.ipc.AgentRuntimeClient
import io.github.mangi.eta.agent.runtime.ipc.AgentRuntimeWire
import io.github.mangi.eta.agent.runtime.ipc.AgentUiHandoffPayload
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.safeLogType
import io.github.mangi.eta.data.db.ConversationEntity
import io.github.mangi.eta.data.db.EtaDatabase
import io.github.mangi.eta.data.repository.RuntimeConfigRepository
import java.io.File
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking

/**
 * 计划账进程内探针：真发一轮 chat run，验证 `task_plan` 从模型可见目录→工具执行→Room 落库→读回。
 *
 * 与分页探针同一形状（透明、noHistory、DUMP 挡住普通应用）；读数落 files/plan-probe.txt，
 * logcat 只留固定前缀的那几行，模型正文不进日志。
 *
 * 计划表对 conversations 有外键，且 UI 入口的 run 会把自己的轨迹写进会话，所以探针自建一个
 * 临时会话、跑完连会话一起删掉——他的真实会话一个字都不动。
 */
internal class RuntimePlanProbeActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        thread(name = "eta-plan-probe") { runProbe() }
    }

    private fun runProbe() {
        val runId = "probe-plan-${System.currentTimeMillis()}"
        val conversationId = "conv-debug-plan-probe-$runId"
        val lines = mutableListOf<String>()
        fun record(line: String) {
            lines += line
            AndroidAgentLogger.info("PROBE_PLAN $line")
        }
        var conversationCreated = false
        try {
            record("start runId=$runId")
            val config = runBlocking { RuntimeConfigRepository.runtimeConfigFor(null) }
            if (config == null) {
                record("config_missing")
                return
            }
            val now = System.currentTimeMillis()
            runBlocking {
                EtaDatabase.get(applicationContext).conversationDao().insertConversationRow(
                    ConversationEntity(
                        id = conversationId,
                        title = "plan probe",
                        thinkingEnabled = false,
                        createdAt = now,
                        updatedAt = now,
                    )
                )
            }
            conversationCreated = true
            val payload = AgentUiHandoffPayload(conversationId = conversationId).toJson()
            val result = AgentRuntimeClient(this, AndroidAgentLogger).run(
                AgentRuntimeWire.RunRequest(
                    runId = runId,
                    prompt = PROMPT,
                    config = config,
                    images = emptyList(),
                    handoff = AgentRuntimeWire.EntryHandoff(
                        id = "probe-$runId",
                        source = AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE,
                        payload = payload,
                    ),
                ),
            ) { event ->
                if (event is AgentEvent.ToolFinished && event.success == false) {
                    record("tool_failed round=${event.round} name=${event.name} summary=${event.resultSummary.take(200)}")
                }
            }
            val runResult = (result as? AgentRuntimeClient.RunOutcome.Completed)?.result
            record("run ok=${runResult?.ok} error=${runResult?.error?.take(120).orEmpty()} chars=${runResult?.content?.length ?: 0}")
            val stored = TaskPlanStore(applicationContext, conversationId).load()
            if (stored == null) {
                record("plan_missing")
            } else {
                val counts = PlanStatus.entries.joinToString(",") { "${it.id}=${stored.counts().getValue(it.id)}" }
                record("plan items=${stored.items.size} $counts unfinished=${stored.unfinished}")
            }
        } catch (failure: Throwable) {
            record("failed type=${failure.safeLogType()} message=${failure.message?.take(160).orEmpty()}")
        } finally {
            runCatching { AgentRunCheckpointStore.remove(applicationContext, runId) }
            if (conversationCreated) {
                runCatching {
                    runBlocking { EtaDatabase.get(applicationContext).conversationDao().deleteConversation(conversationId) }
                }.onSuccess { record("scratch removed") }
                    .onFailure { record("scratch_remove_failed type=${it.safeLogType()}") }
            }
            runCatching { File(filesDir, RESULT_FILE).writeText(lines.joinToString("\n")) }
            record("done")
            runOnUiThread { finish() }
        }
    }

    companion object {
        private const val RESULT_FILE = "plan-probe.txt"
        private const val PROMPT =
            "请按顺序做三件事，只调用 task_plan，不要调用其他工具：" +
                "1) action=update，把步骤记为「步骤A」doing、「步骤B」pending、「步骤C」pending；" +
                "2) 再 action=update，把三项都标为 done；" +
                "3) action=read 读回一次。最后用一句话回答完成情况。"
    }
}