package io.github.mangi.eta.plugin

import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EtapObserverLifecycleTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `external observer executes safe event payload and stops after capability revocation`() {
        val calls = mutableListOf<JSONObject>()
        val host = PluginHost(
            store = MemoryPluginStateStore(),
            grantedCapabilities = setOf(PluginCapability.AGENT_OBSERVER),
            requireExplicitCapabilityGrants = true,
            isolatedScriptExecutor = { _, _, _, argumentsJson, isCancelled ->
                assertFalse(isCancelled())
                calls += JSONObject(argumentsJson)
                "{}"
            },
        )
        val loaded = EtapPackageLoader.load(observerArchive())
        val pluginId = loaded.manifest.id
        host.registerInstalledPackage(loaded)
        host.startAll()
        val denied = runCatching { host.enable(pluginId, manual = true) }.exceptionOrNull()
        assertEquals("CAPABILITY_DENIED", (denied as? PluginException)?.code)
        host.grantCapabilities(pluginId, setOf(PluginCapability.AGENT_OBSERVER))
        host.enable(pluginId, manual = true)
        host.dispatchAgentLifecycleEvent(
            AgentLifecycleEvent(
                sessionId = "session-1",
                runId = "run-1",
                type = AgentLifecycleEventType.RUN_STARTED,
            ),
        )
        host.dispatchAgentLifecycleEvent(
            AgentLifecycleEvent(
                sessionId = "session-1",
                runId = "run-1",
                type = AgentLifecycleEventType.RUN_FINISHED,
            ),
        )

        assertEquals(1, calls.size)
        assertEquals("session-1", calls.single().getString("sessionId"))
        assertEquals("run-1", calls.single().getString("runId"))
        assertEquals("agent.run.started", calls.single().getString("event"))
        assertFalse(calls.single().has("content"))

        host.revokeCapabilities(pluginId, setOf(PluginCapability.AGENT_OBSERVER))
        host.dispatchAgentLifecycleEvent(
            AgentLifecycleEvent("session-1", "run-2", AgentLifecycleEventType.RUN_STARTED),
        )
        assertEquals(1, calls.size)
    }

    private fun observerArchive(): File {
        val manifest = JSONObject()
            .put("id", "test.etap.observer.lifecycle")
            .put("name", "Observer lifecycle fixture")
            .put("version", "1.0.0")
            .put("runtime", "JS")
            .put("defaultEnabled", false)
            .put("maxCrashes", 1)
            .put("capabilities", JSONArray().put(PluginCapability.AGENT_OBSERVER))
        val packageJson = JSONObject()
            .put("manifest", manifest)
            .put("observers", JSONArray().put(JSONObject()
                .put("id", "observer.lifecycle")
                .put("events", JSONArray().put("agent.run.started"))
                .put("script", "hooks/observer.js")))
        return temporaryFolder.newFile("observer.etap").also { archive ->
            ZipOutputStream(archive.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("manifest.json"))
                zip.write(packageJson.toString().toByteArray(Charsets.UTF_8))
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("hooks/observer.js"))
                zip.write("JSON.stringify(args)".toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }
    }
}
