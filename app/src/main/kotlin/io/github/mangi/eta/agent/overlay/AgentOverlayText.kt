package io.github.mangi.eta.agent.overlay

import android.content.res.Resources
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalResources
import io.github.mangi.eta.R

/** 浮窗只保存语义状态，文案在渲染时根据当前系统语言解析。 */
internal sealed interface AgentOverlayStatus {
    data object Reasoning : AgentOverlayStatus
    data object SupplementReceived : AgentOverlayStatus
    data class RunningTool(val name: String) : AgentOverlayStatus
    data class HostedToolRunning(val name: String) : AgentOverlayStatus
    data object ResultReady : AgentOverlayStatus
    data object RunFailed : AgentOverlayStatus
    data object GeneratingAnswer : AgentOverlayStatus
    data object Stopping : AgentOverlayStatus
    data object Paused : AgentOverlayStatus
    data object Continuing : AgentOverlayStatus
    data object Finishing : AgentOverlayStatus
    data object ContinuationUnavailable : AgentOverlayStatus
    data object Stopped : AgentOverlayStatus
}

@Composable
internal fun AgentOverlayStatus.localizedText(): String = localizedText(LocalResources.current)

/** 通知等非 Compose 表面与浮层共用同一套状态文案。 */
internal fun AgentOverlayStatus.localizedText(resources: Resources): String = when (this) {
    AgentOverlayStatus.Reasoning -> resources.getString(R.string.overlay_reasoning)
    AgentOverlayStatus.SupplementReceived -> resources.getString(R.string.overlay_supplement_received)
    // 工具名本身就是动作（点击元素、读取文件），不再加"执行："前缀。
    is AgentOverlayStatus.RunningTool -> toolDisplayName(resources, name)
    is AgentOverlayStatus.HostedToolRunning -> resources.getString(R.string.overlay_hosted_tool_running, name)
    AgentOverlayStatus.ResultReady -> resources.getString(R.string.overlay_result_ready)
    AgentOverlayStatus.RunFailed -> resources.getString(R.string.overlay_run_failed)
    AgentOverlayStatus.GeneratingAnswer -> resources.getString(R.string.overlay_generating_answer)
    AgentOverlayStatus.Stopping -> resources.getString(R.string.overlay_stopping)
    AgentOverlayStatus.Paused -> resources.getString(R.string.overlay_paused)
    AgentOverlayStatus.Continuing -> resources.getString(R.string.overlay_continuing)
    AgentOverlayStatus.Finishing -> resources.getString(R.string.overlay_finishing)
    AgentOverlayStatus.ContinuationUnavailable -> resources.getString(R.string.overlay_continuation_unavailable)
    AgentOverlayStatus.Stopped -> resources.getString(R.string.overlay_stopped)
}

@Composable
internal fun toolDisplayName(name: String): String = toolDisplayName(LocalResources.current, name)

internal fun toolDisplayName(resources: Resources, name: String): String {
    toolDisplayNameResource(name)?.let { return resources.getString(it) }
    // 手机目录、个人检索与 MCP 的可读名都在这一份里；查不到才退回原始工具名。
    return io.github.mangi.eta.agent.model.AgentToolHumanLabels.titleOf(name) ?: name
}

