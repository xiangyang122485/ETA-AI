package io.github.mangi.eta.agent.tool

import org.json.JSONArray
import org.json.JSONObject
import io.github.mangi.eta.agent.model.AgentIdentitySchema
import io.github.mangi.eta.agent.model.catalog.AgentTerminalToolCatalog
import io.github.mangi.eta.agent.model.catalog.AgentFileToolCatalog
import io.github.mangi.eta.agent.model.catalog.AgentPhoneToolCatalog
import io.github.mangi.eta.agent.context.PersonalSearchTools
import io.github.mangi.eta.agent.terminal.ExecutionIdentity

internal enum class RootRequirement { NONE, PARTIAL, REQUIRED }
internal enum class LsposedRequirement { NONE, OPTIONAL, REQUIRED }

internal enum class ToolSystemAccess { NONE, NOTIFICATIONS, USAGE, LOCATION, CALENDAR_READ, CALENDAR_WRITE }

internal data class LocalToolRequirement(
    val rootRequirement: RootRequirement,
    val lsposedRequirement: LsposedRequirement = LsposedRequirement.NONE,
    val accessibility: Boolean = false,
    val systemAccess: ToolSystemAccess = ToolSystemAccess.NONE,
    val colorOs: Boolean = false,
    val gui: Boolean = false,
    val freshObservation: Boolean = false,
)

