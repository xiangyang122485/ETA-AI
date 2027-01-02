package io.github.mangi.eta.agent.model.catalog

import io.github.mangi.eta.agent.tool.AgentToolCapabilities
import io.github.mangi.eta.agent.tool.AgentToolRequirements
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentToolCatalogTest {
    @Test
    fun retiredRuntimeProbeCannotBePublishedOrColdEnabled() {
        val name = "runtime_probe"
        val tools = AgentToolCatalog.build(
            terminalTools = true,
            browserTools = true,
            deviceSensitiveReadTools = true,
            deviceSensitiveActionTools = true,
            capabilities = AgentToolCapabilities(rootAvailable = true),
        )
        assertFalse(name in tools.toolNames())
        assertFalse(name in AgentToolRequirements.toolNames)
        assertFalse(name in ToolCatalogSplit.coldToolNames)
        assertFalse(ToolCatalogSplit.enableSchema().toString().contains(name))

        val activation = ToolCatalogSplit.ToolActivation()
        val enableByName = JSONObject(ToolCatalogSplit.enableResultJson(activation, """{"names":["$name"]}"""))
        assertEquals("NO_MATCHING_TOOLS", enableByName.getString("code"))
        val enableByFamily = JSONObject(ToolCatalogSplit.enableResultJson(activation, """{"families":["debug_misc"]}"""))
        assertTrue(enableByFamily.getBoolean("ok"))
        assertFalse(activation.isEnabled(name))
        assertFalse(name in ToolCatalogSplit.split(tools, activation).hot.toolNames())
    }

    @Test
    fun featureFlagsProduceExactUniqueToolUnions() {
        val base = AgentToolCatalog.build(
            terminalTools = false,
            browserTools = false,
        ).toolNames()
        val baseTools = base.toSet()
        val variants = listOf(
            ToolVariant(terminalTools = false, browserTools = false, addedTools = emptySet()),
            ToolVariant(terminalTools = false, browserTools = true, addedTools = BROWSER_TOOLS),
            ToolVariant(terminalTools = true, browserTools = false, addedTools = TERMINAL_TOOLS),
            ToolVariant(
                terminalTools = true,
                browserTools = true,
                addedTools = BROWSER_TOOLS + TERMINAL_TOOLS,
            ),
        )

        assertEquals(base.size, baseTools.size)
        assertTrue(
            base.containsAll(
                setOf("observe_screen", "skills_list", "skills_read", "skills_read_resource"),
            ),
        )
        assertFalse("browser_use" in base)
        assertFalse("web_search" in base)
        assertFalse("fetch_url" in base)
        assertFalse("terminal" in base)

        variants.forEach { variant ->
            val names = AgentToolCatalog.build(
                terminalTools = variant.terminalTools,
                browserTools = variant.browserTools,
            ).toolNames()
            val label = "terminal=${variant.terminalTools}, browser=${variant.browserTools}"

            assertEquals("$label must not contain duplicate tools", names.size, names.toSet().size)
            assertEquals("$label must be an exact union", baseTools + variant.addedTools, names.toSet())
        }
    }

    @Test
    fun browserToolAllowsArbitraryUrlsAndFormSubmission() {
        val function = AgentToolCatalog.build(
            terminalTools = false,
            browserTools = true,
        ).function("browser_use")
        val properties = function
            .getJSONObject("parameters")
            .getJSONObject("properties")

        assertEquals("string", properties.getJSONObject("url").getString("type"))
        assertEquals("boolean", properties.getJSONObject("submit").getString("type"))
        assertFalse(properties.getJSONObject("url").getString("description").contains("HTTPS"))
        assertFalse(function.getString("description").contains("拦截"))
    }

    @Test
    fun elementToolsRequireObservationIdFromTheSameObservation() {
        val tools = AgentToolCatalog.build(terminalTools = false, browserTools = false)

        listOf("tap_element", "long_press_element", "scroll_element").forEach { name ->
            val function = tools.function(name)
            val parameters = function.getJSONObject("parameters")
            val properties = parameters.getJSONObject("properties")

            assertEquals("string", properties.getJSONObject("observation_id").getString("type"))
            assertTrue("observation_id must be required for $name", "observation_id" in parameters.requiredNames())
            assertTrue(function.getString("description").contains("same latest observe_screen"))
            assertTrue(function.getString("description").contains("observe_screen"))
            assertTrue(function.getString("description").contains("observe again first"))
        }
    }

    @Test
    fun screenObservationDefaultsToTreeAndDescribesVisualEscalation() {
        val function = AgentToolCatalog.build(
            terminalTools = false,
            browserTools = false,
        ).function("observe_screen")
        val properties = function.getJSONObject("parameters").getJSONObject("properties")

        assertFalse(properties.getJSONObject("include_screenshot").getBoolean("default"))
        assertTrue(properties.getJSONObject("include_ui_tree").getBoolean("default"))
        assertEquals(60, properties.getJSONObject("max_nodes").getInt("default"))
        assertEquals(1, properties.getJSONObject("max_nodes").getInt("minimum"))
        assertEquals(120, properties.getJSONObject("max_nodes").getInt("maximum"))
        assertTrue(function.getString("description").contains("By default returns only"))
        assertTrue(function.getString("description").contains("include_screenshot=true"))
        assertTrue(function.getString("description").contains("keep include_ui_tree=true"))
        assertTrue(function.getString("description").contains("never mixing a new screenshot with old nodes"))
    }

    @Test
    fun scrollDirectionsUseContentBrowsingSemantics() {
        val tools = AgentToolCatalog.build(terminalTools = false, browserTools = false)
        val expectedDirections = listOf("up", "down", "left", "right")

        listOf("scroll", "scroll_element").forEach { name ->
            val function = tools.function(name)
            val directions = function
                .getJSONObject("parameters")
                .getJSONObject("properties")
                .getJSONObject("direction")
                .getJSONArray("enum")
                .stringValues()

            assertEquals(expectedDirections, directions)
            assertTrue(function.getString("description").contains("down reveals content below"))
            assertTrue(function.getString("description").contains("up reveals content above"))
        }
    }

    @Test
    fun typeTextReplacesLegacyTextToolsAndDescribesObservationPairing() {
        val tools = AgentToolCatalog.build(terminalTools = false, browserTools = false)
        val names = (0 until tools.length()).map { tools.getJSONObject(it).getJSONObject("function").getString("name") }
        listOf("input_text", "replace_text", "clear_text", "paste_text").forEach { legacy ->
            assertFalse("$legacy 不再向模型暴露", legacy in names)
        }

        val function = tools.function("type_text")
        val parameters = function.getJSONObject("parameters")
        val properties = parameters.getJSONObject("properties")
        assertEquals(listOf("text"), parameters.requiredNames().toList())
        assertEquals(listOf("replace", "append"), properties.getJSONObject("mode").getJSONArray("enum").stringValues())
        assertEquals("boolean", properties.getJSONObject("submit").getString("type"))
        assertTrue(properties.getJSONObject("index").getString("description").contains("observation_id"))
    }

    @Test
    fun textToolsDeclareTheSameLimitsAsRuntime() {
        val tools = AgentToolCatalog.build(terminalTools = false, browserTools = false)

        assertEquals(4_000, tools.maxTextLength("type_text"))
        assertEquals(20_000, tools.maxTextLength("set_clipboard"))
    }

    @Test
    fun terminalSeparatesAndroidAndLinuxEnvironments() {
        val terminal = AgentToolCatalog.build(
            terminalTools = true,
            browserTools = false,
        ).function("terminal")
        val environment = terminal
            .getJSONObject("parameters")
            .getJSONObject("properties")
            .getJSONObject("environment")

        assertEquals(listOf("android", "linux"), environment.getJSONArray("enum").stringValues())
        assertTrue(environment.getString("description").contains("android"))
        assertTrue(environment.getString("description").contains("linux"))
    }

    @Test
    fun memoryToolsAreExposedOnlyWhenEnabledAndDeclareBoundedOperations() {
        val disabled = AgentToolCatalog.build(
            terminalTools = false,
            browserTools = false,
            memoryTools = false,
        ).toolNames()
        assertFalse("memory_get" in disabled)
        assertFalse("memory_write" in disabled)

        val enabled = AgentToolCatalog.build(
            terminalTools = false,
            browserTools = false,
            memoryTools = true,
        )
        assertTrue("memory_get" in enabled.toolNames())
        val write = enabled.function("memory_write")
        val properties = write.getJSONObject("parameters").getJSONObject("properties")
        assertEquals(3_500, properties.getJSONObject("content").getInt("maxLength"))
        assertEquals(
            listOf("replace_range", "append", "clear"),
            properties.getJSONObject("mode").getJSONArray("enum").stringValues(),
        )
    }

    @Test
    fun everyToolIsDeclaredOnce() {
        val names = build().names()
        assertEquals("目录里不能有重复工具名", names.size, build().length())
        assertTrue("目录明显偏小，构建参数漏了能力", names.size >= 60)
    }

    @Test
    fun everyToolCarriesADescriptionAndAnObjectSchema() {
        val tools = build()
        for (index in 0 until tools.length()) {
            val function = tools.getJSONObject(index).getJSONObject("function")
            val name = function.getString("name")
            assertTrue("$name 缺少说明", function.optString("description").isNotBlank())
            assertEquals("$name 的参数必须是 object", "object", function.getJSONObject("parameters").getString("type"))
        }
    }

    @Test
    fun catalogHasNoOnDemandLoadingEntry() {
        // 撤掉分组后目录必须自带全部能力：load_tools 一旦回来，就说明有人把按需加载又接上了。
        assertFalse("load_tools" in build().names())
    }

    @Test
    fun disabledToolsAreFilteredByName() {
        val all = build().names()
        val filtered = build(disabled = setOf("terminal", "web_search")).names()
        assertTrue("terminal" in all && "web_search" in all)
        assertFalse("terminal" in filtered)
        assertFalse("web_search" in filtered)
        assertTrue("只该少这两条", filtered.size == all.size - 2)
    }

    private fun build(disabled: Set<String> = emptySet()): JSONArray = AgentToolCatalog.build(
        terminalTools = true,
        browserTools = true,
        deviceDirectTools = true,
        deviceSensitiveReadTools = true,
        deviceSensitiveActionTools = true,
        skillGitHubDiscovery = true,
        skillGitHubInstall = true,
        memoryTools = true,
        knowledgeTools = true,
        cloudDriveTools = true,
        evolutionTools = true,
        capabilities = AgentToolCapabilities(adbAvailable = true, cloudDrives = setOf("115")),
        disabledTools = disabled,
    )

    private fun JSONArray.names(): Set<String> = (0 until length())
        .mapTo(linkedSetOf()) { getJSONObject(it).getJSONObject("function").getString("name") }

    private fun JSONArray.toolNames(): List<String> =
        (0 until length()).map { index ->
            getJSONObject(index).getJSONObject("function").getString("name")
        }

    private fun JSONArray.function(name: String): JSONObject =
        (0 until length())
            .asSequence()
            .map { index -> getJSONObject(index).getJSONObject("function") }
            .first { function -> function.getString("name") == name }

    private fun JSONObject.requiredNames(): Set<String> =
        optJSONArray("required")?.stringValues()?.toSet().orEmpty()

    private fun JSONArray.stringValues(): List<String> =
        (0 until length()).map(::getString)

    private fun JSONArray.maxTextLength(name: String): Int =
        function(name)
            .getJSONObject("parameters")
            .getJSONObject("properties")
            .getJSONObject("text")
            .getInt("maxLength")

    private data class ToolVariant(
        val terminalTools: Boolean,
        val browserTools: Boolean,
        val addedTools: Set<String>,
    )

    private companion object {
        val BROWSER_TOOLS = setOf(
            "browser_use",
            "web_search",
            "fetch_url",
            "browser_devtools",
            "request_user_assistance",
        )
        val TERMINAL_TOOLS = setOf(
            "read_image",
            "read_media_frames",
            "read_document",
            "write_document",
            "edit_document",
            "terminal",
            "terminal_job",
            "terminal_daemon",
            "termux_run",
            "linux_environment",
            "frida",
            "frida_instrument",
            "read_file",
            "edit_file",
            "stat_file",
            "glob_files",
            "grep_files",
            "write_file",
            "list_directory",
        )
    }
}
