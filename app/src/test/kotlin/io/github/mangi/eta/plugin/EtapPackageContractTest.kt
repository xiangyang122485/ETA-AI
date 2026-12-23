package io.github.mangi.eta.plugin

import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import io.github.mangi.eta.agent.scheduler.ScheduledTaskEvents
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.Rule

class EtapPackageContractTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val packageCapabilities = setOf(
        PluginCapability.AGENT_TOOLS,
        PluginCapability.SKILLS,
        PluginCapability.PROMPT,
        PluginCapability.UI,
        PluginCapability.MCP,
        PluginCapability.NETWORK,
        PluginCapability.CONTEXT,
        PluginCapability.EVENT,
        PluginCapability.BACKGROUND_EVENTS,
        PluginCapability.EXECUTION_ENVIRONMENT,
        PluginCapability.TERMINAL,
    )

    private fun archive(capabilities: Set<String>, payloads: Set<String> = capabilities): File {
        val file = temporaryFolder.newFile("contract-${UUID.randomUUID()}.etap")
        val json = JSONObject().put(
            "manifest",
            JSONObject().put("id", "contract.plugin").put("name", "Contract")
                .put("version", "1").put("runtime", "JS").put("capabilities", JSONArray(capabilities)),
        )
        if (PluginCapability.AGENT_TOOLS in payloads) {
            json.put("tools", JSONArray().put(JSONObject().put("name", "echo").put("script", "tools/echo.js")
                .put("risk", PluginToolRisk.READ_ONLY.name).put("schema", JSONObject().put("type", "function")
                    .put("function", JSONObject().put("name", "echo").put("parameters", JSONObject().put("type", "object"))))))
        }
        if (PluginCapability.SKILLS in payloads) json.put("skills", JSONArray().put(JSONObject()
            .put("id", "contract.skill").put("name", "Skill").put("instructions", "Do the task.")))
        if (PluginCapability.PROMPT in payloads) json.put("promptSegments", JSONArray().put(JSONObject()
            .put("id", "contract.prompt").put("text", "Prompt text.")))
        if (PluginCapability.UI in payloads) json.put("features", JSONArray().put(JSONObject()
            .put("id", "contract.feature").put("title", "Feature").put("response", "Done.")))
        if (PluginCapability.MCP in payloads) json.put("mcpServers", JSONArray().put(JSONObject()
            .put("id", "contract.remote").put("name", "Remote").put("url", "https://mcp.example.test/rpc")))
        if (PluginCapability.CONTEXT in payloads) json.put("context", JSONObject().put("version", 1)
            .put("sources", JSONArray().put(JSONObject().put("sourceId", "contract.ref")
                .put("title", "Reference").put("text", "Static text."))))
        if (PluginCapability.EXECUTION_ENVIRONMENT in payloads) json.put("executionEnvironments", JSONArray().put(JSONObject()
            .put("id", "linux.contract").put("label", "Linux contract").put("aliases", JSONArray())
            .put("script", "hooks/shell.js")))
        if (PluginCapability.SCHEDULER in payloads || PluginCapability.EVENT in payloads ||
            PluginCapability.BACKGROUND_EVENTS in payloads
        ) {
            val scheduler = JSONObject().put("version", 1)
            if (PluginCapability.SCHEDULER in payloads) scheduler.put("tasks", JSONArray().put(JSONObject()
                .put("taskId", "contract.task").put("name", "Task").put("prompt", "Run task.")
                .put("eventKey", ScheduledTaskEvents.POWER_CONNECTED).put("script", "events/background.js")))
            if (PluginCapability.EVENT in payloads || PluginCapability.BACKGROUND_EVENTS in payloads) scheduler.put("events", JSONArray().put(JSONObject()
                .put("eventKey", ScheduledTaskEvents.POWER_CONNECTED).put("script", "events/background.js")))
            json.put("scheduler", scheduler)
        }
        ZipOutputStream(FileOutputStream(file)).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(json.toString().toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            if (PluginCapability.AGENT_TOOLS in payloads) {
                zip.putNextEntry(ZipEntry("tools/echo.js"))
                zip.write("JSON.stringify(args)".toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
            if (PluginCapability.EXECUTION_ENVIRONMENT in payloads) {
                zip.putNextEntry(ZipEntry("hooks/shell.js"))
                zip.write("JSON.stringify(args)".toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
            if (PluginCapability.EVENT in payloads || PluginCapability.BACKGROUND_EVENTS in payloads) {
                zip.putNextEntry(ZipEntry("events/background.js"))
                zip.write("void 0".toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }
        return file
    }

    @Test
    fun `allowlist entries load and internal or unknown capabilities fail closed`() {
        packageCapabilities.forEach { capability ->
            val caps = when (capability) {
                PluginCapability.MCP, PluginCapability.NETWORK -> setOf(PluginCapability.MCP, PluginCapability.NETWORK)
                PluginCapability.EXECUTION_ENVIRONMENT, PluginCapability.TERMINAL ->
                    setOf(PluginCapability.EXECUTION_ENVIRONMENT, PluginCapability.TERMINAL)
                PluginCapability.EVENT, PluginCapability.BACKGROUND_EVENTS ->
                    setOf(PluginCapability.EVENT, PluginCapability.BACKGROUND_EVENTS)
                else -> setOf(capability)
            }
            assertTrue("allowlisted capability $capability", runCatching { EtapPackageLoader.load(archive(caps)) }.isSuccess)
        }
        (setOf(PluginCapability.SERVICES)).forEach { capability ->
            val failure = runCatching { EtapPackageLoader.load(archive(setOf(capability))) }.exceptionOrNull()
            assertEquals("ETAP_CAPABILITY_SET_INVALID", failure?.message)
        }
        assertTrue(runCatching { EtapPackageLoader.load(archive(setOf("unknown.capability"))) }.isFailure)
    }

    @Test
    fun `loader requires declaration and payload to agree in both directions`() {
        val payloadCapabilities = packageCapabilities - setOf(
            PluginCapability.MCP, PluginCapability.NETWORK,
            PluginCapability.EXECUTION_ENVIRONMENT, PluginCapability.TERMINAL,
        )
        payloadCapabilities.forEach { capability ->
            assertTrue("undeclared payload $capability", runCatching {
                EtapPackageLoader.load(archive(emptySet(), setOf(capability)))
            }.isFailure)
            assertTrue("missing payload $capability", runCatching {
                EtapPackageLoader.load(archive(setOf(capability), emptySet()))
            }.isFailure)
        }
        listOf(setOf(PluginCapability.MCP), setOf(PluginCapability.NETWORK)).forEach { caps ->
            assertEquals("ETAP_MCP_CAPABILITY_PAIR_INVALID", runCatching {
                EtapPackageLoader.load(archive(caps, emptySet()))
            }.exceptionOrNull()?.message)
        }
        assertTrue(runCatching {
            EtapPackageLoader.load(archive(setOf(PluginCapability.MCP, PluginCapability.NETWORK), emptySet()))
        }.isFailure)
    }

    @Test
    fun `loaded package is revalidated before host registration`() {
        val valid = EtapPackageLoader.load(archive(setOf(PluginCapability.CONTEXT)))
        val host = PluginHost(store = MemoryPluginStateStore())
        setOf(PluginCapability.SERVICES).forEach { capability ->
            val internal = valid.copy(manifest = valid.manifest.copy(capabilities = setOf(capability)))
            assertEquals("ETAP_CAPABILITY_SET_INVALID", runCatching {
                host.registerInstalledPackage(internal)
            }.exceptionOrNull()?.message)
        }
        val payloadMismatch = valid.copy(contextSources = emptyList())
        assertEquals("ETAP_CAPABILITY_PAYLOAD_MISMATCH", runCatching {
            host.registerInstalledPackage(payloadMismatch)
        }.exceptionOrNull()?.message)
        assertTrue(host.status().isEmpty())
    }
}
