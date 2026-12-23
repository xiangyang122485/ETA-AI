package io.github.mangi.eta.agent.model

import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.agent.tool.AgentToolCapabilities
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.model.provider.ProviderRequest
import io.github.mangi.eta.agent.model.provider.AgentProviderClient
import io.github.mangi.eta.agent.model.provider.ProviderCapabilities
import io.github.mangi.eta.agent.model.provider.EndpointKind
import io.github.mangi.eta.agent.model.provider.ProviderEvent
import io.github.mangi.eta.agent.model.provider.ProviderResponse

/** 长任务闭环：工具步数预算与收尾自检只走 AgentModelClient.complete 的真循环。 */
class AgentLoopBudgetTest {
    @Test
    fun stepsPastBudgetAreRejectedButTheFinalAnswerStillArrives() {
        val provider = ScriptedProvider(
            assistant(
                finishReason = "tool_calls",
                toolCalls = listOf(
                    toolCall("call-1", "get_current_context", "{}"),
                    toolCall("call-2", "get_current_context", "{}"),
                ),
            ),
            assistant(
                finishReason = "tool_calls",
                toolCalls = listOf(toolCall("call-3", "get_current_context", "{}")),
            ),
            assistant(content = "已基于现有结果收尾。", finishReason = "stop"),
        )
        val executed = AtomicInteger(0)

        val result = AgentModelClient.complete(
            config = modelConfig(),
            prompt = "跑一个长任务",
            toolExecutor = AgentModelClient.ToolExecutor {
                executed.incrementAndGet()
                AgentModelClient.ToolResult(JSONObject().put("ok", true).toString())
            },
            provider = provider,
            stepBudget = 2,
        )

        assertEquals("预算内的两步照跑，第三步不再执行", 2, executed.get())
        assertEquals("已基于现有结果收尾。", result.content)
        val secondRoundMessages = provider.requests[1].toString()
        assertTrue("软阈值提醒要在第一批之后注入", secondRoundMessages.contains("预算提醒"))
        val thirdRoundMessages = provider.requests[2].toString()
        assertTrue("超预算的调用要拿到明确错误码", thirdRoundMessages.contains("BUDGET_EXHAUSTED"))
        assertEquals("提醒只注入一次", 1, Regex("预算提醒").findAll(thirdRoundMessages).count())
    }

    @Test
    fun noBudgetConfiguredKeepsTheLoopUnbounded() {
        val provider = ScriptedProvider(
            assistant(
                finishReason = "tool_calls",
                toolCalls = listOf(listOf("a", "b", "c").map { toolCall(it, "get_current_context", "{}") }).flatten(),
            ),
            assistant(content = "完成", finishReason = "stop"),
        )
        val executed = AtomicInteger(0)

        AgentModelClient.complete(
            config = modelConfig(),
            prompt = "开始",
            toolExecutor = AgentModelClient.ToolExecutor {
                executed.incrementAndGet()
                AgentModelClient.ToolResult(JSONObject().put("ok", true).toString())
            },
            provider = provider,
            stepBudget = 0,
        )

        assertEquals(3, executed.get())
        assertFalse(provider.requests[1].toString().contains("BUDGET_EXHAUSTED"))
        assertFalse(provider.requests[1].toString().contains("预算提醒"))
    }

    @Test
    fun finalCheckRoundRunsOnceWhenTheLedgerIsUnfinished() {
        val provider = ScriptedProvider(
            assistant(content = "都做完了。", finishReason = "stop"),
            assistant(content = "还有一项没做，现在补上。", finishReason = "stop"),
        )
        val checks = mutableListOf<Boolean>()

        val result = AgentModelClient.complete(
            config = modelConfig(),
            prompt = "继续任务",
            toolExecutor = AgentModelClient.ToolExecutor { error("不应调用工具") },
            provider = provider,
            finalCheckNudge = { hadFailure ->
                checks += hadFailure
                "收尾自检：计划账还有未完成项。"
            },
        )

        assertEquals(listOf(false), checks)
        assertEquals("还有一项没做，现在补上。", result.content)
        assertEquals("自检补一轮后照常结束，不循环", 2, provider.requests.size)
        assertTrue(provider.requests[1].toString().contains("计划账还有未完成项"))
    }

