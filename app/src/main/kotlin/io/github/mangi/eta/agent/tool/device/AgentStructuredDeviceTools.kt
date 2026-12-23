package io.github.mangi.eta.agent.tool.device

import android.app.ActivityManager
import android.app.Notification
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.os.SystemClock
import android.provider.AlarmClock
import android.provider.Settings
import android.view.KeyEvent
import io.github.mangi.eta.agent.context.IndexedPersonalSearch
import io.github.mangi.eta.agent.context.PersonalContextQueryService
import io.github.mangi.eta.agent.context.PersonalSearchTools
import io.github.mangi.eta.agent.context.RootDmpQueryTransport
import io.github.mangi.eta.agent.device.AgentNotificationHistoryService
import io.github.mangi.eta.agent.device.BoundedRootCommandExecutor
import io.github.mangi.eta.agent.device.DeviceToolContract
import io.github.mangi.eta.agent.device.FlashlightController
import io.github.mangi.eta.agent.device.RootAccess
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.phone.HotspotRead
import io.github.mangi.eta.agent.phone.PhoneAppTools
import io.github.mangi.eta.agent.phone.PhoneOperation
import io.github.mangi.eta.agent.phone.PhoneOperationFailure
import io.github.mangi.eta.core.AgentLogger
import io.github.mangi.eta.core.Android17OtpDelay
import io.github.mangi.eta.core.DeviceLocalTime
import io.github.mangi.eta.data.repository.NotificationHistoryRepository
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject
import io.github.mangi.eta.agent.tool.AgentToolCapabilities
import io.github.mangi.eta.agent.tool.chat.ChatImageSearchTools
import io.github.mangi.eta.agent.tool.personal.AgentColorOsMemoryTools
import io.github.mangi.eta.agent.tool.personal.AgentPersonalContextTools
import io.github.mangi.eta.agent.tool.personal.AgentPrivateDatabaseTools
import io.github.mangi.eta.agent.tool.AlarmDumpTools
import io.github.mangi.eta.agent.tool.ClockIntentRouting
import io.github.mangi.eta.agent.tool.Bound
import io.github.mangi.eta.agent.tool.DeviceListPaging

