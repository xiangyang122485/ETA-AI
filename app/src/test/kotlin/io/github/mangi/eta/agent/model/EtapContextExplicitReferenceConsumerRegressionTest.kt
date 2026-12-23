package io.github.mangi.eta.agent.model

import android.app.Application
import android.os.Bundle
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.model.provider.AgentModelExecutionException
import io.github.mangi.eta.agent.model.provider.AgentModelFailure
import io.github.mangi.eta.agent.model.provider.AgentProviderClient
import io.github.mangi.eta.agent.model.provider.EndpointKind
import io.github.mangi.eta.agent.model.provider.ProviderCapabilities
import io.github.mangi.eta.agent.model.provider.ProviderEvent
import io.github.mangi.eta.agent.model.provider.ProviderRequest
import io.github.mangi.eta.agent.model.provider.ProviderRequestPurpose
import io.github.mangi.eta.agent.model.provider.ProviderResponse
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.agent.runtime.AgentTokenUsage
import io.github.mangi.eta.agent.runtime.archive.AgentRunCheckpointStore
import io.github.mangi.eta.agent.runtime.ipc.AgentEvent
import io.github.mangi.eta.agent.runtime.ipc.AgentRuntimeWire
import io.github.mangi.eta.data.db.EtaDatabase
import io.github.mangi.eta.plugin.ContextSourceBinding
import io.github.mangi.eta.plugin.EtapPackageRepository
import io.github.mangi.eta.plugin.MemoryPluginStateStore
import io.github.mangi.eta.plugin.PluginCapability
import io.github.mangi.eta.plugin.PluginHost
import io.github.mangi.eta.ui.model.AgentChatHomeUiState
import io.github.mangi.eta.ui.state.AgentRuntimeHistoryReducer
import io.github.mangi.eta.ui.state.ContextSourceSelection
import io.github.mangi.eta.ui.state.currentContextSourceReference
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class EtapContextExplicitReferenceConsumerRegressionTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun selectionIsRequestOnlyEvenThroughCheckpointCompactionAndNextTurn() {
        val archives = installArchives()
        val selection = archives.select(SELECTED_OWNER)
        val history = (1..8).flatMap { turn ->
            listOf(
                AgentModelClient.ConversationMessage("user", "Earlier question $turn"),
                AgentModelClient.ConversationMessage("assistant", "Earlier fact $turn. ".repeat(160)),
            )
        }
        val request = request(archives.consume(selection), history).let { it.copy(
            config = it.config.copy(autoCompactionEnabled = true),
        ) }
        val wire = AgentRuntimeWire.toBundle(request, emptyList())
        val withoutSelection = AgentRuntimeWire.toBundle(request.copy(explicitContextReference = null), emptyList())
        val referenceKeys = setOf("context_owner_id", "context_source_id")
        assertEquals(referenceKeys, wire.keySet() - withoutSelection.keySet())
        assertEquals(SELECTED_OWNER, wire.getString("context_owner_id"))
        assertEquals(SOURCE_ID, wire.getString("context_source_id"))
        (wire.keySet() - referenceKeys).forEach { key ->
            assertEquals("Selection changed unrelated IPC field $key", withoutSelection.get(key).toString(), wire.get(key).toString())
        }
        archives.assertNoBodies("request IPC", wire.payload())
        val received = AgentRuntimeWire.runRequestFromBundle(wire)
        assertEquals(SELECTED_OWNER to SOURCE_ID, received.explicitContextReference)

        val app = RuntimeEnvironment.getApplication()
        val provider = RecordingProvider(forceCompaction = true)
        val access = HostAccess(archives.host)
        assertTrue(AgentRunCheckpointStore.start(app, received))
        try {
            var eventIndex = 0
            val result = complete(
                received, provider, access,
                onTranscript = { AgentRunCheckpointStore.saveTranscript(app, received.runId, it) },
                onSnapshot = { AgentRunCheckpointStore.saveContext(app, received.runId, it) },
                onEvent = { AgentRunCheckpointStore.append(app, received.runId, eventIndex++, it) },
            )
            assertEquals(listOf(SELECTED_OWNER to SOURCE_ID), access.lookups)
            archives.assertOnlySelected(provider.requests.single { it.purpose == ProviderRequestPurpose.CHAT }, SELECTED_OWNER)
            val summaries = provider.requests.filter { it.purpose == ProviderRequestPurpose.COMPACTION }
            assertTrue("Expected a real compaction provider request", summaries.isNotEmpty())
            summaries.forEach { archives.assertNoBodies("summary request", it.messages.toString()) }
            assertTrue(result.transcript.any { it.role == "assistant" && it.content == ANSWER })
            archives.assertNoBodies("returned transcript", result.transcript.toString())

            val stored = runBlocking(Dispatchers.IO) {
                EtaDatabase.get(app).runtimeRunDao().inFlightRuns().single { it.run.runId == received.runId }
            }
            assertTrue(stored.run.transcriptJson.contains(ANSWER))
            assertTrue(stored.run.contextSnapshotJson.isNotBlank())
            assertTrue(stored.events.isNotEmpty())
            archives.assertNoBodies("raw checkpoint and events", stored.toString())
            val checkpoint = AgentRunCheckpointStore.list(app).single { it.runId == received.runId }
            assertTrue(checkpoint.transcript.any { it.role == "assistant" && it.content == ANSWER })
            val snapshot = requireNotNull(checkpoint.contextSnapshot)
            assertTrue(snapshot.messages.any { it.contextSummary })
            val resultWire = AgentRuntimeWire.toBundle(AgentRuntimeWire.RunResult(
                runId = received.runId, ok = true, content = ANSWER,
                transcript = result.transcript, contextSnapshot = requireNotNull(result.contextSnapshot),
            ))
            archives.assertNoBodies("result IPC", resultWire.payload())
            val returned = AgentRuntimeWire.runResultFromBundle(resultWire)
            val state = AgentRuntimeHistoryReducer.apply(
                state = AgentChatHomeUiState(
                    messages = emptyList(), history = received.history, input = "", isStreaming = false, thinkingEnabled = false,
                ),
                runId = received.runId,
                additions = returned.transcript,
                snapshot = returned.contextSnapshot,
            ).state
            assertTrue(state.history.any { it.contextSummary })
            archives.assertNoBodies("committed history", state.history.toString())
            archives.assertNoBodies("committed history", state.history.toString())
            archives.assertNoBodies("committed journal", state.journal.toString())

            val next = request(archives.consume(selection), state.history, prompt = "Follow up without a selection")
            assertNull(next.explicitContextReference)
            val nextAccess = HostAccess(archives.host)
            val nextProvider = RecordingProvider()
            complete(next, nextProvider, nextAccess)
            assertTrue("Unselected sources must not be looked up or opened", nextAccess.lookups.isEmpty() && nextAccess.checks == 0)
            val nextMessages = nextProvider.requests.single().messages.toString()
            assertFalse(nextMessages.contains(archives.body(SELECTED_OWNER)))
            assertTrue(nextMessages.contains(next.prompt))
            archives.assertNoBodies("next provider request", nextMessages)
        } finally {
            AgentRunCheckpointStore.remove(app, received.runId)
            EtaDatabase.closeForTests()
        }
    }

    @Test
    fun revokedOwnerIsUnavailableEvenWhenAnotherOwnerStillHasTheSameSourceId() {
        val archives = installArchives()
        val request = request(archives.consume(archives.select(SELECTED_OWNER)))
        assertEquals(SELECTED_OWNER to SOURCE_ID, request.explicitContextReference)
        archives.host.revokeCapabilities(SELECTED_OWNER, CONTEXT_GRANT)
        assertEquals(listOf(OTHER_OWNER), archives.host.activeContextSources().map { it.ownerId })

        assertRejected(archives, request, HostAccess(archives.host), "CONTEXT_REFERENCE_UNAVAILABLE")
        val provider = RecordingProvider()
        val access = HostAccess(archives.host)
        complete(request(archives.consume(archives.select(OTHER_OWNER))), provider, access)
        assertEquals(listOf(OTHER_OWNER to SOURCE_ID), access.lookups)
        archives.assertOnlySelected(provider.requests.single(), OTHER_OWNER)
    }

    @Test
    fun reauthorizationBeforeFirstDispatchRejectsOldBindingAndRequiresFreshSelection() {
        val archives = installArchives()
        val oldSelection = archives.select(SELECTED_OWNER)
        val request = request(archives.consume(archives.select(SELECTED_OWNER)))
        val originalGeneration = requireNotNull(archives.host.activationGeneration(SELECTED_OWNER))
        val access = HostAccess(archives.host) { checkNumber ->
            // Lookup and request assembly succeeded; change the grant at the final pre-dispatch check.
            if (checkNumber == 3) {
                archives.host.revokeCapabilities(SELECTED_OWNER, CONTEXT_GRANT)
                archives.host.grantCapabilities(SELECTED_OWNER, CONTEXT_GRANT)
                archives.host.enable(SELECTED_OWNER, manual = true)
            }
        }

        assertRejected(archives, request, access, "CONTEXT_REFERENCE_STALE")
        assertEquals(3, access.checks)
        assertTrue(requireNotNull(archives.host.activationGeneration(SELECTED_OWNER)) > originalGeneration)
        assertEquals(setOf(SELECTED_OWNER, OTHER_OWNER), archives.host.activeContextSources().map { it.ownerId }.toSet())
        val staleSelection = archives.consume(oldSelection)
        assertNull("An old descriptor must not silently bind to either active owner", staleSelection)
        val unselectedAccess = HostAccess(archives.host)
        val unselectedProvider = RecordingProvider()
        complete(request(staleSelection), unselectedProvider, unselectedAccess)
        assertTrue(unselectedAccess.lookups.isEmpty())
        archives.assertNoBodies("request after stale selection was discarded", unselectedProvider.requests.single().messages.toString())

        val freshAccess = HostAccess(archives.host)
        val freshProvider = RecordingProvider()
        complete(request(archives.consume(archives.select(SELECTED_OWNER))), freshProvider, freshAccess)
        assertEquals(listOf(SELECTED_OWNER to SOURCE_ID), freshAccess.lookups)
        archives.assertOnlySelected(freshProvider.requests.single(), SELECTED_OWNER)
    }

    private fun assertRejected(archives: Archives, request: AgentRuntimeWire.RunRequest, access: HostAccess, code: String) {
        val provider = RecordingProvider()
        val error = assertThrows(AgentModelExecutionException::class.java) { complete(request, provider, access) }
        val failure = error.cause as AgentModelFailure
        assertEquals(code, failure.code)
        assertFalse(failure.retryable)
        assertEquals(listOf(SELECTED_OWNER to SOURCE_ID), access.lookups)
        assertTrue("A rejected explicit reference must not dispatch any provider request", provider.requests.isEmpty())
        assertNull(error.contextSnapshot)
        archives.assertNoBodies("failed transcript", error.transcript.toString())
    }

    private fun request(
        reference: Pair<String, String>?,
        history: List<AgentModelClient.ConversationMessage> = emptyList(),
        prompt: String = "Answer the current question",
    ): AgentRuntimeWire.RunRequest {
        val runId = UUID.randomUUID().toString()
        return AgentRuntimeWire.RunRequest(
            runId = runId,
            prompt = prompt,
            config = AgentModelClient.ModelConfig(
                baseUrl = "https://example.invalid/v1", apiKey = "fixture", model = "fixture", systemPrompt = "Rules",
                contextWindow = 128_000, autoCompactionEnabled = false,
            ),
            images = emptyList(), history = history,
            handoff = AgentRuntimeWire.EntryHandoff(runId, AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE, "conversation"),
            explicitContextReference = reference,
        )
    }

    private fun complete(
        request: AgentRuntimeWire.RunRequest,
        provider: RecordingProvider,
        access: HostAccess,
        onTranscript: (List<AgentModelClient.ConversationMessage>) -> Unit = {},
        onSnapshot: (AgentContextSnapshot) -> Unit = {},
        onEvent: (AgentEvent) -> Unit = {},
    ) = AgentModelClient.complete(
        config = request.config, prompt = request.prompt, history = request.history,
        provider = provider, toolExecutor = AgentModelClient.ToolExecutor { error("No tools expected") },
        operationId = request.runId, explicitContextReference = request.explicitContextReference,
        contextReferenceAccess = access, onTranscript = onTranscript, onContextSnapshot = onSnapshot, onEvent = onEvent,
    )

    private fun installArchives(): Archives {
        val host = PluginHost(
            store = MemoryPluginStateStore(), grantedCapabilities = CONTEXT_GRANT, requireExplicitCapabilityGrants = true,
        )
        val repository = EtapPackageRepository(temporaryFolder.newFolder("installed"))
        val bodies = linkedMapOf(
            OTHER_OWNER to "ETAP_OTHER_${UUID.randomUUID()}",
            SELECTED_OWNER to "ETAP_SELECTED_${UUID.randomUUID()}",
        )
        for ((owner, body) in bodies) {
            val manifest = JSONObject().put("id", owner).put("name", "External reference fixture")
                .put("version", "1.0.0").put("runtime", "JS").put("defaultEnabled", false).put("maxCrashes", 1)
                .put("capabilities", JSONArray().put(PluginCapability.CONTEXT))
            val source = JSONObject().put("sourceId", SOURCE_ID).put("title", "Shared source title").put("text", body)
            val payload = JSONObject().put("manifest", manifest)
                .put("context", JSONObject().put("version", 1).put("sources", JSONArray().put(source)))
            val archive = temporaryFolder.newFile("$owner.etap")
            ZipOutputStream(archive.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("manifest.json"))
                zip.write(payload.toString().toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
            val installed = archive.inputStream().use { repository.install(it) }
            host.registerInstalledPackage(installed.packageDefinition, imported = true)
            host.grantCapabilities(owner, CONTEXT_GRANT)
            host.enable(owner, manual = true)
        }
        assertEquals(bodies.keys.map { it to SOURCE_ID }.toSet(), host.activeContextSources().map { it.ownerId to it.sourceId }.toSet())
        return Archives(host, bodies)
    }

    private class Archives(val host: PluginHost, private val bodies: Map<String, String>) {
        fun body(owner: String): String = bodies.getValue(owner)

        fun select(owner: String): ContextSourceSelection {
            val active = host.activeContextSources()
            return ContextSourceSelection().apply { select(active.single { it.ownerId == owner && it.sourceId == SOURCE_ID }, active) }
        }

        fun consume(selection: ContextSourceSelection): Pair<String, String>? {
            val active = host.activeContextSources()
            return currentContextSourceReference(selection.consume(active), active)
        }

        fun assertOnlySelected(request: ProviderRequest, owner: String) {
            assertEquals(ProviderRequestPurpose.CHAT, request.purpose)
            val body = bodies.getValue(owner)
            val messages = request.messages
            val reference = (0 until messages.length()).map(messages::getJSONObject)
                .single { it.optString("content").contains(body) }
            assertEquals("system", reference.getString("role"))
            val data = JSONObject(reference.getString("content").substringAfter('{').let { "{$it" })
            assertEquals(owner, data.getString("owner"))
            assertEquals(SOURCE_ID, data.getString("source_id"))
            assertEquals(body, data.getString("text"))
            assertEquals(requireNotNull(host.activationGeneration(owner)).toLong(), data.getLong("generation"))
            bodies.filterKeys { it != owner }.values.forEach {
                assertFalse("Unselected owner body reached the model", messages.toString().contains(it))
            }
        }

        fun assertNoBodies(surface: String, payload: String) {
            assertFalse("Context body reached $surface", bodies.values.any { it in payload })
        }
    }

    private class HostAccess(
        private val host: PluginHost,
        private val beforeCheck: (Int) -> Unit = {},
    ) : AgentContextReferenceAccess {
        val lookups = mutableListOf<Pair<String, String>>()
        var checks = 0
            private set

        override fun find(ownerId: String, sourceId: String): ContextSourceBinding? {
            lookups += ownerId to sourceId
            return host.findContextSource(ownerId, sourceId)
        }

        override fun <T : Any> withCurrent(binding: ContextSourceBinding, publish: () -> T): T? {
            beforeCheck(++checks)
            return host.withCurrentContextSource(binding, publish)
        }
    }

    private class RecordingProvider(private val forceCompaction: Boolean = false) : AgentProviderClient {
        override val id = "etap-context-explicit-reference-fixture"
        override val capabilities = ProviderCapabilities(EndpointKind.CHAT_COMPLETIONS, true, true, false, false, false, false)
        val requests = mutableListOf<ProviderRequest>()

        override fun complete(
            request: ProviderRequest,
            runController: AgentRunController,
            onEvent: (ProviderEvent) -> Unit,
        ): ProviderResponse {
            requests += request.copy(messages = JSONArray(request.messages.toString()))
            val content = when (request.purpose) {
                ProviderRequestPurpose.CHAT -> {
                    if (forceCompaction) onEvent(ProviderEvent.Usage(AgentTokenUsage(inputTokens = 120_000)))
                    ANSWER
                }
                ProviderRequestPurpose.COMPACTION -> "Summary of earlier facts"
                else -> error("Unexpected request purpose: ${request.purpose}")
            }
            return ProviderResponse(JSONObject().put("role", "assistant").put("content", content).put("finish_reason", "stop"))
        }
    }

    private fun Bundle.payload(): String = keySet().joinToString { key -> "$key=${get(key)}" }

    private companion object {
        const val SELECTED_OWNER = "dev.context.regression.selected"
        const val OTHER_OWNER = "dev.context.regression.other"
        const val SOURCE_ID = "policy.shared"
        const val ANSWER = "Completed the selected-reference turn"
        val CONTEXT_GRANT = setOf(PluginCapability.CONTEXT)
    }
}
