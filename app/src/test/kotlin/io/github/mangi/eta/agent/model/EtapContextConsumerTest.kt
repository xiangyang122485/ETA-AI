package io.github.mangi.eta.agent.model

import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.model.provider.AgentProviderClient
import io.github.mangi.eta.agent.model.provider.EndpointKind
import io.github.mangi.eta.agent.model.provider.ProviderCapabilities
import io.github.mangi.eta.agent.model.provider.ProviderEvent
import io.github.mangi.eta.agent.model.provider.ProviderRequest
import io.github.mangi.eta.agent.model.provider.ProviderResponse
import io.github.mangi.eta.agent.runtime.AgentRunController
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
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EtapContextConsumerTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun explicitlySelectedEtapSourceReachesOnlyCurrentRunAndRevokeFailsClosed() {
        val text = "Static ETAP reference body"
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
        assertEquals(1, active.size)
        val selection = ContextSourceSelection()
        selection.select(active.single(), active)
        val pair = currentContextSourceReference(selection.consume(active), active)
        assertEquals(definition.manifest.id to "policy.ref", pair)

        var replaceGenerationAtNextGate = false
        val access = object : AgentContextReferenceAccess {
            override fun find(ownerId: String, sourceId: String): ContextSourceBinding? =
                host.findContextSource(ownerId, sourceId)

            override fun <T : Any> withCurrent(binding: ContextSourceBinding, publish: () -> T): T? {
                if (replaceGenerationAtNextGate) {
                    replaceGenerationAtNextGate = false
                    host.disable(definition.manifest.id)
                    host.enable(definition.manifest.id, manual = true)
                }
                return host.withCurrentContextSource(binding, publish)
            }
        }
        val provider = RecordingProvider()
        AgentModelClient.complete(
            config = AgentModelClient.ModelConfig(
                baseUrl = "https://example.invalid/v1", apiKey = "fixture", model = "fixture", systemPrompt = "rules",
            ),
            prompt = "Use the selected reference",
            toolExecutor = AgentModelClient.ToolExecutor { error("No tool calls expected") },
            provider = provider,
            explicitContextReference = pair,
            contextReferenceAccess = access,
        )
        val requestMessages = provider.requests.single()
        val contextMessages = (0 until requestMessages.length())
            .map(requestMessages::getJSONObject)
            .filter { it.optString("content").contains(text) }
        assertEquals(1, contextMessages.size)
        assertEquals("system", contextMessages.single().optString("role"))
        assertFalse(
            (0 until requestMessages.length())
                .map(requestMessages::getJSONObject)
                .any { it.optString("role") != "system" && it.optString("content").contains(text) },
        )

        val staleProvider = RecordingProvider()
        replaceGenerationAtNextGate = true
        assertThrows(RuntimeException::class.java) {
            AgentModelClient.complete(
                config = AgentModelClient.ModelConfig(
                    baseUrl = "https://example.invalid/v1", apiKey = "fixture", model = "fixture", systemPrompt = "rules",
                ),
                prompt = "Use the selected reference",
                toolExecutor = AgentModelClient.ToolExecutor { error("No tool calls expected") },
                provider = staleProvider,
                explicitContextReference = pair,
                contextReferenceAccess = access,
            )
        }
        assertTrue(staleProvider.requests.isEmpty())

        host.revokeCapabilities(definition.manifest.id, setOf(PluginCapability.CONTEXT))
        val revokedProvider = RecordingProvider()
        assertThrows(RuntimeException::class.java) {
            AgentModelClient.complete(
                config = AgentModelClient.ModelConfig(
                    baseUrl = "https://example.invalid/v1", apiKey = "fixture", model = "fixture", systemPrompt = "rules",
                ),
                prompt = "Use the selected reference",
                toolExecutor = AgentModelClient.ToolExecutor { error("No tool calls expected") },
                provider = revokedProvider,
                explicitContextReference = pair,
                contextReferenceAccess = access,
            )
        }
        assertTrue(revokedProvider.requests.isEmpty())
    }

    private fun packageArchive(text: String): File {
        val file = temporaryFolder.newFile("${UUID.randomUUID()}.etap")
        val manifest = JSONObject()
            .put("id", "dev.context.fixture")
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
}
