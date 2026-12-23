package io.github.mangi.eta.plugin

import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EtapAgentHookLifecycleTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private fun archive(event: String = "agent.run.started"): File {
        val file = temporaryFolder.newFile("agent-hook-${event.replace('.', '-')}.etap")
        val manifest = JSONObject()
            .put("id", "test.hooks")
            .put("name", "Agent hooks")
            .put("version", "1.0.0")
            .put("runtime", "JS")
            .put("defaultEnabled", false)
            .put("maxCrashes", 1)
            .put("capabilities", JSONArray().put(PluginCapability.AGENT_HOOKS))
        val json = JSONObject()
            .put("manifest", manifest)
            .put("hooks", JSONArray().put(JSONObject()
                .put("id", "run-start")
                .put("event", event)
                .put("script", "hooks/run-start.js")))
        ZipOutputStream(FileOutputStream(file)).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(json.toString().toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("hooks/"))
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("hooks/run-start.js"))
            zip.write("JSON.stringify(args)".toByteArray(Charsets.UTF_8))
            zip.closeEntry()
        }
        return file
    }

    @Test
    fun `external observe hook dispatches only while authorized and active`() {
        val invoked = AtomicInteger()
        var arguments = ""
        val host = PluginHost(
            store = MemoryPluginStateStore(),
            grantedCapabilities = setOf(PluginCapability.AGENT_HOOKS),
            requireExplicitCapabilityGrants = true,
            isolatedScriptExecutor = { _, _, script, args, _ ->
                assertEquals("JSON.stringify(args)", script)
                arguments = args
                invoked.incrementAndGet()
                "{}"
            },
        )
        val loaded = EtapPackageLoader.load(archive())
        host.registerInstalledPackage(loaded)
        host.startAll()
        host.grantCapabilities(loaded.manifest.id, setOf(PluginCapability.AGENT_HOOKS))
        host.enable(loaded.manifest.id, manual = true)

        host.dispatchAgentLifecycleEvent(
            AgentLifecycleEvent("session-1", "run-0", AgentLifecycleEventType.TOOL_STARTED),
        )
        assertEquals(0, invoked.get())
        host.dispatchAgentLifecycleEvent(
            AgentLifecycleEvent("session-1", "run-1", AgentLifecycleEventType.RUN_STARTED),
        )

        assertEquals(1, invoked.get())
        assertTrue(arguments.contains("\"event\":\"agent.run.started\""))
        host.revokeCapabilities(loaded.manifest.id, setOf(PluginCapability.AGENT_HOOKS))
        host.dispatchAgentLifecycleEvent(
            AgentLifecycleEvent("session-1", "run-2", AgentLifecycleEventType.RUN_STARTED),
        )
        assertEquals(1, invoked.get())
        host.stopAll()
    }

    @Test
    fun `external hook payload requires its declared capability`() {
        val loaded = EtapPackageLoader.load(archive())
        assertEquals(PluginCapability.AGENT_HOOKS, loaded.manifest.capabilities.single())
        assertEquals(AgentLifecycleEventType.RUN_STARTED, loaded.hooks.single().event)
        val compaction = EtapPackageLoader.load(archive("agent.compaction.finished"))
        assertEquals(AgentLifecycleEventType.COMPACTION_FINISHED, compaction.hooks.single().event)
    }
}
