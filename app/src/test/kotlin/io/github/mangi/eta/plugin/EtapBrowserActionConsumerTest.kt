package io.github.mangi.eta.plugin

import android.app.Application
import android.content.Context
import io.github.mangi.eta.agent.browser.BrowserToolResult
import io.github.mangi.eta.agent.browser.BrowserToolSession
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.tool.AgentLocalTools
import io.github.mangi.eta.core.AgentLogger
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class EtapBrowserActionConsumerTest {
    @Test
    fun `real etap browser action reaches the host browser session and stops after revoke`() {
        val host = PluginHost(
            store = MemoryPluginStateStore(),
            grantedCapabilities = setOf(PluginCapability.AGENT_TOOLS),
            requireExplicitCapabilityGrants = true,
        )
        val archive = browserArchive()
        val loaded = EtapPackageLoader.load(archive)
        host.registerInstalledPackage(loaded, imported = true)
        host.startAll()
        host.grantCapabilities(loaded.manifest.id, setOf(PluginCapability.AGENT_TOOLS))
        host.enable(loaded.manifest.id, manual = true)

        val binding = EtaKernel.agentToolBindings(host).single()
        val browser = RecordingBrowserSession()
        var browserToolsEnabled = false
        val localTools = AgentLocalTools(
            context = RuntimeEnvironment.getApplication(),
            logger = NoopLogger,
            browserRunId = "test-run",
            browserToolsEnabled = { browserToolsEnabled },
            browserSession = browser,
        )
        try {
            val disabled = EtaKernel.executeAgentTool(
                call = AgentModelClient.ToolCall(id = "browser-disabled", name = binding.modelName, argumentsJson = "{}"),
                binding = binding,
                source = host,
                browserActionExecutor = { action, argumentsJson, callId ->
                    localTools.executePluginBrowserAction(action, argumentsJson, callId) {}
                },
            )
            assertEquals("BROWSER_TOOLS_DISABLED", JSONObject(requireNotNull(disabled).content).getString("code"))
            assertEquals(0, browser.calls)
            browserToolsEnabled = true

            val result = EtaKernel.executeAgentTool(
                call = AgentModelClient.ToolCall(
                    id = "browser-read-1",
                    name = binding.modelName,
                    argumentsJson = "{\"action\":\"devtools_eval\",\"selector\":\"main\"}",
                ),
                binding = binding,
                source = host,
                browserActionExecutor = { action, argumentsJson, callId ->
                    localTools.executePluginBrowserAction(action, argumentsJson, callId) {}
                },
            )
            assertEquals("page summary", requireNotNull(result).content)
            assertEquals("test-run", browser.runId)
            assertEquals("browser-read-1", browser.toolCallId)
            assertEquals("get_page_info", browser.received.getString("action"))
            assertEquals("main", browser.received.getString("selector"))

            host.revokeCapabilities(loaded.manifest.id, setOf(PluginCapability.AGENT_TOOLS))
            val stale = EtaKernel.executeAgentTool(
                call = AgentModelClient.ToolCall(id = "browser-read-2", name = binding.modelName, argumentsJson = "{}"),
                binding = binding,
                source = host,
                browserActionExecutor = { _, _, _ -> error("revoked tool must not reach browser") },
            )
            assertNull(stale)
            assertEquals(1, browser.calls)
        } finally {
            localTools.close()
            host.stopAll()
            archive.delete()
        }
    }

    private fun browserArchive(): File = File.createTempFile("etap-browser-action-", ".etap").also { archive ->
        val schema = JSONObject()
            .put("type", "function")
            .put("function", JSONObject()
                .put("name", "read_browser_page")
                .put("description", "Read page metadata")
                .put("parameters", JSONObject()
                    .put("type", "object")
                    .put("properties", JSONObject().put("selector", JSONObject().put("type", "string")))))
        val definition = JSONObject()
            .put("manifest", JSONObject()
                .put("id", "test.etap.browser.consumer")
                .put("name", "Browser consumer")
                .put("version", "1.0.0")
                .put("runtime", "JS")
                .put("capabilities", JSONArray().put(PluginCapability.AGENT_TOOLS)))
            .put("tools", JSONArray().put(JSONObject()
                .put("name", "read_browser_page")
                .put("schema", schema)
                .put("browserAction", "get_page_info")
                .put("risk", "READ_ONLY")))
        ZipOutputStream(archive.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(definition.toString().toByteArray(Charsets.UTF_8))
            zip.closeEntry()
        }
    }

    private class RecordingBrowserSession : BrowserToolSession {
        override val sessionKey = "host-session"
        var received = JSONObject()
        var runId = ""
        var toolCallId = ""
        var calls = 0

        override fun execute(
            context: Context,
            args: JSONObject,
            runId: String,
            toolCallId: String,
            checkCancellation: () -> Unit,
        ): BrowserToolResult {
            checkCancellation()
            calls++
            this.received = JSONObject(args.toString())
            this.runId = runId
            this.toolCallId = toolCallId
            return BrowserToolResult("page summary")
        }

        override fun executeDevtools(
            context: Context,
            args: JSONObject,
            runId: String,
            toolCallId: String,
            checkCancellation: () -> Unit,
        ): BrowserToolResult = error("devtools are not available through browser actions")

        override fun interruptAgentAction(runId: String?) = Unit
    }

    private object NoopLogger : AgentLogger {
        override fun debug(message: () -> String) = Unit
        override fun info(message: String) = Unit
        override fun warn(message: String) = Unit
        override fun error(message: String, throwable: Throwable?) = Unit
    }
}
