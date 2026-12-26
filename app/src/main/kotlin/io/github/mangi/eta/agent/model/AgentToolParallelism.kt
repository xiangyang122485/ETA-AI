package io.github.mangi.eta.agent.model

/**
 * 同一 assistant turn 里可以并发执行的安全只读工具判定。
 * 只放行明确不修改设备、文件、记忆、知识库或屏幕状态的信息读取工具；
 * GUI、终端、文件写入、插件、MCP、生成器、任务计划与连接器推荐仍按原顺序串行执行。
 */
internal object AgentToolParallelism {
    private val EXPLICIT_SAFE_NAMES = setOf(
        "web_search",
        "fetch_url",
        "capability_status",
        "read_tool_sources",
        "memory_get",
        "memory_recall",
        "knowledge_search",
        "knowledge_list",
        "skills_list",
        "skills_read",
        "skills_read_resource",
        "skills_list_curated",
        "skills_inspect_github",
        "evolution_status",
        "cloud_drive_account",
        "cloud_drive_list",
        "cloud_drive_download_url",
        "cloud_drive_offline_list",
        "device_status",
        "inspect_app",
        "network_info",
        "top_memory_apps",
        "top_storage_apps",
        "app_usage_summary",
        "scan_wifi",
        "wifi_credentials",
    )

    fun isReadOnlyParallelSafe(toolName: String): Boolean =
        toolName in EXPLICIT_SAFE_NAMES ||
            toolName.startsWith("search_") ||
            toolName.startsWith("list_") ||
            toolName.startsWith("get_") ||
            toolName.startsWith("read_") ||
            toolName.startsWith("recent_")
}
