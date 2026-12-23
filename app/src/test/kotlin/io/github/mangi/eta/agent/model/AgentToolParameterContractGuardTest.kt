package io.github.mangi.eta.agent.model

import io.github.mangi.eta.agent.approval.AgentApprovalRequestToolCatalog
import io.github.mangi.eta.agent.roleplay.CharacterMemoryTools
import io.github.mangi.eta.agent.subagent.AgentSubagentToolCatalog
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import io.github.mangi.eta.agent.model.catalog.AgentContextAppToolCatalog
import io.github.mangi.eta.agent.model.catalog.AgentGestureToolCatalog
import io.github.mangi.eta.agent.model.catalog.AgentTextSystemToolCatalog
import io.github.mangi.eta.agent.model.catalog.AgentDeviceToolCatalog
import io.github.mangi.eta.agent.model.catalog.AgentWebToolCatalog
import io.github.mangi.eta.agent.model.catalog.AgentBrowserToolCatalog
import io.github.mangi.eta.agent.model.catalog.AgentSkillToolCatalog
import io.github.mangi.eta.agent.model.catalog.AgentMemoryToolCatalog
import io.github.mangi.eta.agent.model.catalog.AgentFileVisionToolCatalog
import io.github.mangi.eta.agent.model.catalog.AgentTerminalToolCatalog
import io.github.mangi.eta.agent.model.catalog.AgentFileToolCatalog
import io.github.mangi.eta.agent.model.catalog.AgentConversationToolCatalog

