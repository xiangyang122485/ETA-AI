package io.github.mangi.eta.agent.model

import io.github.mangi.eta.agent.memory.AgentMemoryContext
import io.github.mangi.eta.agent.skill.SkillContext
import io.github.mangi.eta.agent.tool.AgentToolCapabilities
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.model.catalog.AgentToolCatalog
import io.github.mangi.eta.agent.tool.AgentConsolidatedTools

/**
 * 提示词预设的功能契约：解析、风格指令注入接缝、工具白名单过滤，
 * 以及白名单工具名必须真实存在于模型可见目录（拼错一个名字只会静默掉一条能力）。
 * 显示名与描述住在界面语言资源里、由 UI 层按 id 取，不在本类断言范围。
 */
class AgentPromptPresetTest {

    @Test
    fun resolveMapsKnownIdsAndFallsBackToDefault() {
        assertSame(AgentPromptPreset.DEFAULT, AgentPromptPreset.resolve(null))
        assertSame(AgentPromptPreset.DEFAULT, AgentPromptPreset.resolve(""))
        assertSame(AgentPromptPreset.DEFAULT, AgentPromptPreset.resolve("   "))
        assertSame(AgentPromptPreset.DEFAULT, AgentPromptPreset.resolve("no-such-preset"))
        // id 区分大小写：大写不匹配时回落默认，不抛错。
        assertSame(AgentPromptPreset.DEFAULT, AgentPromptPreset.resolve("CONCISE"))
        assertSame(AgentPromptPreset.CONCISE, AgentPromptPreset.resolve("concise"))
        assertSame(AgentPromptPreset.CODING, AgentPromptPreset.resolve("  coding  "))
        AgentPromptPreset.ALL.forEach { preset ->
            assertSame(preset, AgentPromptPreset.resolve(preset.id))
        }
    }

    @Test
    fun allPresetsHaveUniqueIdsAndTheExpectedEight() {
        val ids = AgentPromptPreset.ALL.map { it.id }
        assertEquals("预设 id 不许重复", ids.size, ids.toSet().size)
        assertEquals(
            setOf("default", "concise", "rigorous", "technical", "life", "research", "coding", "roast"),
            ids.toSet(),
        )
        assertEquals(8, AgentPromptPreset.ALL.size)
    }

    @Test
    fun roastPresetIsSharpOnTheProblemButNeverPersonal() {
        val roast = AgentPromptPreset.resolve("roast")
        assertSame(AgentPromptPreset.ROAST, roast)
        val text = roast.appendInstructions
        listOf("不评价外貌", "不嘲讽痛苦与失败", "不做人身攻击", "可执行的建议").forEach { clause ->
            assertTrue("吐槽预设缺少约束：$clause", text.contains(clause))
        }
        assertEquals("吐槽只改风格，不限制工具", null, roast.allowedTools)
    }

    @Test
    fun onlyDefaultLeavesStyleInstructionsEmpty() {
        assertTrue(AgentPromptPreset.DEFAULT.appendInstructions.isBlank())
        AgentPromptPreset.ALL.filter { it != AgentPromptPreset.DEFAULT }.forEach { preset ->
            assertTrue("${preset.id} 必须带风格指令", preset.appendInstructions.isNotBlank())
        }
    }

    @Test
    fun nullWhitelistPassesTheCatalogThroughUnchanged() {
        val catalog = JSONArray().put(toolEntry("terminal")).put(toolEntry("set_volume"))
        // 不受限预设直接返回原数组，不复制、不过滤。
        assertSame(catalog, AgentPromptPreset.DEFAULT.filterTools(catalog))
        assertSame(catalog, AgentPromptPreset.CONCISE.filterTools(catalog))
    }

    @Test
    fun whitelistKeepsOnlyNamedToolsAndCopiesThem() {
        val catalog = JSONArray()
            .put(toolEntry("terminal"))
            .put(toolEntry("set_volume"))
            .put(toolEntry("browser_use"))
        val preset = AgentPromptPreset(
            id = "test",
            appendInstructions = "",
            allowedTools = setOf("terminal", "browser_use"),
        )
        val filtered = preset.filterTools(catalog)
        assertEquals(listOf("terminal", "browser_use"), filtered.toolNames())
        // 过滤结果是深拷贝：改输出不许动到原目录（下一轮或别的 run 共用同一份 Schema）。
        filtered.getJSONObject(0).getJSONObject("function").put("name", "mutated")
        assertEquals("terminal", catalog.getJSONObject(0).getJSONObject("function").getString("name"))
    }

    @Test
    fun wildcardKeepsEveryToolAndEmptyWhitelistKeepsNone() {
        val catalog = JSONArray().put(toolEntry("terminal")).put(toolEntry("set_volume"))
        val wildcard = AgentPromptPreset(id = "w", appendInstructions = "", allowedTools = setOf("*"))
        assertEquals(listOf("terminal", "set_volume"), wildcard.filterTools(catalog).toolNames())
        val none = AgentPromptPreset(id = "n", appendInstructions = "", allowedTools = emptySet())
        assertEquals(0, none.filterTools(catalog).length())
    }

    @Test
    fun whitelistDropsEntriesWithoutAUsableName() {
        val catalog = JSONArray()
            .put(toolEntry("terminal"))
            .put(JSONObject().put("type", "function"))
            .put(JSONObject().put("function", JSONObject()))
            .put("not-an-object")
        val preset = AgentPromptPreset(id = "t", appendInstructions = "", allowedTools = setOf("terminal"))
        assertEquals(listOf("terminal"), preset.filterTools(catalog).toolNames())
    }

