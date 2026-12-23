package io.github.mangi.eta.agent.tool

import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.os.PowerManager
import android.provider.Settings
import io.github.mangi.eta.agent.accessibility.AgentAccessibilityService
import io.github.mangi.eta.agent.adb.AdbAccess
import io.github.mangi.eta.agent.boot.AutostartVerification
import io.github.mangi.eta.agent.device.AgentNotificationHistoryService
import io.github.mangi.eta.agent.device.CalendarPermissions
import io.github.mangi.eta.agent.device.DeviceLocationProvider
import io.github.mangi.eta.agent.device.HealthConnectAccess
import io.github.mangi.eta.agent.device.LocalNetworkPermission
import io.github.mangi.eta.agent.device.RootAccess
import io.github.mangi.eta.agent.notes.VivoNotesCli
import io.github.mangi.eta.config.Prefs
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject
import io.github.mangi.eta.agent.tool.personal.AgentPersonalContextTools

/**
 * 模型可直接读的权限与能力快照。
 *
 * 以前模型想知道"有没有 adb 权限"只能去执行一条命令试探，结果要么把"命令失败"当成"没有权限"，
 * 要么在任务起手就花掉一轮做权限检测。这份快照把权限健康页的每一项、执行身份的真实状态、
 * 以及目录里缺席工具的**原因码**一次给出，让模型读事实而不是做实验。
 *
 * 只读、不触发授权、不改任何设置。不含隐私内容：不给 Wi-Fi 名称、位置坐标、通知正文、令牌，
 * 便签只报"令牌是否已配置"，健康数据只报"是否已授权"。
 */
internal object AgentCapabilityStatus {

    fun snapshot(context: Context): JSONObject {
        val capabilities = AgentToolCapabilities.capture(context)
        val adb = AdbAccess.state.value
        val root = RootAccess.state.value
        return JSONObject()
            .put("ok", true)
            .put(
                "adb",
                JSONObject()
                    .put("enabled", adb.enabled)
                    .put("connected", adb.isConnected)
                    .put("status", adb.status.name.lowercase(Locale.ROOT))
                    .put("principal", adb.principal)
                    .put("detail", adb.detail),
            )
            .apply {
                // 机器上根本没有 su 时，root 这一项对模型完全没有意义，索性不出现。
                if (root.suPresent || root.isGranted) {
                    put(
                        "root",
                        JSONObject()
                            .put("granted", root.isGranted)
                            .put("status", root.status.name.lowercase(Locale.ROOT)),
                    )
                }
            }
            .put("privileged_channel", capabilities.privilegedIdentity)
            .put("permission_health", permissionHealth(context, capabilities))
            .put("capabilities", capabilitiesSnapshot(capabilities))
            .put("unavailable_tools", unavailableTools(capabilities))
            .put("unavailable_tool_hints", unavailableToolHints(capabilities))
    }

    /**
     * 模型目录里没有这些工具，原因就在这里。
     *
     * 按原因码分组比逐条列"哪些可用"短得多，又足够回答"为什么不能做 X"。同一个原因码下
     * 工具按名字排序，模型可以稳定引用。
     */
    fun unavailableTools(capabilities: AgentToolCapabilities): JSONObject {
        val grouped = sortedMapOf<String, MutableList<String>>()
        AgentToolRequirements.toolNames.sorted().forEach { name ->
            val code = capabilities.unavailableCode(name) ?: return@forEach
            grouped.getOrPut(code) { mutableListOf() } += name
        }
        return JSONObject().also { out ->
            grouped.forEach { (code, names) -> out.put(code, JSONArray(names)) }
        }
    }

    /**
     * 每个原因码一句人话，模型不用把「厂商没有接口」翻译成「本设备不支持」。
     * 只列本轮真实出现的码，保持快照短小。
     */
    private fun unavailableToolHints(capabilities: AgentToolCapabilities): JSONObject {
        val codes = sortedSetOf<String>()
        AgentToolRequirements.toolNames.forEach { name ->
            capabilities.unavailableCode(name)?.let(codes::add)
        }
        return JSONObject().also { out ->
            codes.forEach { code -> ToolAccessMap.hintForCode(code)?.let { out.put(code, it) } }
        }
    }

