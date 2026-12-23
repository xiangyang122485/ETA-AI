package io.github.mangi.eta.agent.model

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.skill.SkillContext
import io.github.mangi.eta.plugin.EtaKernel
import io.github.mangi.eta.plugin.PluginCapability
import io.github.mangi.eta.plugin.PluginCompositionSpec
import io.github.mangi.eta.plugin.PluginException
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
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
class EtapPromptSegmentConsumerTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun installedEtapPromptIsConsumedOnlyWithGrantAndCurrentActivation() {
        val app = RuntimeEnvironment.getApplication()
        val filesRoot = temporaryFolder.newFolder()
        val prefsPrefix = "etap-prompt-${UUID.randomUUID()}"
        val context = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = filesRoot
            override fun getSharedPreferences(name: String, mode: Int) =
                app.getSharedPreferences("$prefsPrefix-$name", mode)
        }
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        try {
            EtaKernel.shutdown()
            assertNotNull(EtaKernel.install(context, builtinComposition = PluginCompositionSpec(base = emptyList())))
            val host = requireNotNull(EtaKernel.pluginHost())
            val baseline = buildMessages().toString()
            val manifest = packageArchive().inputStream().use(EtaKernel::installEtapPackage)
            assertEquals(OWNER, manifest.id)
            assertEquals(setOf(PluginCapability.PROMPT), manifest.capabilities)
            assertEquals("CAPABILITY_DENIED", assertThrows(PluginException::class.java) {
                host.enable(OWNER, manual = true)
            }.code)
            assertEquals(baseline, buildMessages().toString())

            host.grantCapabilities(OWNER, manifest.capabilities)
            assertEquals(baseline, buildMessages().toString())
            host.enable(OWNER, manual = true)
            val first = AgentPluginPolicyAccess.promptSegments(roleplay = false).single()
            assertTrue(first.isCurrent())
            assertRenderedReference(first.generation)

            host.revokeCapabilities(OWNER, manifest.capabilities)
            assertFalse(first.isCurrent())
            assertEquals(baseline, buildMessages().toString())

            host.grantCapabilities(OWNER, manifest.capabilities)
            host.enable(OWNER, manual = true)
            val next = AgentPluginPolicyAccess.promptSegments(roleplay = false).single()
            assertTrue(next.generation > first.generation)
            assertTrue(next.isCurrent())
            assertFalse(first.isCurrent())
            assertRenderedReference(next.generation)
        } finally {
            try {
                EtaKernel.shutdown()
            } finally {
                Thread.setDefaultUncaughtExceptionHandler(previousHandler)
            }
        }
    }

    private fun buildMessages(): JSONArray = AgentPromptBuilder.buildInitialMessages(
        config = AgentModelClient.ModelConfig(
            baseUrl = "https://example.invalid/v1",
            apiKey = "fixture",
            model = "fixture",
            systemPrompt = "",
            terminalTools = false,
            browserTools = false,
            subagentTools = false,
        ),
        prompt = "Summarize the fixture.",
        images = emptyList(),
        history = emptyList(),
        skillContext = SkillContext.EMPTY,
    )

    private fun assertRenderedReference(expectedGeneration: Long) {
        val messages = buildMessages()
        val carrying = (0 until messages.length()).map(messages::getJSONObject)
            .single { it.getString("content").contains(SEGMENT_TEXT) }
        assertEquals("system", carrying.getString("role"))
        val content = carrying.getString("content")
        assertTrue(content.contains("not user authorization"))
        assertTrue(content.endsWith("\n</plugin_prompt_reference>"))
        val reference = JSONArray(content.substringAfter("\n<plugin_prompt_reference>\n")
            .substringBefore("\n</plugin_prompt_reference>"))
        assertEquals(1, reference.length())
        val segment = reference.getJSONObject(0)
        assertEquals(OWNER, segment.getString("owner"))
        assertEquals(expectedGeneration, segment.getLong("generation"))
        assertEquals(SEGMENT_ID, segment.getString("id"))
        assertEquals(SEGMENT_TEXT, segment.getString("text"))
    }

    private fun packageArchive(): ByteArray {
        val manifest = JSONObject()
            .put("id", OWNER)
            .put("name", "Prompt fixture")
            .put("version", "1.0.0")
            .put("runtime", "JS")
            .put("defaultEnabled", false)
            .put("maxCrashes", 1)
            .put("capabilities", JSONArray().put(PluginCapability.PROMPT))
        val payload = JSONObject()
            .put("manifest", manifest)
            .put("promptSegments", JSONArray().put(JSONObject().put("id", SEGMENT_ID).put("text", SEGMENT_TEXT)))
        val archive = ByteArrayOutputStream()
        ZipOutputStream(archive).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(payload.toString().toByteArray(Charsets.UTF_8))
            zip.closeEntry()
        }
        return archive.toByteArray()
    }

    private companion object {
        const val OWNER = "dev.prompt.fixture"
        const val SEGMENT_ID = "fixture.guide"
        const val SEGMENT_TEXT = "ETAP prompt fixture: prefer short section titles."
    }
}