    @Test
    fun restrictivePresetsExcludeTheToolsOutsideTheirScenario() {
        val life = requireNotNull(AgentPromptPreset.LIFE.allowedTools)
        listOf("terminal", "write_file", "edit_file", "browser_use", "web_search").forEach {
            assertFalse("生活预设不该开 $it", it in life)
        }
        assertTrue("set_alarm" in life)
        assertTrue("create_calendar_event" in life)

        val coding = requireNotNull(AgentPromptPreset.CODING.allowedTools)
        listOf(
            "set_volume", "set_brightness", "create_calendar_event",
            "recent_notifications", "tap_element", "observe_screen",
        ).forEach {
            assertFalse("编码预设不该开 $it", it in coding)
        }
        assertTrue("terminal" in coding)
        assertTrue("edit_file" in coding)
        assertTrue("write_file" in coding)

        val research = requireNotNull(AgentPromptPreset.RESEARCH.allowedTools)
        listOf("terminal", "write_file", "set_volume", "tap_element").forEach {
            assertFalse("研究预设不该开 $it", it in research)
        }
        assertTrue("web_search" in research)
        assertTrue("browser_use" in research)
        assertTrue("fetch_url" in research)
    }

    /**
     * 风格指令只能以「末尾新增一条 system message」的方式接在既有前缀之后：
     * 既有前缀逐条不变，否则整段请求缓存会随预设切换失效；空白指令一条都不许多。
     */
    @Test
    fun presetInstructionsAppendAsOneMessageWithoutTouchingThePrefix() {
        val config = AgentModelClient.ModelConfig(
            baseUrl = "https://example.invalid/v1",
            apiKey = "test-key",
            model = "test-model",
            systemPrompt = "自定义系统约束",
            terminalTools = true,
            browserTools = false,
        )
        fun build(append: String) = AgentPromptBuilder.buildSystemMessages(
            config = config,
            skillContext = SkillContext.EMPTY,
            memoryContext = AgentMemoryContext.DISABLED,
            privilegedAvailable = false,
            presetAppendInstructions = append,
        )

        val baseline = build("")
        val withPreset = build(AgentPromptPreset.CONCISE.appendInstructions)
        assertEquals("预设段只该多出一条 system message", baseline.length() + 1, withPreset.length())
        assertEquals(
            "既有前缀必须逐条不变",
            baseline.systemContents(),
            withPreset.systemContents().dropLast(1),
        )
        assertEquals(AgentPromptPreset.CONCISE.appendInstructions, withPreset.systemContents().last())
        assertEquals("纯空白指令不注入", baseline.systemContents(), build("   ").systemContents())
    }

    /**
     * 白名单里的每个工具名都必须真实存在于模型可见目录：拼错一个名字不会报错，
     * 只会让那条能力被静默过滤掉。先断言全开目录含各组已知样本，
     * 避免目录被意外裁空时这条守卫假绿。
     */
    @Test
    fun everyWhitelistedToolNameExistsInTheFullCatalog() {
        val catalog = AgentToolCatalog.build(
            terminalTools = true,
            browserTools = true,
            deviceDirectTools = true,
            deviceSensitiveReadTools = true,
            deviceSensitiveActionTools = true,
            memoryTools = true,
            capabilities = AgentToolCapabilities(adbAvailable = true, lsposedAvailable = true),
        )
        val names = catalog.toolNames().toSet()
        fun available(tool: String): Boolean =
            tool in names || AgentConsolidatedTools.parentOf(tool)?.name?.let { it in names } == true
        listOf(
            "terminal", "edit_file", "write_file", "read_image",
            "browser_use", "fetch_url", "web_search",
            "memory_get", "memory_write",
            "set_volume", "device_status", "set_alarm",
            "search_files", "search_downloads", "list_alarms", "recent_notifications",
            "create_calendar_event", "create_note", "set_do_not_disturb",
            "get_current_context", "skills_list",
        ).forEach { sample ->
            assertTrue("全开目录缺少已知样本 $sample，守卫可能假绿", available(sample))
        }
        AgentPromptPreset.ALL.forEach { preset ->
            val allow = preset.allowedTools ?: return@forEach
            val missing = allow.filterNot(::available)
            assertTrue("${preset.id} 白名单里的工具名在目录中不存在：$missing", missing.isEmpty())
            // 预设过滤全开目录后，恰好交付它承诺的那一组工具；归并工具按保留下来的子动作展开核对。
            val filtered = preset.filterTools(catalog)
            val delivered = linkedSetOf<String>()
            for (index in 0 until filtered.length()) {
                val function = filtered.getJSONObject(index).getJSONObject("function")
                val name = function.getString("name")
                val spec = AgentConsolidatedTools.find(name)
                if (spec == null) {
                    delivered += name
                } else {
                    AgentConsolidatedTools.activeSelectors(function).forEach { selector ->
                        spec.member(selector)?.let { delivered += it.legacyName }
                    }
                }
            }
            assertEquals(allow, delivered)
        }
    }

    private fun toolEntry(name: String): JSONObject =
        JSONObject().put("function", JSONObject().put("name", name))

    private fun JSONArray.toolNames(): List<String> =
        (0 until length()).map { getJSONObject(it).getJSONObject("function").getString("name") }

    private fun JSONArray.systemContents(): List<String> =
        (0 until length())
            .map(::getJSONObject)
            .filter { it.getString("role") == "system" }
            .map { it.getString("content") }
}
