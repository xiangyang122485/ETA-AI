package io.github.mangi.eta.agent.model.catalog

import io.github.mangi.eta.agent.tool.AgentConsolidatedTools
import io.github.mangi.eta.agent.tool.ToolRiskGroup
import io.github.mangi.eta.agent.tool.device.SystemStateControls
import io.github.mangi.eta.core.DeviceLocalTime
import org.json.JSONArray
import org.json.JSONObject

/** 常用设备能力的结构化 schema；按风险组决定是否向模型公开。 */
internal object AgentDeviceToolCatalog {
    /**
     * 权限与能力快照留在核心目录里，不属于 `device` 组：目录收窄之后，模型更需要随时读到
     * "为什么某个工具不在目录里"（`unavailable_tools` 按原因码给出）。
     */
    fun appendCapabilityStatus(tools: JSONArray) {
        tools.put(
            emptyFunction(
                "capability_status",
                "Read which permissions and capabilities Eta currently holds. Read-only snapshot: it triggers no authorization and changes no settings. " +
                    "permission_health lists item, status (available/missing/warning/disabled) and detail for background run, boot autostart, overlay, app list access, LAN, health connect, notes, calendar, DND access, location, " +
                    "notification access, usage access, accessibility, Eta notifications and elevated identity (root or adb). " +
                    "adb and root report the real execution identity state (enabled, connected, status, principal); " +
                    "privileged_channel is none or adb. " +
                    "capabilities lists virtual_screen, lsposed, flashlight, hotspot, nfc, night_light, color_os. " +
                    "unavailable_tools groups tools absent from the catalog by reason code, e.g. ADB_IDENTITY_REQUIRED, " +
                    "HEALTH_CONNECT_PERMISSION_REQUIRED, NOTES_CLI_ACCESS_REQUIRED, ACCESSIBILITY_UNAVAILABLE, " +
                    "APP_USAGE_ACCESS_REQUIRED, NOTIFICATION_ACCESS_REQUIRED, LOCATION_PERMISSION_REQUIRED, " +
                    "CALENDAR_PERMISSION_REQUIRED, DEVICE_UNSUPPORTED, UNSUPPORTED_ON_DEVICE, VIRTUAL_SCREEN_OFF, " +
                    "LSPOSED_REQUIRED, VENDOR_API_ABSENT, CLOCK_NO_EXTERNAL_ACTION, NOTES_NO_DELETE_API, " +
                    "PERSONAL_DATA_PERMISSION_REQUIRED (no ADB and the contacts/SMS/call-log/media runtime permission is not granted). " +
                    "unavailable_tool_hints gives one sentence per reason code. " +
                    "VENDOR_API_ABSENT means this device has no such vendor data source (not a missing permission); " +
                    "CLOCK_NO_EXTERNAL_ACTION means the clock only accepts the standard SET_ALARM intent (create/disable/snooze); changing the time or deleting an alarm is protected by the clock app's signature permission and is not open to third-party apps or adb; " +
                    "NOTES_NO_DELETE_API means the user must delete the note manually. " +
                    "Trust this tool; do not run commands, read system properties or open settings pages to verify.",
            ),
        )
    }

    fun appendTo(
        tools: JSONArray,
        directTools: Boolean,
        sensitiveReadTools: Boolean,
        sensitiveActionTools: Boolean,
    ) {
        appendConsolidatedTools(
            tools = tools,
            directTools = directTools,
            sensitiveReadTools = sensitiveReadTools,
            sensitiveActionTools = sensitiveActionTools,
        )
        if (directTools) appendLocalDirectTools(tools)
        if (sensitiveReadTools) {
            appendLocalSensitiveReadTools(tools)
            AgentPersonalSearchToolCatalog.appendTo(tools)
        }
        if (sensitiveActionTools) appendLocalSensitiveActionTools(tools)
    }

    /** 本地扩展的闹钟直达动作：上游归并表未收录，继续按旧风险组单独公开。 */
    private fun appendLocalDirectTools(tools: JSONArray) {
        tools
            .put(
                emptyFunction(
                    "dismiss_alarm",
                    "Dismiss the alarm ringing right now (standard action DISMISS_ALARM, handled by the system clock page); do not use the GUI. " +
                        "This device's clock implements it as delete-by-enabled-state: with a single enabled alarm it deletes that one (whether or not it is ringing); " +
                        "with several it only opens the clock page for the user to choose, since the parameters cannot say which one. " +
                        "ok=true only means the clock page accepted the request; check with list_alarms whether it still exists and tell the user honestly if it was deleted.",
                ),
            )
            .put(
                emptyFunction(
                    "snooze_alarm",
                    "Snooze the alarm ringing right now (standard action SNOOZE_ALARM, handled by the system clock page); do not use the GUI. " +
                        "The snooze duration comes from the clock app's own settings and is unreadable here; with no alarm ringing this has no effect.",
                ),
            )
    }

