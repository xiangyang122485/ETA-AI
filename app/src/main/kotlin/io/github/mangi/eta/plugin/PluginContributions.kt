package io.github.mangi.eta.plugin

import io.github.mangi.eta.agent.browser.BrowserSessionProvider
import io.github.mangi.eta.kernel.EtaMiddlewareStage
import io.github.mangi.eta.kernel.EtaUiNode
import io.github.mangi.eta.kernel.EtaUiSlotContribution
import io.github.mangi.eta.kernel.EtaUiSlotValidator
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject
import java.io.File
import java.nio.charset.CharacterCodingException

/**
 * 宿主的全部开放面。插件不是"配置项"，而是在这些扩展点上追加条目；
 * 每个条目都带宿主编号、归属插件和崩溃隔离，禁用插件时整批撤回。
 */
object ExtensionPoints {
    /** An immutable package-authored text source. No session, query, or history is exposed. */
    internal val CONTEXT_SOURCES = ExtensionPoint<ContextSourceContribution>(
        "agent.context_sources",
        setOf(PluginCapability.CONTEXT),
    )

    /** Static scheduled tasks declared by the package and owned/revoked by the host. */
    internal val SCHEDULED_TASKS = ExtensionPoint<EtapSchedulerTaskDefinition>(
        "agent.scheduled_tasks",
        setOf(PluginCapability.SCHEDULER),
    )

    /** Allowlisted background event subscriptions; dispatch remains host-owned. */
    internal val BACKGROUND_EVENT_SUBSCRIPTIONS = ExtensionPoint<EtapBackgroundEventDefinition>(
        "agent.background_events",
        setOf(PluginCapability.BACKGROUND_EVENTS),
        externalRequiredCapabilities = setOf(PluginCapability.EVENT, PluginCapability.BACKGROUND_EVENTS),
    )

    /** 模型可调用的工具：schema 与执行器一起贡献，出现在工具目录里。 */
    val AGENT_TOOLS = ExtensionPoint<AgentToolContribution>("agent.tools", setOf(PluginCapability.AGENT_TOOLS))
    val AGENT_HOOKS = ExtensionPoint<EtapAgentHookContribution>("agent.hooks", setOf(PluginCapability.AGENT_HOOKS))
    val AGENT_TOOL_REVIEWS = ExtensionPoint<EtapToolReviewContribution>("agent.tool_reviews", setOf(PluginCapability.AGENT_HOOKS))
    val AGENT_MIDDLEWARES = ExtensionPoint<EtapMiddlewareContribution>("agent.middleware", setOf(PluginCapability.AGENT_HOOKS))

    /** 系统提示片段：按优先级拼进提示，角色扮演/真实任务可分别限制。 */
    val PROMPT_SEGMENTS = ExtensionPoint<PromptSegment>("agent.prompt", setOf(PluginCapability.PROMPT))

    internal val PROMPT_PRESETS = ExtensionPoint<PromptPresetContribution>(
        "agent.prompt_presets",
        setOf(PluginCapability.PROMPT_OVERRIDE),
    )

    /** 会话级 Agent 预设（模式）：与内置预设合并展示在信息页与输入框胶囊；id 由宿主按插件命名空间隔离。 */
    val AGENT_PRESETS = ExtensionPoint<AgentPresetContribution>(
        "agent.presets",
        setOf(PluginCapability.AGENT_PRESETS),
    )

    /** 技能：进入技能索引，可按 id 读取正文；与磁盘 Skill 同一套 listing。 */
    val SKILLS = ExtensionPoint<SkillContribution>("agent.skills", setOf(PluginCapability.SKILLS))

    /** 动态技能提供者：按需执行脚本枚举与读取技能，随插件启停自动出现或消失。 */
    val SKILL_PROVIDERS = ExtensionPoint<SkillProviderContribution>(
        "agent.skill_providers",
        setOf(PluginCapability.SKILLS),
    )

    /** 插件 Web 路由：通过本地 HTTP 网关按 /plugins/<ownerId>/<path> 暴露脚本端点。 */
    val WEB_ROUTES = ExtensionPoint<WebRouteContribution>(
        "web.routes",
        setOf(PluginCapability.UI),
    )

    /** MCP 服务器：http/stdio 定义并入本轮发现；进程内服务器请改用工具贡献。 */
    val MCP_SERVERS = ExtensionPoint<McpServerContribution>(
        "agent.mcp_servers",
        setOf(PluginCapability.MCP, PluginCapability.NETWORK),
    )

    /** 连接器目录：插件可向 MCP 连接器市场补充预填条目，不直接创建连接。 */
    val CONNECTOR_CATALOG = ExtensionPoint<ConnectorCatalogContribution>(
        "agent.connector_catalog",
        setOf(PluginCapability.MCP, PluginCapability.NETWORK),
    )

    /** Agent 模式页的控制开关：宿主渲染开关，启用时向运行提示与能力策略注入控制项声明。 */
    val AGENT_CONTROLS = ExtensionPoint<AgentControlContribution>(
        "agent.controls",
        setOf(PluginCapability.AGENT_CONTROLS),
    )

    /** 界面页：声明式 spec，由宿主渲染；插件拿不到 Compose 树。 */
    val UI_PAGES = ExtensionPoint<UiPageContribution>("ui.pages", setOf(PluginCapability.UI))

    /** 功能入口：界面按钮与宿主调用都走同一处理器。 */
    val FEATURES = ExtensionPoint<FeatureContribution>("ui.features", setOf(PluginCapability.UI))

    /** Browser 页内的宿主渲染 AST；插件不能注入 Compose、View 或 WebView。 */
    val BROWSER_UI = ExtensionPoint<BrowserUiContribution>("ui.browser", setOf(PluginCapability.UI))

    /** 聊天/设置展示位：声明式节点由宿主渲染，不接受 Compose、View 或任意脚本。 */
    val CHAT_SLOTS = ExtensionPoint<ChatSlotContribution>("ui.chat_slots", setOf(PluginCapability.UI))

    /** 空聊天页的建议卡片：插件贡献标题与完整发送文本，不执行脚本、不注入 UI 树。 */
    val CHAT_SUGGESTIONS = ExtensionPoint<ChatSuggestionContribution>("ui.chat_suggestions", setOf(PluginCapability.UI))

    /** 输入框加号菜单：插件按分区贡献入口，宿主渲染并调用对应 UI 功能。 */
    val COMPOSER_MENU = ExtensionPoint<ComposerMenuContribution>("ui.composer_menu", setOf(PluginCapability.UI))

    /** Static color tokens rendered by the host; no plugin code is evaluated. */
    val THEMES = ExtensionPoint<EtapThemeContribution>("ui.themes", setOf(PluginCapability.UI))

    /** Host-rendered startup animation parameters; no plugin code is evaluated. */
    val STARTUP_ANIMATIONS = ExtensionPoint<EtapStartupAnimationContribution>("ui.startup_animations", setOf(PluginCapability.UI))


