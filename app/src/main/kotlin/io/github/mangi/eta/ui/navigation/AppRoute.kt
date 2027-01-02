package io.github.mangi.eta.ui.navigation

import kotlinx.serialization.Serializable
import io.github.mangi.eta.agent.browser.BrowserSessionRegistry
import top.yukonga.miuix.kmp.nav.core.NavKey

@Serializable
sealed interface AppRoute : NavKey {
    @Serializable
    data object Home : AppRoute

    @Serializable
    data class Browser(val sessionKey: String = BrowserSessionRegistry.MANUAL_SESSION_KEY) : AppRoute

    @Serializable
    data object Terminal : AppRoute

    @Serializable
    data object Tools : AppRoute

    @Serializable
    data object VirtualScreenSettings : AppRoute
    data object WebToolsSettings : AppRoute
    data object LocalMagpie : AppRoute

    /** 代理那块屏现在长什么样——光效、悬浮球、点击涟漪、结果卡片都落在那上面。 */
    @Serializable
    data object VirtualScreenViewer : AppRoute

    @Serializable
    data object ImageGenSettings : AppRoute

    @Serializable
    data object ImageGenGallery : AppRoute

    @Serializable
    data object VideoGenSettings : AppRoute

    @Serializable
    data object MultimodalSettings : AppRoute
    data object AudioGenSettings : AppRoute

    @Serializable
    data object Skills : AppRoute

    @Serializable
    data object ScheduledTasks : AppRoute

    @Serializable
    data class ScheduledTaskDetail(val taskId: String) : AppRoute

    @Serializable
    data class ScheduledTaskEditor(
        val taskId: String? = null,
        val presetId: String? = null,
    ) : AppRoute

    @Serializable
    data object Subagents : AppRoute

    /** 智能体团队与 Super Agent：共享任务板、团队模式与总控任务入口。 */
    @Serializable
    data object AgentTeam : AppRoute

    /** 内置角色库：按部门分组的专家角色，用于直接派发或绑定到会话。 */
    @Serializable
    data object RoleLibrary : AppRoute

    @Serializable
    data object ConversationTitleSettings : AppRoute

    @Serializable
    data object AssistantOverlaySettings : AppRoute

    @Serializable
    data object Characters : AppRoute

    @Serializable
    data class CharacterDetail(val characterId: String) : AppRoute

    @Serializable
    data class CharacterEditor(val characterId: String? = null) : AppRoute

    @Serializable
    data object CharacterPersona : AppRoute

    @Serializable
    data class CharacterMemory(val characterId: String) : AppRoute

    @Serializable
    data object Permissions : AppRoute

    @Serializable
    data object SystemEnhance : AppRoute

    @Serializable
    data object Settings : AppRoute

    /** 设备安全保护：独立于访问审批的三档设备伤害防护规则。 */
    @Serializable
    data object SecuritySettings : AppRoute

    /** 桌面宠物与多源宠物市场。 */
    @Serializable
    data object PetSettings : AppRoute

    /** 插件管理：已安装插件、安全模式与插件贡献的页面/功能。 */
    @Serializable
    data object PluginSettings : AppRoute

    @Serializable
    data class PluginSettingsTarget(val pluginId: String) : AppRoute

    /** 可选辅内核（Node 侧车）配置与探活。 */
    @Serializable
    data object SidecarSettings : AppRoute

    /** 插件下载市场。 */
    @Serializable
    data object PluginMarket : AppRoute

    /** 从 Skill 页直达市场并自动切到 Skill 视图。 */
    @Serializable
    data object SkillMarket : AppRoute

    /** 插件贡献的声明式页面。 */
    @Serializable
    data class PluginPage(val pageId: String) : AppRoute

    /** 开发者选项：调试项一级菜单。 */
    @Serializable
    data object Doctor : AppRoute

    @Serializable
    data object DeveloperOptions : AppRoute

    /** 开发者选项 → 编辑提示词：编辑、导入、导出与重置身份/规则段。 */
    @Serializable
    data object DeveloperPrompt : AppRoute

    /** 对话流：思考、上下文压缩、回答风格与记忆/角色入口。 */
    @Serializable
    data object ConversationFlowSettings : AppRoute

    /** 联网与搜索：链接打开方式与网页搜索、读取。 */
    @Serializable
    data object WebSearchSettings : AppRoute

    @Serializable
    data object AppearanceSettings : AppRoute

    @Serializable
    data object SpeechSettings : AppRoute

    @Serializable
    data object SpeechRecognition : AppRoute

    @Serializable
    data object SpeechSynthesis : AppRoute

    /** 播报类型：总开关与按类型独立配置。 */
    @Serializable
    data object SpeechBroadcastTypes : AppRoute