    /** 本地扩展的 Wi‑Fi 扫描：上游归并表未收录，仍作为敏感只读工具单独公开。 */
    private fun appendLocalSensitiveReadTools(tools: JSONArray) {
        tools
            .put(
                function(
                    "scan_wifi",
                    "Scan nearby Wi‑Fi networks; returns name, signal strength, band, security and whether saved. Read-only: it does not connect or change settings; fresh=false means the result may come from the previous scan. When the saved list is unreadable the saved field is omitted, which does not mean the network was never saved; WIFI_SCAN_UNRECOGNIZED means the system produced output we cannot parse, not that no networks are nearby. " +
                        "Results are sorted by signal strength descending, one page at a time: with has_more=true continue with offset=next_offset. Paging is based on this scan (pagination_consistency=live_scan); if pagination triggers another scan the two pages may come from different network batches; pass refresh=false for stable paging. Results are not written to the persistent session.",
                    properties(
                        "limit" to integer("Max returned, default 20", 1, 50),
                        "offset" to integer("Rows to skip after sorting by signal strength, for paging, default 0", 0, 10000),
                        "refresh" to boolean("Trigger a new scan, default true"),
                    ),
                ),
            )
    }

    /** 本地扩展的 Wi‑Fi 连接/删除与短信发送：上游归并表未收录，仍按敏感动作单独公开。 */
    private fun appendLocalSensitiveActionTools(tools: JSONArray) {
        tools
            .put(
                function(
                    "connect_wifi",
                    "Connect to the given Wi‑Fi and wait for confirmation. The password may only come from what the user explicitly provided or a saved password read via wifi_credentials; never guess. The password never enters the persistent session. Switching networks briefly drops the current connection.",
                    properties(
                        "ssid" to string("Exact Wi‑Fi name", 64),
                        "security" to enumString("Security type", "open", "owe", "wpa2", "wpa3", "wep"),
                        "password" to string("Network password; not needed for open/owe", 64),
                        "hidden" to boolean("Whether it is a hidden network, default false"),
                    ),
                    "ssid", "security",
                ),
            )
            .put(
                function(
                    "forget_wifi",
                    "Remove the given network from the system's saved Wi‑Fi and verify it is really gone. Deletion also disconnects that network; do not delete the network currently in use unless the user explicitly asks. WIFI_NETWORKS_UNREADABLE means the saved list was unreadable this time and nothing changed — not that the network is absent; WIFI_FORGET_UNCONFIRMED means the delete was submitted but the recheck was unreadable — not that it was deleted.",
                    properties("ssid" to string("Exact Wi‑Fi name", 64)),
                    "ssid",
                ),
            )
            .put(
                function(
                    "send_sms",
                    "Send one SMS directly. Use only when the user explicitly gives both recipient and text; sending is externally visible and cannot be undone. submitted only means it was handed to the system with no delivery receipt; do not send it again.",
                    properties(
                        "to" to string("Recipient phone number", 40),
                        "text" to string("Message text, up to 1000 chars", 1000),
                    ),
                    "to", "text",
                ),
            )
    }

    private fun appendConsolidatedTools(
        tools: JSONArray,
        directTools: Boolean,
        sensitiveReadTools: Boolean,
        sensitiveActionTools: Boolean,
    ) {
        fun isRiskAllowed(group: ToolRiskGroup): Boolean = when (group) {
            ToolRiskGroup.DIRECT -> directTools
            ToolRiskGroup.SENSITIVE_READ -> sensitiveReadTools
            ToolRiskGroup.SENSITIVE_ACTION -> sensitiveActionTools
        }
        listOf(
            deviceInfoSchema(),
            deviceControlSchema(),
            calendarSchema(),
            alarmSchema(),
            noteSchema(),
            personalSearchSchema(),
            personalActivitySchema(),
            readCredentialsSchema(),
        ).forEach { schema ->
            AgentConsolidatedTools.filterTool(schema) { member ->
                isRiskAllowed(member.riskGroup)
            }?.let(tools::put)
        }
    }