    /** 系统设置列表中的插件页面入口，由宿主固定渲染并导航。 */
    val SETTINGS_ENTRIES = ExtensionPoint<SettingsEntryContribution>("ui.settings_entries", setOf(PluginCapability.UI))

    /** 插件提供的插件市场源；宿主统一拉取、校验和安装，插件代码不直接参与安装。 */
    val MARKET_SOURCES = ExtensionPoint<MarketSourceContribution>("ui.market_sources", setOf(PluginCapability.UI))

    val PROVIDER_ADAPTERS = ExtensionPoint<ProviderAdapterContribution>(
        "model.provider_adapters",
        setOf(PluginCapability.MODEL, PluginCapability.NETWORK),
    )

    val AGENT_OBSERVERS = ExtensionPoint<AgentObserverContribution>(
        "agent.observers",
        setOf(PluginCapability.AGENT_OBSERVER),
    )

    /** A per-round advisor may return guidance text; the host still owns model and tool execution. */
    val AGENT_WORKFLOWS = ExtensionPoint<EtapAgentWorkflowContribution>(
        "agent.workflows",
        setOf(PluginCapability.AGENT_WORKFLOW),
    )

    val EXECUTION_ENVIRONMENTS = ExtensionPoint<ExecutionEnvironmentContribution>(
        "execution.environments",
        setOf(PluginCapability.EXECUTION_ENVIRONMENT),
    )

    /** Agent browser backend provider; shares only the host-owned, tool-scoped browser session. */
    internal val BROWSER_SESSION_PROVIDERS = ExtensionPoint<BrowserSessionProviderContribution>(
        "browser.session_providers",
        setOf(PluginCapability.AGENT_TOOLS),
    )

    val TTS_PROVIDERS = ExtensionPoint<PluginTtsProviderContribution>(
        "voice.tts_providers",
        requiredCapabilities = setOf(PluginCapability.SERVICES),
        externalRequiredCapabilities = setOf(PluginCapability.TTS),
    )

    /**
     * 多模态服务商扩展点：图片、视频、音频生成服务商统一从这里注册。
     * 内置服务商由可信内置插件贡献，第三方插件贡献需要 multimodal_generation + network。
     */
    internal val MULTIMODAL_PROVIDERS = ExtensionPoint<MultimodalProviderContribution>(
        "media.multimodal_providers",
        requiredCapabilities = setOf(PluginCapability.SERVICES, PluginCapability.MULTIMODAL_GENERATION),
        externalRequiredCapabilities = setOf(PluginCapability.MULTIMODAL_GENERATION, PluginCapability.NETWORK),
    )

    /**
     * 核心 web_search 的搜索服务扩展点。外部插件贡献会真正接管搜索出口，
     * 而不是只在旁边追加一个工具；失败时由 AgentWebTools 回退到内置搜索。
     */
    internal val WEB_SEARCH_PROVIDERS = ExtensionPoint<WebSearchProviderContribution>(
        "web.search_providers",
        requiredCapabilities = setOf(PluginCapability.SERVICES, PluginCapability.WEB_SEARCH),
        externalRequiredCapabilities = setOf(PluginCapability.WEB_SEARCH, PluginCapability.NETWORK),
    )

    /** 核心 fetch_url 的网页读取服务扩展点；外部插件可接管正文抽取并自动回退。 */
    internal val WEB_FETCH_PROVIDERS = ExtensionPoint<WebFetchProviderContribution>(
        "web.fetch_providers",
        requiredCapabilities = setOf(PluginCapability.SERVICES, PluginCapability.WEB_FETCH),
        externalRequiredCapabilities = setOf(PluginCapability.WEB_FETCH, PluginCapability.NETWORK),
    )

    /** 核心语音识别的 ASR 服务扩展点；外部插件可接管录音转写并自动回退。 */
    internal val ASR_PROVIDERS = ExtensionPoint<AsrProviderContribution>(
        "voice.asr_providers",
        requiredCapabilities = setOf(PluginCapability.SERVICES, PluginCapability.ASR),
        externalRequiredCapabilities = setOf(PluginCapability.ASR, PluginCapability.NETWORK),
    )

    /** 核心知识库的文档解析扩展点；外部插件可接管导入文件解析并自动回退内置链路。 */
    internal val KNOWLEDGE_PARSERS = ExtensionPoint<KnowledgeParserContribution>(
        "knowledge.document_parsers",
        requiredCapabilities = setOf(PluginCapability.SERVICES, PluginCapability.KNOWLEDGE),
        externalRequiredCapabilities = setOf(PluginCapability.KNOWLEDGE, PluginCapability.NETWORK),
    )

    /** 核心档案记忆工具扩展点；外部插件可接管 memory_remember/recall/forget 并自动回退本地存储。 */
    internal val MEMORY_PROVIDERS = ExtensionPoint<MemoryProviderContribution>(
        "memory.providers",
        requiredCapabilities = setOf(PluginCapability.SERVICES, PluginCapability.MEMORY),
        externalRequiredCapabilities = setOf(PluginCapability.MEMORY, PluginCapability.NETWORK),
    )

    /** 连接器目录提供者扩展点；外部插件返回整份目录并接管内置目录，失败时自动回退。 */
    internal val CONNECTOR_CATALOG_PROVIDERS = ExtensionPoint<ConnectorCatalogProviderContribution>(
        "agent.connector_catalog_providers",
        requiredCapabilities = setOf(PluginCapability.SERVICES, PluginCapability.CONNECTORS),
        externalRequiredCapabilities = setOf(PluginCapability.CONNECTORS, PluginCapability.NETWORK),
    )

    /** 上下文压缩摘要提供者扩展点；外部插件返回摘要正文并真正接管内置摘要模型调用。 */
    internal val COMPACTION_PROVIDERS = ExtensionPoint<CompactionProviderContribution>(
        "context.compaction_providers",
        requiredCapabilities = setOf(PluginCapability.SERVICES, PluginCapability.COMPACTION),
        externalRequiredCapabilities = setOf(PluginCapability.COMPACTION),
    )
}

fun interface PluginTtsProvider {
    fun openSession(): PluginTtsSession
}

interface PluginTtsSession : AutoCloseable {
    suspend fun synthesize(request: PluginTtsRequest, onPcm24KhzMonoS16Le: suspend (ByteArray) -> Unit)

    override fun close()
}

data class PluginTtsRequest(
    val text: String,
    val language: String,
    val voice: String,
    val speed: Float,
)

internal data class EtapTtsProviderDefinition(val id: String, val script: String)
internal data class EtapWebSearchProviderDefinition(val id: String, val name: String, val script: String)
internal data class EtapWebFetchProviderDefinition(val id: String, val name: String, val script: String)
internal data class EtapAsrProviderDefinition(val id: String, val name: String, val script: String)
internal data class EtapKnowledgeParserDefinition(val id: String, val name: String, val script: String)
internal data class EtapMemoryProviderDefinition(val id: String, val name: String, val script: String)

internal fun interface EtapTtsProviderRegistrar {
    fun register(definition: EtapTtsProviderDefinition)
}

