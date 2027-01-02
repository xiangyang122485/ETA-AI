package io.github.mangi.eta.config

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import io.github.libxposed.service.XposedService
import io.github.mangi.eta.agent.context.PersonalSearchTools
import io.github.mangi.eta.agent.tool.AgentConsolidatedTools
import io.github.mangi.eta.agent.model.AgentPromptPreset
import io.github.mangi.eta.agent.model.catalog.AgentFileToolCatalog
import io.github.mangi.eta.agent.model.catalog.AgentPhoneToolCatalog
import io.github.mangi.eta.agent.model.catalog.AgentTerminalToolCatalog
import io.github.mangi.eta.data.model.ReasoningEffort
import org.json.JSONArray

/**
 * 模块配置中枢。
 *
 * - Hook 进程（system_server / SystemUI / Google / 识屏与系统记忆等）在模块加载时调用
 *   [attachRemote]，缓存框架提供的只读 [SharedPreferences]；之后所有拦截回调用 [isEnabled]
 *   读取当前进程持有的 remote preferences。
 * - Eta Runtime 自己消费的开关保存在 App 私有配置中，不依赖 Xposed Service。
 * - Hook 消费的开关通过 [remotePreferencesForUi] 写入 RemotePreferences；
 *   XposedService 未就绪时不提供本地假 fallback。
 *
 * 基于 libxposed API 102 的 [io.github.libxposed.api.XposedInterface.getRemotePreferences]
 * 与 service 102 的 [XposedService.getRemotePreferences]，两端共用同一 group。
 */
internal object Prefs {

    /** 远程配置组名，UI 写入与 Hook 读取必须一致。 */
    const val GROUP = "eta_prefs"

    private const val LOCAL_AGENT_GROUP = "eta_agent_preferences"

    /** 所有功能开关 key。默认值按功能风险独立定义。 */
    object Keys {
        const val POWER_KEY_ASSISTANT_TARGET = "power_key_assistant_target"
        // 兼容旧版布尔协议；新 UI 不再写入，缺少三态配置时 true 仍表示 Gemini。
        const val POWER_KEY_TAKEOVER = "power_key_takeover"
        const val ASSISTANT_AUTO_CONFIG = "assistant_auto_config"
        const val GESTURE_BAR_CIRCLE_TO_SEARCH = "gesture_bar_circle_to_search"
        const val DOUBLE_FINGER_CIRCLE_TO_SEARCH = "double_finger_circle_to_search"
        const val AGENT_TERMINAL_TOOLS = "agent_terminal_tools"
        const val AGENT_BROWSER_TOOLS = "agent_browser_tools"
        const val AGENT_KNOWLEDGE_TOOLS = "agent_knowledge_tools"
        const val AGENT_CLOUD_DRIVE_TOOLS = "agent_cloud_drive_tools"
        const val AGENT_DEVICE_DIRECT_TOOLS = "agent_device_direct_tools"
        const val AGENT_DEVICE_SENSITIVE_READ_TOOLS = "agent_device_sensitive_read_tools"
        const val AGENT_DEVICE_SENSITIVE_ACTION_TOOLS = "agent_device_sensitive_action_tools"
        const val AGENT_THINKING_ENABLED = "agent_thinking_enabled"
        const val AGENT_DEFAULT_REASONING_EFFORT = "agent_default_reasoning_effort"
        const val AGENT_AUTO_COMPACTION_ENABLED = "agent_auto_compaction_enabled"
        const val AGENT_THINKING_TRANSLATION = "agent_thinking_translation"
        const val AGENT_DEFAULT_AGENT_PRESET = "agent_default_agent_preset"
        const val AGENT_THINKING_TRANSLATION_PROVIDER = "agent_thinking_translation_provider"
        const val AGENT_IME_ISOLATION = "agent_ime_isolation"
        const val AGENT_SUBAGENT_ENABLED = "agent_subagent_enabled"
        /** 智能体团队模式：开启后主代理获得共享任务板与团队协作工具。 */
        const val AGENT_TEAM_MODE = "agent_team_mode"
        const val GITHUB_WORK_SOURCE_TOKEN = "github_work_source_token"
        const val AGENT_VIRTUAL_DISPLAY_ENABLED = "agent_virtual_display_enabled"
        const val AGENT_KEEP_SCREEN_ON_ENABLED = "agent_keep_screen_on_enabled"
        const val AGENT_MIND_ENABLED = "agent_mind_enabled"
        const val AGENT_MIND_MULTI_SOURCE_ENABLED = "agent_mind_multi_source_enabled"
        const val AGENT_MIND_PROACTIVE_NOTIFICATIONS_ENABLED = "agent_mind_proactive_notifications_enabled"
        const val AGENT_MIND_EXCLUDED_PACKAGES_JSON = "agent_mind_excluded_packages_json"

        /** 进化总开关：关闭后不再复盘任务，也不启用下面三项功能。 */
        const val AGENT_EVOLUTION_ENABLED = "agent_evolution_enabled"

        /** 经验开关：关闭后不再提炼教训，也不再注入已有教训。 */
        const val AGENT_EVOLUTION_LESSONS_ENABLED = "agent_evolution_lessons_enabled"

