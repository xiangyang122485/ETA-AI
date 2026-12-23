package io.github.mangi.eta.agent.model

import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.model.provider.AgentProviderClient
import io.github.mangi.eta.agent.model.provider.EndpointKind
import io.github.mangi.eta.agent.model.provider.ProviderCapabilities
import io.github.mangi.eta.agent.model.provider.ProviderEvent
import io.github.mangi.eta.agent.model.provider.ProviderRequest
import io.github.mangi.eta.agent.model.provider.ProviderRequestPurpose
import io.github.mangi.eta.agent.model.provider.ProviderResponse
import android.app.Application
import android.content.Context
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.agent.runtime.AgentTokenUsage
import io.github.mangi.eta.agent.runtime.archive.AgentRunCheckpointStore
import io.github.mangi.eta.agent.runtime.ipc.AgentRuntimeWire
import io.github.mangi.eta.data.db.EtaDatabase
import io.github.mangi.eta.plugin.ContextSourceBinding
import io.github.mangi.eta.plugin.EtapPackageLoader
import io.github.mangi.eta.plugin.MemoryPluginStateStore
import io.github.mangi.eta.plugin.PluginCapability
import io.github.mangi.eta.plugin.PluginHost
import io.github.mangi.eta.ui.state.ContextSourceSelection
import io.github.mangi.eta.ui.state.currentContextSourceReference
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class EtapContextPersistenceBoundaryTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var appContext: Context

    @Before
    fun setUp() {
        appContext = RuntimeEnvironment.getApplication()
        EtaDatabase.closeForTests()
        appContext.deleteDatabase("eta.db")
    }

    @After
    fun tearDown() {
        AgentRunCheckpointStore.remove(appContext, "etap-persistence-boundary")
        EtaDatabase.closeForTests()
        appContext.deleteDatabase("eta.db")
    }

    @Test
    fun selectedArchiveBodyReachesProviderButNotTranscriptOrCompactionSnapshot() {
        val text = "PRIVATE_ETAP_ARCHIVE_BODY_${UUID.randomUUID()}"
        val definition = EtapPackageLoader.load(packageArchive(text))
        val host = PluginHost(
            store = MemoryPluginStateStore(),
            grantedCapabilities = setOf(PluginCapability.CONTEXT),
            requireExplicitCapabilityGrants = true,
        )
        host.registerInstalledPackage(definition)
        host.grantCapabilities(definition.manifest.id, setOf(PluginCapability.CONTEXT))
        host.enable(definition.manifest.id, manual = true)
        val active = host.activeContextSources()
        val selection = ContextSourceSelection().apply { select(active.single(), active) }
        val reference = currentContextSourceReference(selection.consume(active), active)
        assertEquals(definition.manifest.id to "policy.ref", reference)

        val access = object : AgentContextReferenceAccess {
            override fun find(ownerId: String, sourceId: String): ContextSourceBinding? =
                host.findContextSource(ownerId, sourceId)

            override fun <T : Any> withCurrent(binding: ContextSourceBinding, publish: () -> T): T? =
                host.withCurrentContextSource(binding, publish)
        }
        val requests = mutableListOf<ProviderRequest>()
        val provider = object : AgentProviderClient {
            override val id = "fixture"
            override val capabilities = ProviderCapabilities(
                EndpointKind.CHAT_COMPLETIONS, true, true, false, false, false, false,
            )

            override fun complete(
                request: ProviderRequest,
                runController: AgentRunController,
                onEvent: (ProviderEvent) -> Unit,
            ): ProviderResponse {
                requests += request
                if (request.purpose == ProviderRequestPurpose.CHAT) {
                    onEvent(ProviderEvent.Usage(AgentTokenUsage(inputTokens = 120_000)))
                    return response("完成本轮回答")
                }
                return response("完成前序摘要")
            }
        }
        val request = AgentRuntimeWire.RunRequest(
            runId = "etap-persistence-boundary",
            prompt = "使用已选参考",
            config = AgentModelClient.ModelConfig(
                baseUrl = "https://example.invalid/v1",
                apiKey = "fixture",
                model = "fixture",
                systemPrompt = "规则",
                contextWindow = 128_000,
            ),
            images = emptyList(),
            handoff = AgentRuntimeWire.EntryHandoff(
                "etap-persistence-boundary",
                AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE,
                "conversation",
            ),
        )
        assertTrue(AgentRunCheckpointStore.start(appContext, request))
        val history = (1..8).flatMap { turn ->
            listOf(
                AgentModelClient.ConversationMessage("user", "历史问题 $turn"),
                AgentModelClient.ConversationMessage("assistant", "历史事实 ".repeat(1500)),
            )
        }

        val result = AgentModelClient.complete(
            config = request.config,
            prompt = request.prompt,
            history = history,
            provider = provider,
            toolExecutor = AgentModelClient.ToolExecutor { error("No tool calls expected") },
            operationId = request.runId,
            explicitContextReference = reference,
            contextReferenceAccess = access,
            onTranscript = { transcript -> AgentRunCheckpointStore.saveTranscript(appContext, request.runId, transcript) },
            onContextSnapshot = { snapshot ->
                AgentRunCheckpointStore.saveContext(appContext, request.runId, snapshot)
            },
        )

        assertTrue(requests.any { it.purpose == ProviderRequestPurpose.CHAT && it.messages.toString().contains(text) })
        assertTrue(requests.any { it.purpose == ProviderRequestPurpose.COMPACTION })
        EtaDatabase.closeForTests()
        val checkpoint = AgentRunCheckpointStore.list(appContext).single()
        val transcriptJson = AgentConversationCodec.encodeTranscriptForStorage(checkpoint.transcript)
        val snapshotJson = checkpoint.contextSnapshot?.encode().orEmpty()
        assertTrue(transcriptJson.isNotBlank())
        assertTrue(snapshotJson.isNotBlank())
        assertFalse(transcriptJson.contains(text))
        assertFalse(snapshotJson.contains(text))
        assertFalse(AgentConversationCodec.encodeTranscriptForStorage(result.transcript).contains(text))
        assertFalse(result.contextSnapshot?.encode().orEmpty().contains(text))
    }

    private fun packageArchive(text: String): File {
        val file = temporaryFolder.newFile("${UUID.randomUUID()}.etap")
        val manifest = JSONObject()
            .put("id", "dev.context.persist")
            .put("name", "Context fixture")
            .put("version", "1.0.0")
            .put("runtime", "JS")
            .put("defaultEnabled", false)
            .put("maxCrashes", 1)
            .put("capabilities", JSONArray().put(PluginCapability.CONTEXT))
        val payload = JSONObject()
            .put("manifest", manifest)
            .put("context", JSONObject().put("version", 1).put("sources", JSONArray().put(
                JSONObject().put("sourceId", "policy.ref").put("title", "Policy").put("text", text),
            )))
        ZipOutputStream(FileOutputStream(file)).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(payload.toString().toByteArray(Charsets.UTF_8))
            zip.closeEntry()
        }
        return file
    }

    private fun response(text: String) = ProviderResponse(
        JSONObject().put("role", "assistant").put("content", text).put("finish_reason", "stop"),
    )
}