internal fun interface EtapWebSearchProviderRegistrar {
    fun register(definition: EtapWebSearchProviderDefinition)
}

internal fun interface EtapWebFetchProviderRegistrar {
    fun register(definition: EtapWebFetchProviderDefinition)
}

internal fun interface EtapAsrProviderRegistrar {
    fun register(definition: EtapAsrProviderDefinition)
}

internal fun interface EtapKnowledgeParserRegistrar {
    fun register(definition: EtapKnowledgeParserDefinition)
}

internal fun interface EtapMemoryProviderRegistrar {
    fun register(definition: EtapMemoryProviderDefinition)
}

internal fun interface EtapExecutionBackendRegistrar {
    fun register(definition: EtapExecutionBackendDefinition)
}

data class PluginTtsProviderContribution(
    val id: String,
    val provider: PluginTtsProvider,
) {
    init {
        require(Regex("^[a-z][a-z0-9._-]{1,63}$").matches(id)) { "invalid TTS provider id: $id" }
    }
}

internal data class BrowserSessionProviderContribution(
    val id: String,
    val provider: BrowserSessionProvider,
) {
    init {
        require(Regex("^[a-z][a-z0-9._-]{1,63}$").matches(id)) { "invalid browser provider id: $id" }
    }
}

object ExecutionEnvironmentIds {
    const val ANDROID = "android"
    const val NATIVE = "native"
    const val LINUX = "linux"
    const val ALPINE = "alpine"
    const val DEBIAN = "debian"
}

data class ExecutionSharedMount(val name: String, val sourcePath: String)

data class ExecutionShellRequest(
    val environmentId: String,
    val identity: String,
    val command: String?,
    val rootfsPath: String?,
    val sharedMounts: List<ExecutionSharedMount>,
    val interactivePty: Boolean,
    val termType: String,
    val terminalProfileId: String? = null,
)

interface ExecutionManagedProcess : AutoCloseable {
    val stdin: java.io.OutputStream
    val stdout: java.io.InputStream
    fun stderrTail(): String
    fun isAlive(): Boolean
    fun waitForExit(timeoutMs: Long): Int?
    override fun close()
}

fun interface ExecutionProcessStarter {
    fun start(argv: List<String>, environment: Map<String, String>): ExecutionManagedProcess
}

class ExecutionProcessStartException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

data class McpExecutionEnvironmentOption(
    val id: String,
    val label: String,
    val aliases: Set<String>,
    val defaultForCommands: Boolean,
    val preferredExecutables: Set<String>,
)

enum class TerminalProfileKind { ANDROID_NATIVE, LINUX_ROOTFS }
enum class TerminalRootfsBackend { CHROOT, PROOT }
enum class TerminalWorkingDirectoryPolicy { ANDROID_IDENTITY_WORKSPACE, LINUX_WORKSPACE }

data class TerminalProfileBinding(
    val ownerId: String,
    val executionEnvironment: ExecutionEnvironmentContribution,
    val profile: TerminalProfileContribution,
    val activationGeneration: Long = 0,
    val profileGeneration: Long = 0,
)

data class TerminalProfileContribution(
    val id: String,
    val label: String,
    val executionEnvironmentId: String,
    val kind: TerminalProfileKind,
    val rootfsKey: String? = null,
    val rootfsBackend: TerminalRootfsBackend? = null,
    val workingDirectoryPolicy: TerminalWorkingDirectoryPolicy,
    val supportsBlockTerminal: Boolean = true,
    val supportsConsole: Boolean = true,
) {
    init {
        val pattern = Regex("^[a-z][a-z0-9._-]{1,63}$")
        require(pattern.matches(id)) { "invalid terminal profile id: $id" }
        require(label.isNotBlank()) { "terminal profile label is blank" }
        require(pattern.matches(executionEnvironmentId)) { "invalid terminal profile execution environment id" }
        require((kind == TerminalProfileKind.LINUX_ROOTFS) == !rootfsKey.isNullOrBlank()) {
            "Linux terminal profiles require a rootfs key and Android profiles must not have one"
        }
        require(rootfsKey == null || pattern.matches(rootfsKey)) { "invalid terminal profile rootfs key" }
        require(
            kind != TerminalProfileKind.LINUX_ROOTFS || rootfsBackend != null ||
                (executionEnvironmentId == ExecutionEnvironmentIds.LINUX && rootfsKey in setOf(ExecutionEnvironmentIds.ALPINE, ExecutionEnvironmentIds.DEBIAN)),
        ) { "custom Linux terminal profiles require a rootfs backend" }
        require((kind == TerminalProfileKind.LINUX_ROOTFS) ==
            (workingDirectoryPolicy == TerminalWorkingDirectoryPolicy.LINUX_WORKSPACE)) {
            "terminal working-directory policy must match the profile kind"
        }
        require(supportsBlockTerminal || supportsConsole) { "terminal profile must support a terminal mode" }
    }
}

data class ExecutionEnvironmentContribution(
    val id: String,
    val label: String,
    val aliases: Set<String> = emptySet(),
    val shellPayload: (ExecutionShellRequest) -> String,
    val terminalProfiles: List<TerminalProfileContribution> = emptyList(),
    val mcpProcessStarter: (() -> ExecutionProcessStarter)? = null,
    val mcpDefaultForCommands: Boolean = false,
    val mcpPreferredExecutables: Set<String> = emptySet(),
) {
    init {
        val pattern = Regex("^[a-z][a-z0-9._-]{1,63}$")
        require(pattern.matches(id)) { "invalid execution environment id: $id" }
        require(label.isNotBlank()) { "execution environment label is blank" }
        require(aliases.all(pattern::matches)) { "invalid execution environment alias" }
        require(id !in aliases) { "execution environment $id cannot alias itself" }
        require(terminalProfiles.map { it.id }.distinct().size == terminalProfiles.size) {
            "execution environment $id contributes duplicate terminal profile ids"
        }
        require(terminalProfiles.all { it.executionEnvironmentId == id }) {
            "terminal profiles must use their contributing execution environment id"
        }
    }

    fun matches(candidate: String): Boolean = candidate == id || candidate in aliases
}

enum class AgentLifecycleEventType {
    RUN_STARTED,
    RUN_FINISHED,
    RUN_FAILED,
    ROUND_STARTED,
    MODEL_REQUEST_STARTED,
    MODEL_RESPONSE_STARTED,
    ASSISTANT_RECEIVED,
    TOOL_STARTED,
    TOOL_FINISHED,
    COMPACTION_STARTED,
    COMPACTION_FINISHED,
}

data class AgentLifecycleEvent(
    val sessionId: String,
    val runId: String,
    val type: AgentLifecycleEventType,
    val round: Int? = null,
    val toolName: String? = null,
    val success: Boolean? = null,
)

fun interface AgentLifecycleObserver {
    fun onEvent(event: AgentLifecycleEvent)
}

data class AgentObserverContribution(
    val id: String,
    val observer: AgentLifecycleObserver,
) {
    init {
        require(Regex("^[a-z][a-z0-9._-]{1,63}$").matches(id)) { "invalid agent observer id: $id" }
    }
}