        /** 技能起草开关：关闭后不再把流程写成技能；已起草的技能仍可在技能列表里管理。 */
        const val AGENT_EVOLUTION_SKILL_DRAFT_ENABLED = "agent_evolution_skill_draft_enabled"

        /** 自附加规则开关：关闭后不再把规则写进提示，也不再生成新版本。 */
        const val AGENT_EVOLUTION_SELF_RULES_ENABLED = "agent_evolution_self_rules_enabled"

        const val AGENT_RUNTIME_CONFIG_JSON = "agent_runtime_config_json"
        const val AGENT_DISABLED_TOOLS_JSON = "agent_disabled_tools_json"

        /** 审批档位；值是 [AgentApprovalMode.persistedValue]。只由 App 自己消费，不参与 Hook 同步。 */
        const val AGENT_APPROVAL_MODE = "agent_approval_mode"

        /** 设备安全保护总开关；默认关闭，必须由用户显式开启后内置规则才生效。 */
        const val AGENT_DEVICE_SECURITY_ENABLED = "agent_device_security_enabled"

        /** 设备安全保护档位；值是 [DeviceSecurityMode.persistedValue]。只由 App 自己消费，不参与 Hook 同步。 */
        const val AGENT_DEVICE_SECURITY_MODE = "agent_device_security_mode"

        /** Beta：自动审批档下用当前模型复核原本需要确认的操作；只由 App 消费。 */
        const val AGENT_APPROVAL_AUTO_REVIEW = "agent_approval_auto_review"

        /** OpenAI 协议模型的 Fast 模式：请求携带 service_tier=fast；只由 App 消费。 */
        const val AGENT_FAST_MODE = "agent_fast_mode"

        /** 提示词预设；值是 [io.github.mangi.eta.agent.model.AgentPromptPreset.id]，缺省为 default。 */
        const val AGENT_PROMPT_PRESET = "agent_prompt_preset"

        /** 用户给助手起的名字；为空时不注入身份称呼段。 */
        const val AGENT_ASSISTANT_NAME = "agent_assistant_name"

        /** 用户希望被如何称呼；为空时不注入称呼。 */
        const val AGENT_USER_APPELLATION = "agent_user_appellation"

        /** 用户希望助手长期遵守的要求；只在 App 内保存并随每次运行注入。 */
        const val AGENT_USER_INSTRUCTIONS = "agent_user_instructions"

        /** 开发者选项：全局覆盖“身份与规则”段；未写入时使用内置提示词。 */
        const val DEV_CORE_RULES_OVERRIDE = "dev_core_rules_override"

        /** 开发者选项：按当前执行身份覆盖“运行身份”说明；未写入时使用内置文案。 */
        const val DEV_PRIVILEGE_ROOT_OVERRIDE = "dev_privilege_root_override"
        const val DEV_PRIVILEGE_ADB_OVERRIDE = "dev_privilege_adb_override"
        const val DEV_PRIVILEGE_NONE_OVERRIDE = "dev_privilege_none_override"

        /** 开发者选项：覆盖“运行环境”段；未写入时使用内置文案。 */
        const val DEV_RUN_ENVIRONMENT_OVERRIDE = "dev_run_environment_override"

        /** 开发者选项：覆盖“安全边界”段；未写入时使用内置文案。 */
        const val DEV_HARD_BOUNDARY_OVERRIDE = "dev_hard_boundary_override"

        /** 新会话空页面展示的欢迎语；不写入对话上下文。 */
        const val AGENT_WELCOME_MESSAGE = "agent_welcome_message"

        /** 是否在对话流里显示写入与编辑文件的步骤。 */
        const val AGENT_SHOW_FILE_CHANGES = "agent_show_file_changes"

        /** 模型回复期间用户再发消息的处理方式；值是 [AgentSendMode.persistedValue]。 */
        const val AGENT_SEND_MODE = "agent_send_mode"

        /** 用户点开的链接去内置浏览器还是系统浏览器；值是 [LinkBrowserTarget.persistedValue]。 */
        const val BROWSER_LINK_TARGET = "browser_link_target"

        /** 开机后自动打开 Eta；只由 App 消费，不参与 Hook 同步。 */
        const val APP_BOOT_AUTOSTART = "app_boot_autostart"

        /** 开关打开的时刻；用来判断打开之后是否已经经历过重启。 */
        const val APP_BOOT_AUTOSTART_ENABLED_AT = "app_boot_autostart_enabled_at"

        /** 最近一次收到 BOOT_COMPLETED 的时刻；只作诊断，不能证明界面被拉起。 */
        const val APP_BOOT_LAST_COMPLETED_AT = "app_boot_last_completed_at"

        /** 最近一次由开机广播真正拉起主界面的时刻；这是自启动生效的证据。 */
        const val APP_BOOT_VERIFIED_AT = "app_boot_verified_at"