    private fun permissionHealth(context: Context, capabilities: AgentToolCapabilities): JSONArray {
        val items = JSONArray()
        val adb = AdbAccess.state.value
        val root = RootAccess.state.value
        val power = context.getSystemService(PowerManager::class.java)
        val backgroundAllowed = power?.isIgnoringBatteryOptimizations(context.packageName) == true
        items.put(item("background", if (backgroundAllowed) "available" else "missing"))

        val autostartRequested = Prefs.bootAutostartEnabled()
        val autostartVerified = autostartRequested && AutostartVerification.verifiedThisBoot()
        val autostartBlocked = autostartRequested && !autostartVerified && AutostartVerification.silentRebootObserved()
        items.put(
            item(
                "autostart",
                when {
                    !autostartRequested -> "missing"
                    autostartVerified -> "available"
                    else -> "warning"
                },
                when {
                    !autostartRequested -> "off"
                    autostartVerified -> "ready"
                    autostartBlocked -> "blocked"
                    else -> "pending"
                },
            ),
        )

        items.put(item("overlay", if (Settings.canDrawOverlays(context)) "available" else "missing"))

        val appListReadable = runCatching {
            context.packageManager.getInstalledPackages(0).size > 10
        }.getOrDefault(false)
        items.put(item("app_list", if (appListReadable) "available" else "missing"))

        when (LocalNetworkPermission.accessState(context)) {
            LocalNetworkPermission.AccessState.GRANTED -> items.put(item("local_network", "available", "granted"))
            LocalNetworkPermission.AccessState.DENIED -> items.put(item("local_network", "missing", "denied"))
            // 这个系统版本不要求局域网权限；对模型来说没有缺口，不必单列。
            LocalNetworkPermission.AccessState.NOT_REQUIRED -> Unit
        }

        val healthAvailability = HealthConnectAccess.availability(context)
        val healthGranted = healthAvailability == HealthConnectAccess.Availability.AVAILABLE &&
            HealthConnectAccess.granted(context)
        items.put(
            item(
                "health_connect",
                when {
                    healthGranted -> "available"
                    healthAvailability == HealthConnectAccess.Availability.AVAILABLE -> "missing"
                    else -> "disabled"
                },
                when {
                    healthGranted -> "granted"
                    healthAvailability == HealthConnectAccess.Availability.AVAILABLE -> "missing"
                    healthAvailability == HealthConnectAccess.Availability.UPDATE_REQUIRED -> "update_required"
                    else -> "unavailable"
                },
            ),
        )

        if (VivoNotesCli.notesPackage(context) != null) {
            val configured = VivoNotesCli.configured(context)
            items.put(item("notes_cli", if (configured) "available" else "missing", if (configured) "configured" else "missing"))
        }

        // vivo 系统分词：内部接口，只在服务真在机上时报出来；它是检索的内部增强，没有用户可操作的授权。
        if (io.github.mangi.eta.agent.nlp.VivoNlpSegmenter.servicePresent(context)) {
            items.put(item("vivo_nlp_segmentation", "available", "ready"))
        }

        val calendarWrite = CalendarPermissions.granted(context, true)
        val calendarRead = CalendarPermissions.granted(context, false)
        items.put(
            item(
                "calendar",
                if (calendarWrite) "available" else "missing",
                when {
                    calendarWrite -> "read_write"
                    calendarRead -> "read_only"
                    else -> "none"
                },
            ),
        )

        val policyAccess =
            context.getSystemService(NotificationManager::class.java)?.isNotificationPolicyAccessGranted == true
        items.put(item("notification_policy", if (policyAccess) "available" else "missing"))

        val location = DeviceLocationProvider.accessState(context)
        items.put(
            item(
                "location",
                when (location) {
                    DeviceLocationProvider.AccessState.AVAILABLE -> "available"
                    DeviceLocationProvider.AccessState.FOREGROUND_ONLY -> "warning"
                    DeviceLocationProvider.AccessState.DISABLED -> "disabled"
                    DeviceLocationProvider.AccessState.DENIED -> "missing"
                },
                when (location) {
                    DeviceLocationProvider.AccessState.AVAILABLE -> "available"
                    DeviceLocationProvider.AccessState.FOREGROUND_ONLY -> "foreground_only"
                    DeviceLocationProvider.AccessState.DISABLED -> "disabled"
                    DeviceLocationProvider.AccessState.DENIED -> "denied"
                },
            ),
        )

        val notificationHistory = AgentNotificationHistoryService.isEnabled(context)
        items.put(item("notification_history", if (notificationHistory) "available" else "missing"))

        val usageAccess = AgentPersonalContextTools.hasUsageAccess(context)
        items.put(item("usage_access", if (usageAccess) "available" else "missing"))

        val accessibilityDetail = when {
            capabilities.accessibilityAvailable -> "connected"
            accessibilityServiceEnabled(context) -> "enabled_not_connected"
            else -> "off"
        }
        items.put(
            item(
                "accessibility",
                if (accessibilityDetail == "off") "missing" else "available",
                accessibilityDetail,
            ),
        )

        val notifications =
            context.getSystemService(NotificationManager::class.java)?.areNotificationsEnabled() == true
        items.put(item("notifications", if (notifications) "available" else "disabled"))

        val enhancement = root.isGranted || adb.enabled
        items.put(
            item(
                "root",
                if (enhancement) "available" else "disabled",
                when {
                    root.isGranted -> "root"
                    adb.enabled -> "adb"
                    else -> "none"
                },
            ),
        )
        return items
    }

    private fun capabilitiesSnapshot(capabilities: AgentToolCapabilities): JSONObject =
        JSONObject()
            .put("virtual_screen", capabilities.virtualScreenAvailable)
            .put("lsposed", capabilities.lsposedAvailable)
            .put("flashlight", capabilities.flashlightAvailable)
            .put("hotspot", capabilities.hotspotAvailable)
            .put("nfc", capabilities.nfcAvailable)
            .put("night_light", capabilities.nightLightAvailable)
            .put("color_os", capabilities.colorOs)

    /** 权限健康页的「无障碍」看的是系统开关；服务是否真的连上另由 [AgentToolCapabilities] 报告。 */
    private fun accessibilityServiceEnabled(context: Context): Boolean {
        val expected = ComponentName(context, AgentAccessibilityService::class.java).flattenToString()
        return Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        ).orEmpty().split(':').any { it.equals(expected, ignoreCase = true) }
    }

    private fun item(id: String, status: String, detail: String? = null): JSONObject =
        JSONObject()
            .put("item", id)
            .put("status", status)
            .also { if (!detail.isNullOrEmpty()) it.put("detail", detail) }
}
