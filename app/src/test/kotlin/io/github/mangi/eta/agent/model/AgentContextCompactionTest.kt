package io.github.mangi.eta.agent.model

import io.github.mangi.eta.agent.runtime.ipc.AgentEvent
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.agent.runtime.AgentRuntimeRunExecutor
import io.github.mangi.eta.agent.runtime.ipc.AgentRuntimeWire
import io.github.mangi.eta.agent.runtime.AgentTokenUsage
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import io.github.mangi.eta.agent.model.catalog.AgentConversationToolCatalog
import io.github.mangi.eta.agent.model.catalog.AgentToolCatalog
import io.github.mangi.eta.agent.model.catalog.ToolCatalogSplit
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.model.provider.AgentModelExecutionException
import io.github.mangi.eta.agent.model.provider.AgentModelFailure
import io.github.mangi.eta.agent.model.provider.AgentProviderClient
import io.github.mangi.eta.agent.model.provider.AnthropicEphemeralState
import io.github.mangi.eta.agent.model.provider.AssistantBlockKind
import io.github.mangi.eta.agent.model.provider.EndpointKind
import io.github.mangi.eta.agent.model.provider.ProviderCapabilities
import io.github.mangi.eta.agent.model.provider.ProviderEvent
import io.github.mangi.eta.agent.model.provider.ProviderRequest
import io.github.mangi.eta.agent.model.provider.ProviderRequestPurpose
import io.github.mangi.eta.agent.model.provider.ProviderResponse
import io.github.mangi.eta.agent.model.provider.openai.ResponsesEphemeralState

class AgentContextCompactionTest {
    @Test
    fun automaticScreenContentIsNotCopiedIntoCompactionInput() {
        val messages = jsonHistory()
        val user = AgentConversationCodec.userTextMessage("保留最新问题")
        AssistantScreenContextProjection.attach(user, "PRIVATE_AUTOMATIC_SCREEN_CONTENT")
        messages.put(user)
        val compacted = AgentContextCompactor(config, provider { request, _ ->
            assertFalse(request.messages.toString().contains("PRIVATE_AUTOMATIC_SCREEN_CONTENT"))
            response("已完成此前的任务。")
        }, AgentRunController()).compact(messages, 1, emptySet())
        assertFalse(AgentConversationCodec.encodeTranscriptForStorage(
            AgentConversationCodec.transcript(compacted, 1),
        ).contains("PRIVATE_AUTOMATIC_SCREEN_CONTENT"))
        assertTrue(AssistantScreenContextProjection.project(compacted).toString().contains("PRIVATE_AUTOMATIC_SCREEN_CONTENT"))
    }

    private val config = AgentModelClient.ModelConfig(
        baseUrl = "https://example.invalid", apiKey = "fixture", model = "fixture", systemPrompt = "固定约束",
        contextWindow = 128_000,
    )

    @Test
    fun largeHistoryWithoutUsageTriggersCompactionByLocalEstimate() {
        val history = (1..8).flatMap { turn -> listOf(
            AgentModelClient.ConversationMessage("user", "历史任务 $turn"),
            AgentModelClient.ConversationMessage("assistant", "历史事实".repeat(20_000)),
        ) }
        var chatRequests = 0
        var summaryRequests = 0
        val result = AgentModelClient.complete(config, "继续", AgentModelClient.ToolExecutor { error("不应执行工具") },
            history = history,
            provider = provider { request, _ ->
                if (request.purpose == ProviderRequestPurpose.COMPACTION) {
                    summaryRequests++
                    response("此前历史已归档，保留最新请求。")
                } else {
                    chatRequests++
                    val text = request.messages.toString()
                    assertTrue(text.contains("继续"))
                    // 摘要折叠掉了大段历史正文；较早的用户消息可能以要点形式保留。
                    assertFalse(text.contains("历史事实".repeat(20_000)))
                    response("完成")
                }
            })
        assertEquals(1, chatRequests)
        assertEquals(1, summaryRequests)
        assertEquals("完成", result.content)
        assertNotNull(result.contextSnapshot)
    }

    @Test
    fun interruptedToolBatchKeepsCompletedResultAndMarksOnlyUnknownResults() {
        val call = AgentModelClient.ConversationMessage("assistant", "", toolCallsJson = """[
            {"id":"a","type":"function","function":{"name":"fixture","arguments":"{}"}},
            {"id":"b","type":"function","function":{"name":"fixture","arguments":"{}"}}]""")
        val completed = AgentModelClient.ConversationMessage("tool", "真实完成结果", toolCallId = "a")
        val restored = AgentToolBatchRecovery.completeInterrupted(listOf(call, completed))
        assertEquals(completed, restored[1])
        assertEquals("b", restored.last().toolCallId)
        assertTrue(restored.last().content.contains("TOOL_INTERRUPTED"))
        assertEquals(restored, AgentToolBatchRecovery.completeInterrupted(restored))
    }

    @Test
    fun nearLimitWithoutUsageInjectsSingleBudgetWarningBeforeCompaction() {
        // 约 50k token 历史 + 内置系统提示：高于 54.4k 预警线、低于 64k 强制线。
        val history = listOf(
            AgentModelClient.ConversationMessage("user", "旧任务"),
            AgentModelClient.ConversationMessage("assistant", "历史事实".repeat(12_500)),
        )
        var chatRequests = 0
        var summaryRequests = 0
        val result = AgentModelClient.complete(config, "继续", AgentModelClient.ToolExecutor { error("不应执行工具") },
            history = history,
            // 本用例只验证消息本身的预警水位：工具目录体积另有专门用例覆盖。
            toolFilter = { JSONArray() },
            provider = provider { request, _ ->
                if (request.purpose == ProviderRequestPurpose.COMPACTION) {
                    summaryRequests++
                    response("此前历史已归档。")
                } else {
                    chatRequests++
                    val text = request.messages.toString()
                    assertTrue(text.contains("上下文用量已接近本轮的上下文预算"))
                    response("完成")
                }
            })
        assertEquals(1, chatRequests)
        assertEquals(0, summaryRequests)
        assertEquals("完成", result.content)
    }

