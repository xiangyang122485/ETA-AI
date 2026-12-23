package io.github.mangi.eta.plugin

import io.github.mangi.eta.agent.model.AgentContextReferenceAccess
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.model.provider.AgentProviderClient
import io.github.mangi.eta.agent.model.provider.EndpointKind
import io.github.mangi.eta.agent.model.provider.ProviderCapabilities
import io.github.mangi.eta.agent.model.provider.ProviderEvent
import io.github.mangi.eta.agent.model.provider.ProviderRequest
import io.github.mangi.eta.agent.model.provider.ProviderResponse
import io.github.mangi.eta.agent.runtime.AgentRunController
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
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Verifies the real archive -> Loader -> Host -> existing context binding path. */
class EtapSessionSourcePackageFlowTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun packageSessionPagesBecomeSelectableContextReferencesAndRevokeStalesThem() {
        val definition = EtapPackageLoader.load(archive(listOf("first page", "second page")))
        assertEquals(listOf("orders.p1", "orders.p2"), definition.contextSources.map { it.sourceId })
        assertEquals("Orders · 2", definition.contextSources[1].title)

        val host = PluginHost(
            store = MemoryPluginStateStore(),
            grantedCapabilities = setOf(PluginCapability.CONTEXT),
            requireExplicitCapabilityGrants = true,
        )
        host.registerInstalledPackage(definition)
        assertTrue(host.findContextSource(definition.manifest.id, "orders.p2") == null)
        host.grantCapabilities(definition.manifest.id, setOf(PluginCapability.CONTEXT))
        host.enable(definition.manifest.id, manual = true)
        val active = host.activeContextSources()
        assertEquals(2, active.size)
        val selected = active.single { it.sourceId == "orders.p2" }
        val binding = host.findContextSource(selected.ownerId, selected.sourceId)
        assertTrue(binding != null)
        val current = binding ?: error("binding unavailable")
        var published = false
        assertTrue(host.withCurrentContextSource(current) { published = current.source.text == "second page"; true } == true)
        assertTrue(published)
        host.disable(definition.manifest.id)
        assertFalse(host.withCurrentContextSource(current) { true } == true)
    }

    @Test
    fun selectedPageReachesAgentModelRequestAndOldBindingStaysStale() {
        val definition = EtapPackageLoader.load(archive(listOf("first page", "second page")))
        val host = PluginHost(
            store = MemoryPluginStateStore(),
            grantedCapabilities = setOf(PluginCapability.CONTEXT),
            requireExplicitCapabilityGrants = true,
        )
        host.registerInstalledPackage(definition)
        host.grantCapabilities(definition.manifest.id, setOf(PluginCapability.CONTEXT))
        host.enable(definition.manifest.id, manual = true)
        val selected = host.activeContextSources().single { it.sourceId == "orders.p2" }
        val pair = selected.ownerId to selected.sourceId
        val access = object : AgentContextReferenceAccess {
            override fun find(ownerId: String, sourceId: String): ContextSourceBinding? =
                host.findContextSource(ownerId, sourceId)
            override fun <T : Any> withCurrent(binding: ContextSourceBinding, publish: () -> T): T? =
                host.withCurrentContextSource(binding, publish)
        }
        val provider = RecordingProvider()
        AgentModelClient.complete(
            config = AgentModelClient.ModelConfig(baseUrl = "https://example.invalid/v1", apiKey = "fixture", model = "fixture", systemPrompt = "rules"),
            prompt = "Use the selected page",
            toolExecutor = AgentModelClient.ToolExecutor { error("No tool calls expected") },
            provider = provider,
            explicitContextReference = pair,
            contextReferenceAccess = access,
        )
        assertTrue(provider.requests.any { it.toString().contains("second page") })

        val oldBinding = host.findContextSource(selected.ownerId, selected.sourceId) ?: error("binding unavailable")
        val oldBindingProvider = RecordingProvider()
        host.disable(definition.manifest.id)
        host.enable(definition.manifest.id, manual = true)
        assertThrows(RuntimeException::class.java) {
            AgentModelClient.complete(
                config = AgentModelClient.ModelConfig(baseUrl = "https://example.invalid/v1", apiKey = "fixture", model = "fixture", systemPrompt = "rules"),
                prompt = "Use the stale page",
                toolExecutor = AgentModelClient.ToolExecutor { error("No tool calls expected") },
                provider = oldBindingProvider,
                explicitContextReference = pair,
                contextReferenceAccess = object : AgentContextReferenceAccess {
                    override fun find(ownerId: String, sourceId: String): ContextSourceBinding? = oldBinding
                    override fun <T : Any> withCurrent(binding: ContextSourceBinding, publish: () -> T): T? =
                        host.withCurrentContextSource(binding, publish)
                },
            )
        }
        assertTrue(oldBindingProvider.requests.isEmpty())
    }

    @Test
    fun sessionPageOverLimitIsRejectedByLoader() {
        val file = archive(listOf("x".repeat(ContextSourceContribution.MAX_TEXT_BYTES + 1)))
        try {
            EtapPackageLoader.load(file)
            throw AssertionError("expected bounded page rejection")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message.orEmpty().contains("ETAP_CONTEXT_TEXT_TOO_LARGE"))
        }
    }

    private class RecordingProvider : AgentProviderClient {
        override val id = "recording"
        override val capabilities = ProviderCapabilities(
            endpoint = EndpointKind.CHAT_COMPLETIONS,
            streamingText = true,
            streamingToolCalls = true,
            imageInput = false,
            toolResultImages = false,
            strictTools = false,
            parallelToolCalls = false,
        )
        val requests = mutableListOf<JSONArray>()

        override fun complete(
            request: ProviderRequest,
            runController: AgentRunController,
            onEvent: (ProviderEvent) -> Unit,
        ): ProviderResponse {
            requests += JSONArray(request.messages.toString())
            return ProviderResponse(JSONObject().put("role", "assistant").put("content", "done").put("finish_reason", "stop"))
        }
    }

    private fun archive(pages: List<String>): File {
        val file = temporaryFolder.newFile("${UUID.randomUUID()}.etap")
        val manifest = JSONObject().put("id", "dev.session.fixture").put("name", "Session fixture")
            .put("version", "1.0.0").put("runtime", "JS").put("defaultEnabled", false)
            .put("maxCrashes", 1).put("capabilities", JSONArray().put(PluginCapability.CONTEXT))
        val pageArray = JSONArray()
        pages.forEach(pageArray::put)
        val payload = JSONObject().put("manifest", manifest).put("context", JSONObject()
            .put("version", 1).put("sessionSources", JSONArray().put(
                JSONObject().put("sourceId", "orders").put("title", "Orders").put("pages", pageArray),
            )))
        ZipOutputStream(FileOutputStream(file)).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(payload.toString().toByteArray(Charsets.UTF_8))
            zip.closeEntry()
        }
        return file
    }
}
