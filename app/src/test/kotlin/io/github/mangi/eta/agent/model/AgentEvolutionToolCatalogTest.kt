package io.github.mangi.eta.agent.model

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import io.github.mangi.eta.agent.model.catalog.AgentToolCatalog

/**
 * 进化工具的工具面：只有进化开着才发布，参数与实现一致，撤销口径写进说明。
 */
class AgentEvolutionToolCatalogTest {

    @Test
    fun evolutionToolsArePublishedOnlyWhenTheFeatureIsEnabled() {
        val disabled = AgentToolCatalog.build(terminalTools = false, browserTools = false).toolNames()
        AgentEvolutionToolCatalog.names.forEach {
            assertFalse("进化关闭时不许向模型公开 $it", it in disabled)
        }

        val enabled = AgentToolCatalog.build(
            terminalTools = false,
            browserTools = false,
            evolutionTools = true,
        ).toolNames()
        assertEquals("进化工具只该多出这两条，且没有重名", enabled.size, enabled.toSet().size)
        assertEquals(disabled.toSet() + AgentEvolutionToolCatalog.names, enabled.toSet())
    }

    @Test
    fun statusDeclaresSuggestionSetsAndBoundedPaging() {
        val tools = AgentToolCatalog.build(
            terminalTools = false,
            browserTools = false,
            evolutionTools = true,
        )
        val function = tools.function(AgentEvolutionToolCatalog.STATUS_TOOL_NAME)
        val parameters = function.getJSONObject("parameters")
        val properties = parameters.getJSONObject("properties")

        assertEquals(
            listOf("all", "pending", "adopted", "dismissed"),
            properties.getJSONObject("target").getJSONArray("enum").stringValues(),
        )
        assertEquals(1, properties.getJSONObject("limit").getInt("minimum"))
        assertEquals(200, properties.getJSONObject("limit").getInt("maximum"))
        assertEquals(0, properties.getJSONObject("offset").getInt("minimum"))
        assertTrue("默认值要与实现一致", properties.getJSONObject("limit").getString("description").contains("50"))
        assertTrue(
            "分页口径要告诉模型按集合续读",
            function.getString("description").contains("next_offset"),
        )
        assertTrue(
            "必须说明建议不会进入对话",
            function.getString("description").contains("never injected into conversations"),
        )
        assertTrue(
            "必须说明采纳后由新会话确认再写技能",
            function.getString("description").contains("Only after the user adopts one"),
        )
    }

    @Test
    fun deleteRequiresTargetAndIdAndSaysItOnlyDismisses() {
        val tools = AgentToolCatalog.build(
            terminalTools = false,
            browserTools = false,
            evolutionTools = true,
        )
        val function = tools.function(AgentEvolutionToolCatalog.DELETE_TOOL_NAME)
        val parameters = function.getJSONObject("parameters")
        val properties = parameters.getJSONObject("properties")

        assertEquals(
            listOf("suggestion"),
            properties.getJSONObject("target").getJSONArray("enum").stringValues(),
        )
        assertEquals(setOf("target", "id"), parameters.requiredNames())
        assertEquals(200, properties.getJSONObject("id").getInt("maxLength"))
        val description = function.getString("description")
        assertTrue("忽略要先经用户批准：" + description, description.contains("approved"))
        assertTrue("记录只追加不改写：" + description, description.contains("append-only record is retained"))
        assertTrue("工具不许碰技能：" + description, description.contains("does not create, update, or delete any skill"))
        assertTrue("先查 id 再忽略：" + description, description.contains("evolution_status"))
    }

    private fun JSONArray.toolNames(): List<String> =
        (0 until length()).map { index ->
            getJSONObject(index).getJSONObject("function").getString("name")
        }

    private fun JSONArray.function(name: String): JSONObject =
        (0 until length())
            .asSequence()
            .map { index -> getJSONObject(index).getJSONObject("function") }
            .first { function -> function.getString("name") == name }

    private fun JSONArray.stringValues(): List<String> = (0 until length()).map(::getString)

    private fun JSONObject.requiredNames(): Set<String> =
        optJSONArray("required")?.stringValues()?.toSet().orEmpty()
}
