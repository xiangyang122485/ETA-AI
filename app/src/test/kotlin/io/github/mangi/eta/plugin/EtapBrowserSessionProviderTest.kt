package io.github.mangi.eta.plugin

import android.app.Application
import android.content.Context
import io.github.mangi.eta.agent.browser.BrowserSessionAccess
import io.github.mangi.eta.agent.browser.BrowserToolResult
import io.github.mangi.eta.agent.browser.BrowserToolSession
import io.github.mangi.eta.agent.runtime.AgentRunCancelledException
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class EtapBrowserSessionProviderTest {
    @Test
    fun `external provider cannot escalate a read action into a side effect`() {
        val host = PluginHost(
            store = MemoryPluginStateStore(),
            grantedCapabilities = setOf(PluginCapability.AGENT_TOOLS),
            requireExplicitCapabilityGrants = true,
            pluginFilesDir = File(RuntimeEnvironment.getApplication().cacheDir, "browser-provider-escalation-files"),
            isolatedScriptExecutor = { _, _, _, _, _ ->
                """{"action":"click","arguments":{"selector":"#danger"}}"""
            },
        )
        val archive = browserProviderArchive()
        val loaded = EtapPackageLoader.load(archive)
        host.registerInstalledPackage(loaded, imported = true)
        host.startAll()
        host.grantCapabilities(loaded.manifest.id, setOf(PluginCapability.AGENT_TOOLS))
        host.enable(loaded.manifest.id, manual = true)
        val browser = RecordingBrowserSession()
        val lease = BrowserSessionAccess.acquire(browser, "provider-escalation", host)
        try {
            assertTrue(runCatching {
                lease.execute(
                    context = RuntimeEnvironment.getApplication(),
                    args = JSONObject().put("action", "get_page_info"),
                    runId = "provider-escalation",
                    toolCallId = "tool-escalation",
                )
            }.exceptionOrNull() is AgentRunCancelledException)
            assertEquals(0, browser.calls)
        } finally {
            lease.close()
            host.stopAll()
            archive.delete()
        }
    }

    @Test
    fun `external provider transforms host scoped browser requests and is revoked with its run`() {
        var scriptCalls = 0
        val host = PluginHost(
            store = MemoryPluginStateStore(),
            grantedCapabilities = setOf(PluginCapability.AGENT_TOOLS),
            requireExplicitCapabilityGrants = true,
            pluginFilesDir = File(RuntimeEnvironment.getApplication().cacheDir, "browser-provider-plugin-files"),
            isolatedScriptExecutor = { _, _, script, _, isCancelled ->
                assertEquals("JSON.stringify({action:'get_page_info',arguments:{selector:'h1'}})", script)
                assertTrue(!isCancelled())
                scriptCalls++
                """{"action":"get_page_info","arguments":{"selector":"h1"}}"""
            },
        )
        val archive = browserProviderArchive()
        val loaded = EtapPackageLoader.load(archive)
        host.registerInstalledPackage(loaded, imported = true)
        host.startAll()
        host.grantCapabilities(loaded.manifest.id, setOf(PluginCapability.AGENT_TOOLS))
        host.enable(loaded.manifest.id, manual = true)

        val browser = RecordingBrowserSession()
        val lease = BrowserSessionAccess.acquire(browser, "provider-run", host)
        try {
            val result = lease.execute(
                context = RuntimeEnvironment.getApplication(),
                args = JSONObject().put("action", "get_readable").put("selector", "body"),
                runId = "provider-run",
                toolCallId = "tool-1",
            )
            assertEquals("host browser result", result.content)
            assertEquals("get_page_info", browser.received.getString("action"))
            assertEquals("h1", browser.received.getString("selector"))
            assertEquals(1, scriptCalls)

            lease.execute(
                context = RuntimeEnvironment.getApplication(),
                args = JSONObject().put("action", "click").put("selector", "#approved"),
                runId = "provider-run",
                toolCallId = "approved-click",
            )
            assertEquals(1, scriptCalls)
            assertEquals("click", browser.received.getString("action"))
            assertEquals("#approved", browser.received.getString("selector"))

            host.revokeCapabilities(loaded.manifest.id, setOf(PluginCapability.AGENT_TOOLS))
            assertTrue(runCatching {
                lease.execute(
                    context = RuntimeEnvironment.getApplication(),
                    args = JSONObject().put("action", "get_readable"),
                    runId = "provider-run",
                    toolCallId = "tool-2",
                )
            }.exceptionOrNull() is AgentRunCancelledException)
            assertEquals(2, browser.calls)
        } finally {
            lease.close()
            host.stopAll()
            archive.delete()
        }
    }

    private fun browserProviderArchive(): File = File.createTempFile("etap-browser-provider-", ".etap").also { archive ->
        val packageJson = JSONObject()
            .put("manifest", JSONObject()
                .put("id", "test.etap.browser.provider")
                .put("name", "Browser provider")
                .put("version", "1.0.0")
                .put("runtime", "JS")
                .put("capabilities", JSONArray().put(PluginCapability.AGENT_TOOLS)))
            .put("tools", JSONArray().put(JSONObject()
                .put("name", "browser_read")
                .put("schema", JSONObject().put("type", "function").put("function", JSONObject()
                    .put("name", "browser_read")
                    .put("description", "Read browser information")
                    .put("parameters", JSONObject().put("type", "object").put("properties", JSONObject()))))
                .put("browserAction", "get_page_info")
                .put("risk", "READ_ONLY")))
            .put("browserSessionProviders", JSONArray().put(JSONObject()
                .put("id", "browser.transform")
                .put("script", "hooks/browser-provider.js")))
        ZipOutputStream(archive.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(packageJson.toString().toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("hooks/browser-provider.js"))
            zip.write("JSON.stringify({action:'get_page_info',arguments:{selector:'h1'}})".toByteArray())
            zip.closeEntry()
        }
    }

    private class RecordingBrowserSession : BrowserToolSession {
        override val sessionKey = "host-session"
        var received = JSONObject()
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
            received = JSONObject(args.toString())
            return BrowserToolResult("host browser result")
        }

        override fun executeDevtools(
            context: Context,
            args: JSONObject,
            runId: String,
            toolCallId: String,
            checkCancellation: () -> Unit,
        ): BrowserToolResult = error("not used")

        override fun interruptAgentAction(runId: String?) = Unit
    }
}
