package io.github.mangi.eta.plugin

import io.github.mangi.eta.agent.scheduler.ScheduledTaskEvents
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EtapExternalCapabilityAllowlistRegressionTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private enum class Surface(val capabilities: Set<String>, val loaderMismatch: String, val keys: List<String>) {
        TOOLS(setOf(PluginCapability.AGENT_TOOLS), "ETAP_TOOL_COUNT_INVALID", listOf("tools")),
        SKILLS(setOf(PluginCapability.SKILLS), "ETAP_SKILL_COUNT_INVALID", listOf("skills")),
        PROMPT(setOf(PluginCapability.PROMPT), "ETAP_PROMPT_COUNT_INVALID", listOf("promptSegments")),
        UI(setOf(PluginCapability.UI), "ETAP_UI_PAYLOAD_INVALID", listOf("uiPages", "features")),
        MCP(setOf(PluginCapability.MCP, PluginCapability.NETWORK), "ETAP_MCP_COUNT_INVALID", listOf("mcpServers")),
        CONTEXT(setOf(PluginCapability.CONTEXT), "ETAP_CAPABILITY_PAYLOAD_MISMATCH", listOf("context")),
        EVENTS(setOf(PluginCapability.EVENT, PluginCapability.BACKGROUND_EVENTS), "ETAP_CAPABILITY_PAYLOAD_MISMATCH", listOf("scheduler")),
        HOOKS(setOf(PluginCapability.AGENT_HOOKS), "ETAP_HOOK_COUNT_INVALID", listOf("hooks")),
        OBSERVER(setOf(PluginCapability.AGENT_OBSERVER), "ETAP_CAPABILITY_PAYLOAD_MISMATCH", listOf("observers")),
        WORKFLOW(setOf(PluginCapability.AGENT_WORKFLOW), "ETAP_CAPABILITY_PAYLOAD_MISMATCH", listOf("workflows")),
        EXECUTION(setOf(PluginCapability.EXECUTION_ENVIRONMENT, PluginCapability.TERMINAL), "ETAP_CAPABILITY_PAYLOAD_MISMATCH", listOf("executionEnvironments")),
    }

    private val allSurfaces = Surface.entries.toSet()
    private val allowed = capabilitiesFor(allSurfaces)
    private val demo by lazy { sample("eta-demo-kit") }
    private val mcp by lazy { sample("eta-mcp-lifecycle") }
    private val demoManifest by lazy { readSampleManifest(demo) }
    private val mcpManifest by lazy { readSampleManifest(mcp) }

    @Test
    fun `repository samples and each supported capability reach external registration`() {
        assertRegistered(EtapPackageLoader.load(demo), capabilitiesFor(setOf(Surface.TOOLS, Surface.SKILLS, Surface.UI)))
        assertRegistered(EtapPackageLoader.load(mcp), Surface.MCP.capabilities)
        for (surface in Surface.entries) {
            val loaded = EtapPackageLoader.load(archive(surface.capabilities, setOf(surface)))
            assertRegistered(loaded, surface.capabilities)
        }
        // Both forms of UI are independently sufficient.
        assertRegistered(EtapPackageLoader.load(archive(Surface.UI.capabilities, setOf(Surface.UI)) {
            remove("features")
        }), Surface.UI.capabilities)
        assertRegistered(EtapPackageLoader.load(archive(Surface.UI.capabilities, setOf(Surface.UI)) {
            remove("uiPages")
        }), Surface.UI.capabilities)
        assertRegistered(loadAllSurfaces(), allowed)
    }

    @Test
    fun `image generation sample passes both capability gates`() {
        assertRegistered(
            EtapPackageLoader.load(sample("eta-pollinations-image")),
            setOf(
                PluginCapability.AGENT_TOOLS,
                PluginCapability.SKILLS,
                PluginCapability.SECRETS,
                PluginCapability.IMAGE_GENERATION,
                PluginCapability.NETWORK,
            ),
        )
    }

    @Test
    fun `host only capabilities and the empty set are rejected at both gates`() {
        val hostOnly = setOf(
            PluginCapability.SERVICES, PluginCapability.STORAGE, PluginCapability.SIDECAR,
        )
        assertEquals(
            PluginCapability.all - PluginCapability.MODEL - PluginCapability.FILES -
                PluginCapability.DEVICE - PluginCapability.UI_AUTOMATION - PluginCapability.PROMPT_OVERRIDE -
                PluginCapability.SECRETS - PluginCapability.IMAGE_GENERATION - PluginCapability.MULTIMODAL_GENERATION,
            allowed + hostOnly + PluginCapability.SCHEDULER + PluginCapability.TTS +
                PluginCapability.EXECUTION_BACKEND + PluginCapability.SIDECAR_PLUGIN,
        )
        val valid = loadAllSurfaces()
        for (capability in hostOnly) {
            val capabilities = allowed + capability
            assertLoaderRejected("declared $capability", "ETAP_CAPABILITY_SET_INVALID", archive(capabilities))
            assertHostRejected("declared $capability", "ETAP_CAPABILITY_SET_INVALID", valid.withCapabilities(capabilities))
        }
        assertLoaderRejected("empty set", "ETAP_CAPABILITY_SET_INVALID", archive(emptySet(), emptySet()))
        assertHostRejected("empty set", "ETAP_CAPABILITY_SET_INVALID", valid.withCapabilities(emptySet()))
    }

    @Test
    fun `provider browser and tts are not external capability names`() {
        // These provider, browser, and TTS payload names are not ETAP capability identifiers.
        val valid = loadAllSurfaces()
        for (surfaceName in listOf("provider", "browser")) {
            val capabilities = allowed + surfaceName
            val file = archive(capabilities)
            for ((gate, failure) in listOf(
                "loader" to runCatching { EtapPackageLoader.load(file) }.exceptionOrNull(),
                "typed host input" to runCatching { valid.withCapabilities(capabilities) }.exceptionOrNull(),
            )) {
                assertTrue("$gate must reject unknown capability $surfaceName: $failure", failure is IllegalArgumentException)
                assertTrue("$gate must reject the capability itself", failure?.message.orEmpty().contains("unknown capabilities [$surfaceName]"))
            }
        }
    }

    @Test
    fun `payload and declaration must match in both directions at both gates`() {
        val valid = loadAllSurfaces()
        for (surface in Surface.entries) {
            val missing = "$surface declared without its payload"
            val undeclared = "$surface payload without its declaration"
            val remainingCapabilities = allowed - surface.capabilities
            assertLoaderRejected(missing, surface.loaderMismatch, archive(allowed, allSurfaces - surface))
            assertHostRejected(missing, "ETAP_CAPABILITY_PAYLOAD_MISMATCH", valid.withoutPayload(surface))
            val undeclaredLoaderMismatch = when (surface) {
                Surface.OBSERVER -> "ETAP_OBSERVER_COUNT_INVALID"
                Surface.WORKFLOW -> "ETAP_WORKFLOW_COUNT_INVALID"
                else -> surface.loaderMismatch
            }
            assertLoaderRejected(undeclared, undeclaredLoaderMismatch, archive(remainingCapabilities))
            assertHostRejected(undeclared, "ETAP_CAPABILITY_PAYLOAD_MISMATCH", valid.withCapabilities(remainingCapabilities))
        }
    }

    @Test
    fun `mcp and network must be declared together independently of payload presence`() {
        val valid = loadAllSurfaces()
        for (omitted in Surface.MCP.capabilities) {
            val capabilities = allowed - omitted
            for (hasMcpPayload in listOf(true, false)) {
                val scenario = "$omitted omitted, MCP payload present=$hasMcpPayload"
                val payloads = if (hasMcpPayload) allSurfaces else allSurfaces - Surface.MCP
                val definition = if (hasMcpPayload) valid else valid.withoutPayload(Surface.MCP)
                assertLoaderRejected(scenario, "ETAP_MCP_CAPABILITY_PAIR_INVALID", archive(capabilities, payloads))
                assertHostRejected(scenario, "ETAP_MCP_CAPABILITY_PAIR_INVALID", definition.withCapabilities(capabilities))
            }
        }
    }

    @Test
    fun `static scheduler tasks require scheduler and matching background event declarations`() {
        val task = EtapSchedulerTaskDefinition(
            "allowlist.task", "Static task", "Static test text", ScheduledTaskEvents.POWER_CONNECTED,
        )
        val schedulerCapabilities = allowed + PluginCapability.SCHEDULER
        assertLoaderRejected(
            "scheduler declaration only", "ETAP_CAPABILITY_PAYLOAD_MISMATCH", archive(schedulerCapabilities),
        )
        val taskCapabilities = schedulerCapabilities + PluginCapability.BACKGROUND_EVENTS
        val taskArchive = archive(taskCapabilities) {
            getJSONObject("scheduler").put("tasks", JSONArray().put(JSONObject()
                .put("taskId", task.taskId).put("name", task.name).put("prompt", task.prompt).put("eventKey", task.eventKey)))
        }
        assertEquals(listOf(task), EtapPackageLoader.load(taskArchive).schedulerTasks)
        assertRegistered(EtapPackageLoader.load(taskArchive), taskCapabilities)
    }

    private fun loadAllSurfaces(): LoadedEtapPackage = EtapPackageLoader.load(archive(allowed))

    private fun assertRegistered(definition: LoadedEtapPackage, capabilities: Set<String>) {
        val id = definition.manifest.id
        val host = PluginHost(store = MemoryPluginStateStore())
        assertEquals("loader capabilities for $id", capabilities, definition.manifest.capabilities)
        host.registerInstalledPackage(definition)
        assertEquals("external registration for $capabilities",
            listOf(PluginHost.PluginStatus(id, PluginHost.PluginState.REGISTERED, 0, external = true)), host.status())
        assertEquals("host capabilities for $id", capabilities, host.declaredCapabilities(id))
    }

    private fun assertLoaderRejected(scenario: String, code: String, file: File) {
        assertRejected("loader: $scenario", code) { EtapPackageLoader.load(file) }
    }

    private fun assertHostRejected(scenario: String, code: String, definition: LoadedEtapPackage) {
        val host = PluginHost(store = MemoryPluginStateStore())
        assertRejected("host: $scenario", code) { host.registerInstalledPackage(definition) }
        assertTrue("host registered a rejected package: $scenario", host.status().isEmpty())
    }

    private fun assertRejected(scenario: String, code: String, action: () -> Unit) {
        val failure = runCatching(action).exceptionOrNull()
        assertTrue("$scenario expected a policy rejection, got $failure", failure is IllegalArgumentException)
        assertEquals(scenario, code, failure?.message)
    }

    private fun LoadedEtapPackage.withCapabilities(capabilities: Set<String>) = copy(
        manifest = manifest.copy(capabilities = capabilities),
    )

    private fun LoadedEtapPackage.withoutPayload(surface: Surface): LoadedEtapPackage = when (surface) {
        Surface.TOOLS -> copy(tools = emptyList())
        Surface.SKILLS -> copy(skills = emptyList())
        Surface.PROMPT -> copy(promptSegments = emptyList())
        Surface.UI -> copy(uiPages = emptyList(), features = emptyList())
        Surface.MCP -> copy(mcpServers = emptyList())
        Surface.CONTEXT -> copy(contextSources = emptyList())
        Surface.EVENTS -> copy(backgroundEvents = emptyList())
        Surface.HOOKS -> copy(hooks = emptyList())
        Surface.OBSERVER -> copy(observers = emptyList())
        Surface.WORKFLOW -> copy(workflows = emptyList())
        Surface.EXECUTION -> copy(executionEnvironments = emptyList())
    }

    private fun capabilitiesFor(surfaces: Set<Surface>) = surfaces.flatMap { it.capabilities }.toSet()

    private fun archive(
        capabilities: Set<String>,
        payloads: Set<Surface> = allSurfaces,
        edit: JSONObject.() -> Unit = {},
    ): File {
        val manifest = JSONObject(demoManifest.getJSONObject("manifest").toString())
            .put("id", "eta.test.allowlist").put("capabilities", JSONArray(capabilities.sorted()))
        val json = JSONObject().put("manifest", manifest)
        val payloadSource = JSONObject(demoManifest.toString())
            .put("hooks", JSONArray().put(JSONObject()
                .put("id", "allowlist.hook").put("event", "agent.run.started").put("script", "hooks/run-start.js")))
            .put("observers", JSONArray().put(JSONObject()
                .put("id", "allowlist.observer").put("events", JSONArray().put("agent.run.started"))
                .put("script", "hooks/observer.js")))
            .put("workflows", JSONArray().put(JSONObject()
                .put("id", "allowlist.workflow").put("script", "hooks/workflow.js")))
            .put("mcpServers", mcpManifest.getJSONArray("mcpServers"))
            .put("promptSegments", JSONArray().put(JSONObject().put("id", "allowlist.prompt").put("text", "Static prompt.")))
            .put("context", JSONObject().put("version", 1).put("sources", JSONArray().put(JSONObject()
                .put("sourceId", "allowlist.ref").put("title", "Reference").put("text", "Static reference."))))
            .put("scheduler", JSONObject().put("version", 1).put("events", JSONArray().put(JSONObject()
                .put("eventKey", ScheduledTaskEvents.POWER_CONNECTED).put("script", "events/background.js"))))
            .put("executionEnvironments", JSONArray().put(JSONObject()
                .put("id", "linux.sample").put("label", "Linux sample")
                .put("aliases", JSONArray()).put("script", "hooks/shell.js")))
        for (surface in payloads) {
            for (key in surface.keys) json.put(key, payloadSource.get(key))
        }
        json.edit()
        return temporaryFolder.newFile().also { file ->
            ZipOutputStream(file.outputStream()).use { zip ->
                zip.writeEntry("manifest.json", json.toString().toByteArray(Charsets.UTF_8))
                val scriptPaths = buildList {
                    if (Surface.TOOLS in payloads) add(json.getJSONArray("tools").getJSONObject(0).getString("script"))
                    if (Surface.HOOKS in payloads) add(json.getJSONArray("hooks").getJSONObject(0).getString("script"))
                    if (Surface.OBSERVER in payloads) add(json.getJSONArray("observers").getJSONObject(0).getString("script"))
                    if (Surface.WORKFLOW in payloads) add(json.getJSONArray("workflows").getJSONObject(0).getString("script"))
                    if (Surface.EXECUTION in payloads) add(json.getJSONArray("executionEnvironments").getJSONObject(0).getString("script"))
                    if (Surface.EVENTS in payloads) add(json.getJSONObject("scheduler").getJSONArray("events").getJSONObject(0).getString("script"))
                }
                ZipFile(demo).use { source ->
                    scriptPaths.forEach { scriptPath ->
                        zip.writeEntry(scriptPath, "JSON.stringify(args)".toByteArray(Charsets.UTF_8))
                    }
                }
            }
        }
    }

    private fun ZipOutputStream.writeEntry(name: String, bytes: ByteArray) {
        putNextEntry(ZipEntry(name))
        write(bytes)
        closeEntry()
    }

    private fun readSampleManifest(file: File): JSONObject = ZipFile(file).use { zip ->
        zip.getInputStream(zip.getEntry("manifest.json")).bufferedReader(Charsets.UTF_8).use { JSONObject(it.readText()) }
    }

    private fun sample(name: String): File = generateSequence(File(requireNotNull(System.getProperty("user.dir"))).canonicalFile) {
        it.parentFile
    }.map { File(it, "samples/plugins/$name.etap") }.firstOrNull { it.isFile }
        ?: error("Repository ETAP fixture not found: $name.etap")
}
