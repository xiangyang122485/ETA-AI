package io.github.mangi.eta.agent.model.catalog

import io.github.mangi.eta.agent.tool.AgentToolCapabilities
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolCatalogSplitTest {
    @Test
    fun hotAndColdCoverTheFullCatalogWithoutDuplicates() {
        val full = fullCatalog()
        val split = ToolCatalogSplit.split(full, emptySet())
        val fullNames = full.names()
        val hotNames = split.hot.names()
        val coldNames = split.cold.names()

        assertEquals("热 + 冷必须等于完整目录", fullNames.size, hotNames.size + coldNames.size)
        assertEquals("热目录不能有重复", hotNames.size, hotNames.toSet().size)
        assertEquals("冷目录不能有重复", coldNames.size, coldNames.toSet().size)
        assertEquals("热冷不能重叠", emptySet<String>(), hotNames.toSet() intersect coldNames.toSet())
        assertEquals("热 + 冷必须覆盖完整目录", fullNames.toSet(), (hotNames + coldNames).toSet())
        assertTrue("tools_enable 本身必须留在热集合", "tools_enable" !in coldNames)
        assertTrue("read_document 应在冷族", "read_document" in coldNames)
        assertTrue("observe_screen 应在热集合", "observe_screen" in hotNames)
    }

    @Test
    fun enabledColdToolsAreAppendedAfterAnUnchangedHotPrefix() {
        val full = fullCatalog()
        val before = ToolCatalogSplit.split(full, emptySet())
        val after = ToolCatalogSplit.split(full, setOf("documents"))

        assertEquals("启用冷族不能改变热前缀条数之外的东西", before.hot.length() + 3, after.hot.length())
        for (index in 0 until before.hot.length()) {
            assertEquals(
                "热前缀第 $index 条必须逐字节不变",
                before.hot.getJSONObject(index).toString(),
                after.hot.getJSONObject(index).toString(),
            )
        }
        val tail = after.hot.names().drop(before.hot.length())
        assertEquals(listOf("read_document", "write_document", "edit_document"), tail)
        assertTrue("启用后的冷工具不应再出现在冷目录", after.cold.names().none { it in tail })
    }

    @Test
    fun dynamicGuiMacrosBelongToTheGuiFamily() {
        assertEquals("gui_macros", ToolCatalogSplit.familyOf("gui_macro_123"))
        assertEquals(null, ToolCatalogSplit.familyOf("tools_enable"))

        val tools = JSONArray()
            .put(tool("gui_function_save"))
            .put(tool("observe_screen"))
            .put(tool("gui_macro_123"))
        assertFalse(ToolCatalogSplit.split(tools, emptySet()).hot.names().contains("gui_macro_123"))
        assertTrue(ToolCatalogSplit.split(tools, setOf("gui_macros")).hot.names().contains("gui_macro_123"))
    }

    @Test
    fun hintNamesTheColdFamilyUntilItIsEnabled() {
        val activation = ToolCatalogSplit.ToolActivation()
        val hint = ToolCatalogSplit.coldToolHint("read_document", activation)
        assertTrue(hint != null && hint.contains("tools_enable"))
        assertTrue(hint!!.contains("documents"))

        activation.enable(emptyList(), listOf("documents"))
        assertNull(ToolCatalogSplit.coldToolHint("read_document", activation))
        assertNull("热工具不需要启用提示", ToolCatalogSplit.coldToolHint("observe_screen", activation))
    }

    @Test
    fun disablingOneToolOverridesItsFamilyUntilExplicitlyEnabledAgain() {
        val activation = ToolCatalogSplit.ToolActivation()
        activation.enable(emptyList(), listOf("documents"))
        assertTrue(activation.isEnabled("read_document"))

        activation.disable(listOf("read_document"), emptyList())
        assertFalse("按名禁用必须压过按族启用", activation.isEnabled("read_document"))
        assertTrue(activation.isEnabled("write_document"))
        assertTrue(activation.isDisabled("read_document"))

        val split = ToolCatalogSplit.split(coldOnlyCatalog(), activation)
        assertTrue("被禁用的工具必须回到冷目录", split.cold.names().contains("read_document"))
        assertFalse(split.hot.names().contains("read_document"))
        assertTrue(ToolCatalogSplit.coldToolHint("read_document", activation)!!.contains("disabled"))

        activation.enable(listOf("read_document"), emptyList())
        assertTrue("显式再启用必须清除禁用", activation.isEnabled("read_document"))
        assertFalse(activation.isDisabled("read_document"))
    }

    @Test
    fun enableResultHonoursPolicyAndReportsBlockedEntries() {
        val activation = ToolCatalogSplit.ToolActivation()
        val denied = JSONObject(
            ToolCatalogSplit.enableResultJson(activation, """{"names":["send_sms"]}""") { false },
        )
        assertFalse(denied.getBoolean("ok"))
        assertEquals("TOOL_NOT_PERMITTED", denied.getString("code"))
        assertEquals("send_sms", denied.getJSONArray("blocked").getString(0))
        assertFalse("被拒绝的名字不能进入启用集", activation.isEnabled("send_sms"))

        val partial = JSONObject(
            ToolCatalogSplit.enableResultJson(
                activation,
                """{"families":["documents"],"names":["send_sms"]}""",
            ) { it != "send_sms" },
        )
        assertTrue(partial.getBoolean("ok"))
        assertTrue(activation.isEnabled("write_document"))
        assertFalse(activation.isEnabled("send_sms"))
        assertTrue(partial.getJSONArray("blocked").toString().contains("send_sms"))
        assertTrue(partial.getJSONArray("enabled").toString().contains("write_document"))

        // 收窄自己的目录不算放行：disable 不经过许可检查。
        val narrowed = JSONObject(
            ToolCatalogSplit.enableResultJson(
                activation,
                """{"disable":true,"names":["send_sms"]}""",
            ) { false },
        )
        assertTrue(narrowed.getBoolean("ok"))
        assertTrue(activation.isDisabled("send_sms"))
    }

    @Test
    fun enableIsIdempotentAndReportsUnknownNames() {
        val activation = ToolCatalogSplit.ToolActivation()
        val first = JSONObject(
            ToolCatalogSplit.enableResultJson(activation, """{"families":["documents"]}"""),
        )
        assertTrue(first.getBoolean("ok"))
        assertTrue(activation.isEnabled("write_document"))

        val again = JSONObject(
            ToolCatalogSplit.enableResultJson(activation, """{"names":["write_document"]}"""),
        )
        assertTrue("重复启用必须成功", again.getBoolean("ok"))

        val mixed = JSONObject(
            ToolCatalogSplit.enableResultJson(
                activation,
                """{"families":["browser"],"names":["no_such_tool"]}""",
            ),
        )
        assertTrue(mixed.getBoolean("ok"))
        assertTrue(activation.isEnabled("browser_use"))
        assertTrue(mixed.getJSONArray("unknown").toString().contains("no_such_tool"))

        val invalid = JSONObject(ToolCatalogSplit.enableResultJson(activation, "not json"))
        assertEquals("INVALID_ARGUMENTS", invalid.getString("code"))
    }

    private fun fullCatalog(): JSONArray = AgentToolCatalog.build(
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
    )

    private fun coldOnlyCatalog(): JSONArray = JSONArray()
        .put(tool("observe_screen"))
        .put(tool("read_document"))
        .put(tool("write_document"))

    private fun tool(name: String): JSONObject = JSONObject()
        .put("type", "function")
        .put(
            "function",
            JSONObject()
                .put("name", name)
                .put("description", "test")
                .put("parameters", JSONObject().put("type", "object")),
        )

    private fun JSONArray.names(): List<String> = (0 until length()).map { index ->
        getJSONObject(index).getJSONObject("function").getString("name")
    }
}