        /** 全部布尔开关及其默认值。 */
        val BOOLEAN_DEFAULTS: Map<String, Boolean> = mapOf(
            POWER_KEY_TAKEOVER to false,
            ASSISTANT_AUTO_CONFIG to false,
            GESTURE_BAR_CIRCLE_TO_SEARCH to true,
            DOUBLE_FINGER_CIRCLE_TO_SEARCH to false,
            AGENT_TERMINAL_TOOLS to true,
            AGENT_BROWSER_TOOLS to true,
            AGENT_KNOWLEDGE_TOOLS to true,
            AGENT_CLOUD_DRIVE_TOOLS to true,
            AGENT_DEVICE_DIRECT_TOOLS to true,
            AGENT_DEVICE_SENSITIVE_READ_TOOLS to true,
            AGENT_DEVICE_SENSITIVE_ACTION_TOOLS to true,
            AGENT_THINKING_ENABLED to true,
            AGENT_AUTO_COMPACTION_ENABLED to true,
            AGENT_THINKING_TRANSLATION to true,
            AGENT_IME_ISOLATION to true,
            AGENT_SUBAGENT_ENABLED to true,
            AGENT_TEAM_MODE to false,
            AGENT_VIRTUAL_DISPLAY_ENABLED to true,
            AGENT_KEEP_SCREEN_ON_ENABLED to true,
            AGENT_MIND_ENABLED to true,
            AGENT_MIND_MULTI_SOURCE_ENABLED to true,
            AGENT_MIND_PROACTIVE_NOTIFICATIONS_ENABLED to true,
            AGENT_EVOLUTION_ENABLED to true,
            AGENT_EVOLUTION_LESSONS_ENABLED to true,
            AGENT_EVOLUTION_SKILL_DRAFT_ENABLED to true,
            AGENT_EVOLUTION_SELF_RULES_ENABLED to true,
            AGENT_SHOW_FILE_CHANGES to true,
            AGENT_APPROVAL_AUTO_REVIEW to false,
            AGENT_DEVICE_SECURITY_ENABLED to false,
            AGENT_FAST_MODE to false,
            APP_BOOT_AUTOSTART to false,
        )

        /** 由 Eta Runtime 最终裁决、不要求 Xposed 框架在线的开关。 */
        val LOCAL_AGENT_KEYS: Set<String> = setOf(
            AGENT_TERMINAL_TOOLS,
            AGENT_BROWSER_TOOLS,
            AGENT_KNOWLEDGE_TOOLS,
            AGENT_CLOUD_DRIVE_TOOLS,
            AGENT_DEVICE_DIRECT_TOOLS,
            AGENT_DEVICE_SENSITIVE_READ_TOOLS,
            AGENT_DEVICE_SENSITIVE_ACTION_TOOLS,
            AGENT_THINKING_ENABLED,
            AGENT_AUTO_COMPACTION_ENABLED,
            AGENT_THINKING_TRANSLATION,
            AGENT_IME_ISOLATION,
            AGENT_SUBAGENT_ENABLED,
            AGENT_TEAM_MODE,
            AGENT_VIRTUAL_DISPLAY_ENABLED,
            AGENT_KEEP_SCREEN_ON_ENABLED,
            AGENT_MIND_ENABLED,
            AGENT_MIND_MULTI_SOURCE_ENABLED,
            AGENT_MIND_PROACTIVE_NOTIFICATIONS_ENABLED,
            AGENT_EVOLUTION_ENABLED,
            AGENT_EVOLUTION_LESSONS_ENABLED,
            AGENT_EVOLUTION_SKILL_DRAFT_ENABLED,
            AGENT_EVOLUTION_SELF_RULES_ENABLED,
            AGENT_SHOW_FILE_CHANGES,
            AGENT_APPROVAL_AUTO_REVIEW,
            AGENT_FAST_MODE,
            AGENT_DEVICE_SECURITY_ENABLED,
        )
    }

    /** Hook 进程缓存的只读 remote preferences，由 ModuleMain 在 onModuleLoaded 注入。 */
    @Volatile
    private var remote: SharedPreferences? = null

    /** system_server 进程内经直连控制广播更新的实时助理配置覆写，用于兜底远端推送失步。 */
    @Volatile
    private var livePowerAssistantTarget: PowerAssistantTarget? = null

    @Volatile
    private var liveAssistantAutoConfig: Boolean? = null

    @Volatile
    private var lastLiveAssistantSyncUptimeMs: Long = 0L

    @Volatile
    private var localAgent: SharedPreferences? = null

    /** App 进程调用：初始化不依赖 Xposed Service 的 Agent 配置。 */
    fun initLocal(context: Context) {
        if (localAgent == null) {
            synchronized(this) {
                if (localAgent == null) {
                    localAgent = context.applicationContext.getSharedPreferences(
                        LOCAL_AGENT_GROUP,
                        Context.MODE_PRIVATE,
                    ).also(::migrateLegacyGroupSwitchesIfNeeded)
                }
            }
        }
    }

    /** Hook 进程调用：缓存框架提供的只读 SharedPreferences。 */
    fun attachRemote(prefs: SharedPreferences?) {
        remote = prefs
        livePowerAssistantTarget = null
        liveAssistantAutoConfig = null
        lastLiveAssistantSyncUptimeMs = 0L
    }

    /**
     * system_server 收到经认证的直连同步广播后即时生效，
     * 避免热更新或框架推送异常导致电源键热路径与默认助理校正继续读到旧快照。
     */
    fun applyLiveAssistantSelection(
        target: PowerAssistantTarget,
        autoConfig: Boolean,
        nowUptimeMs: Long = SystemClock.uptimeMillis(),
    ) {
        livePowerAssistantTarget = target
        liveAssistantAutoConfig = autoConfig
        lastLiveAssistantSyncUptimeMs = nowUptimeMs
    }

