package io.github.mangi.eta.plugin

import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EtapWorkflowBindingTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `selected workflow is the only active workflow executed`() {
        val executed = mutableListOf<String>()
        val host = PluginHost(
            store = MemoryPluginStateStore(),
            grantedCapabilities = setOf(PluginCapability.AGENT_WORKFLOW),
            requireExplicitCapabilityGrants = true,
            pluginFilesDir = temporaryFolder.root,
            isolatedScriptExecutor = { _, _, script, _, _ ->
                executed += script
                "{}"
            },
        )
        val loaded = EtapPackageLoader.load(archive())
        host.registerInstalledPackage(loaded, imported = true)
        host.startAll()
        host.grantCapabilities(loaded.manifest.id, setOf(PluginCapability.AGENT_WORKFLOW))
        host.enable(loaded.manifest.id, manual = true)

        val selected = host.agentWorkflowDecision("""{"tools":[]}""", workflowId = "workflow.b")
        assertTrue(selected == null)
        assertEquals(listOf("workflow-b.js"), executed)

        host.stopAll()
    }

    private fun archive(): File = temporaryFolder.newFile("workflow-binding.etap").also { file ->
        val manifest = JSONObject()
            .put("id", "test.workflow.binding")
            .put("name", "Workflow binding")
            .put("version", "1.0.0")
            .put("runtime", "JS")
            .put("capabilities", JSONArray().put(PluginCapability.AGENT_WORKFLOW))
        val payload = JSONObject()
            .put("manifest", manifest)
            .put("workflows", JSONArray()
                .put(JSONObject().put("id", "workflow.a").put("script", "hooks/workflow-a.js"))
                .put(JSONObject().put("id", "workflow.b").put("script", "hooks/workflow-b.js")))
        ZipOutputStream(file.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(payload.toString().toByteArray())
            zip.closeEntry()
            listOf("workflow-a.js", "workflow-b.js").forEach { script ->
                zip.putNextEntry(ZipEntry("hooks/$script"))
                zip.write(script.toByteArray())
                zip.closeEntry()
            }
        }
    }
}
