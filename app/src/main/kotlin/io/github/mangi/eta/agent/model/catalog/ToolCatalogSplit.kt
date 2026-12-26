package io.github.mangi.eta.agent.model.catalog

import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArraySet

/**
 * 工具目录热/冷分层。
 *
 * 每轮请求的前缀包含整份工具目录，冷门能力的说明会一直重发并占住首包预填时间。
 * 这里把冷门工具按能力族移出默认目录，模型需要时先调用 [TOOLS_ENABLE_NAME]，
 * 下一轮再随目录下发。热工具的相对顺序完全不动，保证前缀字节稳定。
 *
 * 只有冷族是显式登记的；目录里的其他名字（MCP 工具、新增工具、未知动态工具）默认算热，
 * 宁可多带也不误伤现有调用。
 */
internal object ToolCatalogSplit {
    const val TOOLS_ENABLE_NAME = "tools_enable"

    /** 已保存界面流程的动态工具名固定带这个前缀，随用户数据增删。 */
    private const val MACRO_PREFIX = "gui_macro_"

    /**
     * 冷族 → 静态工具名。顺序固定，用于生成 tools_enable 的索引说明；
     * 实际下发顺序仍按目录原始顺序，与这里无关。
     */
    val coldFamilies: Map<String, List<String>> = linkedMapOf(
        "documents" to listOf(
            "read_document",
            "write_document",
            "edit_document",
        ),
        "browser" to listOf(
            "browser_use",
            "browser_devtools",
        ),
        "gui_macros" to listOf(
            "gui_function_save",
            "gui_function_manage",
        ),
        "personal" to listOf(
            "search_notification_history",
            "search_messages",
            "search_call_history",
            "search_contacts",
            "search_calendar_events",
            "search_todos",
            "search_bills",
            "search_flights",
            "search_trains",
            "search_hotels",
            "search_personal_orders",
            "search_downloads",
            "search_notes",
            "search_recordings",
            "search_daily_events",
            "search_system_memories",
            "search_coloros_recordings",
            "search_wechat_chat_images",
            "search_qq_chat_images",
            "search_clipboard_history",
            "search_audio",
            "search_saved_places",
            "search_recording_summaries",
            "search_calendar_todos",
            "search_memory_collections",
            "read_personal_item",
        ),
        "media" to listOf(
            "search_media",
            "read_media_frames",
            "read_image",
        ),
        "calendar_alarm" to listOf(
            "create_calendar_event",
            "create_calendar_events",
            "update_calendar_event",
            "delete_calendar_event",
            "read_calendar_event",
            "list_calendars",
            "set_alarm",
            "set_alarm_enabled",
            "list_alarms",
            "dismiss_alarm",
            "snooze_alarm",
            "delete_alarm",
            "update_alarm_time",
            "set_timer",
            "list_active_timers",
        ),
        "notes_sms_clipboard" to listOf(
            "create_note",
            "read_note",
            "delete_note",
            "read_sms_code",
            "send_sms",
            "get_clipboard",
            "set_clipboard",
            "recent_notifications",
        ),
        "device_integrations" to listOf(
            "home_control",
            "home_list_devices",
            "home_get_state",
            "device_connect_tuya",
            "device_connect_ha",
            "device_ssh_exec",
            "device_add_ssh_host",
            "device_search_integrations",
            "device_describe_integration",
            "device_sync_account",
            "device_list_accounts",
            "device_status",
            "network_info",
            "scan_wifi",
            "connect_wifi",
            "forget_wifi",
            "wifi_credentials",
            "get_hotspot",
            "set_hotspot",
            "recent_app_activity",
            "app_usage_summary",
            "top_memory_apps",
            "top_storage_apps",
            "get_health_summary",
            "get_current_location",
        ),
        "debug_misc" to listOf(
            "frida",
            "frida_instrument",
            "termux_run",
            "get_logcat",
            "evolution_status",
            "evolution_delete",
            "inspect_app",
            "summarize_bills",
        ),
    )

    private val familyByTool: Map<String, String> = buildMap {
        coldFamilies.forEach { (family, names) ->
            names.forEach { name -> put(name, family) }
        }
    }

    val coldToolNames: Set<String> get() = familyByTool.keys

    fun familyOf(toolName: String): String? =
        familyByTool[toolName] ?: if (toolName.startsWith(MACRO_PREFIX)) "gui_macros" else null

    fun isCold(toolName: String): Boolean = familyOf(toolName) != null

    data class SplitCatalog(
        val hot: JSONArray,
        /** 本轮被移出目录的冷工具，按目录原始顺序，仅用于诊断与单测。 */
        val cold: JSONArray,
    )