    private fun deviceInfoSchema(): JSONObject = strictFunction(
        name = AgentConsolidatedTools.DEVICE_INFO.name,
        description = "读取设备状态、网络、应用详情、硬件开关、显示/声音、进程排行、系统设置或系统日志。" +
            "按 target 选择查询项并只传对应参数：app 传 package_name，只支持 Eta 当前 Android 用户、不跨工作资料，" +
            "first_install_time_ms_local/last_update_time_ms_local 已是设备时区的本地时间列，报安装或更新时间用这些列，不要换算原始毫秒；" +
            "network 只读当前联网与基础 Wi‑Fi 信息，绝不返回已保存密码；switch 传 switch_target；" +
            "setting 传 namespace+key；top_memory/top_storage 可传 limit/offset，结果是排好序的一页，" +
            "has_more=true 时用 offset=next_offset 续读，不要提前断言只有这些；进程和应用占用会变化，不同页不是同一张快照；" +
            "logcat 需要特权执行身份，可传过滤与采样参数，返回的是时间窗内最新的一页匹配，has_more=true 时用 offset_lines=next_offset_lines 续读；" +
            "用 exclude_tags/exclude_pids 排除高频来源（如输入法），stats=true 同时返回各缓冲区容量与占用；" +
            "scan_start/end、scan_limited、excluded_lines、complete_within_scan 说明这次采样覆盖范围，未命中不代表更早的记录不存在；" +
            "日志不按 Android 用户隔离。",
        properties = properties(
            "target" to enumString(
                "查询项：status 电池/内存/存储/系统；network 联网与当前 Wi‑Fi（不含密码）；app 指定应用版本/权限；" +
                    "flashlight 手电筒；display 亮度/旋转/息屏；sound 音量/响铃/勿扰；switch 系统开关；" +
                    "hotspot 个人热点；top_memory 内存排行；top_storage 存储排行；setting 读 Android Settings；logcat 读系统日志。",
                *AgentConsolidatedTools.DEVICE_INFO.selectors.toTypedArray(),
            ),
            "package_name" to string("target=app 时的精确 Android 包名", 255),
            "permission_offset" to integer("target=app 时请求权限列表起始索引，默认 0", 0, Int.MAX_VALUE),
            "permission_limit" to integer("target=app 时最多返回权限数量，默认 100", 1, 200),
            "switch_target" to JSONObject()
                .put("type", "string")
                .put("enum", JSONArray(SystemStateControls.targets))
                .put("description", "target=switch 时要查询的系统开关"),
            "limit" to integer("target=top_memory/top_storage 时最多返回数量，默认 10", 1, 30),
            "offset" to integer("target=top_memory/top_storage 分页起点，默认 0；有下一页时传上一页的 next_offset", 0, 10_000),
            "namespace" to enumString("target=setting 时的设置命名空间", "system", "secure", "global"),
            "key" to string("target=setting 时的精确设置键", 200),
            "user_id" to userId(),
            "query" to string("target=logcat 时的可选过滤文本", 200),
            "max_lines" to integer("target=logcat 时最多返回匹配行数，默认 200；另有总字符上限", 1, 500),
            "scan_lines" to integer("target=logcat 时最多采集的最近日志行数，默认 2000；调大可以回溯更远（最大 50000）", 1, 50_000),
            "offset_lines" to integer(
                "target=logcat 时分页跳过最近的匹配行数，默认 0；续读时传上一页的 next_offset_lines",
                0,
                Int.MAX_VALUE,
            ),
            "pid" to integer("target=logcat 时仅采集此进程 PID", 1, Int.MAX_VALUE),
            "uid" to integer("target=logcat 时仅采集此应用 UID（应用信息里的 uid）", 1, Int.MAX_VALUE),
            "tag" to string("target=logcat 时的精确日志 tag", 100)
                .put("pattern", "^[A-Za-z0-9_.-]{1,100}$"),
            "level" to enumString("target=logcat 时的最低日志级别，默认 V", "V", "D", "I", "W", "E", "F"),
            "buffer" to enumString("target=logcat 时的日志缓冲区，默认 default", "main", "system", "crash", "events", "radio", "all", "default"),
            "since" to string("target=logcat 时的起始时间，本机写法如 ${DeviceLocalTime.EXAMPLE}；也接受带时区偏移的 ISO 8601", 64),
            "exclude_tags" to string("target=logcat 时要排除的 tag（逗号分隔，最多 8 个），例如高频输入法日志", 500),
            "exclude_pids" to string("target=logcat 时要排除的 PID（逗号分隔，最多 8 个）", 200),
            "stats" to boolean("target=logcat 时同时返回各缓冲区容量与占用（logcat -g）"),
        ),
        "target",
    )

