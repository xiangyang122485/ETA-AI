package io.github.mangi.eta.agent.model

import android.app.Application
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
import io.github.mangi.eta.plugin.EtaKernel
import io.github.mangi.eta.plugin.PluginCapability
import io.github.mangi.eta.plugin.PluginCompositionSpec
import io.github.mangi.eta.plugin.PluginException
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
@Config(sdk = [34], application = Application::class)
class EtapPromptSegmentGenerationBoundaryTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun grantedExternalSegmentReachesProductionRequestButNeverDurableTranscript() {
        val setup = setupHost()
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        try {
            val host = requireNotNull(EtaKernel.pluginHost())
            val manifest = packageArchive().inputStream().use(EtaKernel::installEtapPackage)
            assertEquals(OWNER, manifest.id)
            assertEquals(setOf(PluginCapability.PROMPT), manifest.capabilities)

            val baseline = AgentPromptBuilder.buildInitialMessages(
                config = modelConfig(), prompt = "Use the prompt reference.", images = emptyList(),
                history = emptyList(), skillContext = SkillContext.EMPTY,
            ).toString()
            assertThrows(PluginException::class.java) { host.enable(OWNER, manual = true) }
            assertFalse(baseline.contains(SEGMENT_TEXT))

            host.grantCapabilities(OWNER, setOf(PluginCapability.PROMPT))
            assertFalse(buildMessages().toString().contains(SEGMENT_TEXT))
            host.enable(OWNER, manual = true)
            val firstBinding = AgentPluginPolicyAccess.promptSegments(roleplay = false, source = host).single()
            assertTrue(firstBinding.isCurrent())

            val provider = CapturingProvider()
            val result = AgentModelClient.complete(
                config = modelConfig(),
                prompt = "Use the prompt reference.",
                toolExecutor = AgentModelClient.ToolExecutor { error("No tools expected") },
                provider = provider,
                skillContext = SkillContext.EMPTY,
            )
            assertTrue(provider.requestMessages.contains(SEGMENT_TEXT))
            assertTrue(firstBinding.isCurrent())
            assertFalse(AgentConversationCodec.encodeTranscriptForStorage(result.transcript).contains(SEGMENT_TEXT))

            host.revokeCapabilities(OWNER, setOf(PluginCapability.PROMPT))
            assertFalse(firstBinding.isCurrent())
            assertFalse(buildMessages().toString().contains(SEGMENT_TEXT))
            host.grantCapabilities(OWNER, setOf(PluginCapability.PROMPT))
            host.enable(OWNER, manual = true)
            val replacement = AgentPluginPolicyAccess.promptSegments(roleplay = false, source = host).single()
            assertTrue(replacement.generation > firstBinding.generation)
            assertFalse(firstBinding.isCurrent())
            assertTrue(replacement.isCurrent())
        } finally {
            EtaKernel.shutdown()
            Thread.setDefaultUncaughtExceptionHandler(previousHandler)
        }
    }

    @Test
    fun revokeQueuedAgainstPromptConstructionPreventsOldGenerationFromBeingPublished() {
        setupHost()
        try {
            val host = requireNotNull(EtaKernel.pluginHost())
            val manifest = packageArchive().inputStream().use(EtaKernel::installEtapPackage)
            host.grantCapabilities(OWNER, setOf(PluginCapability.PROMPT))
            host.enable(OWNER, manual = true)
            val firstBinding = AgentPluginPolicyAccess.promptSegments(roleplay = false, source = host).single()
            assertTrue(firstBinding.isCurrent())
            assertTrue(buildMessages().toString().contains(SEGMENT_TEXT))

            val built = arrayOfNulls<String>(1)
            val failure = arrayOfNulls<Throwable>(1)
            val started = CountDownLatch(1)
            val builder = Thread {
                try {
                    started.countDown()
                    built[0] = buildMessages().toString()
                } catch (throwable: Throwable) {
                    failure[0] = throwable
                }
            }
            synchronized(host) {
                builder.start()
                assertTrue(started.await(5, TimeUnit.SECONDS))
                host.revokeCapabilities(manifest.id, setOf(PluginCapability.PROMPT))
                host.grantCapabilities(manifest.id, setOf(PluginCapability.PROMPT))
                host.enable(manifest.id, manual = true)
            }
            builder.join(TimeUnit.SECONDS.toMillis(5))
            assertFalse("prompt construction must finish", builder.isAlive)
            assertEquals(null, failure[0])
            assertNotNull(built[0])
            val current = AgentPluginPolicyAccess.promptSegments(roleplay = false, source = host).single()
            assertTrue(current.isCurrent())
            assertFalse("the previous prompt binding must be stale", firstBinding.isCurrent())
            assertTrue(built[0]!!.contains(SEGMENT_TEXT))
        } finally {
            EtaKernel.shutdown()
        }
    }

    private fun setupHost() {
        EtaKernel.shutdown()
        val app = RuntimeEnvironment.getApplication()
        val filesRoot = temporaryFolder.newFolder("files-${UUID.randomUUID()}")
        val prefix = "prompt-segment-${UUID.randomUUID()}"
        val context = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = filesRoot
            override fun getSharedPreferences(name: String, mode: Int) =
                app.getSharedPreferences("$prefix-$name", mode)
        }
        assertNotNull(EtaKernel.install(context, builtinComposition = PluginCompositionSpec(base = emptyList())))
    }

    private fun buildMessages() = AgentPromptBuilder.buildInitialMessages(
        config = modelConfig(), prompt = "Use the prompt reference.", images = emptyList(),
        history = emptyList(), skillContext = SkillContext.EMPTY,
    )

    private fun modelConfig() = AgentModelClient.ModelConfig(
        baseUrl = "https://example.invalid/v1",
        apiKey = "fixture",
        model = "fixture",
        systemPrompt = "",
        terminalTools = false,
        browserTools = false,
        deviceDirectTools = false,
        deviceSensitiveReadTools = false,
        deviceSensitiveActionTools = false,
    )

    private fun packageArchive(): ByteArray {
        val manifest = JSONObject()
            .put("id", OWNER)
            .put("name", "External prompt fixture")
            .put("version", "1.0.0")
            .put("runtime", "JS")
            .put("defaultEnabled", false)
            .put("maxCrashes", 1)
            .put("capabilities", JSONArray().put(PluginCapability.PROMPT))
        val payload = JSONObject()
            .put("manifest", manifest)
            .put("promptSegments", JSONArray().put(JSONObject().put("id", SEGMENT_ID).put("text", SEGMENT_TEXT)))
        return ByteArrayOutputStream().also { output ->
            ZipOutputStream(output).use { zip ->
                zip.putNextEntry(ZipEntry("manifest.json"))
                zip.write(payload.toString().toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }.toByteArray()
    }

    private class CapturingProvider : AgentProviderClient {
        override val id = "etap-prompt-generation-boundary"
        override val capabilities = ProviderCapabilities(
            endpoint = EndpointKind.CHAT_COMPLETIONS,
            streamingText = false,
            streamingToolCalls = false,
            imageInput = false,
            toolResultImages = false,
            strictTools = false,
            parallelToolCalls = false,
        )
        lateinit var requestMessages: String
            private set

        override fun complete(
            request: ProviderRequest,
            runController: AgentRunController,
            onEvent: (ProviderEvent) -> Unit,
        ): ProviderResponse {
            requestMessages = request.messages.toString()
            return ProviderResponse(
                JSONObject().put("role", "assistant").put("content", "Done").put("finish_reason", "stop"),
            )
        }
    }

    private companion object {
        const val OWNER = "dev.prompt.generation.fixture"
        const val SEGMENT_ID = "fixture.guide"
        const val SEGMENT_TEXT = "ETAP prompt generation sentinel: keep responses concise."
    }
}
