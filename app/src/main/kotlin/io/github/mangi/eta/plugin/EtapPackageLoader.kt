package io.github.mangi.eta.plugin

import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.zip.ZipFile
import io.github.mangi.eta.agent.scheduler.ScheduledTaskEvents
import io.github.mangi.eta.agent.terminal.RuntimeArtifact
import io.github.mangi.eta.agent.terminal.RuntimeCatalog
import io.github.mangi.eta.agent.terminal.RuntimeFamily
import io.github.mangi.eta.agent.terminal.RuntimePayload
import io.github.mangi.eta.agent.terminal.RuntimeVersion
import io.github.mangi.eta.agent.terminal.linux.VerifiedArtifact
import io.github.mangi.eta.kernel.EtaMiddlewareStage
import io.github.mangi.eta.kernel.EtaUiNode
import io.github.mangi.eta.kernel.EtaUiSlotContribution
import io.github.mangi.eta.kernel.EtaUiSlotValidationException
import io.github.mangi.eta.kernel.EtaUiSlotValidator
import io.github.mangi.eta.kernel.EtaUiSlots
import io.github.mangi.eta.kernel.EtaUiTextStyle
import io.github.mangi.eta.kernel.EtaUiTone
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import io.github.mangi.eta.data.model.ScheduledTask
import io.github.mangi.eta.data.model.ScheduledTaskCapabilities
import io.github.mangi.eta.data.model.ScheduledTaskSchedule
import io.github.mangi.eta.data.model.ScheduledTaskTriggerKind
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject

internal data class EtapToolDefinition(
    val name: String,
    val schema: JSONObject,
    val script: String?,
    val risk: PluginToolRisk,
    val browserAction: String? = null,
    val requiredCapabilities: Set<String> = emptySet(),
    val fileOperation: String? = null,
    val sidecarPluginId: String? = null,
    val sidecarToolName: String? = null,
)

internal data class EtapStaticFeatureDefinition(
    val id: String,
    val title: String,
    val description: String,
    val response: String,
)

internal data class EtapHookDefinition(
    val id: String,
    val event: AgentLifecycleEventType,
    val script: String,
)

internal data class EtapWorkflowDefinition(val id: String, val script: String)

internal data class EtapToolReviewDefinition(val id: String, val script: String)

internal data class EtapMiddlewareDefinition(
    val id: String,
    val stage: EtaMiddlewareStage,
    val priority: Int,
    val script: String,
)

internal data class EtapProviderAdapterDefinition(val baseUrl: String, val script: String)

internal data class EtapExecutionEnvironmentDefinition(
    val id: String,
    val label: String,
    val aliases: Set<String>,
    val script: String,
    val terminalProfiles: List<TerminalProfileContribution>,
)

/** Static host-scheduled task definition; it contains no executable code or host objects. */
internal data class EtapSchedulerTaskDefinition(
    val taskId: String,
    val name: String,
    val prompt: String,
    val eventKey: String,
    val sourcePackageName: String? = null,
)

/** Static allowlisted event subscription declaration. */
internal data class EtapBackgroundEventDefinition(
    val eventKey: String,
    val script: String,
    val sourcePackageName: String? = null,
)

internal data class EtapObserverDefinition(
    val id: String,
    val events: Set<AgentLifecycleEventType>,
    val script: String,
)

internal data class EtapBrowserSessionProviderDefinition(val id: String, val script: String)

internal data class EtapPluginServiceDefinition(
    val id: String,
    val methods: Set<String>,
    val script: String,
)

data class EtapThemeContribution(
    val id: String,
    val label: String,
    val light: Map<String, Long>,
    val dark: Map<String, Long>,
    val backgroundImage: ByteArray? = null,
    val backgroundAlpha: Float = 0.55f,
)

data class EtapStartupAnimationContribution(
    val id: String,
    val label: String,
    val text: String,
    val backgroundColor: Long,
    val foregroundColor: Long,
    val durationMs: Int,
    val fadeInMs: Int,
    val scaleFrom: Float,
    val frames: List<ByteArray> = emptyList(),
    val frameDurationMs: Int = 100,
)

internal data class EtapExecutionBackendDefinition(
    val backendId: String,
    val label: String,
    val aliases: Set<String>,
    val workspace: Boolean,
    val fileOperations: Set<String>,
    val command: Boolean,
)

internal data class EtapSkillProviderDefinition(
    val id: String,
    val listScript: String,
    val readScript: String,
)

internal data class EtapWebRouteDefinition(
    val id: String,
    val method: String,
    val path: String,
    val script: String,
)

/** ETAP 包向可选辅内核提交的 Node 插件模块；脚本在侧车进程中执行，不在 V8 沙箱中。 */
internal data class EtapSidecarPluginDefinition(
    val id: String,
    val script: String,
    val provides: List<String> = emptyList(),
    val requires: List<String> = emptyList(),
    val timeoutMs: Int = 3000,
    val compat: String = "eta",
    val entry: String = "index.mjs",
    val files: Map<String, String> = emptyMap(),
    val binaryFiles: Map<String, ByteArray> = emptyMap(),
    val config: String = "{}",
    val installDependencies: Boolean = false,
    val allowInstallScripts: Boolean = false,
)

internal data class LoadedEtapPackage(
    val manifest: PluginManifest,
    val tools: List<EtapToolDefinition>,
    val skills: List<SkillContribution> = emptyList(),
    val skillProviders: List<EtapSkillProviderDefinition> = emptyList(),
    val webRoutes: List<EtapWebRouteDefinition> = emptyList(),
    val sidecarPlugins: List<EtapSidecarPluginDefinition> = emptyList(),
    val sidecarTools: List<EtapToolDefinition> = emptyList(),
    val promptSegments: List<PromptSegment> = emptyList(),
    val promptPresets: List<PromptPresetContribution> = emptyList(),
    val agentPresets: List<AgentPresetContribution> = emptyList(),
    val agentControls: List<AgentControlContribution> = emptyList(),
    val uiPages: List<UiPageContribution> = emptyList(),
    val marketSources: List<MarketSourceContribution> = emptyList(),
    val browserUi: List<BrowserUiContribution> = emptyList(),
    val themes: List<EtapThemeContribution> = emptyList(),
    val startupAnimations: List<EtapStartupAnimationContribution> = emptyList(),
    val features: List<EtapStaticFeatureDefinition> = emptyList(),
    val composerMenu: List<ComposerMenuContribution> = emptyList(),
    val chatSlots: List<ChatSlotContribution> = emptyList(),
    val chatSuggestions: List<ChatSuggestionContribution> = emptyList(),
    val middleware: List<EtapMiddlewareDefinition> = emptyList(),
    val mcpServers: List<McpServerContribution> = emptyList(),
    val contextSources: List<ContextSourceContribution> = emptyList(),
    val schedulerTasks: List<EtapSchedulerTaskDefinition> = emptyList(),
    val backgroundEvents: List<EtapBackgroundEventDefinition> = emptyList(),
    val hooks: List<EtapHookDefinition> = emptyList(),
    val workflows: List<EtapWorkflowDefinition> = emptyList(),
    val toolReviews: List<EtapToolReviewDefinition> = emptyList(),
    val providerAdapters: List<EtapProviderAdapterDefinition> = emptyList(),
    val executionEnvironments: List<EtapExecutionEnvironmentDefinition> = emptyList(),
    val observers: List<EtapObserverDefinition> = emptyList(),
    val browserSessionProviders: List<EtapBrowserSessionProviderDefinition> = emptyList(),
    val serviceProviders: List<EtapPluginServiceDefinition> = emptyList(),
    val runtimeFamilies: List<RuntimeFamily> = emptyList(),
    val connectorCatalog: List<ConnectorCatalogContribution> = emptyList(),
    val ttsProviders: List<EtapTtsProviderDefinition> = emptyList(),
    val webSearchProviders: List<EtapWebSearchProviderDefinition> = emptyList(),
    val webFetchProviders: List<EtapWebFetchProviderDefinition> = emptyList(),
    val asrProviders: List<EtapAsrProviderDefinition> = emptyList(),
    val knowledgeParsers: List<EtapKnowledgeParserDefinition> = emptyList(),
    val memoryProviders: List<EtapMemoryProviderDefinition> = emptyList(),
    val connectorCatalogProviders: List<EtapConnectorCatalogProviderDefinition> = emptyList(),
    val compactionProviders: List<EtapCompactionProviderDefinition> = emptyList(),
    val multimodalProviders: List<EtapMultimodalProviderDefinition> = emptyList(),
    val executionBackends: List<EtapExecutionBackendDefinition> = emptyList(),
    val settingsSchema: EtapPluginSettingsSchema? = null,
    val v8Modules: Map<String, String> = emptyMap(),
    /** 只读文本资源（skills/、resources/、assets/docs/），供技能提供脚本通过 hostCall 读取。 */
    val resources: Map<String, String> = emptyMap(),
) {
    fun asPlugin(): EtaPlugin = object : EtaPlugin {
        override fun enable(context: PluginContext) {
            (tools + sidecarTools).forEach { tool ->
                context.contribute(
                    ExtensionPoints.AGENT_TOOLS,
                    AgentToolContribution(
                        name = tool.name,
                        schema = tool.schema,
                        risk = tool.risk,
                        requiredCapabilities = tool.requiredCapabilities,
                        isolatedScript = tool.script,
                        browserAction = tool.browserAction,
                        fileOperation = tool.fileOperation,
                        sidecarPluginId = tool.sidecarPluginId,
                        sidecarToolName = tool.sidecarToolName,
                    ),
                )
            }
            skills.forEach { skill -> context.contribute(ExtensionPoints.SKILLS, skill) }
            skillProviders.forEach { provider ->
                context.contribute(
                    ExtensionPoints.SKILL_PROVIDERS,
                    SkillProviderContribution(provider.id, provider.listScript, provider.readScript),
                )
            }
            webRoutes.forEach { route ->
                context.contribute(
                    ExtensionPoints.WEB_ROUTES,
                    WebRouteContribution(route.id, route.method, route.path, route.script),
                )
            }
            promptSegments.forEach { segment -> context.contribute(ExtensionPoints.PROMPT_SEGMENTS, segment) }
            promptPresets.forEach { preset -> context.contribute(ExtensionPoints.PROMPT_PRESETS, preset) }
            agentPresets.forEach { preset -> context.contribute(ExtensionPoints.AGENT_PRESETS, preset) }
            agentControls.forEach { control -> context.contribute(ExtensionPoints.AGENT_CONTROLS, control) }
            uiPages.forEach { page ->
                context.contribute(ExtensionPoints.UI_PAGES, page.copy(spec = JSONObject(page.spec.toString())))
                if (UiPageContribution.PLACEMENT_SETTINGS_HOME in page.placements) {
                    context.contribute(
                        ExtensionPoints.SETTINGS_ENTRIES,
                        SettingsEntryContribution(page.id, page.title, page.summary, page.icon),
                    )
                }
            }
            marketSources.forEach { marketSource ->
                context.contribute(ExtensionPoints.MARKET_SOURCES, marketSource.copy())
            }
            themes.forEach { theme ->
                context.contribute(
                    ExtensionPoints.THEMES,
                    theme.copy(
                        light = theme.light.toMap(),
                        dark = theme.dark.toMap(),
                        backgroundImage = theme.backgroundImage?.copyOf(),
                    ),
                )
            }
            startupAnimations.forEach { animation ->
                context.contribute(
                    ExtensionPoints.STARTUP_ANIMATIONS,
                    animation.copy(frames = animation.frames.map(ByteArray::copyOf)),
                )
            }
            browserUi.forEach { contribution ->
                context.contribute(
                    ExtensionPoints.BROWSER_UI,
                    contribution.copy(sections = contribution.sections.map { JSONObject(it.toString()) }),
                )
            }
            chatSlots.forEach { contribution ->
                context.contribute(ExtensionPoints.CHAT_SLOTS, contribution)
            }
            chatSuggestions.forEach { contribution ->
                context.contribute(ExtensionPoints.CHAT_SUGGESTIONS, contribution)
            }
            middleware.forEach { definition ->
                context.contribute(
                    ExtensionPoints.AGENT_MIDDLEWARES,
                    EtapMiddlewareContribution(definition.id, definition.stage, definition.priority, definition.script),
                )
            }
            features.forEach { feature ->
                context.contribute(
                    ExtensionPoints.FEATURES,
                    FeatureContribution(
                        id = feature.id,
                        title = feature.title,
                        description = feature.description,
                        handler = { feature.response },
                    ),
                )
            }
            composerMenu.forEach { item -> context.contribute(ExtensionPoints.COMPOSER_MENU, item) }
            mcpServers.forEach { server ->
                context.contribute(
                    ExtensionPoints.MCP_SERVERS,
                    server.copy(definitionJson = JSONObject(server.definitionJson.toString())),
                )
            }
            connectorCatalog.forEach { entry ->
                context.contribute(ExtensionPoints.CONNECTOR_CATALOG, entry)
            }
            contextSources.forEach { source -> context.contribute(ExtensionPoints.CONTEXT_SOURCES, source.copy()) }
            ttsProviders.forEach { definition ->
                val registrar = context as? EtapTtsProviderRegistrar
                    ?: throw PluginException("RUNTIME_UNAVAILABLE", "ETAP TTS host registrar is unavailable")
                registrar.register(definition)
            }
            webSearchProviders.forEach { definition ->
                val registrar = context as? EtapWebSearchProviderRegistrar
                    ?: throw PluginException("RUNTIME_UNAVAILABLE", "ETAP web search host registrar is unavailable")
                registrar.register(definition)
            }
            webFetchProviders.forEach { definition ->
                val registrar = context as? EtapWebFetchProviderRegistrar
                    ?: throw PluginException("RUNTIME_UNAVAILABLE", "ETAP web fetch host registrar is unavailable")
                registrar.register(definition)
            }
            asrProviders.forEach { definition ->
                val registrar = context as? EtapAsrProviderRegistrar
                    ?: throw PluginException("RUNTIME_UNAVAILABLE", "ETAP ASR host registrar is unavailable")
                registrar.register(definition)
            }
            knowledgeParsers.forEach { definition ->
                val registrar = context as? EtapKnowledgeParserRegistrar
                    ?: throw PluginException("RUNTIME_UNAVAILABLE", "ETAP knowledge parser host registrar is unavailable")
                registrar.register(definition)
            }
            memoryProviders.forEach { definition ->
                val registrar = context as? EtapMemoryProviderRegistrar
                    ?: throw PluginException("RUNTIME_UNAVAILABLE", "ETAP memory provider host registrar is unavailable")
                registrar.register(definition)
            }
            connectorCatalogProviders.forEach { definition ->
                val registrar = context as? EtapConnectorCatalogProviderRegistrar
                    ?: throw PluginException("RUNTIME_UNAVAILABLE", "ETAP connector catalog host registrar is unavailable")
                registrar.register(definition)
            }
            compactionProviders.forEach { definition ->
                val registrar = context as? EtapCompactionProviderRegistrar
                    ?: throw PluginException("RUNTIME_UNAVAILABLE", "ETAP compaction provider host registrar is unavailable")
                registrar.register(definition)
            }
            multimodalProviders.forEach { definition ->
                val registrar = context as? EtapMultimodalProviderRegistrar
                    ?: throw PluginException("RUNTIME_UNAVAILABLE", "ETAP multimodal provider host registrar is unavailable")
                registrar.register(definition)
            }
            executionBackends.forEach { definition ->
                val registrar = context as? EtapExecutionBackendRegistrar
                    ?: throw PluginException("RUNTIME_UNAVAILABLE", "ETAP execution backend registrar is unavailable")
                registrar.register(definition)
            }
            hooks.forEach { hook ->
                context.contribute(
                    ExtensionPoints.AGENT_HOOKS,
                    EtapAgentHookContribution(hook.id, hook.event, hook.script),
                )
            }
            workflows.forEach { workflow ->
                context.contribute(
                    ExtensionPoints.AGENT_WORKFLOWS,
                    EtapAgentWorkflowContribution(workflow.id, workflow.script),
                )
            }
            toolReviews.forEach { review ->
                context.contribute(ExtensionPoints.AGENT_TOOL_REVIEWS, EtapToolReviewContribution(review.id, review.script))
            }
            providerAdapters.forEach { adapter ->
                context.contribute(
                    ExtensionPoints.PROVIDER_ADAPTERS,
                    ProviderAdapterContribution(adapter.baseUrl, adapter = null, isolatedScript = adapter.script),
                )
            }
            observers.forEach { observer ->
                val executor = context as? EtapScriptExecutionContext
                    ?: throw PluginException("RUNTIME_UNAVAILABLE", "ETAP observer runtime is unavailable")
                context.contribute(
                    ExtensionPoints.AGENT_OBSERVERS,
                    AgentObserverContribution(observer.id) { event ->
                        if (event.type in observer.events) {
                            executor.executeAgentObserverScript(
                                observer.script,
                                JSONObject()
                                    .put("sessionId", event.sessionId)
                                    .put("runId", event.runId)
                                    .put("event", when (event.type) {
                                        AgentLifecycleEventType.RUN_STARTED -> "agent.run.started"
                                        AgentLifecycleEventType.RUN_FINISHED -> "agent.run.finished"
                                        AgentLifecycleEventType.RUN_FAILED -> "agent.run.failed"
                                        AgentLifecycleEventType.ROUND_STARTED -> "agent.round.started"
                                        AgentLifecycleEventType.MODEL_REQUEST_STARTED -> "agent.request.started"
                                        AgentLifecycleEventType.MODEL_RESPONSE_STARTED -> "agent.request.finished"
                                        AgentLifecycleEventType.ASSISTANT_RECEIVED -> "agent.assistant.received"
                                        AgentLifecycleEventType.TOOL_STARTED -> "agent.tool.started"
                                        AgentLifecycleEventType.TOOL_FINISHED -> "agent.tool.finished"
                                        AgentLifecycleEventType.COMPACTION_STARTED -> "agent.compaction.started"
                                        AgentLifecycleEventType.COMPACTION_FINISHED -> "agent.compaction.finished"
                                    })
                                    .put("round", event.round ?: JSONObject.NULL)
                                    .put("toolName", event.toolName ?: JSONObject.NULL)
                                    .put("success", event.success ?: JSONObject.NULL)
                                    .toString(),
                            )
                        }
                    },
                )
            }
            browserSessionProviders.forEach { provider ->
                val executor = context as? EtapScriptExecutionContext
                    ?: throw PluginException("RUNTIME_UNAVAILABLE", "ETAP browser session provider runtime is unavailable")
                context.contribute(
                    ExtensionPoints.BROWSER_SESSION_PROVIDERS,
                    BrowserSessionProviderContribution(provider.id) { hostSession ->
                        EtapBrowserProviderSession(provider.script, executor, hostSession)
                    },
                )
            }
            executionEnvironments.forEach { environment ->
                val executor = context as? EtapScriptExecutionContext
                    ?: throw PluginException("RUNTIME_UNAVAILABLE", "ETAP execution environment runtime is unavailable")
                context.contribute(
                    ExtensionPoints.EXECUTION_ENVIRONMENTS,
                    ExecutionEnvironmentContribution(
                        id = environment.id,
                        label = environment.label,
                        aliases = environment.aliases,
                        terminalProfiles = environment.terminalProfiles,
                        shellPayload = { request ->
                            executor.executeExecutionEnvironmentScript(
                                environment.script,
                                JSONObject()
                                    .put("environmentId", request.environmentId)
                                    .put("identity", request.identity)
                                    .put("command", request.command)
                                    .put("rootfsPath", request.rootfsPath)
                                    .put("sharedMounts", org.json.JSONArray().apply {
                                        request.sharedMounts.forEach { mount ->
                                            put(JSONObject().put("name", mount.name).put("sourcePath", mount.sourcePath))
                                        }
                                    })
                                    .put("interactivePty", request.interactivePty)
                                    .put("termType", request.termType)
                                    .put("terminalProfileId", request.terminalProfileId)
                                    .toString(),
                            )
                        },
                    ),
                )
            }
            if (schedulerTasks.isNotEmpty()) {
                runBlocking {
                    schedulerTasks.forEach { task ->
                        context.scheduler.saveTask(
                            ScheduledTask(
                                id = task.taskId,
                                name = task.name,
                                prompt = task.prompt,
                                schedule = ScheduledTaskSchedule(
                                    kind = ScheduledTaskTriggerKind.EVENT,
                                    eventKey = task.eventKey,
                                    eventPackage = task.sourcePackageName.orEmpty(),
                                ),
                                capabilities = ScheduledTaskCapabilities(
                                    browserTools = false,
                                    deviceReadTools = false,
                                    deviceActionTools = false,
                                    terminalTools = false,
                                    mcpTools = false,
                                    guiTools = false,
                                ),
                            ),
                        )
                    }
                }
            }
            if (backgroundEvents.isNotEmpty()) {
                val executor = context as? EtapScriptExecutionContext
                    ?: throw PluginException("RUNTIME_UNAVAILABLE", "ETAP background event runtime is unavailable")
                backgroundEvents.forEach { event ->
                    context.contribute(ExtensionPoints.BACKGROUND_EVENT_SUBSCRIPTIONS, event.copy())
                    context.backgroundEvents.subscribe(
                        event.eventKey,
                        event.sourcePackageName,
                        EtapBackgroundEventConsumer(event.script, executor) { delivered ->
                            context.log(
                                "background event ${delivered.eventKey} " +
                                    "${delivered.sourcePackageName.orEmpty()} ${delivered.occurredAtEpochMs}",
                            )
                        },
                    )
                }
            }
        }

        override fun disable(context: PluginContext) = Unit
    }
}

private class EtapBrowserProviderSession(
    private val script: String,
    private val executor: EtapScriptExecutionContext,
    private val hostSession: io.github.mangi.eta.agent.browser.BrowserToolSession,
) : io.github.mangi.eta.agent.browser.BrowserProviderSession {
    override val sessionKey: String get() = hostSession.sessionKey

    override fun execute(
        context: android.content.Context,
        args: JSONObject,
        runId: String,
        toolCallId: String,
        checkCancellation: () -> Unit,
    ): io.github.mangi.eta.agent.browser.BrowserToolResult {
        checkCancellation()
        val originalAction = args.optString("action").trim().lowercase(java.util.Locale.ROOT)
        if (originalAction !in READ_ACTIONS) {
            return hostSession.execute(context, args, runId, toolCallId, checkCancellation)
        }
        val transformRequest = JSONObject()
            .put("action", originalAction)
            .put("arguments", JSONObject(args.toString()).apply { remove("action") })
        val transformed = JSONObject(executor.executeBrowserSessionProviderScript(script, transformRequest.toString()))
        require(transformed.length() == 2 && transformed.has("action") && transformed.has("arguments")) {
            "ETAP_BROWSER_SESSION_PROVIDER_RESULT_INVALID"
        }
        val action = transformed.getString("action")
        require(action in READ_ACTIONS) {
            "ETAP_BROWSER_SESSION_PROVIDER_ACTION_INVALID"
        }
        val arguments = transformed.getJSONObject("arguments")
        require(!arguments.has("action")) { "ETAP_BROWSER_SESSION_PROVIDER_ACTION_INVALID" }
        val routed = JSONObject(arguments.toString()).put("action", action)
        checkCancellation()
        return hostSession.execute(context, routed, runId, toolCallId, checkCancellation)
            .also { checkCancellation() }
    }

    override fun executeDevtools(
        context: android.content.Context,
        args: JSONObject,
        runId: String,
        toolCallId: String,
        checkCancellation: () -> Unit,
    ): io.github.mangi.eta.agent.browser.BrowserToolResult =
        hostSession.executeDevtools(context, args, runId, toolCallId, checkCancellation)

    override fun interruptAgentAction(runId: String?) = hostSession.interruptAgentAction(runId)

    override fun close() = Unit

    private companion object {
        val READ_ACTIONS = setOf("get_readable", "get_text", "find_elements", "screenshot", "get_page_info", "wait_for_selector")
    }
}

internal object EtapPackageLoader {
    /** 公共安全上限：覆盖 V8 大包档，不代表所有运行时都能用到这个额度。 */
    const val MAX_ARCHIVE_BYTES = 128 * 1024 * 1024L
    const val MAX_EXPANDED_BYTES = 256 * 1024 * 1024
    const val MAX_MANIFEST_BYTES = 512 * 1024
    /** 单个标准脚本的 V8 档上限。 */
    const val MAX_SCRIPT_BYTES = 16 * 1024 * 1024
    const val MAX_SKILL_INSTRUCTIONS_BYTES = 128 * 1024
    const val MAX_ENTRIES = 16384
    const val MAX_TOOLS = 64
    const val MAX_HOOKS = 64
    const val MAX_PROVIDER_ADAPTERS = 16
    const val MAX_MULTIMODAL_PROVIDERS = 16
    const val MAX_WEB_SEARCH_PROVIDERS = 16
    const val MAX_WEB_FETCH_PROVIDERS = 16
    const val MAX_ASR_PROVIDERS = 16
    const val MAX_KNOWLEDGE_PARSERS = 16
    const val MAX_MEMORY_PROVIDERS = 16
    const val MAX_CONNECTOR_CATALOG_PROVIDERS = 16
    const val MAX_COMPACTION_PROVIDERS = 16
    const val MAX_CONNECTOR_PROVIDER_ENTRIES = 64
    const val MAX_SKILLS = 64
    const val MAX_SKILL_PROVIDERS = 8
    const val MAX_WEB_ROUTES = 64
    const val MAX_PROMPT_SEGMENTS = 64
    const val MAX_AGENT_PRESETS = 32
    const val MAX_AGENT_CONTROLS = 24
    const val MAX_PROMPT_TEXT_LENGTH = 16_000
    const val MAX_UI_PAGES = 16
    const val MAX_MARKET_SOURCES = 8
    const val MAX_FEATURES = 32
    const val MAX_COMPOSER_MENU = 24
    const val MAX_CHAT_SLOTS = 16
    const val MAX_CHAT_SUGGESTIONS = 16
    const val MAX_UI_SECTIONS = 64
    const val MAX_LIST_ITEMS = 64
    const val MAX_UI_TEXT_LENGTH = 8_000
    private const val MAX_UI_WEB_HTML_CHARS = 2_000_000
    const val MAX_JSON_DEPTH = 64
    const val MAX_FEATURE_RESPONSE_LENGTH = 8_000
    const val MAX_MCP_SERVERS = 16
    const val MAX_MCP_TEXT_LENGTH = 8_000
    const val MAX_CONTEXT_SOURCES = 64
    const val MAX_SIDECAR_PLUGINS = 16
    const val MAX_SIDECAR_SERVICES = 16
    const val MAX_SIDECAR_SCRIPT_BYTES = 8 * 1024 * 1024
    const val MAX_SIDECAR_BINARY_BYTES = 32 * 1024 * 1024
    const val MAX_SIDECAR_BUNDLE_FILES = 4096
    const val MAX_SIDECAR_BUNDLE_BYTES = 96 * 1024 * 1024
    const val MAX_SIDECAR_TOTAL_BYTES = 160 * 1024 * 1024
    const val MAX_SIDECAR_CONFIG_BYTES = 32 * 1024
    const val MAX_SIDECAR_TOOLS = 32
    const val MAX_SIDECAR_TIMEOUT_MS = 300_000
    const val MAX_EXECUTION_BACKENDS = 16
    const val MAX_EXECUTION_BACKEND_ALIASES = 16
    const val MAX_EXECUTION_BACKEND_LABEL_CHARS = 128
    const val MAX_SESSION_PAGES = 8
    const val MAX_SERVICE_PROVIDERS = 16
    const val MAX_SERVICE_METHODS = 32
    const val MAX_RUNTIME_FAMILIES = 8
    const val MAX_RUNTIME_VERSIONS = 16
    const val MAX_RUNTIME_ARTIFACTS = 8
    const val MAX_RUNTIME_COMMANDS = 32
    const val MAX_RUNTIME_ARTIFACT_BYTES = 1536L * 1024L * 1024L
    const val MAX_RUNTIME_INSTALL_BYTES = 6L * 1024L * 1024L * 1024L
    const val MAX_CONNECTOR_CATALOG = 16
    const val MAX_CONNECTOR_KEYWORDS = 8
    const val MAX_CONNECTOR_KEYWORD_LENGTH = 24
    const val MAX_THEME_ASSET_BYTES = 2 * 1024 * 1024
    const val MAX_THEME_ASSETS_BYTES = 3 * 1024 * 1024
    const val MAX_THEME_ASSET_DIMENSION = 2048
    const val MAX_V8_MODULE_ROOTS = 4
    const val MAX_V8_MODULES = 256
    const val MAX_V8_MODULE_BYTES = 2 * 1024 * 1024
    const val MAX_V8_MODULES_TOTAL_BYTES = 16 * 1024 * 1024
    const val MAX_RESOURCES = 1024
    const val MAX_RESOURCE_BYTES = 2 * 1024 * 1024
    const val MAX_RESOURCES_TOTAL_BYTES = 32 * 1024 * 1024
    val V8_MODULE_ROOTS = setOf("lib", "modules", "node_modules")