    /**
     * 当 RemotePreferences 自身仍能正常回调时，在防乱序窗口之外放开对应键的实时覆写，
     * 保持双通道长期一致，同时避免延迟到达的旧 oneway 推送覆盖较新的直连切换。
     */
    fun onRemoteAssistantPreferenceChanged(
        key: String?,
        nowUptimeMs: Long = SystemClock.uptimeMillis(),
    ): Boolean {
        val lastSync = lastLiveAssistantSyncUptimeMs
        if (lastSync > 0L && nowUptimeMs - lastSync in 0L until LIVE_ASSISTANT_OVERRIDE_GRACE_MS) {
            return false
        }
        when (key) {
            Keys.POWER_KEY_ASSISTANT_TARGET -> livePowerAssistantTarget = null
            Keys.ASSISTANT_AUTO_CONFIG -> liveAssistantAutoConfig = null
            null -> {
                livePowerAssistantTarget = null
                liveAssistantAutoConfig = null
            }
        }
        return true
    }

    /** Hook 进程监听框架下发的配置变化；listener 必须由调用方在进程生命周期内强引用。 */
    fun registerRemoteListener(listener: SharedPreferences.OnSharedPreferenceChangeListener): Boolean {
        val preferences = remote ?: return false
        preferences.registerOnSharedPreferenceChangeListener(listener)
        return true
    }

    /**
     * 读取布尔开关。remote 不可用（框架未注入或调用失败）时回退各功能自己的默认值；
     * 默认值与设置页展示保持一致。
     */
    fun isEnabled(key: String): Boolean {
        if (key == Keys.ASSISTANT_AUTO_CONFIG) {
            liveAssistantAutoConfig?.let { return it }
        }
        val default = Keys.BOOLEAN_DEFAULTS[key] ?: true
        val preferences = if (key in Keys.LOCAL_AGENT_KEYS) localAgent ?: remote else remote
        return preferences?.getBoolean(key, default) ?: default
    }

    fun getString(key: String): String {
        return remote?.getString(key, "") ?: ""
    }

    /**
     * 用户点开的链接去内置浏览器还是系统浏览器。这一项只有 App 自己消费，不参与 Hook 同步，
     * 所以只读本地配置；没写过（含本地配置尚未初始化）时按默认档位。
     */
    fun linkBrowserTarget(): LinkBrowserTarget = linkBrowserTarget(localAgent)

    /**
     * 当前审批档位。和链接落点一样只由 App 裁决，所以只读本地配置；没写过时按默认档（完全访问）。
     */
    fun agentApprovalMode(): AgentApprovalMode = agentApprovalMode(localAgent)

    fun agentApprovalMode(preferences: SharedPreferences?): AgentApprovalMode =
        AgentApprovalMode.resolve(
            runCatching { preferences?.getString(Keys.AGENT_APPROVAL_MODE, null) }.getOrNull(),
        )

    /** 设备安全保护总开关；默认关闭，只有用户显式开启后规则才会生效。 */
    fun deviceSecurityEnabled(): Boolean = deviceSecurityEnabled(localAgent)

    fun deviceSecurityEnabled(preferences: SharedPreferences?): Boolean =
        runCatching { preferences?.getBoolean(Keys.AGENT_DEVICE_SECURITY_ENABLED, false) }.getOrNull() ?: false

    /** 当前设备安全保护档位；只读本地配置，没写过或值非法时按默认档（均衡）。 */
    fun deviceSecurityMode(): DeviceSecurityMode = deviceSecurityMode(localAgent)

    fun deviceSecurityMode(preferences: SharedPreferences?): DeviceSecurityMode =
        DeviceSecurityMode.resolve(
            runCatching { preferences?.getString(Keys.AGENT_DEVICE_SECURITY_MODE, null) }.getOrNull(),
        )

    /** 当前提示词预设；只读本地配置，没写过或值非法时回到默认预设。 */
    fun agentPromptPreset(): AgentPromptPreset = agentPromptPreset(localAgent)

    fun agentPromptPreset(preferences: SharedPreferences?): AgentPromptPreset =
        AgentPromptPreset.resolve(
            runCatching { preferences?.getString(Keys.AGENT_PROMPT_PRESET, null) }.getOrNull(),
        )

    fun linkBrowserTarget(preferences: SharedPreferences?): LinkBrowserTarget =
        LinkBrowserTarget.resolve(
            runCatching { preferences?.getString(Keys.BROWSER_LINK_TARGET, null) }.getOrNull(),
        )

    /** 用户设定的助手名字；只读本地配置，未设置时为空串。 */
    fun assistantName(preferences: SharedPreferences? = localAgent): String =
        runCatching { preferences?.getString(Keys.AGENT_ASSISTANT_NAME, null) }.getOrNull().orEmpty()

    /** 用户希望被如何称呼；只读本地配置，未设置时为空串。 */
    fun userAppellation(preferences: SharedPreferences? = localAgent): String =
        runCatching { preferences?.getString(Keys.AGENT_USER_APPELLATION, null) }.getOrNull().orEmpty()

    /** 用户长期要求；只读本地配置，未设置时为空串。 */
    fun userInstructions(preferences: SharedPreferences? = localAgent): String =
        runCatching { preferences?.getString(Keys.AGENT_USER_INSTRUCTIONS, null) }.getOrNull().orEmpty()

