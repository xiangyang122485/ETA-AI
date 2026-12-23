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
import io.github.mangi.eta.agent.runtime.ipc.AgentEvent
import io.github.mangi.eta.agent.tool.AgentLocalTools
import io.github.mangi.eta.core.AgentLogger
import java.io.ByteArrayInputStream
import java.io.File
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject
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
class EtapSkillBodyRevocationProviderFlowTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `parsed sample Skill body reaches next provider request and run transcript after revoke and re-enable`() {
        EtaKernel.shutdown()
        val filesRoot = temporaryFolder.newFolder("skill-body-revocation")
        val app = RuntimeEnvironment.getApplication()
        val preferencesPrefix = "skill-body-revocation-${UUID.randomUUID()}"
        val context = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = filesRoot
            override fun getSharedPreferences(name: String, mode: Int) =
                app.getSharedPreferences("$preferencesPrefix-$name", mode)
        }

        try {
            assertTrue(EtaKernel.install(context) != null)
            val manifest = EtaKernel.installEtapPackage(ByteArrayInputStream(samplePackage().readBytes()))
            val host = requireNotNull(EtaKernel.pluginHost())
            val grants = manifest.capabilities
            host.grantCapabilities(manifest.id, grants)
            host.enable(manifest.id, manual = true)
            val runSkills = EtaKernel.skillEntries(host)
            val localTools = AgentLocalTools(
                context = context,
                logger = NoopLogger,
                pluginSkillEntriesProvider = { runSkills },
                runAvailableSkillIds = runSkills.mapTo(mutableSetOf()) { it.id },
            )
            val provider = SkillReadProvider()
            val bodyMarker = "Preserve the author's meaning and named entities."

            val response = AgentModelClient.complete(
                config = AgentModelClient.ModelConfig(
                    baseUrl = "https://example.invalid/v1",
                    apiKey = "test-key",
                    model = "test-model",
                    contextWindow = 128_000,
                    systemPrompt = "",
                    browserTools = false,
                ),
                prompt = "Read the style guide.",
                toolExecutor = AgentModelClient.ToolExecutor { call ->
                    localTools.execute(call)
                },
                provider = provider,
                skillContext = io.github.mangi.eta.agent.skill.SkillContext(installedSkills = runSkills),
                onEvent = { event ->
                    if (event is AgentEvent.ToolFinished && event.name == "skills_read") {
                        host.revokeCapabilities(manifest.id, grants)
                        host.grantCapabilities(manifest.id, grants)
                        host.enable(manifest.id, manual = true)
                    }
                },
            )

            assertTrue("provider must not receive the parsed body after old activation revocation", provider.requests
                .drop(1)
                .none { request -> request.toString().contains(bodyMarker) })
            assertTrue("the run transcript must not contain the parsed body", !response.transcript.toString().contains(bodyMarker))
            assertTrue("the provider must receive an unavailable result", provider.requests
                .drop(1)
                .any { request -> request.toString().contains("SKILL_UNAVAILABLE") })
            assertTrue("the provider must observe a new activation generation", requireNotNull(host.activationGeneration(manifest.id)) >
                requireNotNull(runSkills.single().pluginGeneration))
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
                ?: throw AssertionError("Repository root containing the sample ETAP was not found")
        }
        throw AssertionError("Repository root containing the sample ETAP was not found")
    }

    private class SkillReadProvider : AgentProviderClient {
        override val id = "etap-skill-body-revocation-test"
        override val capabilities = ProviderCapabilities(
            endpoint = EndpointKind.CHAT_COMPLETIONS,
            streamingText = false,
            streamingToolCalls = false,
            imageInput = false,
            toolResultImages = false,
            strictTools = false,
            parallelToolCalls = false,
        )
        val requests = mutableListOf<JSONArray>()
        private var requestedSkill = false

        override fun complete(
            request: ProviderRequest,
            runController: AgentRunController,
            onEvent: (ProviderEvent) -> Unit,
        ): ProviderResponse {
            requests += JSONArray(request.messages.toString())
            if (!requestedSkill) {
                requestedSkill = true
                return ProviderResponse(
                    JSONObject()
                        .put("role", "assistant")
                        .put("content", JSONObject.NULL)
                        .put("finish_reason", "tool_calls")
                        .put("tool_calls", JSONArray().put(
                            JSONObject()
                                .put("id", "read-etap-skill")
                                .put("type", "function")
                                .put("function", JSONObject()
                                    .put("name", "skills_read")
                                    .put("arguments", JSONObject().put("skillId", "eta.demo.style-guide").toString())),
                        )),
                )
            }
            return ProviderResponse(
                JSONObject()
                    .put("role", "assistant")
                    .put("content", "Read complete")
                    .put("finish_reason", "stop"),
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
