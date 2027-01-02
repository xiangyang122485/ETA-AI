package io.github.mangi.eta.agent.tool

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import io.github.mangi.eta.EtaApp
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.agent.accessibility.AgentAccessibilityService
import io.github.mangi.eta.agent.accessibility.AccessibilityProtectionClient
import io.github.mangi.eta.agent.adb.AdbAccess
import io.github.mangi.eta.agent.appfunctions.AppFunctionNativeBridge
import io.github.mangi.eta.agent.appfunctions.AppFunctionsTool
import io.github.mangi.eta.agent.device.AgentNotificationHistoryService
import io.github.mangi.eta.agent.device.RootAccessState
import io.github.mangi.eta.agent.device.RootAccess
import io.github.mangi.eta.agent.model.AgentCloudDriveToolCatalog
import io.github.mangi.eta.agent.model.AgentMainScreenReturnToolCatalog
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject
import io.github.mangi.eta.agent.tool.device.SystemStateControls
import io.github.mangi.eta.agent.tool.personal.AgentPersonalContextTools
import io.github.mangi.eta.agent.scheduler.ScheduledTaskToolCatalog
import io.github.mangi.eta.agent.subagent.AgentSubagentToolCatalog
import io.github.mangi.eta.plugin.builtin.NativeFeatures
import io.github.mangi.eta.plugin.builtin.NativeKnowledgeFeature
import io.github.mangi.eta.plugin.builtin.NativeMemoryFeature
import io.github.mangi.eta.plugin.builtin.NativeSchedulerFeature
import io.github.mangi.eta.plugin.builtin.NativeSkillsFeature
import io.github.mangi.eta.plugin.builtin.NativeSubagentFeature
import io.github.mangi.eta.plugin.builtin.NativeWebFeature