    /** 开发者选项里的“身份与规则”覆盖；未写入（null）表示使用内置提示词，空串表示显式清空。 */
    fun devCoreRulesOverride(preferences: SharedPreferences? = localAgent): String? =
        runCatching { preferences?.getString(Keys.DEV_CORE_RULES_OVERRIDE, null) }.getOrNull()

    /** 开发者选项：某档执行身份下的“运行身份”覆盖；未写入时返回 null。 */
    fun devPrivilegeOverride(key: String, preferences: SharedPreferences? = localAgent): String? =
        runCatching { preferences?.getString(key, null) }.getOrNull()

    /** 开发者选项：“运行环境”覆盖；未写入时返回 null。 */
    fun devRunEnvironmentOverride(preferences: SharedPreferences? = localAgent): String? =
        runCatching { preferences?.getString(Keys.DEV_RUN_ENVIRONMENT_OVERRIDE, null) }.getOrNull()

    /** 开发者选项：“安全边界”覆盖；未写入时返回 null。 */
    fun devHardBoundaryOverride(preferences: SharedPreferences? = localAgent): String? =
        runCatching { preferences?.getString(Keys.DEV_HARD_BOUNDARY_OVERRIDE, null) }.getOrNull()

    /** 新会话欢迎语；只读本地配置，未设置时为空串。 */
    fun welcomeMessage(preferences: SharedPreferences? = localAgent): String =
        runCatching { preferences?.getString(Keys.AGENT_WELCOME_MESSAGE, null) }.getOrNull().orEmpty()

    /** 模型回复期间再发消息的处理方式；只读本地配置，未写过时按排队。 */
    fun agentSendMode(): AgentSendMode = agentSendMode(localAgent)

    fun agentSendMode(preferences: SharedPreferences?): AgentSendMode =
        AgentSendMode.resolve(
            runCatching { preferences?.getString(Keys.AGENT_SEND_MODE, null) }.getOrNull(),
        )

    fun defaultReasoningEffort(
        preferences: SharedPreferences? = localAgent ?: remote,
    ): ReasoningEffort {
        val raw = runCatching {
            preferences?.getString(Keys.AGENT_DEFAULT_REASONING_EFFORT, null)
        }.getOrNull()
        val parsed = ReasoningEffort.fromWireValue(raw)
        return if (parsed != null && parsed != ReasoningEffort.OFF) parsed else ReasoningEffort.DEFAULT
    }

    fun powerAssistantTarget(): PowerAssistantTarget =
        livePowerAssistantTarget ?: powerAssistantTarget(remote)
    /** 思考内容翻译服务：默认 auto 依次尝试多个免登录联网翻译接口。 */
    fun thinkingTranslationProvider(
        preferences: SharedPreferences? = localAgent ?: remote,
    ): String = runCatching {
        preferences?.getString(Keys.AGENT_THINKING_TRANSLATION_PROVIDER, null)
    }.getOrNull()?.takeIf {
        it in setOf("auto", "bing", "google", "mymemory", "mozhi", "libretranslate")
    } ?: "auto"

    /** 新会话默认 Agent 预设 id；没有保存过时回落到标准预设。 */
    fun defaultAgentPresetId(
        preferences: SharedPreferences? = localAgent ?: remote,
    ): String = runCatching {
        preferences?.getString(Keys.AGENT_DEFAULT_AGENT_PRESET, null)
    }.getOrNull()?.takeIf { it.isNotBlank() } ?: "standard"

    fun powerAssistantTarget(): PowerAssistantTarget = powerAssistantTarget(remote)


    fun powerAssistantTarget(preferences: SharedPreferences?): PowerAssistantTarget {
        val persistedValue = runCatching {
            preferences?.getString(Keys.POWER_KEY_ASSISTANT_TARGET, null)
        }.getOrNull()
        val legacyDefault = Keys.BOOLEAN_DEFAULTS.getValue(Keys.POWER_KEY_TAKEOVER)
        val legacyTakeover = runCatching {
            preferences?.getBoolean(Keys.POWER_KEY_TAKEOVER, legacyDefault)
        }.getOrNull() ?: legacyDefault
        return PowerAssistantTarget.resolve(persistedValue, legacyTakeover)
    }

    @Volatile
    private var cachedRemoteService: XposedService? = null

    @Volatile
    private var cachedRemotePrefs: SharedPreferences? = null

    /**
     * 仅从进程内缓存读取已绑定服务的 RemotePreferences，避免 UI 首帧在主线程触发同步 Binder。
     */
    fun cachedRemotePreferencesForUi(service: XposedService?): SharedPreferences? {
        if (service == null) return null
        return cachedRemotePrefs?.takeIf { cachedRemoteService === service }
    }

    /**
     * UI 进程获取可写的 RemotePreferences。
     *
     * [XposedService.getRemotePreferences] 的 commit 会同步等待 binder 提交到 LSPosed
     * 数据库，失败返回 false；service 未就绪时返回 null，让 UI 保持不可写。
     */
    fun remotePreferencesForUi(service: XposedService?): SharedPreferences? {
        if (service == null) {
            cachedRemoteService = null
            cachedRemotePrefs = null
            return null
        }
        cachedRemotePrefs?.takeIf { cachedRemoteService === service }?.let { return it }
        return runCatching { service.getRemotePreferences(GROUP) }
            .getOrNull()
            ?.also { resolved ->
                cachedRemoteService = service
                cachedRemotePrefs = resolved
            }
    }