    private fun deviceControlSchema(): JSONObject = strictFunction(
        name = AgentConsolidatedTools.DEVICE_CONTROL.name,
        description = "直接控制设备音量、媒体、手电筒、亮度、息屏、响铃、勿扰、热点、系统开关、系统设置或应用状态（停止/冻结/解冻/暂停/后台限制），无需 GUI。" +
            "多数修改会读回验证；返回 verified=false 或 unconfirmed 时先查状态，不要直接重放。" +
            "action=app_state 时：Only verified=true confirms the target state; never cross users or work profiles. " +
            "state_field names the field read back: force_stop/freeze/unfreeze→stopped/enabled, suspend/unsuspend→suspended, " +
            "restrict_background/allow_background→background_mode (values ignore/allow/default). " +
            "Preinstalled system apps do not support freeze or suspend: the system rejects that action under the current identity and repeating it changes nothing; use force_stop to stop and restrict_background to limit background activity. " +
            "When the stopped flag is unchanged after stopping, the result carries process evidence: process_killed/killed_pid/killed_at record that the process ended, " +
            "running_pids is the current process list (null when the read failed, which does not mean there are no processes); " +
            "code=PROCESS_KILLED_THEN_RESTARTED means a resident service or binding restarted it after it ended, and repeating the stop changes nothing. " +
            "With no processes and stopped unchanged, vivo_stopped gives the vendor stop record: " +
            "true=this device records the app as stopped and this stop took effect; false=neither record shows this stop and the system gives no reason; null=this read failed. " +
            "Never infer reasons the system did not provide for any of the three values. When reporting to the user, use the message sentence in the result and add only field values present in the same result.",
        properties = properties(
            "action" to enumString(
                "控制动作：volume 音量(stream+percent)；media 媒体(media_action)；flashlight 手电筒(enabled)；" +
                    "brightness 亮度(percent)；screen_timeout 息屏秒数(seconds)；sound_mode 响铃(mode)；" +
                    "dnd 勿扰(mode)；hotspot 个人热点(enabled)；switch 系统开关(target+enabled)；" +
                    "setting 改 Android Settings(namespace+key+value)；app_state 停/冻/解冻/暂停/后台限制应用(package_name+app_action)。",
                *AgentConsolidatedTools.DEVICE_CONTROL.selectors.toTypedArray(),
            ),
            "stream" to enumString("action=volume 时的音量通道", "media", "alarm", "ring", "notification", "voice_call", "system"),
            "percent" to integer("action=volume/brightness 时的 0 到 100 百分比", 0, 100),
            "media_action" to enumString("action=media 时的媒体动作", "play", "pause", "play_pause", "next", "previous", "stop"),
            "enabled" to boolean("action=flashlight/hotspot/switch 时 true 开启、false 关闭"),
            "seconds" to integer("action=screen_timeout 时的自动息屏秒数", 15, 1800),
            "mode" to string("action=sound_mode 为 normal/silent/vibrate；action=dnd 为 off/priority/alarms/silent", 32),
            "target" to JSONObject()
                .put("type", "string")
                .put("enum", JSONArray(SystemStateControls.targets))
                .put("description", "action=switch 时的系统开关目标"),
            "namespace" to enumString("action=setting 时的设置命名空间", "system", "secure", "global"),
            "key" to string("action=setting 时的精确设置键", 200),
            "value" to string("action=setting 时的新值", 2_000),
            "package_name" to string("action=app_state 时的精确 Android 包名", 255),
            "app_action" to enumString(
                "action=app_state 时的应用状态动作：force_stop 强制停止；freeze/unfreeze 冻结/解冻；" +
                    "suspend/unsuspend 挂起/恢复；restrict_background/allow_background 限制/允许后台活动",
                "force_stop", "freeze", "unfreeze", "suspend", "unsuspend", "restrict_background", "allow_background",
            ),
            "user_id" to userId(),
        ),
        "action",
    )

