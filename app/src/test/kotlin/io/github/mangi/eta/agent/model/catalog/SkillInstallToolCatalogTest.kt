package io.github.mangi.eta.agent.model.catalog

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SkillInstallToolCatalogTest {
    @Test
    fun `Skill resource reader is always visible with bounded relative path schema`() {
        val function = AgentToolCatalog.build(false, false).function("skills_read_resource")
        val parameters = function.getJSONObject("parameters")
        val properties = parameters.getJSONObject("properties")

        assertEquals(1_000, properties.getJSONObject("relativePath").getInt("maxLength"))
        assertEquals(512, properties.getJSONObject("maxChars").getInt("minimum"))
        assertEquals(64_000, properties.getJSONObject("maxChars").getInt("maximum"))
        assertTrue("skillId" in parameters.requiredNames())
        assertTrue("relativePath" in parameters.requiredNames())
    }

    @Test
    fun `GitHub tools are only exposed at their authorization level`() {
        val base = AgentToolCatalog.build(false, false).toolNames()
        val discovery = AgentToolCatalog.build(
            terminalTools = false,
            browserTools = false,
            skillGitHubDiscovery = true,
        ).toolNames()
        val install = AgentToolCatalog.build(
            terminalTools = false,
            browserTools = false,
            skillGitHubDiscovery = true,
            skillGitHubInstall = true,
        ).toolNames()

        assertFalse("skills_list_curated" in base)
        assertFalse("skills_inspect_github" in base)
        assertFalse("skills_install_from_github" in base)
        assertTrue("skills_list_curated" in discovery)
        assertTrue("skills_inspect_github" in discovery)
        assertFalse("skills_install_from_github" in discovery)
        assertTrue("skills_install_from_github" in install)
    }

    @Test
    fun `install schema requires explicit string paths and replacement flag is boolean`() {
        val function = AgentToolCatalog.build(
            terminalTools = false,
            browserTools = false,
            skillGitHubDiscovery = true,
            skillGitHubInstall = true,
        ).function("skills_install_from_github")
        val parameters = function.getJSONObject("parameters")
        val properties = parameters.getJSONObject("properties")
        val paths = properties.getJSONObject("paths")

        assertEquals("array", paths.getString("type"))
        assertEquals("string", paths.getJSONObject("items").getString("type"))
        assertEquals(1, paths.getInt("minItems"))
        assertEquals(20, paths.getInt("maxItems"))
        assertEquals("boolean", properties.getJSONObject("replaceExisting").getString("type"))
        assertEquals("string", properties.getJSONObject("expectedReplacementId").getString("type"))
        assertEquals(500, properties.getJSONObject("expectedReplacementId").getInt("maxLength"))
        assertTrue("repository" in parameters.requiredNames())
        assertTrue("paths" in parameters.requiredNames())
        assertTrue(function.getString("description").contains("next turn"))
    }

    @Test
    fun `skill body readers promise paging instead of a full read`() {
        val catalog = AgentToolCatalog.build(false, false)
        val read = catalog.function("skills_read").getString("description")
        val resource = catalog.function("skills_read_resource").getString("description")

        assertFalse("目录再写 full body 就是假承诺：" + read, "full SKILL.md body" in read)
        assertTrue("要说清一次只给一页：" + read, "one page at a time" in read)
        assertTrue("要把续读游标的字段名告诉模型：" + read, "bodyNextOffset" in read)
        assertTrue("要给出正文真实长度的字段名：" + read, "bodyTotalChars" in read)
        assertTrue("one page at a time" in resource)
        assertTrue("nextOffset" in resource)
        assertTrue("totalChars" in resource)

        listOf("skills_read", "skills_read_resource").forEach { name ->
            val offset = catalog.function(name)
                .getJSONObject("parameters")
                .getJSONObject("properties")
                .getJSONObject("offset")
            assertEquals("$name 的 offset 类型", "integer", offset.getString("type"))
            assertEquals("$name 不许收负 offset", 0, offset.getInt("minimum"))
        }
    }

    private fun JSONArray.toolNames(): Set<String> =
        (0 until length()).mapTo(mutableSetOf()) { index ->
            getJSONObject(index).getJSONObject("function").getString("name")
        }

    private fun JSONArray.function(name: String): JSONObject =
        (0 until length())
            .asSequence()
            .map { getJSONObject(it).getJSONObject("function") }
            .first { it.getString("name") == name }

    private fun JSONObject.requiredNames(): Set<String> {
        val values = getJSONArray("required")
        return (0 until values.length()).mapTo(mutableSetOf(), values::getString)
    }
}