    /**
     * 按原顺序先输出全部热工具，再把已启用的冷工具按原相对顺序追加到尾部。
     * 已启用可以来自具体工具名，也可以来自族名（族名会覆盖该族全部工具，含动态宏）。
     */
    fun split(tools: JSONArray, enabled: Set<String>): SplitCatalog =
        splitBy(tools) { name -> name in enabled || familyOf(name) in enabled }

    /** 与 [split] 相同，但放行判定走 [ToolActivation.isEnabled]，支持按名禁用覆盖族启用。 */
    fun split(tools: JSONArray, activation: ToolActivation): SplitCatalog =
        splitBy(tools, activation::isEnabled)

    private fun splitBy(tools: JSONArray, isEnabled: (String) -> Boolean): SplitCatalog {
        val hot = JSONArray()
        val cold = JSONArray()
        val enabledCold = JSONArray()
        for (index in 0 until tools.length()) {
            val tool = tools.getJSONObject(index)
            val name = tool.optJSONObject("function")?.optString("name").orEmpty()
            val family = familyOf(name)
            when {
                family == null -> hot.put(tool)
                isEnabled(name) -> enabledCold.put(tool)
                else -> cold.put(tool)
            }
        }
        for (index in 0 until enabledCold.length()) hot.put(enabledCold.getJSONObject(index))
        return SplitCatalog(hot = hot, cold = cold)
    }

    fun enableSchema(): JSONObject = AgentToolSchema.function(
        name = TOOLS_ENABLE_NAME,
        description = "Enable capability groups that are not in this round's default catalog. " +
            "Pass families or names; their tools stay enabled until this run ends. Alternatively call a cold tool directly by its exact name in the same round to auto-enable and run it in place. " +
            "This only changes the catalog, never a tool's behavior. " +
            "When a call reports a tool as being in a cold family, call this instead of telling the user the capability is unavailable. " +
            "Cold families: $familyIndex.",
        parameters = JSONObject()
            .put("type", "object")
            .put(
                "properties",
                JSONObject()
                    .put(
                        "families",
                        JSONObject()
                            .put("type", "array")
                            .put("items", JSONObject().put("type", "string"))
                            .put(
                                "description",
                                "Cold family names to enable. Prefer a family over single names.",
                            ),
                    )
                    .put(
                        "names",
                        JSONObject()
                            .put("type", "array")
                            .put("items", JSONObject().put("type", "string"))
                            .put(
                                "description",
                                "Exact cold tool names to enable. Unknown names are reported in unknown.",
                            ),
                    )
                    .put(
                        "disable",
                        JSONObject()
                            .put("type", "boolean")
                            .put("default", false)
                            .put(
                                "description",
                                "Set true to remove the listed tools or families from this run.",
                            ),
                    ),
            )
            .put("additionalProperties", false),
    )

    private val familyIndex: String by lazy {
        coldFamilies.entries.joinToString("; ") { (family, names) ->
            "$family=${names.joinToString("/")}"
        }
    }

    /** 模型调用未启用的冷工具时的提示；名字不属于冷族或已启用时返回 null。 */
    fun coldToolHint(name: String, activation: ToolActivation): String? {
        val family = familyOf(name) ?: return null
        if (activation.isEnabled(name)) return null
        if (activation.isDisabled(name)) {
            return "$name was disabled for this run; call $TOOLS_ENABLE_NAME with names=[\"$name\"] to re-enable it."
        }
        return "$name belongs to the cold family \"$family\" and is not in this round's catalog. " +
            "Call $TOOLS_ENABLE_NAME with families=[\"$family\"] (or names=[\"$name\"]) first; " +
            "it becomes callable from the next round."
    }