/** 展示、模型目录与执行边界共同使用的本地工具能力合同。未登记的工具不能发布。 */
internal object AgentToolRequirements {
    private val definitions = buildMap {
        fun register(root: RootRequirement, vararg names: String) {
            names.forEach { name ->
                check(put(name, LocalToolRequirement(root)) == null) { "Duplicate tool: $name" }
            }
        }
        register(
            RootRequirement.NONE,
            "get_current_context", "search_apps", "launch_app", "present_to_user", "open_uri", "browser_use", "browser_devtools",
            "request_user_assistance", "ask_user",
            "web_search", "fetch_url",
            "return_to_main_screen",
            "observe_screen", "release_gui", "tap", "tap_area", "tap_element", "long_press",
            "long_press_element", "swipe", "scroll", "scroll_element", "scroll_find", "set_wheel", "type_text", "input_text",
            "replace_text", "clear_text", "set_clipboard", "get_clipboard", "paste_text",
            "wait", "wait_for_text", "wait_for_package", "open_system_panel",
            // 批量执行器走的是普通界面通道，不需要特权身份。
            "do_steps",
            "set_alarm", "set_timer", "dismiss_alarm", "snooze_alarm",
            "device_status", "capability_status", "inspect_app", "media_control", "set_volume",
            "search_notification_history", "recent_app_activity", "app_usage_summary",
            "get_current_location", "get_device_environment", "memory_get", "memory_write",
            // 档案层读写的是 Eta 自己 filesDir 里的一份日志文件，应用身份即可，不需要任何特权通道。
            "memory_recall", "memory_remember", "memory_forget",
            // 知识库同样住在 filesDir/knowledge；网页收录走 fetch_url 同一条通道，删除另经审批门。
            "knowledge_search", "knowledge_list", "knowledge_ingest", "knowledge_delete",
            // 云盘走官方开放平台的应用身份；没连上的云盘由 AgentToolCapabilities 撤下，不留注定失败的入口。
            "cloud_drive_account", "cloud_drive_list", "cloud_drive_download_url",
            "cloud_drive_offline_add", "cloud_drive_offline_list",
            "character_memory_get", "character_memory_write",
            "skills_list", "skills_read", "skills_read_resource", "skills_list_curated",
            "skills_inspect_github", "skills_install_from_github",
            // 工具自省读的是本轮已经发布的目录；固化流程读写的是工作区 functions/gui 下的文件。
            "read_tool_sources", "gui_function_save", "gui_function_manage",
            // 进化记录读写的是 Eta 自己 filesDir / skills 目录，应用身份即可；删除另经审批门。
            "evolution_status", "evolution_delete",
            // 计划账同样只读写 Eta 自己的 Room 库或本次运行的内存。
            "task_plan",
            "generate_image",
            // 设备空间：涂鸦云 / Home Assistant / SSH 都走应用自己的网络与 Keystore，不需要系统特权。
            "home_list_devices", "home_get_state", "home_control",
            "device_search_integrations", "device_describe_integration",
            "device_list_accounts", "device_connect_tuya", "device_connect_ha",
            "device_sync_account", "device_add_ssh_host", "device_ssh_exec",
        )
        register(
            RootRequirement.PARTIAL,
            "press_key", "network_info", "get_setting", "recent_notifications",
            "search_personal_orders", "terminal", "terminal_job", "terminal_daemon", "termux_run", "linux_environment", "read_file",
            "write_file", "list_directory", "read_image", "read_media_frames", "read_document", "write_document", "edit_document", "edit_file", "stat_file", "glob_files", "grep_files",
            // 注入需要 adb 读写源包、安装克隆包与启动进程，但不需要 root。
            "frida", "frida_instrument",
        )
        register(
            RootRequirement.REQUIRED,
            "top_memory_apps", "top_storage_apps", "wifi_credentials", "read_sms_code",
            "scan_wifi", "connect_wifi", "forget_wifi", "send_sms",
            "get_logcat", "set_setting", "set_device_state", "app_state_control",
            "list_alarms", "list_active_timers", "get_health_summary", "search_clipboard_history",
            "search_media", "search_audio", "search_recordings", "search_files",
            "search_calendar_events", "search_contacts", "search_call_history", "search_messages",
            "search_downloads", "search_notes", "search_coloros_recordings",
            "search_recording_summaries", "search_system_memories", "search_saved_places",
            "search_qq_chat_images", "search_wechat_chat_images",
        )
        PersonalSearchTools.names.forEach { put(it, LocalToolRequirement(RootRequirement.REQUIRED, colorOs = true)) }
        AgentPhoneToolCatalog.entries.forEach { entry ->
            put(entry.name, LocalToolRequirement(entry.root, colorOs = entry.colorOs,
                systemAccess = if (entry.name.contains("calendar")) {
                    if (entry.write) ToolSystemAccess.CALENDAR_WRITE else ToolSystemAccess.CALENDAR_READ
                } else ToolSystemAccess.NONE))
        }
        put("search_calendar_events", LocalToolRequirement(RootRequirement.PARTIAL, systemAccess = ToolSystemAccess.CALENDAR_READ))
        listOf(
            "observe_screen", "tap", "tap_area", "tap_element", "long_press",
            "long_press_element", "swipe", "scroll", "scroll_element", "scroll_find", "set_wheel", "type_text", "input_text",
            "replace_text", "clear_text", "paste_text", "press_key", "open_system_panel",
            "wait_for_text", "wait_for_package",
            // 批次里每一步都是无障碍动作：服务不在场时整条通路一起撤下，不留一条注定全黑的入口。
            "do_steps",
        ).forEach { name -> put(name, getValue(name).copy(accessibility = true)) }
        listOf(
            "observe_screen", "launch_app", "present_to_user", "open_uri", "open_system_panel",
            "wait", "wait_for_text", "wait_for_package", "set_clipboard", "get_clipboard",
            // do_steps 内部逐步走 execute，占着同一次手机操作权：它本身就是一段 GUI 动作。
            "do_steps",
        ).forEach { name -> put(name, getValue(name).copy(gui = true)) }
        listOf(
            "tap", "tap_area", "tap_element", "long_press", "long_press_element", "swipe",
            "scroll", "scroll_element", "set_wheel", "type_text", "input_text", "replace_text", "clear_text",
            "paste_text", "press_key",
        ).forEach { name -> put(name, getValue(name).copy(gui = true, freshObservation = true)) }
        // scroll_find 自己先取一屏再翻页，不需要调用方先观察；但它会滚动当前屏，仍占手机操作权。
        put("scroll_find", getValue("scroll_find").copy(gui = true))
        mapOf(
            "recent_notifications" to ToolSystemAccess.NOTIFICATIONS,
            "search_notification_history" to ToolSystemAccess.NOTIFICATIONS,
            "search_personal_orders" to ToolSystemAccess.NOTIFICATIONS,
            "recent_app_activity" to ToolSystemAccess.USAGE,
            "app_usage_summary" to ToolSystemAccess.USAGE,
            "get_current_location" to ToolSystemAccess.LOCATION,
        ).forEach { (name, access) -> put(name, getValue(name).copy(systemAccess = access)) }
        // search_notes 不在这里：便签不是 ColorOS 独有，vivo 走它自己的本地接口（见 ToolAccessMap）。
        listOf(
            "search_coloros_recordings", "search_recording_summaries",
            "search_system_memories", "search_saved_places",
        ).forEach { name -> put(name, getValue(name).copy(colorOs = true)) }
        // 系统记忆优先使用 Hook 桥接，框架失联时仍有独立的 Root 快照来源。
        listOf("search_system_memories", "search_saved_places", "search_personal_orders").forEach { name ->
            put(name, getValue(name).copy(lsposedRequirement = LsposedRequirement.OPTIONAL))
        }
        // 领域归并工具的能力要求统一从其子动作派生，不手工重复维护。
        AgentConsolidatedTools.specs.forEach { spec ->
            val memberReqs = spec.members.map { getValue(it.legacyName) }
            val rootReq = when {
                memberReqs.all { it.rootRequirement == RootRequirement.NONE } -> RootRequirement.NONE
                memberReqs.all { it.rootRequirement == RootRequirement.REQUIRED } -> RootRequirement.REQUIRED
                else -> RootRequirement.PARTIAL
            }
            val lsposed = when {
                memberReqs.all { it.lsposedRequirement == LsposedRequirement.REQUIRED } -> LsposedRequirement.REQUIRED
                memberReqs.any { it.lsposedRequirement == LsposedRequirement.OPTIONAL } -> LsposedRequirement.OPTIONAL
                else -> LsposedRequirement.NONE
            }
            val distinctAccess = memberReqs.map { it.systemAccess }.toSet()
            check(
                put(
                    spec.name,
                    LocalToolRequirement(
                        rootRequirement = rootReq,
                        lsposedRequirement = lsposed,
                        accessibility = memberReqs.all { it.accessibility },
                        systemAccess = distinctAccess.singleOrNull() ?: ToolSystemAccess.NONE,
                        colorOs = memberReqs.all { it.colorOs },
                    ),
                ) == null,
            ) { "Duplicate tool: ${spec.name}" }
        }
    }

