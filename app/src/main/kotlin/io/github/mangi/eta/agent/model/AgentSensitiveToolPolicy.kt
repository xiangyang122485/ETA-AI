package io.github.mangi.eta.agent.model

import io.github.mangi.eta.agent.model.catalog.AgentPhoneToolCatalog
import io.github.mangi.eta.agent.tool.AgentConsolidatedTools

/** 标记原始参数或结果不得进入持久会话的工具。 */
internal object AgentSensitiveToolPolicy {
    fun isSensitive(toolName: String): Boolean {
        AgentConsolidatedTools.find(toolName)?.let { spec ->
            return spec.members.any { isSensitive(it.legacyName) }
        }
        return toolName.startsWith("mcp_") || toolName.startsWith("plugin_") || toolName in sensitiveTools || toolName in io.github.mangi.eta.agent.context.PersonalSearchTools.names || toolName in AgentPhoneToolCatalog.names
    }

    fun isSensitive(toolName: String, argumentsJson: String?): Boolean {
        if (AgentConsolidatedTools.find(toolName) != null) {
            val legacy = AgentConsolidatedTools.resolveName(toolName, argumentsJson ?: "{}")
                ?: return isSensitive(toolName)
            return isSensitive(legacy)
        }
        return isSensitive(toolName)
    }

    /**
     * 落盘口径比审批口径宽一档。
     *
     * 审批问的是"这次调用动到了什么"，落盘管的是"什么不该留在会话库里"。有些只读工具在自动审批里
     * 只是看一眼时间，不该弹确认；但结果里夹着最近位置，那就跟 get_current_location 一样不该持久化。
     */
    fun isPrivateAtRest(toolName: String): Boolean {
        AgentConsolidatedTools.find(toolName)?.let { spec ->
            return spec.members.any { isPrivateAtRest(it.legacyName) }
        }
        return isSensitive(toolName) || toolName in privateAtRestTools
    }

    fun isPrivateAtRest(toolName: String, argumentsJson: String?): Boolean {
        if (AgentConsolidatedTools.find(toolName) != null) {
            val legacy = AgentConsolidatedTools.resolveName(toolName, argumentsJson ?: "{}")
                ?: return isPrivateAtRest(toolName)
            return isPrivateAtRest(legacy)
        }
        return isPrivateAtRest(toolName)
    }

    private val privateAtRestTools = setOf(
        "get_current_context",
        // 教训与自附加规则可能写着用户私下的纠正原话，只在内存里给模型看，不进会话库。
        "evolution_status",
        // 注入结果里是目标应用的类名、字段值与运行状态，不留在会话库。
        "frida",
        "frida_instrument",
        // Retired arbitrary Java reflection/heap-scan tool: stale calls and old sessions stay private.
        "runtime_probe",
    ) + AgentCloudDriveToolCatalog.names
    // 云盘结果里有文件名与带签名的下载地址，等同凭据：只在内存里给模型看。

    private val sensitiveTools = setOf(
        "get_setting",
        "wifi_credentials",
        "scan_wifi",
        "connect_wifi",
        "forget_wifi",
        "send_sms",
        "get_hotspot",
        "recent_notifications",
        "search_notification_history",
        "recent_app_activity",
        "app_usage_summary",
        "get_current_location",
        "get_device_environment",
        "list_alarms",
        "list_active_timers",
        "search_clipboard_history",
        // 当前剪贴板：审批层已经把它当成 CLIPBOARD_READ，落盘口径也要一致。
        "get_clipboard",
        "get_health_summary",
        "read_sms_code",
        "get_logcat",
        "search_media",
        "search_audio",
        "search_recordings",
        "search_files",
        "search_calendar_events",
        "search_contacts",
        "search_call_history",
        "search_messages",
        "search_downloads",
        "search_coloros_notes",
        "search_notes",
        "search_coloros_recordings",
        "search_recording_summaries",
        "search_coloros_memories",
        "search_system_memories",
        "search_saved_places",
        "search_personal_orders",
        "search_qq_chat_images",
        "search_wechat_chat_images",
        "read_image",
        "read_media_frames",
        "set_setting",
        "memory_get",
        "memory_write",
        // 档案层存的就是"跨会话的事实"，正文一律不许进会话库：模型每轮看到的和落盘的是两条轴。
        "memory_recall",
        "memory_remember",
        "memory_forget",
        // 知识库正文是用户的资料，与档案同一口径：结果不落会话库。
        "knowledge_search",
        "knowledge_list",
        "knowledge_ingest",
        "knowledge_delete",
        "character_memory_get",
        "character_memory_write",
    )
}
