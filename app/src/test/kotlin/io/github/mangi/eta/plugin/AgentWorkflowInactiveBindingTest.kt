package io.github.mangi.eta.plugin

import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AgentWorkflowInactiveBindingTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `inactive selected id matches no active workflow and never aggregates`() {
        val executed = mutableListOf<String>()
        val host = PluginHost(
            store = MemoryPluginStateStore(),
            grantedCapabilities = setOf(PluginCapability.AGENT_WORKFLOW),
            requireExplicitCapabilityGrants = true,
            pluginFilesDir = temporaryFolder.root,
            isolatedScriptExecutor = { _, _, script, _, _ ->
                executed += script
                "{\"instruction\":\"should not run\"}"
            },
        )
        val archive = temporaryFolder.newFile("inactive-workflow.etap")
        val manifest = JSONObject()
            .put("id", "test.workflow.inactive")
            .put("name", "Inactive workflow")
            .put("version", "1.0.0")
            .put("runtime", "JS")
            .put("capabilities", JSONArray().put(PluginCapability.AGENT_WORKFLOW))
        val payload = JSONObject()
            .put("manifest", manifest)
            .put("workflows", JSONArray().put(
                JSONObject().put("id", "workflow.active").put("script", "hooks/active.js"),
            ))
        ZipOutputStream(archive.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(payload.toString().toByteArray())
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("hooks/active.js"))
            zip.write("active".toByteArray())
            zip.closeEntry()
        }

        val loaded = EtapPackageLoader.load(archive)
        host.registerInstalledPackage(loaded, imported = true)
        host.startAll()
        host.grantCapabilities(loaded.manifest.id, setOf(PluginCapability.AGENT_WORKFLOW))
        host.enable(loaded.manifest.id, manual = true)

        val decision = host.agentWorkflowDecision("""{"tools":[]}""", workflowId = "workflow.removed")
        assertNull(decision)
        assertEquals(emptyList<String>(), executed)
        host.stopAll()
    }
}