    private fun calendarSchema(): JSONObject {
        val batchItemSchema = JSONObject()
            .put("type", "object")
            .put(
                "properties",
                properties(
                    "title" to string("日程标题", 200),
                    "start_time" to string("带偏移 ISO 8601 起始时间，如 ${DeviceLocalTime.EXAMPLE}", 64),
                    "end_time" to string("带偏移 ISO 8601 结束时间，如 ${DeviceLocalTime.EXAMPLE}", 64),
                    "timezone" to string("IANA 时区，如 Asia/Shanghai", 80),
                    "all_day" to boolean("是否全天事件"),
                    "location" to string("地点", 500),
                    "description" to string("说明", 8_000),
                    "reminder_minutes" to JSONObject()
                        .put("type", "array")
                        .put("items", integer("提前提醒分钟数", 0, 40_320))
                        .put("maxItems", 5)
                        .put("description", "提前提醒分钟数列表"),
                ),
            )
            .put("required", JSONArray(listOf("title", "start_time", "end_time")))
            .put("additionalProperties", false)
        return strictFunction(
            name = AgentConsolidatedTools.CALENDAR.name,
            description = "直接管理本机实时日历，不用 GUI。创建/修改/删除须使用实时接口返回的真实 calendar_id/event_id，" +
                "不得使用历史索引 ref；结果未确认或超时时先查询，不要重复创建。" +
                "search 必须同时传 start_time/end_time（窗口最多 366 天）才返回窗口内实例（result_shape=instances）；" +
                "不传窗口返回原始事件定义（result_shape=event_definitions），其中 repeating=true 只是重复系列，" +
                "dtstart 仅是系列首次开始，不能据此断言当天唯一或别的日期没有安排；要查某段时间就带上窗口再查一次（to query a specific period, search again with a window）。" +
                "各行的 dtstart_local/dtend_local（实例为 begin_local/end_local）已换算到设备时区，" +
                "报时间用这些本地列，不要自行换算原始毫秒；全天事件给日期，结束日期已折回实际覆盖的最后一天。",
            properties = properties(
                "action" to enumString(
                    "动作：list_calendars 列出可写日历；search 检索日程（时间窗口须同时传 start_time/end_time，最多 366 天）；" +
                        "read 按 event_id 读详情；create 创建单条（全天事件用 UTC 零点与排他结束零点）；" +
                        "batch_create 批量创建（最多 30 条）；update 修改单条（改时间须同时传起止时间，不修改重复事件）；" +
                        "delete 删除（重复事件须传 scope=series）。",
                    *AgentConsolidatedTools.CALENDAR.selectors.toTypedArray(),
                ),
                "calendar_id" to string("create/batch_create 可写日历 ID；仅一个日历时可省略", 19),
                "event_id" to string("read/update/delete 时的原始日程 ID", 36),
                "title" to string("create(必填)/update 时的日程标题", 200),
                "start_time" to string("带偏移 ISO 8601 起始时间，如 ${DeviceLocalTime.EXAMPLE}（search 窗口或 create/update）", 64),
                "end_time" to string("带偏移 ISO 8601 结束时间，如 ${DeviceLocalTime.EXAMPLE}（search 窗口或 create/update）", 64),
                "timezone" to string("IANA 时区，如 Asia/Shanghai", 80),
                "all_day" to boolean("是否全天事件"),
                "location" to string("地点", 500),
                "description" to string("说明", 8_000),
                "reminder_minutes" to JSONObject()
                    .put("type", "array")
                    .put("items", integer("提前提醒分钟数", 0, 40_320))
                    .put("maxItems", 5)
                    .put("description", "create/update 提前提醒分钟数列表"),
                "events" to JSONObject()
                    .put("type", "array")
                    .put("minItems", 1)
                    .put("maxItems", 30)
                    .put("items", batchItemSchema)
                    .put("description", "batch_create 时的日程列表（最多 30 条）"),
                "scope" to enumString("delete 时的删除范围；重复事件须为 series", "event", "series"),
                "query" to string("search 时的可选关键词", 200),
                "limit" to integer("search 最多返回条数", 1, 30),
                "offset" to integer("search 分页起点", 0, 10_000),
                "sort" to enumString("search 排序方式", "newest", "oldest"),
            ),
            "action",
        )
    }

    private fun alarmSchema(): JSONObject = strictFunction(
        name = AgentConsolidatedTools.ALARM.name,
        description = "直接管理时钟闹钟与计时器，不用 GUI。涉及相对时间时先调 get_current_context 换算本地时间；" +
            "修改/开关/删除须先通过 list_alarms 获取精确 alarm_id，不按模糊时间匹配；系统不接受直达创建时可能只打开时钟页面。" +
            "create_alarm 使用系统时钟标准 action 并读回校验：verification/verified 中 registry_row_added 表示闹钟注册表已写入该行（写后读已验证），" +
            "可直接报告已设置；not_seen 表示请求已被接受但未能验证，须用 list_alarms 确认后再报告，别在未验证时声称成功，也不要重复设置；" +
            "registry_unreachable 表示没有可用的特权通道做写后读；CLOCK_UNAVAILABLE 表示本机没有时钟页处理该 action，不是请求格式错误。" +
            "系统拒绝直达操作时可能只打开时钟页。" +
            "create_timer 的 duration_seconds 必须在 1 到 86400；verified=false 只表示时钟应用接受了请求，" +
            "本机没有可读计时器列表，须在时钟应用界面确认且不要重复设置。" +
            "list_alarms 读取原始 alarm ID、时间、重复规则与开关，可按 enabled/query/hour/minute 过滤并分页；" +
            "结果按下次触发时间由近到远排序，has_more=true 时用 offset=next_offset 续读；" +
            "时间读 hour 与 minute/minutes，系统注册表通道还给出设备本地时区的 next_fire，" +
            "但厂商时钟库（如 ColorOS）的 alarmtime 是当天从 00:00 起的毫秒偏移（milliseconds since 00:00 that day），" +
            "not an epoch instant，按时间戳换算只会得到荒谬的 1970 年。" +
            "list_timers 读取运行或暂停中的计时器；当前实现只支持 ColorOS 时钟库，其他厂商（如 vivo/OriginOS）不可读并返回 CLOCK_DATA_UNAVAILABLE，不要重试；" +
            "has_more=true 时用 offset=next_offset 续读；duration/remain_time/pause_remain_time 是 millisecond durations，不是时刻；" +
            "alert_time、start_time、first_start_time 的单位在真机上 not verified on real devices，" +
            "do not convert them as epoch times，剩余时间请读 remain_time。",
        properties = properties(
            "action" to enumString(
                "动作：list_alarms 查看闹钟列表；list_timers 查看运行/暂停中的计时器；" +
                    "create_alarm 新建闹钟(hour+minute)；create_timer 新建计时器(duration_seconds)；" +
                    "update_time 改时(alarm_id+hour+minute)；set_enabled 开关(alarm_id+enabled)；delete 删除(alarm_id)。",
                *AgentConsolidatedTools.ALARM.selectors.toTypedArray(),
            ),
            "alarm_id" to string("update_time/set_enabled/delete 时的原始闹钟 ID", 36),
            "hour" to integer("本地小时 0–23（create_alarm/update_time 必填，list_alarms 可选筛选）", 0, 23),
            "minute" to integer("分钟 0–59（create_alarm/update_time 必填，list_alarms 可选筛选）", 0, 59),
            "label" to string("create_alarm/create_timer 时的标签，最多 100 字", 100),
            "repeat_days" to stringArray(
                "create_alarm 重复星期；省略表示仅下一次",
                "mon", "tue", "wed", "thu", "fri", "sat", "sun",
            ),
            "vibrate" to boolean("create_alarm 是否振动，默认 true"),
            "duration_seconds" to integer("create_timer 计时秒数，1 到 86400", 1, 86_400),
            "enabled" to boolean("set_enabled 目标开关状态"),
            "enabled_only" to boolean("list_alarms 是否只返回已启用闹钟，默认 true"),
            "query" to string("list_alarms 可选标签关键词", 200),
            "offset" to integer("list_alarms 分页起点", 0, 10_000),
            "limit" to integer("list_alarms/list_timers 最多返回数量，默认 20", 1, 50),
        ),
        "action",
    )