data class EtapToolReviewContribution(
    val id: String,
    val script: String,
) {
    init {
        require(Regex("^[a-z][a-z0-9._-]{1,63}$").matches(id)) { "invalid tool review id: $id" }
        require(script.isNotBlank()) { "tool review script is blank" }
    }
}

data class EtapAgentHookContribution(
    val id: String,
    val event: AgentLifecycleEventType,
    val script: String,
) {
    init {
        require(Regex("^[a-z][a-z0-9._-]{1,63}$").matches(id)) { "invalid agent hook id: $id" }
        require(script.isNotBlank()) { "agent hook script is blank" }
    }
}

/** A workflow may add model guidance and narrow, but never expand, the host tool catalog. */
data class AgentWorkflowDescriptor(
    val ownerId: String,
    val workflowId: String,
    val activationGeneration: Long,
)

data class AgentWorkflowDecision(
    val instruction: String? = null,
    val allowedToolNames: Set<String>? = null,
    val stateUpdates: Map<String, String> = emptyMap(),
)

/** Per-round workflow input and decision script. */
data class EtapAgentWorkflowContribution(
    val id: String,
    val script: String,
) {
    init {
        require(Regex("^[a-z][a-z0-9._-]{1,63}$").matches(id)) { "invalid agent workflow id: $id" }
        require(script.isNotBlank()) { "agent workflow script is blank" }
    }
}

data class ProviderAdapterCapabilities(
    val imageInput: Boolean = false,
    val toolResultImages: Boolean = false,
    val strictTools: Boolean = false,
    val parallelToolCalls: Boolean = false,
)

data class ProviderAdapterRequest(
    val providerId: String,
    val providerName: String,
    val providerType: String,
    val providerSourceType: String,
    val authMode: String,
    val baseUrl: String,
    val apiKey: String,
    val model: String,
    val systemPrompt: String,
    val customHeadersJson: String,
    val customBodyJson: String,
    val extraBodyJson: String,
    val messagesJson: String,
    val toolsJson: String,
    val toolResultImagesJson: String,
    val purpose: String,
    val sessionId: String,
)

fun interface ProviderAdapterCancellation {
    fun throwIfCancelled()
}

interface ProviderAdapter {
    val capabilities: ProviderAdapterCapabilities
    fun complete(request: ProviderAdapterRequest, cancellation: ProviderAdapterCancellation): String
}

data class ProviderAdapterContribution(
    val baseUrl: String,
    val adapter: ProviderAdapter?,
    val isolatedScript: String? = null,
) {
    val normalizedBaseUrl: String

    init {
        require((adapter != null) != (isolatedScript != null) && isolatedScript?.isNotBlank() != false) {
            "provider adapter must have exactly one implementation"
        }
        val url = requireNotNull(baseUrl.trim().toHttpUrlOrNull()) { "provider adapter base URL is invalid" }
        require(url.isHttps) { "provider adapter base URL must use HTTPS" }
        require(url.username.isEmpty() && url.password.isEmpty() && url.query == null && url.fragment == null) {
            "provider adapter base URL must not contain credentials, query, or fragment"
        }
        normalizedBaseUrl = url.toString().trimEnd('/')
    }
}

enum class PluginToolRisk {
    READ_ONLY,
    ACTION,
    HIGH_RISK,
}

/** 模型可见的工具。schema 必须是完整的 OpenAI function tool 对象，名字要与 schema 内一致。 */
data class AgentToolContribution(
    val name: String,
    val schema: JSONObject,
    val risk: PluginToolRisk = PluginToolRisk.HIGH_RISK,
    val requiredCapabilities: Set<String> = emptySet(),
    val isolatedScript: String? = null,
    val browserAction: String? = null,
    val fileOperation: String? = null,
    val sidecarPluginId: String? = null,
    val sidecarToolName: String? = null,
    /** 仅限宿主内置插件的原生 Kotlin 工具：保留原始工具名，不走外部插件的通用审批风险标签。 */
    val trustedNative: Boolean = false,
    val handler: ((argumentsJson: String) -> String)? = null,
) {
    init {
        require(TOOL_NAME_PATTERN.matches(name)) { "invalid plugin tool name: $name" }
        require(name.length <= 40) { "plugin tool name is too long: $name" }
        require((sidecarPluginId == null) == (sidecarToolName == null)) { "sidecar tool metadata must be paired" }
        require(sidecarPluginId == null || isolatedScript != null) { "sidecar tool requires an isolated bridge script" }
        require(listOf(isolatedScript != null, handler != null, browserAction != null, fileOperation != null).count { it } == 1) {
            "tool must have exactly one execution target"
        }
        require(!trustedNative || (handler != null && isolatedScript == null && sidecarPluginId == null && browserAction == null && fileOperation == null)) {
            "trusted native tool must use a native handler only"
        }
        require(browserAction == null || browserAction in BROWSER_ACTIONS) { "invalid browser action" }
        require(fileOperation == null || fileOperation in FILE_OPERATIONS) { "invalid file operation" }
        require(fileOperation == null || PluginCapability.FILES in requiredCapabilities) {
            "file operation requires files capability"
        }
    }

    private companion object {
        val TOOL_NAME_PATTERN = Regex("^[a-z][a-z0-9_]*$")
        val BROWSER_ACTIONS = setOf("navigate", "get_readable", "get_text", "find_elements", "click", "type", "scroll", "screenshot", "get_page_info", "go_back", "go_forward", "reload", "wait_for_selector")
        val FILE_OPERATIONS = setOf("stat_file", "read_file", "write_file", "edit_file", "list_directory", "glob_files", "grep_files")
    }
}

/**
 * Immutable text shipped in the ETAP archive. It is never evaluated and never receives
 * user/session/query/history data. Consumers select one exact source by (ownerId, sourceId).
 */
internal data class ContextSourceDescriptor(
    val ownerId: String,
    val sourceId: String,
    val title: String,
    val activationGeneration: Long,
)

/** A package-owned immutable page of a session snapshot, flattened into ContextSourceContribution
 * before registration. It is not a live session and contains no host conversation identity. */
data class ContextSourceContribution(
    val sourceId: String,
    val title: String,
    val text: String,
) {
    init {
        require(Regex("^[a-z0-9][a-z0-9._-]{1,63}$").matches(sourceId)) { "invalid context source id" }
        require(title.isNotBlank() && title.length <= 256 && title.none { it.isISOControl() || it == '\u2028' || it == '\u2029' }) {
            "invalid context source title"
        }
        require(text.isNotBlank() && text.all { !it.isISOControl() || it in "\t\n\r" }) {
            "invalid context source text"
        }
        try {
            require(title.encodeToByteArray(throwOnInvalidSequence = true).size <= MAX_TEXT_BYTES) {
                "invalid context source title"
            }
            require(text.encodeToByteArray(throwOnInvalidSequence = true).size <= MAX_TEXT_BYTES) {
                "invalid context source text"
            }
        } catch (_: CharacterCodingException) {
            throw IllegalArgumentException("invalid context source utf8")
        }
    }

    companion object {
        const val MAX_TEXT_BYTES = 8 * 1024
    }
}

