package io.github.mangi.eta.ui.components

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Article
import androidx.compose.material.icons.automirrored.rounded.Backspace
import androidx.compose.material.icons.automirrored.rounded.ManageSearch
import androidx.compose.material.icons.automirrored.rounded.MenuBook
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.automirrored.rounded.StickyNote2
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.AccountTree
import androidx.compose.material.icons.rounded.AdminPanelSettings
import androidx.compose.material.icons.rounded.AdsClick
import androidx.compose.material.icons.rounded.Alarm
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.Build
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.CalendarMonth
import androidx.compose.material.icons.rounded.ChatBubble
import androidx.compose.material.icons.rounded.CloudCircle
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.Contacts
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.ContentPasteGo
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.DocumentScanner
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.DownloadDone
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.EditNote
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.FindReplace
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.HelpOutline
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Insights
import androidx.compose.material.icons.rounded.JoinLeft
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material.icons.rounded.KeyboardCommandKey
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.rounded.LocationOn
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MonitorHeart
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.MyLocation
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.OpenWith
import androidx.compose.material.icons.rounded.Phone
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Psychology
import androidx.compose.material.icons.rounded.Save
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.ScreenshotMonitor
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.ShoppingBag
import androidx.compose.material.icons.rounded.Smartphone
import androidx.compose.material.icons.rounded.Summarize
import androidx.compose.material.icons.rounded.SwapVert
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.material.icons.rounded.TravelExplore
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.WebAsset
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.ui.graphics.vector.ImageVector

