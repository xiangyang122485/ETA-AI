package io.github.mangi.eta.agent.model

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import io.github.mangi.eta.agent.model.catalog.AgentTerminalToolCatalog

/**
 * 工具说明是模型唯一的先验：分页机制只在返回里出现过一次，模型就会把它当成异常去查。
 */
class AgentTerminalToolCatalogTest {
    private fun terminal(): JSONObject {
        val tools = JSONArray()
        AgentTerminalToolCatalog.appendTo(tools)
        return (0 until tools.length())
            .map(tools::getJSONObject)
            .single { it.getJSONObject("function").getString("name") == "terminal" }
            .getJSONObject("function")
    }

    @Test
    fun readOutputOffsetWarnsThatAPageCanStartMidLine() {
        val offset = terminal()
            .getJSONObject("parameters")
            .getJSONObject("properties")
            .getJSONObject("offset")
            .getString("description")

        assertTrue(offset, offset.contains("mid-line"))
        assertTrue(offset, offset.contains("do not re-run the command"))
    }

    @Test
    fun terminalDescriptionStillPointsAtPagingRatherThanReRunning() {
        val description = terminal().getString("description")

        assertTrue(description, description.contains("action=read_output"))
        assertTrue(description, description.contains("do not re-run the same command"))
        assertTrue(description, description.contains("action=profiles"))
        val actions = terminal().getJSONObject("parameters").getJSONObject("properties")
            .getJSONObject("action").getJSONArray("enum")
        assertTrue((0 until actions.length()).map(actions::getString).contains("profiles"))
    }

    @Test
    fun profileSelectionIsPublishedForTerminalAndBackgroundTools() {
        val tools = JSONArray()
        AgentTerminalToolCatalog.appendTo(tools)
        val functions = (0 until tools.length()).map { tools.getJSONObject(it).getJSONObject("function") }
        val parameters = functions.associate { function ->
            function.getString("name") to function.getJSONObject("parameters").getJSONObject("properties")
        }

        assertTrue(functions.single { it.getString("name") == "terminal_job" }
            .getString("description").contains("terminal action=profiles"))
        assertTrue(functions.single { it.getString("name") == "terminal_daemon" }
            .getString("description").contains("terminal action=profiles"))
        assertTrue(
            parameters.getValue("terminal").getJSONObject("terminal_profile_id")
                .getString("description").contains("Optional for Android action=open"),
        )
        assertTrue(
            parameters.getValue("terminal_job").getJSONObject("terminal_profile_id")
                .getString("description").contains("Optional for Android action=start"),
        )
        assertTrue(
            parameters.getValue("terminal_daemon").getJSONObject("terminal_profile_id")
                .getString("description").contains("Optional for Android action=start"),
        )
    }
}