    val toolNames: Set<String> get() = definitions.keys

    fun find(name: String): LocalToolRequirement? = definitions[PersonalSearchTools.canonical(name)]

    fun rootRequirement(name: String): RootRequirement =
        requireNotNull(find(name)) { "Missing tool requirements: $name" }.rootRequirement

    fun requiresAccessibility(name: String): Boolean = find(name)?.accessibility == true

    fun requiresGuiControl(name: String?): Boolean = name?.let(::find)?.gui == true

    fun requiresFreshObservation(name: String): Boolean = find(name)?.freshObservation == true

    /** 这四条都是"把意图交给系统时钟页面"，不需要无障碍在场，所以跳过 GUI 前置检查（关掉/贪睡也是同一形状）。 */
    fun hasForegroundIntentFallback(name: String?): Boolean =
        name in setOf("set_alarm", "set_timer", "dismiss_alarm", "snooze_alarm")

    /**
     * 执行前的特权闸门：目录已经按归属表裁剪过，这里只兜住旧会话和目录外的请求。
     *
     * 原因码和目录、设置页共用 [ToolAccessMap] 那一份事实，免得用户看到的、模型调到的、执行时拦下的
     * 是三套说法。press_key 不在表里：它没登记成特权工具，但 PASTE 这个按键确实要一条特权通道。
     */
    fun privilegedUnavailableCode(
        name: String,
        arguments: JSONObject,
        privilegedAvailable: Boolean,
        appReadable: Boolean = false,
        rootAvailable: Boolean = false,
    ): String? {
        if (AgentConsolidatedTools.find(name) != null) {
            return when (val resolved = AgentConsolidatedTools.resolve(name, arguments)) {
                is AgentConsolidatedTools.Resolution.Matched -> privilegedUnavailableCode(
                    resolved.legacyName,
                    resolved.legacyArgs,
                    privilegedAvailable,
                    appReadable,
                    rootAvailable,
                )
                is AgentConsolidatedTools.Resolution.InvalidSelector -> null
            }
        }
        return when {
            // identity=root 只在 su 已授权时放行；没有 root 的机器在这里拒掉并指路 adb，
            // 比让底层回一句"Root 授权不可用"好——后者会被读成"整机没有特权能力"然后放弃这步。
            arguments.optString("identity").equals(ExecutionIdentity.ROOT.wireName, ignoreCase = true) &&
                !rootAvailable -> "ROOT_IDENTITY_CLOSED"
            !privilegedAvailable && name == "press_key" &&
                arguments.optString("button").equals("PASTE", ignoreCase = true) -> "ADB_IDENTITY_REQUIRED"
            else -> ToolAccessMap.unavailableCode(name, privilegedAvailable, appReadable)
        }
    }

