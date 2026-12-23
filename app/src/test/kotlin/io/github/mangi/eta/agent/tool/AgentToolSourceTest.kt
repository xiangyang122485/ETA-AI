package io.github.mangi.eta.agent.tool

import android.app.Application
import android.content.Context
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.model.catalog.AgentToolSchema
import io.github.mangi.eta.agent.skill.ResolvedSkillContext
import io.github.mangi.eta.agent.skill.SkillIndexEntry
import io.github.mangi.eta.agent.skill.SkillIndexService
import io.github.mangi.eta.core.AgentLogger
import io.github.mangi.eta.data.db.EtaDatabase
import io.github.mangi.eta.data.model.McpAuthorizationType
import io.github.mangi.eta.data.model.McpProcessHost
import io.github.mangi.eta.data.model.McpProtocolMode
import io.github.mangi.eta.data.model.McpServerSetting
import io.github.mangi.eta.data.model.McpToolDefinition
import io.github.mangi.eta.data.model.McpTransportKind
import io.github.mangi.eta.data.repository.McpServerRepository
import java.io.File
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * `read_tool_sources` 报的必须是本轮真正注册的工具：目录来自模型侧同一份清单，
 * 关掉或不可用的工具不能出现在自省结果里，MCP 工具只以可调用的模型名出现一次。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class AgentToolSourceTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val context: Context get() = RuntimeEnvironment.getApplication()

    private val logger = object : AgentLogger {
        override fun debug(message: () -> String) = Unit
        override fun info(message: String) = Unit
        override fun warn(message: String) = Unit
        override fun error(message: String, throwable: Throwable?) = Unit
    }

    @Before
    fun setUp() {
        EtaDatabase.closeForTests()
        context.deleteDatabase("eta.db")
        McpServerRepository.init(context)
    }

    @After
    fun tearDown() {
        EtaDatabase.closeForTests()
        context.deleteDatabase("eta.db")
    }

    @Test
    fun builtinEntriesComeFromThePublishedCatalogWithoutMcpDuplicates() {
        val tools = tools(catalog = fakeCatalog())
        val result = execute(tools, JSONObject())

        val builtin = result.getJSONArray("builtin_tools")
        assertEquals(2, builtin.length())
        assertEquals("observe_screen", builtin.getJSONObject(0).getString("name"))
        assertEquals("search_notes", builtin.getJSONObject(1).getString("name"))
        assertEquals(2, result.getJSONObject("counts").getInt("builtin_tools"))
        // MCP 工具只从 mcp_servers 报一次，内置清单里不再重复。
        assertFalse(result.toString().contains("mcp_demo_read_tool"))
        assertTrue(result.has("mcp_servers"))
    }

    @Test
    fun longDescriptionsAreClippedToOneLine() {
        val longDescription = "Search notes. " + "detail ".repeat(60)
        val tools = tools(
            catalog = JSONArray().put(
                AgentToolSchema.function(
                    "search_notes",
                    longDescription,
                    JSONObject().put("type", "object"),
                ),
            ),
        )
        val result = execute(tools, JSONObject())
        val description = result.getJSONArray("builtin_tools").getJSONObject(0).getString("description")
        assertTrue(description.length <= 160)
        assertTrue(description.endsWith("…"))
        assertFalse(description.contains("\n"))
    }

    @Test
    fun queryFiltersNamesAndDescriptions() {
        val tools = tools(catalog = fakeCatalog())
        val byName = execute(tools, JSONObject().put("query", "OBSERVE"))
        assertEquals(1, byName.getJSONArray("builtin_tools").length())

        val byDescription = execute(tools, JSONObject().put("query", "keyword"))
        assertEquals("search_notes", byDescription.getJSONArray("builtin_tools").getJSONObject(0).getString("name"))
    }

    @Test
    fun kindFilterOmitsOtherSections() {
        val tools = tools(catalog = fakeCatalog())
        val result = execute(tools, JSONObject().put("kind", "skills"))
        assertFalse(result.has("builtin_tools"))
        assertFalse(result.has("mcp_servers"))
        assertTrue(result.has("skills"))
    }

    @Test
    fun singleToolDetailReturnsTheFullParameterSchema() {
        val tools = tools(catalog = fakeCatalog())
        val result = execute(tools, JSONObject().put("tool", "observe_screen"))
        val tool = result.getJSONObject("tool")
        assertEquals("builtin", result.getString("kind"))
        assertEquals("observe_screen", tool.getString("name"))
        assertEquals(
            "integer",
            tool.getJSONObject("parameters")
                .getJSONObject("properties")
                .getJSONObject("max_nodes")
                .getString("type"),
        )
    }

    @Test
    fun installedSkillsAreListedWithCapabilitiesAndCanBeDescribed() {
        val skillsRoot = temporaryFolder.newFolder("skills")
        writeSkill(skillsRoot, "note-helper", "Helps summarize local notes.")
        val indexService = SkillIndexService(context, skillsRoot)
        indexService.listSkillsForManagement(forceRefresh = true)
        val tools = tools(
            catalog = fakeCatalog(),
            skillIndexService = indexService,
            availableSkillIds = setOf("note-helper"),
        )

        val result = execute(tools, JSONObject().put("kind", "skills"))
        val skills = result.getJSONArray("skills")
        val skill = (0 until skills.length())
            .map(skills::getJSONObject)
            .first { it.getString("id") == "note-helper" }
        assertEquals("Helps summarize local notes.", skill.getString("description"))
        assertTrue(skill.getJSONArray("capabilities").length() == 0)

        val detail = execute(tools, JSONObject().put("tool", "note-helper"))
        assertEquals("skill", detail.getString("kind"))
        assertEquals("skills_read", detail.getJSONObject("tool").getString("read_with"))
    }

    @Test
    fun pluginSkillsAppearInTheRealToolDirectoryAndCanBeReadUntilDisabled() {
        val pluginEntry = SkillIndexEntry(
            id = "plugin-guide",
            name = "Plugin Guide",
            description = "In-memory plugin instructions",
            rootPath = "",
            skillFilePath = "",
            hasScripts = false,
            hasReferences = false,
            hasAssets = false,
            hasEvals = false,
            source = "plugin:test.owner",
            installed = true,
            pluginOwnerId = "test.owner",
            pluginGeneration = 7L,
        )
        var pluginEnabled = true
        val body = "Instructions supplied by the enabled plugin."
        val tools = tools(
            catalog = fakeCatalog(),
            availableSkillIds = setOf(pluginEntry.id),
            pluginEntries = { listOf(pluginEntry) },
            pluginResolvedSkill = { entry, reason ->
                if (!pluginEnabled || entry.id != pluginEntry.id) null
                else ResolvedSkillContext(
                    skillId = entry.id,
                    frontmatter = mapOf("name" to pluginEntry.name),
                    bodyMarkdown = body,
                    triggerReason = reason,
                )
            },
        )

        val listing = execute(tools, JSONObject().put("kind", "skills")).getJSONArray("skills")
        assertEquals(pluginEntry.id, listing.getJSONObject(0).getString("id"))
        val read = callSkillRead(tools, pluginEntry.id)
        assertTrue(read.toString(), read.getBoolean("ok"))
        assertEquals(body, read.getString("bodyMarkdown"))
        val resource = callSkillResource(tools, pluginEntry.id)
        assertEquals("RESOURCE_UNAVAILABLE", resource.getString("code"))

        pluginEnabled = false
        val nextRunTools = tools(
            catalog = fakeCatalog(),
            pluginEntries = { emptyList() },
        )
        assertEquals("NOT_FOUND", callSkillRead(nextRunTools, pluginEntry.id).getString("code"))
    }

    @Test
    fun diskSkillWithSameIdWinsOverPluginSkillAndReadFailureDoesNotFallback() {
        val root = temporaryFolder.newFolder("same-id-skills")
        writeSkill(root, "same-guide", "Disk version")
        val indexService = SkillIndexService(context, root).also { it.listSkillsForManagement(forceRefresh = true) }
        val pluginEntry = SkillIndexEntry(
            id = "same-guide",
            name = "Plugin version",
            description = "Must lose to disk source",
            rootPath = "",
            skillFilePath = "",
            hasScripts = false,
            hasReferences = false,
            hasAssets = false,
            hasEvals = false,
            source = "plugin:test.owner",
            installed = true,
        )
        var diskReads = 0
        val tools = tools(
            catalog = fakeCatalog(),
            skillIndexService = indexService,
            availableSkillIds = setOf("same-guide"),
            pluginEntries = { listOf(pluginEntry) },
            pluginResolvedSkill = { _, _ ->
                error("disk source must never fall back to plugin contents")
            },
        )
        val diskFile = File(root, "same-guide/SKILL.md")
        diskFile.writeText("not valid frontmatter")
        diskReads++

        val result = callSkillRead(tools, "same-guide")
        assertEquals("READ_FAILED", result.getString("code"))
        assertEquals(1, diskReads)
    }

    @Test
    fun mcpToolsUseTheModelCallableNameAndSchema() {
        val server = McpServerSetting(
            id = "demo1234",
            name = "Demo server",
            url = "",
            transport = McpTransportKind.STDIO,
            command = "python3 -m demo",
            processHost = McpProcessHost.NATIVE,
            protocolMode = McpProtocolMode.AUTO,
            authorizationType = McpAuthorizationType.NONE,
        )
        runBlocking {
            val added = McpServerRepository.add(server, bearerToken = "")
            McpServerRepository.update(
                added.copy(
                    tools = listOf(
                        McpToolDefinition(
                            name = "read_calendar",
                            description = "Read calendar entries",
                            inputSchemaJson = """{"type":"object","properties":{"day":{"type":"string"}}}""",
                        ),
                    ),
                    enabledToolNames = setOf("read_calendar"),
                    lastProtocolVersion = McpProtocolMode.LEGACY,
                    toolsExpireAt = System.currentTimeMillis() + 600_000,
                ),
            )
        }
        val tools = tools(catalog = fakeCatalog())

        val result = execute(tools, JSONObject().put("kind", "mcp"))
        val servers = result.getJSONArray("mcp_servers")
        val listed = (0 until servers.length())
            .map(servers::getJSONObject)
            .first { it.getString("id") == "demo1234" }
        val modelName = listed.getJSONArray("tools").getJSONObject(0).getString("name")
        assertTrue(modelName.startsWith("mcp_demo1234_read_calendar_"))
        assertEquals("read_calendar", listed.getJSONArray("tools").getJSONObject(0).getString("server_tool"))

        val detail = execute(tools, JSONObject().put("tool", modelName))
        assertEquals("mcp", detail.getString("kind"))
        assertEquals(
            "string",
            detail.getJSONObject("tool")
                .getJSONObject("parameters")
                .getJSONObject("properties")
                .getJSONObject("day")
                .getString("type"),
        )
    }

    @Test
    fun unknownNamesAndKindsAreRejectedBeforeDoingWork() {
        val tools = tools(catalog = fakeCatalog())
        val missing = call(tools, JSONObject().put("tool", "no_such_tool"))
        assertEquals("TOOL_NOT_FOUND", missing.getString("code"))

        val invalidKind = call(tools, JSONObject().put("kind", "packages"))
        assertEquals("INVALID_ARGUMENT", invalidKind.getString("code"))
    }

    @Test
    fun missingCatalogDegradesToAnEmptyBuiltinSection() {
        val tools = tools(catalog = null)
        val result = execute(tools, JSONObject().put("kind", "builtin"))
        assertEquals(0, result.getJSONArray("builtin_tools").length())
        assertEquals(0, result.getJSONObject("counts").getInt("builtin_tools"))
    }

    private fun tools(
        catalog: JSONArray?,
        skillIndexService: SkillIndexService? = null,
        availableSkillIds: Set<String> = emptySet(),
        pluginEntries: () -> List<SkillIndexEntry> = { emptyList() },
        pluginResolvedSkill: (SkillIndexEntry, String) -> io.github.mangi.eta.agent.skill.ResolvedSkillContext? = { _, _ -> null },
    ): AgentLocalTools = AgentLocalTools(
        context = context,
        logger = logger,
        skillIndexService = skillIndexService,
        runAvailableSkillIds = availableSkillIds,
        toolCatalogProvider = { catalog },
        pluginSkillEntriesProvider = pluginEntries,
        pluginSkillResolver = pluginResolvedSkill,
        rootAvailable = { false },
        privilegedAvailable = { false },
    )

    private fun fakeCatalog(): JSONArray = JSONArray()
        .put(
            AgentToolSchema.function(
                "observe_screen",
                "Read the current screen tree.",
                JSONObject()
                    .put("type", "object")
                    .put(
                        "properties",
                        JSONObject().put("max_nodes", JSONObject().put("type", "integer")),
                    ),
            ),
        )
        .put(
            AgentToolSchema.function(
                "search_notes",
                "Search local notes by keyword.",
                JSONObject().put("type", "object"),
            ),
        )
        .put(
            AgentToolSchema.function(
                "mcp_demo_read_tool",
                "Server-provided tool.",
                JSONObject().put("type", "object"),
            ),
        )

    private fun execute(tools: AgentLocalTools, args: JSONObject): JSONObject =
        call(tools, args).also { assertTrue("read_tool_sources 没有成功返回：$it", it.optBoolean("ok")) }

    private fun call(tools: AgentLocalTools, args: JSONObject): JSONObject =
        JSONObject(
            tools.execute(
                AgentModelClient.ToolCall("call-read-tool-sources", "read_tool_sources", args.toString()),
            ).content,
        )

    private fun callSkillRead(tools: AgentLocalTools, id: String): JSONObject =
        JSONObject(
            tools.execute(
                AgentModelClient.ToolCall("read-skill", "skills_read", JSONObject().put("skillId", id).toString()),
            ).content,
        )

    private fun callSkillResource(tools: AgentLocalTools, id: String): JSONObject =
        JSONObject(
            tools.execute(
                AgentModelClient.ToolCall(
                    "read-skill-resource",
                    "skills_read_resource",
                    JSONObject().put("skillId", id).put("relativePath", "references/guide.md").toString(),
                ),
            ).content,
        )

    private fun writeSkill(root: File, id: String, description: String) {
        val dir = File(root, id).also { it.mkdirs() }
        File(dir, "SKILL.md").writeText(
            """
            ---
            name: $id
            description: $description
            ---

            Skill body for $id.
            """.trimIndent(),
        )
    }
}