    /**
     * 启用/关闭冷工具。`isAllowed` 由调用方给出角色/调度策略：不允许的名字不进入启用集，
     * 并在结果里以 `blocked` 列出，避免模型以为已经放行。
     */
    fun enableResultJson(
        activation: ToolActivation,
        argumentsJson: String,
        isAllowed: (String) -> Boolean = { true },
    ): String {
        val parsed = runCatching { JSONObject(argumentsJson.ifBlank { "{}" }) }.getOrNull()
            ?: return JSONObject()
                .put("ok", false)
                .put("code", "INVALID_ARGUMENTS")
                .put("message", "arguments must be a JSON object")
                .toString()
        val names = parsed.optJSONArray("names").stringList()
        val families = parsed.optJSONArray("families").stringList()
        if (names.isEmpty() && families.isEmpty()) {
            return JSONObject()
                .put("ok", false)
                .put("code", "INVALID_ARGUMENTS")
                .put("message", "give families or names")
                .toString()
        }
        val disable = parsed.optBoolean("disable", false)
        val resolvedTools = ArrayList<String>()
        val resolvedFamilies = ArrayList<String>()
        val unknown = ArrayList<String>()
        val blocked = ArrayList<String>()
        names.forEach { name ->
            when {
                familyOf(name) != null -> if (disable || isAllowed(name)) {
                    resolvedTools.add(name)
                } else {
                    blocked.add(name)
                }
                coldFamilies.containsKey(name) -> if (disable || isAllowed(name)) {
                    resolvedFamilies.add(name)
                } else {
                    blocked.add(name)
                }
                else -> unknown.add(name)
            }
        }
        families.forEach { family ->
            if (!coldFamilies.containsKey(family)) {
                unknown.add(family)
                return@forEach
            }
            // 族里只要有一个工具在允许范围内就接受；目录仍会按角色过滤，不会放出多余工具。
            if (disable || coldFamilies.getValue(family).any(isAllowed)) {
                resolvedFamilies.add(family)
            } else {
                blocked.add(family)
            }
        }
        if (resolvedTools.isEmpty() && resolvedFamilies.isEmpty()) {
            return JSONObject()
                .put("ok", false)
                .put("code", if (blocked.isNotEmpty()) "TOOL_NOT_PERMITTED" else "NO_MATCHING_TOOLS")
                .put("unknown", JSONArray(unknown))
                .apply { if (blocked.isNotEmpty()) put("blocked", JSONArray(blocked)) }
                .put(
                    "message",
                    if (blocked.isNotEmpty()) {
                        "the requested tools are outside this role's or task's tool permissions"
                    } else {
                        "none of the requested families or names maps to a cold tool"
                    },
                )
                .toString()
        }
        if (disable) {
            activation.disable(resolvedTools, resolvedFamilies)
        } else {
            activation.enable(resolvedTools, resolvedFamilies)
        }
        val affected = LinkedHashSet<String>()
        resolvedTools.forEach(affected::add)
        resolvedFamilies.forEach { family ->
            coldFamilies[family]?.forEach(affected::add)
        }
        return JSONObject()
            .put("ok", true)
            .put("enabled", JSONArray(affected.filter(activation::isEnabled)))
            .put("families", JSONArray(resolvedFamilies))
            .put("disable", disable)
            .apply { if (unknown.isNotEmpty()) put("unknown", JSONArray(unknown)) }
            .apply { if (blocked.isNotEmpty()) put("blocked", JSONArray(blocked)) }
            .put(
                "note",
                (if (disable) {
                    "Removed from this run's catalog; effective from the next round."
                } else {
                    "Added to this run's catalog; usable from the next round."
                }) + if (blocked.isNotEmpty()) " Some entries were blocked by the role or task tool permissions." else "",
            )
            .toString()
    }

    private fun JSONArray?.stringList(): List<String> {
        if (this == null) return emptyList()
        return (0 until length()).mapNotNull { index -> optString(index).trim().takeIf { it.isNotEmpty() } }
    }

    /** 单次 run 的启用集。目录重建可能发生在模型线程之外，这里用并发安全的集合。 */
    class ToolActivation {
        private val enabledTools = CopyOnWriteArraySet<String>()
        private val enabledFamilies = CopyOnWriteArraySet<String>()
        private val disabledTools = CopyOnWriteArraySet<String>()
        private val disabledFamilies = CopyOnWriteArraySet<String>()

        /**
         * 快照用于目录输入比较：启用项按原样，禁用项带 `!` 前缀。
         * 只有启用项时快照变不变都无所谓；带上禁用项后，按名关闭也会触发目录重建。
         */
        fun enabled(): Set<String> = LinkedHashSet<String>().apply {
            addAll(enabledTools)
            addAll(enabledFamilies)
            addAll(disabledTools.map { "!$it" })
            addAll(disabledFamilies.map { "!$it" })
        }

        fun isEnabled(toolName: String): Boolean {
            if (toolName in disabledTools) return false
            if (toolName in enabledTools) return true
            val family = familyOf(toolName) ?: return false
            if (family in disabledFamilies) return false
            return family in enabledFamilies
        }

        /** 显式关闭过的名字：模型直接调用时不能再被同轮自动启用。 */
        fun isDisabled(toolName: String): Boolean =
            toolName in disabledTools || familyOf(toolName)?.let { it in disabledFamilies } == true

        fun enable(names: Collection<String>, families: Collection<String>) {
            enabledTools.addAll(names)
            enabledFamilies.addAll(families)
            disabledTools.removeAll(names.toSet())
            disabledFamilies.removeAll(families.toSet())
        }

        fun disable(names: Collection<String>, families: Collection<String>) {
            enabledTools.removeAll(names.toSet())
            enabledFamilies.removeAll(families.toSet())
            disabledTools.addAll(names)
            disabledFamilies.addAll(families)
        }
    }
}