    private fun noteSchema(): JSONObject = strictFunction(
        name = AgentConsolidatedTools.NOTE.name,
        description = "管理 ColorOS 系统便签。search 优先原始来源，不可读时回退历史索引（需最新状态传 current_only=true）；" +
            "search 分页结果 has_more=true 时用 offset=next_offset 续读。" +
            "read 按原始 note_id UUID 读正文，正文较长时分页返回，用结果里的 content_next_offset 传给同一 note_id 的 offset 续读；" +
            "read/delete 须使用原始 note_id UUID，不得使用历史索引 ref；create 未确认时勿重复创建；delete 为移入回收站。",
        properties = properties(
            "action" to enumString(
                "动作：search 检索便签；read 按 note_id 读正文；create 创建便签(content)；delete 按 note_id 移入回收站。",
                *AgentConsolidatedTools.NOTE.selectors.toTypedArray(),
            ),
            "note_id" to string("read/delete 时的原始便签 UUID", 36),
            "title" to string("create 时的可选标题", 200),
            "content" to string("create 时的便签正文", 20_000),
            "query" to string("search 时的可选关键词", 200),
            "start_time" to string("search 包含的起始时间，如 ${DeviceLocalTime.EXAMPLE}；也接受带偏移的 ISO 8601", 64),
            "end_time" to string("search 不包含的结束时间，如 ${DeviceLocalTime.EXAMPLE}；也接受带偏移的 ISO 8601", 64),
            "limit" to integer("search 最多返回条数", 1, 30),
            "offset" to integer("search 分页起点，或 read 正文续读起点（用结果里的 content_next_offset / next_offset）", 0, 10_000),
            "sort" to enumString("search 排序方式", "newest", "oldest"),
            "current_only" to boolean("search 时仅使用当前原始便签来源，不回退历史索引"),
        ),
        "action",
    )