    @Test
    fun finalCheckSeesAToolFailureFromTheLastBatch() {
        val provider = ScriptedProvider(
            assistant(
                finishReason = "tool_calls",
                toolCalls = listOf(toolCall("call-1", "get_current_context", "{}")),
            ),
            assistant(content = "完成了。", finishReason = "stop"),
            assistant(content = "其实那步失败了，已重新处理。", finishReason = "stop"),
        )
        val checks = mutableListOf<Boolean>()

        AgentModelClient.complete(
            config = modelConfig(),
            prompt = "开始",
            toolExecutor = AgentModelClient.ToolExecutor {
                AgentModelClient.ToolResult(
                    JSONObject().put("ok", false).put("code", "TOOL_ERROR").put("message", "失败").toString(),
                )
            },
            provider = provider,
            finalCheckNudge = { hadFailure ->
                checks += hadFailure
                if (hadFailure) "上一批工具调用中有失败，请核对。" else null
            },
        )

        assertEquals(listOf(true), checks)
        assertTrue(provider.requests[2].toString().contains("上一批工具调用中有失败"))
    }

    @Test
    fun cleanRunWithNothingToCheckEndsWithoutAnExtraRequest() {
        val provider = ScriptedProvider(
            assistant(content = "现在是 24 度。", finishReason = "stop"),
        )
        val checks = AtomicInteger(0)

        val result = AgentModelClient.complete(
            config = modelConfig(),
            prompt = "天气怎么样",
            toolExecutor = AgentModelClient.ToolExecutor { error("不应调用工具") },
            provider = provider,
            finalCheckNudge = {
                checks.incrementAndGet()
                null
            },
        )

        assertEquals("现在是 24 度。", result.content)
        assertEquals(1, checks.get())
        assertEquals(1, provider.requests.size)
    }

    @Test
    fun oversizedToolResultIsSpilledBeforeTheNextRequest() {
        val root = Files.createTempDirectory("eta-spill-loop").toFile()
        try {
            val big = "x".repeat(40_000)
            val provider = ScriptedProvider(
                assistant(
                    finishReason = "tool_calls",
                    toolCalls = listOf(toolCall("call-big", "capability_status", "{}")),
                ),
                assistant(content = "完成", finishReason = "stop"),
            )

            AgentModelClient.complete(
                config = modelConfig(),
                prompt = "读一大段结果",
                toolExecutor = AgentModelClient.ToolExecutor {
                    AgentModelClient.ToolResult(
                        JSONObject().put("ok", true).put("data", big).toString(),
                    )
                },
                provider = provider,
                toolResultSpillRoot = root,
            )

            val secondRequest = provider.requests[1].toString()
            assertTrue("下一轮要看到截断说明", secondRequest.contains("工具结果过长"))
            assertTrue("说明里要给出落盘位置", secondRequest.contains("已保存到"))
            assertFalse("完整结果不能原样进入下一轮", secondRequest.contains(big))
            val files = root.walkTopDown().filter { it.isFile }.toList()
            assertEquals("超限结果只落一个文件", 1, files.size)
            assertTrue("落盘内容要包含全文", files.single().readText().contains(big))
        } finally {
            root.deleteRecursively()
        }
    }

    private class ScriptedProvider(
        private val responses: List<(ProviderRequest, AgentRunController) -> JSONObject>,
    ) : AgentProviderClient {
        constructor(vararg responses: JSONObject) : this(
            responses.map { response -> { _, _ -> response } }
        )

        override val id: String = "scripted"
        override val capabilities: ProviderCapabilities = ProviderCapabilities(
            endpoint = EndpointKind.CHAT_COMPLETIONS,
            streamingText = true,
            streamingToolCalls = true,
            imageInput = true,
            toolResultImages = false,
            strictTools = false,
            parallelToolCalls = false,
        )

        val requests = mutableListOf<JSONArray>()
        private var index = 0

        override fun complete(
            request: ProviderRequest,
            runController: AgentRunController,
            onEvent: (ProviderEvent) -> Unit,
        ): ProviderResponse {
            requests += JSONArray(request.messages.toString())
            val response = responses.getOrNull(index)
                ?: error("缺少第 ${index + 1} 个 scripted response")
            index += 1
            return ProviderResponse(response(request, runController))
        }
    }

    private fun modelConfig(): AgentModelClient.ModelConfig =
        AgentModelClient.ModelConfig(
            baseUrl = "https://example.invalid/v1",
            apiKey = "test-key",
            model = "test-model",
            contextWindow = 128_000,
            systemPrompt = "",
            browserTools = false,
        )

    private fun assistant(
        content: String = "",
        finishReason: String,
        toolCalls: List<JSONObject> = emptyList(),
    ): JSONObject =
        JSONObject()
            .put("role", "assistant")
            .put("content", content)
            .put("reasoning_content", "")
            .put("finish_reason", finishReason)
            .also { message ->
                if (toolCalls.isNotEmpty()) {
                    message.put("tool_calls", JSONArray(toolCalls))
                }
            }

    private fun toolCall(id: String, name: String, arguments: String): JSONObject =
        JSONObject()
            .put("id", id)
            .put("type", "function")
            .put(
                "function",
                JSONObject().put("name", name).put("arguments", arguments),
            )
}