    @Test
    fun largeToolCatalogWithoutUsageTriggersCompactionByLocalEstimate() {
        var summaries = 0
        val messages = jsonHistory()
        val session = AgentContextSession(config, messages, 1, "operation", provider { _, _ ->
            summaries++
            response("此前历史已归档。")
        }, AgentRunController(), { emptySet() }, {}, {})
        // 历史约 13.5k token；工具目录 400k 个 ASCII 字符约占 100k token，合计越过 128k 的 0.85 线。
        assertEquals(100_000, AgentStaleToolResultProjection.estimateTextTokens("x".repeat(400_000)))
        session.compact(toolsText = "x".repeat(400_000))
        assertEquals(1, summaries)
        assertTrue(session.hasCompacted())
    }

    @Test
    fun largeWindowStillCompactsAtTheFixedBudget() {
        var summaries = 0
        val messages = jsonHistory()
        // 262k 窗口下旧逻辑的 0.85 线约 222k，实际永远不压缩；固定预算 64k 必须触发。
        val session = AgentContextSession(
            config.copy(contextWindow = 262_144),
            messages,
            1,
            "operation",
            provider { _, _ ->
                summaries++
                response("此前历史已归档。")
            },
            AgentRunController(),
            { emptySet() },
            {},
            {},
        )
        session.compact(toolsText = "x".repeat(220_000))
        assertEquals(1, summaries)
        assertTrue(session.hasCompacted())
    }

    @Test
    fun invalidSummaryFallsBackToDeterministicCheckpointWhenTriggeredAutomatically() {
        var requests = 0
        val messages = jsonHistory()
        val session = AgentContextSession(config, messages, 1, "operation", provider { _, _ ->
            requests++
            response("")
        }, AgentRunController(), { emptySet() }, {}, {})
        session.compact(toolsText = "x".repeat(400_000))

        assertEquals(1, requests)
        assertTrue(session.hasCompacted())
        assertTrue(messages.toString().contains("本地确定性记录"))
    }

    @Test
    fun coldToolCalledDirectlyRunsInTheSameRoundAndEntersTheNextCatalog() {
        val catalog = JSONArray()
            .put(
                JSONObject().put("type", "function").put(
                    "function",
                    JSONObject().put("name", "write_document").put("description", "写文档")
                        .put("parameters", JSONObject().put("type", "object")),
                ),
            )
            .put(
                JSONObject().put("type", "function").put(
                    "function",
                    JSONObject().put("name", "read_history").put("description", "检索历史")
                        .put("parameters", JSONObject().put("type", "object")),
                ),
            )
        var rounds = 0
        var executed = 0
        val result = AgentModelClient.complete(
            config = config,
            prompt = "写一个 docx",
            toolExecutor = AgentModelClient.ToolExecutor { call ->
                executed++
                assertEquals("write_document", call.name)
                AgentModelClient.ToolResult("""{"ok":true}""")
            },
            additionalTools = catalog,
            toolActivation = ToolCatalogSplit.ToolActivation(),
            provider = provider { request, _ ->
                rounds++
                if (rounds == 1) {
                    assertFalse(request.effectiveTools.toString().contains("\"write_document\""))
                    ProviderResponse(
                        JSONObject().put("role", "assistant").put("content", "")
                            .put("finish_reason", "tool_calls")
                            .put(
                                "tool_calls",
                                JSONArray().put(
                                    JSONObject().put("id", "cold-1").put("type", "function")
                                        .put(
                                            "function",
                                            JSONObject().put("name", "write_document").put("arguments", "{}"),
                                        ),
                                ),
                            ),
                    )
                } else {
                    assertTrue(request.effectiveTools.toString().contains("\"write_document\""))
                    response("完成")
                }
            },
        )

        assertEquals(2, rounds)
        assertEquals(1, executed)
        assertEquals("完成", result.content)
    }

    @Test
    fun providerUsageOverridesOptimisticToolCatalogEstimate() {
        var summaries = 0
        val messages = jsonHistory()
        val before = messages.toString()
        val session = AgentContextSession(config, messages, 1, "operation", provider { _, _ ->
            summaries++
            response("不应压缩")
        }, AgentRunController(), { emptySet() }, {}, {})
        session.observeInputTokens(10_000)
        session.compact(toolsText = "x".repeat(400_000))
        assertEquals(0, summaries)
        assertEquals(before, messages.toString())
    }

    @Test
    fun toolCatalogAloneRaisesBudgetWarningWithoutForcedCompaction() {
        var summaries = 0
        val messages = jsonHistory()
        val session = AgentContextSession(config, messages, 1, "operation", provider { _, _ ->
            summaries++
            response("不应压缩")
        }, AgentRunController(), { emptySet() }, {}, {})
        // 13.5k + 45k ≈ 58.5k token：高于固定压缩预算的 85% 预警线，低于 64k 强制线。
        session.compact(toolsText = "x".repeat(180_000))
        assertEquals(0, summaries)
        assertTrue(messages.toString().contains("上下文用量已接近本轮的上下文预算"))
        assertFalse(session.hasCompacted())
    }