    private fun personalSearchSchema(): JSONObject = strictFunction(
        name = AgentConsolidatedTools.PERSONAL_SEARCH.name,
        description = "检索手机多源个人数据（按 source 选择数据源）。通知类：notification_history 查近 7 天全部通知历史" +
            "（含已划掉，了解近期消息优先），active_notifications 仅查此刻状态栏残留；" +
            "通知行里的 posted_at_local 已是设备本地时间，报时间用它，不要换算 posted_at 毫秒。" +
            "历史索引源返回 ref 可传给 read_personal_item 读详情；不读取 Agent 的 MEMORY.md（用 memory_get），日程和便签请用 calendar/note。" +
            "分页：支持分页的来源在 has_more=true 时用 offset=next_offset 续读，不要只凭第一页断言没有更多；" +
            "search_qq_chat_images/search_wechat_chat_images 只在当前页按路径过滤 query，一页可能少于 limit 行。" +
            "contacts 返回姓名与 lookup URI；call_history 每行含 type_label（incoming/outgoing/missed/rejected/blocked）与 date_local，" +
            "用这两列判断方向和时间，不要解释数字 type 或换算 date 毫秒；messages 是敏感短信正文。" +
            "media 检索相册图片元数据与 content URI，不读取图片内容，match=content 使用系统内容索引（仅部分厂商提供），" +
            "没有时回退文件名匹配并置 content_index=unavailable，此时不得声称知道图片内容；" +
            "files 检索共享存储文档与下载，同等 content 回退规则，绝不遍历其他应用私有目录。" +
            "downloads 返回的每行含 date_local（设备本地时间）与 _size（字节），报时间用 date_local，不要换算 date_modified 秒，" +
            "且看不到下载进度与状态。" +
            "notes 优先原始便签来源，不可读时返回明确标记的历史索引，current_only=true 只要最新状态。" +
            "coloros_recordings/recording_summaries 读取 ColorOS 录音器注册表/转写摘要，其他厂商未启用；recording_summaries 仅在录音器生成摘要后可用。" +
            "system_memories 是系统记忆历史索引、摘要与原文，不读 Agent 自己的 MEMORY.md；saved_places 分页续读；" +
            "personal_orders 识别外卖/购物/快递/票券/旅行订单，system_memory 与 notification_history 两个来源各有自己的分页游标，" +
            "续读要用对应来源的游标，通知来源按通知流关键词扫描，其游标计的是已扫描通知数。" +
            "qq_chat_images/wechat_chat_images 仅在对应应用已安装且缓存仍存在时可用，返回时间/大小/类型/私有路径。" +
            "clipboard_history 读取输入法自己保存的剪贴板库（目前是搜狗输入法的 clipboard_db），" +
            "not the system clipboard；本机 vivo 系统剪贴板没有历史接口，读取失败 does not mean there is no history，" +
            "不要据此说用户没有剪贴板历史。" +
            "时间筛选：start_time/end_time 仅对有时间字段的来源有效；recording_summaries 没有可靠时间字段，" +
            "传入会返回 TIME_FILTER_UNSUPPORTED。" +
            "带时间的结果优先用各行 _local 本地时间列报时间，不要自行换算原始毫秒/秒。",
        properties = properties(
            "source" to enumString(
                "数据源：notification_history 近7天通知历史；active_notifications 当前状态栏通知；messages 短信；contacts 联系人；" +
                    "call_history 通话；media 相册图片（match=content 按图意查历史，不读图片本身）；audio 音频；recordings 媒体库录音；" +
                    "files 共享文件（match=content 查内容索引）；downloads 下载；clipboard_history 剪贴板；" +
                    "qq_chat_images/wechat_chat_images 聊天图片缓存；coloros_recordings/recording_summaries ColorOS 录音与转写摘要；" +
                    "system_memories 小布记忆；saved_places 收藏地点；personal_orders 订单（外卖/快递/票券）；" +
                    "bills 账单；todos/calendar_todos 待办；memory_collections 记忆合集；daily_events 生活事件；flights/hotels/trains 行程预订。",
                *AgentConsolidatedTools.PERSONAL_SEARCH.selectors.toTypedArray(),
            ),
            "query" to string("可选关键词", 200),
            "package_name" to string("notification_history/active_notifications 时的可选精确包名过滤", 255),
            "max_age_hours" to integer("notification_history 回溯小时数，默认 24", 1, 168),
            "start_time" to string("包含的起始时间，本机写法如 ${DeviceLocalTime.EXAMPLE}；也接受带偏移的 ISO 8601（仅适用于有时间字段的来源）", 64),
            "end_time" to string("不包含的结束时间，本机写法如 ${DeviceLocalTime.EXAMPLE}；也接受带偏移的 ISO 8601（仅适用于有时间字段的来源）", 64),
            "limit" to integer("最多返回条数，默认 10（不同来源可能按自身实现收紧上限）", 1, 30),
            "offset" to integer("分页起点，默认 0；支持分页的来源用上一页的 next_offset 续读", 0, 10_000),
            "sort" to enumString("排序方式（支持排序的来源，默认 newest）", "newest", "oldest"),
            "match" to enumString("media/files 时 name 查当前文件名，content 查历史内容索引", "name", "content"),
        ),
        "source",
    )

