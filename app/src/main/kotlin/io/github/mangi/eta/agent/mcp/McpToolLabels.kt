package io.github.mangi.eta.agent.mcp

import io.github.mangi.eta.data.model.McpToolDefinition
import java.util.concurrent.ConcurrentHashMap

/**
 * 模型侧只看到哈希化后的工具名（mcp_<服务器>_<工具>_<摘要>），对话记录却要给人看。
 * 目录加载时把本轮模型名对应的「服务器 · 工具」留在内存里，摘要与标题按名回查；
 * 进程重启后旧会话仍可退回到工具名本身，不影响渲染。
 */
internal object McpToolLabels {
    private val labels = ConcurrentHashMap<String, String>()

    fun remember(modelName: String, serverName: String, tool: McpToolDefinition) {
        labels[modelName] = listOf(serverName.trim(), tool.title.ifBlank { tool.name }.trim())
            .filter(String::isNotEmpty)
            .joinToString(" · ")
    }

    fun titleOf(modelName: String): String? = labels[modelName] ?: fallbackTitleOf(modelName)

    /**
     * 模型名是 `mcp_<服务器>_<工具>_<摘要>`；登记表随进程消失后，服务器名已不可还原，
     * 但工具段还在，至少别把哈希名整串丢给用户。
     */
    private fun fallbackTitleOf(modelName: String): String? {
        if (!modelName.startsWith("mcp_")) return null
        val parts = modelName.removePrefix("mcp_").split('_')
        val tool = parts.drop(1).dropLast(1).joinToString("_")
        return tool.takeIf(String::isNotBlank)?.let { "MCP · $it" }
    }
}