    /** Eta 设置页与 Runtime 使用的本地 Agent 配置，不依赖 LSPosed。 */
    fun localAgentPreferences(): SharedPreferences? = localAgent

    /** 开机自启动开关；只在本地配置里读写，系统广播进程不依赖框架。 */
    fun bootAutostartEnabled(): Boolean =
        runCatching {
            localAgent?.getBoolean(Keys.APP_BOOT_AUTOSTART, false)
        }.getOrNull() ?: false

    fun setBootAutostartEnabled(enabled: Boolean): Boolean =
        runCatching {
            localAgent?.edit()?.putBoolean(Keys.APP_BOOT_AUTOSTART, enabled)?.commit()
        }.getOrNull() ?: false

    fun bootAutostartEnabledAt(): Long =
        runCatching { localAgent?.getLong(Keys.APP_BOOT_AUTOSTART_ENABLED_AT, 0L) }.getOrNull() ?: 0L

    fun setBootAutostartEnabledAt(atMs: Long): Boolean =
        runCatching {
            localAgent?.edit()?.putLong(Keys.APP_BOOT_AUTOSTART_ENABLED_AT, atMs)?.commit()
        }.getOrNull() ?: false

    fun lastBootCompletedAt(): Long =
        runCatching { localAgent?.getLong(Keys.APP_BOOT_LAST_COMPLETED_AT, 0L) }.getOrNull() ?: 0L

    fun markBootCompleted() {
        runCatching {
            localAgent?.edit()?.putLong(Keys.APP_BOOT_LAST_COMPLETED_AT, System.currentTimeMillis())?.commit()
        }
    }

    fun bootVerifiedAt(): Long =
        runCatching { localAgent?.getLong(Keys.APP_BOOT_VERIFIED_AT, 0L) }.getOrNull() ?: 0L

    fun markBootVerified() {
        runCatching {
            localAgent?.edit()?.putLong(Keys.APP_BOOT_VERIFIED_AT, System.currentTimeMillis())?.commit()
        }
    }

    /**
     * 首次升级优先把已有 RemotePreferences 值迁入本地；之后本地值是事实源，并在框架
     * 可用时回写远端，让仍在目标进程中组装请求的 Hook 入口拿到一致的初始配置。
     */
    fun reconcileAgentPreferences(service: XposedService?) {
        val local = localAgent ?: return
        val remotePreferences = remotePreferencesForUi(service) ?: return
        val localEditor = local.edit()
        val remoteEditor = remotePreferences.edit()
        var updateLocal = false
        var updateRemote = false

        Keys.LOCAL_AGENT_KEYS.forEach { key ->
            val default = Keys.BOOLEAN_DEFAULTS.getValue(key)
            when {
                local.contains(key) -> {
                    remoteEditor.putBoolean(key, local.getBoolean(key, default))
                    updateRemote = true
                }
                remotePreferences.contains(key) -> {
                    localEditor.putBoolean(key, remotePreferences.getBoolean(key, default))
                    updateLocal = true
                }
            }
        }
        when {
            local.contains(Keys.AGENT_DISABLED_TOOLS_JSON) -> {
                remoteEditor.putString(
                    Keys.AGENT_DISABLED_TOOLS_JSON,
                    local.getString(Keys.AGENT_DISABLED_TOOLS_JSON, "[]"),
                )
                updateRemote = true
            }
            remotePreferences.contains(Keys.AGENT_DISABLED_TOOLS_JSON) -> {
                localEditor.putString(
                    Keys.AGENT_DISABLED_TOOLS_JSON,
                    remotePreferences.getString(Keys.AGENT_DISABLED_TOOLS_JSON, "[]"),
                )
                updateLocal = true
            }
        }
        when {
            local.contains(Keys.AGENT_MIND_EXCLUDED_PACKAGES_JSON) -> {
                remoteEditor.putString(
                    Keys.AGENT_MIND_EXCLUDED_PACKAGES_JSON,
                    local.getString(Keys.AGENT_MIND_EXCLUDED_PACKAGES_JSON, "[]"),
                )
                updateRemote = true
            }
            remotePreferences.contains(Keys.AGENT_MIND_EXCLUDED_PACKAGES_JSON) -> {
                localEditor.putString(
                    Keys.AGENT_MIND_EXCLUDED_PACKAGES_JSON,
                    remotePreferences.getString(Keys.AGENT_MIND_EXCLUDED_PACKAGES_JSON, "[]"),
                )
                updateLocal = true
            }
        }
        if (updateLocal) localEditor.commit()
        // 远端那一次 commit 是同步 binder 写进 LSPosed 的库，会失败也可能返回 false。
        // 整条链的成败只有这一处能看见：吞掉之后界面留着新值、被注入的进程按旧值干活，
        // 看上去像"设置自己丢了"，而日志里一个字都没有。
        if (updateRemote) {
            runCatching { remoteEditor.commit() }
                .onFailure { error ->
                    io.github.mangi.eta.core.AndroidAgentLogger.warn(
                        "Prefs remote agent write failed: ${error.javaClass.simpleName}: ${error.message}",
                    )
                }
                .onSuccess { committed ->
                    if (!committed) {
                        io.github.mangi.eta.core.AndroidAgentLogger.warn("Prefs remote agent write rejected by provider (commit=false)")
                    }
                }
        }
    }

