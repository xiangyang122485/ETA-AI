package io.github.mangi.eta.agent.model

import android.app.Application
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
import io.github.mangi.eta.agent.runtime.AgentRunCancelledException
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
import io.github.mangi.eta.ui.state.ContextSourceSelection
import io.github.mangi.eta.ui.state.currentContextSourceReference
import java.io.ByteArrayOutputStream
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
class EtapContextRunBoundaryTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun exactOwnerAndSourceReachOnlySelectedRequestAndNeverBecomeNextTurnHistory() {
        val archives = archives()
        val selection = archives.select()
        val active = archives.host.activeContextSources()
        assertEquals(2, active.count { it.sourceId == SOURCE })
        val history = (1..8).flatMap { turn ->
            listOf(
                AgentModelClient.ConversationMessage("user", "Earlier question $turn"),
                AgentModelClient.ConversationMessage("assistant", "Earlier fact ".repeat(1500)),
            )
        }
        val request = runRequest(selection, archives, history)
        assertEquals(OWNER to SOURCE, request.explicitContextReference)
        val wire = AgentRuntimeWire.toBundle(request, emptyList())
        archives.assertNoBodies("IPC payload", wire.keySet().joinToString { wire.get(it).toString() })
        val received = AgentRuntimeWire.runRequestFromBundle(wire)
        assertEquals(OWNER to SOURCE, received.explicitContextReference)
        val provider = RecordingProvider { purpose, onEvent ->
            when (purpose) {
                ProviderRequestPurpose.CHAT -> {
                    onEvent(ProviderEvent.Usage(AgentTokenUsage(inputTokens = 120_000)))
                    answer("Selected turn complete")
                }
                ProviderRequestPurpose.COMPACTION -> answer("Summary of earlier facts")
                else -> error("Unexpected request purpose: $purpose")
            }
        }
        val app = RuntimeEnvironment.getApplication()
        assertTrue(AgentRunCheckpointStore.start(app, received))
        try {
            var eventIndex = 0
            val access = HostAccess(archives.host)
            val result = complete(
                received, provider, access,
                onTranscript = { AgentRunCheckpointStore.saveTranscript(app, received.runId, it) },
                onSnapshot = { AgentRunCheckpointStore.saveContext(app, received.runId, it) },
                onEvent = { AgentRunCheckpointStore.append(app, received.runId, eventIndex++, it) },
            )
            assertEquals(listOf(OWNER to SOURCE), access.lookups)
            val chat = provider.requests.single { it.first == ProviderRequestPurpose.CHAT }.second
            archives.assertSelected(chat)
            val summaries = provider.requests.filter { it.first == ProviderRequestPurpose.COMPACTION }
            assertTrue("compaction must make a request", summaries.isNotEmpty())
            assertTrue(provider.requests.any { it.first == ProviderRequestPurpose.CHAT })
            summaries.forEach { archives.assertNoBodies("compaction prompt", it.second.toString()) }
            val snapshot = requireNotNull(result.contextSnapshot)
            assertTrue(snapshot.messages.isNotEmpty())
            archives.assertNoBodies("snapshot", snapshot.encode())
            archives.assertNoBodies("transcript", AgentConversationCodec.encodeTranscriptForStorage(result.transcript))

            val stored = runBlocking(Dispatchers.IO) {
                EtaDatabase.get(app).runtimeRunDao().inFlightRuns().single { it.run.runId == received.runId }
            }
            assertTrue(stored.run.transcriptJson.contains("Selected turn complete"))
            assertTrue(stored.run.contextSnapshotJson.isNotBlank())
            assertTrue(stored.events.isNotEmpty())
            archives.assertNoBodies("raw checkpoint", stored.toString())

            val next = runRequest(selection, archives, snapshot.messages).copy(
                config = request.config.copy(autoCompactionEnabled = false),
                prompt = "Follow up without selecting a context source",
            )
            assertNull(next.explicitContextReference)
            val nextProvider = RecordingProvider()
            val nextAccess = HostAccess(archives.host)
            complete(next, nextProvider, nextAccess)
            assertTrue("no selection must not look up any active source", nextAccess.lookups.isEmpty())
            val nextMessages = nextProvider.requests.single().second.toString()
            assertTrue(nextMessages.contains("Follow up without selecting a context source"))
            archives.assertNoBodies("next request built from snapshot history", nextMessages)
        } finally {
            AgentRunCheckpointStore.remove(app, received.runId)
        }
    }

    @Test
    fun revocationBetweenProviderAttemptsDoesNotRetryOrChooseTheOtherOwner() {
        assertRetryFailsClosed(reauthorize = false)
    }

    @Test
    fun reauthorizationBetweenProviderAttemptsDoesNotRefreshTheStaleRunBinding() {
        assertRetryFailsClosed(reauthorize = true)
    }

    @Test
    fun cancellationAfterArchiveLookupPreventsAnyProviderRequest() {
        val archives = archives()
        val request = runRequest(archives.select(), archives)
        val controller = AgentRunController()
        val access = HostAccess(archives.host, beforeGate = controller::cancel)
        val provider = RecordingProvider()
        val failure = assertThrows(AgentModelExecutionException::class.java) {
            complete(request, provider, access, controller)
        }
        assertTrue(failure.cause is AgentRunCancelledException)
        assertEquals(listOf(OWNER to SOURCE), access.lookups)
        assertTrue(provider.requests.isEmpty())
        assertNull(failure.contextSnapshot)
        archives.assertNoBodies("cancelled transcript", AgentConversationCodec.encodeTranscriptForStorage(failure.transcript))
    }

    private fun assertRetryFailsClosed(reauthorize: Boolean) {
        val archives = archives()
        val request = runRequest(archives.select(), archives)
        val originalGeneration = requireNotNull(archives.host.activationGeneration(OWNER))
        val access = HostAccess(archives.host)
        val provider = RecordingProvider { _, _ ->
            throw AgentModelFailure("FIXTURE_RETRY", true, "Retry fixture", retryAfterMs = 0L)
        }
        val failure = assertThrows(AgentModelExecutionException::class.java) {
            complete(request, provider, access, onEvent = { event ->
                if (event is AgentEvent.ModelRetryScheduled) {
                    archives.host.revokeCapabilities(OWNER, CONTEXT_GRANT)
                    if (reauthorize) {
                        archives.host.grantCapabilities(OWNER, CONTEXT_GRANT)
                        archives.host.enable(OWNER, manual = true)
                    }
                }
            })
        }
        val cause = failure.cause as AgentModelFailure
        assertEquals("CONTEXT_REFERENCE_STALE", cause.code)
        assertFalse(cause.retryable)
        assertEquals("a retry must not resolve the pair again", listOf(OWNER to SOURCE), access.lookups)
        val (purpose, messages) = provider.requests.single()
        assertEquals(ProviderRequestPurpose.CHAT, purpose)
        archives.assertSelected(messages)
        assertTrue(archives.host.activeContextSources().any { it.ownerId == OTHER_OWNER && it.sourceId == SOURCE })
        if (reauthorize) {
            assertTrue(requireNotNull(archives.host.activationGeneration(OWNER)) > originalGeneration)
        } else {
            assertNull(archives.host.findContextSource(OWNER, SOURCE))
        }
        assertNull(failure.contextSnapshot)
        archives.assertNoBodies("failed transcript", AgentConversationCodec.encodeTranscriptForStorage(failure.transcript))
    }

    private fun runRequest(
        selection: ContextSourceSelection,
        archives: ContextArchives,
        history: List<AgentModelClient.ConversationMessage> = emptyList(),
    ): AgentRuntimeWire.RunRequest {
        val active = archives.host.activeContextSources()
        val runId = UUID.randomUUID().toString()
        return AgentRuntimeWire.RunRequest(
            runId = runId,
            prompt = "Use the selected reference",
            config = AgentModelClient.ModelConfig(
                baseUrl = "https://example.invalid/v1",
                apiKey = "fixture",
                model = "fixture",
                systemPrompt = "Rules",
                contextWindow = 128_000,
            ),
            images = emptyList(),
            history = history,
            handoff = AgentRuntimeWire.EntryHandoff(runId, AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE, "conversation"),
            explicitContextReference = currentContextSourceReference(selection.consume(active), active),
        )
    }

    private fun complete(
        request: AgentRuntimeWire.RunRequest,
        provider: RecordingProvider,
        access: HostAccess,
        controller: AgentRunController = AgentRunController(),
        onTranscript: (List<AgentModelClient.ConversationMessage>) -> Unit = {},
        onSnapshot: (AgentContextSnapshot) -> Unit = {},
        onEvent: (AgentEvent) -> Unit = {},
    ) = AgentModelClient.complete(
        config = request.config,
        prompt = request.prompt,
        history = request.history,
        toolExecutor = AgentModelClient.ToolExecutor { error("No tool execution expected") },
        provider = provider,
        runController = controller,
        operationId = request.runId,
        explicitContextReference = request.explicitContextReference,
        contextReferenceAccess = access,
        onTranscript = onTranscript,
        onContextSnapshot = onSnapshot,
        onEvent = onEvent,
    )

    private fun archives(): ContextArchives {
        val host = PluginHost(
            store = MemoryPluginStateStore(),
            grantedCapabilities = CONTEXT_GRANT,
            requireExplicitCapabilityGrants = true,
        )
        val repository = EtapPackageRepository(temporaryFolder.newFolder("installed"))
        val selected = "ETAP_SELECTED_${UUID.randomUUID()}"
        val other = "ETAP_OTHER_${UUID.randomUUID()}"
        for ((owner, text) in listOf(OTHER_OWNER to other, OWNER to selected)) {
            val installed = archive(owner, text).inputStream().use { repository.install(it) }
            host.registerInstalledPackage(installed.packageDefinition, imported = true)
            host.grantCapabilities(owner, CONTEXT_GRANT)
            host.enable(owner, manual = true)
        }
        return ContextArchives(host, selected, other)
    }

    private fun archive(owner: String, text: String): ByteArray {
        val manifest = JSONObject()
            .put("id", owner)
            .put("name", "Static context sample")
            .put("version", "1.0.0")
            .put("runtime", "JS")
            .put("defaultEnabled", false)
            .put("maxCrashes", 1)
            .put("capabilities", JSONArray().put(PluginCapability.CONTEXT))
        val source = JSONObject().put("sourceId", SOURCE).put("title", "Reference").put("text", text)
        val payload = JSONObject().put("manifest", manifest)
            .put("context", JSONObject().put("version", 1).put("sources", JSONArray().put(source)))
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(payload.toString().toByteArray(Charsets.UTF_8))
            zip.closeEntry()
        }
        return bytes.toByteArray()
    }

    private class ContextArchives(val host: PluginHost, val selected: String, val other: String) {
        fun select(): ContextSourceSelection {
            val active = host.activeContextSources()
            return ContextSourceSelection().apply {
                select(active.single { it.ownerId == OWNER && it.sourceId == SOURCE }, active)
            }
        }

        fun assertSelected(messages: JSONArray) {
            val entry = (0 until messages.length()).map(messages::getJSONObject)
                .single { it.optString("content").contains(selected) }
            assertEquals("system", entry.getString("role"))
            val content = entry.getString("content")
            val reference = JSONObject(content.substring(content.indexOf('{')))
            assertEquals(OWNER, reference.getString("owner"))
            assertEquals(SOURCE, reference.getString("source_id"))
            assertEquals(selected, reference.getString("text"))
            assertFalse("same source ID from another owner must not be sent", messages.toString().contains(other))
        }

        fun assertNoBodies(surface: String, payload: String) {
            assertFalse("$surface contains a Context source body", payload.contains(selected) || payload.contains(other))
        }
    }

    private class HostAccess(
        private val host: PluginHost,
        private val beforeGate: () -> Unit = {},
    ) : AgentContextReferenceAccess {
        val lookups = mutableListOf<Pair<String, String>>()

        override fun find(ownerId: String, sourceId: String): ContextSourceBinding? {
            lookups += ownerId to sourceId
            return host.findContextSource(ownerId, sourceId)
        }

        override fun <T : Any> withCurrent(binding: ContextSourceBinding, publish: () -> T): T? {
            beforeGate()
            return host.withCurrentContextSource(binding, publish)
        }
    }

    private class RecordingProvider(
        private val respond: (ProviderRequestPurpose, (ProviderEvent) -> Unit) -> ProviderResponse = { _, _ -> answer("Done") },
    ) : AgentProviderClient {
        override val id = "etap-context-run-boundary"
        override val capabilities = ProviderCapabilities(EndpointKind.CHAT_COMPLETIONS, true, true, false, false, false, false)
        val requests = mutableListOf<Pair<ProviderRequestPurpose, JSONArray>>()

        override fun complete(
            request: ProviderRequest,
            runController: AgentRunController,
            onEvent: (ProviderEvent) -> Unit,
        ): ProviderResponse {
            requests += request.purpose to JSONArray(request.messages.toString())
            return respond(request.purpose, onEvent)
        }
    }

    private companion object {
        const val OWNER = "dev.context.selected"
        const val OTHER_OWNER = "dev.context.other"
        const val SOURCE = "policy.ref"
        val CONTEXT_GRANT = setOf(PluginCapability.CONTEXT)

        fun answer(text: String) = ProviderResponse(
            JSONObject().put("role", "assistant").put("content", text).put("finish_reason", "stop"),
        )
    }
}