    /**
     * 本轮能摆到模型眼前的执行身份。
     *
     * root 只在 su 已授权时才出现在目录里；没有 root 的机器最高是 adb，
     * 模型既看不到 root，也不会被它诱惑去"先验一下 root"。
     */
    fun availableIdentities(privilegedAvailable: Boolean, rootAvailable: Boolean): Set<ExecutionIdentity> =
        ExecutionIdentity.entries.filter { identity ->
            when (identity) {
                ExecutionIdentity.USER -> true
                ExecutionIdentity.ROOT -> rootAvailable
                ExecutionIdentity.ADB -> privilegedAvailable
            }
        }.toSet()

    /** 复制后收窄，不能修改下一轮或另一个 run 共用的原始 Schema。 */
    fun project(
        tools: JSONArray,
        privilegedAvailable: Boolean,
        appReadableTools: Set<String> = emptySet(),
        rootAvailable: Boolean = false,
    ): JSONArray = JSONArray().also { result ->
        val identities = availableIdentities(privilegedAvailable, rootAvailable)
        for (index in 0 until tools.length()) {
            val original = tools.getJSONObject(index)
            val name = original.getJSONObject("function").getString("name")
            // 未登记的工具一律拦下：说明表就是发布边界，没登记等于没人对它的行为负责。
            requireNotNull(find(name)) { "Missing tool requirements: $name" }
            val appReadable = ToolAccessMap.canonicalName(name) in appReadableTools
            if (!ToolAccessMap.visible(name, privilegedAvailable, appReadable)) continue
            val tool = JSONObject(original.toString())
            val function = tool.getJSONObject("function")
            if (!privilegedAvailable) projectUnprivileged(function)
            projectIdentity(function, identities)
            result.put(tool)
        }
    }

    /** 目录已经声明了每个工具支持的身份上界，这里只按本轮可用性收窄。 */
    private fun projectIdentity(function: JSONObject, available: Set<ExecutionIdentity>) {
        val properties = function.getJSONObject("parameters").optJSONObject("properties") ?: return
        val declared = properties.optJSONObject("identity")?.optJSONArray("enum") ?: return
        val names = (0 until declared.length()).map(declared::getString)
        val allowed = ExecutionIdentity.entries.filter { it.wireName in names && it in available }
        if (allowed.size == names.size) return
        properties.put("identity", AgentIdentitySchema.json(allowed))
    }

    private fun projectUnprivileged(function: JSONObject) {
        val properties = function.getJSONObject("parameters").optJSONObject("properties")
        when (function.getString("name")) {
            "read_image" -> properties?.getJSONObject("path")?.put("description",
                "Absolute image path the app may read, a file URI, or an authorized content URI.")
            "read_media_frames" -> properties?.getJSONObject("path")?.put("description",
                "Absolute media file path the app may read, a file URI, or an authorized content URI.")
            "read_document" -> properties?.getJSONObject("path")?.put("description",
                "Absolute document path the app may read, a file URI, or an authorized content URI.")
            "write_document" -> properties?.getJSONObject("path")?.put("description",
                "Absolute filesystem path the app may write, or a path relative to cwd. " +
                    "With identity=user the default workspace is Eta's private directory; public storage needs all-files access granted.")
            "edit_document" -> properties?.getJSONObject("path")?.put("description",
                "Absolute path of an existing .docx, .pptx or .xlsx the app may read and write, or a path relative to cwd; " +
                    "this call never creates a file. With identity=user the default workspace is Eta's private directory; public storage needs all-files access granted.")
            "press_key" -> properties?.getJSONObject("button")?.let { button ->
                val values = button.getJSONArray("enum")
                button.put("enum", JSONArray().also { allowed ->
                    for (i in 0 until values.length()) {
                        val value = values.getString(i)
                        if (!value.equals("PASTE", ignoreCase = true)) allowed.put(value)
                    }
                })
                button.put("description", "System keys supported by accessibility; use type_text to enter text.")
            }
            "search_personal_orders" -> function.put("description",
                "Search the notification history the user authorized Eta to keep, for food delivery, shopping, shipping, tickets and travel orders.")
        }
    }
}