    fun isMindEnabled(): Boolean = isEnabled(Keys.AGENT_MIND_ENABLED)

    fun isMindMultiSourceEnabled(): Boolean = isEnabled(Keys.AGENT_MIND_MULTI_SOURCE_ENABLED)

    fun isMindProactiveNotificationsEnabled(): Boolean =
        isEnabled(Keys.AGENT_MIND_PROACTIVE_NOTIFICATIONS_ENABLED)

    fun mindExcludedPackages(
        preferences: SharedPreferences? = localAgent ?: remote,
    ): Set<String> {
        val prefs = preferences ?: return DEFAULT_MIND_EXCLUDED_PACKAGES
        if (!prefs.contains(Keys.AGENT_MIND_EXCLUDED_PACKAGES_JSON)) {
            return DEFAULT_MIND_EXCLUDED_PACKAGES
        }
        val raw = runCatching {
            prefs.getString(Keys.AGENT_MIND_EXCLUDED_PACKAGES_JSON, null)
        }.getOrNull() ?: return DEFAULT_MIND_EXCLUDED_PACKAGES
        return runCatching {
            val array = JSONArray(raw)
            buildSet(array.length()) {
                for (index in 0 until array.length()) {
                    val pkg = array.optString(index).trim()
                    if (pkg.isNotEmpty()) add(pkg)
                }
            }
        }.getOrDefault(DEFAULT_MIND_EXCLUDED_PACKAGES)
    }

    fun syncMindPreferences(
        enabled: Boolean,
        multiSourceEnabled: Boolean,
        proactiveNotificationsEnabled: Boolean,
        excludedPackages: Set<String>,
    ) {
        val local = localAgent ?: return
        local.edit()
            .putBoolean(Keys.AGENT_MIND_ENABLED, enabled)
            .putBoolean(Keys.AGENT_MIND_MULTI_SOURCE_ENABLED, multiSourceEnabled)
            .putBoolean(Keys.AGENT_MIND_PROACTIVE_NOTIFICATIONS_ENABLED, proactiveNotificationsEnabled)
            .putString(
                Keys.AGENT_MIND_EXCLUDED_PACKAGES_JSON,
                JSONArray(excludedPackages.sorted()).toString(),
            )
            .apply()
    }

    /** 将运行时工具名映射为工具列表中的主开关标识，确保同一能力的不同动作变体受同一开关约束。 */
    fun canonicalToolSwitchId(toolName: String): String = when (toolName) {
        "tap" -> "tap_area"
        "long_press_element" -> "long_press"
        "scroll_element" -> "scroll"
        "scroll_find" -> "scroll"
        "set_wheel" -> "scroll"
        "input_text", "replace_text", "clear_text", "paste_text" -> "type_text"
        "wait", "wait_for_package" -> "wait_for_text"
        "browser_read", "browser_interact", "browser_screenshot" -> "browser_use"
        "search_coloros_notes" -> "search_notes"
        "search_coloros_memories" -> "search_system_memories"
        else -> PersonalSearchTools.canonical(toolName)
    }

    fun disabledTools(preferences: SharedPreferences? = localAgent ?: remote): Set<String> {
        val raw = runCatching {
            preferences?.getString(Keys.AGENT_DISABLED_TOOLS_JSON, null)
        }.getOrNull().orEmpty()
        if (raw.isBlank()) return emptySet()
        return runCatching {
            val array = JSONArray(raw)
            buildSet(array.length()) {
                for (index in 0 until array.length()) {
                    val item = array.optString(index).trim()
                    if (item.isNotEmpty()) add(item)
                }
            }
        }.getOrDefault(emptySet())
    }

    fun isToolEnabledInSet(toolName: String, disabled: Set<String>): Boolean {
        if (disabled.isEmpty()) return true
        val canonical = canonicalToolSwitchId(toolName)
        if (toolName in disabled || canonical in disabled) return false
        AgentConsolidatedTools.parentOf(toolName)?.let { parent ->
            if (parent.name in disabled) return false
        }
        if (AgentConsolidatedTools.find(toolName) != null) {
            val legacyChildren = AgentConsolidatedTools.legacyToolNamesFor(toolName)
            if (legacyChildren.isNotEmpty() && legacyChildren.all { child ->
                    child in disabled || canonicalToolSwitchId(child) in disabled
                }
            ) {
                return false
            }
        }
        return true
    }

    fun isToolEnabled(
        toolName: String,
        preferences: SharedPreferences? = localAgent ?: remote,
    ): Boolean = isToolEnabledInSet(toolName, disabledTools(preferences))