/** 每轮冻结的运行条件；不包含用户开关，也不触发授权请求。 */
internal data class AgentToolCapabilities(
    // 默认没有 root：su 的代码路径保留但入口已关，新的调用点不必再逐个声明它。capture() 仍如实带上实测状态。
    val rootAvailable: Boolean = false,
    val rootState: RootAccessState? = null,
    val lsposedAvailable: Boolean = false,
    val adbAvailable: Boolean = false,
    val accessibilityAvailable: Boolean = true,
    val accessibilityRecoveryAvailable: Boolean = false,
    val notificationsAllowed: Boolean = true,
    val usageAllowed: Boolean = true,
    val locationAllowed: Boolean = true,
    val colorOs: Boolean = true,
    val calendarReadable: Boolean = true,
    val calendarWritable: Boolean = true,
    val flashlightAvailable: Boolean = true,
    val hotspotAvailable: Boolean = true,
    val nfcAvailable: Boolean = true,
    val nightLightAvailable: Boolean = true,
    val virtualScreenAvailable: Boolean = true,
    // 健康数据走 App 自己的 Health Connect 授权，既不是 adb 特权也不是 Manifest 一装就有的权限。
    val healthConnectGranted: Boolean = true,
    // 便签走它自带的本地 HTTP 服务：只有用户在便签里开了 CLI 开关、又把令牌填进 Eta 才有这条源，
    // 默认没有——这不是"设备不支持"，是还差一把用户自己生成的凭据。
    val notesCliConfigured: Boolean = false,
    // 云盘是用户在云盘页连上官方开放平台之后才有的来源；空集合时五条工具一起撤下。
    val cloudDrives: Set<String> = emptySet(),
    // ADB 不在时能靠应用自己的运行时权限完成的工具（联系人/短信/通话/媒体等）。
    val appReadableTools: Set<String> = emptySet(),
    val appFunctionsSdkSupported: Boolean = true,
    val appFunctionsNativeReady: Boolean = false,
    /** `null` 表示测试/未扫描默认态；空列表表示本机实测无支持 AppFunctions 的应用（模型目录隐藏以保零开销）。 */
    val appFunctionProviders: List<String>? = null,
) {
    val appFunctionsAvailable: Boolean
        get() = appFunctionsSdkSupported && (privilegedAvailable || appFunctionsNativeReady)

    /**
     * 本机有没有一条特权通道：root 和 adb 都算。
     *
     * 优先级由执行器决定（有 root 先走 root，没有才用 adb），这里只回答"有没有"，
     * 免得根目录设备上的工具被误判成不可用。
     */
    val privilegedAvailable: Boolean get() = rootAvailable || adbAvailable

    /** 当前最高的执行身份，随 capability_status 一起给模型看。 */
    val privilegedIdentity: String
        get() = when {
            rootAvailable -> "root"
            adbAvailable -> "adb"
            else -> "none"
        }

    fun unavailableCode(name: String): String? {
        AgentConsolidatedTools.find(name)?.let { spec ->
            val codes = spec.members.map { unavailableCode(it.legacyName) }
            if (codes.any { it == null }) return null
            return codes.firstOrNull { it in PERMISSION_UNAVAILABLE_CODES }
                ?: codes.firstOrNull { it == "ROOT_REQUIRED" }
                ?: codes.firstOrNull()
        }
        val feature = when {
            name.startsWith("skills_") -> NativeSkillsFeature::class.java
            name.startsWith("memory_") || name.startsWith("character_memory_") -> NativeMemoryFeature::class.java
            name.startsWith("knowledge_") -> NativeKnowledgeFeature::class.java
            name == "web_search" || name == "fetch_url" -> NativeWebFeature::class.java
            name in AgentSubagentToolCatalog.names || name == "agent_team" || name == "super_agent" ->
                NativeSubagentFeature::class.java
            name in ScheduledTaskToolCatalog.manageNames || name in ScheduledTaskToolCatalog.selfRunNames -> NativeSchedulerFeature::class.java
            else -> null
        }
        if (feature != null && !NativeFeatures.isEnabled(feature)) return "FEATURE_DISABLED"
        if (name == AppFunctionsTool.TOOL_NAME) {
            if (!appFunctionsSdkSupported) return "DEVICE_UNSUPPORTED"
            if (!privilegedAvailable && !appFunctionsNativeReady) return "ROOT_REQUIRED"
            if (appFunctionProviders != null && appFunctionProviders.isEmpty()) return "NO_APP_FUNCTION_PROVIDERS"
            return null
        }
        if (name in setOf("get_flashlight", "set_flashlight") && !flashlightAvailable) return "DEVICE_UNSUPPORTED"
        if (name in setOf("get_hotspot", "set_hotspot") && !hotspotAvailable) return "DEVICE_UNSUPPORTED"
        // 搬回主屏这两条（正规名 + 上游的 present_to_user）只在虚拟屏真的开着时才给模型：
        // 关掉那一档时它们一次都成不了，挂在工具列表里只会诱使模型去调。
        if (name in AgentMainScreenReturnToolCatalog.names && !virtualScreenAvailable) return "VIRTUAL_SCREEN_OFF"
        // 健康摘要在本机只有 App 内 Health Connect 这一条路；没授权时不是"设备不支持"，是还差用户点一下。
        if (name == "get_health_summary" && !healthConnectGranted) return "HEALTH_CONNECT_PERMISSION_REQUIRED"
        // 便签三条（含 ColorOS 那个别名）共用同一个来源：没令牌就一起撤下，别留一条注定撞墙的给模型。
        // 但 ColorOS 那侧本来就有自己的 provider 路，不能因为 vivo 缺令牌把它削掉。
        if (name in setOf("search_notes", "search_coloros_notes", "read_note", "create_note") &&
            !notesCliConfigured && !colorOs
        ) {
            return "NOTES_CLI_ACCESS_REQUIRED"
        }
        // 云盘五条同一条来源：一家都没连上时整组撤下；连了 115 而没连 123 时，
        // 123 那几次调用由工具自己回"还没连接"，比按 provider 拆工具更能让模型把话说清楚。
        if (name in AgentCloudDriveToolCatalog.names && cloudDrives.isEmpty()) return "CLOUD_DRIVE_NOT_CONFIGURED"
        val requirement = AgentToolRequirements.find(name) ?: return "UNKNOWN_TOOL"
        // 归属看实测表，不看"必须 root"这个旧标签：见 ToolAccessMap 的三档判据。
        val appReadable = ToolAccessMap.canonicalName(name) in appReadableTools
        ToolAccessMap.unavailableCode(name, privilegedAvailable, appReadable)?.let { return it }
        if (requirement.lsposedRequirement == LsposedRequirement.REQUIRED && !lsposedAvailable) return "LSPOSED_REQUIRED"
        if (requirement.colorOs && !colorOs) return "DEVICE_UNSUPPORTED"
        if (requirement.accessibility && !accessibilityAvailable && !accessibilityRecoveryAvailable) {
            return "ACCESSIBILITY_UNAVAILABLE"
        }
        return when (requirement.systemAccess) {
            ToolSystemAccess.CALENDAR_READ -> if (calendarReadable) null else "CALENDAR_PERMISSION_REQUIRED"
            ToolSystemAccess.CALENDAR_WRITE -> if (calendarWritable) null else "CALENDAR_PERMISSION_REQUIRED"
            ToolSystemAccess.NONE -> null
            ToolSystemAccess.NOTIFICATIONS -> if (notificationsAllowed ||
                (privilegedAvailable && (name == "recent_notifications" ||
                    (name == "search_personal_orders" && colorOs)))
            ) null else "NOTIFICATION_ACCESS_REQUIRED"
            ToolSystemAccess.USAGE -> if (usageAllowed) null else "APP_USAGE_ACCESS_REQUIRED"
            ToolSystemAccess.LOCATION -> if (locationAllowed) null else "LOCATION_PERMISSION_REQUIRED"
        }
    }

    /** 带参数的精确可用性复核：归并工具按具体判别器检查对应子动作，非法判别器留给执行器返回 INVALID_ARGUMENT。 */
    fun unavailableCode(name: String, arguments: JSONObject): String? {
        if (AgentConsolidatedTools.find(name) != null) {
            return when (val resolved = AgentConsolidatedTools.resolve(name, arguments)) {
                is AgentConsolidatedTools.Resolution.Matched -> unavailableCode(resolved.legacyName)
                is AgentConsolidatedTools.Resolution.InvalidSelector -> null
            }
        }
        return unavailableCode(name)
    }

    fun project(tools: JSONArray): JSONArray {
        val projected = AgentToolRequirements.project(tools, privilegedAvailable, appReadableTools, rootAvailable)
        return JSONArray().also { visible ->
            for (index in 0 until projected.length()) {
                val tool = projected.getJSONObject(index)
                val name = tool.getJSONObject("function").getString("name")
                val projectedTool = if (AgentConsolidatedTools.find(name) != null) {
                    AgentConsolidatedTools.filterTool(tool) { member ->
                        unavailableCode(member.legacyName) == null
                    } ?: continue
                } else {
                    if (unavailableCode(name) != null) continue
                    tool
                }
                narrowSwitchTargetsIfNeeded(projectedTool.getJSONObject("function"), name)
                enrichAppFunctionsDescriptionIfNeeded(projectedTool.getJSONObject("function"), name)
                visible.put(projectedTool)
            }
        }
    }

    private fun narrowSwitchTargetsIfNeeded(function: JSONObject, name: String) {
        if (nfcAvailable && nightLightAvailable) return
        val propertyKey = when (name) {
            "get_device_state", "set_device_state", "device_control" -> "target"
            "device_info" -> "switch_target"
            else -> return
        }
        val target = function.optJSONObject("parameters")
            ?.optJSONObject("properties")
            ?.optJSONObject(propertyKey)
            ?: return
        target.put(
            "enum",
            JSONArray(
                SystemStateControls.targets.filterNot {
                    it == "nfc" && !nfcAvailable || it == "night_light" && !nightLightAvailable
                },
            ),
        )
    }

    private fun enrichAppFunctionsDescriptionIfNeeded(function: JSONObject, name: String) {
        val providers = appFunctionProviders
        if (name != AppFunctionsTool.TOOL_NAME || providers.isNullOrEmpty()) return
        val preview = buildString {
            providers.take(MAX_DESCRIPTION_APP_FUNCTION_PROVIDERS).forEachIndexed { index, pkg ->
                if (index > 0) append("、")
                append(pkg)
            }
            if (providers.size > MAX_DESCRIPTION_APP_FUNCTION_PROVIDERS) {
                append(" 等 ").append(providers.size).append(" 个应用")
            }
        }
        val base = function.optString("description")
        function.put("description", "$base 已检测应用：$preview。")
    }

    companion object {
        private const val MAX_DESCRIPTION_APP_FUNCTION_PROVIDERS = 8
        private val PERMISSION_UNAVAILABLE_CODES = setOf(
            "NOTIFICATION_ACCESS_REQUIRED",
            "APP_USAGE_ACCESS_REQUIRED",
            "LOCATION_PERMISSION_REQUIRED",
            "CALENDAR_PERMISSION_REQUIRED",
            "HEALTH_CONNECT_PERMISSION_REQUIRED",
            "NOTES_CLI_ACCESS_REQUIRED",
            "CLOUD_DRIVE_NOT_CONFIGURED",
            "PERSONAL_DATA_PERMISSION_REQUIRED",
        )

        fun isColorOsDevice(): Boolean = Build.MANUFACTURER.lowercase(Locale.ROOT) in
            setOf("oppo", "oneplus", "realme")

        fun capture(context: Context): AgentToolCapabilities {
            val root = RootAccess.state.value
            return AgentToolCapabilities(
                rootAvailable = root.isGranted,
                rootState = root,
                lsposedAvailable = EtaApp.serviceInstance != null,
                adbAvailable = AdbAccess.isEnabled,
                accessibilityAvailable = AgentAccessibilityService.isAvailable(),
                accessibilityRecoveryAvailable = EtaApp.serviceInstance != null &&
                    AccessibilityProtectionClient.isEnabled(context),
                notificationsAllowed = AgentNotificationHistoryService.isEnabled(context),
                usageAllowed = AgentPersonalContextTools.hasUsageAccess(context),
                locationAllowed = context.checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) ==
                    PackageManager.PERMISSION_GRANTED &&
                    (context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
                        context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED),
                colorOs = isColorOsDevice(),
                calendarReadable = io.github.mangi.eta.agent.device.CalendarPermissions.granted(context, false),
                calendarWritable = io.github.mangi.eta.agent.device.CalendarPermissions.granted(context, true),
                flashlightAvailable = context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_FLASH),
                hotspotAvailable = Build.VERSION.SDK_INT >= 36,
                nfcAvailable = context.packageManager.hasSystemFeature(PackageManager.FEATURE_NFC),
                appReadableTools = ToolAccessMap.appFallbackPermissions.keys
                    .filterTo(mutableSetOf()) { tool ->
                        ToolAccessMap.appReadable(tool) { permission ->
                            context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
                        }
                    },
                nightLightAvailable = context.resources.getIdentifier("config_nightDisplayAvailable", "bool", "android").let { it != 0 && context.resources.getBoolean(it) },
                // 与 agent 实际建屏读同一个键；VirtualScreenCoordinator 的 DataStore 冷启动可能是初始 false，
                // 会把已经开启的虚拟屏误报成 VIRTUAL_SCREEN_OFF。
                virtualScreenAvailable = Prefs.isEnabled(Prefs.Keys.AGENT_VIRTUAL_DISPLAY_ENABLED),
                healthConnectGranted = io.github.mangi.eta.agent.device.HealthConnectAccess.granted(context),
                notesCliConfigured = io.github.mangi.eta.agent.notes.VivoNotesCli.configured(context),
                cloudDrives = io.github.mangi.eta.data.repository.CloudDriveStore.connected(context),
                appFunctionsSdkSupported = Build.VERSION.SDK_INT >= 36,
                appFunctionsNativeReady = AppFunctionNativeBridge.isNativeReady(context),
                appFunctionProviders = if (Build.VERSION.SDK_INT >= 36) {
                    AppFunctionNativeBridge.listInstalledProviderPackages(context)
                } else {
                    emptyList()
                },
            )
        }
    }
}