/** Opaque host-issued reference; callers must not construct or serialize bindings. */
internal interface ContextSourceBinding {
    val ownerId: String
    val activationGeneration: Long
    val source: ContextSourceContribution
}

/**
 * Eta 系统提示词的可覆盖分段 id（对齐 DSH 的命名系统段思路）。
 * V8/ETAP 插件在 Agent 预设里用 promptOverrides 声明要替换哪一段，也可以多段，
 * 或用 systemPrompt / promptOverrides["all"] 完整覆盖系统提示词。
 * persona_prefix/persona_suffix 对应 DSH 的 deployment:persona-prefix/suffix：默认只覆盖人设段，
 * 不动 core、safety、tool_usage、screen、environment 与各工具段；core 只含身份与通用行为，不含工具使用说明。
 * 这里只定义运行时段名，不保存提示词正文；内置正文始终留在宿主代码中，插件停用后自动恢复。
 */
object AgentPromptSegmentIds {
    const val ALL = "all"
    const val PLATFORM = "platform"
    const val PERSONA_PREFIX = "persona_prefix"
    const val PERSONA_SUFFIX = "persona_suffix"
    const val CORE = "core"
    const val SAFETY = "safety"
    const val TOOL_USAGE = "tool_usage"
    const val SCREEN = "screen"
    const val ENVIRONMENT = "environment"
    const val IDENTITY = "identity"
    const val TERMINAL = "terminal"
    const val WEB_SEARCH = "web_search"
    const val BROWSER = "browser"
    const val SUBAGENT = "subagent"
    const val ROLEPLAY = "roleplay"
    const val MEMORY = "memory"
    const val KNOWLEDGE = "knowledge"
    const val SKILLS = "skills"
    const val EVOLUTION = "evolution"
    const val RICH_MEDIA = "rich_media"
    const val MCP = "mcp"
    const val USER_INSTRUCTIONS = "user_instructions"
    const val EXTRA = "extra"

    val canonicalIds: Set<String> = setOf(
        ALL, PLATFORM, PERSONA_PREFIX, PERSONA_SUFFIX, CORE, SAFETY, TOOL_USAGE, SCREEN,
        ENVIRONMENT, IDENTITY, TERMINAL, WEB_SEARCH, BROWSER, SUBAGENT,
        ROLEPLAY, MEMORY, KNOWLEDGE, SKILLS, EVOLUTION, RICH_MEDIA, MCP, USER_INSTRUCTIONS, EXTRA,
    )

    private val aliases = mapOf(
        "*" to ALL,
        "full" to ALL,
        "system" to ALL,
        "system_prompt" to ALL,
        "systemprompt" to ALL,
        "core_rules" to CORE,
        "core_body" to CORE,
        "rules" to CORE,
        "base" to CORE,
        "deployment_persona_prefix" to PERSONA_PREFIX,
        "deployment_persona_suffix" to PERSONA_SUFFIX,
        "persona_prefix" to PERSONA_PREFIX,
        "persona_suffix" to PERSONA_SUFFIX,
        "hard_boundary" to SAFETY,
        "hardboundary" to SAFETY,
        "security_boundary" to SAFETY,
        "boundary" to SAFETY,
        "tool_rules" to TOOL_USAGE,
        "tool_calling" to TOOL_USAGE,
        "tool_guidance" to TOOL_USAGE,
        "tools" to TOOL_USAGE,
        "screen_rules" to SCREEN,
        "gui" to SCREEN,
        "device_ui" to SCREEN,
        "run_environment" to ENVIRONMENT,
        "env" to ENVIRONMENT,
        "names" to IDENTITY,
        "terminal_tools" to TERMINAL,
        "files" to TERMINAL,
        "terminal_file" to TERMINAL,
        "hosted_web" to WEB_SEARCH,
        "websearch" to WEB_SEARCH,
        "browser_tools" to BROWSER,
        "web" to BROWSER,
        "subagent_tools" to SUBAGENT,
        "subagents" to SUBAGENT,
        "roleplay_persona" to ROLEPLAY,
        "memory_context" to MEMORY,
        "knowledge_base" to KNOWLEDGE,
        "skill" to SKILLS,
        "lessons" to EVOLUTION,
        "richmedia" to RICH_MEDIA,
        "mcp_servers" to MCP,
        "user" to USER_INSTRUCTIONS,
        "context" to EXTRA,
    )

    fun canonical(raw: String): String? {
        val normalized = raw.trim().lowercase().replace('-', '_').replace(':', '_')
        if (normalized in canonicalIds) return normalized
        return aliases[normalized]
    }

    /**
     * DSH 风格的命名段允许插件注册自定义段名。已知段名走 canonical 映射；
     * 未知段名归一化为稳定的 snake_case（冒号、连字符、点都折叠成下划线），
     * 这样同一段名在插件贡献、预设覆盖和移除恢复时始终指向同一个槽位。
     */
    fun resolve(raw: String): String? {
        canonical(raw)?.let { return it }
        val normalized = raw.trim().lowercase()
            .replace('-', '_').replace(':', '_').replace('.', '_')
            .replace(Regex("[^a-z0-9_]+"), "_")
            .trim('_')
        if (normalized.length !in 2..64 || !normalized.first().isLetterOrDigit()) return null
        return normalized
    }
}

/** 插件贡献的 Agent 预设；工具开关为 null 表示沿用用户设置，true/false 为强制开启/关闭。 */
data class AgentPresetContribution(
    val id: String,
    val name: String,
    val description: String,
    val order: Int = 100,
    val terminalTools: Boolean? = null,
    val browserTools: Boolean? = null,
    val deviceDirectTools: Boolean? = null,
    val deviceSensitiveReadTools: Boolean? = null,
    val deviceSensitiveActionTools: Boolean? = null,
    val subagentTools: Boolean? = null,
    /** 仅用于没有提供 systemPrompt/promptOverrides 的旧式预设：追加在系统提示末尾。 */
    val promptGuidance: String = "",
    /** 完整系统提示词：非空时选中该预设后由它完整覆盖系统提示词，不再拼装任何内置段。 */
    val systemPrompt: String = "",
    /** 按段覆盖系统提示词（key 会经 AgentPromptSegmentIds.resolve 归一化）；空文本表示屏蔽该段。 */
    val promptOverrides: Map<String, String> = emptyMap(),
) {
    init {
        require(ID_PATTERN.matches(id)) { "invalid agent preset id: $id" }
        require(name.isNotBlank() && name.length <= 64) { "invalid agent preset name: $id" }
        require(description.length <= 512) { "invalid agent preset description: $id" }
        require(order in 0..10_000) { "invalid agent preset order: $id" }
        require(promptGuidance.length <= 16_000) { "invalid agent preset guidance: $id" }
        require(systemPrompt.length <= MAX_SYSTEM_PROMPT_LENGTH) { "invalid agent preset system prompt: $id" }
        require(promptOverrides.size <= MAX_PROMPT_OVERRIDES) { "too many agent preset prompt overrides: $id" }
        promptOverrides.forEach { (segment, text) ->
            require(AgentPromptSegmentIds.resolve(segment) != null) { "invalid agent preset prompt segment: $segment" }
            require(text.length <= MAX_SYSTEM_PROMPT_LENGTH) { "agent preset prompt override too long: $id:$segment" }
        }
    }

    companion object {
        const val MAX_SYSTEM_PROMPT_LENGTH = 64_000
        const val MAX_PROMPT_OVERRIDES = 32
        private val ID_PATTERN = Regex("^[a-z0-9][a-z0-9._-]{1,63}$")
    }
}