/**
 * 目录声明的每一个参数，实现侧必须真的提它；目录自己写的默认值必须落在自己声明的区间里。
 *
 * 合树时最容易掉的是这一类：上游在 `properties(...)` 里加了一个键，我们这侧的执行臂没有对应的读法，
 * 调用照样 `ok=true`，模型却以为自己筛选过（#133、#135 同一族）。
 *
 * 判据只有一条硬要求：**全仓任何实现文件都不提这个键**才算失败。
 * 不做按工具划范围，因为这份仓里读法有三种活都会看起来像被吞——整包转发
 * （`IndexedPersonalSearch` 把整个 arguments 交给 `PersonalContextRequest` 解析）、
 * 键名与接收者分行（`AgentScreenObservationContract.resolve`）、公共管道统一读
 * （`DeviceToolContract.userScopeError`、`DeviceListPaging.window`）。
 * 按名字划范围会把它们全报成缺陷，那种守卫只会教人忽略它。
 * 逐工具「这个参数在这个分支里读没读」只能靠行为验证，不在这支里。
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class)
class AgentToolParameterContractGuardTest {
    private val tools by lazy { catalog() }
    private val implementationFiles by lazy {
        kotlinSourceRoot().walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .filter { file -> PUBLISHING.none { token -> file.name.contains(token) } }
            .map { it.readText() }
            .toList()
    }

    @Test
    fun everyDeclaredParameterIsMentionedBySomeImplementation() {
        val source = implementationFiles
        assertTrue("实现源码一个文件都没找到，守卫会假绿", source.isNotEmpty())
        val orphan = mutableListOf<String>()
        for ((tool, parameters) in declaredParameters()) {
            for (key in parameters) {
                val literal = "\"${key.first.trimEnd('[', ']')
                    .substringAfterLast('.')}\""
                if (source.none { literal in it }) orphan.add("$tool.${key.first}")
            }
        }
        assertEquals("目录声明但实现里没人提的参数：" + orphan.joinToString(", ").ifEmpty { "无" }, emptyList<String>(), orphan)
    }

    /**
     * 目录里 `integer` 的 description 写了「默认 N」，N 必须落在自己声明的 minimum/maximum 之间；
     * schema 里另有 `default` 字段时，两处数值也必须一致。
     *
     * 这一条不用碰实现：说明里承诺的默认值和 schema 自己矛盾，模型照说明省略参数时拿到的就是另一个数。
     */
    @Test
    fun declaredDefaultsAreInsideTheirOwnBounds() {
        val broken = mutableListOf<String>()
        for ((tool, parameters) in declaredParameters()) {
            for ((key, schema) in parameters) {
                if (schema.optString("type") != "integer") continue
                val minimum = schema.opt("minimum") as? Number
                val maximum = schema.opt("maximum") as? Number
                val declared = (schema.opt("default") as? Number)?.toInt()
                val narrated = DEFAULT_IN_TEXT.find(schema.optString("description"))?.groupValues?.get(1)?.toIntOrNull()
                val value = narrated ?: declared ?: continue
                if (minimum != null && value < minimum.toInt()) broken.add("$tool.$key 说明默认 $value 低于 minimum ${minimum.toInt()}")
                if (maximum != null && value > maximum.toInt()) broken.add("$tool.$key 说明默认 $value 高于 maximum ${maximum.toInt()}")
                if (narrated != null && declared != null && narrated != declared)
                    broken.add("$tool.$key 文字默认 $narrated 与 schema default $declared 不一致")
            }
        }
        assertEquals("默认值与自身区间冲突：" + broken.joinToString("；").ifEmpty { "无" }, emptyList<String>(), broken)
    }

    private fun declaredParameters(): List<Pair<String, List<Pair<String, JSONObject>>>> =
        (0 until tools.length())
            .map { tools.getJSONObject(it).getJSONObject("function") }
            .filter { it.optJSONObject("parameters")?.optJSONObject("properties") != null }
            .map { function ->
                val properties = function.getJSONObject("parameters").getJSONObject("properties")
                function.getString("name") to properties.keys().asSequence().toList()
                    .flatMap { key -> nestedParameters(properties.getJSONObject(key), key) }
            }

    /**
     * 递归收下条目层的键：`blocks[].type`、`sheets[].freeze_header`、`page.margin_mm` 这一族。
     *
     * 只扫顶层的话，条目里多写一个键、实现侧根本不读，调用照样 `ok=true`——顶层对账（#135）堵住的是
     * 顶层那一半，这一半得跟着 schema 一起钉，否则数组类参数永远是盲区。
     */
    private fun nestedParameters(schema: JSONObject?, path: String): List<Pair<String, JSONObject>> {
        if (schema == null) return listOf(path to JSONObject())
        val self = listOf(path to schema)
        val children = when (schema.optString("type")) {
            "object" -> childProperties(schema.optJSONObject("properties"), "$path.")
            "array" -> {
                val items = schema.optJSONObject("items")
                when {
                    items == null -> emptyList()
                    items.optString("type") == "object" -> childProperties(items.optJSONObject("properties"), "$path[].")
                    else -> nestedParameters(items, "$path[]")
                }
            }
            else -> emptyList()
        }
        return self + children
    }

    private fun childProperties(properties: JSONObject?, prefix: String): List<Pair<String, JSONObject>> {
        if (properties == null) return emptyList()
        return properties.keys().asSequence().toList().flatMap { key ->
            nestedParameters(properties.getJSONObject(key), "$prefix$key")
        }
    }

    private fun catalog(): JSONArray {
        val tools = JSONArray()
        AgentContextAppToolCatalog.appendTo(tools)
        AgentMainScreenReturnToolCatalog.appendTo(tools)
        AgentGestureToolCatalog.appendTo(tools)
        AgentTextSystemToolCatalog.appendTo(tools)
        AgentGuiModeToolCatalog.appendTo(tools)
        AgentDeviceToolCatalog.appendTo(tools, directTools = true, sensitiveReadTools = true, sensitiveActionTools = true)
        AgentWebToolCatalog.appendTo(tools, includeSearch = true)
        AgentBrowserToolCatalog.appendTo(tools)
        AgentSkillToolCatalog.appendTo(tools, githubDiscovery = true, githubInstall = true)
        AgentMemoryToolCatalog.appendTo(tools, writable = true)
        AgentKnowledgeToolCatalog.appendTo(tools, writable = true)
        AgentFileVisionToolCatalog.appendTo(tools)
        AgentTerminalToolCatalog.appendTo(tools)
        AgentLinuxEnvironmentToolCatalog.appendTo(tools)
        AgentFridaToolCatalog.appendTo(tools)
        AgentFileToolCatalog.appendTo(tools)
        AgentSubagentToolCatalog.appendSchemas(tools)
        tools.put(AgentConversationToolCatalog.schema())
        CharacterMemoryTools.appendSchemas(tools)
        tools.put(AgentApprovalRequestToolCatalog.schema())
        // 正向对照：目录解析不出东西时上面两条都会空转通过。
        assertTrue(
            "目录里找不到 read_file，append 调用点或 schema 形状变了",
            (0 until tools.length()).any {
                tools.getJSONObject(it).getJSONObject("function").optString("name") == "read_file"
            },
        )
        return tools
    }

    private fun kotlinSourceRoot(): File {
        var base: File? = File(System.getProperty("user.dir"))
        while (base != null) {
            val candidate = File(base, "src/main/kotlin")
            if (File(candidate, "io/github/mangi/eta/agent/tool/AgentLocalTools.kt").isFile) return candidate
            val nested = File(base, "app/src/main/kotlin")
            if (File(nested, "io/github/mangi/eta/agent/tool/AgentLocalTools.kt").isFile) return nested
            base = base.parentFile
        }
        error("找不到 app/src/main/kotlin（工作目录 ${System.getProperty("user.dir")}）")
    }

    private companion object {
        val DEFAULT_IN_TEXT = Regex("默认\\s*(\\d+)")

        /** 只把「念给模型/用户听」和「记账」的文件排除；实现用的读法即使住在 model 包里也留在范围内。 */
        val PUBLISHING = listOf(
            "ToolCatalog", "ToolSchema", "ToolRequirements", "ToolAccessMap", "ToolCapabilities",
            "TraceFormatter", "OverlayText", "ResultFormatter", "SubagentProfile", "AgentToolsCatalogUi",
        )
    }
}
