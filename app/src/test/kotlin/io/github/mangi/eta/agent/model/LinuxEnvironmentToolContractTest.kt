package io.github.mangi.eta.agent.model

import io.github.mangi.eta.agent.terminal.LinuxEnvironmentTarget
import io.github.mangi.eta.agent.terminal.LinuxPackageInstallLog
import io.github.mangi.eta.agent.terminal.RuntimeCatalog
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 安装工具的 schema、执行分支与系统提示必须是同一份事实。
 *
 * 模型只能照 schema 选 target；执行侧枚举少一个或多一个，都会让某条安装请求落空或落到别的东西上。
 */
class LinuxEnvironmentToolContractTest {
    private fun function(): JSONObject {
        val tools = JSONArray()
        AgentLinuxEnvironmentToolCatalog.appendTo(tools)
        return tools.getJSONObject(0).getJSONObject("function")
    }

    @Test
    fun schemaTargetsMatchTheExecutableEnum() {
        val declared = function()
            .getJSONObject("parameters")
            .getJSONObject("properties")
            .getJSONObject("target")
            .getJSONArray("enum")
            .let { array -> (0 until array.length()).map(array::getString) }

        assertEquals(
            LinuxEnvironmentTarget.entries.filter { it.publiclyInstallable }.map { it.wireName },
            declared,
        )
    }

    @Test
    fun schemaRuntimeFamiliesMatchTheCatalog() {
        val properties = function().getJSONObject("parameters").getJSONObject("properties")
        val declared = properties.getJSONObject("runtime").getJSONArray("enum")
            .let { array -> (0 until array.length()).map(array::getString) }
        val description = properties.getJSONObject("runtime").getString("description")

        assertEquals(RuntimeCatalog.families.map { it.id }, declared)
        RuntimeCatalog.families.forEach { family ->
            assertTrue("$description is missing the entry for ${family.id}", family.displayName in description)
            family.versions.forEach { version ->
                assertTrue("$description is missing ${family.id} ${version.version}", version.version in description)
            }
        }
    }

    @Test
    fun everyDeclaredActionHasADispatchBranch() {
        val actions = function()
            .getJSONObject("parameters")
            .getJSONObject("properties")
            .getJSONObject("action")
            .getJSONArray("enum")
            .let { array -> (0 until array.length()).map(array::getString) }
        val source = source("agent/terminal/LinuxEnvironmentTool.kt")

        assertEquals(listOf("status", "install", "install_runtime", "switch_runtime", "wait"), actions)
        actions.forEach { action ->
            assertTrue("the executor has no branch for $action", "\"$action\" ->" in source)
        }
    }

    @Test
    fun theStatusDescriptionPointsAtTheSameInstallHistoryTheReaderParses() {
        val description = function().getString("description")

        assertTrue("the status description does not mention package_installations", "package_installations" in description)
        assertTrue(description, LinuxPackageInstallLog.GUEST_PATH in description)
    }

    @Test
    fun theSystemPromptSendsMissingComponentsThroughTheToolInsteadOfTheSettingsPage() {
        val prompt = source("agent/model/AgentPromptBuilder.kt")

        assertTrue(prompt, "linux_environment" in prompt)
        assertTrue(prompt, "target=apk_analysis" in prompt)
        assertFalse(
            "still points the user back to the Settings page when a component is missing",
            "未安装时提示用户在设置中安装" in prompt,
        )
        assertFalse(
            "still suggests installing in Settings when the base environment is not ready",
            "ready=false 时若任务依赖 Linux 开发环境，提示用户在设置中安装" in prompt,
        )
    }

    private fun source(relative: String): String {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, "app/src/main/kotlin/io/github/mangi/eta/agent/tool/AgentLocalTools.kt").isFile) {
            dir = dir.parentFile
        }
        val root = requireNotNull(dir) { "cannot locate app/src/main/kotlin" }
        return File(root, "app/src/main/kotlin/io/github/mangi/eta/$relative").readText()
    }
}
