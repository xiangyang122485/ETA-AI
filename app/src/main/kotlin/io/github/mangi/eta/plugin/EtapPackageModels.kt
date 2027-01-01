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