@StringRes
internal fun toolDisplayNameResource(name: String): Int? = when (name) {
    "observe_screen" -> R.string.tool_observe_screen
    "release_gui" -> R.string.tool_release_gui
    "present_to_user" -> R.string.tool_present_to_user
    "tap" -> R.string.tool_tap
    "tap_element" -> R.string.tool_tap_element
    "tap_area" -> R.string.tool_tap_area
    "long_press" -> R.string.tool_long_press
    "long_press_element" -> R.string.tool_long_press_element
    "swipe" -> R.string.tool_swipe
    "scroll" -> R.string.tool_scroll
    "scroll_element" -> R.string.tool_scroll_element
    "scroll_find" -> R.string.tool_scroll_find
    "set_wheel" -> R.string.tool_set_wheel
    "type_text", "input_text" -> R.string.tool_input_text
    "replace_text" -> R.string.tool_replace_text
    "clear_text" -> R.string.tool_clear_text
    "set_clipboard" -> R.string.tool_set_clipboard
    "get_clipboard" -> R.string.tool_get_clipboard
    "paste_text" -> R.string.tool_paste_text
    "press_key" -> R.string.tool_press_key
    "wait" -> R.string.tool_wait
    "wait_for_text" -> R.string.tool_wait_for_text
    "wait_for_package" -> R.string.tool_wait_for_package
    "do_steps" -> R.string.tool_do_steps
    "get_current_context" -> R.string.tool_current_context
    "open_system_panel" -> R.string.tool_open_system_panel
    "search_apps" -> R.string.tool_search_apps
    "launch_app" -> R.string.tool_launch_app
    "open_uri" -> R.string.tool_open_uri
    "app_functions" -> R.string.tool_app_functions
    "return_to_main_screen" -> R.string.tool_return_to_main_screen
    "browser_use" -> R.string.tool_browser_use
    "browser_devtools" -> R.string.tool_browser_devtools
    "request_user_assistance" -> R.string.tool_request_user_assistance
    "web_search" -> R.string.tool_web_search
    "fetch_url" -> R.string.tool_fetch_url
    "generate_image" -> R.string.tool_generate_image
    "generate_video" -> R.string.tool_generate_video
    "generate_audio" -> R.string.tool_generate_audio
    "terminal" -> R.string.tool_terminal
    "terminal_job" -> R.string.tool_terminal_job
    "terminal_daemon" -> R.string.tool_terminal_daemon
    "linux_environment" -> R.string.tool_linux_environment
    "frida" -> R.string.tool_frida
    "frida_instrument" -> R.string.tool_frida_instrument
    "run_command" -> R.string.tool_run_command
    "inspect_app" -> R.string.tool_inspect_app
    "edit_file" -> R.string.tool_edit_file
    "stat_file" -> R.string.tool_stat_file
    "glob_files" -> R.string.tool_glob_files
    "grep_files" -> R.string.tool_grep_files
    "read_file" -> R.string.tool_read_file
    "write_file" -> R.string.tool_write_file
    // 文档两条工具共用界面目录里那两条名字：浮层落不到英文目录时只会退回裸工具名。
    "read_document" -> R.string.tool_document
    "write_document" -> R.string.tool_write_document
    "edit_document" -> R.string.tool_edit_document
    "list_directory" -> R.string.tool_list_directory
    "memory_get" -> R.string.tool_memory_get
    "memory_write" -> R.string.tool_memory_write
    "memory_recall" -> R.string.tool_memory_recall
    "memory_remember" -> R.string.tool_memory_remember
    "memory_forget" -> R.string.tool_memory_forget
    "knowledge_search" -> R.string.tool_knowledge_search
    "knowledge_list" -> R.string.tool_knowledge_list
    "knowledge_ingest" -> R.string.tool_knowledge_ingest
    "knowledge_delete" -> R.string.tool_knowledge_delete
    "subagent" -> R.string.tool_subagent
    "subagent_profile" -> R.string.tool_subagent_profile
    "set_alarm" -> R.string.tool_set_alarm
    "set_timer" -> R.string.tool_set_timer
    "dismiss_alarm" -> R.string.tool_dismiss_alarm
    "snooze_alarm" -> R.string.tool_snooze_alarm
    "device_status" -> R.string.tool_device_status
    "network_info" -> R.string.tool_network_info
    "media_control" -> R.string.tool_media_control
    "set_volume" -> R.string.tool_set_volume
    "top_memory_apps" -> R.string.tool_top_memory_apps
    "top_storage_apps" -> R.string.tool_top_storage_apps
    "read_sms_code" -> R.string.tool_read_sms_code
    "recent_notifications" -> R.string.tool_recent_notifications
    "wifi_credentials" -> R.string.tool_wifi_credentials
    "scan_wifi" -> R.string.tool_scan_wifi
    "connect_wifi" -> R.string.tool_connect_wifi
    "forget_wifi" -> R.string.tool_forget_wifi
    "send_sms" -> R.string.tool_send_sms
    "get_setting" -> R.string.tool_get_setting
    "set_setting" -> R.string.tool_set_setting
    "set_device_state" -> R.string.tool_set_device_state
    "app_state_control" -> R.string.tool_app_state_control
    "get_logcat" -> R.string.tool_get_logcat
    "get_health_summary" -> R.string.tool_ui_health_summary_951c0b
    // 便签三条都要露中文名：search_notes 不在 PersonalSearchTools.searches 里，不映射就会露出英文工具名。
    "search_notes", "search_coloros_notes" -> R.string.tool_notes_search
    else -> null
}