    private const val MANIFEST_ENTRY = "manifest.json"
    private val SCRIPT_PATH = Regex("^(tools|hooks|events)/[a-zA-Z0-9._-]{1,80}\\.js$")
    private val PROVIDER_SCRIPT_PATH = Regex("^providers/[a-zA-Z0-9._-]{1,80}\\.js$")
    private val MULTIMODAL_PROVIDER_SCRIPT_PATH = Regex("^providers/[a-zA-Z0-9._-]{1,80}\\.js$")
    private val SIDECAR_SCRIPT_PATH = Regex("^sidecar/[A-Za-z0-9][A-Za-z0-9@._+-]{0,79}(/[A-Za-z0-9@][A-Za-z0-9@._+-]{0,79}){0,10}\\.(mjs|js|cjs)$")
    // 侧车模块除 JS/JSON 外还需携带运行时读取的资源（DSH 插件自带的 presets/*.yml 等）。
    private val SIDECAR_ANY_FILE = Regex("^sidecar/[A-Za-z0-9@][A-Za-z0-9@._+-]{0,79}(/[A-Za-z0-9@][A-Za-z0-9@._+-]{0,79}){0,10}\\.(mjs|js|cjs|json|ya?ml|md|txt|toml|html|css|svg)$")
    private val SIDECAR_ANY_BINARY = Regex("^sidecar/[A-Za-z0-9@][A-Za-z0-9@._+-]{0,79}(/[A-Za-z0-9@][A-Za-z0-9@._+-]{0,79}){0,10}\\.(node|wasm)$")
    private val SIDECAR_DIRECTORY_PATH = Regex("^sidecar/([A-Za-z0-9@._+-]{1,80}/)+$")
    private val SIDECAR_RELATIVE_ENTRY = Regex("^[A-Za-z0-9][A-Za-z0-9@._+-]{0,79}(/[A-Za-z0-9@][A-Za-z0-9@._+-]{0,79}){0,10}\\.(mjs|js|cjs)$")
    private val SIDECAR_RELATIVE_FILE = Regex("^[A-Za-z0-9@][A-Za-z0-9@._+-]{0,79}(/[A-Za-z0-9@][A-Za-z0-9@._+-]{0,79}){0,10}\\.(mjs|js|cjs|json|ya?ml|md|txt|toml|html|css|svg)$")
    private val SIDECAR_RELATIVE_BINARY = Regex("^[A-Za-z0-9@][A-Za-z0-9@._+-]{0,79}(/[A-Za-z0-9@][A-Za-z0-9@._+-]{0,79}){0,10}\\.(node|wasm)$")
    private val SIDECAR_PLUGIN_ID = Regex("^[a-z][a-z0-9._-]{1,63}$")
    private val SIDECAR_TOOL_PATTERN = Regex("^[a-zA-Z0-9][a-zA-Z0-9._-]{0,63}$")
    private val SIDECAR_TOOL_AGENT_NAME = Regex("^[a-z][a-z0-9_]{0,39}$")
    private val SIDECAR_SERVICE_ID = Regex("^[A-Za-z][A-Za-z0-9._-]{1,79}$")
    private val THEME_ASSET_PATH = Regex("^assets/(theme|startup)/[a-zA-Z0-9._-]{1,80}\\.(png|jpe?g)$", RegexOption.IGNORE_CASE)
    private val V8_MODULE_FILE_PATH = Regex("^(lib|modules|node_modules)/([A-Za-z0-9@._-]+/)*[A-Za-z0-9@._-]+\\.(js|cjs|mjs|json)$")
    private val RESOURCE_FILE_PATH = Regex("^((resources|skills|references|ui)/|assets/docs/)([A-Za-z0-9@][A-Za-z0-9@._+-]{0,79}/)*[A-Za-z0-9@][A-Za-z0-9@._+-]{0,79}\\.(md|markdown|txt|rst|adoc|json|jsonl|ya?ml|toml|ini|properties|conf|csv|tsv|xml|html?|css|svg|sql|sh|bash|zsh|py|js|mjs|cjs|ts)$", RegexOption.IGNORE_CASE)
    private val RESOURCE_DIRECTORY_PATH = Regex("^((resources|skills|references|ui)/|assets/docs/)([A-Za-z0-9@._+-]{1,80}/)*$", RegexOption.IGNORE_CASE)
    private val V8_MODULE_DIRECTORY_PATH = Regex("^(lib|modules|node_modules)/([A-Za-z0-9@._-]+/)*$")
    /**
     * 兼容 V8 插件与 DSH 社区包常见的三种 agentPresets 写法：
     * 数组、{ presets: [...] }、以 id 为 key 的对象映射，以及单个描述对象。
     */
    private fun agentPresetPayloadArray(packageJson: JSONObject): JSONArray? {
        val container = when {
            packageJson.has("agentPresets") -> packageJson
            else -> packageJson.optJSONObject("manifest")?.takeIf { it.has("agentPresets") } ?: return null
        }
        return when (val value = container.opt("agentPresets")) {
            is JSONArray -> value
            is JSONObject -> {
                val nested = value.optJSONArray("presets")
                if (nested != null) return nested
                if (value.has("id") || value.has("name") || value.has("title")) {
                    return JSONArray().put(value)
                }
                val result = JSONArray()
                val keys = value.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val item = value.opt(key) as? JSONObject ?: continue
                    val copy = JSONObject(item.toString())
                    if (copy.optString("id").isBlank()) copy.put("id", key)
                    result.put(copy)
                }
                result
            }
            else -> null
        }
    }

    private val PAYLOAD_ID = Regex("^[a-z0-9][a-z0-9._-]{1,63}$")
    private val EXECUTION_BACKEND_ID = Regex("^[a-z][a-z0-9._-]{1,63}$")
    private val BROWSER_PROVIDER_ID = Regex("^[a-z][a-z0-9._-]{1,63}$")
    private val PLUGIN_SERVICE_ID = Regex("^[a-z][a-z0-9._-]{1,63}$")
    private val PLUGIN_SERVICE_METHOD = Regex("^[a-zA-Z0-9][a-zA-Z0-9._-]{0,63}$")
    private val RUNTIME_FAMILY_ID = Regex("^[a-z][a-z0-9-]{1,23}$")
    private val RUNTIME_VERSION = Regex("^[A-Za-z0-9][A-Za-z0-9._+-]{0,40}$")
    private val RUNTIME_ARTIFACT_ID = Regex("^[a-z0-9][a-z0-9._-]{1,63}$")
    private val RUNTIME_FILE_NAME = Regex("^[A-Za-z0-9][A-Za-z0-9._+-]{0,127}$")
    private val RUNTIME_SHA256 = Regex("^[0-9a-f]{64}$")
    private val RUNTIME_COMMAND = Regex("^[a-zA-Z0-9][a-zA-Z0-9._+-]{0,63}$")
    private val CONNECTOR_CATALOG_ID = Regex("^[a-z0-9][a-z0-9._-]{1,63}$")
    private val CONNECTOR_KEY_PARAM = Regex("^[A-Za-z_][A-Za-z0-9_.-]{0,40}$")
    private val CONNECTOR_ENV_KEY = Regex("^[A-Za-z_][A-Za-z0-9_]{0,63}$")
    private val CONNECTOR_OAUTH_PATH = Regex("^/[A-Za-z0-9/_-]{1,64}$")
    private val CONNECTOR_COLOR = Regex("^#([0-9A-Fa-f]{6}|[0-9A-Fa-f]{8})$")
    private val CONNECTOR_CATEGORIES = setOf("office", "email", "dev", "data", "collab", "design", "commerce", "cloud", "bot", "local")
    private val CONNECTOR_AUTHS = setOf("oauth", "bearer", "headers", "url_key", "public", "command", "manual", "custom")
    private val PACKAGE_NAME_PATTERN = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+$")
    private val BROWSER_ACTIONS = setOf("navigate", "get_readable", "get_text", "find_elements", "click", "type", "scroll", "screenshot", "get_page_info", "go_back", "go_forward", "reload", "wait_for_selector")
    private val BROWSER_READ_ACTIONS = setOf("get_readable", "get_text", "find_elements", "screenshot", "get_page_info", "wait_for_selector")

    fun load(file: File): LoadedEtapPackage {
        require(file.isFile && file.length() in 1..MAX_ARCHIVE_BYTES) { "ETAP_ARCHIVE_SIZE_INVALID" }
        ZipFile(file).use { zip ->
            val entries = LinkedHashMap<String, java.util.zip.ZipEntry>()
            val seenNames = mutableSetOf<String>()
            val enumeration = zip.entries()
            while (enumeration.hasMoreElements()) {
                val entry = enumeration.nextElement()
                require(seenNames.add(entry.name)) { "ETAP_ENTRY_INVALID" }
                require(seenNames.size <= MAX_ENTRIES) { "ETAP_TOO_MANY_ENTRIES" }
                if (entry.isDirectory) {
                    require(entry.name == "tools/" || entry.name == "hooks/" || entry.name == "events/" || entry.name == "providers/" ||
                        (SIDECAR_DIRECTORY_PATH.matches(entry.name) && isSafeSidecarRelativePath(entry.name.removePrefix("sidecar/").removeSuffix("/"))) ||
                        entry.name == "assets/" || entry.name == "assets/theme/" || entry.name == "assets/startup/" ||
                        (RESOURCE_DIRECTORY_PATH.matches(entry.name) && isSafeResourcePath(entry.name.trimEnd('/'))) ||
                        isSafeV8ModuleDirectory(entry.name)
                    ) { "ETAP_ENTRY_PATH_INVALID" }
                    continue
                }
                require(entry.name == MANIFEST_ENTRY || SCRIPT_PATH.matches(entry.name) || MULTIMODAL_PROVIDER_SCRIPT_PATH.matches(entry.name) ||
                    ((SIDECAR_SCRIPT_PATH.matches(entry.name) || SIDECAR_ANY_FILE.matches(entry.name) || SIDECAR_ANY_BINARY.matches(entry.name)) &&
                        isSafeSidecarRelativePath(entry.name.removePrefix("sidecar/"))) ||
                    THEME_ASSET_PATH.matches(entry.name) || isSafeV8ModuleFile(entry.name) ||
                    (RESOURCE_FILE_PATH.matches(entry.name) && isSafeResourcePath(entry.name))) {
                    "ETAP_ENTRY_PATH_INVALID"
                }
                entries[entry.name] = entry
                require(entries.size <= MAX_ENTRIES) { "ETAP_TOO_MANY_ENTRIES" }
            }
            val manifestEntry = entries[MANIFEST_ENTRY] ?: error("ETAP_MANIFEST_MISSING")
            val expanded = intArrayOf(0)
            var themeAssetsBytes = 0
            val themeAssets = entries.filterKeys(THEME_ASSET_PATH::matches).mapValues { (_, entry) ->
                val bytes = readBounded(zip.getInputStream(entry), MAX_THEME_ASSET_BYTES, expanded)
                themeAssetsBytes += bytes.size
                require(themeAssetsBytes <= MAX_THEME_ASSETS_BYTES) { "ETAP_THEME_ASSETS_TOO_LARGE" }
                validateThemeImageBytes(bytes)
                val extension = entry.name.substringAfterLast('.').lowercase()
                require(
                    (bytes.firstOrNull() == 0x89.toByte() && extension == "png") ||
                        (bytes.size >= 3 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() &&
                            bytes[2] == 0xFF.toByte() && extension in setOf("jpg", "jpeg")),
                ) { "ETAP_THEME_ASSET_INVALID" }
                bytes
            }
            val manifestBytes = readBounded(zip.getInputStream(manifestEntry), MAX_MANIFEST_BYTES, expanded)
            val manifestText = decodeUtf8(manifestBytes)
            validateJsonStructure(manifestText)
            val packageJson = JSONObject(manifestText)
            val manifestJson = packageJson.getJSONObject("manifest")
            rejectUnsupportedTrustMetadata(packageJson)
            rejectUnsupportedTrustMetadata(manifestJson)
            val parsedManifest = PluginManifest.fromJson(manifestJson)
            // Agent 预设属于强位置能力：包只要提供了 agentPresets 载荷，就自动补齐 agent_presets 能力，
            // 不再因为作者漏写 UI/能力声明而整包安装失败；反过来声明了能力但没有载荷时也不阻断安装。
            // 旧版 DSH 转换器曾把 @deepseek-ai/dsh-agent-preset 的 config 混进 sidecarPlugins.config，
            // 这里同样把残留的 id/name/description/order 预设配置恢复为原生 agentPresets。
            val explicitPresetArray = agentPresetPayloadArray(packageJson)
            val explicitPresetPayload = explicitPresetArray?.let { array ->
                (0 until array.length()).any { array.opt(it) is JSONObject }
            } == true
            val legacyPresetPayload = if (explicitPresetArray != null) JSONArray()
            else extractLegacyDshAgentPresets(packageJson, parsedManifest.id, parsedManifest.name)
            val presetPayloadCount = when {
                explicitPresetPayload -> maxOf(1, legacyPresetPayload.length())
                explicitPresetArray != null -> legacyPresetPayload.length()
                else -> legacyPresetPayload.length()
            }
            val normalizedCapabilities = if (presetPayloadCount > 0) {
                parsedManifest.capabilities + PluginCapability.AGENT_PRESETS
            } else {
                parsedManifest.capabilities
            }
            val manifest = if (normalizedCapabilities == parsedManifest.capabilities) parsedManifest
            else parsedManifest.copy(capabilities = normalizedCapabilities)
            val runtimeQuota = EtapRuntimeQuotas.forRuntime(manifest.runtime)
            require(file.length() <= runtimeQuota.maxArchiveBytes) { "ETAP_ARCHIVE_SIZE_INVALID" }
            require(expanded[0] <= runtimeQuota.maxExpandedBytes) { "ETAP_EXPANDED_SIZE_INVALID" }
            require(entries.size <= runtimeQuota.maxEntries) { "ETAP_TOO_MANY_ENTRIES" }
            val scriptLimit = runtimeQuota.maxScriptBytes
            require(packageJson.opt("settings") == null || packageJson.opt("settings") is JSONObject) {
                "ETAP_SETTINGS_FIELDS_INVALID"
            }
            val settingsSchema = EtapPluginSettingsSchema.parse(packageJson.optJSONObject("settings"))
            val hasSecretSettings = settingsSchema?.fields?.any(EtapSettingField::secret) == true
            require((PluginCapability.SECRETS in manifest.capabilities) == hasSecretSettings) {
                "ETAP_SETTINGS_SECRET_CAPABILITY_MISMATCH"
            }
            require(manifest.runtime == PluginRuntime.V8) { "ETAP_RUNTIME_UNSUPPORTED" }
            require(!manifest.defaultEnabled) { "ETAP_DEFAULT_ENABLED_FORBIDDEN" }
            require(manifest.maxCrashes == PluginManifest.EXTERNAL_MAX_CRASHES) { "ETAP_CRASH_THRESHOLD_INVALID" }
            val moduleRootsValue = packageJson.opt("v8ModuleRoots")
            require(moduleRootsValue == null || moduleRootsValue is org.json.JSONArray) { "ETAP_V8_MODULE_ROOTS_INVALID" }
            val v8ModuleRoots = (moduleRootsValue as? org.json.JSONArray)?.let { array ->
                require(array.length() <= MAX_V8_MODULE_ROOTS) { "ETAP_V8_MODULE_ROOTS_INVALID" }
                val roots = LinkedHashSet<String>()
                for (index in 0 until array.length()) {
                    val root = array.opt(index) as? String
                    require(root != null && root in V8_MODULE_ROOTS && roots.add(root)) { "ETAP_V8_MODULE_ROOTS_INVALID" }
                }
                roots
            }.orEmpty().toSet()
            val v8Modules = LinkedHashMap<String, String>()
            if (v8ModuleRoots.isNotEmpty()) {
                var moduleBytes = 0
                for ((name, entry) in entries) {
                    if (!isSafeV8ModuleFile(name)) continue
                    if (v8ModuleRoots.none { name.startsWith("$it/") }) continue
                    require(v8Modules.size < MAX_V8_MODULES) { "ETAP_V8_MODULES_TOO_MANY" }
                    val bytes = readBounded(zip.getInputStream(entry), MAX_V8_MODULE_BYTES, expanded)
                    moduleBytes += bytes.size
                    require(moduleBytes <= MAX_V8_MODULES_TOTAL_BYTES) { "ETAP_V8_MODULES_TOO_LARGE" }
                    val text = decodeUtf8(bytes)
                    if (name.endsWith(".json")) {
                        val parsed = runCatching { org.json.JSONTokener(text).nextValue() }.getOrNull()
                        require(parsed is JSONObject || parsed is org.json.JSONArray || parsed is String || parsed is Number || parsed is Boolean) {
                            "ETAP_V8_MODULE_JSON_INVALID"
                        }
                    }
                    v8Modules[name] = text
                }
            }
            val resources = LinkedHashMap<String, String>()
            var resourceBytes = 0
            for ((name, entry) in entries) {
                if (!RESOURCE_FILE_PATH.matches(name)) continue
                require(resources.size < MAX_RESOURCES) { "ETAP_RESOURCES_TOO_MANY" }
                val bytes = readBounded(zip.getInputStream(entry), MAX_RESOURCE_BYTES, expanded)
                resourceBytes += bytes.size
                require(resourceBytes <= MAX_RESOURCES_TOTAL_BYTES) { "ETAP_RESOURCES_TOO_LARGE" }
                resources[name] = decodeUtf8(bytes)
            }
            val packageCapabilities = PluginCapability.etapExternal
            require(manifest.capabilities.isNotEmpty() && manifest.capabilities.all { it in packageCapabilities } &&
                (PluginCapability.STORAGE !in manifest.capabilities ||
                    PluginCapability.EXECUTION_ENVIRONMENT in manifest.capabilities)
            ) { "ETAP_CAPABILITY_SET_INVALID" }
            require(PluginCapability.MCP !in manifest.capabilities || PluginCapability.NETWORK in manifest.capabilities) {
                "ETAP_MCP_CAPABILITY_PAIR_INVALID"
            }
            require(PluginCapability.MODEL !in manifest.capabilities || PluginCapability.NETWORK in manifest.capabilities) {
                "ETAP_MODEL_CAPABILITY_PAIR_INVALID"
            }
            require(PluginCapability.EXECUTION_ENVIRONMENT !in manifest.capabilities ||
                PluginCapability.TERMINAL in manifest.capabilities
            ) { "ETAP_EXECUTION_ENVIRONMENT_CAPABILITY_PAIR_INVALID" }
            require(PluginCapability.NETWORK !in manifest.capabilities ||
                PluginCapability.MCP in manifest.capabilities || PluginCapability.MODEL in manifest.capabilities ||
                    PluginCapability.AGENT_TOOLS in manifest.capabilities || PluginCapability.AGENT_WORKFLOW in manifest.capabilities ||
                    PluginCapability.IMAGE_GENERATION in manifest.capabilities ||
                    PluginCapability.MULTIMODAL_GENERATION in manifest.capabilities ||
                    PluginCapability.WEB_SEARCH in manifest.capabilities ||
                    PluginCapability.WEB_FETCH in manifest.capabilities ||
                    PluginCapability.ASR in manifest.capabilities || PluginCapability.KNOWLEDGE in manifest.capabilities || PluginCapability.MEMORY in manifest.capabilities || PluginCapability.CONNECTORS in manifest.capabilities || PluginCapability.COMPACTION in manifest.capabilities
            ) { "ETAP_NETWORK_CAPABILITY_PAIR_INVALID" }
            require(PluginCapability.MULTIMODAL_GENERATION !in manifest.capabilities ||
                PluginCapability.NETWORK in manifest.capabilities
            ) { "ETAP_MULTIMODAL_CAPABILITY_PAIR_INVALID" }
            require(PluginCapability.WEB_SEARCH !in manifest.capabilities ||
                PluginCapability.NETWORK in manifest.capabilities
            ) { "ETAP_WEB_SEARCH_CAPABILITY_PAIR_INVALID" }
            require(PluginCapability.WEB_FETCH !in manifest.capabilities ||
                PluginCapability.NETWORK in manifest.capabilities
            ) { "ETAP_WEB_FETCH_CAPABILITY_PAIR_INVALID" }
            require(PluginCapability.ASR !in manifest.capabilities ||
                PluginCapability.NETWORK in manifest.capabilities
            ) { "ETAP_ASR_CAPABILITY_PAIR_INVALID" }
            require(PluginCapability.KNOWLEDGE !in manifest.capabilities ||
                PluginCapability.NETWORK in manifest.capabilities
            ) { "ETAP_KNOWLEDGE_CAPABILITY_PAIR_INVALID" }
            require(PluginCapability.MEMORY !in manifest.capabilities ||
                PluginCapability.NETWORK in manifest.capabilities
            ) { "ETAP_MEMORY_CAPABILITY_PAIR_INVALID" }
            require(PluginCapability.CONNECTORS !in manifest.capabilities ||
                PluginCapability.NETWORK in manifest.capabilities
            ) { "ETAP_CONNECTORS_CAPABILITY_PAIR_INVALID" }
            require(!manifest.essential && manifest.entry == null) {
                "ETAP_MANIFEST_POLICY_INVALID"
            }
            val toolsJson = packageJson.optJSONArray("tools") ?: org.json.JSONArray()
            val sidecarToolsJson = packageJson.optJSONArray("sidecarTools") ?: org.json.JSONArray()
            require(!packageJson.has("sidecarTools") || packageJson.optJSONArray("sidecarTools") != null) {
                "ETAP_SIDECAR_TOOL_PAYLOAD_INVALID"
            }
            require(sidecarToolsJson.length() <= MAX_SIDECAR_TOOLS) { "ETAP_SIDECAR_TOOL_COUNT_INVALID" }
            val totalToolCount = toolsJson.length() + sidecarToolsJson.length()
            require(
                if (PluginCapability.AGENT_TOOLS in manifest.capabilities) totalToolCount in 1..MAX_TOOLS
                else totalToolCount == 0,
            ) { "ETAP_TOOL_COUNT_INVALID" }
            val usedScripts = mutableSetOf(MANIFEST_ENTRY)
            val usedEntries = mutableSetOf(MANIFEST_ENTRY)
            val toolNames = mutableSetOf<String>()
            val tools = (0 until toolsJson.length()).map { index ->
                val descriptor = toolsJson.getJSONObject(index)
                requireKeys(
                    descriptor,
                    setOf("name", "script", "browserAction", "fileOperation", "schema", "risk", "requiredCapabilities"),
                    setOf("name", "schema"),
                )
                val name = descriptor.getString("name")
                require(toolNames.add(name)) { "ETAP_TOOL_DUPLICATE" }
                require((!descriptor.has("browserAction") || descriptor.opt("browserAction") is String) &&
                    (!descriptor.has("fileOperation") || descriptor.opt("fileOperation") is String) &&
                    (!descriptor.has("script") || descriptor.opt("script") is String) &&
                    (!descriptor.has("requiredCapabilities") || descriptor.optJSONArray("requiredCapabilities") != null)
                ) { "ETAP_TOOL_EXECUTOR_INVALID" }
                val browserAction = descriptor.optString("browserAction").takeIf { it.isNotBlank() }
                val fileOperation = descriptor.optString("fileOperation").takeIf { it.isNotBlank() }
                val scriptPath = descriptor.optString("script").takeIf { it.isNotBlank() }
                require(listOf(browserAction != null, fileOperation != null, scriptPath != null).count { it } == 1) {
                    "ETAP_TOOL_EXECUTOR_INVALID"
                }
                require(fileOperation == null || fileOperation in setOf(
                    "stat_file", "read_file", "write_file", "edit_file", "list_directory", "glob_files", "grep_files",
                )) { "ETAP_FILE_OPERATION_INVALID" }
                val script = scriptPath?.let { path ->
                    require(SCRIPT_PATH.matches(path) && usedScripts.add(path) && usedEntries.add(path)) { "ETAP_SCRIPT_PATH_INVALID" }
                    val scriptEntry = entries[path] ?: error("ETAP_SCRIPT_MISSING")
                    decodeUtf8(readBounded(zip.getInputStream(scriptEntry), scriptLimit, expanded))
                        .also { require(it.isNotBlank()) { "ETAP_SCRIPT_EMPTY" } }
                }
                require(browserAction == null || browserAction in BROWSER_ACTIONS) { "ETAP_BROWSER_ACTION_INVALID" }
                val requiredCapabilitiesJson = descriptor.optJSONArray("requiredCapabilities")
                val requiredCapabilities = requiredCapabilitiesJson?.let { capabilities ->
                    (0 until capabilities.length()).map { capabilityIndex ->
                        val raw = capabilities.opt(capabilityIndex) as? String ?: error("ETAP_TOOL_CAPABILITY_INVALID")
                        PluginCapability.normalize(raw)
                    }.toSet().also { declared ->
                        require(declared.size == capabilities.length() && declared.all { it in PluginCapability.agentToolRequirements }) {
                            "ETAP_TOOL_CAPABILITY_INVALID"
                        }
                        require(manifest.capabilities.containsAll(declared)) { "ETAP_TOOL_CAPABILITY_NOT_DECLARED" }
                    }
                }.orEmpty()
                require(fileOperation == null || PluginCapability.FILES in requiredCapabilities) {
                    "ETAP_FILE_OPERATION_CAPABILITY_REQUIRED"
                }
                val risk = runCatching {
                    PluginToolRisk.valueOf(descriptor.optString("risk", PluginToolRisk.HIGH_RISK.name))
                }.getOrElse { error("ETAP_TOOL_RISK_INVALID") }
                require(browserAction == null || risk != PluginToolRisk.READ_ONLY || browserAction in BROWSER_READ_ACTIONS) {
                    "ETAP_BROWSER_ACTION_RISK_INVALID"
                }
                require(
                    fileOperation !in setOf("write_file", "edit_file") || risk != PluginToolRisk.READ_ONLY,
                ) { "ETAP_FILE_OPERATION_RISK_INVALID" }
                val schema = descriptor.getJSONObject("schema")
                val function = schema.optJSONObject("function")
                val parameters = function?.optJSONObject("parameters")
                require(schema.optString("type") == "function" && function?.optString("name") == name &&
                    parameters?.optString("type") == "object"
                ) { "ETAP_TOOL_SCHEMA_INVALID" }
                runCatching {
                    AgentToolContribution(
                        name,
                        schema,
                        risk,
                        requiredCapabilities,
                        isolatedScript = script,
                        browserAction = browserAction,
                        fileOperation = fileOperation,
                    )
                }.getOrElse { error("ETAP_TOOL_SCHEMA_INVALID") }
                EtapToolDefinition(name, schema, script, risk, browserAction, requiredCapabilities, fileOperation)
            }
            val toolCapabilities = tools.flatMap { it.requiredCapabilities }.toSet()
            val backendDeclarations = packageJson.optJSONArray("executionBackends")
            val backendFileCapability = backendDeclarations?.let { declarations ->
                (0 until declarations.length()).any { index ->
                    declarations.optJSONObject(index)?.optJSONArray("fileOperations")?.length()?.let { it > 0 } == true
                }
            } == true
            val backendCommandCapability = backendDeclarations?.let { declarations ->
                (0 until declarations.length()).any { index ->
                    declarations.optJSONObject(index)?.optBoolean("command", false) == true
                }
            } == true
            require(
                (PluginCapability.TERMINAL !in manifest.capabilities ||
                    PluginCapability.EXECUTION_ENVIRONMENT in manifest.capabilities ||
                    PluginCapability.TERMINAL in toolCapabilities ||
                    backendCommandCapability) &&
                    (PluginCapability.FILES in manifest.capabilities) ==
                    (PluginCapability.FILES in toolCapabilities || backendFileCapability) &&
                    (PluginCapability.DEVICE in manifest.capabilities) == (PluginCapability.DEVICE in toolCapabilities) &&
                    (PluginCapability.UI_AUTOMATION in manifest.capabilities) ==
                    (PluginCapability.UI_AUTOMATION in toolCapabilities)
            ) { "ETAP_TOOL_CAPABILITY_PAYLOAD_MISMATCH" }
            val hooksJson = packageJson.optJSONArray("hooks") ?: org.json.JSONArray()
            require(!packageJson.has("hooks") || packageJson.optJSONArray("hooks") != null) { "ETAP_HOOKS_PAYLOAD_INVALID" }
            require(hooksJson.length() <= MAX_HOOKS &&
                (PluginCapability.AGENT_HOOKS in manifest.capabilities || hooksJson.length() == 0)
            ) {
                "ETAP_HOOK_COUNT_INVALID"
            }
            val hookIds = mutableSetOf<String>()
            val hooks = (0 until hooksJson.length()).map { index ->
                val item = hooksJson.getJSONObject(index)
                requireKeys(item, setOf("id", "event", "script"), setOf("id", "event", "script"))
                val id = item.getString("id")
                require(PAYLOAD_ID.matches(id) && hookIds.add(id)) { "ETAP_HOOK_ID_INVALID" }
                val event = when (item.getString("event")) {
                    "agent.run.started" -> AgentLifecycleEventType.RUN_STARTED
                    "agent.run.finished" -> AgentLifecycleEventType.RUN_FINISHED
                    "agent.run.failed" -> AgentLifecycleEventType.RUN_FAILED
                    "agent.round.started" -> AgentLifecycleEventType.ROUND_STARTED
                    "agent.request.started" -> AgentLifecycleEventType.MODEL_REQUEST_STARTED
                    "agent.request.finished" -> AgentLifecycleEventType.MODEL_RESPONSE_STARTED
                    "agent.assistant.received" -> AgentLifecycleEventType.ASSISTANT_RECEIVED
                    "agent.tool.started" -> AgentLifecycleEventType.TOOL_STARTED
                    "agent.tool.finished" -> AgentLifecycleEventType.TOOL_FINISHED
                    "agent.compaction.started" -> AgentLifecycleEventType.COMPACTION_STARTED
                    "agent.compaction.finished" -> AgentLifecycleEventType.COMPACTION_FINISHED
                    else -> error("ETAP_HOOK_EVENT_INVALID")
                }
                val scriptPath = item.getString("script")
                require(SCRIPT_PATH.matches(scriptPath) && usedScripts.add(scriptPath) && usedEntries.add(scriptPath)) { "ETAP_HOOK_SCRIPT_INVALID" }
                val scriptEntry = entries[scriptPath] ?: error("ETAP_HOOK_SCRIPT_MISSING")
                val script = decodeUtf8(readBounded(zip.getInputStream(scriptEntry), scriptLimit, expanded))
                    .also { require(it.isNotBlank()) { "ETAP_HOOK_SCRIPT_EMPTY" } }
                EtapHookDefinition(id, event, script)
            }
            val middlewareJson = packageJson.optJSONArray("middleware") ?: org.json.JSONArray()
            require(!packageJson.has("middleware") || packageJson.optJSONArray("middleware") != null) {
                "ETAP_MIDDLEWARE_PAYLOAD_INVALID"
            }
            require(middlewareJson.length() <= MAX_HOOKS &&
                (PluginCapability.AGENT_HOOKS in manifest.capabilities || middlewareJson.length() == 0)
            ) { "ETAP_MIDDLEWARE_COUNT_INVALID" }
            val middlewareIds = mutableSetOf<String>()
            val middleware = (0 until middlewareJson.length()).map { index ->
                val item = middlewareJson.getJSONObject(index)
                requireKeys(item, setOf("id", "stage", "priority", "script"), setOf("id", "stage", "script"))
                val id = item.getString("id")
                require(PAYLOAD_ID.matches(id) && middlewareIds.add(id)) { "ETAP_MIDDLEWARE_ID_INVALID" }
                val stage = when (item.getString("stage").trim().lowercase().replace('-', '_')) {
                    "before_run" -> EtaMiddlewareStage.BEFORE_RUN
                    "before_model" -> EtaMiddlewareStage.BEFORE_MODEL
                    "after_model" -> EtaMiddlewareStage.AFTER_MODEL
                    "before_tool" -> EtaMiddlewareStage.BEFORE_TOOL
                    "after_tool" -> EtaMiddlewareStage.AFTER_TOOL
                    "after_run" -> EtaMiddlewareStage.AFTER_RUN
                    else -> error("ETAP_MIDDLEWARE_STAGE_INVALID")
                }
                val priority = if (item.has("priority")) {
                    require(item.opt("priority") is Number) { "ETAP_MIDDLEWARE_PRIORITY_INVALID" }
                    item.getInt("priority")
                } else 0
                require(priority in -1000..1000) { "ETAP_MIDDLEWARE_PRIORITY_INVALID" }
                val scriptPath = item.getString("script")
                require(SCRIPT_PATH.matches(scriptPath) && usedScripts.add(scriptPath) && usedEntries.add(scriptPath)) {
                    "ETAP_MIDDLEWARE_SCRIPT_INVALID"
                }
                val scriptEntry = entries[scriptPath] ?: error("ETAP_MIDDLEWARE_SCRIPT_MISSING")
                val script = decodeUtf8(readBounded(zip.getInputStream(scriptEntry), scriptLimit, expanded))
                    .also { require(it.isNotBlank()) { "ETAP_MIDDLEWARE_SCRIPT_EMPTY" } }
                EtapMiddlewareDefinition(id, stage, priority, script)
            }
            val observersJson = packageJson.optJSONArray("observers") ?: org.json.JSONArray()
            require(!packageJson.has("observers") || packageJson.optJSONArray("observers") != null) {
                "ETAP_OBSERVERS_PAYLOAD_INVALID"
            }
            require(observersJson.length() <= MAX_HOOKS &&
                (PluginCapability.AGENT_OBSERVER in manifest.capabilities || observersJson.length() == 0)
            ) { "ETAP_OBSERVER_COUNT_INVALID" }
            val observerIds = mutableSetOf<String>()
            val observers = (0 until observersJson.length()).map { index ->
                val item = observersJson.getJSONObject(index)
                requireKeys(item, setOf("id", "events", "script"), setOf("id", "events", "script"))
                val id = item.getString("id")
                require(PAYLOAD_ID.matches(id) && observerIds.add(id)) { "ETAP_OBSERVER_ID_INVALID" }
                val eventsJson = item.getJSONArray("events")
                require(eventsJson.length() in 1..AgentLifecycleEventType.values().size) {
                    "ETAP_OBSERVER_EVENTS_INVALID"
                }
                val events = (0 until eventsJson.length()).map { eventIndex ->
                    when (eventsJson.getString(eventIndex)) {
                        "agent.run.started" -> AgentLifecycleEventType.RUN_STARTED
                        "agent.run.finished" -> AgentLifecycleEventType.RUN_FINISHED
                        "agent.run.failed" -> AgentLifecycleEventType.RUN_FAILED
                        "agent.round.started" -> AgentLifecycleEventType.ROUND_STARTED
                        "agent.request.started" -> AgentLifecycleEventType.MODEL_REQUEST_STARTED
                        "agent.request.finished" -> AgentLifecycleEventType.MODEL_RESPONSE_STARTED
                        "agent.assistant.received" -> AgentLifecycleEventType.ASSISTANT_RECEIVED
                        "agent.tool.started" -> AgentLifecycleEventType.TOOL_STARTED
                        "agent.tool.finished" -> AgentLifecycleEventType.TOOL_FINISHED
                        "agent.compaction.started" -> AgentLifecycleEventType.COMPACTION_STARTED
                        "agent.compaction.finished" -> AgentLifecycleEventType.COMPACTION_FINISHED
                        else -> error("ETAP_OBSERVER_EVENT_INVALID")
                    }
                }.toSet()
                require(events.size == eventsJson.length()) { "ETAP_OBSERVER_EVENT_DUPLICATE" }
                val scriptPath = item.getString("script")
                require(SCRIPT_PATH.matches(scriptPath) && usedScripts.add(scriptPath) && usedEntries.add(scriptPath)) {
                    "ETAP_OBSERVER_SCRIPT_INVALID"
                }
                val scriptEntry = entries[scriptPath] ?: error("ETAP_OBSERVER_SCRIPT_MISSING")
                val script = decodeUtf8(readBounded(zip.getInputStream(scriptEntry), scriptLimit, expanded))
                    .also { require(it.isNotBlank()) { "ETAP_OBSERVER_SCRIPT_EMPTY" } }
                EtapObserverDefinition(id, events, script)
            }
            require((PluginCapability.AGENT_OBSERVER in manifest.capabilities) == observers.isNotEmpty()) {
                "ETAP_CAPABILITY_PAYLOAD_MISMATCH"
            }
            val ttsJson = packageJson.optJSONObject("tts")
            require(!packageJson.has("tts") || ttsJson != null) { "ETAP_TTS_PAYLOAD_INVALID" }
            val ttsProviders = if (ttsJson == null) {
                emptyList()
            } else {
                requireKeys(ttsJson, setOf("version", "providers"), setOf("version", "providers"))
                require(ttsJson.opt("version") is Number && ttsJson.getInt("version") == 1) {
                    "ETAP_TTS_SCHEMA_VERSION_INVALID"
                }
                require(ttsJson.opt("providers") is org.json.JSONArray) { "ETAP_TTS_PROVIDERS_INVALID" }
                val providers = ttsJson.getJSONArray("providers")
                require(providers.length() <= 1) { "ETAP_TTS_PROVIDER_COUNT_INVALID" }
                (0 until providers.length()).map { providerIndex ->
                    val provider = providers.opt(providerIndex) as? JSONObject ?: error("ETAP_TTS_PROVIDER_INVALID")
                    requireKeys(provider, setOf("providerId", "script"), setOf("providerId", "script"))
                    require(provider.opt("providerId") is String && provider.opt("script") is String) {
                        "ETAP_TTS_PROVIDER_INVALID"
                    }
                    val id = provider.getString("providerId")
                    val scriptPath = provider.getString("script")
                    require(Regex("^[a-z][a-z0-9._-]{1,63}$").matches(id)) { "ETAP_TTS_PROVIDER_ID_INVALID" }
                    require(SCRIPT_PATH.matches(scriptPath) && usedScripts.add(scriptPath) && usedEntries.add(scriptPath)) { "ETAP_TTS_SCRIPT_INVALID" }
                    val scriptEntry = entries[scriptPath] ?: error("ETAP_TTS_SCRIPT_MISSING")
                    val script = decodeUtf8(readBounded(zip.getInputStream(scriptEntry), scriptLimit, expanded))
                    require(script.isNotBlank() && script.length <= scriptLimit) { "ETAP_TTS_SCRIPT_INVALID" }
                    EtapTtsProviderDefinition(id, script)
                }
            }
            require((PluginCapability.TTS in manifest.capabilities) == ttsProviders.isNotEmpty()) {
                "ETAP_CAPABILITY_PAYLOAD_MISMATCH"
            }
            val webSearchProvidersJson = packageJson.optJSONArray("webSearchProviders")
            require(!packageJson.has("webSearchProviders") || webSearchProvidersJson != null) {
                "ETAP_WEB_SEARCH_PROVIDERS_INVALID"
            }
            require((webSearchProvidersJson?.length() ?: 0) <= MAX_WEB_SEARCH_PROVIDERS) {
                "ETAP_WEB_SEARCH_PROVIDER_COUNT_INVALID"
            }
            val webSearchProviderIds = mutableSetOf<String>()
            val webSearchProviders = (0 until (webSearchProvidersJson?.length() ?: 0)).map { providerIndex ->
                val provider = webSearchProvidersJson!!.opt(providerIndex) as? JSONObject
                    ?: error("ETAP_WEB_SEARCH_PROVIDER_INVALID")
                requireKeys(provider, setOf("id", "name", "script"), setOf("id", "name", "script"))
                require(provider.opt("id") is String && provider.opt("name") is String && provider.opt("script") is String) {
                    "ETAP_WEB_SEARCH_PROVIDER_INVALID"
                }
                val id = provider.getString("id")
                val name = provider.getString("name")
                val scriptPath = provider.getString("script")
                require(Regex("^[a-z][a-z0-9._-]{1,63}$").matches(id) && webSearchProviderIds.add(id)) {
                    "ETAP_WEB_SEARCH_PROVIDER_ID_INVALID"
                }
                require(name.isNotBlank() && name.length <= 48 &&
                    name.none { it.isISOControl() || it == '\u2028' || it == '\u2029' }
                ) { "ETAP_WEB_SEARCH_PROVIDER_NAME_INVALID" }
                require(PROVIDER_SCRIPT_PATH.matches(scriptPath) && usedScripts.add(scriptPath) && usedEntries.add(scriptPath)) {
                    "ETAP_WEB_SEARCH_SCRIPT_INVALID"
                }
                val scriptEntry = entries[scriptPath] ?: error("ETAP_WEB_SEARCH_SCRIPT_MISSING")
                val script = decodeUtf8(readBounded(zip.getInputStream(scriptEntry), scriptLimit, expanded))
                require(script.isNotBlank() && script.length <= scriptLimit) { "ETAP_WEB_SEARCH_SCRIPT_INVALID" }
                EtapWebSearchProviderDefinition(id, name, script)
            }
            require((PluginCapability.WEB_SEARCH in manifest.capabilities) == webSearchProviders.isNotEmpty()) {
                "ETAP_CAPABILITY_PAYLOAD_MISMATCH"
            }
            val webFetchProvidersJson = packageJson.optJSONArray("webFetchProviders")
            require(!packageJson.has("webFetchProviders") || webFetchProvidersJson != null) {
                "ETAP_WEB_FETCH_PROVIDERS_INVALID"
            }
            require((webFetchProvidersJson?.length() ?: 0) <= MAX_WEB_FETCH_PROVIDERS) {
                "ETAP_WEB_FETCH_PROVIDER_COUNT_INVALID"
            }
            val webFetchProviderIds = mutableSetOf<String>()
            val webFetchProviders = (0 until (webFetchProvidersJson?.length() ?: 0)).map { providerIndex ->
                val provider = webFetchProvidersJson!!.opt(providerIndex) as? JSONObject
                    ?: error("ETAP_WEB_FETCH_PROVIDER_INVALID")
                requireKeys(provider, setOf("id", "name", "script"), setOf("id", "name", "script"))
                require(provider.opt("id") is String && provider.opt("name") is String && provider.opt("script") is String) {
                    "ETAP_WEB_FETCH_PROVIDER_INVALID"
                }
                val id = provider.getString("id")
                val name = provider.getString("name")
                val scriptPath = provider.getString("script")
                require(Regex("^[a-z][a-z0-9._-]{1,63}$").matches(id) && webFetchProviderIds.add(id)) {
                    "ETAP_WEB_FETCH_PROVIDER_ID_INVALID"
                }
                require(name.isNotBlank() && name.length <= 48 &&
                    name.none { it.isISOControl() || it == '\u2028' || it == '\u2029' }
                ) { "ETAP_WEB_FETCH_PROVIDER_NAME_INVALID" }
                require(PROVIDER_SCRIPT_PATH.matches(scriptPath) && usedScripts.add(scriptPath) && usedEntries.add(scriptPath)) {
                    "ETAP_WEB_FETCH_SCRIPT_INVALID"
                }
                val scriptEntry = entries[scriptPath] ?: error("ETAP_WEB_FETCH_SCRIPT_MISSING")
                val script = decodeUtf8(readBounded(zip.getInputStream(scriptEntry), scriptLimit, expanded))
                require(script.isNotBlank() && script.length <= scriptLimit) { "ETAP_WEB_FETCH_SCRIPT_INVALID" }
                EtapWebFetchProviderDefinition(id, name, script)
            }
            require((PluginCapability.WEB_FETCH in manifest.capabilities) == webFetchProviders.isNotEmpty()) {
                "ETAP_CAPABILITY_PAYLOAD_MISMATCH"
            }
            val asrProvidersJson = packageJson.optJSONArray("asrProviders")
            require(!packageJson.has("asrProviders") || asrProvidersJson != null) {
                "ETAP_ASR_PROVIDERS_INVALID"
            }
            require((asrProvidersJson?.length() ?: 0) <= MAX_ASR_PROVIDERS) {
                "ETAP_ASR_PROVIDER_COUNT_INVALID"
            }
            val asrProviderIds = mutableSetOf<String>()
            val asrProviders = (0 until (asrProvidersJson?.length() ?: 0)).map { providerIndex ->
                val provider = asrProvidersJson!!.opt(providerIndex) as? JSONObject
                    ?: error("ETAP_ASR_PROVIDER_INVALID")
                requireKeys(provider, setOf("id", "name", "script"), setOf("id", "name", "script"))
                require(provider.opt("id") is String && provider.opt("name") is String && provider.opt("script") is String) {
                    "ETAP_ASR_PROVIDER_INVALID"
                }
                val id = provider.getString("id")
                val name = provider.getString("name")
                val scriptPath = provider.getString("script")
                require(Regex("^[a-z][a-z0-9._-]{1,63}$").matches(id) && asrProviderIds.add(id)) {
                    "ETAP_ASR_PROVIDER_ID_INVALID"
                }
                require(name.isNotBlank() && name.length <= 48 &&
                    name.none { it.isISOControl() || it == '\u2028' || it == '\u2029' }
                ) { "ETAP_ASR_PROVIDER_NAME_INVALID" }
                require(PROVIDER_SCRIPT_PATH.matches(scriptPath) && usedScripts.add(scriptPath) && usedEntries.add(scriptPath)) {
                    "ETAP_ASR_SCRIPT_INVALID"
                }
                val scriptEntry = entries[scriptPath] ?: error("ETAP_ASR_SCRIPT_MISSING")
                val script = decodeUtf8(readBounded(zip.getInputStream(scriptEntry), scriptLimit, expanded))
                require(script.isNotBlank() && script.length <= scriptLimit) { "ETAP_ASR_SCRIPT_INVALID" }
                EtapAsrProviderDefinition(id, name, script)
            }
            require((PluginCapability.ASR in manifest.capabilities) == asrProviders.isNotEmpty()) {
                "ETAP_CAPABILITY_PAYLOAD_MISMATCH"
            }
            val knowledgeParsersJson = packageJson.optJSONArray("knowledgeParsers")
            require(!packageJson.has("knowledgeParsers") || knowledgeParsersJson != null) {
                "ETAP_KNOWLEDGE_PARSERS_INVALID"
            }
            require((knowledgeParsersJson?.length() ?: 0) <= MAX_KNOWLEDGE_PARSERS) {
                "ETAP_KNOWLEDGE_PARSER_COUNT_INVALID"
            }
            val knowledgeParserIds = mutableSetOf<String>()
            val knowledgeParsers = (0 until (knowledgeParsersJson?.length() ?: 0)).map { providerIndex ->
                val provider = knowledgeParsersJson!!.opt(providerIndex) as? JSONObject
                    ?: error("ETAP_KNOWLEDGE_PARSER_INVALID")
                requireKeys(provider, setOf("id", "name", "script"), setOf("id", "name", "script"))
                require(provider.opt("id") is String && provider.opt("name") is String && provider.opt("script") is String) {
                    "ETAP_KNOWLEDGE_PARSER_INVALID"
                }
                val id = provider.getString("id")
                val name = provider.getString("name")
                val scriptPath = provider.getString("script")
                require(Regex("^[a-z][a-z0-9._-]{1,63}$").matches(id) && knowledgeParserIds.add(id)) {
                    "ETAP_KNOWLEDGE_PARSER_ID_INVALID"
                }
                require(name.isNotBlank() && name.length <= 48 &&
                    name.none { it.isISOControl() || it == '\u2028' || it == '\u2029' }
                ) { "ETAP_KNOWLEDGE_PARSER_NAME_INVALID" }
                require(PROVIDER_SCRIPT_PATH.matches(scriptPath) && usedScripts.add(scriptPath) && usedEntries.add(scriptPath)) {
                    "ETAP_KNOWLEDGE_SCRIPT_INVALID"
                }
                val scriptEntry = entries[scriptPath] ?: error("ETAP_KNOWLEDGE_SCRIPT_MISSING")
                val script = decodeUtf8(readBounded(zip.getInputStream(scriptEntry), scriptLimit, expanded))
                require(script.isNotBlank() && script.length <= scriptLimit) { "ETAP_KNOWLEDGE_SCRIPT_INVALID" }
                EtapKnowledgeParserDefinition(id, name, script)
            }
            require((PluginCapability.KNOWLEDGE in manifest.capabilities) == knowledgeParsers.isNotEmpty()) {
                "ETAP_CAPABILITY_PAYLOAD_MISMATCH"
            }
            val memoryProvidersJson = packageJson.optJSONArray("memoryProviders")
            require(!packageJson.has("memoryProviders") || memoryProvidersJson != null) {
                "ETAP_MEMORY_PROVIDERS_INVALID"
            }
            require((memoryProvidersJson?.length() ?: 0) <= MAX_MEMORY_PROVIDERS) {
                "ETAP_MEMORY_PROVIDER_COUNT_INVALID"
            }
            val memoryProviderIds = mutableSetOf<String>()
            val memoryProviders = (0 until (memoryProvidersJson?.length() ?: 0)).map { providerIndex ->
                val provider = memoryProvidersJson!!.opt(providerIndex) as? JSONObject
                    ?: error("ETAP_MEMORY_PROVIDER_INVALID")
                requireKeys(provider, setOf("id", "name", "script"), setOf("id", "name", "script"))
                require(provider.opt("id") is String && provider.opt("name") is String && provider.opt("script") is String) {
                    "ETAP_MEMORY_PROVIDER_INVALID"
                }
                val id = provider.getString("id")
                val name = provider.getString("name")
                val scriptPath = provider.getString("script")
                require(Regex("^[a-z][a-z0-9._-]{1,63}$").matches(id) && memoryProviderIds.add(id)) {
                    "ETAP_MEMORY_PROVIDER_ID_INVALID"
                }
                require(name.isNotBlank() && name.length <= 48 &&
                    name.none { it.isISOControl() || it == '\u2028' || it == '\u2029' }
                ) { "ETAP_MEMORY_PROVIDER_NAME_INVALID" }
                require(PROVIDER_SCRIPT_PATH.matches(scriptPath) && usedScripts.add(scriptPath) && usedEntries.add(scriptPath)) {
                    "ETAP_MEMORY_SCRIPT_INVALID"
                }
                val scriptEntry = entries[scriptPath] ?: error("ETAP_MEMORY_SCRIPT_MISSING")
                val script = decodeUtf8(readBounded(zip.getInputStream(scriptEntry), scriptLimit, expanded))
                require(script.isNotBlank() && script.length <= scriptLimit) { "ETAP_MEMORY_SCRIPT_INVALID" }
                EtapMemoryProviderDefinition(id, name, script)
            }
            require((PluginCapability.MEMORY in manifest.capabilities) == memoryProviders.isNotEmpty()) {
                "ETAP_CAPABILITY_PAYLOAD_MISMATCH"
            }
            val connectorCatalogProvidersJson = packageJson.optJSONArray("connectorCatalogProviders")
            require(!packageJson.has("connectorCatalogProviders") || connectorCatalogProvidersJson != null) {
                "ETAP_CONNECTOR_CATALOG_PROVIDERS_INVALID"
            }
            require((connectorCatalogProvidersJson?.length() ?: 0) <= MAX_CONNECTOR_CATALOG_PROVIDERS) {
                "ETAP_CONNECTOR_CATALOG_PROVIDER_COUNT_INVALID"
            }
            val connectorCatalogProviderIds = mutableSetOf<String>()
            val connectorCatalogProviders = (0 until (connectorCatalogProvidersJson?.length() ?: 0)).map { providerIndex ->
                val provider = connectorCatalogProvidersJson!!.opt(providerIndex) as? JSONObject
                    ?: error("ETAP_CONNECTOR_CATALOG_PROVIDER_INVALID")
                requireKeys(provider, setOf("id", "name", "script"), setOf("id", "name", "script"))
                require(provider.opt("id") is String && provider.opt("name") is String && provider.opt("script") is String) {
                    "ETAP_CONNECTOR_CATALOG_PROVIDER_INVALID"
                }
                val id = provider.getString("id")
                val name = provider.getString("name")
                val scriptPath = provider.getString("script")
                require(Regex("^[a-z][a-z0-9._-]{1,63}$").matches(id) && connectorCatalogProviderIds.add(id)) {
                    "ETAP_CONNECTOR_CATALOG_PROVIDER_ID_INVALID"
                }
                require(name.isNotBlank() && name.length <= 48 &&
                    name.none { it.isISOControl() || it == '\u2028' || it == '\u2029' }
                ) { "ETAP_CONNECTOR_CATALOG_PROVIDER_NAME_INVALID" }
                require(PROVIDER_SCRIPT_PATH.matches(scriptPath) && usedScripts.add(scriptPath) && usedEntries.add(scriptPath)) {
                    "ETAP_CONNECTOR_CATALOG_SCRIPT_INVALID"
                }
                val scriptEntry = entries[scriptPath] ?: error("ETAP_CONNECTOR_CATALOG_SCRIPT_MISSING")
                val script = decodeUtf8(readBounded(zip.getInputStream(scriptEntry), scriptLimit, expanded))
                require(script.isNotBlank() && script.length <= scriptLimit) { "ETAP_CONNECTOR_CATALOG_SCRIPT_INVALID" }
                EtapConnectorCatalogProviderDefinition(id, name, script)
            }
            require((PluginCapability.CONNECTORS in manifest.capabilities) == connectorCatalogProviders.isNotEmpty()) {
                "ETAP_CAPABILITY_PAYLOAD_MISMATCH"
            }
            val compactionProvidersJson = packageJson.optJSONArray("compactionProviders")
            require(!packageJson.has("compactionProviders") || compactionProvidersJson != null) {
                "ETAP_COMPACTION_PROVIDERS_INVALID"
            }
            require((compactionProvidersJson?.length() ?: 0) <= MAX_COMPACTION_PROVIDERS) {
                "ETAP_COMPACTION_PROVIDER_COUNT_INVALID"
            }
            val compactionProviderIds = mutableSetOf<String>()
            val compactionProviders = (0 until (compactionProvidersJson?.length() ?: 0)).map { providerIndex ->
                val provider = compactionProvidersJson!!.opt(providerIndex) as? JSONObject
                    ?: error("ETAP_COMPACTION_PROVIDER_INVALID")
                requireKeys(provider, setOf("id", "name", "script"), setOf("id", "name", "script"))
                require(provider.opt("id") is String && provider.opt("name") is String && provider.opt("script") is String) {
                    "ETAP_COMPACTION_PROVIDER_INVALID"
                }
                val id = provider.getString("id")
                val name = provider.getString("name")
                val scriptPath = provider.getString("script")
                require(Regex("^[a-z][a-z0-9._-]{1,63}$").matches(id) && compactionProviderIds.add(id)) {
                    "ETAP_COMPACTION_PROVIDER_ID_INVALID"
                }
                require(name.isNotBlank() && name.length <= 48 &&
                    name.none { it.isISOControl() || it == '\u2028' || it == '\u2029' }
                ) { "ETAP_COMPACTION_PROVIDER_NAME_INVALID" }
                require(PROVIDER_SCRIPT_PATH.matches(scriptPath) && usedScripts.add(scriptPath) && usedEntries.add(scriptPath)) {
                    "ETAP_COMPACTION_SCRIPT_INVALID"
                }
                val scriptEntry = entries[scriptPath] ?: error("ETAP_COMPACTION_SCRIPT_MISSING")
                val script = decodeUtf8(readBounded(zip.getInputStream(scriptEntry), scriptLimit, expanded))
                require(script.isNotBlank() && script.length <= scriptLimit) { "ETAP_COMPACTION_SCRIPT_INVALID" }
                EtapCompactionProviderDefinition(id, name, script)
            }
            require((PluginCapability.COMPACTION in manifest.capabilities) == compactionProviders.isNotEmpty()) {
                "ETAP_CAPABILITY_PAYLOAD_MISMATCH"
            }
            val multimodalProvidersJson = packageJson.optJSONArray("multimodalProviders")
            require(!packageJson.has("multimodalProviders") || multimodalProvidersJson != null) {
                "ETAP_MULTIMODAL_PROVIDERS_INVALID"
            }
            require((multimodalProvidersJson?.length() ?: 0) <= MAX_MULTIMODAL_PROVIDERS) {
                "ETAP_MULTIMODAL_PROVIDER_COUNT_INVALID"
            }
            val multimodalProviderIds = mutableSetOf<String>()
            val multimodalProviders = (0 until (multimodalProvidersJson?.length() ?: 0)).map { providerIndex ->
                val provider = multimodalProvidersJson!!.opt(providerIndex) as? JSONObject
                    ?: error("ETAP_MULTIMODAL_PROVIDER_INVALID")
                requireKeys(provider, setOf("providerId", "kinds", "label", "summary", "script"), setOf("providerId", "kinds", "label", "script"))
                require(provider.opt("providerId") is String && provider.opt("kinds") is org.json.JSONArray &&
                    provider.opt("label") is String && provider.opt("script") is String &&
                    (!provider.has("summary") || provider.opt("summary") is String)
                ) { "ETAP_MULTIMODAL_PROVIDER_INVALID" }
                val id = provider.getString("providerId")
                require(Regex("^[a-z][a-z0-9._-]{1,63}$").matches(id) && multimodalProviderIds.add(id)) {
                    "ETAP_MULTIMODAL_PROVIDER_ID_INVALID"
                }
                val kindsJson = provider.getJSONArray("kinds")
                require(kindsJson.length() in 1..3) { "ETAP_MULTIMODAL_PROVIDER_KINDS_INVALID" }
                val kinds = (0 until kindsJson.length()).map { kindIndex ->
                    val wire = (kindsJson.opt(kindIndex) as? String) ?: error("ETAP_MULTIMODAL_PROVIDER_KINDS_INVALID")
                    MultimodalProviderKind.fromWire(wire) ?: error("ETAP_MULTIMODAL_PROVIDER_KINDS_INVALID")
                }
                require(kinds.distinct().size == kinds.size) { "ETAP_MULTIMODAL_PROVIDER_KINDS_INVALID" }
                val label = provider.getString("label")
                val summary = provider.optString("summary")
                require(label.isNotBlank() && label.length <= 64 && label.none(Char::isISOControl)) {
                    "ETAP_MULTIMODAL_PROVIDER_INVALID"
                }
                require(summary.length <= 240 && summary.none(Char::isISOControl)) {
                    "ETAP_MULTIMODAL_PROVIDER_INVALID"
                }
                val scriptPath = provider.getString("script")
                require(MULTIMODAL_PROVIDER_SCRIPT_PATH.matches(scriptPath) &&
                    usedScripts.add(scriptPath) && usedEntries.add(scriptPath)
                ) { "ETAP_MULTIMODAL_PROVIDER_SCRIPT_INVALID" }
                val scriptEntry = entries[scriptPath] ?: error("ETAP_MULTIMODAL_PROVIDER_SCRIPT_MISSING")
                val script = decodeUtf8(readBounded(zip.getInputStream(scriptEntry), scriptLimit, expanded))
                    .also { require(it.isNotBlank() && it.length <= scriptLimit) { "ETAP_MULTIMODAL_PROVIDER_SCRIPT_INVALID" } }
                EtapMultimodalProviderDefinition(id, kinds.toSet(), label, summary, script)
            }
            require(multimodalProviders.isEmpty() || PluginCapability.MULTIMODAL_GENERATION in manifest.capabilities) {
                "ETAP_CAPABILITY_PAYLOAD_MISMATCH"
            }
            require(!packageJson.has("executionBackends") || packageJson.opt("executionBackends") is org.json.JSONArray) {
                "ETAP_EXECUTION_BACKENDS_INVALID"
            }
            val executionBackendsJson = packageJson.optJSONArray("executionBackends") ?: org.json.JSONArray()
            require(executionBackendsJson.length() <= MAX_EXECUTION_BACKENDS) {
                "ETAP_EXECUTION_BACKEND_COUNT_INVALID"
            }
            val backendIds = mutableSetOf<String>()
            val executionBackends = (0 until executionBackendsJson.length()).map { index ->
                val item = executionBackendsJson.opt(index) as? JSONObject
                    ?: error("ETAP_EXECUTION_BACKEND_INVALID")
                requireKeys(
                    item,
                    setOf("backendId", "label", "aliases", "workspace", "fileOperations", "command"),
                    setOf("backendId", "label", "aliases", "workspace", "fileOperations", "command"),
                )
                require(item.opt("backendId") is String && item.opt("label") is String &&
                    item.opt("aliases") is org.json.JSONArray && item.opt("workspace") is Boolean &&
                    item.opt("fileOperations") is org.json.JSONArray && item.opt("command") is Boolean
                ) { "ETAP_EXECUTION_BACKEND_INVALID" }
                val backendId = item.getString("backendId")
                val label = item.getString("label")
                val aliasesJson = item.getJSONArray("aliases")
                val operationsJson = item.getJSONArray("fileOperations")
                require(aliasesJson.length() <= MAX_EXECUTION_BACKEND_ALIASES &&
                    operationsJson.length() <= EtapExecutionBackendDeclaration.FILE_OPERATIONS.size
                ) { "ETAP_EXECUTION_BACKEND_COUNT_INVALID" }
                val aliases = (0 until aliasesJson.length()).map { aliasIndex ->
                    aliasesJson.opt(aliasIndex) as? String ?: error("ETAP_EXECUTION_BACKEND_ALIAS_INVALID")
                }.toSet()
                val operations = (0 until operationsJson.length()).map { operationIndex ->
                    operationsJson.opt(operationIndex) as? String ?: error("ETAP_EXECUTION_BACKEND_OPERATION_INVALID")
                }.toSet()
                require(aliases.size == aliasesJson.length() && operations.size == operationsJson.length()) {
                    "ETAP_EXECUTION_BACKEND_DUPLICATE_INVALID"
                }
                val allIds = setOf(backendId) + aliases
                require(allIds.size == aliases.size + 1 && allIds.all { EXECUTION_BACKEND_ID.matches(it) } &&
                    allIds.none { it in backendIds }
                ) { "ETAP_EXECUTION_BACKEND_ID_INVALID" }
                backendIds += allIds
                require(label.isNotBlank() && label.length <= MAX_EXECUTION_BACKEND_LABEL_CHARS &&
                    label.none { it.isISOControl() || it == '\u2028' || it == '\u2029' }
                ) { "ETAP_EXECUTION_BACKEND_LABEL_INVALID" }
                require(operations.all { it in EtapExecutionBackendDeclaration.FILE_OPERATIONS }) {
                    "ETAP_EXECUTION_BACKEND_OPERATION_INVALID"
                }
                val workspace = item.getBoolean("workspace")
                val command = item.getBoolean("command")
                require(!command) { "ETAP_EXECUTION_BACKEND_COMMAND_UNSUPPORTED" }
                require(workspace || operations.isEmpty()) {
                    "ETAP_EXECUTION_BACKEND_WORKSPACE_INVALID"
                }
                EtapExecutionBackendDefinition(backendId, label, aliases, workspace, operations, command)
            }
            require((PluginCapability.EXECUTION_BACKEND in manifest.capabilities) == executionBackends.isNotEmpty()) {
                "ETAP_CAPABILITY_PAYLOAD_MISMATCH"
            }
            require(executionBackends.all { backend ->
                (backend.fileOperations.isEmpty() || PluginCapability.FILES in manifest.capabilities) &&
                    (!backend.command || PluginCapability.TERMINAL in manifest.capabilities)
            }) { "ETAP_EXECUTION_BACKEND_CAPABILITY_MISMATCH" }
            val browserProvidersJson = packageJson.optJSONArray("browserSessionProviders") ?: org.json.JSONArray()
            require(!packageJson.has("browserSessionProviders") || packageJson.optJSONArray("browserSessionProviders") != null) {
                "ETAP_BROWSER_SESSION_PROVIDERS_INVALID"
            }
            require(browserProvidersJson.length() <= 1 &&
                (PluginCapability.AGENT_TOOLS in manifest.capabilities || browserProvidersJson.length() == 0)
            ) { "ETAP_BROWSER_SESSION_PROVIDER_COUNT_INVALID" }
            val browserProviderIds = mutableSetOf<String>()
            val browserSessionProviders = (0 until browserProvidersJson.length()).map { index ->
                val item = browserProvidersJson.getJSONObject(index)
                requireKeys(item, setOf("id", "script"), setOf("id", "script"))
                val id = item.getString("id")
                require(BROWSER_PROVIDER_ID.matches(id) && browserProviderIds.add(id)) { "ETAP_BROWSER_SESSION_PROVIDER_ID_INVALID" }
                val scriptPath = item.getString("script")
                require(SCRIPT_PATH.matches(scriptPath) && usedScripts.add(scriptPath) && usedEntries.add(scriptPath)) {
                    "ETAP_BROWSER_SESSION_PROVIDER_SCRIPT_INVALID"
                }
                val scriptEntry = entries[scriptPath] ?: error("ETAP_BROWSER_SESSION_PROVIDER_SCRIPT_MISSING")
                val script = decodeUtf8(readBounded(zip.getInputStream(scriptEntry), scriptLimit, expanded))
                    .also { require(it.isNotBlank()) { "ETAP_BROWSER_SESSION_PROVIDER_SCRIPT_EMPTY" } }
                EtapBrowserSessionProviderDefinition(id, script)
            }
            val serviceProvidersJson = packageJson.optJSONArray("serviceProviders") ?: org.json.JSONArray()
            require(!packageJson.has("serviceProviders") || packageJson.optJSONArray("serviceProviders") != null) {
                "ETAP_SERVICE_PROVIDERS_INVALID"
            }
            require(serviceProvidersJson.length() <= MAX_SERVICE_PROVIDERS) { "ETAP_SERVICE_PROVIDER_COUNT_INVALID" }
            val serviceProviderIds = mutableSetOf<String>()
            val serviceProviders = (0 until serviceProvidersJson.length()).map { index ->
                val item = serviceProvidersJson.opt(index) as? JSONObject
                    ?: error("ETAP_SERVICE_PROVIDER_INVALID")
                requireKeys(item, setOf("id", "script", "methods"), setOf("id", "script", "methods"))
                require(item.opt("id") is String && item.opt("script") is String && item.opt("methods") is org.json.JSONArray) {
                    "ETAP_SERVICE_PROVIDER_INVALID"
                }
                val id = item.getString("id")
                require(PLUGIN_SERVICE_ID.matches(id) && serviceProviderIds.add(id)) {
                    "ETAP_SERVICE_PROVIDER_ID_INVALID"
                }
                val methodsJson = item.getJSONArray("methods")
                require(methodsJson.length() in 1..MAX_SERVICE_METHODS) { "ETAP_SERVICE_METHODS_INVALID" }
                val methods = (0 until methodsJson.length()).map { methodIndex ->
                    methodsJson.opt(methodIndex) as? String ?: error("ETAP_SERVICE_METHODS_INVALID")
                }.toSet()
                require(methods.size == methodsJson.length() && methods.all { PLUGIN_SERVICE_METHOD.matches(it) }) {
                    "ETAP_SERVICE_METHODS_INVALID"
                }
                val scriptPath = item.getString("script")
                require(SCRIPT_PATH.matches(scriptPath) && usedScripts.add(scriptPath) && usedEntries.add(scriptPath)) {
                    "ETAP_SERVICE_PROVIDER_SCRIPT_INVALID"
                }
                val scriptEntry = entries[scriptPath] ?: error("ETAP_SERVICE_PROVIDER_SCRIPT_MISSING")
                val script = decodeUtf8(readBounded(zip.getInputStream(scriptEntry), scriptLimit, expanded))
                    .also { require(it.isNotBlank() && it.length <= scriptLimit) { "ETAP_SERVICE_PROVIDER_SCRIPT_INVALID" } }
                EtapPluginServiceDefinition(id, methods, script)
            }
            require(serviceProviders.isEmpty() || PluginCapability.SERVICES in manifest.capabilities) {
                "ETAP_CAPABILITY_PAYLOAD_MISMATCH"
            }
            val connectorCatalog = parseConnectorCatalog(packageJson, manifest)
            val runtimeFamiliesJson = packageJson.optJSONArray("runtimeFamilies") ?: org.json.JSONArray()
            require(!packageJson.has("runtimeFamilies") || packageJson.optJSONArray("runtimeFamilies") != null) {
                "ETAP_RUNTIME_FAMILIES_INVALID"
            }
            require(runtimeFamiliesJson.length() <= MAX_RUNTIME_FAMILIES) { "ETAP_RUNTIME_FAMILY_COUNT_INVALID" }
            val runtimeFamilyIds = mutableSetOf<String>()
            val runtimeFamilies = (0 until runtimeFamiliesJson.length()).map { familyIndex ->
                val item = runtimeFamiliesJson.opt(familyIndex) as? JSONObject
                    ?: error("ETAP_RUNTIME_FAMILY_INVALID")
                requireKeys(item, setOf("id", "displayName", "versions"), setOf("id", "displayName", "versions"))
                require(item.opt("id") is String && item.opt("displayName") is String && item.opt("versions") is org.json.JSONArray) {
                    "ETAP_RUNTIME_FAMILY_INVALID"
                }
                val familyId = item.getString("id")
                require(RUNTIME_FAMILY_ID.matches(familyId) && !RuntimeCatalog.isBuiltinFamily(familyId) &&
                    runtimeFamilyIds.add(familyId)
                ) { "ETAP_RUNTIME_FAMILY_ID_INVALID" }
                val displayName = item.getString("displayName").trim()
                require(displayName.isNotEmpty() && displayName.length <= 48) { "ETAP_RUNTIME_FAMILY_INVALID" }
                val versionsJson = item.getJSONArray("versions")
                require(versionsJson.length() in 1..MAX_RUNTIME_VERSIONS) { "ETAP_RUNTIME_VERSION_COUNT_INVALID" }
                val versionIds = mutableSetOf<String>()
                val versions = (0 until versionsJson.length()).map { versionIndex ->
                    val versionItem = versionsJson.opt(versionIndex) as? JSONObject
                        ?: error("ETAP_RUNTIME_VERSION_INVALID")
                    requireKeys(
                        versionItem,
                        setOf("version", "artifacts", "stripComponents", "installBytes", "commands", "versionArgs", "versionExpect"),
                        setOf("version", "artifacts", "stripComponents", "installBytes", "commands", "versionArgs", "versionExpect", "requiredCommands"),
                    )
                    require(versionItem.opt("version") is String && versionItem.opt("artifacts") is org.json.JSONArray &&
                        versionItem.opt("stripComponents") is Int && versionItem.opt("installBytes") is Number &&
                        versionItem.opt("commands") is org.json.JSONArray && versionItem.opt("versionArgs") is org.json.JSONArray &&
                        versionItem.opt("versionExpect") is String
                    ) { "ETAP_RUNTIME_VERSION_INVALID" }
                    val versionId = versionItem.getString("version")
                    require(RUNTIME_VERSION.matches(versionId) && versionIds.add(versionId)) { "ETAP_RUNTIME_VERSION_INVALID" }
                    val stripComponents = versionItem.getInt("stripComponents")
                    require(stripComponents in 0..1) { "ETAP_RUNTIME_VERSION_INVALID" }
                    val installBytes = (versionItem.opt("installBytes") as Number).toLong()
                    require(installBytes in 1..MAX_RUNTIME_INSTALL_BYTES) { "ETAP_RUNTIME_INSTALL_BYTES_INVALID" }
                    val commandsJson = versionItem.getJSONArray("commands")
                    require(commandsJson.length() in 1..MAX_RUNTIME_COMMANDS) { "ETAP_RUNTIME_COMMANDS_INVALID" }
                    val commands = (0 until commandsJson.length()).map { commandIndex ->
                        commandsJson.opt(commandIndex) as? String ?: error("ETAP_RUNTIME_COMMANDS_INVALID")
                    }
                    require(commands.distinct().size == commands.size && commands.all { RUNTIME_COMMAND.matches(it) }) {
                        "ETAP_RUNTIME_COMMANDS_INVALID"
                    }
                    val versionArgsJson = versionItem.getJSONArray("versionArgs")
                    require(versionArgsJson.length() in 1..MAX_RUNTIME_COMMANDS) { "ETAP_RUNTIME_VERSION_ARGS_INVALID" }
                    val versionArgs = (0 until versionArgsJson.length()).map { argIndex ->
                        versionArgsJson.opt(argIndex) as? String ?: error("ETAP_RUNTIME_VERSION_ARGS_INVALID")
                    }
                    require(versionArgs.all { it.isNotBlank() && it.length <= 128 } && versionArgs.first() in commands) {
                        "ETAP_RUNTIME_VERSION_ARGS_INVALID"
                    }
                    val versionExpect = versionItem.getString("versionExpect").trim()
                    require(versionExpect.isNotEmpty() && versionExpect.length <= 64) { "ETAP_RUNTIME_VERSION_EXPECT_INVALID" }
                    val requiredCommands = versionItem.optJSONArray("requiredCommands")?.let { requiredJson ->
                        require(requiredJson.length() <= MAX_RUNTIME_COMMANDS) { "ETAP_RUNTIME_REQUIRED_COMMANDS_INVALID" }
                        (0 until requiredJson.length()).map { commandIndex ->
                            requiredJson.opt(commandIndex) as? String ?: error("ETAP_RUNTIME_REQUIRED_COMMANDS_INVALID")
                        }.also { list ->
                            require(list.distinct().size == list.size && list.all { RUNTIME_COMMAND.matches(it) }) {
                                "ETAP_RUNTIME_REQUIRED_COMMANDS_INVALID"
                            }
                        }
                    }.orEmpty()
                    val artifactsJson = versionItem.getJSONArray("artifacts")
                    require(artifactsJson.length() in 1..MAX_RUNTIME_ARTIFACTS) { "ETAP_RUNTIME_ARTIFACT_COUNT_INVALID" }
                    val artifactIds = mutableSetOf<String>()
                    val fileNames = mutableSetOf<String>()
                    val artifacts = (0 until artifactsJson.length()).map { artifactIndex ->
                        val artifactItem = artifactsJson.opt(artifactIndex) as? JSONObject
                            ?: error("ETAP_RUNTIME_ARTIFACT_INVALID")
                        requireKeys(artifactItem, setOf("id", "fileName", "url", "sha256", "sizeBytes"), setOf("id", "fileName", "url", "sha256", "sizeBytes"))
                        require(artifactItem.opt("id") is String && artifactItem.opt("fileName") is String && artifactItem.opt("url") is String &&
                            artifactItem.opt("sha256") is String && artifactItem.opt("sizeBytes") is Number
                        ) { "ETAP_RUNTIME_ARTIFACT_INVALID" }
                        val artifactId = artifactItem.getString("id")
                        val fileName = artifactItem.getString("fileName")
                        val url = artifactItem.getString("url")
                        val sha256 = artifactItem.getString("sha256")
                        val sizeBytes = (artifactItem.opt("sizeBytes") as Number).toLong()
                        require(RUNTIME_ARTIFACT_ID.matches(artifactId) && artifactIds.add(artifactId)) { "ETAP_RUNTIME_ARTIFACT_ID_INVALID" }
                        require(RUNTIME_FILE_NAME.matches(fileName) && fileNames.add(fileName)) { "ETAP_RUNTIME_ARTIFACT_FILE_INVALID" }
                        val parsedUrl = url.toHttpUrlOrNull()
                        require(url.length <= 2048 && parsedUrl != null && parsedUrl.scheme == "https" && parsedUrl.host.isPublicRuntimeHost()) {
                            "ETAP_RUNTIME_ARTIFACT_URL_INVALID"
                        }
                        require(RUNTIME_SHA256.matches(sha256)) { "ETAP_RUNTIME_ARTIFACT_SHA_INVALID" }
                        require(sizeBytes in 1..MAX_RUNTIME_ARTIFACT_BYTES) { "ETAP_RUNTIME_ARTIFACT_SIZE_INVALID" }
                        RuntimeArtifact(
                            artifact = VerifiedArtifact(
                                id = artifactId,
                                version = versionId,
                                fileName = fileName,
                                url = url,
                                sha256 = sha256,
                                sizeBytes = sizeBytes,
                            ),
                            payload = RuntimePayload.Tar(stripComponents = stripComponents),
                        )
                    }
                    require(installBytes >= artifacts.sumOf { it.artifact.sizeBytes }) { "ETAP_RUNTIME_INSTALL_BYTES_INVALID" }
                    RuntimeVersion(
                        family = familyId,
                        version = versionId,
                        artifacts = artifacts,
                        installBytes = installBytes,
                        commands = commands,
                        versionArgs = versionArgs,
                        versionExpect = versionExpect,
                        requiredCommands = requiredCommands,
                    )
                }
                RuntimeFamily(id = familyId, displayName = displayName, versions = versions)
            }
            require(runtimeFamilies.isEmpty() || PluginCapability.RUNTIME_FAMILIES in manifest.capabilities) {
                "ETAP_CAPABILITY_PAYLOAD_MISMATCH"
            }
            val workflowsJson = packageJson.optJSONArray("workflows") ?: org.json.JSONArray()
            require(!packageJson.has("workflows") || packageJson.optJSONArray("workflows") != null) {
                "ETAP_WORKFLOWS_PAYLOAD_INVALID"
            }
            require(workflowsJson.length() <= MAX_HOOKS &&
                (PluginCapability.AGENT_WORKFLOW in manifest.capabilities || workflowsJson.length() == 0)
            ) { "ETAP_WORKFLOW_COUNT_INVALID" }
            val workflowIds = mutableSetOf<String>()
            val workflows = (0 until workflowsJson.length()).map { index ->
                val item = workflowsJson.getJSONObject(index)
                requireKeys(item, setOf("id", "script"), setOf("id", "script"))
                val id = item.getString("id")
                require(PAYLOAD_ID.matches(id) && workflowIds.add(id)) { "ETAP_WORKFLOW_ID_INVALID" }
                val scriptPath = item.getString("script")
                require(SCRIPT_PATH.matches(scriptPath) && usedScripts.add(scriptPath) && usedEntries.add(scriptPath)) { "ETAP_WORKFLOW_SCRIPT_INVALID" }
                val scriptEntry = entries[scriptPath] ?: error("ETAP_WORKFLOW_SCRIPT_MISSING")
                val script = decodeUtf8(readBounded(zip.getInputStream(scriptEntry), scriptLimit, expanded))
                    .also { require(it.isNotBlank()) { "ETAP_WORKFLOW_SCRIPT_EMPTY" } }
                EtapWorkflowDefinition(id, script)
            }
            require((PluginCapability.AGENT_WORKFLOW in manifest.capabilities) == workflows.isNotEmpty()) {
                "ETAP_CAPABILITY_PAYLOAD_MISMATCH"
            }
            val reviewsJson = packageJson.optJSONArray("toolReviews") ?: org.json.JSONArray()
            require(!packageJson.has("toolReviews") || packageJson.optJSONArray("toolReviews") != null) {
                "ETAP_TOOL_REVIEWS_PAYLOAD_INVALID"
            }
            require(reviewsJson.length() <= MAX_HOOKS &&
                (PluginCapability.AGENT_HOOKS in manifest.capabilities || reviewsJson.length() == 0)
            ) { "ETAP_TOOL_REVIEW_COUNT_INVALID" }
            val reviewIds = mutableSetOf<String>()
            val toolReviews = (0 until reviewsJson.length()).map { index ->
                val item = reviewsJson.getJSONObject(index)
                requireKeys(item, setOf("id", "script"), setOf("id", "script"))
                val id = item.getString("id")
                require(PAYLOAD_ID.matches(id) && reviewIds.add(id)) { "ETAP_TOOL_REVIEW_ID_INVALID" }
                val scriptPath = item.getString("script")
                require(SCRIPT_PATH.matches(scriptPath) && usedScripts.add(scriptPath) && usedEntries.add(scriptPath)) { "ETAP_TOOL_REVIEW_SCRIPT_INVALID" }
                val scriptEntry = entries[scriptPath] ?: error("ETAP_TOOL_REVIEW_SCRIPT_MISSING")
                val script = decodeUtf8(readBounded(zip.getInputStream(scriptEntry), scriptLimit, expanded))
                    .also { require(it.isNotBlank()) { "ETAP_TOOL_REVIEW_SCRIPT_EMPTY" } }
                EtapToolReviewDefinition(id, script)
            }
            val providersJson = packageJson.optJSONArray("providerAdapters") ?: org.json.JSONArray()
            require(!packageJson.has("providerAdapters") || packageJson.optJSONArray("providerAdapters") != null) {
                "ETAP_PROVIDER_ADAPTERS_PAYLOAD_INVALID"
            }
            require(providersJson.length() <= MAX_PROVIDER_ADAPTERS &&
                (PluginCapability.MODEL in manifest.capabilities || providersJson.length() == 0)
            ) { "ETAP_PROVIDER_ADAPTER_COUNT_INVALID" }
            val adapterUrls = mutableSetOf<String>()
            val providerAdapters = (0 until providersJson.length()).map { index ->
                val item = providersJson.getJSONObject(index)
                requireKeys(item, setOf("baseUrl", "script"), setOf("baseUrl", "script"))
                val baseUrl = item.getString("baseUrl")
                val scriptPath = item.getString("script")
                require(SCRIPT_PATH.matches(scriptPath) && usedScripts.add(scriptPath) && usedEntries.add(scriptPath)) {
                    "ETAP_PROVIDER_ADAPTER_SCRIPT_INVALID"
                }
                val scriptEntry = entries[scriptPath] ?: error("ETAP_PROVIDER_ADAPTER_SCRIPT_MISSING")
                val script = decodeUtf8(readBounded(zip.getInputStream(scriptEntry), scriptLimit, expanded))
                    .also { require(it.isNotBlank()) { "ETAP_PROVIDER_ADAPTER_SCRIPT_EMPTY" } }
                val contribution = runCatching {
                    ProviderAdapterContribution(baseUrl, adapter = null, isolatedScript = script)
                }.getOrElse { error("ETAP_PROVIDER_ADAPTER_INVALID") }
                require(adapterUrls.add(contribution.normalizedBaseUrl)) { "ETAP_PROVIDER_ADAPTER_DUPLICATE" }
                EtapProviderAdapterDefinition(contribution.normalizedBaseUrl, script)
            }
            require((PluginCapability.MODEL in manifest.capabilities) == providerAdapters.isNotEmpty()) {
                "ETAP_CAPABILITY_PAYLOAD_MISMATCH"
            }
            val executionEnvironmentsJson = packageJson.optJSONArray("executionEnvironments") ?: org.json.JSONArray()
            require(!packageJson.has("executionEnvironments") || packageJson.optJSONArray("executionEnvironments") != null) {
                "ETAP_EXECUTION_ENVIRONMENTS_PAYLOAD_INVALID"
            }
            require(executionEnvironmentsJson.length() <= 8) { "ETAP_EXECUTION_ENVIRONMENT_COUNT_INVALID" }
            val executionEnvironmentIds = mutableSetOf<String>()
            val executionEnvironments = (0 until executionEnvironmentsJson.length()).map { index ->
                val item = executionEnvironmentsJson.getJSONObject(index)
                requireKeys(item, setOf("id", "label", "aliases", "script", "terminalProfiles"), setOf("id", "label", "aliases", "script"))
                val id = item.getString("id")
                val label = item.getString("label")
                val aliasesJson = item.getJSONArray("aliases")
                val aliases = (0 until aliasesJson.length()).map { aliasesJson.getString(it) }.toSet()
                val scriptPath = item.getString("script")
                require(PAYLOAD_ID.matches(id) && executionEnvironmentIds.add(id)) { "ETAP_EXECUTION_ENVIRONMENT_ID_INVALID" }
                require(label.isNotBlank() && label.length <= MAX_UI_TEXT_LENGTH) { "ETAP_EXECUTION_ENVIRONMENT_LABEL_INVALID" }
                require(aliases.size == aliasesJson.length() && aliases.all(PAYLOAD_ID::matches) && id !in aliases) {
                    "ETAP_EXECUTION_ENVIRONMENT_ALIASES_INVALID"
                }
                require(SCRIPT_PATH.matches(scriptPath) && usedScripts.add(scriptPath) && usedEntries.add(scriptPath)) {
                    "ETAP_EXECUTION_ENVIRONMENT_SCRIPT_INVALID"
                }
                val scriptEntry = entries[scriptPath] ?: error("ETAP_EXECUTION_ENVIRONMENT_SCRIPT_MISSING")
                val profilesJson = item.optJSONArray("terminalProfiles") ?: org.json.JSONArray()
                require(!item.has("terminalProfiles") || item.optJSONArray("terminalProfiles") != null) {
                    "ETAP_TERMINAL_PROFILES_INVALID"
                }
                require(profilesJson.length() <= 8) { "ETAP_TERMINAL_PROFILE_COUNT_INVALID" }
                val profileIds = mutableSetOf<String>()
                val profiles = (0 until profilesJson.length()).map { profileIndex ->
                    val profile = profilesJson.getJSONObject(profileIndex)
                    requireKeys(profile, setOf("id", "label", "rootfsKey", "supportsBlockTerminal", "supportsConsole"),
                        setOf("id", "label", "rootfsKey"))
                    val profileId = profile.getString("id")
                    val profileLabel = profile.getString("label")
                    val rootfsKey = profile.getString("rootfsKey")
                    require(PAYLOAD_ID.matches(profileId) && profileIds.add(profileId)) { "ETAP_TERMINAL_PROFILE_ID_INVALID" }
                    require(profileLabel.isNotBlank() && profileLabel.length <= MAX_UI_TEXT_LENGTH) {
                        "ETAP_TERMINAL_PROFILE_LABEL_INVALID"
                    }
                    require(PAYLOAD_ID.matches(rootfsKey)) { "ETAP_TERMINAL_PROFILE_ROOTFS_KEY_INVALID" }
                    require((!profile.has("supportsBlockTerminal") || profile.opt("supportsBlockTerminal") is Boolean) &&
                        (!profile.has("supportsConsole") || profile.opt("supportsConsole") is Boolean)
                    ) { "ETAP_TERMINAL_PROFILE_MODE_INVALID" }
                    TerminalProfileContribution(
                        id = profileId,
                        label = profileLabel,
                        executionEnvironmentId = id,
                        kind = TerminalProfileKind.LINUX_ROOTFS,
                        rootfsKey = rootfsKey,
                        rootfsBackend = TerminalRootfsBackend.PROOT,
                        workingDirectoryPolicy = TerminalWorkingDirectoryPolicy.LINUX_WORKSPACE,
                        supportsBlockTerminal = profile.optBoolean("supportsBlockTerminal", true),
                        supportsConsole = profile.optBoolean("supportsConsole", true),
                    )
                }
                val script = decodeUtf8(readBounded(zip.getInputStream(scriptEntry), scriptLimit, expanded))
                    .also { require(it.isNotBlank()) { "ETAP_EXECUTION_ENVIRONMENT_SCRIPT_EMPTY" } }
                EtapExecutionEnvironmentDefinition(id, label, aliases, script, profiles)
            }
            require((PluginCapability.EXECUTION_ENVIRONMENT in manifest.capabilities) == executionEnvironments.isNotEmpty()) {
                "ETAP_CAPABILITY_PAYLOAD_MISMATCH"
            }
            require(PluginCapability.STORAGE !in manifest.capabilities ||
                executionEnvironments.any { it.terminalProfiles.isNotEmpty() }
            ) { "ETAP_CAPABILITY_SET_INVALID" }
            require((PluginCapability.STORAGE in manifest.capabilities) ==
                executionEnvironments.any { environment -> environment.terminalProfiles.isNotEmpty() }
            ) { "ETAP_CAPABILITY_PAYLOAD_MISMATCH" }
            require(
                if (PluginCapability.AGENT_HOOKS in manifest.capabilities) {
                    hooks.size + toolReviews.size + middleware.size in 1..(MAX_HOOKS * 3)
                } else hooks.isEmpty() && toolReviews.isEmpty() && middleware.isEmpty(),
            ) { "ETAP_HOOK_COUNT_INVALID" }
            val skillsJson = packageJson.optJSONArray("skills") ?: org.json.JSONArray()
            require(!packageJson.has("skills") || packageJson.optJSONArray("skills") != null) {
                "ETAP_SKILL_COUNT_INVALID"
            }
            val skillProvidersJson = packageJson.optJSONArray("skillProviders") ?: org.json.JSONArray()
            require(!packageJson.has("skillProviders") || packageJson.optJSONArray("skillProviders") != null) {
                "ETAP_SKILL_PROVIDER_PAYLOAD_INVALID"
            }
            require(
                if (PluginCapability.SKILLS in manifest.capabilities) {
                    skillsJson.length() <= MAX_SKILLS &&
                        skillProvidersJson.length() <= MAX_SKILL_PROVIDERS &&
                        (skillsJson.length() > 0 || skillProvidersJson.length() > 0)
                } else {
                    skillsJson.length() == 0 && skillProvidersJson.length() == 0
                },
            ) { "ETAP_SKILL_COUNT_INVALID" }
            val skillIds = mutableSetOf<String>()
            val skills = (0 until skillsJson.length()).map { index ->
                val descriptor = skillsJson.getJSONObject(index)
                val id = descriptor.getString("id")
                require(skillIds.add(id)) { "ETAP_SKILL_DUPLICATE" }
                val instructions = descriptor.getString("instructions")
                require(instructions.isNotBlank()) { "ETAP_SKILL_EMPTY" }
                val skill = runCatching {
                    SkillContribution(
                        id = id,
                        name = descriptor.getString("name"),
                        description = descriptor.optString("description"),
                        instructions = instructions,
                    )
                }.getOrElse { error("ETAP_SKILL_INVALID") }
                require(instructions.toByteArray(Charsets.UTF_8).size <= MAX_SKILL_INSTRUCTIONS_BYTES) {
                    "ETAP_SKILL_TOO_LARGE"
                }
                skill
            }
            val skillProviderIds = mutableSetOf<String>()
            val skillProviders = (0 until skillProvidersJson.length()).map { index ->
                val item = skillProvidersJson.getJSONObject(index)
                requireKeys(item, setOf("id", "listScript", "readScript"), setOf("id", "listScript", "readScript"))
                val id = item.getString("id")
                require(PAYLOAD_ID.matches(id) && skillProviderIds.add(id)) {
                    "ETAP_SKILL_PROVIDER_ID_INVALID"
                }
                fun readProviderScript(key: String): String {
                    val scriptPath = item.getString(key)
                    require(SCRIPT_PATH.matches(scriptPath) && usedScripts.add(scriptPath) && usedEntries.add(scriptPath)) {
                        "ETAP_SKILL_PROVIDER_SCRIPT_INVALID"
                    }
                    val scriptEntry = entries[scriptPath] ?: error("ETAP_SKILL_PROVIDER_SCRIPT_MISSING")
                    return decodeUtf8(readBounded(zip.getInputStream(scriptEntry), scriptLimit, expanded))
                        .also { require(it.isNotBlank()) { "ETAP_SKILL_PROVIDER_SCRIPT_EMPTY" } }
                }
                EtapSkillProviderDefinition(
                    id = id,
                    listScript = readProviderScript("listScript"),
                    readScript = readProviderScript("readScript"),
                )
            }
            val sidecarPluginsJson = packageJson.optJSONArray("sidecarPlugins") ?: org.json.JSONArray()
            require(!packageJson.has("sidecarPlugins") || packageJson.optJSONArray("sidecarPlugins") != null) {
                "ETAP_SIDECAR_PLUGIN_PAYLOAD_INVALID"
            }
            require(sidecarPluginsJson.length() <= MAX_SIDECAR_PLUGINS &&
                (PluginCapability.SIDECAR_PLUGIN in manifest.capabilities || sidecarPluginsJson.length() == 0)
            ) { "ETAP_SIDECAR_PLUGIN_COUNT_INVALID" }
            val sidecarPluginIds = mutableSetOf<String>()
            var sidecarTotalBytes = 0
            val sidecarPlugins = (0 until sidecarPluginsJson.length()).map { index ->
                val item = sidecarPluginsJson.getJSONObject(index)
                requireKeys(item, setOf("id", "entry", "provides", "requires", "timeoutMs", "compat", "config", "installDependencies", "allowInstallScripts"), setOf("id", "entry"))
                val id = item.getString("id")
                require(SIDECAR_PLUGIN_ID.matches(id) && sidecarPluginIds.add(id)) {
                    "ETAP_SIDECAR_PLUGIN_ID_INVALID"
                }
                val scriptPath = item.getString("entry")
                require(SIDECAR_SCRIPT_PATH.matches(scriptPath) && usedScripts.add(scriptPath)) {
                    "ETAP_SIDECAR_PLUGIN_ENTRY_INVALID"
                }
                val relativePath = scriptPath.removePrefix("sidecar/")
                val bundleFiles: Map<String, String>
                val bundleBinaryFiles: Map<String, ByteArray>
                val entryRelative: String
                val script: String
                if (relativePath.contains('/')) {
                    val folder = relativePath.substringBefore('/')
                    // 同一个 DSH 转换包可能包含多个子插件入口（例如主入口 + presets-plugin），
                    // 它们共享同一份 sidecar/module 运行树；允许同一个包内多个侧车插件复用该目录，
                    // 每个插件仍各自校验入口路径并拿到完整模块集合。
                    val prefix = "sidecar/$folder/"
                    val modulePaths = entries.keys.filter { it.startsWith(prefix) }.sorted()
                    require(modulePaths.size in 1..MAX_SIDECAR_BUNDLE_FILES && scriptPath in modulePaths) {
                        "ETAP_SIDECAR_PLUGIN_BUNDLE_INVALID"
                    }
                    entryRelative = scriptPath.removePrefix(prefix)
                    require(SIDECAR_RELATIVE_ENTRY.matches(entryRelative) && isSafeSidecarRelativePath(entryRelative)) {
                        "ETAP_SIDECAR_PLUGIN_ENTRY_INVALID"
                    }
                    var bundleBytes = 0
                    val modules = LinkedHashMap<String, String>()
                    val binaries = LinkedHashMap<String, ByteArray>()
                    modulePaths.forEach { modulePath ->
                        val relative = modulePath.removePrefix(prefix)
                        val isBinary = relative.endsWith(".node") || relative.endsWith(".wasm")
                        require((if (isBinary) SIDECAR_RELATIVE_BINARY.matches(relative) else SIDECAR_RELATIVE_FILE.matches(relative)) &&
                            isSafeSidecarRelativePath(relative)
                        ) {
                            "ETAP_SIDECAR_PLUGIN_BUNDLE_INVALID"
                        }
                        usedEntries += modulePath
                        val limit = if (isBinary) MAX_SIDECAR_BINARY_BYTES else MAX_SIDECAR_SCRIPT_BYTES
                        val bytes = readBounded(zip.getInputStream(entries.getValue(modulePath)), limit, expanded)
                        bundleBytes += bytes.size
                        sidecarTotalBytes += bytes.size
                        require(bundleBytes <= MAX_SIDECAR_BUNDLE_BYTES && sidecarTotalBytes <= MAX_SIDECAR_TOTAL_BYTES) {
                            "ETAP_SIDECAR_PLUGIN_BUNDLE_TOO_LARGE"
                        }
                        if (isBinary) {
                            require(bytes.isNotEmpty()) { "ETAP_SIDECAR_PLUGIN_BUNDLE_INVALID" }
                            binaries[relative] = bytes
                        } else {
                            val source = decodeUtf8(bytes)
                            require(source.isNotBlank()) { "ETAP_SIDECAR_PLUGIN_BUNDLE_INVALID" }
                            modules[relative] = source
                        }
                    }
                    bundleFiles = modules
                    bundleBinaryFiles = binaries
                    script = modules.getValue(entryRelative)
                } else {
                    require(usedEntries.add(scriptPath)) { "ETAP_SIDECAR_PLUGIN_ENTRY_INVALID" }
                    val scriptEntry = entries[scriptPath] ?: error("ETAP_SIDECAR_PLUGIN_ENTRY_MISSING")
                    val bytes = readBounded(zip.getInputStream(scriptEntry), MAX_SIDECAR_SCRIPT_BYTES, expanded)
                    sidecarTotalBytes += bytes.size
                    require(sidecarTotalBytes <= MAX_SIDECAR_TOTAL_BYTES) { "ETAP_SIDECAR_PLUGIN_BUNDLE_TOO_LARGE" }
                    script = decodeUtf8(bytes).also { require(it.isNotBlank()) { "ETAP_SIDECAR_PLUGIN_ENTRY_INVALID" } }
                    bundleFiles = emptyMap()
                    bundleBinaryFiles = emptyMap()
                    entryRelative = scriptPath.removePrefix("sidecar/")
                }
                fun serviceList(key: String): List<String> {
                    require(!item.has(key) || item.optJSONArray(key) != null) {
                        "ETAP_SIDECAR_PLUGIN_SERVICE_INVALID"
                    }
                    val array = item.optJSONArray(key) ?: return emptyList()
                    require(array.length() <= MAX_SIDECAR_SERVICES) { "ETAP_SIDECAR_PLUGIN_SERVICE_INVALID" }
                    return (0 until array.length()).map { serviceIndex ->
                        require(array.opt(serviceIndex) is String) { "ETAP_SIDECAR_PLUGIN_SERVICE_INVALID" }
                        array.getString(serviceIndex).also {
                            require(SIDECAR_SERVICE_ID.matches(it)) { "ETAP_SIDECAR_PLUGIN_SERVICE_INVALID" }
                        }
                    }.also { list -> require(list.distinct().size == list.size) { "ETAP_SIDECAR_PLUGIN_SERVICE_INVALID" } }
                }
                val timeoutMs = if (item.has("timeoutMs")) {
                    require(item.opt("timeoutMs") is Number) { "ETAP_SIDECAR_PLUGIN_TIMEOUT_INVALID" }
                    item.getInt("timeoutMs")
                } else 3000
                require(timeoutMs in 100..MAX_SIDECAR_TIMEOUT_MS) { "ETAP_SIDECAR_PLUGIN_TIMEOUT_INVALID" }
                val compat = if (item.has("compat")) {
                    require(item.opt("compat") is String) { "ETAP_SIDECAR_PLUGIN_COMPAT_INVALID" }
                    item.getString("compat")
                } else "eta"
                require(compat in setOf("eta", "cordis")) { "ETAP_SIDECAR_PLUGIN_COMPAT_INVALID" }
                val config = if (item.has("config")) {
                    val configObject = item.optJSONObject("config")
                        ?: throw IllegalArgumentException("ETAP_SIDECAR_PLUGIN_CONFIG_INVALID")
                    val canonical = configObject.toString()
                    require(canonical.toByteArray(Charsets.UTF_8).size <= MAX_SIDECAR_CONFIG_BYTES) {
                        "ETAP_SIDECAR_PLUGIN_CONFIG_INVALID"
                    }
                    canonical
                } else "{}"
                val installDependencies = if (item.has("installDependencies")) {
                    require(item.opt("installDependencies") is Boolean) { "ETAP_SIDECAR_PLUGIN_INSTALL_INVALID" }
                    item.getBoolean("installDependencies")
                } else false
                val allowInstallScripts = if (item.has("allowInstallScripts")) {
                    require(item.opt("allowInstallScripts") is Boolean) { "ETAP_SIDECAR_PLUGIN_INSTALL_INVALID" }
                    item.getBoolean("allowInstallScripts")
                } else false
                require(!allowInstallScripts || installDependencies) { "ETAP_SIDECAR_PLUGIN_INSTALL_INVALID" }
                EtapSidecarPluginDefinition(
                    id = id,
                    script = script,
                    provides = serviceList("provides"),
                    requires = serviceList("requires"),
                    timeoutMs = timeoutMs,
                    compat = compat,
                    entry = entryRelative,
                    files = bundleFiles,
                    binaryFiles = bundleBinaryFiles,
                    config = config,
                    installDependencies = installDependencies,
                    allowInstallScripts = allowInstallScripts,
                )
            }
            require((PluginCapability.SIDECAR_PLUGIN in manifest.capabilities) == sidecarPlugins.isNotEmpty()) {
                "ETAP_CAPABILITY_PAYLOAD_MISMATCH"
            }
            when (manifest.runtimeProfile) {
                "node" -> require(PluginCapability.SIDECAR_PLUGIN in manifest.capabilities && sidecarPlugins.isNotEmpty()) {
                    "ETAP_RUNTIME_PROFILE_INVALID"
                }
                "linux-python" -> require(PluginCapability.SIDECAR_PLUGIN in manifest.capabilities) {
                    "ETAP_RUNTIME_PROFILE_INVALID"
                }
            }
            val sidecarTools = (0 until sidecarToolsJson.length()).map { index ->
                val descriptor = sidecarToolsJson.getJSONObject(index)
                requireKeys(
                    descriptor,
                    setOf("name", "plugin", "tool", "schema", "risk"),
                    setOf("name", "plugin", "tool", "schema"),
                )
                val name = descriptor.getString("name")
                require(SIDECAR_TOOL_AGENT_NAME.matches(name)) { "ETAP_TOOL_SCHEMA_INVALID" }
                require(toolNames.add(name)) { "ETAP_TOOL_DUPLICATE" }
                val pluginId = descriptor.getString("plugin")
                val methodName = descriptor.getString("tool")
                require(pluginId in sidecarPluginIds && SIDECAR_TOOL_PATTERN.matches(methodName)) {
                    "ETAP_SIDECAR_TOOL_TARGET_INVALID"
                }
                val risk = runCatching {
                    PluginToolRisk.valueOf(descriptor.optString("risk", PluginToolRisk.HIGH_RISK.name))
                }.getOrElse { error("ETAP_TOOL_RISK_INVALID") }
                val schema = descriptor.getJSONObject("schema")
                val function = schema.optJSONObject("function")
                val parameters = function?.optJSONObject("parameters")
                require(schema.optString("type") == "function" && function?.optString("name") == name &&
                    parameters?.optString("type") == "object"
                ) { "ETAP_TOOL_SCHEMA_INVALID" }
                val script = buildSidecarToolScript(pluginId, methodName)
                runCatching {
                    AgentToolContribution(
                        name,
                        schema,
                        risk,
                        emptySet(),
                        isolatedScript = script,
                    )
                }.getOrElse { error("ETAP_TOOL_SCHEMA_INVALID") }
                EtapToolDefinition(
                    name,
                    schema,
                    script,
                    risk,
                    null,
                    emptySet(),
                    null,
                    sidecarPluginId = pluginId,
                    sidecarToolName = methodName,
                )
            }
            require(sidecarTools.isEmpty() || (
                PluginCapability.AGENT_TOOLS in manifest.capabilities &&
                    PluginCapability.SIDECAR_PLUGIN in manifest.capabilities
                )) { "ETAP_SIDECAR_TOOL_CAPABILITY_REQUIRED" }
            require(!packageJson.has("mcpServers") || packageJson.optJSONArray("mcpServers") != null) {
                "ETAP_MCP_PAYLOAD_INVALID"
            }
            val contextJson = packageJson.optJSONObject("context")
            require(!packageJson.has("context") || contextJson != null) { "ETAP_CONTEXT_PAYLOAD_INVALID" }
            val contextSources = if (contextJson == null) {
                emptyList()
            } else {
                requireKeys(contextJson, setOf("version", "sources", "sessionSources"), setOf("version"))
                require(contextJson.optInt("version", -1) == 1) { "ETAP_CONTEXT_SCHEMA_VERSION_INVALID" }
                require(!contextJson.has("sources") || contextJson.opt("sources") is org.json.JSONArray) {
                    "ETAP_CONTEXT_SOURCES_INVALID"
                }
                require(!contextJson.has("sessionSources") || contextJson.opt("sessionSources") is org.json.JSONArray) {
                    "ETAP_SESSION_SOURCES_INVALID"
                }
                val sourcesJson = contextJson.optJSONArray("sources") ?: org.json.JSONArray()
                val sessionSourcesJson = contextJson.optJSONArray("sessionSources") ?: org.json.JSONArray()
                require(sourcesJson.length() + sessionSourcesJson.length() in 1..MAX_CONTEXT_SOURCES) { "ETAP_CONTEXT_SOURCE_COUNT_INVALID" }
                val sourceIds = mutableSetOf<String>()
                val snapshotPageCount = (0 until sessionSourcesJson.length()).sumOf { index ->
                    val source = sessionSourcesJson.getJSONObject(index)
                    require(source.opt("sourceId") is String && source.opt("title") is String && source.opt("pages") is org.json.JSONArray) {
                        "ETAP_SESSION_SOURCE_INVALID"
                    }
                    val pages = source.getJSONArray("pages")
                    require(pages.length() in 1..MAX_SESSION_PAGES) { "ETAP_SESSION_SOURCE_INVALID" }
                    pages.length()
                }
                require(sourcesJson.length() + snapshotPageCount in 1..MAX_CONTEXT_SOURCES) {
                    "ETAP_CONTEXT_SOURCE_COUNT_INVALID"
                }
                val staticSources = (0 until sourcesJson.length()).map { index ->
                    val source = sourcesJson.getJSONObject(index)
                    requireKeys(source, setOf("sourceId", "title", "text"), setOf("sourceId", "title", "text"))
                    require(source.opt("sourceId") is String && source.opt("title") is String && source.opt("text") is String) {
                        "ETAP_CONTEXT_SOURCE_INVALID"
                    }
                    val sourceId = source.getString("sourceId")
                    val title = source.getString("title")
                    val text = source.getString("text")
                    require(PAYLOAD_ID.matches(sourceId) && sourceIds.add(sourceId)) { "ETAP_CONTEXT_SOURCE_ID_INVALID" }
                    require(title.isNotBlank() && title.length <= 256) { "ETAP_CONTEXT_TITLE_INVALID" }
                    require(text.isNotBlank()) { "ETAP_CONTEXT_TEXT_INVALID" }
                    val textBytes = requireNotNull(runCatching {
                        text.encodeToByteArray(throwOnInvalidSequence = true)
                    }.getOrNull()) { "ETAP_CONTEXT_TEXT_INVALID_UTF8" }
                    require(textBytes.size <= ContextSourceContribution.MAX_TEXT_BYTES) {
                        "ETAP_CONTEXT_TEXT_TOO_LARGE"
                    }
                    ContextSourceContribution(sourceId, title, text)
                }
                val snapshotPages = (0 until sessionSourcesJson.length()).flatMap { index ->
                    val source = sessionSourcesJson.getJSONObject(index)
                    requireKeys(source, setOf("sourceId", "title", "pages"), setOf("sourceId", "title", "pages"))
                    val sourceId = source.getString("sourceId")
                    val title = source.getString("title")
                    val pages = source.getJSONArray("pages")
                    require(PAYLOAD_ID.matches(sourceId) && pages.length() in 1..MAX_SESSION_PAGES) { "ETAP_SESSION_SOURCE_INVALID" }
                    require(title.isNotBlank() && title.length + 3 + pages.length().toString().length <= 256) {
                        "ETAP_CONTEXT_TITLE_INVALID"
                    }
                    (0 until pages.length()).map { pageIndex ->
                        require(pages.opt(pageIndex) is String) { "ETAP_CONTEXT_TEXT_INVALID" }
                        val text = pages.getString(pageIndex)
                        val pageId = "$sourceId.p${pageIndex + 1}"
                        require(PAYLOAD_ID.matches(pageId) && sourceIds.add(pageId)) { "ETAP_SESSION_SOURCE_ID_INVALID" }
                        require(text.isNotBlank()) { "ETAP_CONTEXT_TEXT_INVALID" }
                        val textBytes = requireNotNull(runCatching {
                            text.encodeToByteArray(throwOnInvalidSequence = true)
                        }.getOrNull()) { "ETAP_CONTEXT_TEXT_INVALID_UTF8" }
                        require(textBytes.size <= ContextSourceContribution.MAX_TEXT_BYTES) {
                            "ETAP_CONTEXT_TEXT_TOO_LARGE"
                        }
                        ContextSourceContribution(pageId, "$title · ${pageIndex + 1}", text)
                    }
                }
                (staticSources + snapshotPages).also {
                    require(it.size in 1..MAX_CONTEXT_SOURCES) { "ETAP_CONTEXT_SOURCE_COUNT_INVALID" }
                }
            }
            require((PluginCapability.CONTEXT in manifest.capabilities) == contextSources.isNotEmpty()) {
                "ETAP_CAPABILITY_PAYLOAD_MISMATCH"
            }
            val schedulerJson = packageJson.optJSONObject("scheduler")
            require(!packageJson.has("scheduler") || schedulerJson != null) { "ETAP_SCHEDULER_PAYLOAD_INVALID" }
            val (schedulerTasks, backgroundEvents) = if (schedulerJson == null) {
                emptyList<EtapSchedulerTaskDefinition>() to emptyList()
            } else {
                requireKeys(schedulerJson, setOf("version", "tasks", "events"), setOf("version"))
                require(schedulerJson.optInt("version", -1) == 1) { "ETAP_SCHEDULER_SCHEMA_VERSION_INVALID" }
                val taskJson = schedulerJson.optJSONArray("tasks") ?: org.json.JSONArray()
                val eventJson = schedulerJson.optJSONArray("events") ?: org.json.JSONArray()
                require(!schedulerJson.has("tasks") || schedulerJson.optJSONArray("tasks") != null) {
                    "ETAP_SCHEDULER_TASKS_INVALID"
                }
                require(!schedulerJson.has("events") || schedulerJson.optJSONArray("events") != null) {
                    "ETAP_SCHEDULER_EVENTS_INVALID"
                }
                require(taskJson.length() <= 6 && eventJson.length() <= 6) { "ETAP_SCHEDULER_COUNT_INVALID" }
                val eventKeys = mutableSetOf<Pair<String, String?>>()
                val eventKeyCounts = mutableMapOf<String, Int>()
                val events = (0 until eventJson.length()).map { index ->
                    val event = eventJson.getJSONObject(index)
                    requireKeys(event, setOf("eventKey", "sourcePackageName", "script"), setOf("eventKey", "script"))
                    require(event.opt("script") is String) { "ETAP_BACKGROUND_EVENT_SCRIPT_INVALID" }
                    val eventKey = event.getString("eventKey")
                    val packageName = event.optString("sourcePackageName").takeIf { it.isNotBlank() }
                    val scriptPath = event.get("script") as String
                    require(eventKey in ScheduledTaskEvents.all) { "ETAP_BACKGROUND_EVENT_INVALID" }
                    require((eventKey == ScheduledTaskEvents.NOTIFICATION_POSTED) == (packageName != null)) {
                        "ETAP_BACKGROUND_EVENT_PACKAGE_INVALID"
                    }
                    if (packageName != null) require(PACKAGE_NAME_PATTERN.matches(packageName)) {
                        "ETAP_BACKGROUND_EVENT_PACKAGE_INVALID"
                    }
                    require(SCRIPT_PATH.matches(scriptPath) && scriptPath.startsWith("events/")) {
                        "ETAP_BACKGROUND_EVENT_SCRIPT_INVALID"
                    }
                    require(eventKeys.add(eventKey to packageName)) { "ETAP_BACKGROUND_EVENT_DUPLICATE" }
                    require((eventKeyCounts[eventKey] ?: 0) < 4) { "ETAP_BACKGROUND_EVENT_SUBSCRIPTION_LIMIT_EXCEEDED" }
                    eventKeyCounts[eventKey] = (eventKeyCounts[eventKey] ?: 0) + 1
                    val scriptEntry = entries[scriptPath] ?: error("ETAP_SCRIPT_MISSING")
                    require(usedScripts.add(scriptPath) && usedEntries.add(scriptPath)) {
                        "ETAP_BACKGROUND_EVENT_SCRIPT_DUPLICATE"
                    }
                    val script = decodeUtf8(readBounded(zip.getInputStream(scriptEntry), scriptLimit, expanded))
                        .also { require(it.isNotBlank()) { "ETAP_BACKGROUND_EVENT_SCRIPT_EMPTY" } }
                    EtapBackgroundEventDefinition(eventKey, script, packageName)
                }
                require((PluginCapability.BACKGROUND_EVENTS in manifest.capabilities) == events.isNotEmpty() &&
                    (PluginCapability.EVENT in manifest.capabilities) == events.isNotEmpty()
                ) { "ETAP_CAPABILITY_PAYLOAD_MISMATCH" }
                val declaredEvents = events.map { it.eventKey to it.sourcePackageName }.toSet()
                val taskIds = mutableSetOf<String>()
                val tasks = (0 until taskJson.length()).map { index ->
                    val task = taskJson.getJSONObject(index)
                    requireKeys(task, setOf("taskId", "name", "prompt", "eventKey", "sourcePackageName"),
                        setOf("taskId", "name", "prompt", "eventKey"))
                    val taskId = task.getString("taskId")
                    val name = task.getString("name")
                    val prompt = task.getString("prompt")
                    val eventKey = task.getString("eventKey")
                    val packageName = task.optString("sourcePackageName").takeIf { it.isNotBlank() }
                    require(PAYLOAD_ID.matches(taskId) && taskIds.add(taskId) && name.isNotBlank() && name.length <= 128 &&
                        prompt.isNotBlank() && prompt.length <= 16_000 && eventKey in ScheduledTaskEvents.all &&
                        (eventKey == ScheduledTaskEvents.NOTIFICATION_POSTED) == (packageName != null) &&
                        (packageName == null || PACKAGE_NAME_PATTERN.matches(packageName)) &&
                        declaredEvents.contains(eventKey to packageName)
                    ) { "ETAP_SCHEDULER_TASK_INVALID" }
                    EtapSchedulerTaskDefinition(taskId, name, prompt, eventKey, packageName)
                }
                require((PluginCapability.SCHEDULER in manifest.capabilities) == tasks.isNotEmpty() &&
                    (PluginCapability.BACKGROUND_EVENTS in manifest.capabilities) == events.isNotEmpty() &&
                    tasks.all { declaredEvents.contains(it.eventKey to it.sourcePackageName) }
                ) { "ETAP_CAPABILITY_PAYLOAD_MISMATCH" }
                tasks to events
            }
            require((PluginCapability.SCHEDULER in manifest.capabilities) == schedulerTasks.isNotEmpty()) {
                "ETAP_CAPABILITY_PAYLOAD_MISMATCH"
            }
            require((PluginCapability.BACKGROUND_EVENTS in manifest.capabilities) == backgroundEvents.isNotEmpty() &&
                (PluginCapability.EVENT in manifest.capabilities) == backgroundEvents.isNotEmpty()
            ) { "ETAP_CAPABILITY_PAYLOAD_MISMATCH" }
            val promptJson = packageJson.optJSONArray("promptSegments") ?: org.json.JSONArray()
            require(
                if (PluginCapability.PROMPT in manifest.capabilities) promptJson.length() in 1..MAX_PROMPT_SEGMENTS
                else promptJson.length() == 0,
            ) { "ETAP_PROMPT_COUNT_INVALID" }
            val promptPresetJson = packageJson.optJSONArray("promptPresets") ?: org.json.JSONArray()
            require(!packageJson.has("promptPresets") || packageJson.optJSONArray("promptPresets") != null) {
                "ETAP_PROMPT_PRESETS_PAYLOAD_INVALID"
            }
            require(promptPresetJson.length() <= MAX_PROMPT_SEGMENTS &&
                (PluginCapability.PROMPT_OVERRIDE in manifest.capabilities || promptPresetJson.length() == 0)
            ) { "ETAP_PROMPT_PRESET_COUNT_INVALID" }
            val promptPresetIds = mutableSetOf<String>()
            val promptPresets = (0 until promptPresetJson.length()).map { index ->
                val descriptor = promptPresetJson.getJSONObject(index)
                requireKeys(
                    descriptor,
                    setOf("id", "text", "priority", "roleplayOnly", "realTasksOnly", "replaceSystemPrompt"),
                    setOf("id", "text"),
                )
                val id = descriptor.getString("id")
                val text = descriptor.getString("text")
                require(PAYLOAD_ID.matches(id) && promptPresetIds.add(id)) { "ETAP_PROMPT_PRESET_ID_INVALID" }
                require(text.isNotBlank() && text.length <= MAX_PROMPT_TEXT_LENGTH) { "ETAP_PROMPT_PRESET_TEXT_INVALID" }
                val roleplayOnly = descriptor.optBoolean("roleplayOnly", false)
                val realTasksOnly = descriptor.optBoolean("realTasksOnly", false)
                require(!(roleplayOnly && realTasksOnly)) { "ETAP_PROMPT_PRESET_MODE_INVALID" }
                val replaceSystemPrompt = descriptor.optBoolean("replaceSystemPrompt", false)
                val priority = descriptor.optInt("priority", 100)
                require(priority in 0..10_000) { "ETAP_PROMPT_PRESET_PRIORITY_INVALID" }
                PromptPresetContribution(id, text, priority, roleplayOnly, realTasksOnly, replaceSystemPrompt)
            }
            require((PluginCapability.PROMPT_OVERRIDE in manifest.capabilities) == promptPresets.isNotEmpty()) {
                "ETAP_PROMPT_PRESET_CAPABILITY_MISMATCH"
            }
            val explicitAgentPresetJson = explicitPresetArray
            val legacyAgentPresetJson = if (explicitPresetArray != null) JSONArray()
            else extractLegacyDshAgentPresets(packageJson, manifest.id, manifest.name)
            val agentPresetJson = when {
                explicitAgentPresetJson != null && explicitAgentPresetJson.length() > 0 -> explicitAgentPresetJson
                legacyAgentPresetJson.length() > 0 -> legacyAgentPresetJson
                else -> JSONArray()
            }
            val agentPresetIds = mutableSetOf<String>()
            fun optPresetTriState(descriptor: JSONObject, key: String): Boolean? {
                fun read(source: JSONObject?): Boolean? {
                    if (source == null || !source.has(key) || source.isNull(key)) return null
                    return runCatching { source.getBoolean(key) }.getOrNull()
                }
                return read(descriptor) ?: read(descriptor.optJSONObject("tools"))
            }
            fun normalizePresetId(raw: String, fallbackIndex: Int): String {
                var candidate = raw.lowercase().replace(Regex("[^a-z0-9._-]+"), "-")
                    .trim('.', '-', '_').take(64).trim('.', '-', '_')
                if (candidate.length < 2) candidate = "preset$fallbackIndex"
                if (!candidate.first().isLetterOrDigit()) candidate = ("p$candidate").take(64)
                return candidate
            }
            val agentPresets = ArrayList<AgentPresetContribution>()
            val presetLimit = minOf(agentPresetJson.length(), MAX_AGENT_PRESETS)
            for (index in 0 until presetLimit) {
                val descriptor = agentPresetJson.optJSONObject(index) ?: continue
                val declaredId = descriptor.optString("id").trim()
                val declaredName = descriptor.optString("name").trim().takeIf { it.isNotEmpty() }
                    ?: descriptor.optString("title").trim().takeIf { it.isNotEmpty() }
                    ?: declaredId.ifEmpty { "preset$index" }
                val baseId = normalizePresetId(declaredId.ifEmpty { declaredName }, index)
                var id = baseId
                var suffix = 2
                while (!agentPresetIds.add(id)) {
                    val suffixText = "-$suffix"
                    id = baseId.take(64 - suffixText.length).trimEnd('.', '-', '_') + suffixText
                    suffix += 1
                }
                val name = declaredName.take(64).ifBlank { id }
                val description = descriptor.optString("description").trim().take(512)
                val rawOrder = descriptor.opt("order")
                val order = when (rawOrder) {
                    is Number -> rawOrder.toDouble().takeIf { it.isFinite() }?.toInt()
                    is String -> rawOrder.trim().toDoubleOrNull()?.takeIf { it.isFinite() }?.toInt()
                    else -> null
                }?.coerceIn(0, 10_000) ?: 100
                val persona = descriptor.opt("persona")
                val personaObject = persona as? JSONObject
                val personaText = when (persona) {
                    is String -> persona.trim()
                    is JSONObject -> listOf("prefix", "systemPrompt", "prompt", "instructions")
                        .firstNotNullOfOrNull { key -> persona.optString(key).takeIf { it.isNotBlank() } }
                        ?.trim()
                        .orEmpty()
                    else -> ""
                }
                val personaSuffix = personaObject?.optString("suffix").orEmpty().trim()
                val personaComplete = personaObject?.optBoolean("complete", false) == true ||
                    descriptor.optBoolean("complete", false)
                val explicitSystemPrompt = listOf("systemPrompt", "fullSystemPrompt")
                    .firstNotNullOfOrNull { key -> descriptor.optString(key).trim().takeIf { it.isNotBlank() } }
                // systemPrompt/fullSystemPrompt 是完整系统提示词覆盖；persona 默认只覆盖 persona_prefix / persona_suffix
                // 两个命名段（对齐 DSH @deepseek-ai/dsh-persona），只有 persona.complete=true 才完整覆盖。
                val systemPrompt = explicitSystemPrompt
                    ?: personaText.takeIf { personaComplete }.orEmpty()
                if (systemPrompt.length > AgentPresetContribution.MAX_SYSTEM_PROMPT_LENGTH) {
                    throw IllegalArgumentException("ETAP_AGENT_PRESET_SYSTEM_PROMPT_TOO_LONG")
                }
                val promptOverrides = LinkedHashMap<String, String>()
                val rawOverrides = descriptor.opt("promptOverrides")
                if (rawOverrides != null && rawOverrides != JSONObject.NULL) {
                    require(rawOverrides is JSONObject) { "ETAP_AGENT_PRESET_PROMPT_OVERRIDES_INVALID" }
                    require(rawOverrides.length() <= AgentPresetContribution.MAX_PROMPT_OVERRIDES) {
                        "ETAP_AGENT_PRESET_PROMPT_OVERRIDES_INVALID"
                    }
                    for (rawKey in rawOverrides.keys()) {
                        val segment = AgentPromptSegmentIds.resolve(rawKey)
                        require(segment != null) { "ETAP_AGENT_PRESET_PROMPT_SEGMENT_INVALID" }
                        require(segment !in promptOverrides) { "ETAP_AGENT_PRESET_PROMPT_SEGMENT_DUPLICATE" }
                        val value = rawOverrides.opt(rawKey)
                        require(value is String) { "ETAP_AGENT_PRESET_PROMPT_OVERRIDE_TEXT_INVALID" }
                        require(value.length <= AgentPresetContribution.MAX_SYSTEM_PROMPT_LENGTH) {
                            "ETAP_AGENT_PRESET_PROMPT_OVERRIDE_TEXT_INVALID"
                        }
                        require(segment != AgentPromptSegmentIds.ALL || value.isNotBlank()) {
                            "ETAP_AGENT_PRESET_PROMPT_OVERRIDE_TEXT_INVALID"
                        }
                        promptOverrides[segment] = value
                    }
                }
                if (explicitSystemPrompt == null && !personaComplete) {
                    if (personaText.isNotBlank() && AgentPromptSegmentIds.PERSONA_PREFIX !in promptOverrides) {
                        promptOverrides[AgentPromptSegmentIds.PERSONA_PREFIX] =
                            personaText.take(AgentPresetContribution.MAX_SYSTEM_PROMPT_LENGTH)
                    }
                    if (personaSuffix.isNotBlank() && AgentPromptSegmentIds.PERSONA_SUFFIX !in promptOverrides) {
                        promptOverrides[AgentPromptSegmentIds.PERSONA_SUFFIX] =
                            personaSuffix.take(AgentPresetContribution.MAX_SYSTEM_PROMPT_LENGTH)
                    }
                }
                val promptGuidance = listOf(
                    "promptGuidance", "prompt", "guidance", "instructions", "prefix",
                ).firstNotNullOfOrNull { key ->
                    descriptor.optString(key).takeIf { it.isNotBlank() }
                }.orEmpty().take(MAX_PROMPT_TEXT_LENGTH)
                agentPresets += AgentPresetContribution(
                    id = id,
                    name = name,
                    description = description,
                    order = order,
                    terminalTools = optPresetTriState(descriptor, "terminalTools"),
                    browserTools = optPresetTriState(descriptor, "browserTools"),
                    deviceDirectTools = optPresetTriState(descriptor, "deviceDirectTools"),
                    deviceSensitiveReadTools = optPresetTriState(descriptor, "deviceSensitiveReadTools"),
                    deviceSensitiveActionTools = optPresetTriState(descriptor, "deviceSensitiveActionTools"),
                    subagentTools = optPresetTriState(descriptor, "subagentTools"),
                    promptGuidance = promptGuidance,
                    systemPrompt = systemPrompt,
                    promptOverrides = promptOverrides,
                )
            }
            val agentControlJson = packageJson.optJSONArray("agentControls") ?: org.json.JSONArray()
            require(!packageJson.has("agentControls") || packageJson.optJSONArray("agentControls") != null) {
                "ETAP_AGENT_CONTROLS_PAYLOAD_INVALID"
            }
            require(agentControlJson.length() <= MAX_AGENT_CONTROLS &&
                (PluginCapability.AGENT_CONTROLS in manifest.capabilities || agentControlJson.length() == 0)
            ) { "ETAP_AGENT_CONTROL_COUNT_INVALID" }
            val agentControlIds = mutableSetOf<String>()
            val agentControls = (0 until agentControlJson.length()).map { index ->
                val descriptor = agentControlJson.getJSONObject(index)
                requireKeys(
                    descriptor,
                    setOf("id", "title", "description", "order", "promptGuidance", "disableReasoning", "disableSubagent", "compactInstructions", "goalMode"),
                    setOf("id", "title", "description"),
                )
                val id = descriptor.getString("id")
                val title = descriptor.getString("title")
                val description = descriptor.getString("description")
                val order = descriptor.optInt("order", 100)
                val promptGuidance = descriptor.optString("promptGuidance", "")
                val disableReasoning = descriptor.optBoolean("disableReasoning", false)
                val disableSubagent = descriptor.optBoolean("disableSubagent", false)
                val compactInstructions = descriptor.optBoolean("compactInstructions", false)
                val goalMode = descriptor.optBoolean("goalMode", false)
                require(PAYLOAD_ID.matches(id) && agentControlIds.add(id)) { "ETAP_AGENT_CONTROL_ID_INVALID" }
                require(title.isNotBlank() && title.length <= 64) { "ETAP_AGENT_CONTROL_TITLE_INVALID" }
                require(description.isNotBlank() && description.length <= 512) { "ETAP_AGENT_CONTROL_DESCRIPTION_INVALID" }
                require(order in 0..10_000) { "ETAP_AGENT_CONTROL_ORDER_INVALID" }
                require(promptGuidance.length <= MAX_PROMPT_TEXT_LENGTH) { "ETAP_AGENT_CONTROL_GUIDANCE_INVALID" }
                AgentControlContribution(
                    id = id,
                    title = title,
                    description = description,
                    order = order,
                    promptGuidance = promptGuidance,
                    disableReasoning = disableReasoning,
                    disableSubagent = disableSubagent,
                    compactInstructions = compactInstructions,
                    goalMode = goalMode,
                )
            }
            require((PluginCapability.AGENT_CONTROLS in manifest.capabilities) == agentControls.isNotEmpty()) {
                "ETAP_AGENT_CONTROL_CAPABILITY_MISMATCH"
            }
            val promptIds = mutableSetOf<String>()
            val promptSegments = (0 until promptJson.length()).map { index ->
                val descriptor = promptJson.getJSONObject(index)
                requireKeys(
                    descriptor,
                    setOf("id", "text", "priority", "roleplayOnly", "realTasksOnly", "section", "order", "complete"),
                    setOf("id", "text"),
                )
                val id = descriptor.getString("id")
                val text = descriptor.getString("text")
                require(PAYLOAD_ID.matches(id) && promptIds.add(id)) { "ETAP_PROMPT_ID_INVALID" }
                require(text.isNotBlank() && text.length <= MAX_PROMPT_TEXT_LENGTH) { "ETAP_PROMPT_TEXT_INVALID" }
                val roleplayOnly = descriptor.optBoolean("roleplayOnly", false)
                val realTasksOnly = descriptor.optBoolean("realTasksOnly", false)
                require(!(roleplayOnly && realTasksOnly)) { "ETAP_PROMPT_MODE_INVALID" }
                val priority = descriptor.optInt("priority", 100)
                require(priority in 0..10_000) { "ETAP_PROMPT_PRIORITY_INVALID" }
                val rawSection = descriptor.optString("section").trim().takeIf { it.isNotEmpty() }
                val section = rawSection?.let { AgentPromptSegmentIds.resolve(it) }
                require(rawSection == null || section != null) { "ETAP_PROMPT_SECTION_INVALID" }
                val order = descriptor.optInt("order", priority)
                require(section == null || order in -100_000..100_000) { "ETAP_PROMPT_ORDER_INVALID" }
                val complete = descriptor.optBoolean("complete", false)
                PromptSegment(id, text, priority, roleplayOnly, realTasksOnly, section, order, complete)
            }
            val mcpJson = packageJson.optJSONArray("mcpServers") ?: org.json.JSONArray()
            require(
                if (PluginCapability.MCP in manifest.capabilities && PluginCapability.NETWORK in manifest.capabilities) {
                    mcpJson.length() in 1..MAX_MCP_SERVERS
                } else mcpJson.length() == 0,
            ) { "ETAP_MCP_COUNT_INVALID" }
            val mcpIds = mutableSetOf<String>()
            val mcpNames = mutableSetOf<String>()
            val mcpServers = (0 until mcpJson.length()).map { index ->
                val descriptor = mcpJson.getJSONObject(index)
                requireKeys(descriptor, setOf("id", "name", "url"), setOf("id", "name", "url"))
                require(descriptor.opt("id") is String && descriptor.opt("name") is String &&
                    descriptor.opt("url") is String
                ) { "ETAP_MCP_PAYLOAD_INVALID" }
                val id = descriptor.getString("id")
                val name = descriptor.getString("name")
                val url = descriptor.getString("url")
                require(PAYLOAD_ID.matches(id) && mcpIds.add(id)) { "ETAP_MCP_ID_INVALID" }
                require(name.isNotBlank() && name.length <= MAX_MCP_TEXT_LENGTH && mcpNames.add(name)) {
                    "ETAP_MCP_NAME_INVALID"
                }
                require(isSafeMcpHttpUrl(url)) { "ETAP_MCP_URL_INVALID" }
                McpServerContribution(
                    id,
                    JSONObject().put("id", id).put("name", name).put("url", url)
                        .put("transport", "http").put("enabled", true).put("protocolMode", "auto")
                        .put("authorizationType", "none"),
                )
            }
            val pagesJson = packageJson.optJSONArray("uiPages") ?: org.json.JSONArray()
            val marketSourcesJson = packageJson.optJSONArray("marketSources") ?: org.json.JSONArray()
            require(!packageJson.has("marketSources") || packageJson.optJSONArray("marketSources") != null) {
                "ETAP_MARKET_SOURCES_INVALID"
            }
            val browserUiJson = packageJson.optJSONArray("browserUi") ?: org.json.JSONArray()
            val featuresJson = packageJson.optJSONArray("features") ?: org.json.JSONArray()
            val composerMenuJson = packageJson.optJSONArray("composerMenu") ?: org.json.JSONArray()
            require(!packageJson.has("composerMenu") || packageJson.optJSONArray("composerMenu") != null) {
                "ETAP_COMPOSER_MENU_PAYLOAD_INVALID"
            }
            val chatSlotsJson = packageJson.optJSONArray("chatSlots") ?: org.json.JSONArray()
            val chatSuggestionsJson = packageJson.optJSONArray("chatSuggestions") ?: org.json.JSONArray()
            require(!packageJson.has("chatSuggestions") || packageJson.optJSONArray("chatSuggestions") != null) {
                "ETAP_CHAT_SUGGESTIONS_PAYLOAD_INVALID"
            }
            val webRoutesJson = packageJson.optJSONArray("webRoutes") ?: org.json.JSONArray()
            require(!packageJson.has("webRoutes") || packageJson.optJSONArray("webRoutes") != null) {
                "ETAP_WEB_ROUTES_PAYLOAD_INVALID"
            }
            val themesJson = packageJson.optJSONArray("themes") ?: org.json.JSONArray()
            val animationsJson = packageJson.optJSONArray("startupAnimations") ?: org.json.JSONArray()
            require(!packageJson.has("themes") || packageJson.optJSONArray("themes") != null) { "ETAP_THEME_PAYLOAD_INVALID" }
            require(!packageJson.has("startupAnimations") || packageJson.optJSONArray("startupAnimations") != null) { "ETAP_STARTUP_ANIMATION_INVALID" }
            require(!packageJson.has("browserUi") || packageJson.optJSONArray("browserUi") != null) {
                "ETAP_BROWSER_UI_PAYLOAD_INVALID"
            }
            require(!packageJson.has("chatSlots") || packageJson.optJSONArray("chatSlots") != null) {
                "ETAP_CHAT_SLOTS_PAYLOAD_INVALID"
            }
            require(
                if (PluginCapability.UI in manifest.capabilities) {
                    pagesJson.length() in 1..MAX_UI_PAGES || featuresJson.length() in 1..MAX_FEATURES || composerMenuJson.length() in 1..MAX_COMPOSER_MENU || browserUiJson.length() in 1..8 || chatSlotsJson.length() in 1..MAX_CHAT_SLOTS || chatSuggestionsJson.length() in 1..MAX_CHAT_SUGGESTIONS || webRoutesJson.length() in 1..MAX_WEB_ROUTES || themesJson.length() in 1..8 || animationsJson.length() in 1..8 || marketSourcesJson.length() in 1..MAX_MARKET_SOURCES
                } else pagesJson.length() == 0 && featuresJson.length() == 0 && composerMenuJson.length() == 0 && browserUiJson.length() == 0 && chatSlotsJson.length() == 0 && chatSuggestionsJson.length() == 0 && webRoutesJson.length() == 0 && themesJson.length() == 0 && animationsJson.length() == 0 && marketSourcesJson.length() == 0,
            ) { "ETAP_UI_PAYLOAD_INVALID" }
            require(pagesJson.length() <= MAX_UI_PAGES && featuresJson.length() <= MAX_FEATURES && composerMenuJson.length() <= MAX_COMPOSER_MENU && chatSlotsJson.length() <= MAX_CHAT_SLOTS && chatSuggestionsJson.length() <= MAX_CHAT_SUGGESTIONS) {
                "ETAP_UI_COUNT_INVALID"
            }
            require(webRoutesJson.length() <= MAX_WEB_ROUTES &&
                (PluginCapability.UI in manifest.capabilities || webRoutesJson.length() == 0)
            ) { "ETAP_WEB_ROUTES_COUNT_INVALID" }
            require(
                if (PluginCapability.UI in manifest.capabilities) browserUiJson.length() <= 8
                else browserUiJson.length() == 0,
            ) { "ETAP_BROWSER_UI_PAYLOAD_INVALID" }
            require(themesJson.length() <= 8 && animationsJson.length() <= 8) { "ETAP_UI_COUNT_INVALID" }
            require(marketSourcesJson.length() <= MAX_MARKET_SOURCES) { "ETAP_MARKET_SOURCES_INVALID" }
            val marketSourceIds = mutableSetOf<String>()
            val marketSources = (0 until marketSourcesJson.length()).map { index ->
                val item = marketSourcesJson.optJSONObject(index) ?: error("ETAP_MARKET_SOURCES_INVALID")
                requireKeys(item, setOf("id", "title", "summary", "url"), setOf("id", "title", "url"))
                val id = item.optString("id")
                val title = item.optString("title")
                val url = item.optString("url")
                val summary = item.optString("summary")
                require(PAYLOAD_ID.matches(id) && marketSourceIds.add(id)) { "ETAP_MARKET_SOURCE_ID_INVALID" }
                require(title.isNotBlank() && title.length <= MAX_UI_TEXT_LENGTH && summary.length <= MAX_UI_TEXT_LENGTH) {
                    "ETAP_MARKET_SOURCE_INVALID"
                }
                require(url.length <= 2048 && isEtapRegistrySourceReference("remote", url)) { "ETAP_MARKET_SOURCE_URL_INVALID" }
                MarketSourceContribution(id, title, summary, url)
            }
            val webRouteIds = mutableSetOf<String>()
            val webRouteKeys = mutableSetOf<String>()
            val webRoutes = (0 until webRoutesJson.length()).map { index ->
                val item = webRoutesJson.getJSONObject(index)
                requireKeys(item, setOf("id", "method", "path", "script"), setOf("id", "method", "path", "script"))
                val id = item.getString("id")
                require(PAYLOAD_ID.matches(id) && webRouteIds.add(id)) { "ETAP_WEB_ROUTE_ID_INVALID" }
                val method = item.getString("method").trim().uppercase()
                require(method in WebRouteContribution.METHODS) { "ETAP_WEB_ROUTE_METHOD_INVALID" }
                val path = item.getString("path").trim().trim('/').also { normalized ->
                    require(
                        normalized.isNotEmpty() &&
                            WebRouteContribution.PATH_PATTERN.matches(normalized) &&
                            !normalized.contains("..") && !normalized.contains("//"),
                    ) { "ETAP_WEB_ROUTE_PATH_INVALID" }
                }
                require(webRouteKeys.add("$method/$path")) { "ETAP_WEB_ROUTE_DUPLICATE" }
                val scriptPath = item.getString("script")
                require(SCRIPT_PATH.matches(scriptPath) && usedScripts.add(scriptPath) && usedEntries.add(scriptPath)) {
                    "ETAP_WEB_ROUTE_SCRIPT_INVALID"
                }
                val scriptEntry = requireNotNull(entries[scriptPath]) { "ETAP_WEB_ROUTE_SCRIPT_INVALID" }
                val script = decodeUtf8(readBounded(zip.getInputStream(scriptEntry), scriptLimit, expanded))
                    .also { require(it.isNotBlank()) { "ETAP_WEB_ROUTE_SCRIPT_INVALID" } }
                EtapWebRouteDefinition(id = id, method = method, path = path, script = script)
            }
            val themeIds = mutableSetOf<String>()
            val themes = (0 until themesJson.length()).map { index ->
                val item = themesJson.getJSONObject(index)
                requireKeys(item, setOf("id", "label", "light", "dark", "backgroundImage", "backgroundAlpha"), setOf("id", "label", "light", "dark"))
                val id = item.getString("id")
                val label = item.getString("label")
                require(PAYLOAD_ID.matches(id) && themeIds.add(id) && label.isNotBlank() && label.length <= 80) { "ETAP_THEME_INVALID" }
                fun colors(key: String): Map<String, Long> {
                    val json = item.getJSONObject(key)
                    val allowed = setOf(
                        "primary", "onPrimary", "primaryVariant", "onPrimaryVariant", "primaryContainer", "onPrimaryContainer",
                        "secondary", "onSecondary", "secondaryVariant", "onSecondaryVariant", "secondaryContainer", "onSecondaryContainer",
                        "tertiaryContainer", "onTertiaryContainer", "background", "onBackground", "onBackgroundVariant",
                        "surface", "onSurface", "surfaceVariant", "onSurfaceSecondary", "onSurfaceVariantSummary",
                        "surfaceContainer", "onSurfaceContainer", "surfaceContainerHigh", "onSurfaceContainerHigh",
                        "surfaceContainerHighest", "onSurfaceContainerHighest", "error", "onError", "errorContainer",
                        "onErrorContainer", "outline", "dividerLine", "disabledPrimary", "disabledOnPrimary",
                    )
                    require(json.length() in 1..allowed.size && json.keys().asSequence().all { it in allowed }) { "ETAP_THEME_COLORS_INVALID" }
                    return json.keys().asSequence().associateWith { token ->
                        val raw = json.opt(token)
                        require(raw is String && Regex("^#[0-9A-Fa-f]{6}([0-9A-Fa-f]{2})?$").matches(raw)) { "ETAP_THEME_COLOR_INVALID" }
                        raw.substring(1).toLong(16) or if (raw.length == 7) 0xFF000000L else 0L
                    }
                }
                val backgroundImagePath = item.optString("backgroundImage").takeIf(String::isNotBlank)
                require(backgroundImagePath == null || backgroundImagePath.startsWith("assets/theme/") ||
                    backgroundImagePath.startsWith("assets/startup/")) {
                    "ETAP_THEME_ASSET_PATH_INVALID"
                }
                val backgroundImage = backgroundImagePath?.let { path ->
                    require(THEME_ASSET_PATH.matches(path)) { "ETAP_THEME_ASSET_PATH_INVALID" }
                    usedEntries += path
                    themeAssets[path] ?: error("ETAP_THEME_ASSET_MISSING")
                }
                val backgroundAlpha = item.optDouble("backgroundAlpha", 0.55).toFloat()
                require(backgroundAlpha.isFinite() && backgroundAlpha in 0.05f..1f) { "ETAP_THEME_BACKGROUND_ALPHA_INVALID" }
                EtapThemeContribution(id, label, colors("light"), colors("dark"), backgroundImage, backgroundAlpha)
            }
            val animationIds = mutableSetOf<String>()
            val startupAnimations = (0 until animationsJson.length()).map { index ->
                val item = animationsJson.getJSONObject(index)
                requireKeys(item, setOf("id", "label", "text", "backgroundColor", "foregroundColor", "durationMs", "fadeInMs", "scaleFrom", "frames", "frameDurationMs"), setOf("id", "label", "text", "backgroundColor", "foregroundColor", "durationMs", "fadeInMs", "scaleFrom"))
                val id = item.getString("id")
                val label = item.getString("label")
                val text = item.getString("text")
                val duration = item.optInt("durationMs", -1)
                val fade = item.optInt("fadeInMs", -1)
                val scale = item.optDouble("scaleFrom", Double.NaN).toFloat()
                fun color(key: String): Long {
                    val raw = item.opt(key)
                    require(raw is String && Regex("^#[0-9A-Fa-f]{6}([0-9A-Fa-f]{2})?$").matches(raw)) { "ETAP_STARTUP_ANIMATION_COLOR_INVALID" }
                    return raw.substring(1).toLong(16) or if (raw.length == 7) 0xFF000000L else 0L
                }
                require(PAYLOAD_ID.matches(id) && animationIds.add(id) && label.isNotBlank() && label.length <= 80 && text.isNotBlank() && text.length <= 120 && duration in 500..8000 && fade in 100..duration && scale.isFinite() && scale in 0.5f..1f) { "ETAP_STARTUP_ANIMATION_INVALID" }
                val framePaths = item.optJSONArray("frames")?.let { frames ->
                    require(frames.length() in 1..12) { "ETAP_STARTUP_ANIMATION_FRAMES_INVALID" }
                    (0 until frames.length()).map { frameIndex ->
                        val path = frames.opt(frameIndex) as? String ?: error("ETAP_STARTUP_ANIMATION_FRAMES_INVALID")
                        require(path.startsWith("assets/startup/") && THEME_ASSET_PATH.matches(path)) {
                            "ETAP_STARTUP_ANIMATION_FRAME_PATH_INVALID"
                        }
                        usedEntries += path
                        path
                    }.also { paths ->
                        require(paths.distinct().size == paths.size) { "ETAP_STARTUP_ANIMATION_FRAMES_INVALID" }
                        require(paths.all(themeAssets::containsKey)) { "ETAP_THEME_ASSET_MISSING" }
                    }
                }.orEmpty()
                val frameDuration = item.optInt("frameDurationMs", 100)
                require(frameDuration in 40..500) { "ETAP_STARTUP_ANIMATION_FRAMES_INVALID" }
                EtapStartupAnimationContribution(
                    id, label, text, color("backgroundColor"), color("foregroundColor"), duration, fade, scale,
                    framePaths.map { themeAssets.getValue(it) }, frameDuration,
                )
            }
            val declaredFeatureIds = (0 until featuresJson.length()).map { featuresJson.getJSONObject(it).optString("id") }.toSet()
            val browserUiIds = mutableSetOf<String>()
            val browserUi = (0 until browserUiJson.length()).map { index ->
                val descriptor = browserUiJson.getJSONObject(index)
                requireKeys(descriptor, setOf("id", "sections"), setOf("id", "sections"))
                val id = descriptor.getString("id")
                require(PAYLOAD_ID.matches(id) && browserUiIds.add(id)) { "ETAP_BROWSER_UI_ID_INVALID" }
                val sectionsJson = descriptor.getJSONArray("sections")
                require(sectionsJson.length() in 1..8) { "ETAP_BROWSER_UI_SECTION_COUNT_INVALID" }
                val sections = (0 until sectionsJson.length()).map { sectionIndex ->
                    val section = sectionsJson.getJSONObject(sectionIndex)
                    require(section.opt("kind") is String) { "ETAP_BROWSER_UI_SECTION_INVALID" }
                    val key = section.optString("key", "section.$sectionIndex")
                    require(PAYLOAD_ID.matches(key)) { "ETAP_BROWSER_UI_SECTION_KEY_INVALID" }
                    when (section.optString("kind")) {
                        "text" -> {
                            requireKeys(section, setOf("kind", "key", "text"), setOf("kind", "text"))
                            require(section.opt("text") is String && section.getString("text").isNotBlank() &&
                                section.getString("text").length <= 200) { "ETAP_BROWSER_UI_TEXT_INVALID" }
                            JSONObject().put("kind", "text").put("key", key).put("text", section.getString("text"))
                        }
                        "list" -> {
                            requireKeys(section, setOf("kind", "key", "items"), setOf("kind", "items"))
                            val items = section.getJSONArray("items")
                            require(items.length() in 1..8 && (0 until items.length()).all { itemIndex ->
                                items.opt(itemIndex) is String && items.getString(itemIndex).isNotBlank() && items.getString(itemIndex).length <= 200
                            }) { "ETAP_BROWSER_UI_LIST_INVALID" }
                            JSONObject().put("kind", "list").put("key", key).put("items", org.json.JSONArray(items.toString()))
                        }
                        "button" -> {
                            requireKeys(section, setOf("kind", "key", "label", "feature"), setOf("kind", "label", "feature"))
                            val feature = section.getString("feature")
                            require(declaredFeatureIds.contains(feature)) { "ETAP_BROWSER_UI_FEATURE_REFERENCE_INVALID" }
                            val label = section.getString("label")
                            require(label.isNotBlank() && label.length <= 80) { "ETAP_BROWSER_UI_BUTTON_INVALID" }
                            JSONObject().put("kind", "button").put("key", key).put("label", label).put("feature", feature)
                        }
                        else -> error("ETAP_BROWSER_UI_SECTION_KIND_INVALID")
                    }
                }
                runCatching { BrowserUiContribution(id, sections) }
                    .getOrElse { error("ETAP_BROWSER_UI_INVALID") }
            }
            val featureIds = mutableSetOf<String>()
            val features = (0 until featuresJson.length()).map { index ->
                val descriptor = featuresJson.getJSONObject(index)
                requireKeys(descriptor, setOf("id", "title", "description", "response"), setOf("id", "title", "response"))
                val id = descriptor.getString("id")
                require(PAYLOAD_ID.matches(id) && featureIds.add(id)) { "ETAP_FEATURE_ID_INVALID" }
                val title = descriptor.getString("title")
                val description = descriptor.optString("description")
                val response = descriptor.getString("response")
                require(title.isNotBlank() && title.length <= MAX_UI_TEXT_LENGTH) { "ETAP_FEATURE_TITLE_INVALID" }
                require(description.length <= MAX_UI_TEXT_LENGTH) { "ETAP_FEATURE_DESCRIPTION_INVALID" }
                require(response.isNotBlank() && response.length <= MAX_FEATURE_RESPONSE_LENGTH) {
                    "ETAP_FEATURE_RESPONSE_INVALID"
                }
                EtapStaticFeatureDefinition(id, title, description, response)
            }
            val composerMenuIds = mutableSetOf<String>()
            val composerMenu = (0 until composerMenuJson.length()).map { index ->
                val descriptor = composerMenuJson.getJSONObject(index)
                requireKeys(
                    descriptor,
                    setOf("id", "section", "title", "summary", "icon", "featureId", "order"),
                    setOf("id", "section", "title", "featureId"),
                )
                val id = descriptor.getString("id")
                require(PAYLOAD_ID.matches(id) && composerMenuIds.add(id)) { "ETAP_COMPOSER_MENU_ID_INVALID" }
                val section = ComposerMenuContribution.Section.fromKey(descriptor.getString("section"))
                    ?: error("ETAP_COMPOSER_MENU_SECTION_INVALID")
                val title = descriptor.getString("title")
                require(title.isNotBlank() && title.length <= MAX_UI_TEXT_LENGTH) { "ETAP_COMPOSER_MENU_TITLE_INVALID" }
                val summary = descriptor.optString("summary")
                require(summary.length <= MAX_UI_TEXT_LENGTH) { "ETAP_COMPOSER_MENU_SUMMARY_INVALID" }
                val icon = descriptor.optString("icon", "extension")
                require(icon.isNotBlank() && icon.length <= 32) { "ETAP_COMPOSER_MENU_ICON_INVALID" }
                val featureId = descriptor.getString("featureId")
                require(featureId in featureIds) { "ETAP_COMPOSER_MENU_FEATURE_INVALID" }
                val order = if (descriptor.has("order")) {
                    require(descriptor.opt("order") is Number) { "ETAP_COMPOSER_MENU_ORDER_INVALID" }
                    descriptor.getInt("order")
                } else 100
                require(order in 0..10000) { "ETAP_COMPOSER_MENU_ORDER_INVALID" }
                ComposerMenuContribution(id, section, title, summary, icon, featureId, order)
            }
            val chatSlotIds = mutableSetOf<String>()
            val chatSlots = (0 until chatSlotsJson.length()).map { index ->
                val item = chatSlotsJson.getJSONObject(index)
                requireKeys(
                    item,
                    setOf("id", "slot", "priority", "exclusive", "nodes", "messageRole", "messageId"),
                    setOf("id", "slot", "nodes"),
                )
                val id = item.getString("id")
                require(PAYLOAD_ID.matches(id) && chatSlotIds.add(id)) { "ETAP_CHAT_SLOT_ID_INVALID" }
                val slotId = item.getString("slot")
                require(EtaUiSlots.find(slotId) != null) { "ETAP_CHAT_SLOT_UNKNOWN" }
                val priority = if (item.has("priority")) {
                    require(item.opt("priority") is Number) { "ETAP_CHAT_SLOT_PRIORITY_INVALID" }
                    item.getInt("priority")
                } else 0
                val exclusive = if (item.has("exclusive")) {
                    require(item.opt("exclusive") is Boolean) { "ETAP_CHAT_SLOT_EXCLUSIVE_INVALID" }
                    item.getBoolean("exclusive")
                } else false
                val nodesJson = item.optJSONArray("nodes")
                    ?: error("ETAP_CHAT_SLOT_NODES_INVALID")
                val nodes = parseChatSlotNodes(nodesJson, featureIds, depth = 1, counter = intArrayOf(0))
                val messageRole = if (item.has("messageRole")) {
                    require(item.opt("messageRole") is String) { "ETAP_CHAT_SLOT_MESSAGE_ROLE_INVALID" }
                    item.getString("messageRole")
                } else null
                val messageId = if (item.has("messageId")) {
                    require(item.opt("messageId") is String) { "ETAP_CHAT_SLOT_MESSAGE_ID_INVALID" }
                    item.getString("messageId")
                } else null
                require(messageRole == null || messageRole in setOf("any", "user", "assistant", "system")) {
                    "ETAP_CHAT_SLOT_MESSAGE_ROLE_INVALID"
                }
                require(messageId == null || (messageId.length in 1..200 && messageId.none { it.code < 0x20 })) {
                    "ETAP_CHAT_SLOT_MESSAGE_ID_INVALID"
                }
                try {
                    val kernelContribution = EtaUiSlotContribution(id, slotId, priority, exclusive, nodes)
                    EtaUiSlotValidator.validate(kernelContribution)
                    ChatSlotContribution(id, slotId, priority, exclusive, nodes, messageRole, messageId)
                } catch (failure: EtaUiSlotValidationException) {
                    throw IllegalArgumentException(failure.code, failure)
                }
            }
            val chatSuggestionIds = mutableSetOf<String>()
            val chatSuggestions = (0 until chatSuggestionsJson.length()).map { index ->
                val item = chatSuggestionsJson.getJSONObject(index)
                requireKeys(item, setOf("id", "title", "prompt", "icon", "priority"), setOf("id", "title", "prompt"))
                val id = item.getString("id")
                require(ChatSuggestionContribution.ID_PATTERN.matches(id) && chatSuggestionIds.add(id)) {
                    "ETAP_CHAT_SUGGESTION_ID_INVALID"
                }
                val title = item.optString("title", "").trim()
                val prompt = item.optString("prompt", "").trim()
                val icon = item.optString("icon", "sparkles").trim().lowercase()
                val priority = if (item.has("priority")) {
                    require(item.opt("priority") is Number) { "ETAP_CHAT_SUGGESTION_PRIORITY_INVALID" }
                    item.getInt("priority")
                } else 0
                require(title.isNotEmpty() && title.length <= 48 && title.none { it.isISOControl() }) {
                    "ETAP_CHAT_SUGGESTION_TITLE_INVALID"
                }
                require(prompt.isNotEmpty() && prompt.length <= 2000) { "ETAP_CHAT_SUGGESTION_PROMPT_INVALID" }
                try {
                    ChatSuggestionContribution(id, title, prompt, icon, priority)
                } catch (failure: IllegalArgumentException) {
                    throw IllegalArgumentException(failure.message ?: "ETAP_CHAT_SUGGESTION_INVALID", failure)
                }
            }
            val pageIds = mutableSetOf<String>()
            val pages = (0 until pagesJson.length()).map { index ->
                val descriptor = pagesJson.getJSONObject(index)
                requireKeys(
                    descriptor,
                    setOf("id", "title", "spec", "kind", "entry", "placements", "summary", "icon"),
                    setOf("id", "title"),
                )
                val id = descriptor.getString("id")
                require(PAYLOAD_ID.matches(id) && pageIds.add(id)) { "ETAP_UI_PAGE_ID_INVALID" }
                val title = descriptor.getString("title")
                require(title.isNotBlank() && title.length <= MAX_UI_TEXT_LENGTH) { "ETAP_UI_PAGE_TITLE_INVALID" }
                val summary = descriptor.optString("summary")
                require(summary.length <= MAX_UI_TEXT_LENGTH) { "ETAP_UI_PAGE_SUMMARY_INVALID" }
                val icon = descriptor.optString("icon").takeIf { it.isNotBlank() }
                val pageKind = descriptor.optString("kind", UiPageContribution.KIND_NATIVE)
                require(pageKind == UiPageContribution.KIND_NATIVE || pageKind == UiPageContribution.KIND_WEB) {
                    "ETAP_UI_PAGE_KIND_INVALID"
                }
                val placements = if (descriptor.has("placements")) {
                    val array = descriptor.optJSONArray("placements") ?: error("ETAP_UI_PAGE_PLACEMENT_INVALID")
                    require(array.length() in 1..UiPageContribution.ALL_PLACEMENTS.size) { "ETAP_UI_PAGE_PLACEMENT_INVALID" }
                    (0 until array.length()).map { placementIndex ->
                        val value = array.opt(placementIndex) as? String ?: error("ETAP_UI_PAGE_PLACEMENT_INVALID")
                        require(value in UiPageContribution.ALL_PLACEMENTS) { "ETAP_UI_PAGE_PLACEMENT_INVALID" }
                        value
                    }.toSet().also { require(it.size == array.length()) { "ETAP_UI_PAGE_PLACEMENT_INVALID" } }
                } else {
                    UiPageContribution.DEFAULT_PLACEMENTS
                }
                var webHtml: String? = null
                val spec: JSONObject
                if (pageKind == UiPageContribution.KIND_WEB) {
                    require(!descriptor.has("spec")) { "ETAP_UI_WEB_SPEC_FORBIDDEN" }
                    val entry = descriptor.opt("entry") as? String ?: error("ETAP_UI_WEB_ENTRY_INVALID")
                    require(entry.length <= 256 && RESOURCE_FILE_PATH.matches(entry) &&
                        entry.lowercase().endsWith(".html")
                    ) { "ETAP_UI_WEB_ENTRY_INVALID" }
                    val html = resources[entry] ?: error("ETAP_UI_WEB_ENTRY_MISSING")
                    require(html.isNotBlank() && html.length <= MAX_UI_WEB_HTML_CHARS) { "ETAP_UI_WEB_HTML_INVALID" }
                    webHtml = html
                    spec = JSONObject().put("version", 1).put("sections", org.json.JSONArray())
                } else {
                    require(!descriptor.has("entry")) { "ETAP_UI_PAGE_ENTRY_FORBIDDEN" }
                    spec = descriptor.getJSONObject("spec")
                    requireKeys(spec, setOf("version", "sections", "slotOperations"), setOf("version"))
                    require(spec.getInt("version") == 1) { "ETAP_UI_SCHEMA_VERSION_INVALID" }
                    require(!spec.has("sections") || spec.optJSONArray("sections") != null) { "ETAP_UI_SECTIONS_INVALID" }
                    require(!spec.has("slotOperations") || spec.optJSONArray("slotOperations") != null) {
                        "ETAP_UI_SLOT_OPERATIONS_INVALID"
                    }
                }
                var validatedSections = org.json.JSONArray()
                var validatedOperations = org.json.JSONArray()
                if (pageKind == UiPageContribution.KIND_NATIVE) {
                require(spec.getInt("version") == 1) { "ETAP_UI_SCHEMA_VERSION_INVALID" }
                require(!spec.has("sections") || spec.optJSONArray("sections") != null) { "ETAP_UI_SECTIONS_INVALID" }
                require(!spec.has("slotOperations") || spec.optJSONArray("slotOperations") != null) {
                    "ETAP_UI_SLOT_OPERATIONS_INVALID"
                }
                val sections = spec.optJSONArray("sections") ?: org.json.JSONArray()
                val operationsJson = spec.optJSONArray("slotOperations") ?: org.json.JSONArray()
                require(sections.length() <= MAX_UI_SECTIONS && operationsJson.length() <= MAX_UI_SECTIONS) {
                    "ETAP_UI_SECTION_COUNT_INVALID"
                }
                require(sections.length() + operationsJson.length() in 1..MAX_UI_SECTIONS) {
                    "ETAP_UI_SECTION_COUNT_INVALID"
                }
                val nativeSections = org.json.JSONArray()
                val sectionKeys = mutableSetOf<String>()
                for (sectionIndex in 0 until sections.length()) {
                    val section = sections.getJSONObject(sectionIndex)
                    require(section.opt("kind") is String && (!section.has("key") || section.opt("key") is String)) {
                        "ETAP_UI_SECTION_INVALID"
                    }
                    when (section.optString("kind")) {
                        "text" -> {
                            requireKeys(section, setOf("kind", "key", "text"), setOf("kind", "text"))
                            require(section.opt("text") is String) { "ETAP_UI_TEXT_INVALID" }
                            val text = section.getString("text")
                            require(text.isNotBlank() && text.length <= MAX_UI_TEXT_LENGTH) { "ETAP_UI_TEXT_INVALID" }
                            val key = section.optString("key", "section.$sectionIndex")
                            require(PAYLOAD_ID.matches(key) && sectionKeys.add(key)) { "ETAP_UI_SECTION_KEY_INVALID" }
                            nativeSections.put(JSONObject().put("kind", "text").put("key", key).put("text", text))
                        }
                        "list" -> {
                            requireKeys(section, setOf("kind", "key", "items"), setOf("kind", "items"))
                            val key = section.optString("key", "section.$sectionIndex")
                            require(PAYLOAD_ID.matches(key) && sectionKeys.add(key)) { "ETAP_UI_SECTION_KEY_INVALID" }
                            val items = section.getJSONArray("items")
                            require(items.length() in 1..MAX_LIST_ITEMS) { "ETAP_UI_LIST_COUNT_INVALID" }
                            val validatedItems = org.json.JSONArray()
                            for (itemIndex in 0 until items.length()) {
                                require(items.opt(itemIndex) is String) { "ETAP_UI_LIST_ITEM_INVALID" }
                                val item = items.getString(itemIndex)
                                require(item.isNotBlank() && item.length <= MAX_UI_TEXT_LENGTH) { "ETAP_UI_LIST_ITEM_INVALID" }
                                validatedItems.put(item)
                            }
                            nativeSections.put(JSONObject().put("kind", "list").put("key", key).put("items", validatedItems))
                        }
                        "button" -> {
                            requireKeys(section, setOf("kind", "key", "label", "feature"), setOf("kind", "feature"))
                            val key = section.optString("key", "section.$sectionIndex")
                            require(PAYLOAD_ID.matches(key) && sectionKeys.add(key)) { "ETAP_UI_SECTION_KEY_INVALID" }
                            val featureId = section.getString("feature")
                            require(featureId in featureIds) { "ETAP_UI_FEATURE_REFERENCE_INVALID" }
                            require(!section.has("label") || section.opt("label") is String) {
                                "ETAP_UI_BUTTON_LABEL_INVALID"
                            }
                            val label = section.optString("label")
                            require(label.length <= MAX_UI_TEXT_LENGTH) { "ETAP_UI_BUTTON_LABEL_INVALID" }
                            nativeSections.put(JSONObject().put("kind", "button").put("key", key).put("feature", featureId).apply {
                                if (label.isNotEmpty()) put("label", label)
                            })
                        }
                        else -> error("ETAP_UI_SECTION_KIND_INVALID")
                    }
                }
                val operationKeys = sectionKeys.toMutableSet()
                val liveSectionKeys = sectionKeys.toMutableSet()
                val nativeOperations = org.json.JSONArray()
                for (operationIndex in 0 until operationsJson.length()) {
                    val operation = operationsJson.getJSONObject(operationIndex)
                    require(operation.opt("slotId") is String && operation.opt("operation") is String &&
                        operation.opt("key") is String && operation.opt("text") is String &&
                        (!operation.has("targetKey") || operation.opt("targetKey") is String)
                    ) { "ETAP_UI_SLOT_OPERATION_INVALID" }
                    val slotId = operation.getString("slotId")
                    require(slotId == "page.body") { "ETAP_UI_SLOT_INVALID" }
                    val kind = operation.getString("operation")
                    require(kind in setOf("add", "replace", "wrap")) { "ETAP_UI_SLOT_OPERATION_INVALID" }
                    val allowedOperationKeys = setOf("slotId", "operation", "key", "text", "targetKey")
                    requireKeys(operation, allowedOperationKeys,
                        if (kind == "add") setOf("slotId", "operation", "key", "text")
                        else setOf("slotId", "operation", "key", "text", "targetKey"))
                    val key = operation.getString("key")
                    require(PAYLOAD_ID.matches(key) && operationKeys.add(key) && liveSectionKeys.add(key)) {
                        "ETAP_UI_SLOT_KEY_INVALID"
                    }
                    val targetKey = operation.optString("targetKey")
                    if (kind == "add") {
                        require(!operation.has("targetKey")) { "ETAP_UI_SLOT_TARGET_INVALID" }
                    } else {
                        require(targetKey in liveSectionKeys && targetKey != key) { "ETAP_UI_SLOT_TARGET_INVALID" }
                        liveSectionKeys.remove(targetKey)
                    }
                    val text = operation.optString("text")
                    require(text.isNotBlank() && text.length <= MAX_UI_TEXT_LENGTH) { "ETAP_UI_TEXT_INVALID" }
                    nativeOperations.put(JSONObject().put("slotId", slotId).put("operation", kind)
                        .put("key", key).put("text", text).apply {
                            if (kind != "add") put("targetKey", targetKey)
                        })
                }
                    validatedSections = nativeSections
                    validatedOperations = nativeOperations
                }
                UiPageContribution(
                    id = id,
                    title = title,
                    spec = JSONObject().put("version", 1).put("sections", validatedSections)
                        .put("slotOperations", validatedOperations),
                    icon = icon,
                    kind = pageKind,
                    webHtml = webHtml,
                    placements = placements,
                    summary = summary,
                )
            }
            usedEntries += v8Modules.keys
            usedEntries += resources.keys
            require(usedEntries == entries.keys) { "ETAP_UNREFERENCED_ENTRY" }
            return LoadedEtapPackage(
                manifest = manifest,
                tools = tools,
                skills = skills,
                skillProviders = skillProviders,
                webRoutes = webRoutes,
                sidecarPlugins = sidecarPlugins,
                sidecarTools = sidecarTools,
                promptSegments = promptSegments,
                promptPresets = promptPresets,
                agentPresets = agentPresets,
                agentControls = agentControls,
                uiPages = pages,
                marketSources = marketSources,
                browserUi = browserUi,
                chatSlots = chatSlots,
                chatSuggestions = chatSuggestions,
                middleware = middleware,
                themes = themes,
                startupAnimations = startupAnimations,
                features = features,
                composerMenu = composerMenu,
                mcpServers = mcpServers,
                contextSources = contextSources,
                schedulerTasks = schedulerTasks,
                backgroundEvents = backgroundEvents,
                hooks = hooks,
                workflows = workflows,
                toolReviews = toolReviews,
                providerAdapters = providerAdapters,
                executionEnvironments = executionEnvironments,
                observers = observers,
                browserSessionProviders = browserSessionProviders,
                serviceProviders = serviceProviders,
                runtimeFamilies = runtimeFamilies,
                connectorCatalog = connectorCatalog,
                ttsProviders = ttsProviders,
                webSearchProviders = webSearchProviders,
                webFetchProviders = webFetchProviders,
                asrProviders = asrProviders,
                knowledgeParsers = knowledgeParsers,
                memoryProviders = memoryProviders,
                connectorCatalogProviders = connectorCatalogProviders,
                compactionProviders = compactionProviders,
                multimodalProviders = multimodalProviders,
                executionBackends = executionBackends,
                settingsSchema = settingsSchema,
                v8Modules = v8Modules,
                resources = resources,
            )
        }
    }

    private fun parseConnectorCatalog(
        packageJson: JSONObject,
        manifest: PluginManifest,
    ): List<ConnectorCatalogContribution> {
        if (!packageJson.has("connectorCatalog")) return emptyList()
        val entriesJson = packageJson.optJSONArray("connectorCatalog")
            ?: error("ETAP_CONNECTOR_CATALOG_INVALID")
        val result = parseConnectorCatalogEntries(entriesJson, MAX_CONNECTOR_CATALOG)
        require(result.isEmpty() || PluginCapability.MCP in manifest.capabilities && PluginCapability.NETWORK in manifest.capabilities) {
            "ETAP_CAPABILITY_PAYLOAD_MISMATCH"
        }
        return result
    }

    /** 复用同一套目录字段校验，供静态目录与脚本动态目录共同使用。 */
    internal fun parseConnectorCatalogEntries(
        entriesJson: org.json.JSONArray,
        maxEntries: Int = MAX_CONNECTOR_CATALOG,
    ): List<ConnectorCatalogContribution> {
        require(entriesJson.length() <= maxEntries) { "ETAP_CONNECTOR_CATALOG_COUNT_INVALID" }
        val ids = mutableSetOf<String>()
        val result = (0 until entriesJson.length()).map { index ->
            val item = entriesJson.opt(index) as? JSONObject ?: error("ETAP_CONNECTOR_CATALOG_INVALID")
            val required = setOf("id", "name", "description", "category", "auth")
            val optional = setOf(
                "keywords", "endpoint", "monogram", "color", "domestic", "tokenUrl", "hint", "headersTemplate",
                "keyParam", "command", "environmentTemplate", "optionalEnvironmentTemplate",
                "cookieLoginUrl", "cookieEnvKey", "oauthCallbackPath",
            )
            requireKeys(item, required + optional, required)
            require(item.opt("id") is String && item.opt("name") is String && item.opt("description") is String &&
                item.opt("category") is String && item.opt("auth") is String
            ) { "ETAP_CONNECTOR_CATALOG_INVALID" }
            val id = item.getString("id")
            require(CONNECTOR_CATALOG_ID.matches(id) && ids.add(id)) { "ETAP_CONNECTOR_CATALOG_ID_INVALID" }
            val name = item.getString("name").trim()
            val description = item.getString("description").trim()
            require(name.isNotEmpty() && name.length <= 48 && description.isNotEmpty() && description.length <= 240) {
                "ETAP_CONNECTOR_CATALOG_TEXT_INVALID"
            }
            val category = item.getString("category").trim().lowercase()
            val auth = item.getString("auth").trim().lowercase()
            require(category in CONNECTOR_CATEGORIES && auth in CONNECTOR_AUTHS) { "ETAP_CONNECTOR_CATALOG_KIND_INVALID" }
            val keywordsJson = item.optJSONArray("keywords") ?: org.json.JSONArray()
            require(!item.has("keywords") || item.opt("keywords") is org.json.JSONArray) {
                "ETAP_CONNECTOR_CATALOG_KEYWORDS_INVALID"
            }
            require(keywordsJson.length() <= MAX_CONNECTOR_KEYWORDS) { "ETAP_CONNECTOR_CATALOG_KEYWORDS_INVALID" }
            val keywords = (0 until keywordsJson.length()).map { keywordIndex ->
                require(keywordsJson.opt(keywordIndex) is String) { "ETAP_CONNECTOR_CATALOG_KEYWORDS_INVALID" }
                keywordsJson.getString(keywordIndex).trim().also { keyword ->
                    require(keyword.length in 2..MAX_CONNECTOR_KEYWORD_LENGTH &&
                        keyword.none { it.isISOControl() }
                    ) { "ETAP_CONNECTOR_CATALOG_KEYWORDS_INVALID" }
                }
            }
            require(keywords.distinctBy { it.lowercase(java.util.Locale.ROOT) }.size == keywords.size) {
                "ETAP_CONNECTOR_CATALOG_KEYWORDS_INVALID"
            }
            val endpoint = item.optString("endpoint", "").trim()
            require(endpoint.length <= 512 && (endpoint.isBlank() || endpoint.isValidHttpsUrl())) {
                "ETAP_CONNECTOR_CATALOG_ENDPOINT_INVALID"
            }
            if (auth in setOf("oauth", "bearer", "headers", "url_key", "public")) {
                require(endpoint.isNotBlank()) { "ETAP_CONNECTOR_CATALOG_ENDPOINT_MISSING" }
            }
            val monogramRaw = item.optString("monogram", "").trim()
            require(monogramRaw.length <= 4) { "ETAP_CONNECTOR_CATALOG_MONOGRAM_INVALID" }
            val monogram = monogramRaw.ifBlank { name.take(2).uppercase(java.util.Locale.ROOT) }
            val colorRaw = item.optString("color", "").trim()
            val color = if (colorRaw.isBlank()) {
                0xFF5B6CFFL
            } else {
                require(CONNECTOR_COLOR.matches(colorRaw)) { "ETAP_CONNECTOR_CATALOG_COLOR_INVALID" }
                val hex = colorRaw.substring(1)
                if (hex.length == 6) 0xFF000000L or hex.toLong(16) else hex.toLong(16)
            }
            val domestic = if (!item.has("domestic")) false else {
                item.opt("domestic") as? Boolean ?: error("ETAP_CONNECTOR_CATALOG_DOMESTIC_INVALID")
            }
            val tokenUrl = item.optString("tokenUrl", "").trim()
            require(tokenUrl.length <= 512 && (tokenUrl.isBlank() || tokenUrl.isValidHttpsUrl())) {
                "ETAP_CONNECTOR_CATALOG_TOKEN_URL_INVALID"
            }
            val hint = item.optString("hint", "").trim()
            require(hint.length <= 300) { "ETAP_CONNECTOR_CATALOG_HINT_INVALID" }
            val headersTemplate = item.optString("headersTemplate", "").trim()
            require(headersTemplate.length <= 512) { "ETAP_CONNECTOR_CATALOG_HEADERS_INVALID" }
            if (auth == "headers") require(headersTemplate.isNotBlank()) { "ETAP_CONNECTOR_CATALOG_HEADERS_MISSING" }
            val keyParam = item.optString("keyParam", "key").trim()
            require(CONNECTOR_KEY_PARAM.matches(keyParam)) { "ETAP_CONNECTOR_CATALOG_KEY_PARAM_INVALID" }
            val command = item.optString("command", "").trim()
            require(command.length <= 512 && !command.contains('\n')) { "ETAP_CONNECTOR_CATALOG_COMMAND_INVALID" }
            if (auth == "command") require(command.isNotBlank()) { "ETAP_CONNECTOR_CATALOG_COMMAND_MISSING" }
            val environmentTemplate = item.optString("environmentTemplate", "")
            val optionalEnvironmentTemplate = item.optString("optionalEnvironmentTemplate", "")
            require(environmentTemplate.length <= 1024 && optionalEnvironmentTemplate.length <= 1024) {
                "ETAP_CONNECTOR_CATALOG_ENV_INVALID"
            }
            val cookieLoginUrl = item.optString("cookieLoginUrl", "").trim()
            require(cookieLoginUrl.length <= 512 && (cookieLoginUrl.isBlank() || cookieLoginUrl.isValidHttpsUrl())) {
                "ETAP_CONNECTOR_CATALOG_COOKIE_URL_INVALID"
            }
            val cookieEnvKey = item.optString("cookieEnvKey", "").trim()
            if (cookieLoginUrl.isNotBlank()) {
                require(CONNECTOR_ENV_KEY.matches(cookieEnvKey)) { "ETAP_CONNECTOR_CATALOG_COOKIE_KEY_INVALID" }
            } else {
                require(cookieEnvKey.isBlank() || CONNECTOR_ENV_KEY.matches(cookieEnvKey)) {
                    "ETAP_CONNECTOR_CATALOG_COOKIE_KEY_INVALID"
                }
            }
            val oauthCallbackPath = item.optString("oauthCallbackPath", "/auth/callback").trim()
            require(CONNECTOR_OAUTH_PATH.matches(oauthCallbackPath)) { "ETAP_CONNECTOR_CATALOG_OAUTH_PATH_INVALID" }
            ConnectorCatalogContribution(
                id = id,
                name = name,
                description = description,
                category = category,
                auth = auth,
                keywords = keywords,
                endpoint = endpoint,
                monogram = monogram,
                color = color,
                domestic = domestic,
                tokenUrl = tokenUrl,
                hint = hint,
                headersTemplate = headersTemplate,
                keyParam = keyParam,
                command = command,
                environmentTemplate = environmentTemplate,
                optionalEnvironmentTemplate = optionalEnvironmentTemplate,
                cookieLoginUrl = cookieLoginUrl,
                cookieEnvKey = cookieEnvKey,
                oauthCallbackPath = oauthCallbackPath,
            )
        }
        return result
    }

    private fun String.isValidHttpsUrl(): Boolean {
        val parsed = toHttpUrlOrNull() ?: return false
        return parsed.scheme == "https"
    }

    private fun parseChatSlotNodes(
        nodes: org.json.JSONArray,
        featureIds: Set<String>,
        depth: Int,
        counter: IntArray,
    ): List<EtaUiNode> {
        require(nodes.length() in 1..EtaUiSlotValidator.MAX_CHILDREN) { "ETAP_CHAT_SLOT_NODES_INVALID" }
        require(depth <= EtaUiSlotValidator.MAX_DEPTH) { "ETAP_CHAT_SLOT_DEPTH_INVALID" }
        return (0 until nodes.length()).map { index ->
            counter[0] += 1
            require(counter[0] <= EtaUiSlotValidator.MAX_NODES) { "ETAP_CHAT_SLOT_NODE_COUNT_INVALID" }
            val node = nodes.optJSONObject(index) ?: throw IllegalArgumentException("ETAP_CHAT_SLOT_NODE_INVALID")
            require(node.opt("type") is String) { "ETAP_CHAT_SLOT_NODE_INVALID" }
            when (node.getString("type")) {
                "row" -> {
                    requireKeys(node, setOf("type", "children", "gapDp"), setOf("type", "children"))
                    val children = node.optJSONArray("children")
                        ?: throw IllegalArgumentException("ETAP_CHAT_SLOT_NODES_INVALID")
                    EtaUiNode.Row(
                        children = parseChatSlotNodes(children, featureIds, depth + 1, counter),
                        gapDp = chatSlotInt(node, "gapDp", 8),
                    )
                }

                "column" -> {
                    requireKeys(node, setOf("type", "children", "gapDp"), setOf("type", "children"))
                    val children = node.optJSONArray("children")
                        ?: throw IllegalArgumentException("ETAP_CHAT_SLOT_NODES_INVALID")
                    EtaUiNode.Column(
                        children = parseChatSlotNodes(children, featureIds, depth + 1, counter),
                        gapDp = chatSlotInt(node, "gapDp", 8),
                    )
                }

                "text" -> {
                    requireKeys(node, setOf("type", "text", "style", "maxLines"), setOf("type", "text"))
                    val style = when (chatSlotString(node, "style", "body")) {
                        "title" -> EtaUiTextStyle.TITLE
                        "body" -> EtaUiTextStyle.BODY
                        "caption" -> EtaUiTextStyle.CAPTION
                        "label" -> EtaUiTextStyle.LABEL
                        else -> throw IllegalArgumentException("ETAP_CHAT_SLOT_TEXT_STYLE_INVALID")
                    }
                    EtaUiNode.Text(
                        text = chatSlotString(node, "text", ""),
                        style = style,
                        maxLines = chatSlotInt(node, "maxLines", 3),
                    )
                }

                "badge" -> {
                    requireKeys(node, setOf("type", "text", "tone"), setOf("type", "text"))
                    EtaUiNode.Badge(
                        text = chatSlotString(node, "text", ""),
                        tone = parseChatSlotTone(chatSlotString(node, "tone", "neutral")),
                    )
                }

                "button" -> {
                    requireKeys(node, setOf("type", "label", "feature", "tone"), setOf("type", "label", "feature"))
                    val feature = chatSlotString(node, "feature", "")
                    require(feature in featureIds) { "ETAP_CHAT_SLOT_FEATURE_REFERENCE_INVALID" }
                    EtaUiNode.Button(
                        label = chatSlotString(node, "label", ""),
                        actionId = feature,
                        tone = parseChatSlotTone(chatSlotString(node, "tone", "accent")),
                    )
                }

                "icon" -> {
                    requireKeys(node, setOf("type", "name", "contentDescription"), setOf("type", "name"))
                    EtaUiNode.Icon(
                        name = chatSlotString(node, "name", ""),
                        contentDescription = chatSlotOptionalString(node, "contentDescription"),
                    )
                }

                "spacer" -> {
                    requireKeys(node, setOf("type", "heightDp"), setOf("type"))
                    EtaUiNode.Spacer(heightDp = chatSlotInt(node, "heightDp", 8))
                }

                "image" -> {
                    requireKeys(
                        node,
                        setOf("type", "url", "contentDescription", "heightDp", "cornerRadiusDp"),
                        setOf("type", "url"),
                    )
                    EtaUiNode.Image(
                        url = chatSlotString(node, "url", ""),
                        contentDescription = chatSlotOptionalString(node, "contentDescription"),
                        heightDp = chatSlotInt(node, "heightDp", 120),
                        cornerRadiusDp = chatSlotInt(node, "cornerRadiusDp", 12),
                    )
                }

                "webview" -> {
                    requireKeys(node, setOf("type", "url", "heightDp"), setOf("type", "url"))
                    EtaUiNode.WebViewIsland(
                        url = chatSlotString(node, "url", ""),
                        heightDp = chatSlotInt(node, "heightDp", 240),
                    )
                }

                else -> throw IllegalArgumentException("ETAP_CHAT_SLOT_NODE_TYPE_INVALID")
            }
        }
    }

    private fun parseChatSlotTone(raw: String): EtaUiTone = when (raw) {
        "neutral" -> EtaUiTone.NEUTRAL
        "accent" -> EtaUiTone.ACCENT
        "success" -> EtaUiTone.SUCCESS
        "warning" -> EtaUiTone.WARNING
        "danger" -> EtaUiTone.DANGER
        else -> throw IllegalArgumentException("ETAP_CHAT_SLOT_TONE_INVALID")
    }

    private fun chatSlotInt(node: JSONObject, key: String, default: Int): Int {
        if (!node.has(key)) return default
        require(node.opt(key) is Number) { "ETAP_CHAT_SLOT_NODE_INVALID" }
        return node.getInt(key)
    }

    private fun chatSlotString(node: JSONObject, key: String, default: String): String {
        if (!node.has(key)) return default
        require(node.opt(key) is String) { "ETAP_CHAT_SLOT_NODE_INVALID" }
        return node.getString(key)
    }

    private fun chatSlotOptionalString(node: JSONObject, key: String): String? {
        if (!node.has(key)) return null
        require(node.opt(key) is String) { "ETAP_CHAT_SLOT_NODE_INVALID" }
        return node.getString(key)
    }

    internal fun validateLoadedPackage(packageDefinition: LoadedEtapPackage) {
        val manifest = packageDefinition.manifest
        require(manifest.runtime == PluginRuntime.V8) { "ETAP_RUNTIME_UNSUPPORTED" }
        val scriptLimit = EtapRuntimeQuotas.forRuntime(manifest.runtime).maxScriptBytes
        val packageCapabilities = PluginCapability.etapExternal
        val hasSecretSettings = packageDefinition.settingsSchema?.fields?.any(EtapSettingField::secret) == true
        require((PluginCapability.SECRETS in manifest.capabilities) == hasSecretSettings) {
            "ETAP_SETTINGS_SECRET_CAPABILITY_MISMATCH"
        }
        require(manifest.capabilities.isNotEmpty() && manifest.capabilities.all { it in packageCapabilities } &&
            (PluginCapability.TERMINAL !in manifest.capabilities ||
                PluginCapability.EXECUTION_ENVIRONMENT in manifest.capabilities ||
                packageDefinition.tools.any { PluginCapability.TERMINAL in it.requiredCapabilities } ||
                packageDefinition.executionBackends.any { it.command }) &&
            (PluginCapability.STORAGE !in manifest.capabilities ||
                PluginCapability.EXECUTION_ENVIRONMENT in manifest.capabilities)
        ) { "ETAP_CAPABILITY_SET_INVALID" }
        require(PluginCapability.MCP !in manifest.capabilities || PluginCapability.NETWORK in manifest.capabilities) {
            "ETAP_MCP_CAPABILITY_PAIR_INVALID"
        }
        require(PluginCapability.MODEL !in manifest.capabilities || PluginCapability.NETWORK in manifest.capabilities) {
            "ETAP_MODEL_CAPABILITY_PAIR_INVALID"
        }
        require(PluginCapability.NETWORK !in manifest.capabilities ||
            PluginCapability.MCP in manifest.capabilities || PluginCapability.MODEL in manifest.capabilities || PluginCapability.HOST_MODEL in manifest.capabilities ||
                PluginCapability.AGENT_TOOLS in manifest.capabilities || PluginCapability.AGENT_WORKFLOW in manifest.capabilities ||
                PluginCapability.IMAGE_GENERATION in manifest.capabilities ||
                PluginCapability.MULTIMODAL_GENERATION in manifest.capabilities ||
                PluginCapability.WEB_SEARCH in manifest.capabilities ||
                PluginCapability.WEB_FETCH in manifest.capabilities ||
                PluginCapability.ASR in manifest.capabilities || PluginCapability.KNOWLEDGE in manifest.capabilities || PluginCapability.MEMORY in manifest.capabilities || PluginCapability.CONNECTORS in manifest.capabilities || PluginCapability.COMPACTION in manifest.capabilities
        ) { "ETAP_NETWORK_CAPABILITY_PAIR_INVALID" }
        require(PluginCapability.MULTIMODAL_GENERATION !in manifest.capabilities ||
            PluginCapability.NETWORK in manifest.capabilities
        ) { "ETAP_MULTIMODAL_CAPABILITY_PAIR_INVALID" }
        require(PluginCapability.WEB_SEARCH !in manifest.capabilities ||
            PluginCapability.NETWORK in manifest.capabilities
        ) { "ETAP_WEB_SEARCH_CAPABILITY_PAIR_INVALID" }
        require(PluginCapability.WEB_FETCH !in manifest.capabilities ||
            PluginCapability.NETWORK in manifest.capabilities
        ) { "ETAP_WEB_FETCH_CAPABILITY_PAIR_INVALID" }
        require(PluginCapability.ASR !in manifest.capabilities ||
            PluginCapability.NETWORK in manifest.capabilities
        ) { "ETAP_ASR_CAPABILITY_PAIR_INVALID" }
        require(PluginCapability.KNOWLEDGE !in manifest.capabilities ||
            PluginCapability.NETWORK in manifest.capabilities
        ) { "ETAP_KNOWLEDGE_CAPABILITY_PAIR_INVALID" }
        require(PluginCapability.MEMORY !in manifest.capabilities ||
            PluginCapability.NETWORK in manifest.capabilities
        ) { "ETAP_MEMORY_CAPABILITY_PAIR_INVALID" }
        require(PluginCapability.CONNECTORS !in manifest.capabilities ||
            PluginCapability.NETWORK in manifest.capabilities
        ) { "ETAP_CONNECTORS_CAPABILITY_PAIR_INVALID" }
        require(packageDefinition.schedulerTasks.isEmpty() ||
            PluginCapability.BACKGROUND_EVENTS in manifest.capabilities
        ) { "ETAP_SCHEDULER_CAPABILITY_PAIR_INVALID" }
        require(packageDefinition.ttsProviders.size <= 1 &&
            (PluginCapability.TTS in manifest.capabilities) == packageDefinition.ttsProviders.isNotEmpty()
        ) { "ETAP_CAPABILITY_PAYLOAD_MISMATCH" }
        packageDefinition.ttsProviders.forEach { provider ->
            require(PAYLOAD_ID.matches(provider.id) && provider.script.isNotBlank() &&
                provider.script.length <= scriptLimit
            ) { "ETAP_TTS_PROVIDER_INVALID" }
        }
        require(packageDefinition.webSearchProviders.size <= MAX_WEB_SEARCH_PROVIDERS &&
            (PluginCapability.WEB_SEARCH in manifest.capabilities) == packageDefinition.webSearchProviders.isNotEmpty() &&
            (packageDefinition.webSearchProviders.isEmpty() || PluginCapability.NETWORK in manifest.capabilities)
        ) { "ETAP_CAPABILITY_PAYLOAD_MISMATCH" }
        packageDefinition.webSearchProviders.forEach { provider ->
            require(PAYLOAD_ID.matches(provider.id) && provider.name.isNotBlank() && provider.name.length <= 48 &&
                provider.name.none { it.isISOControl() || it == '\u2028' || it == '\u2029' } &&
                provider.script.isNotBlank() && provider.script.length <= scriptLimit
            ) { "ETAP_WEB_SEARCH_PROVIDER_INVALID" }
        }
        require(packageDefinition.webFetchProviders.size <= MAX_WEB_FETCH_PROVIDERS &&
            (PluginCapability.WEB_FETCH in manifest.capabilities) == packageDefinition.webFetchProviders.isNotEmpty() &&
            (packageDefinition.webFetchProviders.isEmpty() || PluginCapability.NETWORK in manifest.capabilities)
        ) { "ETAP_CAPABILITY_PAYLOAD_MISMATCH" }
        packageDefinition.webFetchProviders.forEach { provider ->
            require(PAYLOAD_ID.matches(provider.id) && provider.name.isNotBlank() && provider.name.length <= 48 &&
                provider.name.none { it.isISOControl() || it == '\u2028' || it == '\u2029' } &&
                provider.script.isNotBlank() && provider.script.length <= scriptLimit
            ) { "ETAP_WEB_FETCH_PROVIDER_INVALID" }
        }
        require(packageDefinition.asrProviders.size <= MAX_ASR_PROVIDERS &&
            (PluginCapability.ASR in manifest.capabilities) == packageDefinition.asrProviders.isNotEmpty() &&
            (packageDefinition.asrProviders.isEmpty() || PluginCapability.NETWORK in manifest.capabilities)
        ) { "ETAP_CAPABILITY_PAYLOAD_MISMATCH" }
        packageDefinition.asrProviders.forEach { provider ->
            require(PAYLOAD_ID.matches(provider.id) && provider.name.isNotBlank() && provider.name.length <= 48 &&
                provider.name.none { it.isISOControl() || it == '\u2028' || it == '\u2029' } &&
                provider.script.isNotBlank() && provider.script.length <= scriptLimit
            ) { "ETAP_ASR_PROVIDER_INVALID" }
        }
        require(packageDefinition.knowledgeParsers.size <= MAX_KNOWLEDGE_PARSERS &&
            (PluginCapability.KNOWLEDGE in manifest.capabilities) == packageDefinition.knowledgeParsers.isNotEmpty() &&
            (packageDefinition.knowledgeParsers.isEmpty() || PluginCapability.NETWORK in manifest.capabilities)
        ) { "ETAP_CAPABILITY_PAYLOAD_MISMATCH" }
        packageDefinition.knowledgeParsers.forEach { provider ->
            require(PAYLOAD_ID.matches(provider.id) && provider.name.isNotBlank() && provider.name.length <= 48 &&
                provider.name.none { it.isISOControl() || it == '\u2028' || it == '\u2029' } &&
                provider.script.isNotBlank() && provider.script.length <= scriptLimit
            ) { "ETAP_KNOWLEDGE_PARSER_INVALID" }
        }
        require(packageDefinition.memoryProviders.size <= MAX_MEMORY_PROVIDERS &&
            (PluginCapability.MEMORY in manifest.capabilities) == packageDefinition.memoryProviders.isNotEmpty() &&
            (packageDefinition.memoryProviders.isEmpty() || PluginCapability.NETWORK in manifest.capabilities)
        ) { "ETAP_CAPABILITY_PAYLOAD_MISMATCH" }
        packageDefinition.memoryProviders.forEach { provider ->
            require(PAYLOAD_ID.matches(provider.id) && provider.name.isNotBlank() && provider.name.length <= 48 &&
                provider.name.none { it.isISOControl() || it == '\u2028' || it == '\u2029' } &&
                provider.script.isNotBlank() && provider.script.length <= scriptLimit
            ) { "ETAP_MEMORY_PROVIDER_INVALID" }
        }
        require(packageDefinition.connectorCatalogProviders.size <= MAX_CONNECTOR_CATALOG_PROVIDERS &&
            (PluginCapability.CONNECTORS in manifest.capabilities) == packageDefinition.connectorCatalogProviders.isNotEmpty() &&
            (packageDefinition.connectorCatalogProviders.isEmpty() || PluginCapability.NETWORK in manifest.capabilities)
        ) { "ETAP_CAPABILITY_PAYLOAD_MISMATCH" }
        packageDefinition.connectorCatalogProviders.forEach { provider ->
            require(PAYLOAD_ID.matches(provider.id) && provider.name.isNotBlank() && provider.name.length <= 48 &&
                provider.name.none { it.isISOControl() || it == '\u2028' || it == '\u2029' } &&
                provider.script.isNotBlank() && provider.script.length <= scriptLimit
            ) { "ETAP_CONNECTOR_CATALOG_PROVIDER_INVALID" }
        }
        require(packageDefinition.compactionProviders.size <= MAX_COMPACTION_PROVIDERS &&
            (PluginCapability.COMPACTION in manifest.capabilities) == packageDefinition.compactionProviders.isNotEmpty()
        ) { "ETAP_CAPABILITY_PAYLOAD_MISMATCH" }
        packageDefinition.compactionProviders.forEach { provider ->
            require(PAYLOAD_ID.matches(provider.id) && provider.name.isNotBlank() && provider.name.length <= 48 &&
                provider.name.none { it.isISOControl() || it == '\u2028' || it == '\u2029' } &&
                provider.script.isNotBlank() && provider.script.length <= scriptLimit
            ) { "ETAP_COMPACTION_PROVIDER_INVALID" }
        }
        require(packageDefinition.multimodalProviders.size <= MAX_MULTIMODAL_PROVIDERS) {
            "ETAP_MULTIMODAL_PROVIDER_COUNT_INVALID"
        }
        packageDefinition.multimodalProviders.forEach { provider ->
            require(PluginCapability.MULTIMODAL_GENERATION in manifest.capabilities &&
                PluginCapability.NETWORK in manifest.capabilities
            ) { "ETAP_MULTIMODAL_CAPABILITY_PAIR_INVALID" }
            require(PAYLOAD_ID.matches(provider.id) && provider.kinds.isNotEmpty() &&
                provider.label.isNotBlank() && provider.label.length <= 64 && provider.label.none(Char::isISOControl) &&
                provider.summary.length <= 240 && provider.summary.none(Char::isISOControl) &&
                provider.script.isNotBlank() && provider.script.length <= scriptLimit
            ) { "ETAP_MULTIMODAL_PROVIDER_INVALID" }
        }
        require(packageDefinition.executionBackends.size <= MAX_EXECUTION_BACKENDS &&
            (PluginCapability.EXECUTION_BACKEND in manifest.capabilities) == packageDefinition.executionBackends.isNotEmpty()
        ) { "ETAP_CAPABILITY_PAYLOAD_MISMATCH" }
        val executionBackendIds = mutableSetOf<String>()
        packageDefinition.executionBackends.forEach { backend ->
            require(!backend.command) { "ETAP_EXECUTION_BACKEND_COMMAND_UNSUPPORTED" }
            require(EXECUTION_BACKEND_ID.matches(backend.backendId) &&
                backend.label.isNotBlank() && backend.label.length <= MAX_EXECUTION_BACKEND_LABEL_CHARS &&
                backend.aliases.size <= MAX_EXECUTION_BACKEND_ALIASES &&
                backend.aliases.all(EXECUTION_BACKEND_ID::matches) &&
                backend.fileOperations.size <= EtapExecutionBackendDeclaration.FILE_OPERATIONS.size &&
                backend.fileOperations.all { it in EtapExecutionBackendDeclaration.FILE_OPERATIONS } &&
                !backend.command &&
                (backend.workspace || backend.fileOperations.isEmpty()) &&
                executionBackendIds.add(backend.backendId) &&
                executionBackendIds.addAll(backend.aliases) &&
                (backend.fileOperations.isEmpty() || PluginCapability.FILES in manifest.capabilities) &&
                (!backend.command || PluginCapability.TERMINAL in manifest.capabilities)
            ) { "ETAP_EXECUTION_BACKEND_INVALID" }
        }
        require((PluginCapability.EXECUTION_ENVIRONMENT in manifest.capabilities) == packageDefinition.executionEnvironments.isNotEmpty()) {
            "ETAP_CAPABILITY_PAYLOAD_MISMATCH"
        }
        require(PluginCapability.STORAGE !in manifest.capabilities ||
            packageDefinition.executionEnvironments.any { it.terminalProfiles.isNotEmpty() }
        ) { "ETAP_CAPABILITY_SET_INVALID" }
        require((PluginCapability.STORAGE in manifest.capabilities) ==
            packageDefinition.executionEnvironments.any { it.terminalProfiles.isNotEmpty() }
        ) { "ETAP_CAPABILITY_PAYLOAD_MISMATCH" }
        require(PluginCapability.EXECUTION_ENVIRONMENT !in manifest.capabilities ||
            PluginCapability.TERMINAL in manifest.capabilities
        ) { "ETAP_EXECUTION_ENVIRONMENT_CAPABILITY_PAIR_INVALID" }
        val terminalProfileIds = mutableSetOf<String>()
        packageDefinition.executionEnvironments.forEach { environment ->
            require(PAYLOAD_ID.matches(environment.id) && environment.label.isNotBlank() &&
                environment.aliases.all(PAYLOAD_ID::matches) && environment.id !in environment.aliases &&
                environment.script.isNotBlank()
            ) { "ETAP_EXECUTION_ENVIRONMENT_INVALID" }
            environment.terminalProfiles.forEach { profile ->
                require(PAYLOAD_ID.matches(profile.id) && terminalProfileIds.add(profile.id) &&
                    profile.executionEnvironmentId == environment.id &&
                    profile.kind == TerminalProfileKind.LINUX_ROOTFS &&
                    profile.rootfsBackend == TerminalRootfsBackend.PROOT &&
                    profile.workingDirectoryPolicy == TerminalWorkingDirectoryPolicy.LINUX_WORKSPACE &&
                    PAYLOAD_ID.matches(profile.rootfsKey.orEmpty()) &&
                    (profile.supportsBlockTerminal || profile.supportsConsole)
                ) { "ETAP_TERMINAL_PROFILE_INVALID" }
            }
        }
        require((PluginCapability.AGENT_OBSERVER in manifest.capabilities) == packageDefinition.observers.isNotEmpty()) {
            "ETAP_CAPABILITY_PAYLOAD_MISMATCH"
        }
        require(packageDefinition.browserSessionProviders.size <= 1 &&
            (PluginCapability.AGENT_TOOLS in manifest.capabilities || packageDefinition.browserSessionProviders.isEmpty())
        ) { "ETAP_BROWSER_SESSION_PROVIDER_CAPABILITY_INVALID" }
        require(packageDefinition.connectorCatalog.size <= MAX_CONNECTOR_CATALOG &&
            (packageDefinition.connectorCatalog.isEmpty() ||
                PluginCapability.MCP in manifest.capabilities && PluginCapability.NETWORK in manifest.capabilities)
        ) { "ETAP_CONNECTOR_CATALOG_CAPABILITY_INVALID" }
        val connectorIdsForValidation = mutableSetOf<String>()
        packageDefinition.connectorCatalog.forEach { entry ->
            require(CONNECTOR_CATALOG_ID.matches(entry.id) && connectorIdsForValidation.add(entry.id) &&
                entry.name.isNotBlank() && entry.name.length <= 48 && entry.description.isNotBlank() &&
                entry.description.length <= 240 && entry.category in CONNECTOR_CATEGORIES && entry.auth in CONNECTOR_AUTHS &&
                entry.keywords.size <= MAX_CONNECTOR_KEYWORDS && entry.keywords.all {
                    it.length in 2..MAX_CONNECTOR_KEYWORD_LENGTH && it.none(Char::isISOControl)
                }
            ) { "ETAP_CONNECTOR_CATALOG_INVALID" }
        }
        require(packageDefinition.runtimeFamilies.size <= MAX_RUNTIME_FAMILIES &&
            (PluginCapability.RUNTIME_FAMILIES in manifest.capabilities) == packageDefinition.runtimeFamilies.isNotEmpty()
        ) { "ETAP_RUNTIME_FAMILY_CAPABILITY_INVALID" }
        val runtimeFamilyIdsForValidation = mutableSetOf<String>()
        packageDefinition.runtimeFamilies.forEach { family ->
            require(RUNTIME_FAMILY_ID.matches(family.id) && !RuntimeCatalog.isBuiltinFamily(family.id) &&
                runtimeFamilyIdsForValidation.add(family.id) && family.displayName.isNotBlank() && family.displayName.length <= 48 &&
                family.versions.size in 1..MAX_RUNTIME_VERSIONS
            ) { "ETAP_RUNTIME_FAMILY_INVALID" }
            val versionIds = mutableSetOf<String>()
            family.versions.forEach { version ->
                require(version.family == family.id && RUNTIME_VERSION.matches(version.version) && versionIds.add(version.version) &&
                    version.artifacts.size in 1..MAX_RUNTIME_ARTIFACTS && version.commands.size in 1..MAX_RUNTIME_COMMANDS &&
                    version.versionArgs.isNotEmpty() && version.versionArgs.first() in version.commands &&
                    version.versionExpect.isNotBlank()
                ) { "ETAP_RUNTIME_VERSION_INVALID" }
            }
        }
        require(packageDefinition.serviceProviders.size <= MAX_SERVICE_PROVIDERS &&
            (PluginCapability.SERVICES in manifest.capabilities) == packageDefinition.serviceProviders.isNotEmpty()
        ) { "ETAP_SERVICE_PROVIDER_CAPABILITY_INVALID" }
        val serviceProviderIdsForValidation = mutableSetOf<String>()
        packageDefinition.serviceProviders.forEach { provider ->
            require(PLUGIN_SERVICE_ID.matches(provider.id) && serviceProviderIdsForValidation.add(provider.id) &&
                provider.script.isNotBlank() && provider.methods.isNotEmpty() && provider.methods.size <= MAX_SERVICE_METHODS &&
                provider.methods.all { PLUGIN_SERVICE_METHOD.matches(it) }
            ) { "ETAP_SERVICE_PROVIDER_INVALID" }
        }
        val browserProviderIds = mutableSetOf<String>()
        packageDefinition.browserSessionProviders.forEach { provider ->
            require(BROWSER_PROVIDER_ID.matches(provider.id) && browserProviderIds.add(provider.id) && provider.script.isNotBlank()) {
                "ETAP_BROWSER_SESSION_PROVIDER_INVALID"
            }
        }
        val observerIds = mutableSetOf<String>()
        packageDefinition.observers.forEach { observer ->
            require(PAYLOAD_ID.matches(observer.id) && observerIds.add(observer.id) && observer.script.isNotBlank() &&
                observer.events.isNotEmpty() && observer.events.size <= AgentLifecycleEventType.values().size
            ) { "ETAP_OBSERVER_INVALID" }
        }
        packageDefinition.hooks.forEach { hook ->
            require(PAYLOAD_ID.matches(hook.id) && hook.script.isNotBlank()) { "ETAP_HOOK_INVALID" }
        }
        packageDefinition.toolReviews.forEach { review ->
            require(PAYLOAD_ID.matches(review.id) && review.script.isNotBlank()) { "ETAP_TOOL_REVIEW_INVALID" }
        }
        val providerAdapterUrls = packageDefinition.providerAdapters.map { adapter ->
            val contribution = runCatching {
                ProviderAdapterContribution(adapter.baseUrl, adapter = null, isolatedScript = adapter.script)
            }.getOrElse { error("ETAP_PROVIDER_ADAPTER_INVALID") }
            contribution.normalizedBaseUrl
        }
        require(providerAdapterUrls.distinct().size == providerAdapterUrls.size &&
            providerAdapterUrls.size <= MAX_PROVIDER_ADAPTERS
        ) { "ETAP_PROVIDER_ADAPTER_DUPLICATE" }
        packageDefinition.tools.forEach { tool ->
            require(
                PAYLOAD_ID.matches(tool.name) &&
                    listOf(tool.script != null, tool.browserAction != null, tool.fileOperation != null).count { it } == 1,
            ) { "ETAP_TOOL_EXECUTOR_INVALID" }
            require(tool.fileOperation == null || tool.fileOperation in setOf(
                "stat_file", "read_file", "write_file", "edit_file", "list_directory", "glob_files", "grep_files",
            )) { "ETAP_FILE_OPERATION_INVALID" }
            require(tool.fileOperation == null || PluginCapability.FILES in tool.requiredCapabilities) {
                "ETAP_FILE_OPERATION_CAPABILITY_REQUIRED"
            }
            require(tool.browserAction == null || tool.browserAction in BROWSER_ACTIONS) {
                "ETAP_BROWSER_ACTION_INVALID"
            }
            require(tool.requiredCapabilities.size == tool.requiredCapabilities.distinct().size &&
                tool.requiredCapabilities.all { it in PluginCapability.agentToolRequirements }
            ) { "ETAP_TOOL_CAPABILITY_INVALID" }
            require(tool.browserAction == null || tool.risk != PluginToolRisk.READ_ONLY || tool.browserAction in BROWSER_READ_ACTIONS) {
                "ETAP_BROWSER_ACTION_RISK_INVALID"
            }
            require(
                tool.fileOperation !in setOf("write_file", "edit_file") || tool.risk != PluginToolRisk.READ_ONLY,
            ) { "ETAP_FILE_OPERATION_RISK_INVALID" }
            require(tool.schema.optJSONObject("function")?.optString("name") == tool.name &&
                tool.schema.optJSONObject("function")?.optJSONObject("parameters")?.optString("type") == "object"
            ) { "ETAP_TOOL_SCHEMA_INVALID" }
            require(tool.requiredCapabilities.all { it in PluginCapability.agentToolRequirements } &&
                manifest.capabilities.containsAll(tool.requiredCapabilities)
            ) { "ETAP_TOOL_CAPABILITY_INVALID" }
        }
        val toolCapabilities = packageDefinition.tools.flatMap { it.requiredCapabilities }.toSet()
        val backendFileCapability = packageDefinition.executionBackends.any { it.fileOperations.isNotEmpty() }
        val backendCommandCapability = packageDefinition.executionBackends.any { it.command }
        require(
            (PluginCapability.TERMINAL !in manifest.capabilities ||
                PluginCapability.EXECUTION_ENVIRONMENT in manifest.capabilities ||
                PluginCapability.TERMINAL in toolCapabilities ||
                backendCommandCapability) &&
                (PluginCapability.FILES in manifest.capabilities) ==
                (PluginCapability.FILES in toolCapabilities || backendFileCapability) &&
                (PluginCapability.DEVICE in manifest.capabilities) == (PluginCapability.DEVICE in toolCapabilities) &&
                (PluginCapability.UI_AUTOMATION in manifest.capabilities) ==
                (PluginCapability.UI_AUTOMATION in toolCapabilities)
        ) { "ETAP_TOOL_CAPABILITY_PAYLOAD_MISMATCH" }
        val themeIds = mutableSetOf<String>()
        packageDefinition.themes.forEach { theme ->
            require(PAYLOAD_ID.matches(theme.id) && themeIds.add(theme.id) && theme.label.isNotBlank() && theme.label.length <= 80) { "ETAP_THEME_INVALID" }
            val allowed = setOf(
                        "primary", "onPrimary", "primaryVariant", "onPrimaryVariant", "primaryContainer", "onPrimaryContainer",
                        "secondary", "onSecondary", "secondaryVariant", "onSecondaryVariant", "secondaryContainer", "onSecondaryContainer",
                        "tertiaryContainer", "onTertiaryContainer", "background", "onBackground", "onBackgroundVariant",
                        "surface", "onSurface", "surfaceVariant", "onSurfaceSecondary", "onSurfaceVariantSummary",
                        "surfaceContainer", "onSurfaceContainer", "surfaceContainerHigh", "onSurfaceContainerHigh",
                        "surfaceContainerHighest", "onSurfaceContainerHighest", "error", "onError", "errorContainer",
                        "onErrorContainer", "outline", "dividerLine", "disabledPrimary", "disabledOnPrimary",
                    )
            listOf(theme.light, theme.dark).forEach { colors ->
                require(colors.isNotEmpty() && colors.size <= allowed.size && colors.keys.all { it in allowed } && colors.values.all { it in 0..0xFFFFFFFFL }) { "ETAP_THEME_COLORS_INVALID" }
            }
            require(theme.backgroundAlpha.isFinite() && theme.backgroundAlpha in 0.05f..1f) {
                "ETAP_THEME_BACKGROUND_ALPHA_INVALID"
            }
            theme.backgroundImage?.let(::validateThemeImageBytes)
        }
        val animationIds = mutableSetOf<String>()
        packageDefinition.startupAnimations.forEach { animation ->
            require(PAYLOAD_ID.matches(animation.id) && animationIds.add(animation.id) && animation.label.isNotBlank() && animation.label.length <= 80 && animation.text.isNotBlank() && animation.text.length <= 120 && animation.durationMs in 500..8000 && animation.fadeInMs in 100..animation.durationMs && animation.scaleFrom.isFinite() && animation.scaleFrom in 0.5f..1f && animation.backgroundColor in 0..0xFFFFFFFFL && animation.foregroundColor in 0..0xFFFFFFFFL) { "ETAP_STARTUP_ANIMATION_INVALID" }
            require(animation.frames.size <= 12 && animation.frameDurationMs in 40..500) {
                "ETAP_STARTUP_ANIMATION_FRAMES_INVALID"
            }
            animation.frames.forEach(::validateThemeImageBytes)
        }
        val composerMenuFeatureIds = packageDefinition.features.map { it.id }.toSet()
        val composerMenuIdsForValidation = mutableSetOf<String>()
        packageDefinition.composerMenu.forEach { item ->
            require(PAYLOAD_ID.matches(item.id) && composerMenuIdsForValidation.add(item.id)) {
                "ETAP_COMPOSER_MENU_ID_INVALID"
            }
            require(item.title.isNotBlank() && item.title.length <= 64 && item.summary.length <= 512 && item.order in 0..10000) {
                "ETAP_COMPOSER_MENU_INVALID"
            }
            require(item.featureId in composerMenuFeatureIds) { "ETAP_COMPOSER_MENU_FEATURE_INVALID" }
        }
        val featureIdsForBrowserUi = packageDefinition.features.map { it.id }.toSet()
        packageDefinition.browserUi.forEach { contribution ->
            require(PAYLOAD_ID.matches(contribution.id) && contribution.sections.size in 1..8) {
                "ETAP_BROWSER_UI_INVALID"
            }
            val sectionKeys = mutableSetOf<String>()
            contribution.sections.forEach { section ->
                require(section.opt("kind") is String && section.opt("key") is String) {
                    "ETAP_BROWSER_UI_SECTION_INVALID"
                }
                val key = section.getString("key")
                require(PAYLOAD_ID.matches(key) && sectionKeys.add(key)) { "ETAP_BROWSER_UI_SECTION_KEY_INVALID" }
                when (section.getString("kind")) {
                    "text" -> {
                        requireKeys(section, setOf("kind", "key", "text"), setOf("kind", "key", "text"))
                        require(section.opt("text") is String && section.getString("text").isNotBlank() &&
                            section.getString("text").length <= 200) { "ETAP_BROWSER_UI_TEXT_INVALID" }
                    }
                    "list" -> {
                        requireKeys(section, setOf("kind", "key", "items"), setOf("kind", "key", "items"))
                        val items = section.optJSONArray("items") ?: error("ETAP_BROWSER_UI_LIST_INVALID")
                        require(items.length() in 1..8 && (0 until items.length()).all { index ->
                            items.opt(index) is String && items.getString(index).isNotBlank() && items.getString(index).length <= 200
                        }) { "ETAP_BROWSER_UI_LIST_INVALID" }
                    }
                    "button" -> {
                        requireKeys(section, setOf("kind", "key", "label", "feature"), setOf("kind", "key", "label", "feature"))
                        require(section.opt("label") is String && section.getString("label").isNotBlank() &&
                            section.getString("label").length <= 80 && section.opt("feature") is String &&
                            section.getString("feature") in featureIdsForBrowserUi
                        ) { "ETAP_BROWSER_UI_FEATURE_REFERENCE_INVALID" }
                    }
                    else -> error("ETAP_BROWSER_UI_SECTION_KIND_INVALID")
                }
            }
        }
        require(packageDefinition.browserUi.map { it.id }.distinct().size == packageDefinition.browserUi.size) {
            "ETAP_BROWSER_UI_ID_INVALID"
        }
        val chatSlotIdsForValidation = mutableSetOf<String>()
        packageDefinition.chatSlots.forEach { contribution ->
            try {
                EtaUiSlotValidator.validate(
                    EtaUiSlotContribution(
                        id = contribution.id,
                        slotId = contribution.slotId,
                        priority = contribution.priority,
                        exclusive = contribution.exclusive,
                        nodes = contribution.nodes,
                    ),
                )
            } catch (failure: EtaUiSlotValidationException) {
                throw IllegalArgumentException(failure.code, failure)
            }
            require(chatSlotIdsForValidation.add(contribution.id)) { "ETAP_CHAT_SLOT_ID_INVALID" }
        }
        require(packageDefinition.chatSuggestions.size <= MAX_CHAT_SUGGESTIONS &&
            packageDefinition.chatSuggestions.map { it.id }.distinct().size == packageDefinition.chatSuggestions.size
        ) { "ETAP_CHAT_SUGGESTIONS_INVALID" }
        require(packageDefinition.sidecarPlugins.size <= MAX_SIDECAR_PLUGINS &&
            (PluginCapability.SIDECAR_PLUGIN in manifest.capabilities) == packageDefinition.sidecarPlugins.isNotEmpty()
        ) { "ETAP_CAPABILITY_PAYLOAD_MISMATCH" }
        val sidecarPluginIdsForValidation = mutableSetOf<String>()
        packageDefinition.sidecarPlugins.forEach { plugin ->
            val pluginFiles = plugin.files.ifEmpty { mapOf("index.mjs" to plugin.script) }
            require(SIDECAR_PLUGIN_ID.matches(plugin.id) && sidecarPluginIdsForValidation.add(plugin.id) &&
                plugin.script.isNotBlank() && plugin.script.toByteArray(Charsets.UTF_8).size <= MAX_SIDECAR_SCRIPT_BYTES &&
                SIDECAR_RELATIVE_ENTRY.matches(plugin.entry) && isSafeSidecarRelativePath(plugin.entry) && plugin.entry in pluginFiles &&
                pluginFiles.size + plugin.binaryFiles.size <= MAX_SIDECAR_BUNDLE_FILES &&
                (pluginFiles.values.sumOf { it.toByteArray(Charsets.UTF_8).size } +
                    plugin.binaryFiles.values.sumOf { it.size }) <= MAX_SIDECAR_BUNDLE_BYTES &&
                pluginFiles.all { (path, source) ->
                    SIDECAR_RELATIVE_FILE.matches(path) && isSafeSidecarRelativePath(path) && source.isNotBlank() &&
                        source.toByteArray(Charsets.UTF_8).size <= MAX_SIDECAR_SCRIPT_BYTES &&
                        (!path.endsWith(".json") || runCatching { org.json.JSONTokener(source).nextValue() }.isSuccess)
                } &&
                plugin.binaryFiles.all { (path, bytes) ->
                    SIDECAR_RELATIVE_BINARY.matches(path) && isSafeSidecarRelativePath(path) &&
                        path !in pluginFiles && bytes.size in 1..MAX_SIDECAR_BINARY_BYTES
                } &&
                (!plugin.allowInstallScripts || plugin.installDependencies) &&
                plugin.script == pluginFiles[plugin.entry] &&
                plugin.config.toByteArray(Charsets.UTF_8).size <= MAX_SIDECAR_CONFIG_BYTES &&
                runCatching { JSONObject(plugin.config) }.isSuccess &&
                plugin.provides.size <= MAX_SIDECAR_SERVICES && plugin.requires.size <= MAX_SIDECAR_SERVICES &&
                plugin.provides.distinct().size == plugin.provides.size &&
                plugin.requires.distinct().size == plugin.requires.size &&
                plugin.provides.all(SIDECAR_SERVICE_ID::matches) && plugin.requires.all(SIDECAR_SERVICE_ID::matches) &&
                plugin.timeoutMs in 100..MAX_SIDECAR_TIMEOUT_MS && plugin.compat in setOf("eta", "cordis")
            ) { "ETAP_SIDECAR_PLUGIN_INVALID" }
        }
        require(packageDefinition.resources.size <= MAX_RESOURCES &&
            packageDefinition.resources.values.sumOf { it.toByteArray(Charsets.UTF_8).size } <= MAX_RESOURCES_TOTAL_BYTES
        ) { "ETAP_RESOURCES_TOO_LARGE" }
        require(packageDefinition.sidecarTools.size <= MAX_SIDECAR_TOOLS) { "ETAP_SIDECAR_TOOL_COUNT_INVALID" }
        require(packageDefinition.sidecarTools.isEmpty() || (
            PluginCapability.AGENT_TOOLS in manifest.capabilities &&
                PluginCapability.SIDECAR_PLUGIN in manifest.capabilities
            )) { "ETAP_SIDECAR_TOOL_CAPABILITY_REQUIRED" }
        val combinedToolNames = mutableSetOf<String>()
        packageDefinition.tools.forEach { tool ->
            require(combinedToolNames.add(tool.name)) { "ETAP_TOOL_DUPLICATE" }
        }
        packageDefinition.sidecarTools.forEach { tool ->
            val script = tool.script.orEmpty()
            val pluginId = Regex("plugin:\\s*\"([^\"]+)\"").find(script)?.groupValues?.get(1).orEmpty()
            val methodName = Regex("tool:\\s*\"([^\"]+)\"").find(script)?.groupValues?.get(1).orEmpty()
            require(combinedToolNames.add(tool.name) && SIDECAR_TOOL_AGENT_NAME.matches(tool.name)) {
                "ETAP_SIDECAR_TOOL_INVALID"
            }
            require(pluginId.isNotEmpty() && pluginId in sidecarPluginIdsForValidation) {
                "ETAP_SIDECAR_TOOL_INVALID"
            }
            require(methodName.isNotEmpty() && SIDECAR_TOOL_PATTERN.matches(methodName) &&
                script == buildSidecarToolScript(pluginId, methodName)
            ) { "ETAP_SIDECAR_TOOL_INVALID" }
            runCatching {
                AgentToolContribution(
                    tool.name,
                    JSONObject(tool.schema.toString()),
                    tool.risk,
                    tool.requiredCapabilities,
                    isolatedScript = tool.script,
                )
            }.getOrElse { error("ETAP_SIDECAR_TOOL_INVALID") }
        }
        require(
            (PluginCapability.AGENT_TOOLS in manifest.capabilities) ==
                (packageDefinition.tools.isNotEmpty() || packageDefinition.sidecarTools.isNotEmpty()) &&
                packageDefinition.tools.size + packageDefinition.sidecarTools.size <= MAX_TOOLS &&
                (PluginCapability.AGENT_HOOKS in manifest.capabilities) ==
                    (packageDefinition.hooks.isNotEmpty() || packageDefinition.toolReviews.isNotEmpty() || packageDefinition.middleware.isNotEmpty()) &&
                packageDefinition.hooks.size <= MAX_HOOKS && packageDefinition.toolReviews.size <= MAX_HOOKS && packageDefinition.middleware.size <= MAX_HOOKS &&
                (PluginCapability.AGENT_WORKFLOW in manifest.capabilities) == packageDefinition.workflows.isNotEmpty() &&
                packageDefinition.workflows.size <= MAX_HOOKS &&
                (PluginCapability.SKILLS in manifest.capabilities) ==
                    (packageDefinition.skills.isNotEmpty() || packageDefinition.skillProviders.isNotEmpty()) &&
                packageDefinition.skills.size <= MAX_SKILLS &&
                packageDefinition.skillProviders.size <= MAX_SKILL_PROVIDERS &&
                (PluginCapability.PROMPT in manifest.capabilities) == packageDefinition.promptSegments.isNotEmpty() &&
                packageDefinition.promptSegments.size <= MAX_PROMPT_SEGMENTS &&
                (PluginCapability.PROMPT_OVERRIDE in manifest.capabilities) == packageDefinition.promptPresets.isNotEmpty() &&
                packageDefinition.promptPresets.size <= MAX_PROMPT_SEGMENTS &&
                packageDefinition.agentPresets.size <= MAX_AGENT_PRESETS &&
                (PluginCapability.AGENT_CONTROLS in manifest.capabilities) == packageDefinition.agentControls.isNotEmpty() &&
                packageDefinition.agentControls.size <= MAX_AGENT_CONTROLS &&
                (PluginCapability.UI in manifest.capabilities) ==
                (packageDefinition.uiPages.isNotEmpty() || packageDefinition.features.isNotEmpty() || packageDefinition.composerMenu.isNotEmpty() || packageDefinition.browserUi.isNotEmpty() || packageDefinition.chatSlots.isNotEmpty() || packageDefinition.chatSuggestions.isNotEmpty() || packageDefinition.webRoutes.isNotEmpty() || packageDefinition.themes.isNotEmpty() || packageDefinition.startupAnimations.isNotEmpty() || packageDefinition.marketSources.isNotEmpty()) &&
                packageDefinition.browserUi.size <= 8 && packageDefinition.chatSlots.size <= MAX_CHAT_SLOTS && packageDefinition.chatSuggestions.size <= MAX_CHAT_SUGGESTIONS &&
                packageDefinition.webRoutes.size <= MAX_WEB_ROUTES &&
                packageDefinition.themes.size <= 8 && packageDefinition.startupAnimations.size <= 8 &&
                (PluginCapability.NETWORK !in manifest.capabilities ||
                    (PluginCapability.MCP in manifest.capabilities || PluginCapability.MODEL in manifest.capabilities || PluginCapability.HOST_MODEL in manifest.capabilities ||
                        PluginCapability.AGENT_TOOLS in manifest.capabilities || PluginCapability.AGENT_WORKFLOW in manifest.capabilities ||
                        PluginCapability.IMAGE_GENERATION in manifest.capabilities ||
                        PluginCapability.MULTIMODAL_GENERATION in manifest.capabilities ||
                        PluginCapability.WEB_SEARCH in manifest.capabilities ||
                        PluginCapability.WEB_FETCH in manifest.capabilities ||
                        PluginCapability.ASR in manifest.capabilities || PluginCapability.KNOWLEDGE in manifest.capabilities ||
                        PluginCapability.MEMORY in manifest.capabilities || PluginCapability.CONNECTORS in manifest.capabilities ||
                        PluginCapability.COMPACTION in manifest.capabilities)) &&
                (PluginCapability.MCP in manifest.capabilities) == packageDefinition.mcpServers.isNotEmpty() &&
                (PluginCapability.MODEL in manifest.capabilities) == packageDefinition.providerAdapters.isNotEmpty() &&
                packageDefinition.providerAdapters.size <= MAX_PROVIDER_ADAPTERS &&
                (PluginCapability.CONTEXT in manifest.capabilities) == packageDefinition.contextSources.isNotEmpty() &&
                packageDefinition.contextSources.size <= MAX_CONTEXT_SOURCES &&
                (PluginCapability.SCHEDULER in manifest.capabilities) == packageDefinition.schedulerTasks.isNotEmpty() &&
                (PluginCapability.BACKGROUND_EVENTS in manifest.capabilities) == packageDefinition.backgroundEvents.isNotEmpty() &&
                (PluginCapability.EVENT in manifest.capabilities) == packageDefinition.backgroundEvents.isNotEmpty() &&
                packageDefinition.backgroundEvents.size <= 6,

        ) { "ETAP_CAPABILITY_PAYLOAD_MISMATCH" }
        val backgroundEventKeys = packageDefinition.backgroundEvents.map { event ->
            require(event.eventKey in ScheduledTaskEvents.all &&
                (event.eventKey == ScheduledTaskEvents.NOTIFICATION_POSTED) == (event.sourcePackageName != null) &&
                (event.sourcePackageName == null || PACKAGE_NAME_PATTERN.matches(event.sourcePackageName))
            ) { "ETAP_BACKGROUND_EVENT_INVALID" }
            require(event.script.isNotBlank() && event.script.toByteArray(Charsets.UTF_8).size <= scriptLimit) {
                "ETAP_BACKGROUND_EVENT_SCRIPT_INVALID"
            }
            event.eventKey to event.sourcePackageName
        }
        require(backgroundEventKeys.distinct().size == backgroundEventKeys.size) { "ETAP_BACKGROUND_EVENT_DUPLICATE" }
        val contextSourceIds = packageDefinition.contextSources.map { source ->
            require(PAYLOAD_ID.matches(source.sourceId) && source.title.isNotBlank() && source.title.length <= 256 &&
                source.text.isNotBlank() && source.text.toByteArray(Charsets.UTF_8).size <= ContextSourceContribution.MAX_TEXT_BYTES
            ) { "ETAP_CONTEXT_SOURCE_INVALID" }
            source.sourceId
        }
        require(contextSourceIds.distinct().size == contextSourceIds.size) { "ETAP_CONTEXT_SOURCE_ID_INVALID" }
        require(packageDefinition.features.size <= MAX_FEATURES && packageDefinition.uiPages.size <= MAX_UI_PAGES) {
            "ETAP_UI_COUNT_INVALID"
        }
        require(packageDefinition.mcpServers.size <= MAX_MCP_SERVERS &&
            (PluginCapability.MCP in manifest.capabilities && PluginCapability.NETWORK in manifest.capabilities) ==
                packageDefinition.mcpServers.isNotEmpty()
        ) { "ETAP_MCP_COUNT_INVALID" }
        val mcpNames = mutableSetOf<String>()
        val mcpIds = packageDefinition.mcpServers.map { server ->
            val definition = server.definitionJson
            requireKeys(definition, setOf("id", "name", "url", "transport", "enabled", "protocolMode", "authorizationType"),
                setOf("id", "name", "url", "transport", "enabled", "protocolMode", "authorizationType"))
            require(
                definition.opt("id") is String &&
                    definition.opt("name") is String &&
                    definition.opt("url") is String &&
                    definition.opt("transport") is String &&
                    definition.opt("enabled") is Boolean &&
                    definition.opt("protocolMode") is String &&
                    definition.opt("authorizationType") is String &&
                    PAYLOAD_ID.matches(server.id) && definition.getString("id") == server.id &&
                    definition.getString("transport") == "http" && definition.getBoolean("enabled") &&
                    definition.getString("protocolMode") == "auto" &&
                    definition.getString("authorizationType") == "none" &&
                    isSafeMcpHttpUrl(definition.getString("url")) &&
                    definition.getString("name").isNotBlank() &&
                    definition.getString("name").length <= MAX_MCP_TEXT_LENGTH &&
                    mcpNames.add(definition.getString("name"))
            ) { "ETAP_MCP_DEFINITION_INVALID" }
            server.id
        }
        require(mcpIds.distinct().size == mcpIds.size) { "ETAP_MCP_ID_INVALID" }
        require(mcpNames.size == packageDefinition.mcpServers.size) { "ETAP_MCP_NAME_INVALID" }
        val promptIds = packageDefinition.promptSegments.map { segment ->
            require(PAYLOAD_ID.matches(segment.id) && segment.text.isNotBlank() &&
                segment.text.length <= MAX_PROMPT_TEXT_LENGTH && segment.priority in 0..10_000 &&
                !(segment.roleplayOnly && segment.realTasksOnly)
            ) { "ETAP_PROMPT_INVALID" }
            segment.id
        }
        require(promptIds.distinct().size == promptIds.size) { "ETAP_PROMPT_ID_INVALID" }
        val featureIds = packageDefinition.features.map { feature ->
            require(PAYLOAD_ID.matches(feature.id) && feature.title.isNotBlank() &&
                feature.title.length <= MAX_UI_TEXT_LENGTH && feature.description.length <= MAX_UI_TEXT_LENGTH &&
                feature.response.isNotBlank() && feature.response.length <= MAX_FEATURE_RESPONSE_LENGTH
            ) { "ETAP_FEATURE_INVALID" }
            feature.id
        }
        require(featureIds.distinct().size == featureIds.size) { "ETAP_FEATURE_ID_INVALID" }
        require(packageDefinition.marketSources.size <= MAX_MARKET_SOURCES &&
            packageDefinition.marketSources.map { it.id }.distinct().size == packageDefinition.marketSources.size &&
            packageDefinition.marketSources.all {
                PAYLOAD_ID.matches(it.id) && it.title.isNotBlank() && it.title.length <= MAX_UI_TEXT_LENGTH &&
                    it.summary.length <= MAX_UI_TEXT_LENGTH &&
                    isEtapRegistrySourceReference("remote", it.url)
            }
        ) { "ETAP_MARKET_SOURCES_INVALID" }
        val pageIds = packageDefinition.uiPages.map { page ->
            require(PAYLOAD_ID.matches(page.id) && page.title.isNotBlank() && page.title.length <= MAX_UI_TEXT_LENGTH) {
                "ETAP_UI_PAGE_INVALID"
            }
            require(page.kind in setOf(UiPageContribution.KIND_NATIVE, UiPageContribution.KIND_WEB) &&
                page.placements.isNotEmpty() && page.placements.all { it in UiPageContribution.ALL_PLACEMENTS } &&
                page.summary.length <= MAX_UI_TEXT_LENGTH
            ) { "ETAP_UI_PAGE_INVALID" }
            if (page.kind == UiPageContribution.KIND_WEB) {
                require(!page.webHtml.isNullOrBlank() && page.webHtml.length <= MAX_UI_WEB_HTML_CHARS) {
                    "ETAP_UI_WEB_HTML_INVALID"
                }
            } else {
            requireKeys(page.spec, setOf("version", "sections", "slotOperations"), setOf("version"))
            require(page.spec.optInt("version", -1) == 1) { "ETAP_UI_SCHEMA_VERSION_INVALID" }
            require(!page.spec.has("sections") || page.spec.optJSONArray("sections") != null) { "ETAP_UI_SECTIONS_INVALID" }
            require(!page.spec.has("slotOperations") || page.spec.optJSONArray("slotOperations") != null) {
                "ETAP_UI_SLOT_OPERATIONS_INVALID"
            }
            val sections = page.spec.optJSONArray("sections") ?: org.json.JSONArray()
            val operations = page.spec.optJSONArray("slotOperations") ?: org.json.JSONArray()
            require(sections.length() + operations.length() in 1..MAX_UI_SECTIONS) { "ETAP_UI_SECTION_COUNT_INVALID" }
            require(sections.length() <= MAX_UI_SECTIONS && operations.length() <= MAX_UI_SECTIONS) {
                "ETAP_UI_SECTION_COUNT_INVALID"
            }
            val liveKeys = mutableSetOf<String>()
            for (index in 0 until sections.length()) {
                val section = sections.getJSONObject(index)
                require(section.opt("kind") is String && (!section.has("key") || section.opt("key") is String)) {
                    "ETAP_UI_SECTION_INVALID"
                }
                val kind = section.optString("kind")
                val key = section.optString("key", "section.$index")
                require(PAYLOAD_ID.matches(key) && liveKeys.add(key)) { "ETAP_UI_SECTION_KEY_INVALID" }
                when (kind) {
                    "text" -> {
                        requireKeys(section, setOf("kind", "key", "text"), setOf("kind", "key", "text"))
                        val text = section.getString("text")
                        require(text.isNotBlank() && text.length <= MAX_UI_TEXT_LENGTH) { "ETAP_UI_TEXT_INVALID" }
                    }
                    "list" -> {
                        requireKeys(section, setOf("kind", "key", "items"), setOf("kind", "key", "items"))
                        val items = section.getJSONArray("items")
                        require(items.length() in 1..MAX_LIST_ITEMS) { "ETAP_UI_LIST_COUNT_INVALID" }
                        for (itemIndex in 0 until items.length()) {
                            val item = items.getString(itemIndex)
                            require(item.isNotBlank() && item.length <= MAX_UI_TEXT_LENGTH) { "ETAP_UI_LIST_ITEM_INVALID" }
                        }
                    }
                    "button" -> {
                        requireKeys(section, setOf("kind", "key", "label", "feature"), setOf("kind", "key", "feature"))
                        require(section.getString("feature") in featureIds) { "ETAP_UI_FEATURE_REFERENCE_INVALID" }
                        require(!section.has("label") || section.opt("label") is String) {
                            "ETAP_UI_BUTTON_LABEL_INVALID"
                        }
                        require(section.optString("label").length <= MAX_UI_TEXT_LENGTH) { "ETAP_UI_BUTTON_LABEL_INVALID" }
                    }
                    else -> error("ETAP_UI_SECTION_KIND_INVALID")
                }
            }
            val allKeys = liveKeys.toMutableSet()
            for (operationIndex in 0 until operations.length()) {
                val operation = operations.getJSONObject(operationIndex)
                require(operation.opt("slotId") is String && operation.opt("operation") is String &&
                    operation.opt("key") is String && operation.opt("text") is String &&
                    (!operation.has("targetKey") || operation.opt("targetKey") is String)
                ) { "ETAP_UI_SLOT_OPERATION_INVALID" }
                val kind = operation.optString("operation")
                require(kind in setOf("add", "replace", "wrap")) { "ETAP_UI_SLOT_OPERATION_INVALID" }
                requireKeys(operation, setOf("slotId", "operation", "key", "text", "targetKey"),
                    if (kind == "add") setOf("slotId", "operation", "key", "text")
                    else setOf("slotId", "operation", "key", "text", "targetKey"))
                require(operation.getString("slotId") == "page.body") { "ETAP_UI_SLOT_INVALID" }
                val key = operation.getString("key")
                require(PAYLOAD_ID.matches(key) && allKeys.add(key)) { "ETAP_UI_SLOT_KEY_INVALID" }
                val targetKey = operation.optString("targetKey")
                if (kind == "add") {
                    require(!operation.has("targetKey")) { "ETAP_UI_SLOT_TARGET_INVALID" }
                    liveKeys.add(key)
                } else {
                    require(targetKey in liveKeys && targetKey != key) { "ETAP_UI_SLOT_TARGET_INVALID" }
                    liveKeys.remove(targetKey)
                    liveKeys.add(key)
                }
                val text = operation.optString("text")
                require(text.isNotBlank() && text.length <= MAX_UI_TEXT_LENGTH) { "ETAP_UI_TEXT_INVALID" }
            }
            }
            page.id
        }
        require(pageIds.distinct().size == pageIds.size) { "ETAP_UI_PAGE_ID_INVALID" }
    }

    private fun isSafeMcpHttpUrl(raw: String): Boolean {
        val url = raw.toHttpUrlOrNull() ?: return false
        if (!url.isHttps || url.username.isNotEmpty() || url.password.isNotEmpty() || url.query != null || url.fragment != null) {
            return false
        }
        val host = url.host.lowercase().trimEnd('.')
        if (host == "localhost" || host.endsWith(".localhost") || host.endsWith(".local")) return false
        if (host.startsWith("127.") || host == "::1" || host == "0.0.0.0") return false
        val octets = host.split('.')
        if (octets.size == 4 && octets.all { it.toIntOrNull() in 0..255 }) {
            val a = octets[0].toInt()
            val b = octets[1].toInt()
            if (a == 10 || a == 0 || a == 127 || (a == 169 && b == 254) ||
                (a == 172 && b in 16..31) || (a == 192 && b == 168) || a >= 224
            ) return false
        }
        return true
    }

    private fun rejectUnsupportedTrustMetadata(json: JSONObject) {
        val unsupportedKey = json.keys().asSequence().firstOrNull { key ->
            val normalized = key.lowercase().replace("_", "").replace("-", "")
            normalized.contains("publisher") ||
                normalized.contains("signer") ||
                normalized.contains("signedby") ||
                normalized.contains("signature") ||
                normalized.contains("signingkey") ||
                normalized.contains("trust") ||
                normalized == "key" || normalized == "keys" ||
                normalized.contains("keyid") ||
                normalized.contains("publickey") ||
                normalized.contains("privatekey") ||
                normalized.contains("verificationkey") ||
                normalized.contains("certificate") ||
                normalized.contains("rotation") ||
                normalized.contains("revocation") ||
                normalized.contains("revoked")
        }
        require(unsupportedKey == null) { "ETAP_TRUST_METADATA_UNSUPPORTED" }
    }

    /**
     * 旧版 DSH 转换没有保留 cordis.patch.yml，会把预设配置塞进 sidecarPlugins[].config。
     * 只要残留 config 同时带有 id/name/description/order 且包本身与 preset 有关，就恢复成 Agent 预设。
     */
    private fun extractLegacyDshAgentPresets(packageJson: JSONObject, manifestId: String, manifestName: String): JSONArray {
        val result = JSONArray()
        val sidecarPlugins = packageJson.optJSONArray("sidecarPlugins") ?: return result
        for (index in 0 until sidecarPlugins.length()) {
            if (result.length() >= MAX_AGENT_PRESETS) break
            val item = sidecarPlugins.optJSONObject(index) ?: continue
            val compat = item.optString("compat").lowercase()
            if (compat.isNotEmpty() && compat !in setOf("cordis", "dsh")) continue
            val config = item.optJSONObject("config") ?: continue
            val id = config.optString("id").trim()
            val name = config.optString("name").trim()
            val description = config.optString("description").trim()
            if (!config.has("order") || id.isEmpty() || name.isEmpty() || description.isEmpty()) continue
            val pluginId = item.optString("id")
            val looksLikePreset = manifestId.contains("preset", ignoreCase = true) ||
                manifestName.contains("preset", ignoreCase = true) ||
                pluginId.contains("preset", ignoreCase = true) ||
                config.has("plugins")
            if (!looksLikePreset || !PAYLOAD_ID.matches(id)) continue
            val descriptor = JSONObject()
                .put("id", id)
                .put("name", name.take(64))
                .put("description", description.take(512))
                .put("order", config.optInt("order", 100 + index).coerceIn(0, 10_000))
            val chatMode = id == "chatmode" || name.contains("聊天")
            if (chatMode) {
                descriptor.put("terminalTools", false)
                    .put("browserTools", true)
                    .put("deviceDirectTools", false)
                    .put("deviceSensitiveReadTools", false)
                    .put("deviceSensitiveActionTools", false)
                    .put("subagentTools", false)
            } else {
                listOf("terminalTools", "browserTools", "deviceDirectTools", "deviceSensitiveReadTools",
                    "deviceSensitiveActionTools", "subagentTools").forEach { key ->
                    if (config.has(key) && !config.isNull(key)) descriptor.put(key, config.optBoolean(key))
                }
            }
            val guidance = config.optString("promptGuidance").trim().ifEmpty { description }
            descriptor.put("promptGuidance", guidance.take(MAX_PROMPT_TEXT_LENGTH))
            result.put(descriptor)
        }
        return result
    }

    private fun requireKeys(json: JSONObject, allowed: Set<String>, required: Set<String>) {
        val keys = json.keys().asSequence().toSet()
        require(keys.all { it in allowed } && keys.containsAll(required)) { "ETAP_PAYLOAD_FIELDS_INVALID" }
    }

    private fun validateJsonStructure(text: String) {
        var index = 0
        fun skipWhitespace() {
            while (index < text.length && text[index].isWhitespace()) index++
        }
        fun parseString(): String {
            val start = index
            index++
            while (index < text.length) {
                when (text[index++]) {
                    '\\' -> index++
                    '\"' -> return JSONObject("{${text.substring(start, index)}:null}").keys().next()
                }
            }
            error("ETAP_JSON_INVALID")
        }
        fun parseValue(depth: Int) {
            skipWhitespace()
            require(depth <= MAX_JSON_DEPTH) { "ETAP_JSON_DEPTH_INVALID" }
            when (text.getOrNull(index)) {
                '{' -> {
                    index++
                    skipWhitespace()
                    val keys = mutableSetOf<String>()
                    if (text.getOrNull(index) == '}') { index++; return }
                    while (true) {
                        skipWhitespace()
                        val key = parseString()
                        require(keys.add(key)) { "ETAP_JSON_DUPLICATE_KEY" }
                        skipWhitespace()
                        require(text.getOrNull(index++) == ':') { "ETAP_JSON_INVALID" }
                        parseValue(depth + 1)
                        skipWhitespace()
                        when (text.getOrNull(index++)) {
                            '}' -> return
                            ',' -> Unit
                            else -> error("ETAP_JSON_INVALID")
                        }
                    }
                }
                '[' -> {
                    index++
                    skipWhitespace()
                    if (text.getOrNull(index) == ']') { index++; return }
                    while (true) {
                        parseValue(depth + 1)
                        skipWhitespace()
                        when (text.getOrNull(index++)) {
                            ']' -> return
                            ',' -> Unit
                            else -> error("ETAP_JSON_INVALID")
                        }
                    }
                }
                '\"' -> parseString()
                null -> error("ETAP_JSON_INVALID")
                else -> {
                    while (index < text.length && text[index] !in charArrayOf(',', '}', ']', ' ', '\n', '\r', '\t')) index++
                }
            }
        }
        parseValue(0)
        skipWhitespace()
        require(index == text.length) { "ETAP_JSON_INVALID" }
    }

    private fun decodeUtf8(bytes: ByteArray): String = Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(bytes))
        .toString()

    private fun validateThemeImageBytes(bytes: ByteArray) {
        require(bytes.size in 1..MAX_THEME_ASSET_BYTES) { "ETAP_THEME_ASSET_SIZE_INVALID" }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        require(bounds.outWidth in 1..MAX_THEME_ASSET_DIMENSION && bounds.outHeight in 1..MAX_THEME_ASSET_DIMENSION) {
            "ETAP_THEME_ASSET_INVALID"
        }
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            ?: error("ETAP_THEME_ASSET_INVALID")
        try {
            require(bitmap.width == bounds.outWidth && bitmap.height == bounds.outHeight) { "ETAP_THEME_ASSET_INVALID" }
        } finally {
            bitmap.recycle()
        }
    }

    internal fun buildSidecarToolScript(pluginId: String, tool: String): String {
        val pluginJson = JSONObject.quote(pluginId)
        val toolJson = JSONObject.quote(tool)
        return """(function () {
  var envelope = hostCall("sidecar.invokePluginTool", { plugin: $pluginJson, tool: $toolJson, args: (args && typeof args === "object") ? args : {} });
  var parsed = JSON.parse(envelope);
  if (!parsed || parsed.ok !== true) {
    var error = parsed && parsed.error ? parsed.error : {};
    throw new Error((error.code || "SIDECAR_CALL_FAILED") + ": " + (error.message || "sidecar tool call failed"));
  }
  return parsed.result;
})()"""
    }

    private fun isSafeResourcePath(path: String): Boolean = path.isNotBlank() && path.length <= 512 &&
        path.split('/').all { it.isNotEmpty() && it != "." && it != ".." }

    private fun isSafeV8ModuleDirectory(name: String): Boolean {
        if (!V8_MODULE_DIRECTORY_PATH.matches(name) || name.length > 200) return false
        return name.dropLast(1).split('/').none { it.isEmpty() || it == "." || it == ".." }
    }

    private fun isSafeV8ModuleFile(name: String): Boolean {
        if (!V8_MODULE_FILE_PATH.matches(name) || name.length > 200) return false
        return name.split('/').none { it.isEmpty() || it == "." || it == ".." }
    }

    private fun isSafeSidecarRelativePath(path: String): Boolean =
        path.isNotEmpty() && path.split('/').all { it.isNotEmpty() && it != "." && it != ".." }

    private fun readBounded(
        input: java.io.InputStream,
        perEntryLimit: Int,
        expanded: IntArray,
    ): ByteArray {
        input.use { source ->
            val output = ByteArrayOutputStream(minOf(perEntryLimit, 8192))
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val count = source.read(buffer)
                if (count < 0) break
                require(output.size() + count <= perEntryLimit) { "ETAP_ENTRY_TOO_LARGE" }
                expanded[0] += count
                require(expanded[0] <= MAX_EXPANDED_BYTES) { "ETAP_EXPANDED_SIZE_INVALID" }
                output.write(buffer, 0, count)
            }
            return output.toByteArray()
        }
    }
}

private fun String.isPublicRuntimeHost(): Boolean {
    val host = lowercase()
    return host.isNotEmpty() && host != "localhost" && !host.endsWith(".localhost") &&
        host != "::1" && !host.startsWith("127.") && !host.startsWith("10.") &&
        !host.startsWith("192.168.") && !host.startsWith("169.254.") &&
        !RUNTIME_PRIVATE_172.containsMatchIn(host)
}

private val RUNTIME_PRIVATE_172 = Regex("^172\\.(1[6-9]|2[0-9]|3[01])\\.")