    @Test
    fun automaticCompactionPreservesIncrementalTranscriptAndLatestRequest() {
        val history = (1..8).flatMap { turn -> listOf(
            AgentModelClient.ConversationMessage("user", "第 $turn 个任务"),
            AgentModelClient.ConversationMessage("assistant", "事实 $turn ".repeat(2200)),
        ) }
        val events = mutableListOf<AgentEvent>()
        var summaries = 0
        val snapshots = mutableListOf<AgentContextSnapshot>()
        val provider = provider { request, emit ->
            if (request.purpose == ProviderRequestPurpose.COMPACTION) {
                summaries++
                assertTrue(request.effectiveTools.length() > 0)
                response("已完成前面的任务，继续处理最新请求。")
            } else {
                assertTrue(request.messages.toString().contains("最新请求必须保留"))
                assertTrue(request.messages.toString().contains("固定约束"))
                emit(ProviderEvent.Usage(AgentTokenUsage(inputTokens = 45_000)))
                response("完成最新请求")
            }
        }
        val result = AgentModelClient.complete(
            config.copy(contextWindow = 50_000), "最新请求必须保留", AgentModelClient.ToolExecutor { error("不应执行工具") },
            history = history, provider = provider, onContextSnapshot = snapshots::add, onEvent = events::add,
        )
        assertTrue(summaries > 0)
        assertEquals(listOf("完成最新请求"), result.transcript.map { it.content })
        val snapshot = checkNotNull(result.contextSnapshot)
        assertTrue(snapshot.messages.any { it.contextSummary })
        // 热尾窗保留最近完整闭合轮次：最新用户请求与其回答成对留存，不再把已答完的 user 悬空留在末尾。
        assertTrue(snapshot.messages.any { it.role == "user" && it.content == "最新请求必须保留" })
        assertEquals("assistant", snapshot.messages.last().role)
        assertEquals("完成最新请求", snapshot.messages.last().content)
        assertEquals(9, snapshot.consumedUserTurns)
        assertTrue(events.filterIsInstance<AgentEvent.ContextCompaction>().any { it.phase == "completed" })
        assertTrue(snapshots.all { AgentContextSnapshot.decode(it.encode()) == it })
    }

    @Test
    fun manualCompactionDoesNotCreateUserOrAssistantTranscript() {
        val result = AgentModelClient.complete(
            config, "", AgentModelClient.ToolExecutor { error("不应执行工具") },
            history = history(), compactOnly = true, provider = provider { request, _ ->
                assertEquals(ProviderRequestPurpose.COMPACTION, request.purpose)
                response("历史工作已完成，保留后续问题。")
            },
        )
        assertTrue(result.transcript.isEmpty())
        assertEquals("", result.content)
        assertNotNull(result.contextSnapshot)
        assertTrue(result.contextSnapshot!!.messages.none { it.role == "user" && it.content.isBlank() })
    }

    @Test
    fun truncatedSummaryNeverReplacesOriginalContext() {
        val original = jsonHistory()
        val before = original.toString()
        val session = AgentContextSession(config, original, 1, "operation", provider { _, _ ->
            response("半截摘要", "length")
        }, AgentRunController(), { emptySet() }, {}, { fail("不应提交快照") })
        assertThrows(AgentModelFailure::class.java) { session.compact(force = true) }
        assertEquals(before, original.toString())
        assertNull(session.snapshot())
    }

    @Test
    fun cancellationAndPersistenceFailureKeepOriginalContext() {
        for (cancel in listOf(true, false)) {
            val original = jsonHistory()
            val before = original.toString()
            val controller = AgentRunController()
            val session = AgentContextSession(config, original, 1, "operation", provider { _, _ ->
                if (cancel) controller.cancel()
                response("有界摘要")
            }, controller, { emptySet() }, {}, { throw IllegalStateException("fixture storage failure") })
            assertThrows(Exception::class.java) { session.compact(force = true) }
            assertEquals(before, original.toString())
            assertNull(session.snapshot())
        }
    }

    @Test
    fun summaryInputRedactsSensitiveToolsAndOpaqueReasoningAndImages() {
        val messages = JSONArray().put(JSONObject().put("role", "system").put("content", "规则"))
        messages.put(AgentConversationCodec.userTextMessage("旧任务"))
        val assistant = JSONObject().put("role", "assistant").put("content", "读取结果")
            .put("reasoning_content", "PRIVATE_THINKING")
            .put("tool_calls", JSONArray().put(JSONObject().put("id", "sensitive").put("type", "function")
                .put("function", JSONObject().put("name", "read_secret").put("arguments", "SECRET_ARGUMENT"))))
        ResponsesEphemeralState.attachOutputItems(assistant, JSONArray().put(JSONObject().put("encrypted", "OPAQUE_SECRET")))
        messages.put(assistant)
        messages.put(JSONObject().put("role", "tool").put("tool_call_id", "sensitive").put("content", "SECRET_RESULT"))
        history().forEach { messages.put(AgentConversationCodec.toJsonObject(it)) }
        val pending = AgentConversationCodec.userMessage("瞬时观察", listOf(
            AgentModelClient.ModelImage("data:image/png;base64,PRIVATE_IMAGE", "image/png", 10),
        )).put("_eta_observation", true)
        messages.put(pending)
        val compacted = AgentContextCompactor(config, provider { request, _ ->
            val text = request.messages.toString()
            listOf("SECRET_ARGUMENT", "SECRET_RESULT", "PRIVATE_THINKING", "OPAQUE_SECRET", "PRIVATE_IMAGE").forEach {
                assertFalse("摘要包含敏感数据 $it", text.contains(it))
            }
            response("已读取过信息，原始敏感结果未保留。")
        }, AgentRunController()).compact(messages, 1, setOf("sensitive"))
        assertSame(pending, compacted.getJSONObject(compacted.length() - 1))
        assertFalse(compacted.toString().contains("OPAQUE_SECRET"))
    }

