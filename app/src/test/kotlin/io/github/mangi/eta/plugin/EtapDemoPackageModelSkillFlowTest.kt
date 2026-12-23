package io.github.mangi.eta.plugin

import android.content.Context
import android.content.ContextWrapper
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.model.provider.AgentProviderClient
import io.github.mangi.eta.agent.model.provider.EndpointKind
import io.github.mangi.eta.agent.model.provider.ProviderCapabilities
import io.github.mangi.eta.agent.model.provider.ProviderEvent
import io.github.mangi.eta.agent.model.provider.ProviderRequest
import io.github.mangi.eta.agent.model.provider.ProviderResponse
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.agent.skill.SkillContext
import io.github.mangi.eta.agent.tool.AgentLocalTools
import io.github.mangi.eta.core.AgentLogger
import java.io.ByteArrayInputStream
import java.io.File
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class EtapDemoPackageModelSkillFlowTest {
    @get:Rule
    val temporaryFolder = org.junit.rules.TemporaryFolder()

    @Test
    fun `real sample skill enters model request and disappears after revoke and disable`() {
        EtaKernel.shutdown()
        val filesRoot = temporaryFolder.newFolder("model-skill-files")
        val app = RuntimeEnvironment.getApplication()
        val preferencesPrefix = "plugin-model-skill-${UUID.randomUUID()}"
        val context = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = filesRoot
            override fun getSharedPreferences(name: String, mode: Int) =
                app.getSharedPreferences("$preferencesPrefix-$name", mode)
        }

        try {
            assertNotNull(EtaKernel.install(context))
            val manifest = EtaKernel.installEtapPackage(ByteArrayInputStream(samplePackage().readBytes()))
            val host = requireNotNull(EtaKernel.pluginHost())
            host.grantCapabilities(manifest.id, manifest.capabilities.toSet())
            host.enable(manifest.id, manual = true)

            val skills = EtaKernel.skillEntries(host)
            val entry = skills.single { it.id == "eta.demo.style-guide" }
            val provider = SkillReadProvider()
            val tools = AgentLocalTools(
                context = context,
                logger = NoopLogger,
                pluginSkillEntriesProvider = { skills },
                runAvailableSkillIds = skills.mapTo(mutableSetOf()) { it.id },
            )
            val response = AgentModelClient.complete(
                config = modelConfig(),
                prompt = "Review this text using the installed style guide.",
                toolExecutor = tools,
                provider = provider,
                skillContext = SkillContext(installedSkills = skills),
            )

            assertTrue(provider.firstRequestSystemText.contains(entry.description))
            assertTrue(provider.firstRequestSystemText.contains(entry.id))
            assertTrue(provider.readBody.contains("Preserve the author's meaning"))
            assertTrue(provider.secondRequestToolResult.contains("Preserve the author's meaning"))
            assertFalse(response.transcript.toString().contains("Preserve the author's meaning"))

            host.revokeCapabilities(manifest.id, setOf(PluginCapability.SKILLS))
            assertTrue(EtaKernel.skillEntries(host).isEmpty())
            val revokedProvider = RequestCaptureProvider()
            AgentModelClient.complete(
                config = modelConfig(),
                prompt = "What skills are installed?",
                toolExecutor = AgentLocalTools(context = context, logger = NoopLogger),
                provider = revokedProvider,
                skillContext = SkillContext(installedSkills = EtaKernel.skillEntries(host)),
            )
            assertFalse(revokedProvider.systemText.contains(entry.id))

            host.grantCapabilities(manifest.id, manifest.capabilities.toSet())
            host.enable(manifest.id, manual = true)
            assertEquals(entry.id, EtaKernel.skillEntries(host).single().id)
            host.disable(manifest.id)
            assertTrue(EtaKernel.skillEntries(host).isEmpty())
            val disabledProvider = RequestCaptureProvider()
            AgentModelClient.complete(
                config = modelConfig(),
                prompt = "What skills are installed?",
                toolExecutor = AgentLocalTools(context = context, logger = NoopLogger),
                provider = disabledProvider,
                skillContext = SkillContext(installedSkills = EtaKernel.skillEntries(host)),
            )
            assertFalse(disabledProvider.systemText.contains(entry.id))
        } finally {
            EtaKernel.shutdown()
        }
    }

    private fun modelConfig() = AgentModelClient.ModelConfig(
        baseUrl = "https://example.invalid/v1",
        apiKey = "test-key",
        model = "test-model",
        contextWindow = 128_000,
        systemPrompt = "",
        terminalTools = false,
        browserTools = false,
        deviceDirectTools = false,
        deviceSensitiveReadTools = false,
        deviceSensitiveActionTools = false,
    )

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

    private class SkillReadProvider : AgentProviderClient {
        override val id = "etap-skill-flow-test"
        override val capabilities = ProviderCapabilities(
            endpoint = EndpointKind.CHAT_COMPLETIONS,
            streamingText = false,
            streamingToolCalls = false,
            imageInput = false,
            toolResultImages = false,
            strictTools = false,
            parallelToolCalls = false,
        )

        lateinit var firstRequestSystemText: String
            private set
        lateinit var readBody: String
            private set
        lateinit var secondRequestToolResult: String
            private set
        private var turn = 0

        override fun complete(
            request: ProviderRequest,
            runController: AgentRunController,
            onEvent: (ProviderEvent) -> Unit,
        ): ProviderResponse {
            turn += 1
            if (turn == 1) {
                firstRequestSystemText = request.messages.toString()
                assertTrue(firstRequestSystemText.contains("eta.demo.style-guide"))
                assertTrue((0 until request.tools.length()).any { index ->
                    request.tools.getJSONObject(index).getJSONObject("function").getString("name") == "skills_read"
                })
                return ProviderResponse(
                    JSONObject()
                        .put("role", "assistant")
                        .put("content", JSONObject.NULL)
                        .put("finish_reason", "tool_calls")
                        .put("tool_calls", JSONArray().put(
                            JSONObject()
                                .put("id", "read-demo-skill")
                                .put("type", "function")
                                .put("function", JSONObject()
                                    .put("name", "skills_read")
                                    .put("arguments", JSONObject().put("skillId", "eta.demo.style-guide").toString())),
                        )),
                )
            }

            secondRequestToolResult = (0 until request.messages.length())
                .map { request.messages.getJSONObject(it) }
                .last { it.optString("role") == "tool" }
                .getString("content")
            readBody = JSONObject(secondRequestToolResult).getString("bodyMarkdown")
            return ProviderResponse(
                JSONObject().put("role", "assistant").put("content", "Review complete.").put("finish_reason", "stop"),
            )
        }
    }

    private class RequestCaptureProvider : AgentProviderClient {
        override val id = "etap-skill-revoke-test"
        override val capabilities = ProviderCapabilities(
            endpoint = EndpointKind.CHAT_COMPLETIONS,
            streamingText = false,
            streamingToolCalls = false,
            imageInput = false,
            toolResultImages = false,
            strictTools = false,
            parallelToolCalls = false,
        )

        lateinit var systemText: String
            private set

        override fun complete(
            request: ProviderRequest,
            runController: AgentRunController,
            onEvent: (ProviderEvent) -> Unit,
        ): ProviderResponse {
            systemText = request.messages.toString()
            return ProviderResponse(
                JSONObject().put("role", "assistant").put("content", "No plugin skills are available.").put("finish_reason", "stop"),
            )
        }
    }

    private object NoopLogger : AgentLogger {
        override fun debug(message: () -> String) = Unit
        override fun info(message: String) = Unit
        override fun warn(message: String) = Unit
        override fun error(message: String, throwable: Throwable?) = Unit
    }
}