    fun applyToolToggle(
        current: Set<String>,
        toolNames: Collection<String>,
        enabled: Boolean,
    ): Set<String> = current.toMutableSet().apply {
        toolNames.forEach { rawName ->
            val parentSpec = AgentConsolidatedTools.find(rawName)
            if (parentSpec != null) {
                if (enabled) {
                    remove(rawName)
                    remove(canonicalToolSwitchId(rawName))
                    parentSpec.legacyNames.forEach { child ->
                        remove(child)
                        remove(canonicalToolSwitchId(child))
                    }
                } else {
                    add(rawName)
                }
            } else {
                val canonical = canonicalToolSwitchId(rawName)
                if (enabled) {
                    remove(rawName)
                    remove(canonical)
                    val parent = AgentConsolidatedTools.parentOf(rawName)
                    if (parent != null && parent.name in this) {
                        remove(parent.name)
                        parent.members.forEach { sibling ->
                            val siblingId = canonicalToolSwitchId(sibling.legacyName)
                            if (siblingId != canonical) add(siblingId)
                        }
                    }
                } else {
                    add(canonical)
                }
            }
        }
    }

    fun setToolEnabled(
        toolName: String,
        enabled: Boolean,
        service: XposedService? = null,
    ): Boolean = setToolsEnabled(listOf(toolName), enabled, service)

    fun setToolsEnabled(
        toolNames: Collection<String>,
        enabled: Boolean,
        service: XposedService? = null,
    ): Boolean {
        val local = localAgent ?: return false
        val updated = applyToolToggle(disabledTools(local), toolNames, enabled)
        val encoded = JSONArray(updated.sorted()).toString()
        val editor = local.edit().putString(Keys.AGENT_DISABLED_TOOLS_JSON, encoded)
        LEGACY_TOOL_GROUP_KEYS.forEach { key ->
            if (local.contains(key) && !local.getBoolean(key, true)) {
                editor.putBoolean(key, true)
            }
        }
        val committed = runCatching { editor.commit() }.getOrDefault(false)
        if (committed && service != null) {
            reconcileAgentPreferences(service)
        }
        return committed
    }

    private fun migrateLegacyGroupSwitchesIfNeeded(local: SharedPreferences) {
        if (local.contains(Keys.AGENT_DISABLED_TOOLS_JSON)) return
        val disabledLegacyGroups = LEGACY_TOOL_GROUP_KEYS.filter { key ->
            local.contains(key) && !local.getBoolean(key, true)
        }
        if (disabledLegacyGroups.isEmpty()) return
        val migratedDisabled = linkedSetOf<String>()
        if (Keys.AGENT_BROWSER_TOOLS in disabledLegacyGroups) {
            migratedDisabled += listOf("web_search", "fetch_url", "browser_use")
        }
        if (Keys.AGENT_TERMINAL_TOOLS in disabledLegacyGroups) {
            migratedDisabled += AgentTerminalToolCatalog.names
            migratedDisabled += AgentFileToolCatalog.names
            migratedDisabled += "read_image"
            migratedDisabled += "show_image"
        }
        if (Keys.AGENT_DEVICE_DIRECT_TOOLS in disabledLegacyGroups) {
            migratedDisabled += AgentPhoneToolCatalog.direct
            migratedDisabled += listOf(
                "set_alarm", "set_timer", "device_status", "inspect_app",
                "network_info", "top_memory_apps", "top_storage_apps",
                "media_control", "set_volume",
            )
        }
        if (Keys.AGENT_DEVICE_SENSITIVE_READ_TOOLS in disabledLegacyGroups) {
            migratedDisabled += PersonalSearchTools.names
            migratedDisabled += AgentPhoneToolCatalog.reads
            migratedDisabled += listOf(
                "read_personal_item", "summarize_bills", "get_setting", "wifi_credentials",
                "recent_notifications", "search_notification_history", "recent_app_activity",
                "app_usage_summary", "get_current_location", "get_device_environment",
                "list_alarms", "list_active_timers", "search_clipboard_history",
                "get_health_summary", "read_sms_code", "get_logcat", "search_media",
                "search_audio", "search_recordings", "search_files", "search_calendar_events",
                "search_contacts", "search_call_history", "search_messages", "search_downloads",
                "search_notes", "search_coloros_recordings", "search_recording_summaries",
                "search_system_memories", "search_saved_places", "search_personal_orders",
                "search_qq_chat_images", "search_wechat_chat_images",
            )
        }
        if (Keys.AGENT_DEVICE_SENSITIVE_ACTION_TOOLS in disabledLegacyGroups) {
            migratedDisabled += AgentPhoneToolCatalog.writes
            migratedDisabled += listOf("set_setting", "set_device_state", "app_state_control")
        }
        val editor = local.edit()
            .putString(Keys.AGENT_DISABLED_TOOLS_JSON, JSONArray(migratedDisabled.sorted()).toString())
        disabledLegacyGroups.forEach { key -> editor.putBoolean(key, true) }
        runCatching { editor.commit() }
    }

    private const val LEGACY_AGENT_THINKING_ENABLED = "agent_thinking_enabled"
    private const val LIVE_ASSISTANT_OVERRIDE_GRACE_MS = 2_000L

    private val LEGACY_TOOL_GROUP_KEYS = listOf(
        Keys.AGENT_TERMINAL_TOOLS,
        Keys.AGENT_BROWSER_TOOLS,
        Keys.AGENT_DEVICE_DIRECT_TOOLS,
        Keys.AGENT_DEVICE_SENSITIVE_READ_TOOLS,
        Keys.AGENT_DEVICE_SENSITIVE_ACTION_TOOLS,
    )

    val DEFAULT_MIND_EXCLUDED_PACKAGES: Set<String> =
        io.github.mangi.eta.data.mind.MindSettings.DEFAULT_EXCLUDED_PACKAGES
}