data class PromptPresetContribution(
    val id: String,
    val text: String,
    val priority: Int = 100,
    val roleplayOnly: Boolean = false,
    val realTasksOnly: Boolean = false,
    /** true 时该预设作为完整系统提示词使用，不再拼接 Eta 原生系统提示、环境说明或硬边界。 */
    val replaceSystemPrompt: Boolean = false,
) {
    init {
        require(id.isNotBlank()) { "prompt preset id is blank" }
        require(!(roleplayOnly && realTasksOnly)) { "prompt preset $id cannot target both modes" }
        require(text.isNotBlank()) { "prompt preset $id text is blank" }
    }
}

data class PromptSegment(
    val id: String,
    val text: String,
    val priority: Int = 100,
    val roleplayOnly: Boolean = false,
    val realTasksOnly: Boolean = false,
    /**
     * 非空表示这是一个 DSH 风格的命名系统段（而不是默认的 <plugin_prompt_reference> 参考块）。
     * 同名段覆盖宿主内置段或更早贡献的段；插件停用/卸载后自动露出下层定义。
     */
    val section: String? = null,
    /** 命名段在系统提示词中的排序位（可负，按数值升序）；未设置时用 priority。 */
    val order: Int = priority,
    /** 对齐 DSH 的 complete 段：选中后仅该段成为完整系统提示词（仍不影响工具 schema/执行/审批）。 */
    val complete: Boolean = false,
) {
    init {
        require(id.isNotBlank()) { "prompt segment id is blank" }
        require(!(roleplayOnly && realTasksOnly)) { "prompt segment $id cannot be both roleplay and real-task only" }
        require(text.isNotBlank()) { "prompt segment $id text is blank" }
        if (section != null) {
            require(AgentPromptSegmentIds.resolve(section) != null) { "invalid prompt section name: $section" }
            require(order in -100_000..100_000) { "invalid prompt section order: $order" }
        }
    }
}

/** 激活插件贡献的命名系统段绑定；generation 用于识别插件重载/停用后的旧贡献。 */
data class SystemPromptSectionBinding(
    val ownerId: String,
    val generation: Long,
    val segment: PromptSegment,
)

/** 技能条目。正文由宿主按 id 直接返回，不落盘、不读磁盘。 */
data class SkillContribution(
    val id: String,
    val name: String,
    val description: String,
    val instructions: String,
) {
    init {
        require(ID_PATTERN.matches(id)) { "invalid skill id: $id" }
        require(instructions.isNotBlank()) { "skill $id instructions are blank" }
    }

    private companion object {
        val ID_PATTERN = Regex("^[a-z0-9][a-z0-9._-]{1,63}$")
    }
}

/** 动态技能提供者；脚本由宿主在隔离运行时中执行，输出需遵循轻量 JSON 协议。 */
data class SkillProviderContribution(
    val id: String,
    val listScript: String,
    val readScript: String,
) {
    init {
        require(ID_PATTERN.matches(id)) { "invalid skill provider id: $id" }
        require(listScript.isNotBlank() && readScript.isNotBlank()) { "skill provider $id scripts are blank" }
    }

    private companion object {
        val ID_PATTERN = Regex("^[a-z0-9][a-z0-9._-]{1,63}$")
    }
}

/** 插件 Web 路由声明；实际访问路径由宿主加上 `/plugins/<ownerId>/` 前缀。 */
data class WebRouteContribution(
    val id: String,
    val method: String,
    val path: String,
    val script: String,
) {
    init {
        require(ID_PATTERN.matches(id)) { "invalid web route id: $id" }
        require(method in METHODS) { "invalid web route method: $method" }
        require(PATH_PATTERN.matches(path) && !path.contains("..") && !path.contains("//")) {
            "invalid web route path: $path"
        }
        require(script.isNotBlank()) { "web route $id script is blank" }
    }

    companion object {
        val METHODS = setOf("GET", "POST", "PUT", "PATCH", "DELETE")
        private val ID_PATTERN = Regex("^[a-z0-9][a-z0-9._-]{1,63}$")
        val PATH_PATTERN = Regex("^[a-zA-Z0-9][a-zA-Z0-9._/-]{0,119}$")
    }
}

/**
 * MCP 服务器定义：完整 McpServerSetting JSON（id/name/url/transport 等）。
 * transport=builtin 需要进程内客户端，插件请改用工具贡献；这里只接 http/stdio。
 */
data class McpServerContribution(val id: String, val definitionJson: JSONObject) {
    init {
        require(id.isNotBlank()) { "mcp server contribution id is blank" }
        require(definitionJson.optString("id") == id) { "mcp server definition id must equal contribution id" }
    }
}

/**
 * MCP 连接器市场条目：只负责在目录里展示并预填表单，不自动创建服务器、不执行脚本。
 * 实际连接仍由用户点 + 后走宿主统一的 MCP 保存/登录流程。
 */
data class ConnectorCatalogContribution(
    val id: String,
    val name: String,
    val description: String,
    val category: String,
    val auth: String,
    /** 用于对话中“用到时推荐”的触发词；不填时只按名称/id 匹配。 */
    val keywords: List<String> = emptyList(),
    val endpoint: String = "",
    val monogram: String = "",
    val color: Long = 0xFF5B6CFFL,
    val domestic: Boolean = false,
    val tokenUrl: String = "",
    val hint: String = "",
    val headersTemplate: String = "",
    val keyParam: String = "key",
    val command: String = "",
    val environmentTemplate: String = "",
    val optionalEnvironmentTemplate: String = "",
    val cookieLoginUrl: String = "",
    val cookieEnvKey: String = "",
    val oauthCallbackPath: String = "/auth/callback",
) {
    init {
        require(id.isNotBlank()) { "connector catalog contribution id is blank" }
    }
}

/**
 * 声明式界面页。spec 结构：
 * `{"sections":[{"kind":"text","text":"..."},{"kind":"list","items":["..."]},
 * {"kind":"button","label":"...","feature":"feature.id"}]}`
 */
