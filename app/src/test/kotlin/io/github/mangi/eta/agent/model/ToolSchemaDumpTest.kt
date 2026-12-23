package io.github.mangi.eta.agent.model

import io.github.mangi.eta.agent.approval.AgentApprovalRequestToolCatalog
import io.github.mangi.eta.agent.roleplay.CharacterMemoryTools
import io.github.mangi.eta.agent.subagent.AgentSubagentToolCatalog
import org.json.JSONArray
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
 * 把"模型实际看到的 schema"逐工具打成一行（名字 + parameters.properties 的键），交给 #135 的脚本做参数对账。
 *
 * 为什么不在脚本里正则解析目录：仓库里至少有四种声明形状（`name = "x"` + `JSONObject().put(...)`、
 * `tool("x", ..., properties()...)`、`parameters(...)` 辅助函数、以及 AgentPhoneToolCatalog 的
 * `when (entry.name) { ... -> field("enabled", ...) }`）。正则只能认出前两种，于是把 44 个工具当成了全量——
 * **"我的解析器没看到"被写成"这个参数不存在"是这一族的老错误。**所以参数集由真实代码自己报，脚本只负责扫读法。
 *
 * 这一档刻意**不过** [AgentToolCapabilities.project]：project 会按本机能力撤下工具，
 * 撤下的那些照样在源码里有执行臂，对账要看的是全集。
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class)
class ToolSchemaDumpTest {
    @Test
    fun dumpEveryDeclaredParameter() {
        val tools = JSONArray()
        AgentContextAppToolCatalog.appendTo(tools)
        AgentMainScreenReturnToolCatalog.appendTo(tools)
        AgentGestureToolCatalog.appendTo(tools)
        AgentTextSystemToolCatalog.appendTo(tools)
        AgentDeviceToolCatalog.appendTo(tools, directTools = true, sensitiveReadTools = true, sensitiveActionTools = true)
        AgentWebToolCatalog.appendTo(tools, includeSearch = true)
        AgentBrowserToolCatalog.appendTo(tools)
        AgentSkillToolCatalog.appendTo(tools, githubDiscovery = true, githubInstall = true)
        AgentMemoryToolCatalog.appendTo(tools, writable = true)
        AgentFileVisionToolCatalog.appendTo(tools)
        AgentTerminalToolCatalog.appendTo(tools)
        AgentFileToolCatalog.appendTo(tools)
        AgentSubagentToolCatalog.appendSchemas(tools)
        tools.put(AgentConversationToolCatalog.schema())
        CharacterMemoryTools.appendSchemas(tools)
        tools.put(AgentApprovalRequestToolCatalog.schema())

        val rows = mutableListOf<String>()
        for (i in 0 until tools.length()) {
            val fn = tools.getJSONObject(i).getJSONObject("function")
            val name = fn.getString("name")
            val props = fn.optJSONObject("parameters")?.optJSONObject("properties")
            val keys = if (props == null) emptyList() else props.keys().asSequence().sorted().toList()
            rows.add("SCHEMA\t$name\t${keys.joinToString(",")}")
        }
        rows.sort()
        rows.forEach(::println)
        println("SCHEMA-COUNT\t${rows.size}")

        // 正向对照：读侧已知会读 path/start_line 的工具，dump 里必须也带上这两个键。
        // 没有这一条，"某个参数一个都没扫到"就分不清是代码没读还是 dump 坏了。
        val readFile = rows.firstOrNull { it.startsWith("SCHEMA\tread_file\t") }.orEmpty()
        assertTrue("dump 里没有 read_file 这一行，说明 append 调用点或 schema 形状变了：$readFile", readFile.isNotEmpty())
        assertTrue("read_file 应当声明 path 与 start_line：$readFile", "path" in readFile && "start_line" in readFile)
        assertTrue("只数到 ${rows.size} 个工具，目录解析或 append 调用点漏了", rows.size >= 75)
    }
}