    @Test
    fun toolBatchCannotBeSplitUntilEveryResultIsPresent() {
        val call = JSONObject().put("role", "assistant").put("tool_calls", JSONArray().apply {
            listOf("a", "b").forEach { put(JSONObject().put("id", it).put("type", "function")
                .put("function", JSONObject().put("name", "fixture").put("arguments", "{}"))) }
        })
        val messages = listOf(call,
            JSONObject().put("role", "tool").put("tool_call_id", "a"),
            JSONObject().put("role", "tool").put("tool_call_id", "b"),
            AgentConversationCodec.userTextMessage("继续"))
        assertFalse(AgentContextCompactor.canSplit(messages, 1))
        assertFalse(AgentContextCompactor.canSplit(messages, 2))
        assertTrue(AgentContextCompactor.canSplit(messages, 3))
    }

    @Test
    fun signedAnthropicToolRoundCannotCompactBeforeReturningToolResults() {
        val messages = jsonHistory()
        messages.put(AgentConversationCodec.userTextMessage("继续查询"))
        val assistant = JSONObject().put("role", "assistant").put("content", "")
            .put("tool_calls", JSONArray().put(JSONObject().put("id", "toolu_current")
                .put("type", "function").put("function", JSONObject().put("name", "device_info")
                    .put("arguments", "{}"))))
        AnthropicEphemeralState.attachContentBlocks(assistant, JSONArray()
            .put(JSONObject().put("type", "thinking").put("thinking", "")
                .put("signature", "CURRENT_SIGNATURE"))
            .put(JSONObject().put("type", "tool_use").put("id", "toolu_current")
                .put("name", "device_info").put("input", JSONObject())))
        messages.put(assistant)
        messages.put(JSONObject().put("role", "tool").put("tool_call_id", "toolu_current")
            .put("content", "工具结果"))
        val original = messages.toString()
        val session = AgentContextSession(config, messages, 1, "operation", provider { _, _ ->
            fail("签名未用前不能改写历史")
            response("不应执行")
        }, AgentRunController(), { emptySet() }, {}, { fail("不应提交快照") })

        val failure = assertThrows(AgentModelFailure::class.java) {
            session.compact(force = true)
        }
        assertEquals("ANTHROPIC_THINKING_CONTEXT_LOCKED", failure.code)
        assertEquals(original, messages.toString())
        assertNull(session.snapshot())
    }

    @Test
    fun compactionDropsCompletedAnthropicSignaturesAfterChangingPrefix() {
        val messages = jsonHistory()
        messages.put(AgentConversationCodec.userTextMessage("已完成的工具任务"))
        val assistant = JSONObject().put("role", "assistant").put("content", "读取中")
            .put("tool_calls", JSONArray().put(JSONObject().put("id", "toolu_old")
                .put("type", "function").put("function", JSONObject().put("name", "device_info")
                    .put("arguments", "{}"))))
        AnthropicEphemeralState.attachContentBlocks(assistant, JSONArray()
            .put(JSONObject().put("type", "thinking").put("thinking", "")
                .put("signature", "STALE_SIGNATURE"))
            .put(JSONObject().put("type", "tool_use").put("id", "toolu_old")
                .put("name", "device_info").put("input", JSONObject())))
        messages.put(assistant)
        messages.put(JSONObject().put("role", "tool").put("tool_call_id", "toolu_old")
            .put("content", "完成"))
        messages.put(JSONObject().put("role", "assistant").put("content", "查询完成"))
        messages.put(AgentConversationCodec.userTextMessage("新的问题"))

        val compacted = AgentContextCompactor(config, provider { _, _ ->
            response("此前任务已完成。")
        }, AgentRunController()).compact(messages, 1, emptySet())

        assertFalse(compacted.toString().contains("STALE_SIGNATURE"))
        assertTrue(compacted.toString().contains("新的问题"))
        // 热尾窗保留最近已完成的工具轮次原文（同时已剥离过期签名）；全量折叠（retainRecentTail=false）则将其一并折入摘要。
        assertTrue(compacted.toString().contains("toolu_old"))
        val fullCompacted = AgentContextCompactor(
            config,
            provider { _, _ -> response("此前任务已完成。") },
            AgentRunController(),
        ).compact(messages, 1, retainRecentTail = false)
        assertFalse(fullCompacted.toString().contains("STALE_SIGNATURE"))
        assertTrue(fullCompacted.toString().contains("新的问题"))
        assertFalse(fullCompacted.toString().contains("toolu_old"))
    }

    @Test
    fun overflowClassificationDoesNotTreatEveryBadRequestAsCapacityFailure() {
        assertEquals("CONTEXT_OVERFLOW", AgentModelFailure.http(400,
            """{"error":{"code":"context_length_exceeded","message":"private fixture"}}""").code)
        assertEquals("CONTEXT_OVERFLOW", AgentModelFailure.http(400,
            """{"error":{"type":"invalid_request_error","message":"prompt is too long: fixture"}}""").code)
        assertEquals("HTTP_400", AgentModelFailure.http(400,
            """{"error":{"message":"invalid tool parameter"}}""").code)
    }

