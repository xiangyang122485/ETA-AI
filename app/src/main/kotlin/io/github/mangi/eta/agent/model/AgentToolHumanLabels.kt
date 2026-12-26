package io.github.mangi.eta.agent.model

import io.github.mangi.eta.agent.context.PersonalSearchTools
import io.github.mangi.eta.agent.mcp.McpToolLabels
import io.github.mangi.eta.agent.model.catalog.AgentPhoneToolCatalog

/**
 * 模型工具 → 给人看的动作名。
 *
 * 对话记录的动作标题、越权审批卡都用这一份：用户判断「这一步在干什么」靠的是它，
 * 而不是参数里的 `enabled=true`。手机目录与个人检索目录自带中文标题，其余结构化设备
 * 工具在这里点名；都查不到时返回 null，由调用方退回自己的兜底说法。
 */
internal object AgentToolHumanLabels {

    fun titleOf(toolName: String): String? =
        labels[toolName]
            ?: AgentPhoneToolCatalog.entries.firstOrNull { it.name == toolName }?.title
            ?: PersonalSearchTools.searches.firstOrNull { it.name == toolName }?.title
            ?: McpToolLabels.titleOf(toolName)

    private val labels = mapOf(
        "device_info" to "查看设备信息",
        "device_control" to "控制设备",
        "calendar" to "日历日程",
        "alarm" to "闹钟与计时器",
        "note" to "系统便签",
        "personal_search" to "个人数据检索",
        "personal_activity" to "个人活动与状态",
        "read_credentials" to "凭据与验证码",
        "set_alarm" to "设置闹钟",
        "set_timer" to "设置计时器",
        "device_status" to "查看设备状态",
        "capability_status" to "查看权限与能力状态",
        "task_plan" to "更新任务计划",
        "connector_recommend" to "推荐连接器",
        "network_info" to "查看网络信息",
        "top_memory_apps" to "查看内存占用排行",
        "top_storage_apps" to "查看存储占用排行",
        "media_control" to "控制媒体播放",
        "set_volume" to "调整音量",
        "get_setting" to "读取系统设置",
        "wifi_credentials" to "读取 Wi-Fi 密码",
        "scan_wifi" to "扫描附近的 Wi-Fi",
        "connect_wifi" to "连接 Wi-Fi",
        "forget_wifi" to "删除 Wi-Fi",
        "send_sms" to "发送短信",
        "recent_notifications" to "读取最近通知",
        "search_notification_history" to "搜索通知历史",
        "recent_app_activity" to "查看应用活动",
        "app_usage_summary" to "查看应用使用统计",
        "get_current_location" to "获取当前位置",
        "get_device_environment" to "查看设备环境",
        "list_alarms" to "查看闹钟列表",
        "dismiss_alarm" to "关闭正在响的闹钟",
        "snooze_alarm" to "闹钟贪睡",
        "list_active_timers" to "查看计时器",
        "search_clipboard_history" to "搜索剪贴板历史",
        "get_health_summary" to "查看健康摘要",
        "read_sms_code" to "读取短信验证码",
        "get_logcat" to "读取系统日志",
        "search_media" to "搜索媒体文件",
        "search_audio" to "搜索音频",
        "search_recordings" to "搜索录音",
        "search_files" to "搜索文件",
        "search_calendar_events" to "搜索日程",
        "search_contacts" to "搜索联系人",
        "search_call_history" to "搜索通话记录",
        "search_messages" to "搜索短信",
        "search_downloads" to "搜索下载内容",
        "search_coloros_notes" to "搜索便签",
        "search_coloros_recordings" to "搜索录音机",
        "search_recording_summaries" to "搜索录音摘要",
        "search_coloros_memories" to "搜索小布记忆",
        "search_saved_places" to "搜索收藏地点",
        "search_personal_orders" to "搜索个人订单",
        "search_qq_chat_images" to "搜索 QQ 聊天图片",
        "search_wechat_chat_images" to "搜索微信聊天图片",
        "set_setting" to "修改系统设置",
        "set_device_state" to "修改设备状态",
        "app_state_control" to "管理应用状态",
        // 个人检索里没有进索引目录的几条：不点名就只剩英文工具名。
        "search_notes" to "查询便签",
        "search_system_memories" to "查询系统记忆",
        "read_personal_item" to "读取检索详情",
        "summarize_bills" to "汇总账单",
        "knowledge_search" to "检索知识库",
        "knowledge_list" to "列出知识库资料",
        "knowledge_ingest" to "收录资料进知识库",
        "knowledge_delete" to "删除知识库资料",
        "cloud_drive_account" to "查看云盘账号",
        "cloud_drive_list" to "列出云盘目录",
        "cloud_drive_download_url" to "获取云盘下载地址",
        "cloud_drive_offline_add" to "添加云盘离线任务",
        "cloud_drive_offline_list" to "查看云盘离线任务",
    )
}
