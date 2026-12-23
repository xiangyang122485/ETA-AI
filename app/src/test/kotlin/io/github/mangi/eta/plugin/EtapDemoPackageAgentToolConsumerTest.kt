package io.github.mangi.eta.plugin

import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.model.provider.AgentProviderClient
import io.github.mangi.eta.agent.model.provider.EndpointKind
import io.github.mangi.eta.agent.model.provider.ProviderCapabilities
import io.github.mangi.eta.agent.model.provider.ProviderEvent
import io.github.mangi.eta.agent.model.provider.ProviderRequest
import io.github.mangi.eta.agent.model.provider.ProviderResponse
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.agent.runtime.AgentRuntimeRunExecutor
import io.github.mangi.eta.agent.tool.AgentLocalTools
import io.github.mangi.eta.core.AgentLogger
import java.io.ByteArrayInputStream
import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class EtapDemoPackageAgentToolConsumerTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `real sample tool is published to model and stale result is rejected after revoke`() {
        EtaKernel.shutdown()
        val context = RuntimeEnvironment.getApplication()
        try {
            assertNotNull(EtaKernel.install(context))
            val manifest = EtaKernel.installEtapPackage(ByteArrayInputStream(samplePackage().readBytes()))
            val host = requireNotNull(EtaKernel.pluginHost())
            host.grantCapabilities(manifest.id, manifest.capabilities)
            host.enable(manifest.id, manual = true)

            val binding = EtaKernel.agentToolBindings(host).single {
                it.contribution.name == "demo_text_stats"
            }
            val localTools = AgentLocalTools(context = context, logger = NoopLogger)
            val provider = ToolCatalogOnlyProvider(binding.modelName)
            AgentModelClient.complete(
                config = AgentModelClient.ModelConfig(
                    baseUrl = "https://example.invalid/v1",
                    apiKey = "test-key",
                    model = "test-model",
                    contextWindow = 128_000,
                    systemPrompt = "",
                    browserTools = false,
                ),
                prompt = "Calculate text statistics.",
                toolExecutor = localTools,
                provider = provider,
                additionalTools = EtaKernel.agentToolSchemas(host),
            )
            assertTrue(provider.sawPluginTool)

            host.disable(manifest.id)
            host.revokeCapabilities(manifest.id, setOf(PluginCapability.AGENT_TOOLS))
            val staleResult = AgentModelClient.ToolResult(content = "stale-result")
            val rejected = AgentRuntimeRunExecutor.commitPluginToolResult(
                binding.modelName,
                binding,
                staleResult,
                host,
            )
            val rejectedJson = JSONObject(rejected.content)
            assertFalse(rejectedJson.getBoolean("ok"))
            assertEquals("PLUGIN_TOOL_UNAVAILABLE", rejectedJson.getString("code"))
        } finally {
            EtaKernel.shutdown()
        }
    }

    private fun samplePackage(): File {
        var candidate = File(requireNotNull(System.getProperty("user.dir"))).canonicalFile
        repeat(8) {
            val packageFile = File(candidate, "samples/plugins/eta-demo-kit.etap")
            if (packageFile.isFile) return packageFile
            candidate = candidate.parentFile
                ?: throw AssertionError("Repository root containing samples/plugins/eta-demo-kit.etap was not found")
        }
        throw AssertionError("Repository root containing samples/plugins/eta-demo-kit.etap was not found")
    }

    private object NoopLogger : AgentLogger {
        override fun debug(message: () -> String) = Unit
        override fun info(message: String) = Unit
        override fun warn(message: String) = Unit
        override fun error(message: String, throwable: Throwable?) = Unit
    }

    private class ToolCatalogOnlyProvider(
        private val toolName: String,
    ) : AgentProviderClient {
        override val id = "etap-agent-tool-test"
        override val capabilities = ProviderCapabilities(
            endpoint = EndpointKind.CHAT_COMPLETIONS,
            streamingText = false,
            streamingToolCalls = false,
            imageInput = false,
            toolResultImages = false,
            strictTools = false,
            parallelToolCalls = false,
        )

        var sawPluginTool = false
            private set

        override fun complete(
            request: ProviderRequest,
            runController: AgentRunController,
            onEvent: (ProviderEvent) -> Unit,
        ): ProviderResponse {
            sawPluginTool = (0 until request.tools.length()).any { index ->
                request.tools.getJSONObject(index).getJSONObject("function").getString("name") == toolName
            }
            return ProviderResponse(
                JSONObject()
                    .put("role", "assistant")
                    .put("content", "目录已核验")
                    .put("finish_reason", "stop"),
            )
        }
    }

}