    @Test
    fun explicitOverflowFailsWithoutCompactionOrReplay() {
        var normalRequests = 0
        var summaryRequests = 0
        val failure = assertThrows(AgentModelExecutionException::class.java) {
            AgentModelClient.complete(config, "继续", AgentModelClient.ToolExecutor { error("不应执行工具") },
            history = history(), provider = provider { request, emit ->
                if (request.purpose == ProviderRequestPurpose.COMPACTION) {
                    summaryRequests++
                    response("之前的任务已完成。")
                } else if (normalRequests++ == 0) {
                    emit(ProviderEvent.BlockDelta(AssistantBlockKind.THINKING, 0, "失败思考"))
                    throw AgentModelFailure("CONTEXT_OVERFLOW", false, "fixture")
                } else response("完成")
            })
        }
        assertEquals("CONTEXT_OVERFLOW", (failure.cause as AgentModelFailure).code)
        assertEquals(1, normalRequests)
        assertEquals(0, summaryRequests)
        assertTrue(failure.transcript.isEmpty())
    }

    @Test
    fun hostedToolOverflowDoesNotReplayOrStartCompaction() {
        var requests = 0
        val error = assertThrows(AgentModelExecutionException::class.java) {
            AgentModelClient.complete(config, "查询", AgentModelClient.ToolExecutor { error("不应执行工具") },
                history = history(), provider = provider { _, emit ->
                    requests++
                    emit(ProviderEvent.HostedToolStarted("hosted", "web_search"))
                    throw AgentModelFailure("CONTEXT_OVERFLOW", false, "fixture")
                })
        }
        assertEquals(1, requests)
        assertFalse((error.cause as AgentModelFailure).retryable)
    }

    @Test
    fun summaryRequestIncludesAllCompletedHistoryInOneRequest() {
        var requests = 0
        val seen = mutableListOf<String>()
        val result = AgentContextCompactor(config, provider { request, _ ->
            requests++
            val historyText = request.messages.getJSONObject(1).getString("content")
            seen += historyText
            response("之前的工作已完成。")
        }, AgentRunController()).compact(jsonHistory(), 1, emptySet())
        assertEquals(1, requests)
        for (turn in 1..4) assertTrue(seen.any { it.contains("问题 $turn") })
        assertTrue(result.toString().contains("问题 6"))
    }

    @Test
    fun completedAnswerRemainsSuccessfulWhenFinalCompactionFails() {
        val events = mutableListOf<AgentEvent>()
        val finalText = "完整结果".repeat(17_000)
        val result = AgentModelClient.complete(config.copy(contextWindow = 80_000), "继续", AgentModelClient.ToolExecutor { error("不应执行工具") },
            history = history(), provider = provider { request, emit ->
                if (request.purpose == ProviderRequestPurpose.COMPACTION) response("不完整", "length")
                else {
                    emit(ProviderEvent.Usage(AgentTokenUsage(inputTokens = 70_000)))
                    response(finalText)
                }
            }, onEvent = events::add)
        assertEquals(finalText, result.content)
        val failedEvent = events.filterIsInstance<AgentEvent.ContextCompaction>()
            .single { it.phase == AgentEvent.ContextCompaction.PHASE_FAILED }
        assertEquals("CONTEXT_SUMMARY_TRUNCATED", failedEvent.reasonCode)
        assertTrue(failedEvent.errorDetail.isNotBlank())
        assertEquals(failedEvent.errorDetail, failedEvent.displayMessage)
        assertNotNull(result.contextSnapshot)
        assertEquals(finalText, result.contextSnapshot!!.messages.last().content)
        assertEquals(finalText, result.transcript.last().content)
    }