/** 常用设备能力的执行路由；Root 脚本由对应执行器固定生成。 */
internal class AgentStructuredDeviceTools(
    private val context: Context,
    private val logger: AgentLogger,
    private val root: BoundedRootCommandExecutor,
    private val rootAvailable: () -> Boolean = { RootAccess.isGranted },
    private val colorOs: () -> Boolean = { AgentToolCapabilities.isColorOsDevice() },
    private val foregroundAction: (String, () -> JSONObject) -> JSONObject = { _, action -> action() },
    /**
     * 设置里「允许读取敏感设备信息」。默认开着，只为让直接构造本类的旧测试保持原样；
     * 生产入口 `AgentLocalTools` 一定传真实开关。
     */
    private val sensitiveReadEnabled: () -> Boolean = { true },
) {
    private val chatImages = ChatImageSearchTools(root)
    private val colorOsMemoryTools = AgentColorOsMemoryTools(context, root)
    private val personalContextTools = AgentPersonalContextTools(context)
    private val indexedPersonalContext by lazy {
        PersonalContextQueryService(
            RootDmpQueryTransport(root, DeviceToolContract.appUserId(context))
        )
    }
    private val personalSearch by lazy { IndexedPersonalSearch(indexedPersonalContext) }
    private val phoneApps = PhoneAppTools(context, root, rootAvailable, colorOs)
    private val displaySound =
        DisplaySoundControls(context) { root.execute(it, maxOutputBytes = 32 * 1024) }
    private val systemStates =
        SystemStateControls(context, logger) { root.execute(it, maxOutputBytes = 32 * 1024) }
    private val privateDatabaseTools = AgentPrivateDatabaseTools(context, root)
    private val alarmRegistry = AlarmDumpTools(root)
    private val notificationHistorySource = lazy { NotificationHistoryRepository(context) }
    private val notificationHistory by notificationHistorySource
    private val appInspection = AppInspectionTool(context)
    private val stateMutations =
        DeviceStateMutations(context, logger) { root.execute(it, maxOutputBytes = 32 * 1024) }
    // 设备侧已把采集压到 1.9 MB 以内（tail -c），这里给满 2 MB 上限，让字节截断只发生在"最旧那头"。
    private val logcatQuery = LogcatQuery { root.execute(it, maxOutputBytes = 2 * 1024 * 1024) }

    /** 本轮结束时交回通知历史库的连接；本类与下游 personal context 各持一份。 */
    fun close() {
        personalContextTools.close()
        if (notificationHistorySource.isInitialized()) notificationHistorySource.value.close()
    }

    fun execute(name: String, args: JSONObject): AgentModelClient.ToolResult? {
        val canonical = PersonalSearchTools.canonical(name)
        return try {
            personalSearch.execute(canonical, args)?.let { indexed ->
                // 按内容检索只有 ColorOS 那一套系统索引提供。本机没有它时，就地失败会被模型读成
                // "这些图片里没有你要的内容"，而真正能用的按文件名匹配一次都没跑；所以"这台系统没有这个来源"
                // 这类码退回文件名，并如实标注口径。通道没连上（ADB_*）不在退回之列：那时换个答案就是冒充。
                if (canonical in CONTENT_INDEX_SEARCHES && indexed.contentIndexMissing()) {
                    val nameMatched = JSONObject(args.toString()).apply { remove("match") }
                    phoneApps.execute(canonical, nameMatched)?.let { native ->
                        return sensitive(
                            native
                                .put("content_index", "unavailable")
                                .put("fallback_reason", indexed.optString("code"))
                                .put(
                                    "notice",
                                    "本机没有可用的内容索引（${indexed.optString("code")}），" +
                                        "以下按文件名与路径匹配，不代表图片内容或文件正文命中",
                                )
                                .toString(),
                        )
                    }
                }
                return sensitive(indexed.toString())
            }
            phoneApps.execute(canonical, args)?.let { native ->
                // 热点名称与口令是同一份"敏感设备信息"：开关关着时只留开关状态，扣掉这几项。
                if (canonical == "get_hotspot" && !sensitiveReadEnabled()) {
                    HotspotRead.withholdCredentials(native)
                }
                if (
                    canonical == "search_notes" &&
                        !native.optBoolean("ok") &&
                        native.optString("code") in
                            setOf("PERSONAL_DATA_UNAVAILABLE", "PHONE_PROVIDER_UNAVAILABLE", "NOTES_CLI_OFFLINE") &&
                        !PhoneOperation.boolean(args, "current_only", false)
                ) {
                    personalSearch.execute(canonical, args, fallback = true)?.let { indexed ->
                        return sensitive(
                            indexed
                                .put("fallback_reason", native.optString("code"))
                                .put("notice", "原始便签来源暂不可读，返回历史索引，不能据此确认最新状态")
                                .toString()
                        )
                    }
                }
                return sensitive(native.toString())
            }
            personalContextTools.execute(canonical, args)
                ?: privateDatabaseTools.execute(canonical, args)
                ?: chatImages.execute(canonical, args)
                ?: when (canonical) {
                    "get_flashlight" ->
                        sensitive(FlashlightController.get(context).state().toString())
                    "set_flashlight" ->
                        sensitive(
                            FlashlightController.get(context)
                                .set(
                                    PhoneOperation.boolean(args, "enabled"),
                                    DeviceToolContract.appUserId(context),
                                )
                                .toString()
                        )
                    "get_display_state" -> sensitive(displaySound.display().toString())
                    "set_brightness" -> sensitive(displaySound.brightness(args).toString())
                    "set_screen_timeout" -> sensitive(displaySound.timeout(args).toString())
                    "get_sound_state" -> sensitive(displaySound.sound().toString())
                    "set_do_not_disturb" -> sensitive(displaySound.dnd(args).toString())
                    "get_device_state" -> {
                        val target = args.optString("target")
                        if (target in setOf("mobile_data", "night_light")) {
                            // 这两个开关只有特权通道一条读法（SystemStateControls 里都没有对应项），
                            // 而通道根本没起来时 PhoneAppTools 按设计返回 null。裸 `!!` 会把"通道没起来"
                            // 变成一次空指针：模型只看到工具报错，分不清是查询失败还是这个状态就是关闭。
                            val state = phoneApps.execute("get_$target", JSONObject())
                                ?: return sensitive(
                                    PhoneOperation.failure(
                                        "ADB_IDENTITY_REQUIRED",
                                        "本机这个开关的状态只能由特权执行身份（adb 无线调试）读，" +
                                            "而那条通道此刻没有起来；状态未知，不等于关闭。",
                                    )
                                        .put("tool", canonical)
                                        .put("target", target)
                                        .toString(),
                                )
                            return sensitive(state.put("tool", canonical).put("target", target).toString())
                        }
                        val state =
                            if (target in setOf("wifi", "bluetooth"))
                                stateMutations.readDeviceState(target)
                            else systemStates.read(target)
                        sensitive(
                            JSONObject()
                                .put("ok", state != null)
                                .put("target", target)
                                .put("enabled", state ?: JSONObject.NULL)
                                .also {
                                    if (state == null)
                                        it.put("code", "STATE_UNAVAILABLE")
                                            .put("message", "无法确认当前开关状态")
                                }
                                .toString()
                        )
                    }
                    "search_system_memories" -> colorOsMemoryTools.search(args)
                    "search_saved_places" -> colorOsMemoryTools.searchSavedPlaces(args)
                    "search_personal_orders" -> searchPersonalOrders(args)
                    // 标签是他口述的原文（闹钟/计时器都会带 label），网络状态里还含 SSID：
                    // 标成 sensitive 后持久化会话时这条调用的参数与结果都被抹掉，与读侧 list_alarms 同一口径。
                    // 注意这只影响落盘，不影响审批分档（那按工具名查 AgentSensitiveToolPolicy，这里没报名字）。
                    "set_alarm" -> sensitive(setAlarm(args))
                    "set_timer" -> sensitive(setTimer(args))
                    "dismiss_alarm" -> text(alarmAction("dismiss_alarm", AlarmClock.ACTION_DISMISS_ALARM))
                    "snooze_alarm" -> text(alarmAction("snooze_alarm", AlarmClock.ACTION_SNOOZE_ALARM))
                    "inspect_app" -> text(appInspection.inspect(args).toString())
                    "device_status" -> text(deviceStatus())
                    "network_info" -> sensitive(networkInfo(includeSsid = sensitiveReadEnabled()))
                    "top_memory_apps" -> sensitive(topMemoryApps(args))
                    "top_storage_apps" -> sensitive(topStorageApps(args))
                    "media_control" -> text(mediaControl(args))
                    "set_volume" -> text(stateMutations.setVolume(args))
                    "get_setting" -> sensitive(getSetting(args))
                    "recent_notifications" -> sensitive(recentNotifications(args))
                    "read_sms_code" -> sensitive(readSmsCode(args))
                    "get_logcat" -> sensitive(logcatQuery.execute(args).toString())
                    "set_setting" -> sensitive(stateMutations.setSetting(args))
                    "set_device_state" -> {
                        val target = args.optString("target")
                        if (target in setOf("mobile_data", "night_light")) {
                            val result = phoneApps.execute(
                                "set_$target",
                                JSONObject().put("enabled", PhoneOperation.boolean(args, "enabled")),
                            )
                                ?: return sensitive(
                                    // 命令根本没送达特权通道，所以这一次确定什么都没做——
                                    // 说成"可能已执行"会让人重复按，说成成功会让人不去核对。
                                    PhoneOperation.failure(
                                        "ADB_IDENTITY_REQUIRED",
                                        "本机这个开关只能由特权执行身份（adb 无线调试）设置，" +
                                            "而那条通道此刻没有起来，这次没有执行任何操作。",
                                    )
                                        .put("tool", canonical)
                                        .put("target", target)
                                        .put("verified", false)
                                        .toString(),
                                )
                            sensitive(result.toString())
                        } else text(stateMutations.setDeviceState(args))
                    }
                    "app_state_control" -> text(stateMutations.appStateControl(args))
                    else -> null
                }
        } catch (failure: PhoneOperationFailure) {
            sensitive(PhoneOperation.failure(failure.code, failure.message ?: "参数无效").toString())
        }
    }

    /**
     * 用 adb 身份读当前剪贴板（2026-10-29 实测：调用方包名报 com.android.shell 才拿得到内容）。
     *
     * 只在系统真的给出结论时返回结果；通道没连上、被系统拒绝、服务缺失一律返回 null，
     * 让调用方继续走 App 身份/无障碍那条老路——加这条路不许削掉原来的兜底。
     */
    fun clipboardRead(args: JSONObject): JSONObject? =
        runCatching { phoneApps.execute("clipboard_read", args) }
            .getOrNull()
            ?.takeIf { it.optBoolean("ok") }

    private fun searchPersonalOrders(args: JSONObject): AgentModelClient.ToolResult {
        // 两路来源各有各的游标，同一组 limit/offset 分别作用于它们；参数错了先拒，别先花掉一次特权查询。
        DeviceListPaging.rejectOutOfRange(
            args,
            Bound("limit", 1, ORDERS_MAX_LIMIT),
            Bound("offset", 0, DeviceListPaging.MAX_OFFSET),
        )?.let {
            return sensitive(
                error("INVALID_ARGUMENT", "$it；system_memory 与 notification_history 各按自己的 next_offset 续读"),
            )
        }
        if (args.has("sort") && args.optString("sort") !in setOf("newest", "oldest")) {
            return sensitive(error("INVALID_ARGUMENT", "sort 只能是 newest 或 oldest；不填默认 newest"))
        }
        val window = DeviceListPaging.window(args, defaultLimit = 10, maxLimit = ORDERS_MAX_LIMIT)
        val query = args.optString("query").trim()
        val memoryResult =
            if (!rootAvailable()) {
                JSONObject()
                    .put("ok", false)
                    .put("code", "ADB_IDENTITY_REQUIRED")
                    .put("message", "系统记忆来源需要特权执行身份（本机为 adb），当前未开启；仍可查询已授权的通知历史")
            } else if (!colorOs()) {
                JSONObject()
                    .put("ok", false)
                    .put("code", "DEVICE_UNSUPPORTED")
                    .put("message", "此设备不支持系统记忆来源；仍可查询已授权的通知历史")
            } else
                runCatching {
                    JSONObject(colorOsMemoryTools.searchOrders(args).content)
                }
                    .getOrElse {
                        JSONObject().put("ok", false).put("code", "COLOROS_MEMORY_QUERY_FAILED")
                    }
        val notificationResult = orderNotifications(query, window, args.has("sort"))
        return AgentModelClient.ToolResult(
            content =
                JSONObject()
                    .put("ok", memoryResult.optBoolean("ok") || notificationResult.optBoolean("ok"))
                    .put("tool", "search_personal_orders")
                    .put("system_memory", memoryResult)
                    .put("notification_history", notificationResult)
                    .toString(),
            sensitive = true,
        )
    }

    /**
     * 通知这一路是"在通知流里挑订单"，所以游标必须落在**原始通知**上：
     * `next_offset` 是已经扫描过的通知条数，不是返回的订单条数——按订单条数算会把夹在中间的订单漏掉。
     * 一页扫到 [ORDER_SCAN_MAX_ROWS] 还没凑够时停下并标 `scan_limited`，别让一次调用把整段历史翻完。
     */
    private fun orderNotifications(
        query: String,
        window: DeviceListPaging.Window,
        sortGiven: Boolean,
    ): JSONObject {
        if (!AgentNotificationHistoryService.isEnabled(context)) {
            return JSONObject()
                .put("ok", false)
                .put("code", "NOTIFICATION_HISTORY_ACCESS_REQUIRED")
                .put("message", "授予通知使用权后可从新通知中识别订单状态")
        }
        return runCatching {
            val matches = JSONArray()
            var scanOffset = window.offset
            var scanned = 0
            var hasMore = false
            var scanLimited = false
            var lastRaw = JSONObject()
            while (matches.length() < window.limit) {
                val raw =
                    JSONObject(
                        notificationHistory.search(
                            query = query,
                            packageName = "",
                            maxAgeHours = ORDER_LOOKBACK_HOURS,
                            limit = ORDER_SCAN_PAGE,
                            offset = scanOffset,
                        )
                    )
                // 来源自己报错时要原样交回去（比如 17 的提示/参数错误），不能折成"没有订单"。
                if (!raw.optBoolean("ok")) return@runCatching raw
                lastRaw = raw
                val items = raw.optJSONArray("items") ?: JSONArray()
                // 空页就到此为止：否则 consumed 不前进，循环会原地打转。
                if (items.length() == 0) {
                    hasMore = false
                    break
                }
                var consumed = 0
                while (consumed < items.length() && matches.length() < window.limit) {
                    val item = items.getJSONObject(consumed)
                    consumed++
                    scanned++
                    if (query.isNotBlank() || isOrderNotification(item)) matches.put(item)
                }
                scanOffset += consumed
                hasMore = consumed < items.length() || raw.optBoolean("has_more")
                if (matches.length() >= window.limit) break
                if (!hasMore) break
                if (scanned >= ORDER_SCAN_MAX_ROWS) {
                    hasMore = true
                    scanLimited = true
                    break
                }
            }
            JSONObject()
                .put("ok", true)
                .put("source", "notification_listener")
                .put("items", matches)
                .put("count", matches.length())
                .put("offset", window.offset)
                .put("scanned", scanned)
                .put("has_more", hasMore)
                .put("truncated", hasMore)
                .apply {
                    if (hasMore && scanOffset <= DeviceListPaging.MAX_OFFSET) put("next_offset", scanOffset)
                }
                .apply { if (scanLimited) put("scan_limited", true) }
                .apply { if (sortGiven) put("sort_applied", false) }
                .apply {
                    val notices = mutableListOf<String>()
                    lastRaw.optString("notice").takeIf(String::isNotBlank)?.let(notices::add)
                    if (scanned > matches.length()) {
                        notices += "本页扫描了 $scanned 条通知、留下 ${matches.length()} 条订单；" +
                            "next_offset 是已扫描的通知条数"
                    }
                    if (scanLimited) {
                        notices += "这一页只扫描了最近 $ORDER_SCAN_MAX_ROWS 条通知，订单可能还在后面；用 next_offset 继续"
                    }
                    if (sortGiven) notices += "通知历史固定按时间从新到旧，sort 只作用于 system_memory"
                    if (notices.isNotEmpty()) put("notice", notices.joinToString("；"))
                }
        }
            .getOrElse {
                JSONObject()
                    .put("ok", false)
                    .put("code", "NOTIFICATION_HISTORY_QUERY_FAILED")
            }
    }

    private fun isOrderNotification(item: JSONObject): Boolean {
        val text = listOf("title", "text", "sub_text").joinToString(" ") { item.optString(it) }
        return ORDER_KEYWORDS.any(text::contains)
    }

    private fun setAlarm(args: JSONObject): String {
        val hour = args.getInt("hour")
        val minute = args.getInt("minute")
        val intent =
            Intent(AlarmClock.ACTION_SET_ALARM)
                .putExtra(AlarmClock.EXTRA_HOUR, hour)
                .putExtra(AlarmClock.EXTRA_MINUTES, minute)
                .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                .putExtra(AlarmClock.EXTRA_VIBRATE, args.optBoolean("vibrate", true))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        args.optString("label").trim().takeIf(String::isNotBlank)?.let {
            intent.putExtra(AlarmClock.EXTRA_MESSAGE, it)
        }
        // 「传了但不是数组」在 optJSONArray 这里也是 null，照原来只判 null 的写法就会把重复设置整段丢掉，
        // 报一个只响一次的闹钟当成功；认不出的星期同样不能只丢掉那一项——用户要的是这几天都响。
        if (args.has("repeat_days")) {
            val repeatDays = args.optJSONArray("repeat_days")
            if (repeatDays == null || repeatDays.length() == 0) {
                return error(
                    "INVALID_ARGUMENT",
                    "repeat_days 要写成星期数组，例如 [\"mon\",\"wed\"]；只想响一次就别说这个键。",
                )
            }
            val days = ArrayList<Int>()
            for (index in 0 until repeatDays.length()) {
                val token = repeatDays.opt(index)?.toString().orEmpty()
                val day = ClockIntentRouting.calendarDay(token)
                    ?: return error(
                        "INVALID_ARGUMENT",
                        "repeat_days 里有认不出的星期：${token.take(20)}；" +
                            "用 sun、mon、tue、wed、thu、fri、sat，全称和「周三」这样的中文写法也认。",
                    )
                days.add(day)
            }
            intent.putIntegerArrayListExtra(AlarmClock.EXTRA_DAYS, days)
        }
        return startClockIntent(
                directIntent = intent,
                fallbackAction = AlarmClock.ACTION_SHOW_ALARMS,
                tool = "set_alarm",
            )
            .put("hour", hour)
            .put("minute", minute)
            .toString()
    }

    private fun setTimer(args: JSONObject): String {
        val seconds = args.getInt("duration_seconds")
        val intent =
            Intent(AlarmClock.ACTION_SET_TIMER)
                .putExtra(AlarmClock.EXTRA_LENGTH, seconds)
                .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        args.optString("label").trim().takeIf(String::isNotBlank)?.let {
            intent.putExtra(AlarmClock.EXTRA_MESSAGE, it)
        }
        return startClockIntent(
                directIntent = intent,
                fallbackAction = AlarmClock.ACTION_SHOW_TIMERS,
                tool = "set_timer",
            )
            .put("duration_seconds", seconds)
            .toString()
    }

    /**
     * 把正在响的闹钟关掉或贪睡一下：`DISMISS_ALARM`／`SNOOZE_ALARM` 这两条标准动作，
     * 本机 vivo 的 `com.android.BBKClock/.alarmclock.HandleApiCalls` 与 OPPO 的时钟页面都声明认（2026-10-28 核过清单）。
     *
     * 只发动作、不带时刻：`EXTRA_HOUR` 那组"指定关哪一个"的写法各家实现分歧大，
     * 猜错会关掉他另一个闹钟，而这里没有任何可读回的凭据能事前兜住。
     */
    private fun alarmAction(tool: String, action: String): String =
        startClockIntent(
                directIntent = Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                fallbackAction = AlarmClock.ACTION_SHOW_ALARMS,
                tool = tool,
            )
            .toString()

    private fun startClockIntent(
        directIntent: Intent,
        fallbackAction: String,
        tool: String,
    ): JSONObject = foregroundAction(tool) {
        dispatchClockIntent(directIntent, fallbackAction, tool)
    }

    private fun dispatchClockIntent(
        directIntent: Intent,
        fallbackAction: String,
        tool: String,
    ): JSONObject {
        val packageManager = context.packageManager
        // 写前快照必须排在 startActivity 之前：受理之后再读，新登记可能已经落进去，
        // 那份快照就分不出"这条是我们刚建的"还是"他原来就有的"了。
        val before = if (tool == "set_alarm") registrySnapshot() else null
        val direct =
            ClockIntentRouting.direct(directIntent, COLOROS_CLOCK_PACKAGE)
                .firstOrNull { it.resolveActivity(packageManager) != null }
        if (direct != null && runCatching { context.startActivity(direct) }.isSuccess) {
            logger.info("Agent direct tool action=$tool outcome=dispatched")
            val verification = if (tool == "set_alarm") awaitRegistration(before) else null
            return JSONObject()
                .put("ok", true)
                .put("tool", tool)
                .put("mode", "direct")
                .put("status", "dispatched")
                .put("verified", verification == ClockIntentRouting.Verification.CONFIRMED)
                .apply { verification?.let { put("verification", ClockIntentRouting.verificationValue(it)) } }
                .put("message", ClockIntentRouting.outcomeMessage(tool, verification))
        }

        val fallback =
            ClockIntentRouting.page(fallbackAction, COLOROS_CLOCK_PACKAGE)
                .firstOrNull { it.resolveActivity(packageManager) != null }
                ?: packageManager
                    .getLaunchIntentForPackage(COLOROS_CLOCK_PACKAGE)
                    ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (fallback != null && runCatching { context.startActivity(fallback) }.isSuccess) {
            return JSONObject()
                .put("ok", false)
                .put("code", "DIRECT_CLOCK_ACTION_FAILED")
                .put("message", ClockIntentRouting.fallbackHint(tool))
                .put("tool", tool)
                .put("mode", "ui_fallback")
        }
        return JSONObject(
            error(
                "CLOCK_UNAVAILABLE",
                "本机没有任何时钟页面认这个动作（按厂商包名钉过、也放开过系统隐式解析），不是这个请求格式不支持",
            ),
        )
    }

    /** 读一次的系统闹钟登记表的计数；没开特权通道就不假装核对过（返回 null 表示"这条读路不通"）。 */
    private fun registrySnapshot(): Map<String, Int>? =
        if (rootAvailable()) alarmRegistry.registryCounts() else null

    /**
     * `set_alarm` 的写后读回：系统登记表里多出一条登记，才准说"已设好"。
     *
     * 时钟是按 `startActivity` 受理的，`EXTRA_SKIP_UI` 下没有任何回执说明库里多了一条；
     * 把 `dispatched` 直接讲成"已设好"就是拿一次受理冒充一次写入。vivo 的 `HandleApiCalls`
     * 建完闹钟会立刻向 AlarmManager 登记（2026-10-28 真机实测：用对 extra 之后 2 秒内
     * `dumpsys alarm` 里从 0 行变 3 行），所以这趟读回拿得到结果。
     */
    private fun awaitRegistration(before: Map<String, Int>?): ClockIntentRouting.Verification {
        if (before == null) return ClockIntentRouting.Verification.REGISTRY_UNREACHABLE
        repeat(REGISTRY_VERIFY_ATTEMPTS) { attempt ->
            if (attempt > 0) Thread.sleep(REGISTRY_VERIFY_PAUSE_MS)
            val after = registrySnapshot() ?: return ClockIntentRouting.Verification.REGISTRY_UNREACHABLE
            if (ClockIntentRouting.registrationAppeared(before, after)) {
                return ClockIntentRouting.Verification.CONFIRMED
            }
        }
        return ClockIntentRouting.Verification.NOT_SEEN
    }

    private fun deviceStatus(): String {
        val battery = context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        val activity = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memory = ActivityManager.MemoryInfo().also(activity::getMemoryInfo)
        val storage = StatFs(Environment.getDataDirectory().absolutePath)
        return JSONObject()
            .put("ok", true)
            .put("manufacturer", Build.MANUFACTURER)
            .put("model", Build.MODEL)
            .put("android_version", Build.VERSION.RELEASE)
            .put("sdk", Build.VERSION.SDK_INT)
            .put("security_patch", Build.VERSION.SECURITY_PATCH)
            .put("uptime_ms", SystemClock.elapsedRealtime())
            .put(
                "battery_percent",
                battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY),
            )
            .put("charging", battery.isCharging)
            .put("memory_available_bytes", memory.availMem)
            .put("memory_total_bytes", memory.totalMem)
            .put("storage_available_bytes", storage.availableBytes)
            .put("storage_total_bytes", storage.totalBytes)
            .toString()
    }

    @Suppress("DEPRECATION")
    private fun networkInfo(includeSsid: Boolean = true): String {
        val connectivity =
            context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = connectivity.activeNetwork
        val capabilities = network?.let(connectivity::getNetworkCapabilities)
        val transports =
            JSONArray().also { array ->
                if (capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true)
                    array.put("wifi")
                if (capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true)
                    array.put("cellular")
                if (capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true)
                    array.put("ethernet")
                if (capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true)
                    array.put("vpn")
            }
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val info = if (includeSsid) runCatching { wifi.connectionInfo }.getOrNull() else null
        // 开关关着时连这条特权命令都不发：读回来也没人用，还白跑一次 adb 往返。
        val rootWifiStatus =
            if (includeSsid && rootAvailable())
                root
                    .execute("cmd wifi status", maxOutputBytes = 32 * 1024)
                    .takeIf { it.ok }
                    ?.stdout
                    .orEmpty()
            else ""
        val fallbackSsid =
            WIFI_STATUS_SSID.find(rootWifiStatus)?.groupValues?.get(1)?.trim()?.trim('"')
        val fallbackRssi = WIFI_STATUS_RSSI.find(rootWifiStatus)?.groupValues?.get(1)?.toIntOrNull()
        return JSONObject()
            .put("ok", true)
            .put("connected", capabilities != null)
            .put(
                "validated",
                capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true,
            )
            .put(
                "metered",
                capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) != true,
            )
            .put("transports", transports)
            .put("wifi_enabled", wifi.isWifiEnabled)
            .also { result ->
                if (!includeSsid) {
                    // 连着的 Wi-Fi 名称能定位到家和单位，和 scan_wifi 同属敏感读取；
                    // 联网方式与验证状态不是敏感信息，照常给。
                    result
                        .put("ssid_withheld", true)
                        .put(
                            "notice",
                            "Wi‑Fi 名称与信号强度属于敏感设备信息，「允许读取敏感设备信息」关着，" +
                                "这次没有读取；联网方式与互联网验证状态不受影响",
                        )
                    return@also
                }
                val ssid =
                    info?.ssid?.takeUnless { it == WifiManager.UNKNOWN_SSID }?.trim('"')
                        ?: fallbackSsid
                val rssi = info?.rssi?.takeUnless { it == -127 } ?: fallbackRssi
                ssid?.let { result.put("ssid", it) }
                rssi?.let { result.put("rssi_dbm", it) }
            }
            .toString()
    }

    private fun mediaControl(args: JSONObject): String {
        val keyCode =
            when (args.getString("action").lowercase(Locale.ROOT)) {
                "play" -> KeyEvent.KEYCODE_MEDIA_PLAY
                "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE
                "play_pause" -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
                "previous" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
                "stop" -> KeyEvent.KEYCODE_MEDIA_STOP
                else -> return error("INVALID_ARGUMENT", "不支持的媒体动作")
            }
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
        return ok("media_control").put("action", args.getString("action")).toString()
    }

    private fun getSetting(args: JSONObject): String {
        val userId = DeviceToolContract.appUserId(context)
        DeviceToolContract.userScopeError(args, userId)?.let {
            return it.toString()
        }
        val namespace = args.getString("namespace").lowercase(Locale.ROOT)
        val key = args.getString("key")
        if (!DeviceToolContract.validSetting(namespace, key))
            return error("INVALID_ARGUMENT", "设置命名空间或键格式无效")
        var publicReadFailure: String? = null
        val publicValue =
            try {
                when (namespace) {
                    "system" -> Settings.System.getString(context.contentResolver, key)
                    "secure" -> Settings.Secure.getString(context.contentResolver, key)
                    "global" -> Settings.Global.getString(context.contentResolver, key)
                    else -> null
                }
            } catch (_: SecurityException) {
                publicReadFailure = "SETTING_ACCESS_DENIED"
                null
            } catch (_: RuntimeException) {
                publicReadFailure = "SETTING_READ_FAILED"
                null
            }
        if (publicReadFailure != null && !rootAvailable()) {
            return error(publicReadFailure, "系统不允许读取此设置，或设置服务暂不可用")
        }
        val rootValue =
            if (publicValue == null && rootAvailable())
                root.execute(
                    "settings --user $userId get ${shellQuote(namespace)} ${shellQuote(key)}"
                )
            else null
        if (publicReadFailure != null && rootValue?.ok != true) {
            return error(publicReadFailure, "系统不允许读取此设置，或设置服务暂不可用")
        }
        if (rootValue != null && !rootValue.ok) return rootError(rootValue)
        if (rootValue?.truncated == true)
            return error("SETTING_VALUE_TRUNCATED", "设置值超过读取上限，无法返回完整值")
        val value =
            publicValue
                ?: rootValue
                    ?.takeIf { it.ok }
                    ?.stdout
                    ?.removeSuffix("\n")
                    ?.takeUnless { it == "null" }
        return ok("get_setting")
            .put("user_id", userId)
            .put("scope", if (namespace == "global") "device" else "app_user")
            .put("namespace", namespace)
            .put("key", key)
            .put("value", value ?: JSONObject.NULL)
            .toString()
    }

    private fun topMemoryApps(args: JSONObject): String {
        DeviceListPaging.rejectOutOfRange(
            args,
            Bound("limit", 1, 30),
            Bound("offset", 0, DeviceListPaging.MAX_OFFSET),
        )?.let { return error("INVALID_ARGUMENT", "$it；翻页请用上一页的 next_offset") }
        val window = DeviceListPaging.window(args, defaultLimit = 10, maxLimit = 30)
        val result = root.execute("ps -A -o PID,RSS,NAME", maxOutputBytes = 512 * 1024)
        if (!result.ok) return rootError(result)
        val ranked =
            result.stdout
                .lineSequence()
                .mapNotNull { line ->
                    val parts = line.trim().split(WHITESPACE, limit = 3)
                    if (parts.size != 3) return@mapNotNull null
                    val pid = parts[0].toIntOrNull() ?: return@mapNotNull null
                    val rssKb = parts[1].toLongOrNull() ?: return@mapNotNull null
                    ProcessUsage(pid, rssKb, parts[2])
                }
                .sortedByDescending(ProcessUsage::rssKb)
                .toList()
        val page = ranked.drop(window.offset).take(window.limit)
        val hasMore = window.offset + page.size < ranked.size
        return ok("top_memory_apps")
            .put(
                "items",
                JSONArray().also { array ->
                    page.forEach {
                        array.put(
                            JSONObject()
                                .put("pid", it.pid)
                                .put("process", it.name)
                                .put("rss_bytes", it.rssKb * 1024L)
                        )
                    }
                },
            )
            .put("count", page.size)
            .put("total", ranked.size)
            .put("offset", window.offset)
            .put("has_more", hasMore)
            .put("truncated", hasMore || result.truncated)
            // ps 输出本身被读取上限截断时，排名是在不完整的进程表上算的；这和"只给了前几页"不是一回事。
            .put("scan_truncated", result.truncated)
            .apply { if (hasMore) put("next_offset", window.offset + page.size) }
            .put("pagination_consistency", "live_snapshot")
            .toString()
    }

    private fun topStorageApps(args: JSONObject): String {
        DeviceListPaging.rejectOutOfRange(
            args,
            Bound("limit", 1, 30),
            Bound("offset", 0, DeviceListPaging.MAX_OFFSET),
        )?.let { return error("INVALID_ARGUMENT", "$it；翻页请用上一页的 next_offset") }
        val window = DeviceListPaging.window(args, defaultLimit = 10, maxLimit = 30)
        val result =
            root.execute(
                "dumpsys diskstats",
                timeoutMillis = 20_000L,
                maxOutputBytes = 2 * 1024 * 1024,
            )
        if (!result.ok) return rootError(result)
        val packages = parseJsonArrayLine(result.stdout, "Package Names:")
        val appSizes = parseLongArrayLine(result.stdout, "App Sizes:")
        val dataSizes = parseLongArrayLine(result.stdout, "App Data Sizes:")
        val cacheSizes = parseLongArrayLine(result.stdout, "Cache Sizes:")
        if (packages == null || appSizes == null || dataSizes == null || cacheSizes == null) {
            return error("STORAGE_STATS_UNAVAILABLE", "系统未返回可解析的应用存储统计")
        }
        val ranked =
            (0 until packages.length())
                .mapNotNull { index ->
                    val packageName =
                        packages.optString(index).takeIf(String::isNotBlank)
                            ?: return@mapNotNull null
                    StorageUsage(
                        packageName = packageName,
                        appBytes = appSizes.getOrElse(index) { 0L },
                        dataBytes = dataSizes.getOrElse(index) { 0L },
                        cacheBytes = cacheSizes.getOrElse(index) { 0L },
                    )
                }
                .sortedByDescending(StorageUsage::totalBytes)
        val page = ranked.drop(window.offset).take(window.limit)
        val hasMore = window.offset + page.size < ranked.size
        return ok("top_storage_apps")
            .put(
                "items",
                JSONArray().also { array ->
                    page.forEach {
                        array.put(
                            JSONObject()
                                .put("package_name", it.packageName)
                                .put("total_bytes", it.totalBytes)
                                .put("app_bytes", it.appBytes)
                                .put("data_bytes", it.dataBytes)
                                .put("cache_bytes", it.cacheBytes)
                        )
                    }
                },
            )
            .put("count", page.size)
            .put("total", ranked.size)
            .put("offset", window.offset)
            .put("has_more", hasMore)
            .put("truncated", hasMore)
            .apply { if (hasMore) put("next_offset", window.offset + page.size) }
            .put("pagination_consistency", "live_snapshot")
            .toString()
    }

    private fun recentNotifications(args: JSONObject): String {
        DeviceListPaging.rejectOutOfRange(
            args,
            Bound("offset", 0, DeviceListPaging.MAX_OFFSET),
        )?.let { return error("INVALID_ARGUMENT", "$it；翻页请用上一页的 next_offset") }
        val window = DeviceListPaging.window(args, defaultLimit = 10, maxLimit = 20)
        val packageFilter = args.optString("package_name").trim()
        if (!rootAvailable()) return listenerNotifications(packageFilter, window)
        val listed = root.execute("cmd notification list", maxOutputBytes = 256 * 1024)
        if (!listed.ok) return rootError(listed)
        val keys =
            listed.stdout
                .lineSequence()
                .map(String::trim)
                .filter { it.isNotBlank() && (packageFilter.isBlank() || "|$packageFilter|" in it) }
                .toList()
        val pageKeys = keys.drop(window.offset).take(window.limit)
        val items = JSONArray()
        val unreadable = mutableListOf<String>()
        pageKeys.forEach { key ->
            val detail =
                root.execute(
                    "cmd notification get ${shellQuote(key)}",
                    maxOutputBytes = 128 * 1024,
                )
            // 读不动的那条不能只是消失：它占着这一页的一个位置，不点名就等于把"少了"讲成"没有"。
            if (!detail.ok) {
                unreadable += key
                return@forEach
            }
            val text = detail.stdout
            items.put(
                JSONObject()
                    .put(
                        "package_name",
                        NOTIFICATION_PACKAGE.find(text)?.groupValues?.get(1).orEmpty(),
                    )
                    .put("title", notificationExtra(text, "android.title"))
                    .put("text", notificationExtra(text, "android.text"))
                    .put("sub_text", notificationExtra(text, "android.subText"))
                    .also { attachNotificationPostTime(it, text) }
            )
        }
        val hasMore = keys.size > window.offset + pageKeys.size
        return DeviceListPaging
            .page("recent_notifications", items, window, hasMore)
            // 游标按"这一页吃掉几个键"推进，不是按"吐出几条"：少掉的那几条同样占位，
            // 按 items 数推进会让下一页重发看过的行，尾巴永远翻不到。
            .apply {
                if (hasMore) put("next_offset", window.offset + pageKeys.size)
                if (unreadable.isNotEmpty()) {
                    put("unreadable_keys", JSONArray(unreadable))
                        .put("unreadable_count", unreadable.size)
                        .put("truncated", true)
                        .put("note", "有 ${unreadable.size} 条通知读不回正文，已从 items 中缺席；total 按可数的键计。")
                }
            }
            .put("total", keys.size)
            .also { if (Android17OtpDelay.applies) it.put("notice", NotificationHistoryRepository.ANDROID17_OTP_NOTICE) }
            .toString()
    }

    private fun listenerNotifications(packageFilter: String, window: DeviceListPaging.Window): String {
        if (!AgentNotificationHistoryService.isEnabled(context)) {
            return error("NOTIFICATION_ACCESS_REQUIRED", "请先在权限健康页授予 Eta 通知使用权")
        }
        val notifications =
            AgentNotificationHistoryService.currentNotifications()
                ?: return error("NOTIFICATION_LISTENER_UNAVAILABLE", "通知服务尚未连接，请稍后重试")
        val matched =
            notifications
                .asSequence()
                .filter { packageFilter.isBlank() || it.packageName == packageFilter }
                .sortedByDescending { it.postTime }
                .toList()
        val pageItems = matched.drop(window.offset).take(window.limit)
        val items = JSONArray()
        val clippedFields = linkedSetOf<String>()
        fun clipped(name: String, value: CharSequence?): String {
            val text = value?.toString().orEmpty()
            if (text.length > NOTIFICATION_FIELD_CHARS) clippedFields += name
            return text.take(NOTIFICATION_FIELD_CHARS)
        }
        pageItems.forEach { notification ->
            val extras = notification.notification.extras
            items.put(
                JSONObject()
                    .put("package_name", notification.packageName)
                    .put("title", clipped("title", extras.getCharSequence(Notification.EXTRA_TITLE)))
                    .put("text", clipped("text", extras.getCharSequence(Notification.EXTRA_TEXT)))
                    .put("sub_text", clipped("sub_text", extras.getCharSequence(Notification.EXTRA_SUB_TEXT)))
                    // 排序用的就是 postTime，却不交给模型——结果只按"这条排在前"表达新旧，
                    // 模型没法说"三点零分发来的"，也无法在跨页时核对顺序。
                    .put("posted_at", notification.postTime)
                    .also { DeviceLocalTime.attachMillis(it, "posted_at") }
            )
        }
        val hasMore = matched.size > window.offset + pageItems.size
        return DeviceListPaging
            .page("recent_notifications", items, window, hasMore)
            .put("source", "notification_listener")
            .put("total", matched.size)
            .put("truncated", hasMore || clippedFields.isNotEmpty())
            .apply { if (clippedFields.isNotEmpty()) put("truncated_fields", JSONArray(clippedFields.toList())) }
            .also { if (Android17OtpDelay.applies) it.put("notice", NotificationHistoryRepository.ANDROID17_OTP_NOTICE) }
            .toString()
    }

    /**
     * adb 不在时用应用身份读短信验证码：READ_SMS 已授予就直接查收件箱，拼成与
     * `content query` 同形状的行，复用同一套解析与分页。没权限返回 null，调用方仍走 adb 分支。
     */
    private fun readInboxAsApp(): List<String>? {
        if (context.checkSelfPermission(android.Manifest.permission.READ_SMS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            return null
        }
        return runCatching {
            val rows = ArrayList<String>()
            context.contentResolver.query(
                android.provider.Telephony.Sms.Inbox.CONTENT_URI,
                arrayOf(
                    android.provider.Telephony.Sms.ADDRESS,
                    android.provider.Telephony.Sms.BODY,
                    android.provider.Telephony.Sms.DATE,
                ),
                null,
                null,
                "date DESC",
            )?.use { cursor ->
                while (cursor.moveToNext() && rows.size < 200) {
                    rows += "Row: ${rows.size} address=${cursor.getString(0).orEmpty()}, " +
                        "body=${cursor.getString(1).orEmpty()}, date=${cursor.getLong(2)}"
                }
            }
            rows
        }.getOrNull()
    }

    private fun readSmsCode(args: JSONObject): String {
        DeviceListPaging.rejectOutOfRange(
            args,
            Bound("offset", 0, DeviceListPaging.MAX_OFFSET),
        )?.let { return error("INVALID_ARGUMENT", "$it；翻页请用上一页的 next_offset") }
        val window = DeviceListPaging.window(args, defaultLimit = 10, maxLimit = 50)
        val maxAgeMinutes = args.optInt("max_age_minutes", 10).coerceIn(1, 1_440)
        val cutoff = System.currentTimeMillis() - maxAgeMinutes * 60_000L
        val appRows = if (!rootAvailable()) readInboxAsApp() else null
        val matched = ArrayList<JSONObject>()
        val lines: Sequence<String> = when {
            appRows != null -> appRows.asSequence()
            else -> {
                val result =
                    root.execute(
                        "content query --uri content://sms/inbox --projection address:body:date --sort 'date DESC'",
                        maxOutputBytes = 512 * 1024,
                    )
                if (!result.ok) return rootError(result)
                result.stdout.lineSequence()
            }
        }
        lines.forEach { line ->
            val date = SMS_DATE.find(line)?.groupValues?.get(1)?.toLongOrNull() ?: return@forEach
            if (date < cutoff) return@forEach
            val body = SMS_BODY.find(line)?.groupValues?.get(1).orEmpty()
            val contextMatch = OTP_CONTEXT.find(body) ?: return@forEach
            val code =
                OTP.findAll(body)
                    .minByOrNull { match ->
                        kotlin.math.abs(match.range.first - contextMatch.range.first)
                    }
                    ?.groupValues
                    ?.get(1) ?: return@forEach
            matched +=
                JSONObject()
                    .put("code", code)
                    .put("sender", SMS_ADDRESS.find(line)?.groupValues?.get(1).orEmpty())
                    .put("timestamp_ms", date)
                    .put("timestamp_local", DeviceLocalTime.of(date, DeviceLocalTime.Unit.MILLISECONDS))
        }
        val items =
            JSONArray().also { array ->
                matched.drop(window.offset).take(window.limit).forEach(array::put)
            }
        val payload =
            DeviceListPaging
                .page("read_sms_code", items, window, matched.size > window.offset + items.length())
                .put("total", matched.size)
                .put("window_minutes", maxAgeMinutes)
        // Android 17 起系统会把含动态密码的短信延迟约 3 小时才允许程序读取（官方行为变更，
        // 不分 targetSdk）。这一条是"读不到不等于没有"那族里唯一由系统主动造成的情形。
        // 非空同样要讲：默认只翻最近 max_age_minutes 那一段，被扣住的新短信根本不在窗口里，
        // 于是"读到了一条"完全可能是更早的那一条——过期码被当成现行码，比空结果更难被发现。
        if (Android17OtpDelay.applies) {
            payload.put(
                "notice",
                "Android 17 起系统会把含动态密码的短信延迟约 3 小时才允许程序读取；" +
                    "没读到验证码不等于没有收到，读到的也可能是更早的一条，请按每行的 timestamp_local 判断新旧",
            )
        }
        return payload.toString()
    }

    private fun rootError(result: BoundedRootCommandExecutor.Result): String {
        val code =
            when {
                result.errorCode.isNotBlank() -> result.errorCode
                result.timedOut -> "ROOT_COMMAND_TIMEOUT"
                else -> "ROOT_COMMAND_FAILED"
            }
        // 同一条内部脚本现在多半是 adb 跑的：把通道写进话里，模型才不会把一次命令失败读成"整机没权限"。
        val channel = if (code.startsWith("ADB_")) "adb 特权通道" else "Root 系统接口"
        return error(code, "$channel 执行失败（exit=${result.exitCode}）")
    }

    private fun parseJsonArrayLine(source: String, prefix: String): JSONArray? =
        source
            .lineSequence()
            .firstOrNull { it.startsWith(prefix) }
            ?.substringAfter(prefix)
            ?.trim()
            ?.let { runCatching { JSONArray(it) }.getOrNull() }

    private fun parseLongArrayLine(source: String, prefix: String): List<Long>? {
        val array = parseJsonArrayLine(source, prefix) ?: return null
        return (0 until array.length()).map { array.optLong(it) }
    }

    private fun notificationExtra(source: String, key: String): String? =
        Regex("""(?m)^\s*${Regex.escape(key)}=[^(]+\((.*)\)\s*$""")
            .find(source)
            ?.groupValues
            ?.get(1)
            ?.takeUnless { it == "null" }

    /**
     * `cmd notification get` 的转储里带 `when=` 才补发布时间；这一支的转储格式没有官方文档，
     * 某些系统压根不打印它，此时宁可不给字段，也不拿列表顺序冒充时间。
     *
     * 单位按位数判（13 位起算毫秒）：判错只会露出一个明显荒谬的日期，比造个看着合理的时刻好查。
     */
    private fun attachNotificationPostTime(row: JSONObject, dump: String) {
        val digits = NOTIFICATION_POST_TIME.find(dump)?.groupValues?.get(1) ?: return
        val value = digits.toLongOrNull() ?: return
        row.put("posted_at", value)
        if (digits.length >= 13) DeviceLocalTime.attachMillis(row, "posted_at")
        else DeviceLocalTime.attachSeconds(row, "posted_at")
    }

    private fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    private fun ok(tool: String): JSONObject = JSONObject().put("ok", true).put("tool", tool)

    private fun error(code: String, message: String): String =
        JSONObject().put("ok", false).put("code", code).put("message", message).toString()

    private fun text(content: String) = AgentModelClient.ToolResult(content)

    private fun sensitive(content: String) =
        AgentModelClient.ToolResult(content = content, sensitive = true)

    /** "这台系统根本没有内容索引"的码；没搜到（ok=true 空结果）与通道故障都不算，前者是答案、后者不能换个答案冒充。 */
    private fun JSONObject.contentIndexMissing(): Boolean =
        !optBoolean("ok") &&
            optString("code") in
                setOf(
                    "DMP_RESOURCE_UNAVAILABLE",
                    "DMP_PROVIDER_ERROR",
                    "DMP_ACCESS_DENIED",
                    "DMP_COLUMN_MISSING",
                    "PERSONAL_CONTEXT_SCHEMA_UNSUPPORTED",
                    "PERSONAL_CONTEXT_FIELD_UNAVAILABLE",
                )

    private data class ProcessUsage(val pid: Int, val rssKb: Long, val name: String)

    private data class StorageUsage(
        val packageName: String,
        val appBytes: Long,
        val dataBytes: Long,
        val cacheBytes: Long,
    ) {
        val totalBytes: Long
            get() = appBytes + dataBytes + cacheBytes
    }

    private companion object {
        val ORDER_KEYWORDS =
            listOf(
                "订单",
                "外卖",
                "取餐",
                "配送",
                "骑手",
                "送达",
                "商家",
                "快递",
                "车票",
                "机票",
                "酒店",
                "电影票",
            )
        const val COLOROS_CLOCK_PACKAGE = "com.coloros.alarmclock"
        const val ORDERS_MAX_LIMIT = 30
        const val ORDER_LOOKBACK_HOURS = 168
        /** 通知流每轮取多少条来挑订单；这一层不是游标，`next_offset` 记的是扫描位置。 */
        const val ORDER_SCAN_PAGE = 50
        /** 一次调用最多扫描多少条通知，避免"一整段历史里没几条订单"时把调用拖成几十次查询。 */
        const val ORDER_SCAN_MAX_ROWS = 500
        /** 通知栏单字段上限；超了要在 `truncated_fields` 里点名，不能只藏一截。 */
        const val NOTIFICATION_FIELD_CHARS = 8_000
        /** 只有这两条检索同时有"内容索引"和"文件名"两种口径，才存在退回一说。 */
        val CONTENT_INDEX_SEARCHES = setOf("search_media", "search_files")
        /** 写后读回的花费：一次 `dumpsys alarm`（过滤后）实测 338 ms + 一趟通道，最多三轮就收。 */
        const val REGISTRY_VERIFY_ATTEMPTS = 3
        const val REGISTRY_VERIFY_PAUSE_MS = 400L
        val WHITESPACE = Regex("\\s+")
        val NOTIFICATION_PACKAGE = Regex("""NotificationRecord\([^:]+:\s+pkg=([^\s]+)""")
        /** 转储里的发布时间行：只在纯数字的一整行 `when=` 上取，避免抓到别处的同名片段。 */
        val NOTIFICATION_POST_TIME = Regex("""(?m)^\s*when=(\d{10,16})\s*$""")
        val SMS_ADDRESS = Regex("""(?:^|,\s*)address=([^,]*)""")
        val SMS_BODY = Regex("""(?:^|,\s*)body=(.*?)(?:,\s*date=|$)""")
        val SMS_DATE = Regex("""(?:^|,\s*)date=(\d+)""")
        val OTP = Regex("""(?<!\d)(\d{4,8})(?!\d)""")
        val OTP_CONTEXT =
            Regex(
                """验证码|校验码|动态码|确认码|一次性密码|verification\s*code|one[- ]time\s*(?:code|password)|\botp\b""",
                RegexOption.IGNORE_CASE,
            )
        val WIFI_STATUS_SSID = Regex("""\bSSID:\s*([^,\r\n]+)""")
        val WIFI_STATUS_RSSI = Regex("""\bRSSI:\s*(-?\d+)""")
    }
}
