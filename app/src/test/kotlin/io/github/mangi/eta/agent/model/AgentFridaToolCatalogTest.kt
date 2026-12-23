package io.github.mangi.eta.agent.model

import io.github.mangi.eta.agent.frida.FridaSessions
import io.github.mangi.eta.agent.tool.AgentToolRequirements
import io.github.mangi.eta.agent.tool.RootRequirement
import io.github.mangi.eta.agent.tool.ToolAccessMap
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import io.github.mangi.eta.agent.model.catalog.AgentToolCatalog

/**
 * Frida 两条工具的门面必须和脚下三处事实逐条对齐：脚本方法面、执行侧动作分派、可见性与落盘口径。
 *
 * 这四条各错各的：目录多写一个方法，模型调用收到 UNKNOWN_METHOD；多写一个 action，执行侧回
 * INVALID_ARGUMENT；可见性漏登记，没有 adb 的机器上也会摆出一条注定失败的入口；落盘口径漏登记，
 * 目标应用的类名与字段值就留在会话库里了。每一种都不会编译失败，只在真去用的那一刻显形。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = android.app.Application::class)
class AgentFridaToolCatalogTest {

    @Test
    fun theReadOnlyToolAdvertisesExactlyTheReadOnlyMethodSet() {
        val advertised = function(AgentFridaToolCatalog.READ_ONLY_NAME).methodEnum().toSet()

        assertEquals(FridaSessions.READ_ONLY_METHODS, advertised)
        assertEquals(
            "只读工具的方法表里不该出现任何写方法",
            emptySet<String>(),
            advertised - FridaSessions.READ_ONLY_METHODS,
        )
    }

    @Test
    fun theInstrumentToolAdvertisesEveryMethodTheRunnerKnows() {
        assertEquals(
            FridaSessions.ALL_METHODS,
            function(AgentFridaToolCatalog.INSTRUMENT_NAME).methodEnum().toSet(),
        )
    }

    @Test
    fun bothToolsRequireAnActionAndRejectUnknownFields() {
        AgentFridaToolCatalog.names.forEach { name ->
            val parameters = function(name).getJSONObject("parameters")
            assertEquals("$name 只认 action 必填", listOf("action"), parameters.getJSONArray("required").stringValues())
            assertFalse("$name 必须拒绝未声明的字段", parameters.getBoolean("additionalProperties"))
        }
    }

    @Test
    fun everyAdvertisedActionHasADispatchBranch() {
        val source = sourceFile("agent/tool/AgentLocalTools.kt").readText()
        AgentFridaToolCatalog.names.forEach { name ->
            function(name).actionEnum().forEach { action ->
                assertTrue(
                    "$name 声明了 action=$action，但执行侧一个字都没写它（模型调用只会吃 INVALID_ARGUMENT）",
                    "\"$action\"" in source,
                )
            }
        }
    }

    @Test
    fun bothToolsOnlyShipAlongsideTheTerminalTools() {
        val withoutTerminal = catalogNames(terminalTools = false, adbAvailable = true)
        val withTerminal = catalogNames(terminalTools = true, adbAvailable = true)
        AgentFridaToolCatalog.names.forEach { name ->
            assertFalse("$name 不该在终端工具关闭时出现", name in withoutTerminal)
            assertTrue("$name 必须跟着终端工具一起出现", name in withTerminal)
        }
        // 终端开关打开但没有 adb 通道时同样不该出现：没有一条命令能跑通。
        val withoutAdb = catalogNames(terminalTools = true, adbAvailable = false)
        AgentFridaToolCatalog.names.forEach { name ->
            assertFalse("$name 在没有 adb 的机器上会一条都跑不通", name in withoutAdb)
        }
    }

    /** 整条链路压在 adb 上：没有特权通道时不该摆一条注定失败的入口。 */
    @Test
    fun bothToolsFollowTheAdbChannelInsteadOfBeingAlwaysVisible() {
        AgentFridaToolCatalog.names.forEach { name ->
            assertEquals(RootRequirement.PARTIAL, AgentToolRequirements.rootRequirement(name))
            assertTrue("$name 应归入 adb 这一档", ToolAccessMap.privilegedRequired(name))
            assertTrue(ToolAccessMap.visible(name, privilegedAvailable = true))
            assertFalse(ToolAccessMap.visible(name, privilegedAvailable = false))
        }
    }

    @Test
    fun resultsStayOutOfThePersistedConversation() {
        AgentFridaToolCatalog.names.forEach { name ->
            assertTrue("$name 的结果里有目标应用的类名与字段值", AgentSensitiveToolPolicy.isPrivateAtRest(name))
        }
    }

    private val tools: JSONArray by lazy { JSONArray().also { AgentFridaToolCatalog.appendTo(it) } }

    private fun function(name: String): JSONObject = (0 until tools.length())
        .map { tools.getJSONObject(it).getJSONObject("function") }
        .single { it.getString("name") == name }

    private fun JSONObject.methodEnum(): List<String> = propertyEnum("method")

    private fun JSONObject.actionEnum(): List<String> = propertyEnum("action")

    private fun JSONObject.propertyEnum(key: String): List<String> =
        getJSONObject("parameters").getJSONObject("properties").getJSONObject(key)
            .getJSONArray("enum").stringValues()

    private fun JSONArray.stringValues(): List<String> = (0 until length()).map(::getString)

    private fun catalogNames(terminalTools: Boolean, adbAvailable: Boolean): Set<String> =
        AgentToolCatalog.build(
            terminalTools = terminalTools,
            browserTools = false,
            capabilities = io.github.mangi.eta.agent.tool.AgentToolCapabilities(adbAvailable = adbAvailable),
        ).let { catalog ->
            (0 until catalog.length()).mapTo(mutableSetOf()) {
                catalog.getJSONObject(it).getJSONObject("function").getString("name")
            }
        }

    private fun sourceFile(relativePath: String): File = File(sourceRoot(), relativePath)

    private fun sourceRoot(): File {
        var base: File? = File(System.getProperty("user.dir"))
        while (base != null) {
            val candidate = File(base, "src/main/kotlin/io/github/mangi/eta")
            if (File(candidate, "agent/tool/AgentLocalTools.kt").isFile) return candidate
            val nested = File(base, "app/src/main/kotlin/io/github/mangi/eta")
            if (File(nested, "agent/tool/AgentLocalTools.kt").isFile) return nested
            base = base.parentFile
        }
        error("找不到 src/main/kotlin（工作目录 ${System.getProperty("user.dir")}）")
    }
}