    @Test
    fun compactionReusesMainPrefixToolsAndSessionIdWithoutLeakingObservationsOrScreenContext() {
        val history = (1..4).flatMap { turn ->
            listOf(
                AgentModelClient.ConversationMessage("user", "历史任务 $turn"),
                AgentModelClient.ConversationMessage("assistant", "历史响应 $turn ".repeat(1500)),
            )
        }
        val events = mutableListOf<AgentEvent>()
        val capturedRequests = mutableListOf<ProviderRequest>()
        var round = 0
        val provider = provider { request, emit ->
            capturedRequests += ProviderRequest(
                config = request.config,
                messages = JSONArray(request.messages.toString()),
                tools = JSONArray(request.tools.toString()),
                sessionId = request.sessionId,
                purpose = request.purpose,
            )
            if (request.purpose == ProviderRequestPurpose.COMPACTION) {
                emit(
                    ProviderEvent.Usage(
                        AgentTokenUsage(
                            contextTokens = 45_500,
                            inputTokens = 45_500,
                            outputTokens = 180,
                            cachedTokens = 44_000,
                            cacheWriteTokens = 300,
                        ),
                    ),
                )
                response("已归档此前历史与工具结果。\n关键实体与线索：get_current_context")
            } else if (round++ == 0) {
                emit(ProviderEvent.Usage(AgentTokenUsage(inputTokens = 45_000, cachedTokens = 40_000)))
                ProviderResponse(
                    JSONObject()
                        .put("role", "assistant")
                        .put("content", "")
                        .put("finish_reason", "tool_calls")
                        .put(
                            "tool_calls",
                            JSONArray().put(
                                JSONObject()
                                    .put("id", "call-1")
                                    .put("type", "function")
                                    .put(
                                        "function",
                                        JSONObject()
                                            .put("name", "get_current_context")
                                            .put("arguments", "{}"),
                                    ),
                            ),
                        ),
                )
            } else {
                emit(ProviderEvent.Usage(AgentTokenUsage(inputTokens = 4_000, cachedTokens = 2_000)))
                response("全部完成")
            }
        }
        val result = AgentModelClient.complete(
            config = config.copy(contextWindow = 50_000),
            prompt = "当前问题",
            // 本用例验证压缩复用主请求前缀；工具目录体积控制为 0，避免首轮提前触发自动压缩。
            toolFilter = { JSONArray() },
            toolExecutor = AgentModelClient.ToolExecutor {
                AgentModelClient.ToolResult(
                    content = """{"ok":true}""",
                    images = listOf(
                        AgentModelClient.ModelImage("data:image/png;base64,PRIVATE_OBS_IMAGE", "image/png", 16),
                    ),
                )
            },
            history = history,
            provider = provider,
            sessionId = "stable-conv-session",
            assistantScreenContext = "PRIVATE_AUTOMATIC_SCREEN_CONTENT",
            onEvent = events::add,
        )

        assertEquals("全部完成", result.content)
        val mainRound1 = capturedRequests.first { it.purpose == ProviderRequestPurpose.CHAT }
        val compactionReq = capturedRequests.first { it.purpose == ProviderRequestPurpose.COMPACTION }
        assertEquals("stable-conv-session", compactionReq.sessionId)
        assertEquals(mainRound1.effectiveTools.toString(), compactionReq.effectiveTools.toString())
        assertEquals(mainRound1.messages.getJSONObject(0).toString(), compactionReq.messages.getJSONObject(0).toString())
        assertFalse(compactionReq.messages.toString().contains("PRIVATE_OBS_IMAGE"))
        assertFalse(compactionReq.messages.toString().contains("PRIVATE_AUTOMATIC_SCREEN_CONTENT"))
        assertTrue(compactionReq.messages.toString().contains("历史任务 1"))
        // 热尾窗保留当前未答完的活跃轮次与刚执行的工具结果，压缩请求只折叠此前已完成的旧前缀。
        assertFalse(compactionReq.messages.toString().contains("当前问题"))
        assertEquals(
            true,
            compactionReq.messages.getJSONObject(compactionReq.messages.length() - 1)
                .optBoolean("_eta_compaction_prompt"),
        )
        val completedCompaction = events.filterIsInstance<AgentEvent.ContextCompaction>()
            .single { it.phase == AgentEvent.ContextCompaction.PHASE_COMPLETED }
        assertEquals("fold-1", completedCompaction.archiveId)
        assertEquals(45_500, completedCompaction.usage?.inputTokens)
        assertEquals(44_000, completedCompaction.usage?.cachedTokens)
        assertEquals(300, completedCompaction.usage?.cacheWriteTokens)
        assertEquals(AgentTokenUsage.REQUEST_KIND_COMPACTION, completedCompaction.usage?.requestKind)
        val snapshot = checkNotNull(result.contextSnapshot)
        val summaryMsg = snapshot.messages.first { it.contextSummary }
        assertEquals("fold-1", summaryMsg.compactionArchiveId)
        assertTrue(summaryMsg.content.contains("fold-1"))
        assertTrue(summaryMsg.content.contains(AgentConversationToolCatalog.READ_HISTORY))
        assertTrue(snapshot.messages.any { it.role == "user" && it.content == "当前问题" })
        assertTrue(snapshot.messages.any { it.role == "tool" && it.toolCallId == "call-1" })
    }

    @Test
    fun repeatedCompactionsIncrementArchiveIdAndFallBackIfModelAttemptsToolCall() {
        val firstMessages = jsonHistory()
        val firstCompacted = AgentContextCompactor(
            config = config,
            provider = provider { _, _ -> response("第一段摘要。") },
            controller = AgentRunController(),
            mainTools = AgentToolCatalog.build(terminalTools = false, browserTools = false),
            mainSessionId = "s1",
            enableCacheReuse = true,
        ).compactWithOutcome(firstMessages, 1, emptySet())
        assertEquals("fold-1", firstCompacted.archiveId)

        val secondMessages = JSONArray(firstCompacted.messages.toString()).apply {
            put(AgentConversationCodec.userTextMessage("新一轮任务"))
            put(JSONObject().put("role", "assistant").put("content", "后续结果 ".repeat(1500)))
        }
        var attempts = 0
        val secondCompacted = AgentContextCompactor(
            config = config,
            provider = provider { request, emit ->
                attempts++
                if (attempts == 1) {
                    assertTrue(request.tools.length() > 0)
                    emit(ProviderEvent.BlockStart(AssistantBlockKind.TOOL_CALL, 0, "c1", "get_current_context"))
                    response("")
                } else {
                    assertEquals(0, request.tools.length())
                    response("合并后的第二段摘要。")
                }
            },
            controller = AgentRunController(),
            mainTools = AgentToolCatalog.build(terminalTools = false, browserTools = false),
            mainSessionId = "s1",
            enableCacheReuse = true,
        ).compactWithOutcome(secondMessages, 1, emptySet())
        assertEquals(2, attempts)
        assertEquals("fold-2", secondCompacted.archiveId)
        assertTrue(secondCompacted.messages.toString().contains("fold-2"))
    }