    @Serializable
    data object SpeechOss : AppRoute

    /** 本地识别模型下载页。 */
    @Serializable
    data object SpeechAsrMarket : AppRoute

    /** 本地音色下载页。 */
    @Serializable
    data object SpeechTtsMarket : AppRoute

    @Serializable
    data object DataBackup : AppRoute

    @Serializable
    data object Memory : AppRoute

    /** 知识资料库：用户导入立即生效，Agent 收录待确认；按块召回，不进系统提示前缀。 */
    @Serializable
    data object KnowledgeLibrary : AppRoute

    /** 单个云盘的连接引导、账号与容量。 */
    @Serializable
    data class CloudDriveProviderDetail(val providerId: String) : AppRoute

    /** 进化：总开关、已提炼教训与逐条撤销。 */
    @Serializable
    data object Evolution : AppRoute

    @Serializable
    data object LinuxEnvironment : AppRoute

    @Serializable
    data class RuntimeMarket(val profileId: String? = null) : AppRoute

    @Serializable
    data class RuntimeDetail(val family: String, val profileId: String? = null) : AppRoute

    @Serializable
    data object SharedFolders : AppRoute

    @Serializable
    data object Workspace : AppRoute

    @Serializable
    data class LinuxFiles(val distribution: String) : AppRoute

    @Serializable
    data object ModelProviders : AppRoute

    @Serializable
    data object TokenUsage : AppRoute

    @Serializable
    data object CommunityCatalog : AppRoute

    @Serializable
    data class CommunityCatalogProvider(val catalogId: String) : AppRoute

    @Serializable
    data object McpServers : AppRoute

    /** 连接器市场直接作为一级页打开，返回即回对话。 */
    @Serializable
    data object McpConnectorMarket : AppRoute

    /** 从对话推荐点进来的连接器市场：定位到指定条目并直接打开它的连接流程。 */
    @Serializable
    data class McpConnectorPrompt(val connectorId: String) : AppRoute

    @Serializable
    data class McpServerDetail(val serverId: String) : AppRoute

    @Serializable
    data object McpServerHost : AppRoute

    @Serializable
    data object McpServerCalls : AppRoute

    @Serializable
    data class ModelProviderDetail(val providerId: String) : AppRoute

    @Serializable
    data class ModelEditor(val providerId: String, val modelId: String? = null) : AppRoute

    data class ModelProviderNew(val providerType: NewProviderType = NewProviderType.Custom) : AppRoute

    /** 设备空间：局域网内 Eta Bridge 主机列表、连接与管理。 */
    @Serializable
    data object DeviceSpace : AppRoute

    /** 设备空间：系统打印服务（Mopria / 厂商插件 / IPP）。 */
    @Serializable
    data object DevicePrintServices : AppRoute

    /** 设备空间：局域网 mDNS 发现（HA / 打印机 / Cast / AirPlay）。 */
    @Serializable
    data object DeviceLanDiscovery : AppRoute

    /** 扫码配对：电脑托盘显示二维码，手机扫完等电脑点允许。 */
    @Serializable
    data object DevicePairScan : AppRoute

    /** 配对码配对：在同一个配对窗里手输 6 位码，不依赖相机。 */
    @Serializable
    data object DevicePairCode : AppRoute

    @Serializable
    data class DeviceDetail(val deviceId: String) : AppRoute

    /** 标准 SSH 主机控制台：云服务器或任意开着 SSH 的电脑，不需要装 Eta。 */
    @Serializable
    data class DeviceSshHost(val hostId: String) : AppRoute

    /** 远程画面：实时投屏与触控注入。 */
    @Serializable
    data class DeviceRemoteScreen(val deviceId: String) : AppRoute

    /** 家居平台账号：涂鸦或 Home Assistant 的设备清单与同步。 */
    @Serializable
    data class HomePlatformDetail(val accountId: String) : AppRoute

    /** 单台家居设备的控制页：开关、温度、模式、亮度等。 */
    @Serializable
    data class HomeDeviceDetail(val deviceId: String) : AppRoute

    /** 连接第三方平台：品牌授权列表。 */
    @Serializable
    data object HomePlatformMarket : AppRoute

    /** 某个品牌的定制授权页（涂鸦 / Home Assistant / 经 HA 接入的品牌）。 */
    @Serializable
    data class HomePlatformAuth(
        val brandId: String,
        /** 局域网发现带来的 HA 地址，进页即预填。 */
        val initialUrl: String? = null,
    ) : AppRoute

    /** QQ 机器人：官方开放平台或 OneBot 的凭据、自检与发消息。 */
    @Serializable
    data class QqBotSettings(val target: String = "group") : AppRoute
}

@Serializable
enum class NewProviderType { Custom, OpenAiCompatible, Anthropic, Gemini }