/** 宿主渲染的展示位贡献；构造时即校验槽位、节点数量与 URL 安全约束。 */
data class ChatSlotContribution(
    val id: String,
    val slotId: String,
    val priority: Int = 0,
    val exclusive: Boolean = false,
    val nodes: List<EtaUiNode>,
    /** 仅消息级槽位使用：any / user / assistant / system，缺省为 assistant。 */
    val messageRole: String? = null,
    /** 仅消息级槽位使用：只在该消息 id 上展示。 */
    val messageId: String? = null,
) {
    init {
        EtaUiSlotValidator.validate(
            EtaUiSlotContribution(
                id = id,
                slotId = slotId,
                priority = priority,
                exclusive = exclusive,
                nodes = nodes,
            ),
        )
        if (messageRole != null) {
            require(messageRole in setOf("any", "user", "assistant", "system")) { "ETAP_CHAT_SLOT_MESSAGE_ROLE_INVALID" }
        }
        if (messageId != null) {
            require(messageId.length in 1..200 && messageId.none { it.code < 0x20 }) { "ETAP_CHAT_SLOT_MESSAGE_ID_INVALID" }
        }
    }
}

/** 空聊天页建议卡片；只包含固定文案，点击后由宿主把 prompt 交给发送入口。 */
data class ChatSuggestionContribution(
    val id: String,
    val title: String,
    val prompt: String,
    val icon: String = "sparkles",
    val priority: Int = 0,
) {
    init {
        require(ID_PATTERN.matches(id)) { "ETAP_CHAT_SUGGESTION_ID_INVALID" }
        require(title.isNotBlank() && title.length <= 48 && title.none { it.isISOControl() }) { "ETAP_CHAT_SUGGESTION_TITLE_INVALID" }
        require(prompt.isNotBlank() && prompt.length <= 2000 && prompt.none { it.isISOControl() && it !in "\n\r\t" }) { "ETAP_CHAT_SUGGESTION_PROMPT_INVALID" }
        require(icon in setOf("sparkles", "code", "search", "edit", "extension", "chat")) { "ETAP_CHAT_SUGGESTION_ICON_INVALID" }
        require(priority in -1000..1000) { "ETAP_CHAT_SUGGESTION_PRIORITY_INVALID" }
    }

    companion object {
        val ID_PATTERN = Regex("^[a-z0-9][a-z0-9._-]{1,63}$")
    }
}

/** 外部 ETAP 包声明的 Agent 中间件；脚本返回 continue / replace / deny / retry 决策。 */
data class EtapMiddlewareContribution(
    val id: String,
    val stage: EtaMiddlewareStage,
    val priority: Int,
    val script: String,
)

/** 插件声明的远程插件市场源，标准格式与 Eta 插件市场 registry.json 一致。 */
data class MarketSourceContribution(
    val id: String,
    val title: String,
    val summary: String,
    val url: String,
)

data class UiPageContribution(
    val id: String,
    val title: String,
    val spec: JSONObject,
    val icon: String? = null,
    /** native：宿主渲染声明式 sections；web：加载包内 HTML 到隔离 WebView。 */
    val kind: String = KIND_NATIVE,
    val webHtml: String? = null,
    /** 插件声明的展示位置，可同时声明多处；未声明时沿用旧行为放到设置首页。 */
    val placements: Set<String> = DEFAULT_PLACEMENTS,
    val summary: String = "",
) {
    fun resolvedSections(): List<JSONObject> {
        require(spec.keys().asSequence().all { it in setOf("version", "sections", "slotOperations") }) {
            "ETAP_UI_FIELDS_INVALID"
        }
        require((spec.opt("version") as? Number)?.toDouble() == 1.0) {
            "ETAP_UI_SCHEMA_VERSION_INVALID"
        }
        val sections = spec.optJSONArray("sections") ?: org.json.JSONArray()
        val operations = spec.optJSONArray("slotOperations") ?: org.json.JSONArray()
        require(!spec.has("sections") || spec.optJSONArray("sections") != null) { "ETAP_UI_SECTIONS_INVALID" }
        require(!spec.has("slotOperations") || spec.optJSONArray("slotOperations") != null) {
            "ETAP_UI_SLOT_OPERATIONS_INVALID"
        }
        val sectionKeys = mutableSetOf<String>()
        val content = (0 until sections.length()).map { index ->
            normalizeSection(sections.getJSONObject(index), index).also {
                require(sectionKeys.add(it.getString("key"))) { "ETAP_UI_SECTION_KEY_INVALID" }
            }
        }.toMutableList()
        val liveKeys = sectionKeys.toMutableSet()
        val outputKeys = liveKeys.toMutableSet()
        for (index in 0 until operations.length()) {
            val operation = operations.getJSONObject(index)
            require(operation.keys().asSequence().all { it in OPERATION_FIELDS }) {
                "ETAP_UI_SLOT_FIELDS_INVALID"
            }
            require(operation.opt("slotId") is String && operation.getString("slotId") == "page.body") {
                "ETAP_UI_SLOT_INVALID"
            }
            require(operation.opt("operation") is String && operation.opt("key") is String && operation.opt("text") is String) {
                "ETAP_UI_SLOT_OPERATION_INVALID"
            }
            val key = operation.getString("key")
            val text = operation.getString("text")
            val kind = operation.getString("operation")
            require(isValidKey(key) && text.isNotBlank()) { "ETAP_UI_SLOT_OPERATION_INVALID" }
            require(key !in outputKeys) { "ETAP_UI_SLOT_KEY_INVALID" }
            when (kind) {
                "add" -> {
                    require(!operation.has("targetKey")) { "ETAP_UI_SLOT_TARGET_INVALID" }
                    content += JSONObject().put("kind", "text").put("key", key).put("text", text)
                    liveKeys.add(key)
                }
                "replace", "wrap" -> {
                    require(operation.opt("targetKey") is String) { "ETAP_UI_SLOT_TARGET_INVALID" }
                    val targetKey = operation.getString("targetKey")
                    val target = content.indexOfFirst { it.getString("key") == targetKey }
                    require(target >= 0 && targetKey in liveKeys && targetKey != key) {
                        "ETAP_UI_SLOT_TARGET_INVALID"
                    }
                    liveKeys.remove(targetKey)
                    content[target] = if (kind == "replace") {
                        JSONObject().put("kind", "text").put("key", key).put("text", text)
                    } else {
                        JSONObject().put("kind", "group").put("key", key).put("text", text)
                            .put("children", org.json.JSONArray().put(content[target]))
                    }
                    liveKeys.add(key)
                }
                else -> error("ETAP_UI_SLOT_OPERATION_INVALID")
            }
            outputKeys.add(key)
        }
        return content
    }

    private fun normalizeSection(section: JSONObject, index: Int): JSONObject {
        val kind = section.opt("kind")
        require(kind is String) { "ETAP_UI_SECTION_INVALID" }
        require(!section.has("key") || section.opt("key") is String) { "ETAP_UI_SECTION_KEY_INVALID" }
        val key = section.optString("key", "section.$index")
        require(isValidKey(key)) { "ETAP_UI_SECTION_KEY_INVALID" }
        return when (kind) {
            "text" -> {
                require(section.keys().asSequence().all { it in setOf("kind", "key", "text") })
                require(section.opt("text") is String && section.getString("text").isNotBlank() &&
                    section.getString("text").length <= 2_000
                ) { "ETAP_UI_TEXT_INVALID" }
                JSONObject().put("kind", kind).put("key", key).put("text", section.getString("text"))
            }
            "list" -> {
                require(section.keys().asSequence().all { it in setOf("kind", "key", "items") })
                val items = section.optJSONArray("items") ?: error("ETAP_UI_LIST_INVALID")
                require(items.length() in 1..32 && (0 until items.length()).all {
                    items.opt(it) is String && items.getString(it).isNotBlank() && items.getString(it).length <= 2_000
                }) { "ETAP_UI_LIST_INVALID" }
                JSONObject().put("kind", kind).put("key", key).put("items", org.json.JSONArray().apply {
                    for (itemIndex in 0 until items.length()) put(items.getString(itemIndex))
                })
            }
            "button" -> {
                require(section.keys().asSequence().all { it in setOf("kind", "key", "label", "feature") })
                require(section.opt("feature") is String && isValidKey(section.getString("feature"))) {
                    "ETAP_UI_BUTTON_INVALID"
                }
                require(!section.has("label") || (section.opt("label") is String &&
                    section.getString("label").length <= 2_000
                )) { "ETAP_UI_BUTTON_INVALID" }
                JSONObject().put("kind", kind).put("key", key).put("feature", section.getString("feature")).apply {
                    if (section.has("label")) put("label", section.getString("label"))
                }
            }
            else -> error("ETAP_UI_SECTION_KIND_INVALID")
        }
    }

    private fun isValidKey(key: String): Boolean = KEY_PATTERN.matches(key)

    companion object {
        const val KIND_NATIVE = "native"
        const val KIND_WEB = "web"
        const val PLACEMENT_SETTINGS_HOME = "settings.home"
        const val PLACEMENT_PLUGIN_MANAGE = "plugin.manage"
        val ALL_PLACEMENTS = setOf(PLACEMENT_SETTINGS_HOME, PLACEMENT_PLUGIN_MANAGE)
        val DEFAULT_PLACEMENTS = setOf(PLACEMENT_SETTINGS_HOME, PLACEMENT_PLUGIN_MANAGE)
        private val KEY_PATTERN = Regex("^[a-z0-9][a-z0-9._-]{1,63}$")
        private val OPERATION_FIELDS = setOf("slotId", "operation", "key", "text", "targetKey")
    }
}