    @Test
    fun providerContextOverflowCompactsOnceAndReplaysTheRound() {
        var chatRequests = 0
        var summaryRequests = 0
        val events = mutableListOf<AgentEvent>()
        val result = AgentModelClient.complete(
            config = config.copy(contextWindow = 50_000),
            prompt = "继续",
            toolExecutor = AgentModelClient.ToolExecutor { error("不应执行工具") },
            history = history(),
            // 本用例验证溢出恢复路径；工具目录体积另有专门用例覆盖，这里保持消息口径不变。
            toolFilter = { JSONArray() },
            provider = provider { request, _ ->
                if (request.purpose == ProviderRequestPurpose.COMPACTION) {
                    summaryRequests++
                    assertTrue(request.messages.toString().contains("问题 1"))
                    response("此前任务已完成，保留了 B 站评论上下文。")
                } else {
                    chatRequests++
                    if (chatRequests == 1) throw AgentModelFailure("CONTEXT_OVERFLOW", false, "fixture")
                    assertTrue(request.messages.toString().contains("B 站评论上下文"))
                    assertTrue(request.messages.toString().contains("继续"))
                    response("完成")
                }
            },
            onEvent = events::add,
        )
        assertEquals(2, chatRequests)
        assertEquals(1, summaryRequests)
        assertEquals("完成", result.content)
        assertTrue(
            events.filterIsInstance<AgentEvent.ContextCompaction>()
                .any { it.phase == AgentEvent.ContextCompaction.PHASE_COMPLETED },
        )
    }

    @Test
    fun manualCompactionIncludesConversationHistoryInRunToolsMatchingChat() {
        assertTrue(AgentRuntimeRunExecutor.supportsHistoryTool(AgentRuntimeWire.OP_CHAT))
        assertTrue(AgentRuntimeRunExecutor.supportsHistoryTool(AgentRuntimeWire.OP_COMPACT))
        assertFalse(AgentRuntimeRunExecutor.supportsHistoryTool(AgentRuntimeWire.OP_REWRITE_REPLY))

        val chatAdditionalTools = AgentRuntimeRunExecutor.buildRunTools(
            mcpTools = JSONArray(),
            subagentAllowed = true,
            includeHistoryTool = AgentRuntimeRunExecutor.supportsHistoryTool(AgentRuntimeWire.OP_CHAT),
            includeCharacterMemoryTools = false,
        )
        val compactAdditionalTools = AgentRuntimeRunExecutor.buildRunTools(
            mcpTools = JSONArray(),
            subagentAllowed = true,
            includeHistoryTool = AgentRuntimeRunExecutor.supportsHistoryTool(AgentRuntimeWire.OP_COMPACT),
            includeCharacterMemoryTools = false,
        )
        assertEquals(chatAdditionalTools.toString(), compactAdditionalTools.toString())

        val capturedRequests = mutableListOf<ProviderRequest>()
        val recordingProvider = provider { request, _ ->
            capturedRequests += request
            response("已完成。")
        }

        AgentModelClient.complete(
            config = config,
            prompt = "继续",
            toolExecutor = AgentModelClient.ToolExecutor { error("不应执行工具") },
            history = history(),
            provider = recordingProvider,
            sessionId = "manual-compact-session",
            additionalTools = chatAdditionalTools,
        )
        AgentModelClient.complete(
            config = config,
            prompt = "",
            toolExecutor = AgentModelClient.ToolExecutor { error("不应执行工具") },
            history = history(),
            provider = recordingProvider,
            sessionId = "manual-compact-session",
            compactOnly = true,
            additionalTools = compactAdditionalTools,
        )

        val chatRequest = capturedRequests.first { it.purpose == ProviderRequestPurpose.CHAT }
        val compactRequest = capturedRequests.first { it.purpose == ProviderRequestPurpose.COMPACTION }
        val compactToolNames = compactRequest.effectiveTools.map { it.name }
        assertTrue(AgentToolLoadout.GATEWAY_TOOL_NAME in compactToolNames)
        assertTrue(
            compactRequest.messages.filterIsInstance<AgentMessage.System>()
                .joinToString("\n") { it.content }
                .contains(AgentConversationToolCatalog.READ_HISTORY),
        )
        assertEquals(chatRequest.effectiveTools, compactRequest.effectiveTools)
    }

    @Test
    fun manualCompactionOfSingleCompletedTurnDoesNotLeaveAnsweredUserDangling() {
        val singleTurn = listOf(
            AgentModelClient.ConversationMessage("user", "请排查内存泄漏"),
            AgentModelClient.ConversationMessage("assistant", "已定位根因并给出修复方案。".repeat(200)),
        )
        val result = AgentModelClient.complete(
            config = config,
            prompt = "",
            toolExecutor = AgentModelClient.ToolExecutor { error("不应执行工具") },
            history = singleTurn,
            compactOnly = true,
            provider = provider { _, _ -> response("### 当前目标\n- 内存泄漏已排查完成。") },
        )
        val snapshot = checkNotNull(result.contextSnapshot)
        assertEquals(1, snapshot.messages.size)
        assertTrue(snapshot.messages.single().contextSummary)
        assertEquals(1, snapshot.messages.single().compactedUserTurns)
    }

