package io.github.mangi.eta.agent.model

import io.github.mangi.eta.agent.subagent.SubagentProfile
import io.github.mangi.eta.agent.tool.AgentToolRequirements
import io.github.mangi.eta.agent.tool.RootRequirement
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import io.github.mangi.eta.agent.model.catalog.AgentToolCatalog

class AgentAskUserToolCatalogTest {

    @Test
    fun theQuestionToolIsPublishedInEveryCatalogShape() {
        listOf(
            AgentToolCatalog.build(terminalTools = false, browserTools = false),
            AgentToolCatalog.build(terminalTools = true, browserTools = true),
        ).forEach { tools ->
            assertTrue("ask_user 必须始终可见：${tools.toolNames()}", "ask_user" in tools.toolNames())
        }
        assertEquals(RootRequirement.NONE, AgentToolRequirements.rootRequirement("ask_user"))
    }

    @Test
    fun theSchemaAcceptsUpToThreeQuestionsWithTwoToFourOptionsEach() {
        val function = AgentToolCatalog.build(terminalTools = false, browserTools = false)
            .function(AgentAskUserToolCatalog.NAME)
        val parameters = function.getJSONObject("parameters")
        val properties = parameters.getJSONObject("properties")
        val questions = properties.getJSONObject("questions")
        val questionItem = questions.getJSONObject("items")
        val questionProperties = questionItem.getJSONObject("properties")
        val options = questionProperties.getJSONObject("options")

        assertEquals(setOf("questions"), parameters.requiredNames())
        assertEquals(1, questions.getInt("minItems"))
        assertEquals(3, questions.getInt("maxItems"))
        assertEquals(setOf("question", "options"), questionItem.getJSONArray("required").stringSet())
        assertEquals(500, questionProperties.getJSONObject("question").getInt("maxLength"))
        assertEquals(2, options.getInt("minItems"))
        assertEquals(4, options.getInt("maxItems"))
        assertEquals(
            setOf("label"),
            options.getJSONObject("items").getJSONArray("required").stringSet(),
        )
        assertTrue(questionProperties.has("multi_select"))
        val description = function.getString("description")
        assertTrue("必须说明一次可以带多道题：" + description, description.contains("up to 3 questions"))
        assertTrue("必须说明会阻塞等待：" + description, description.contains("blocks until the user answers"))
        assertTrue("必须说明可以自由输入：" + description, description.contains("free text"))
        assertTrue("必须说明可以跳过某题：" + description, description.contains("skip any question"))
        assertTrue("必须提醒结果里逐题标记：" + description, description.contains("marked skipped"))
        assertTrue("必须劝阻重复提问：" + description, description.contains("repeatedly for the same question"))
    }

    @Test
    fun everyPresetThatCanHitAmbiguityKeepsTheQuestionTool() {
        listOf(AgentPromptPreset.LIFE, AgentPromptPreset.RESEARCH, AgentPromptPreset.CODING).forEach { preset ->
            assertTrue("${preset.id} 的白名单漏了 ask_user", "ask_user" in preset.allowedTools.orEmpty())
        }
    }

    @Test
    fun subagentsCannotBlockTheParentRunOnAQuestion() {
        assertTrue("子代理不该直接向终端用户提问", "ask_user" in SubagentProfile.FORBIDDEN_TOOLS)
        assertFalse(SubagentProfile.EXPLORE.isToolAllowed("ask_user"))
        assertFalse(SubagentProfile.CODER.isToolAllowed("ask_user"))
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

    private fun JSONObject.requiredNames(): Set<String> =
        optJSONArray("required")?.stringSet().orEmpty()

    private fun JSONArray.stringSet(): Set<String> = (0 until length()).mapTo(mutableSetOf(), ::getString)
}
