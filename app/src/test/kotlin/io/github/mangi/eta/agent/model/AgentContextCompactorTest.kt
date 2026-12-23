package io.github.mangi.eta.agent.model

import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.model.provider.AgentModelFailure
import io.github.mangi.eta.agent.model.provider.AgentProviderClient
import io.github.mangi.eta.agent.model.provider.EndpointKind
import io.github.mangi.eta.agent.model.provider.ProviderCapabilities
import io.github.mangi.eta.agent.model.provider.ProviderEvent
import io.github.mangi.eta.agent.model.provider.ProviderRequest
import io.github.mangi.eta.agent.model.provider.ProviderResponse
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.plugin.EtaPlugin
import io.github.mangi.eta.plugin.MemoryPluginStateStore
import io.github.mangi.eta.plugin.PluginCapability
import io.github.mangi.eta.plugin.PluginContext
import io.github.mangi.eta.plugin.PluginHost
import io.github.mangi.eta.plugin.PluginManifest
import io.github.mangi.eta.plugin.PluginRuntime
import io.github.mangi.eta.plugin.policy.CompactionPolicy
import io.github.mangi.eta.plugin.policy.DefaultCompactionPolicy
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class AgentContextCompactorTest {
    private fun user(text: String): JSONObject = JSONObject().put("role", "user").put("content", text)

    private fun assistant(): JSONObject = JSONObject().put("role", "assistant").put("content", "ok")

    private fun compactionHost(policy: CompactionPolicy): PluginHost = PluginHost(
        store = MemoryPluginStateStore(),
        grantedCapabilities = setOf(PluginCapability.SERVICES),
    ).apply {
        register(
            PluginManifest(
                id = "core.compaction",
                name = "Compaction policy fixture",
                version = "1.0.0",
                runtime = PluginRuntime.BUILTIN,
                defaultEnabled = true,
                capabilities = setOf(PluginCapability.SERVICES),
            ),
            object : EtaPlugin {
                override fun enable(context: PluginContext) {
                    context.provide(CompactionPolicy::class.java, policy)
                }
            },
        )
        startAll()
    }

    private fun compactableHistory(): JSONArray = JSONArray()
        .put(JSONObject().put("role", "system").put("content", "rules"))
        .put(user("要求" + "x".repeat(1_000)))
        .put(JSONObject().put("role", "assistant").put("content", "结果" + "y".repeat(1_000)))
        .put(user("继续" + "z".repeat(1_000)))
        .put(JSONObject().put("role", "assistant").put("content", "完成" + "w".repeat(1_000)))

    @Test
    fun keepsEarlierUsersVerbatimInOrder() {
        val digest = AgentContextCompactor.earlierUserDigest(
            listOf(user("第一条要求：只用中文回答"), assistant(), user("第二条：不要删数据")),
            skip = null,
        )

        assertTrue(digest, digest.contains("第一条要求：只用中文回答"))
        assertTrue(digest, digest.contains("第二条：不要删数据"))
        assertTrue(digest, digest.indexOf("第一条") < digest.indexOf("第二条"))
    }

    @Test
    fun truncatesLongMessagesButSaysSo() {
        val long = "长".repeat(2_000)
        val digest = AgentContextCompactor.earlierUserDigest(listOf(user(long)), skip = null)

        assertTrue(digest, digest.contains("长".repeat(500)))
        assertFalse(digest, digest.contains("长".repeat(600)))
        assertTrue(digest, digest.contains("…"))
    }

    @Test
    fun keepsNewestConstraintsWithinTheBudget() {
        val folded = (0 until 20).map { index -> user("第${index}条" + "要".repeat(1_000)) }

        val digest = AgentContextCompactor.earlierUserDigest(folded, skip = null)

        assertTrue(digest.length < 9_000)
        assertTrue(digest, digest.contains("第19条"))
        assertFalse(digest, digest.contains("第0条"))
        assertTrue(digest, digest.indexOf("第19条") > digest.indexOf("第10条"))
    }

    @Test
    fun skipsObservationsAndTheProtectedUser() {
        val observation = user("屏幕观察").put("_eta_observation", true)
        val protected = user("当前请求")
        val digest = AgentContextCompactor.earlierUserDigest(
            listOf(user("旧约束"), observation, assistant(), protected),
            skip = protected,
        )

        assertTrue(digest, digest.contains("旧约束"))
        assertFalse(digest, digest.contains("屏幕观察"))
        assertFalse(digest, digest.contains("当前请求"))
    }

    @Test
    fun emptyWhenThereAreNoEarlierUsers() {
        val digest = AgentContextCompactor.earlierUserDigest(listOf(assistant()), skip = null)
        assertTrue(digest.isEmpty())
    }

    @Test
    fun toolLedgerKeepsCompletedStepsAndDropsBase64Payload() {
        val call = JSONObject()
            .put("id", "c1")
            .put("type", "function")
            .put(
                "function",
                JSONObject()
                    .put("name", "mcp_call")
                    .put(
                        "arguments",
                        JSONObject()
                            .put("tool", "gitee_create_file")
                            .put("path", "README.md")
                            .put("content", "SGVsbG8gR2l0ZWU=")
                            .toString(),
                    ),
            )
        val ledger = AgentContextCompactor.toolLedger(
            listOf(
                AgentModelClient.ConversationMessage(
                    role = "assistant",
                    toolCallsJson = JSONArray().put(call).toString(),
                ),
                AgentModelClient.ConversationMessage(
                    role = "tool",
                    toolCallId = "c1",
                    content = JSONObject().put("ok", false).put("message", "HTTP 400").toString(),
                ),
            ),
        )

        assertTrue(ledger, ledger.contains("mcp_call"))
        assertTrue(ledger, ledger.contains("README.md"))
        assertTrue(ledger, ledger.contains("失败"))
        assertFalse(ledger, ledger.contains("SGVsbG8"))
    }

    @Test
    fun sensitiveToolResultsKeepOutcomeAndSizeWithoutContent() {
        val call = JSONObject()
            .put("id", "m1")
            .put("type", "function")
            .put(
                "function",
                JSONObject()
                    .put("name", "mcp_call")
                    .put("arguments", JSONObject().put("server", "fs").put("tool", "read_file").toString()),
            )
        val ledger = AgentContextCompactor.toolLedger(
            listOf(
                AgentModelClient.ConversationMessage(
                    role = "assistant",
                    toolCallsJson = JSONArray().put(call).toString(),
                ),
                AgentModelClient.ConversationMessage(
                    role = "tool",
                    toolCallId = "m1",
                    content = "TOP_SECRET_PAYLOAD",
                ),
            ),
            sensitiveIds = setOf("m1"),
        )

        assertTrue(ledger, ledger.contains("mcp_call"))
        assertTrue(ledger, ledger.contains("成功"))
        assertTrue(ledger, ledger.contains("18 字符"))
        assertFalse(ledger, ledger.contains("TOP_SECRET_PAYLOAD"))
    }

    @Test
    fun keepsTheLastTwoToolBatchesOutOfTheFoldEnd() {
        val history = mutableListOf<JSONObject>()
        history += AgentConversationCodec.userTextMessage("开始")
        repeat(4) { batch ->
            history += JSONObject().put("role", "assistant").put("content", "").put(
                "tool_calls",
                JSONArray().put(
                    JSONObject().put("id", "call-$batch").put("type", "function")
                        .put("function", JSONObject().put("name", "fixture").put("arguments", "{}")),
                ),
            )
            history += JSONObject()
                .put("role", "tool")
                .put("tool_call_id", "call-$batch")
                .put("content", "{}")
        }

        val end = checkNotNull(AgentContextCompactor.foldEnd(history))

        // 第 3、4 个批次（index 5 起）留在原文，只折叠更早的完整历史。
        assertEquals(5, end)
        assertTrue(AgentContextCompactor.canSplit(history, end))
    }

    @Test
    fun compactionKeepsDeterministicProgressWhenSummaryOnlyRepeatsTheRequest() {
        val messages = JSONArray().put(JSONObject().put("role", "system").put("content", "固定规则"))
        repeat(9) { index -> messages.put(user("第${index}条要求" + "要".repeat(290))) }
        // 三个工具批次：最早的写文件失败折进摘要，后两个留在原文。
        for (batch in 0 until 3) {
            val callId = "c$batch"
            val call = JSONObject().put("id", callId).put("type", "function")
                .put(
                    "function",
                    JSONObject().put("name", "write_file")
                        .put(
                            "arguments",
                            JSONObject().put("path", "README.md").put("content", "SGVsbG8=").toString(),
                        ),
                )
            messages.put(
                JSONObject().put("role", "assistant").put("content", "")
                    .put("tool_calls", JSONArray().put(call)),
            )
            messages.put(
                JSONObject().put("role", "tool").put("tool_call_id", callId)
                    .put("content", JSONObject().put("ok", false).put("message", "HTTP 400").toString()),
            )
        }

        val compacted = AgentContextCompactor(
            AgentModelClient.ModelConfig(
                baseUrl = "https://example.invalid", apiKey = "fixture", model = "fixture",
                systemPrompt = "固定规则", contextWindow = 128_000,
            ),
            provider { _, _ -> response("用户要求把 README 和许可证提交到 Gitee。") },
            AgentRunController(),
        ).compact(messages, 1, emptySet())

        val summaryContent = AgentConversationCodec.transcript(compacted, 1)
            .first { it.contextSummary }
            .content
        assertTrue(summaryContent, summaryContent.contains("确定性执行记录"))
        assertTrue(summaryContent, summaryContent.contains("write_file"))
        assertTrue(summaryContent, summaryContent.contains("README.md"))
        assertTrue(summaryContent, summaryContent.contains("失败"))
        assertFalse(summaryContent, summaryContent.contains("SGVsbG8="))
    }

    @Test
    fun stalePluginSummaryIsDiscardedAndDefaultPolicyBuildsDeterministicCheckpoint() {
        val host = compactionHost(object : CompactionPolicy by DefaultCompactionPolicy {
            override val maxSummaryChars = 1_000
            override val toolLedgerMaxEntries = 5
        })
        val settings = AgentPluginPolicyAccess.compaction(host)
        assertEquals(5, settings.toolLedgerMaxEntries)

        val compacted = AgentContextCompactor(
            AgentModelClient.ModelConfig(
                baseUrl = "https://example.invalid", apiKey = "fixture", model = "fixture",
                systemPrompt = "rules", contextWindow = 128_000,
            ),
            provider { _, _ ->
                host.disable("core.compaction")
                response("STALE_PLUGIN_SUMMARY")
            },
            AgentRunController(),
            compactionSettings = settings,
        ).compactWithOutcome(compactableHistory(), 1, emptySet(), allowFallback = true).messages

        val summary = AgentConversationCodec.transcript(compacted, 1).first { it.contextSummary }.content
        assertTrue(summary, summary.contains("压缩策略已变更"))
        assertFalse(summary, summary.contains("STALE_PLUGIN_SUMMARY"))
        assertEquals(DefaultCompactionPolicy.toolLedgerMaxEntries, settings.toolLedgerMaxEntries)
        assertFalse(settings.isCurrent())
    }

    @Test
    fun staleSummaryDuringBlockedProviderIsRejectedAndOriginalHistoryRemainsUncompacted() {
        val host = compactionHost(object : CompactionPolicy by DefaultCompactionPolicy {
            override val maxSummaryChars = 1_000
        })
        val settings = AgentPluginPolicyAccess.compaction(host)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val messages = compactableHistory()
        val original = messages.toString()
        var result: AgentContextCompactor.CompactionOutcome? = null
        var failure: Throwable? = null
        val worker = Thread {
            try {
                result = AgentContextCompactor(
                    AgentModelClient.ModelConfig(
                        baseUrl = "https://example.invalid", apiKey = "fixture", model = "fixture",
                        systemPrompt = "rules", contextWindow = 128_000,
                    ),
                    provider { _, _ ->
                        entered.countDown()
                        check(release.await(5, TimeUnit.SECONDS))
                        response("LATE_PLUGIN_SUMMARY")
                    },
                    AgentRunController(),
                    compactionSettings = settings,
                ).compactWithOutcome(messages, 1, emptySet(), allowFallback = false)
            } catch (caught: Throwable) {
                failure = caught
            }
        }
        worker.start()
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            host.disable("core.compaction")
        } finally {
            release.countDown()
            worker.join(TimeUnit.SECONDS.toMillis(5))
        }

        assertFalse("worker must finish", worker.isAlive)
        assertNull(result)
        assertEquals("CONTEXT_POLICY_STALE", (failure as? io.github.mangi.eta.agent.model.provider.AgentModelFailure)?.code)
        assertEquals(original, messages.toString())
        assertFalse(messages.toString().contains("_eta_context_summary"))
    }

    @Test
    fun sessionRejectsPolicyInvalidatedAfterCompactorReturnsBeforeArchiveCommit() {
        val host = compactionHost(object : CompactionPolicy by DefaultCompactionPolicy {
            override val maxSummaryChars = 1_000
        })
        val settings = AgentPluginPolicyAccess.compaction(host)
        val messages = compactableHistory()
        val original = messages.toString()
        val beforeCommit = CountDownLatch(1)
        val releaseCommit = CountDownLatch(1)
        var snapshotPublishes = 0
        var failure: Throwable? = null
        val session = AgentContextSession(
            config = AgentModelClient.ModelConfig(
                baseUrl = "https://example.invalid", apiKey = "fixture", model = "fixture",
                systemPrompt = "rules", contextWindow = 128_000,
            ),
            messages = messages,
            systemCount = 1,
            operationId = "stale-archive-commit",
            provider = provider { _, _ -> response("PLUGIN_SUMMARY_MUST_NOT_COMMIT") },
            runController = AgentRunController(),
            sensitiveIds = { emptySet() },
            onEvent = {},
            onContextSnapshot = { snapshotPublishes++ },
            compactionSettingsProvider = { settings },
            beforeCompactionCommit = {
                beforeCommit.countDown()
                check(releaseCommit.await(5, TimeUnit.SECONDS))
            },
        )
        val worker = Thread {
            try {
                session.compact(force = true)
            } catch (caught: Throwable) {
                failure = caught
            }
        }
        worker.start()
        try {
            assertTrue("session must pause after Compactor returns", beforeCommit.await(5, TimeUnit.SECONDS))
            host.disable("core.compaction")
        } finally {
            releaseCommit.countDown()
            worker.join(TimeUnit.SECONDS.toMillis(5))
        }

        assertFalse("session worker must finish", worker.isAlive)
        assertEquals("CONTEXT_POLICY_STALE", (failure as? AgentModelFailure)?.code)
        assertEquals(original, messages.toString())
        assertFalse(messages.toString().contains("PLUGIN_SUMMARY_MUST_NOT_COMMIT"))
        assertFalse(messages.toString().contains("_eta_context_summary"))
        assertEquals(0, snapshotPublishes)
        assertNull(session.snapshot())
        assertFalse(session.hasCompacted())
    }

    @Test
    fun staleSummaryUsesDeterministicCheckpointOnlyWhenFallbackIsAllowed() {
        val host = compactionHost(object : CompactionPolicy by DefaultCompactionPolicy {
            override val maxSummaryChars = 1_000
        })
        val settings = AgentPluginPolicyAccess.compaction(host)
        val messages = compactableHistory()
        val compacted = AgentContextCompactor(
            AgentModelClient.ModelConfig(
                baseUrl = "https://example.invalid", apiKey = "fixture", model = "fixture",
                systemPrompt = "rules", contextWindow = 128_000,
            ),
            provider { _, _ ->
                host.disable("core.compaction")
                response("STALE_PLUGIN_SUMMARY")
            },
            AgentRunController(),
            compactionSettings = settings,
        ).compactWithOutcome(messages, 1, emptySet(), allowFallback = true).messages

        val summary = AgentConversationCodec.transcript(compacted, 1).first { it.contextSummary }.content
        assertTrue(summary, summary.contains("压缩策略已变更"))
        assertFalse(summary, summary.contains("STALE_PLUGIN_SUMMARY"))
        assertEquals(DefaultCompactionPolicy.toolLedgerMaxEntries, settings.toolLedgerMaxEntries)
        assertEquals(DefaultCompactionPolicy.toolLedgerBudgetChars, settings.toolLedgerBudgetChars)
        assertEquals(DefaultCompactionPolicy.compactLedgerMaxEntries, settings.compactLedgerMaxEntries)
        assertEquals(DefaultCompactionPolicy.compactLedgerBudgetChars, settings.compactLedgerBudgetChars)
        assertEquals(DefaultCompactionPolicy.maxSummaryChars, settings.maxSummaryChars)
        assertFalse(settings.isCurrent())
    }

    @Test
    fun defaultPolicyBindingUsesDefaultLedgerBudgets() {
        val settings = AgentPluginPolicyAccess.compaction(source = null)
        val foldedTranscript = (0 until 45).flatMap { index ->
            val call = JSONObject().put("id", "t$index").put("type", "function").put(
                "function",
                JSONObject().put("name", "fixture")
                    .put("arguments", JSONObject().put("path", "entry-$index").toString()),
            )
            listOf(
                AgentModelClient.ConversationMessage(
                    role = "assistant",
                    toolCallsJson = JSONArray().put(call).toString(),
                ),
                AgentModelClient.ConversationMessage(
                    role = "tool",
                    toolCallId = "t$index",
                    content = "R".repeat(500),
                ),
            )
        }

        val defaultLedger = AgentContextCompactor.toolLedger(
            foldedTranscript,
            maxEntries = settings.toolLedgerMaxEntries,
            budgetChars = settings.toolLedgerBudgetChars,
        )
        val compactLedger = AgentContextCompactor.toolLedger(
            foldedTranscript,
            maxEntries = settings.compactLedgerMaxEntries,
            budgetChars = settings.compactLedgerBudgetChars,
        )

        assertEquals(null, settings.binding.ownerId)
        assertEquals(DefaultCompactionPolicy.toolLedgerMaxEntries, settings.toolLedgerMaxEntries)
        assertEquals(DefaultCompactionPolicy.toolLedgerBudgetChars, settings.toolLedgerBudgetChars)
        assertEquals(DefaultCompactionPolicy.compactLedgerMaxEntries, settings.compactLedgerMaxEntries)
        assertEquals(DefaultCompactionPolicy.compactLedgerBudgetChars, settings.compactLedgerBudgetChars)
        assertEquals(DefaultCompactionPolicy.maxSummaryChars, settings.maxSummaryChars)
        val defaultEntries = defaultLedger.lineSequence().filter { it.startsWith("- ") }.toList()
        val compactEntries = compactLedger.lineSequence().filter { it.startsWith("- ") }.toList()
        assertTrue(defaultEntries.isNotEmpty())
        assertTrue(compactEntries.isNotEmpty())
        assertTrue(defaultEntries.size <= DefaultCompactionPolicy.toolLedgerMaxEntries)
        assertTrue(compactEntries.size <= DefaultCompactionPolicy.compactLedgerMaxEntries)
        assertTrue(defaultEntries.sumOf { it.length + 1 } <= DefaultCompactionPolicy.toolLedgerBudgetChars)
        assertTrue(compactEntries.sumOf { it.length + 1 } <= DefaultCompactionPolicy.compactLedgerBudgetChars)
    }

    private fun provider(block: (ProviderRequest, (ProviderEvent) -> Unit) -> ProviderResponse) =
        object : AgentProviderClient {
            override val id = "fixture"
            override val capabilities =
                ProviderCapabilities(EndpointKind.CHAT_COMPLETIONS, true, true, true, true, false, false)

            override fun complete(
                request: ProviderRequest,
                runController: AgentRunController,
                onEvent: (ProviderEvent) -> Unit,
            ): ProviderResponse = block(request, onEvent)
        }

    private fun response(text: String) = ProviderResponse(
        JSONObject().put("role", "assistant").put("content", text).put("finish_reason", "stop"),
    )
}