data class BrowserUiContribution(
    val id: String,
    val sections: List<JSONObject>,
) {
    init {
        val idPattern = Regex("^[a-z0-9][a-z0-9._-]{1,63}$")
        require(idPattern.matches(id)) { "invalid browser UI id" }
        require(sections.size in 1..8) { "invalid browser UI section count" }
        val keys = mutableSetOf<String>()
        sections.forEach { section ->
            val key = section.optString("key")
            require(idPattern.matches(key) && keys.add(key)) { "invalid browser UI section key" }
            when (section.optString("kind")) {
                "text" -> require(section.opt("text") is String && section.getString("text").isNotBlank() && section.getString("text").length <= 200) {
                    "invalid browser UI text"
                }
                "list" -> {
                    val items = section.optJSONArray("items") ?: error("invalid browser UI list")
                    require(items.length() in 1..8 && (0 until items.length()).all { index ->
                        items.opt(index) is String && items.getString(index).isNotBlank() && items.getString(index).length <= 200
                    }) { "invalid browser UI list" }
                }
                "button" -> require(
                    section.opt("feature") is String && idPattern.matches(section.getString("feature")) &&
                        section.opt("label") is String && section.getString("label").isNotBlank() &&
                        section.getString("label").length <= 80,
                ) { "invalid browser UI button" }
                else -> error("invalid browser UI section kind")
            }
        }
    }
}

data class SettingsEntryContribution(
    val id: String,
    val title: String,
    val summary: String = "",
    val icon: String? = null,
    val target: Target = Target.PluginPage,
) {
    enum class Target {
        PluginPage,
        PluginSettings,
    }
    init {
        require(id.isNotBlank()) { "settings entry page id is blank" }
        require(title.isNotBlank()) { "settings entry title is blank" }
    }
}

/**
 * Agent 模式页的插件控制项：开关状态按会话持久化。启用后 [promptGuidance] 会追加到本轮系统提示，
 * [disableReasoning]/[disableSubagent] 用于实现省 Token 等可验证的宿主策略，不在宿主写死具体控制名。
 */
data class AgentControlContribution(
    val id: String,
    val title: String,
    val description: String,
    val order: Int = 100,
    val promptGuidance: String = "",
    val disableReasoning: Boolean = false,
    val disableSubagent: Boolean = false,
    /** 省 Token 精简指令集：宿主把本次 run 的系统规则压缩到约一半。 */
    val compactInstructions: Boolean = false,
    /** 目标模式：宿主把输入内容登记为会话目标并自动续跑直至完成。 */
    val goalMode: Boolean = false,
) {
    init {
        require(ID_PATTERN.matches(id)) { "invalid agent control id: $id" }
        require(title.isNotBlank() && title.length <= 64) { "invalid agent control title: $id" }
        require(description.isNotBlank() && description.length <= 512) { "invalid agent control description: $id" }
        require(order in 0..10000) { "invalid agent control order: $id" }
        require(promptGuidance.length <= 16_000) { "agent control guidance is too long: $id" }
    }

    private companion object {
        val ID_PATTERN = Regex("^[a-z0-9][a-z0-9._-]{1,63}$")
    }
}

/** 功能入口。返回给用户的一句话结果；异常由宿主捕获并展示为失败。 */
data class FeatureContribution(
    val id: String,
    val title: String,
    val handler: () -> String,
    val description: String = "",
    val confirmText: String? = null,
) {
    init {
        require(ID_PATTERN.matches(id)) { "invalid feature id: $id" }
    }

    private companion object {
        val ID_PATTERN = Regex("^[a-z0-9][a-z0-9._-]{1,63}$")
    }
}

/**
 * 输入框加号菜单的插件贡献项。宿主按 [section] 渲染到对应分区，点击时调用 [featureId]
 * 对应的 UI 功能；插件不能直接注入 Compose 或任意宿主界面。
 */
data class ComposerMenuContribution(
    val id: String,
    val section: Section,
    val title: String,
    val summary: String = "",
    val icon: String = "extension",
    val featureId: String,
    val order: Int = 100,
) {
    enum class Section(val key: String) {
        INPUT("input"),
        CONTEXT("context"),
        EXTENSIONS("extensions");

        companion object {
            fun fromKey(value: String): Section? = entries.firstOrNull { it.key == value }
        }
    }

    init {
        require(ID_PATTERN.matches(id)) { "invalid composer menu id: $id" }
        require(ID_PATTERN.matches(featureId)) { "invalid composer menu feature id: $featureId" }
        require(title.isNotBlank() && title.length <= 64) { "invalid composer menu title" }
        require(summary.length <= 512) { "composer menu summary is too long" }
        require(order in 0..10000) { "invalid composer menu order: $order" }
    }

    private companion object {
        val ID_PATTERN = Regex("^[a-z0-9][a-z0-9._-]{1,63}$")
    }
}