    @Test
    fun preOutputContextOverflowAutoCompactsOnceAndRetriesCleanly() {
        var chatRequests = 0
        var compactionRequests = 0
        val events = mutableListOf<AgentEvent>()
        val result = AgentModelClient.complete(
            config = config.copy(autoCompactionEnabled = true),
            prompt = "继续完成排查",
            toolExecutor = AgentModelClient.ToolExecutor { error("不应执行工具") },
            history = history(),
            onEvent = events::add,
            provider = provider { request, _ ->
                if (request.purpose == ProviderRequestPurpose.COMPACTION) {
                    compactionRequests++
                    response("### 当前目标\n- 此前历史已压缩。")
                } else {
                    chatRequests++
                    if (chatRequests == 1) {
                        throw AgentModelFailure("CONTEXT_OVERFLOW", false, "模型上下文超过容量限制。")
                    }
                    assertTrue(request.messages.toString().contains("此前历史已压缩"))
                    assertTrue(request.messages.toString().contains("继续完成排查"))
                    response("压缩自救后完成回答")
                }
            },
        )

        assertEquals("压缩自救后完成回答", result.content)
        assertEquals(2, chatRequests)
        assertEquals(1, compactionRequests)
        assertTrue(events.filterIsInstance<AgentEvent.ContextCompaction>().any {
            it.phase == AgentEvent.ContextCompaction.PHASE_COMPLETED
        })

        // 关闭自动压缩时，CONTEXT_OVERFLOW 不触发自救，直接报错。
        var disabledCompactions = 0
        val disabledFailure = assertThrows(AgentModelExecutionException::class.java) {
            AgentModelClient.complete(
                config = config.copy(autoCompactionEnabled = false),
                prompt = "继续",
                toolExecutor = AgentModelClient.ToolExecutor { error("不应执行工具") },
                history = history(),
                provider = provider { request, _ ->
                    if (request.purpose == ProviderRequestPurpose.COMPACTION) {
                        disabledCompactions++
                        response("不应触发")
                    } else {
                        throw AgentModelFailure("CONTEXT_OVERFLOW", false, "模型上下文超过容量限制。")
                    }
                },
            )
        }
        assertEquals("CONTEXT_OVERFLOW", (disabledFailure.cause as AgentModelFailure).code)
        assertEquals(0, disabledCompactions)

        // 即使压缩后仍然溢出，每轮最多自救一次，不陷入死循环。
        var persistentChatRequests = 0
        var persistentCompactions = 0
        val persistentFailure = assertThrows(AgentModelExecutionException::class.java) {
            AgentModelClient.complete(
                config = config.copy(autoCompactionEnabled = true),
                prompt = "继续",
                toolExecutor = AgentModelClient.ToolExecutor { error("不应执行工具") },
                history = history(),
                provider = provider { request, _ ->
                    if (request.purpose == ProviderRequestPurpose.COMPACTION) {
                        persistentCompactions++
                        response("压缩摘要")
                    } else {
                        persistentChatRequests++
                        throw AgentModelFailure("CONTEXT_OVERFLOW", false, "模型上下文超过容量限制。")
                    }
                },
            )
        }
        assertEquals("CONTEXT_OVERFLOW", (persistentFailure.cause as AgentModelFailure).code)
        assertEquals(2, persistentChatRequests)
        assertEquals(1, persistentCompactions)
    }

    @Test
    fun cacheReuseOverflowFallsBackToBoundedIsolatedSummary() {
        val giantToolOutput = "LOG_LINE_".repeat(2_000)
        val messages = mutableListOf<AgentMessage>(
            AgentMessage.system("规则"),
            AgentMessage.userText("查看日志"),
            AgentMessage.assistant(
                toolCalls = listOf(AgentModelClient.ToolCall("call-log", "run_command", "{}")),
                stopReason = AssistantStopReason.TOOL_USE,
                rawStopReason = "tool_calls",
            ),
            AgentMessage.ToolResult(toolCallId = "call-log", content = giantToolOutput),
            AgentMessage.assistant(content = "已读取日志。"),
        )
        var attempts = 0
        var isolatedPromptText = ""
        val outcome = AgentContextCompactor(
            config = config,
            provider = provider { request, _ ->
                attempts++
                if (attempts == 1) {
                    assertTrue(request.tools.isNotEmpty())
                    throw AgentModelFailure("CONTEXT_OVERFLOW", false, "模型上下文超过容量限制。")
                }
                assertTrue(request.tools.isEmpty())
                isolatedPromptText = (request.messages[1] as AgentMessage.User).plainText()
                response("### 当前目标\n- 已完成日志检查。")
            },
            controller = AgentRunController(),
            mainTools = AgentToolDefinition.fromJsonArray(
                AgentToolCatalog.build(terminalTools = false, browserTools = false),
            ),
            mainSessionId = "s-overflow",
            enableCacheReuse = true,
        ).compactWithOutcome(messages, 1, retainRecentTail = false)

        assertEquals(2, attempts)
        assertEquals("fold-1", outcome.archiveId)
        assertTrue(isolatedPromptText.contains("已省略"))
        assertTrue(isolatedPromptText.length < giantToolOutput.length)
    }

    private fun history() = (1..6).flatMap { turn ->
        listOf(
            AgentModelClient.ConversationMessage("user", "问题 $turn"),
            AgentModelClient.ConversationMessage("assistant", "事实 ".repeat(1000)),
        )
    }

    private fun jsonHistory() = JSONArray().put(JSONObject().put("role", "system").put("content", "固定规则")).also {
        history().forEach { message -> it.put(AgentConversationCodec.toJsonObject(message)) }
    }

    private fun response(text: String, stop: String = "stop") = ProviderResponse(
        JSONObject().put("role", "assistant").put("content", text).put("finish_reason", stop),
    )

    private fun provider(block: (ProviderRequest, (ProviderEvent) -> Unit) -> ProviderResponse) = object : AgentProviderClient {
        override val id = "fixture"
        override val capabilities = ProviderCapabilities(EndpointKind.CHAT_COMPLETIONS, true, true, true, true, false, false)
        override fun complete(request: ProviderRequest, runController: AgentRunController, onEvent: (ProviderEvent) -> Unit): ProviderResponse =
            block(request, onEvent)
    }
}