internal fun iconForTool(toolId: String): ImageVector = when (toolId) {
    "observe", "observe_screen" -> Icons.Rounded.DocumentScanner
    "click", "tap", "tap_element" -> Icons.Rounded.AdsClick
    "tap_area" -> Icons.Rounded.MyLocation
    "long_press", "long_press_element" -> Icons.Rounded.TouchApp
    "swipe" -> Icons.Rounded.OpenWith
    "scroll", "scroll_element", "set_wheel" -> Icons.Rounded.SwapVert
    "scroll_find" -> Icons.AutoMirrored.Rounded.ManageSearch
    "do_steps" -> Icons.Rounded.PlayArrow
    "read_tool_sources" -> Icons.AutoMirrored.Rounded.MenuBook
    "gui_function_save" -> Icons.Rounded.Save
    "gui_function_manage" -> Icons.Rounded.Tune
    "clipboard", "paste_text" -> Icons.Rounded.ContentPasteGo
    "get_clipboard", "set_clipboard" -> Icons.Rounded.ContentPaste
    "type_text", "input_text" -> Icons.Rounded.Keyboard
    "replace_text" -> Icons.Rounded.FindReplace
    "clear_text" -> Icons.AutoMirrored.Rounded.Backspace
    "wait", "wait_text", "wait_for_text", "wait_for_package" -> Icons.Rounded.Schedule
    "search_apps" -> Icons.Rounded.Search
    "get_current_context" -> Icons.Rounded.Smartphone
    "open_app", "launch_app" -> Icons.Rounded.Apps
    "open_uri" -> Icons.AutoMirrored.Rounded.OpenInNew
    "app_functions" -> Icons.Rounded.Extension
    "use_tool" -> Icons.Rounded.Build
    "return_to_main_screen" -> Icons.Rounded.SwapVert
    "browser_use", "网页浏览", "網頁瀏覽", "Web browsing", "Browse web" -> Icons.Rounded.Language
    "browser_devtools", "网页调试" -> Icons.Rounded.BugReport
    "request_user_assistance", "请用户本人处理" -> Icons.Rounded.AdminPanelSettings
    "web_search", "web_search_call", "网页搜索", "網頁搜尋", "Web search" -> Icons.Rounded.TravelExplore
    "browser_read" -> Icons.AutoMirrored.Rounded.MenuBook
    "fetch_url" -> Icons.AutoMirrored.Rounded.Article
    "browser_interact" -> Icons.Rounded.AdsClick
    "browser_screenshot" -> Icons.Rounded.ScreenshotMonitor
    "file_search", "file_search_call", "文件搜索", "檔案搜尋", "File search" -> Icons.AutoMirrored.Rounded.ManageSearch
    "code_interpreter", "code_interpreter_call", "代码执行", "程式碼執行", "Code execution", "Code interpreter" -> Icons.Rounded.Terminal
    "computer", "computer_call", "计算机操作", "電腦操作", "Computer use" -> Icons.Rounded.Computer
    "image_generation", "image_generation_call", "generate_image", "图像生成", "影像生成", "圖片生成", "Image generation" -> Icons.Rounded.Image
    "video_generation", "generate_video", "视频生成", "影片生成", "Video generation" -> Icons.Rounded.Movie
    "audio_generation", "generate_audio", "音频生成", "语音生成", "Audio generation" -> Icons.Rounded.GraphicEq
    "mcp_call", "MCP 工具", "MCP tool" -> Icons.Rounded.Extension
    "memory_get", "memory_write", "memory_recall", "memory_remember", "memory_forget",
    "character_memory_get", "character_memory_write" ->
        Icons.Rounded.Psychology
    "knowledge_search", "knowledge_list", "knowledge_ingest", "knowledge_delete" ->
        Icons.AutoMirrored.Rounded.MenuBook
    "cloud_drive_account" -> Icons.Rounded.CloudCircle
    "cloud_drive_list" -> Icons.Rounded.FolderOpen
    "cloud_drive_download_url" -> Icons.Rounded.CloudDownload
    "cloud_drive_offline_add" -> Icons.Rounded.Download
    "cloud_drive_offline_list" -> Icons.Rounded.DownloadDone
    "release_gui" -> Icons.Rounded.Smartphone
    "present_to_user" -> Icons.AutoMirrored.Rounded.OpenInNew
    "press_key" -> Icons.Rounded.KeyboardCommandKey
    "open_system_panel" -> Icons.Rounded.WebAsset
    "read_image" -> Icons.Rounded.Image
    "read_media_frames" -> Icons.Rounded.Movie
    "read_document" -> Icons.Rounded.Summarize
    "skills_list", "skills_read", "skills_read_resource",
    "skills_list_curated", "skills_inspect_github", "skills_install_from_github",
        -> Icons.Rounded.Extension
    "evolution_status" -> Icons.Rounded.Psychology
    "evolution_delete" -> Icons.Rounded.DeleteSweep
    "ask_user" -> Icons.Rounded.HelpOutline
    "set_alarm", "set_timer", "dismiss_alarm", "snooze_alarm", "list_alarms", "list_active_timers",
    "scheduled_tasks" ->
        Icons.Rounded.Alarm
    "task_plan" -> Icons.Rounded.AccountTree
    "connector_recommend" -> Icons.Rounded.Extension
    "device_status", "capability_status", "set_device_state", "get_device_environment" ->
        Icons.Rounded.Smartphone
    "network_info", "wifi_credentials", "scan_wifi", "connect_wifi", "forget_wifi" -> Icons.Rounded.Wifi
    "send_sms" -> Icons.Rounded.ChatBubble
    "media_control" -> Icons.Rounded.PlayArrow
    "set_volume" -> Icons.AutoMirrored.Rounded.VolumeUp
    "top_memory_apps", "top_storage_apps" -> Icons.Rounded.Layers
    "read_sms_code" -> Icons.Rounded.Key
    "recent_notifications", "search_notification_history" -> Icons.Rounded.Notifications
    "get_setting", "set_setting" -> Icons.Rounded.Settings
    "inspect_app", "app_state_control" -> Icons.Rounded.AdminPanelSettings
    "get_logcat" -> Icons.Rounded.Description
    "get_current_location", "search_saved_places" -> Icons.Rounded.LocationOn
    "get_health_summary" -> Icons.Rounded.MonitorHeart
    "home_list_devices", "home_get_state", "device_list_accounts", "device_connect_tuya", "device_connect_ha" -> Icons.Rounded.Home
    "home_control" -> Icons.Rounded.Tune
    "device_search_integrations" -> Icons.Rounded.Search
    "device_describe_integration" -> Icons.Rounded.Description
    "device_sync_account" -> Icons.Rounded.Layers
    "device_add_ssh_host" -> Icons.Rounded.Computer
    "device_ssh_exec" -> Icons.Rounded.Terminal
    "recent_app_activity", "app_usage_summary" -> Icons.Rounded.Insights
    "search_calendar_events" -> Icons.Rounded.CalendarMonth
    "search_contacts" -> Icons.Rounded.Contacts
    "search_call_history" -> Icons.Rounded.Phone
    "search_messages" -> Icons.Rounded.ChatBubble
    "search_media", "search_qq_chat_images", "search_wechat_chat_images" ->
        Icons.Rounded.Image
    "search_audio" -> Icons.Rounded.MusicNote
    "search_recordings", "search_coloros_recordings", "search_recording_summaries" ->
        Icons.Rounded.Mic
    "search_files" -> Icons.Rounded.FolderOpen
    "search_downloads" -> Icons.Rounded.Download
    "search_clipboard_history" -> Icons.Rounded.ContentPaste
    "search_notes", "search_coloros_notes" -> Icons.AutoMirrored.Rounded.StickyNote2
    "search_system_memories", "search_coloros_memories" -> Icons.Rounded.Psychology
    "search_personal_orders" -> Icons.Rounded.ShoppingBag
    "terminal", "terminal_job", "terminal_daemon", "termux_run", "run_command" -> Icons.Rounded.Terminal
    "linux_environment" -> Icons.Rounded.Computer
    "frida", "frida_instrument" -> Icons.Rounded.BugReport
    "subagent", "subagent_profile" -> Icons.Rounded.JoinLeft
    "read_file", "stat_file" -> Icons.Rounded.Description
    "write_file", "edit_file", "write_document", "edit_document" -> Icons.Rounded.EditNote
    "list_directory", "glob_files", "grep_files" -> Icons.Rounded.FolderOpen
    else -> when {
        toolId in io.github.mangi.eta.agent.context.PersonalSearchTools.names -> Icons.Rounded.Insights
        toolId in io.github.mangi.eta.agent.model.catalog.AgentPhoneToolCatalog.names -> when {
            "calendar" in toolId -> Icons.Rounded.CalendarMonth
            "alarm" in toolId -> Icons.Rounded.Alarm
            "note" in toolId -> Icons.AutoMirrored.Rounded.StickyNote2
            else -> Icons.Rounded.Smartphone
        }
        toolId.startsWith("mcp_") -> Icons.Rounded.Extension
        else -> Icons.Rounded.Build
    }
}