    private fun personalActivitySchema(): JSONObject = strictFunction(
        name = AgentConsolidatedTools.PERSONAL_ACTIVITY.name,
        description = "读取手机个人活动统计、健康汇总、最近位置或当前设备环境状态。" +
            "app_usage/recent_apps 分页返回，has_more=true 时用 offset=next_offset 续读，不要提前断言只有这些；" +
            "结果里的 _local 列是设备本地时间，报时间用本地列，不要自行换算毫秒。" +
            "location 只读系统已有最近位置（age_ms/fix_at_local），不会主动唤醒 GPS；" +
            "health 只返回汇总，不返回原始测量序列。",
        properties = properties(
            "kind" to enumString(
                "类型：app_usage 按前台时长汇总应用使用；recent_apps 最近打开应用时间顺序；" +
                    "health 步数/睡眠/运动/心率/体重/血氧汇总；location 系统已有最近位置（不主动唤醒 GPS）；" +
                    "environment 锁屏/勿扰/铃声/音频输出与外接显示器。",
                *AgentConsolidatedTools.PERSONAL_ACTIVITY.selectors.toTypedArray(),
            ),
            "max_age_hours" to integer("app_usage/recent_apps 回溯小时数，默认 24", 1, 168),
            "package_name" to string("recent_apps 可选精确包名过滤", 255),
            "days" to integer("health 汇总最近天数，默认 7", 1, 30),
            "limit" to integer("app_usage/recent_apps 最多返回数量，默认 20", 1, 50),
            "offset" to integer("app_usage/recent_apps 分页起点，默认 0；续读时传上一页的 next_offset", 0, 10_000),
        ),
        "kind",
    )

    private fun readCredentialsSchema(): JSONObject = strictFunction(
        name = AgentConsolidatedTools.READ_CREDENTIALS.name,
        description = "读取设备敏感凭据：最近短信中的 4–8 位验证码（只返回验证码、发送方与时间，不返回完整正文），" +
            "或手机已保存的 Wi‑Fi 名称与密码。" +
            "分页：结果可能超过 limit，has_more=true 时用 offset=next_offset 续读，不要提前断言只有这些；" +
            "短信验证码按最新优先排序，用每行的 timestamp_local 判断新鲜度，不要换算 timestamp_ms；" +
            "Wi‑Fi 密码和原始结果不会写入持久会话。",
        properties = properties(
            "kind" to enumString(
                "类型：sms_code 提取最近短信验证码；wifi 读取已保存 Wi‑Fi 密码。",
                *AgentConsolidatedTools.READ_CREDENTIALS.selectors.toTypedArray(),
            ),
            "max_age_minutes" to integer("kind=sms_code 时检查多少分钟内的短信，默认 10", 1, 1_440),
            "ssid" to string("kind=wifi 时可选精确 Wi‑Fi 名称", 128),
            "limit" to integer("kind=wifi 时最多返回数量，默认 20", 1, 50),
            "offset" to integer("分页起点，默认 0；has_more=true 时传上一页的 next_offset", 0, 10_000),
        ),
        "kind",
    )

    private fun emptyFunction(name: String, description: String): JSONObject =
        AgentToolSchema.function(
            name = name,
            description = description,
            parameters = JSONObject()
                .put("type", "object")
                .put("properties", properties())
                .put("required", JSONArray()),
        )

    private fun function(
        name: String,
        description: String,
        properties: JSONObject,
        vararg required: String,
    ): JSONObject =
        AgentToolSchema.function(
            name = name,
            description = description,
            parameters = JSONObject()
                .put("type", "object")
                .put("properties", properties)
                .also { schema ->
                    if (required.isNotEmpty()) schema.put("required", JSONArray(required.toList()))
                },
        )

    private fun strictFunction(
        name: String,
        description: String,
        properties: JSONObject,
        vararg required: String,
    ): JSONObject =
        AgentToolSchema.function(
            name = name,
            description = description,
            parameters = JSONObject()
                .put("type", "object")
                .put("properties", properties)
                .put("required", JSONArray(required.toList()))
                .put("additionalProperties", false),
        )

    private fun properties(vararg entries: Pair<String, JSONObject>): JSONObject =
        JSONObject().also { target -> entries.forEach { (name, schema) -> target.put(name, schema) } }

    private fun string(description: String, maxLength: Int? = null): JSONObject =
        JSONObject()
            .put("type", "string")
            .put("description", description)
            .also { schema -> maxLength?.let { schema.put("maxLength", it) } }

    private fun boolean(description: String): JSONObject =
        JSONObject().put("type", "boolean").put("description", description)

    private fun userId(): JSONObject =
        integer("Android 用户编号，默认 Eta 所属用户；其他用户或工作资料返回 USER_SCOPE_UNSUPPORTED", 0, Int.MAX_VALUE)

    private fun integer(description: String, minimum: Int, maximum: Int): JSONObject =
        JSONObject()
            .put("type", "integer")
            .put("minimum", minimum)
            .put("maximum", maximum)
            .put("description", description)

    private fun enumString(description: String, vararg values: String): JSONObject =
        string(description).put("enum", JSONArray(values.toList()))

    private fun stringArray(description: String, vararg values: String): JSONObject =
        JSONObject()
            .put("type", "array")
            .put("items", enumString(description, *values))
            .put("uniqueItems", true)
            .put("maxItems", 7)
            .put("description", description)
}
