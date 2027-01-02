package io.github.mangi.eta.agent.runtime

import android.content.Context
import android.os.Handler
import android.os.Looper
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.accessibility.AgentAccessibilityKeeper
import io.github.mangi.eta.agent.browser.AgentBrowserSession
import io.github.mangi.eta.agent.browser.BrowserSessionRegistry
import io.github.mangi.eta.agent.device.AgentDeviceProfile
import io.github.mangi.eta.agent.mind.MindDeepResearchRunner
import io.github.mangi.eta.agent.mind.MindPulseSandboxRegistry
import io.github.mangi.eta.agent.mind.ProactiveActionGate
import io.github.mangi.eta.agent.model.AgentComposerDirectives
import io.github.mangi.eta.agent.model.AgentComposerPromptExpander
import io.github.mangi.eta.agent.model.AgentContextReference
import io.github.mangi.eta.agent.model.AgentConversationCodec
import io.github.mangi.eta.agent.model.AgentSessionContextCache
import io.github.mangi.eta.agent.model.AgentMessage
import io.github.mangi.eta.agent.model.AgentMindVaultTarget
import io.github.mangi.eta.agent.model.catalog.AgentConversationToolCatalog
import io.github.mangi.eta.agent.model.catalog.AgentMindToolCatalog
import io.github.mangi.eta.agent.tool.chat.ConversationHistoryTool
import io.github.mangi.eta.data.db.EtaDatabase
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.model.provider.AgentModelExecutionException
import io.github.mangi.eta.agent.model.provider.AgentModelFailure
import io.github.mangi.eta.agent.model.provider.AgentModelMiddleware
import io.github.mangi.eta.agent.model.provider.ProviderClientFactory
import io.github.mangi.eta.agent.model.provider.ProviderRequest
import io.github.mangi.eta.agent.model.provider.ProviderResponse
import io.github.mangi.eta.agent.model.provider.ProviderRequestPurpose
import io.github.mangi.eta.agent.model.provider.AgentHttpClient
import io.github.mangi.eta.agent.model.AgentLoop
import io.github.mangi.eta.agent.plan.TaskPlanStore
import io.github.mangi.eta.agent.imagegen.ImageGenToolCatalog
import io.github.mangi.eta.agent.imagegen.ImageGenToolExecutor
import io.github.mangi.eta.agent.audiogen.AudioGenToolCatalog
import io.github.mangi.eta.agent.audiogen.AudioGenToolExecutor
import io.github.mangi.eta.agent.videogen.VideoGenToolCatalog
import io.github.mangi.eta.agent.videogen.VideoGenToolExecutor
import io.github.mangi.eta.data.repository.AudioGenSettingsRepository
import io.github.mangi.eta.data.repository.VideoGenSettingsRepository
import io.github.mangi.eta.agent.multimodal.PluginMultimodalToolBridge
import io.github.mangi.eta.agent.memory.AgentMemoryContext
import io.github.mangi.eta.agent.memory.AgentMemoryContextBuilder
import io.github.mangi.eta.agent.memory.ConversationMemoryPins
import io.github.mangi.eta.agent.roleplay.CharacterMemoryTools
import io.github.mangi.eta.agent.roleplay.RoleplayRunContext
import io.github.mangi.eta.agent.scheduler.ScheduledTaskRunContext
import io.github.mangi.eta.agent.scheduler.ScheduledTaskToolCatalog
import io.github.mangi.eta.agent.scheduler.ScheduledTaskToolExecutor
import io.github.mangi.eta.agent.subagent.AgentSubagentToolCatalog
import io.github.mangi.eta.agent.subagent.RoleBindingRunContext
import io.github.mangi.eta.agent.subagent.SubagentExecutor
import io.github.mangi.eta.agent.subagent.SubagentProfileCatalog
import io.github.mangi.eta.agent.subagent.SubagentSessionStore
import io.github.mangi.eta.agent.mcp.McpRunSnapshot
import io.github.mangi.eta.agent.mcp.McpOAuth
import io.github.mangi.eta.agent.mcp.McpServerManager
import io.github.mangi.eta.data.model.McpAuthorizationType
import io.github.mangi.eta.data.model.McpProcessHost
import io.github.mangi.eta.data.model.McpProtocolMode
import io.github.mangi.eta.data.model.McpServerSetting
import io.github.mangi.eta.data.model.McpTransportKind
import io.github.mangi.eta.data.repository.McpServerRepository
import io.github.mangi.eta.agent.mcp.McpToolExecutor
import io.github.mangi.eta.agent.mcp.RoutingToolExecutor
import io.github.mangi.eta.kernel.EtaMiddlewareDeniedException
import io.github.mangi.eta.plugin.builtin.NativeFeatures
import io.github.mangi.eta.kernel.EtaMiddlewareOutcome
import io.github.mangi.eta.kernel.EtaMiddlewarePayloads
import io.github.mangi.eta.kernel.EtaMiddlewareResult
import io.github.mangi.eta.kernel.EtaMiddlewareStage
import io.github.mangi.eta.plugin.AgentLifecycleEvent
import io.github.mangi.eta.plugin.AgentLifecycleEventType
import io.github.mangi.eta.plugin.AgentToolContribution
import io.github.mangi.eta.plugin.EtaKernel
import io.github.mangi.eta.plugin.builtin.NativeMcpFeature
import io.github.mangi.eta.plugin.builtin.NativeMemoryFeature
import io.github.mangi.eta.plugin.builtin.NativeSchedulerFeature
import io.github.mangi.eta.plugin.builtin.NativeSubagentFeature
import io.github.mangi.eta.agent.team.AgentTeamToolCatalog
import io.github.mangi.eta.agent.team.SuperAgentRepository
import io.github.mangi.eta.agent.team.SuperAgentToolCatalog
import io.github.mangi.eta.agent.team.TeamNativeToolBridge
import io.github.mangi.eta.agent.team.TeamBoardRepository
import io.github.mangi.eta.agent.team.TeamExecutionContext
import io.github.mangi.eta.plugin.builtin.NativeMultimodalFeature
import io.github.mangi.eta.plugin.PluginCapability
import io.github.mangi.eta.plugin.PluginException
import io.github.mangi.eta.plugin.PluginToolRisk
import io.github.mangi.eta.agent.overlay.AgentOverlayVisibilityPolicy
import io.github.mangi.eta.agent.skill.SkillCompatibilityChecker
import io.github.mangi.eta.agent.skill.SkillContext
import io.github.mangi.eta.agent.skill.SkillIndexService
import io.github.mangi.eta.agent.skill.SkillLoader
import io.github.mangi.eta.agent.skill.SkillRuntime
import io.github.mangi.eta.agent.skill.PublicGitHubSkillSource
import io.github.mangi.eta.agent.tool.AgentLocalTools
import io.github.mangi.eta.agent.tool.AgentToolRequirements
import io.github.mangi.eta.agent.tool.AgentToolCapabilities
import io.github.mangi.eta.agent.tool.PendingSkillConflictCapabilityParser
import io.github.mangi.eta.agent.tool.ToolExecutionDecision
import io.github.mangi.eta.agent.voice.EtaAssistantOverlayService
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.AppStrings
import io.github.mangi.eta.core.safeLogType
import io.github.mangi.eta.data.mind.MindVaultRepository
import io.github.mangi.eta.data.mind.MindVolume
import io.github.mangi.eta.data.model.McpServerSetting
import io.github.mangi.eta.data.model.ScheduledTaskSessionMode
import io.github.mangi.eta.data.repository.AgentMemoryRepository
import io.github.mangi.eta.data.repository.ImageGenSettingsRepository
import io.github.mangi.eta.data.repository.McpServerRepository
import io.github.mangi.eta.data.repository.RuntimeConfigRepository
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import io.github.mangi.eta.agent.runtime.archive.AgentExternalArchivePayload
import io.github.mangi.eta.agent.runtime.archive.AgentRunArchiveStore
import io.github.mangi.eta.agent.runtime.archive.AgentRunCheckpointRecorder
import io.github.mangi.eta.agent.runtime.archive.AgentRunCheckpointStore
import io.github.mangi.eta.agent.runtime.archive.recoveryProjection
import io.github.mangi.eta.agent.runtime.ipc.AgentEvent
import io.github.mangi.eta.agent.runtime.ipc.AgentRuntimeWire
import io.github.mangi.eta.agent.runtime.ipc.AgentUiHandoffPayload
import java.io.File

internal fun AgentEvent.toPluginLifecycleEvent(sessionId: String, runId: String): AgentLifecycleEvent? {
    val type = when (this) {
        is AgentEvent.RunStarted -> AgentLifecycleEventType.RUN_STARTED
        is AgentEvent.RunFinished -> AgentLifecycleEventType.RUN_FINISHED
        is AgentEvent.RunFailed -> AgentLifecycleEventType.RUN_FAILED
        is AgentEvent.ContextCompaction -> when (phase) {
            AgentEvent.ContextCompaction.PHASE_STARTED -> AgentLifecycleEventType.COMPACTION_STARTED
            AgentEvent.ContextCompaction.PHASE_COMPLETED -> AgentLifecycleEventType.COMPACTION_FINISHED
            else -> return null
        }
        is AgentEvent.RoundStarted -> AgentLifecycleEventType.ROUND_STARTED
        is AgentEvent.ProviderRequestStarted -> AgentLifecycleEventType.MODEL_REQUEST_STARTED
        is AgentEvent.ProviderResponseStarted -> AgentLifecycleEventType.MODEL_RESPONSE_STARTED
        is AgentEvent.AssistantReceived -> AgentLifecycleEventType.ASSISTANT_RECEIVED
        is AgentEvent.ToolStarted -> AgentLifecycleEventType.TOOL_STARTED
        is AgentEvent.ToolFinished -> AgentLifecycleEventType.TOOL_FINISHED
        else -> return null
    }
    val round = when (this) {
        is AgentEvent.RunFinished -> round
        is AgentEvent.RoundStarted -> round
        is AgentEvent.ProviderRequestStarted -> round
        is AgentEvent.ProviderResponseStarted -> round
        is AgentEvent.AssistantReceived -> round
        is AgentEvent.ToolStarted -> round
        is AgentEvent.ToolFinished -> round
        else -> null
    }
    val toolName = when (this) {
        is AgentEvent.ToolStarted -> name
        is AgentEvent.ToolFinished -> name
        else -> null
    }
    val success = when (this) {
        is AgentEvent.ToolFinished -> success
        else -> null
    }
    return AgentLifecycleEvent(
        sessionId = sessionId,
        runId = runId,
        type = type,
        round = round,
        toolName = toolName,
        success = success,
    )
}

private const val MIDDLEWARE_MAX_BEFORE_ATTEMPTS = 3
private const val MIDDLEWARE_MAX_RETRY_DELAY_MS = 1_000

private fun safeRunMiddleware(
    executionId: String,
    stage: EtaMiddlewareStage,
    payloadJson: String,
    round: Int? = null,
    toolName: String? = null,
    attempt: Int = 1,
): EtaMiddlewareResult = try {
    EtaKernel.middleware.run(
        stage = stage,
        executionId = executionId,
        payloadJson = payloadJson,
        round = round,
        toolName = toolName,
        attempt = attempt.coerceIn(1, 8),
    )
} catch (failure: Throwable) {
    AndroidAgentLogger.warn(
        "Agent middleware failed: stage=${stage.name}, type=${failure.safeLogType()}",
    )
    EtaMiddlewareResult(EtaMiddlewareOutcome.Continue, payloadJson, 0, listOf(failure.javaClass.simpleName))
}

private fun runBeforeMiddlewareWithRetry(
    executionId: String,
    stage: EtaMiddlewareStage,
    payloadJson: String,
    round: Int? = null,
    toolName: String? = null,
): EtaMiddlewareResult {
    var attempt = 1
    while (true) {
        val result = safeRunMiddleware(executionId, stage, payloadJson, round, toolName, attempt)
        val outcome = result.outcome
        if (outcome !is EtaMiddlewareOutcome.Retry) return result
        if (attempt >= MIDDLEWARE_MAX_BEFORE_ATTEMPTS) {
            AndroidAgentLogger.warn("Agent middleware retry exhausted: stage=${stage.name}, attempt=$attempt")
            return result
        }
        val delay = outcome.delayMs.coerceIn(0, MIDDLEWARE_MAX_RETRY_DELAY_MS)
        if (delay > 0) runCatching { Thread.sleep(delay.toLong()) }
        attempt += 1
    }
}

private fun middlewareDenyJson(code: String, message: String): String = JSONObject()
    .put("ok", false)
    .put("code", code)
    .put("message", message)
    .toString()

private fun applyModelRequestOverride(request: ProviderRequest, payloadJson: String): ProviderRequest {
    val payload = runCatching { JSONObject(payloadJson) }.getOrNull() ?: return request
    val append = payload.optString("system_prompt_append").takeIf { it.isNotBlank() }
    val nextOutput = payload.optInt("max_output_tokens", -1).takeIf { it in 1..1_000_000 }
    if (append == null && nextOutput == null) return request
    val config = if (nextOutput != null) request.config.copy(maxOutputTokens = nextOutput) else request.config
    val messages = if (append != null) {
        val text = append.take(EtaMiddlewarePayloads.MAX_EMBEDDED_TEXT_CHARS)
        JSONArray().also { array ->
            array.put(JSONObject().put("role", "system").put("content", text))
            for (index in 0 until request.messages.length()) array.put(request.messages.opt(index))
        }
    } else request.messages
    return request.copy(config = config, messages = messages)
}

private fun applyModelResponseOverride(
    response: ProviderResponse,
    payloadJson: String,
): ProviderResponse {
    val hasToolCalls = response.assistantMessage.optJSONArray("tool_calls")?.length()?.let { it > 0 } == true
    if (hasToolCalls) return response
    val next = runCatching { JSONObject(payloadJson) }.getOrNull()?.optString("content") ?: return response
    if (next == response.assistantMessage.optString("content")) return response
    return response.copy(assistantMessage = JSONObject(response.assistantMessage.toString()).put("content", next))
}

/**
 * 单次 Runtime run 的阻塞执行器。
 *
 * 它只拥有模型、工具和终态提交，不持有 Service、Messenger、Compose 或 WindowManager 状态。
 * 所有外部副作用都通过窄回调交回宿主。
 */
internal class AgentRuntimeRunExecutor(
    context: Context,
    private val currentPermissions: () -> AgentRuntimePolicy.Permissions,
    private val snapshotRequest: (AgentRuntimeWire.RunRequest) -> AgentRuntimeWire.RunRequest,
    private val guiControl: GuiControlCoordinator,
    private val onAcceptedEvent: (AgentEvent, EntrySurfaceGuard?) -> Unit,
    private val persistArtifacts: (
        AgentRuntimeWire.RunRequest,
        AgentRuntimeWire.RunResult,
        List<AgentEvent>,
    ) -> Unit,
) {
    data class Outcome(
        val result: AgentRuntimeWire.RunResult,
        val entrySurfaceGuard: EntrySurfaceGuard?,
        val completedRequest: AgentRuntimeWire.RunRequest? = null,
        val response: AgentModelClient.ModelResponse.Text? = null,
        val shouldUpdateHost: Boolean,
    )

    private val appContext = context.applicationContext

    fun execute(
        session: AgentRuntimeSession,
        request: AgentRuntimeWire.RunRequest,
    ): Outcome {
        val runController = session.controller
        val handoverGate = AgentHandoverToolGate(request.runId, isCancelled = { runController.isCancelled })
        val archivedEvents = AgentRunArchiveStore.createEventBuffer(request.handoff)
        var entrySurfaceGuard: EntrySurfaceGuard? = null
        var toolExecutor: AutoCloseable? = null
        var toolsBinding: AgentRunController.ResourceBinding? = null
        var steeringBinding: AgentRunController.ResourceBinding? = null
        var guiRun: GuiControlCoordinator.RunControl? = null
        var browserBinding: AutoCloseable? = null
        var disposableBrowserKey: String? = null
        var isolatedProactiveBrowser: AgentBrowserSession? = null
        val proactiveBrowserDisposeRequested = java.util.concurrent.atomic.AtomicBoolean(false)
        var pulseGate: ProactiveActionGate? = null
        var response: AgentModelClient.ModelResponse.Text? = null
        var cancelled = false
        var checkpointRecorder: AgentRunCheckpointRecorder? = null
        val timing = AgentRunTiming(AndroidAgentLogger)
        val evolutionEnabled = Prefs.isEnabled(Prefs.Keys.AGENT_EVOLUTION_ENABLED)
        val evolutionFailureLessons = if (!evolutionEnabled) emptyList() else runCatching {
            EvolutionRuntime.createLessonStore(appContext).active()
                .filter { it.kind == EvolutionLessonKind.Failure }
                .sortedWith(compareByDescending<io.github.mangi.eta.agent.evolution.EvolutionLesson> { it.hits }
                    .thenByDescending { it.lastSeenMillis })
                .take(12)
        }.getOrDefault(emptyList())
        val evidenceCollector = EvolutionEvidenceCollector(request.runId, System.currentTimeMillis())
            .also { it.firstUserMessage(request.prompt) }
        // 补充指令只走控制器入队，不经过模型事件的 complete 回调；直接从接收点接进证据账，
        // 否则「用户中途纠正」永远到不了触发判定。
        steeringBinding = runController.observeSteering { text -> evidenceCollector.userCorrection(text) }

        // 失败清理需要在 try 外拿到会话 id。
        var memoryConversationId: String? = null
        val result = try {
            val beforeRun = runBeforeMiddlewareWithRetry(
                executionId = request.runId,
                stage = EtaMiddlewareStage.BEFORE_RUN,
                payloadJson = EtaMiddlewarePayloads.beforeRun(
                    runId = request.runId,
                    sessionId = request.effectiveModelSessionId,
                    operation = request.operation,
                    prompt = request.prompt,
                ),
            )
            when (val outcome = beforeRun.outcome) {
                is EtaMiddlewareOutcome.Deny -> throw EtaMiddlewareDeniedException(outcome.code, outcome.message)
                is EtaMiddlewareOutcome.Replace -> AndroidAgentLogger.info(
                    "Agent middleware BEFORE_RUN replace is observation-only: handlers=${beforeRun.handlersRun}",
                )
                else -> Unit
            }
            val contextWindow = request.config.knownContextWindow
            checkpointRecorder = AgentRunCheckpointRecorder.create(appContext, request)
            entrySurfaceGuard = EntrySurfaceGuard.from(
                handoff = request.handoff,
                logger = AndroidAgentLogger,
                etaVoiceSurfaceDismissal = {
                    EtaAssistantOverlayService.dismissForForegroundOperation(appContext)
                },
            )
            val skillIndexService = SkillRuntime.createIndexService(appContext)
            val skillLoader = SkillRuntime.createLoader(appContext)
            val skillResourceReader = SkillRuntime.createResourceReader(appContext)
            val skillPackageInstaller = SkillRuntime.createPackageInstaller(appContext)
            val githubSkillSource = PublicGitHubSkillSource(
                cacheRoot = appContext.cacheDir,
                baseClient = AgentHttpClient.client,
                sharedCache = PublicGitHubSkillSource.processCache,
            )
            val skillContext = runCatching {
                SkillContext(
                    installedSkills = skillIndexService.listInstalledSkills()
                        .filter { SkillCompatibilityChecker.evaluate(it).available },
                )
            }.getOrElse { error ->
                AndroidAgentLogger.warn("Agent skill index load skipped: type=${error.safeLogType()}")
                SkillContext.EMPTY
            }
            val memoryEnabled = runBlocking { AgentMemoryRepository.isEnabled() }
            val uiPayload = request.handoff
                ?.takeIf { it.source == AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE }
                ?.let { AgentUiHandoffPayload.from(it.payload) }
            val scheduledRunContext = request.handoff
                ?.takeIf { it.source == AgentRuntimeWire.SCHEDULED_TASK_HANDOFF_SOURCE }
                ?.let { AgentExternalArchivePayload.from(it.payload)?.adapterPayload }
                ?.let(ScheduledTaskRunContext::fromAdapterPayload)
            val conversationId = uiPayload?.conversationId
                ?.takeIf { it.isNotBlank() }
            memoryConversationId = conversationId
            val roleplayContext = conversationId?.let { id ->
                runBlocking { RoleplayRunContext.resolve(appContext, id, contextWindow, memoryEnabled) }
            }
            // 角色会话由人物卡定型，会话角色只在非角色扮演时注入。
            val roleProfile = if (roleplayContext == null) {
                scheduledRunContext?.roleId?.let { SubagentProfileCatalog.get(it) }
                    ?: conversationId?.let { runBlocking { RoleBindingRunContext.profileForConversation(appContext, it) } }
            } else null
            val roleGuidance = roleProfile?.let(RoleBindingRunContext::guidanceFor)
            // 角色声明的 Skill 白名单只收窄索引；未声明时原样放行。
            val effectiveSkillContext = if (roleProfile?.skillIds == null) {
                skillContext
            } else {
                SkillContext(
                    installedSkills = skillContext.installedSkills.filter { roleProfile.allowsSkill(it.id) },
                    missingAppsBySkillId = skillContext.missingAppsBySkillId
                        .filterKeys { roleProfile.allowsSkill(it) },
                )
            }
            val effectivePluginSkills = effectiveSkillContext.installedSkills.filter {
                it.source.startsWith("plugin:")
            }
            if (request.operation == AgentRuntimeWire.OP_REWRITE_REPLY) {
                require(roleplayContext != null) {
                    AppStrings.get(R.string.runtime_err_rewrite_roleplay_only, "只有角色会话可以改写角色回复")
                }
                val target = request.rewriteTargetMessageId?.takeIf { it.isNotBlank() && it.length <= 256 }
                    ?: throw IllegalArgumentException(
                        AppStrings.get(R.string.runtime_err_rewrite_target_missing, "缺少有效的角色回复目标")
                    )
                require(runBlocking {
                    EtaDatabase.get(appContext).conversationDao().hasAssistantMessage(conversationId, target)
                }) {
                    AppStrings.get(
                        R.string.runtime_err_rewrite_target_not_found,
                        "角色回复目标不存在或不属于当前会话",
                    )
                }
            }
            val characterMemoryTools = roleplayContext?.let { roleplay ->
                CharacterMemoryTools(appContext, roleplay.characterId) {
                    runBlocking { AgentMemoryRepository.isEnabled() }
                }
            }
            val memoryContext = if (memoryEnabled) {
                runCatching {
                    ConversationMemoryPins.contextFor(
                        conversationId = conversationId,
                        snapshot = AgentMemoryRepository.snapshot(),
                        contextWindow = request.config.contextWindow,
                    )
                }.getOrElse { throwable ->
                    AndroidAgentLogger.warnThrottled("agent_memory_context_failed") {
                        "Agent memory context unavailable: type=${throwable.safeLogType()}"
                    }
                    AgentMemoryContextBuilder.unavailable(
                        contextWindow = request.config.contextWindow,
                        reason = AgentMemoryContextBuilder.readFailureReason(throwable),
                    )
                }
            } else {
                AgentMemoryContext.DISABLED
            }
            timing.mark("memory")
            if (request.config.terminalTools || request.config.deviceDirectTools) {
                // 启动探测由 App 拥有；模型首轮等待其结果，并在历史曾授权但临时未就绪时自动复检。
                runController.throwIfCancelled()
                io.github.mangi.eta.agent.device.RootAccess.awaitOrRetryIfPreviouslyGranted(appContext)
            }
            timing.mark("root")
            val pendingSkillConflict = PendingSkillConflictCapabilityParser.parse(request.history)
            val isMindPulseRun = request.handoff?.source == AgentRuntimeWire.ETA_MIND_PULSE_HANDOFF_SOURCE
            if (isMindPulseRun) {
                pulseGate = MindPulseSandboxRegistry.get(request.runId)?.gate
                    ?: ProactiveActionGate(initiallyTainted = true)
            }
            val mcpSnapshot = if (isMindPulseRun || scheduledRunContext?.capabilities?.mcpTools == false) {
                McpRunSnapshot.EMPTY
            } else {
                runBlocking {
                    runCatching {
                        McpRunSnapshot.load(
                            isCancelled = { runController.isCancelled },
                            waitForRefresh = false,
                        )
                    }.getOrElse { throwable ->
                        AndroidAgentLogger.warnThrottled("agent_mcp_snapshot_failed") {
                            "MCP tool snapshot unavailable: type=${throwable.safeLogType()}"
                        }
                        McpRunSnapshot.EMPTY
                    }
                }
            }
            timing.mark("mcp")
            // 角色的 MCP 白名单只收窄本轮目录；未声明时原样放行。
            val effectiveMcpSnapshot = if (roleProfile?.mcpServers == null) {
                mcpSnapshot
            } else {
                val allowedServers = roleProfile.mcpServers
                McpRunSnapshot(
                    tools = mcpSnapshot.tools.filter { it.server.name in allowedServers },
                    usageNotes = mcpSnapshot.usageNotes.filter { it.serverName in allowedServers },
                    idleServers = mcpSnapshot.idleServers.filter { it in allowedServers },
                )
            }
            val mcpTools = JSONArray().also(effectiveMcpSnapshot::appendModelTools)
            val browserKey = AgentConversationIdentity.fromHandoff(request.handoff, request.runId)
            val targetBrowserSession = if (isMindPulseRun) {
                lateinit var proactiveSession: AgentBrowserSession
                proactiveSession = AgentBrowserSession(
                    onIdle = {
                        if (proactiveBrowserDisposeRequested.get()) {
                            Handler(Looper.getMainLooper()).post {
                                runCatching {
                                    if (proactiveSession.releaseIdlePage(dispose = true)) {
                                        io.github.mangi.eta.agent.browser.BrowserWebViewController
                                            .clearIsolatedProfileData(ProactiveActionGate.ISOLATED_BROWSER_PROFILE)
                                    }
                                }
                            }
                        }
                    },
                    isolatedProfileName = ProactiveActionGate.ISOLATED_BROWSER_PROFILE,
                )
                isolatedProactiveBrowser = proactiveSession
                proactiveSession
            } else {
                browserBinding = BrowserSessionRegistry.acquireRun(browserKey, request.runId)
                if (shouldDisposeBrowserSessionOnFinish(request.handoff, browserKey, scheduledRunContext)) {
                    disposableBrowserKey = browserKey
                }
                BrowserSessionRegistry.get(browserKey)
            }
            guiRun = if (isMindPulseRun) {
                null
            } else {
                guiControl.openRun(request.runId, runController) { status ->
                    acceptEvent(
                        session, AgentEvent.GuiControlChanged(status), archivedEvents,
                        entrySurfaceGuard, checkpointRecorder,
                    )
                }
            }
            fun createLocalTools(
                targetBrowserRunId: String,
                targetBrowserSession: io.github.mangi.eta.agent.browser.AgentBrowserSession? = null,
                targetBrowserSessionProvider: (() -> io.github.mangi.eta.agent.browser.AgentBrowserSession)? = null,
                targetGuiControl: GuiControlCoordinator.RunControl?,
                targetConversationId: String? = null,
            ): AgentLocalTools = AgentLocalTools(
                context = appContext,
                logger = AndroidAgentLogger,
                browserRunId = request.runId,
                sharedPlanStore = planLedger,
                connectorConversationId = memoryConversationId,
                browserSession = BrowserSessionRegistry.get(browserKey),
                guiControl = guiRun,
                beforeToolDispatch = handoverGate::beforeTool,
                imageBudgetProvider = {
                    io.github.mangi.eta.agent.media.ModelImageBudget.forProviderType(request.config.providerType)
                },
                browserToolsEnabled = {
                    request.config.browserTools && currentPermissions().browserTools
                },
                terminalToolsEnabled = {
                    request.config.terminalTools && currentPermissions().terminalTools
                },
                deviceDirectToolsEnabled = {
                    request.config.deviceDirectTools && currentPermissions().deviceDirectTools
                },
                deviceSensitiveReadToolsEnabled = {
                    request.config.deviceSensitiveReadTools &&
                        currentPermissions().deviceSensitiveReadTools
                },
                deviceSensitiveActionToolsEnabled = {
                    request.config.deviceSensitiveActionTools &&
                        currentPermissions().deviceSensitiveActionTools
                },
                supportsImageInput = { request.config.supportsImageInput },
                memoryToolsEnabled = {
                    runBlocking { AgentMemoryRepository.isEnabled() }
                },
                memoryWritable = roleplayContext == null,
                knowledgeToolsEnabled = {
                    io.github.mangi.eta.config.Prefs.isEnabled(
                        io.github.mangi.eta.config.Prefs.Keys.AGENT_KNOWLEDGE_TOOLS
                    )
                },
                knowledgeWritable = roleplayContext == null,
                cloudDriveToolsEnabled = {
                    io.github.mangi.eta.config.Prefs.isEnabled(
                        io.github.mangi.eta.config.Prefs.Keys.AGENT_CLOUD_DRIVE_TOOLS
                    )
                },
                screenshotExcludedPackages = {
                    entrySurfaceGuard?.consumeScreenshotExcludedPackages().orEmpty()
                },
                beforeToolExecution = { toolName ->
                    val requiresAccessibility =
                        AgentToolRequirements.requiresAccessibility(toolName)
                    if (
                        !requiresAccessibility &&
                        !AgentOverlayVisibilityPolicy.requiresEntrySurfaceDismissal(toolName)
                    ) {
                        ToolExecutionDecision.Allow
                    } else {
                        val accessibility = if (requiresAccessibility) {
                            AgentAccessibilityKeeper.ensureEnabledForGuiOperation(appContext)
                        } else {
                            null
                        }
                        when {
                            accessibility != null && !accessibility.available ->
                                ToolExecutionDecision.Reject(
                                    code = accessibility.code,
                                    message = accessibility.message,
                                )
                            entrySurfaceGuard?.dismissOnce() == false ->
                                ToolExecutionDecision.Reject(
                                    code = "ENTRY_SURFACE_NOT_READY",
                                    message = "入口窗口关闭未完成；本次工具未执行，请勿在当前任务中重复调用",
                                )
                            else -> ToolExecutionDecision.Allow
                        }
                    }
                },
                skillIndexService = skillIndexService,
                skillLoader = skillLoader,
                skillResourceReader = skillResourceReader,
                pluginSkillEntriesProvider = { effectivePluginSkills },
                githubSkillSource = githubSkillSource,
                skillPackageInstaller = skillPackageInstaller,
                runAvailableSkillIds = effectiveSkillContext.installedSkills.mapTo(mutableSetOf()) { it.id },
                pendingSkillConflict = pendingSkillConflict,
                toolCatalogProvider = { runToolCatalog.get() },
                guiFunctionStore = guiFunctionStore,
                virtualDisplayEnabled = { currentPermissions().virtualDisplay },
                terminalExecutionContextOverride = effectiveTerminalContext,
                conversationId = targetConversationId,
            )

            val interactiveConversationId = conversationId?.takeIf {
                request.operation == AgentRuntimeWire.OP_CHAT &&
                    request.handoff?.source == AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE
            }
            val executor = createLocalTools(
                targetBrowserRunId = request.runId,
                targetBrowserSession = targetBrowserSession,
                targetGuiControl = guiRun,
                targetConversationId = interactiveConversationId,
            )
            val baseTerminalContext = executor.terminalExecutionContext
            val projectContext = conversationId?.let { id ->
                runBlocking { io.github.mangi.eta.agent.project.ProjectRunContext.resolve(appContext, id, baseTerminalContext) }
            }
            val effectiveTerminalContext = projectContext?.applyTo(baseTerminalContext) ?: baseTerminalContext
            val routingExecutor = RoutingToolExecutor(
                local = executor,
                mcp = McpToolExecutor(mcpSnapshot, appContext),
            )
            toolExecutor = routingExecutor
            toolsBinding = runController.register(routingExecutor::close)
            timing.mark("tools")
            timing.preparationFinished(effectiveSkillContext.installedSkills.size)
            // 手动压缩复用主会话工具目录以保持 Provider 前缀缓存，必须暴露与 OP_CHAT 一致的 conversation_history。
            val trustedDirectives = resolveTrustedComposerDirectives(request)
            val historyTool = if (!isMindPulseRun && supportsHistoryTool(request.operation)) {
                val crossConversationLoader: (String) -> List<AgentModelClient.ConversationMessage>? = { targetId ->
                    loadStoredConversation(targetId)?.messages
                }
                val id = conversationId
                if (id != null) {
                    ConversationHistoryTool(
                        currentConversationId = id,
                        conversationLoader = crossConversationLoader,
                    ) {
                        val checkpoint = runBlocking { EtaDatabase.get(appContext).conversationDao().contextCheckpoint(id) }
                        val journal = AgentConversationCodec.decodeTranscript(checkpoint?.journalJson)
                            .ifEmpty { AgentConversationCodec.decodeTranscript(checkpoint?.historyJson) }
                        journal + session.transcript
                    }
                } else {
                    val baseHistory = request.history + listOfNotNull(
                        request.prompt.takeIf { it.isNotBlank() || request.images.isNotEmpty() }?.let { prompt ->
                            AgentModelClient.buildUserHistoryMessage(prompt, request.images)
                                .copy(messageId = "user-${request.runId}")
                        },
                    )
                    ConversationHistoryTool(
                        currentConversationId = null,
                        conversationLoader = crossConversationLoader,
                    ) { baseHistory + session.transcript }
                }
            } else null
            val approvalMode = Prefs.agentApprovalMode()
            val autoReviewProvider by lazy { ProviderClientFactory.getClient(request.config) }
            val autoReviewApprovedCallIds = java.util.Collections.newSetFromMap(
                java.util.concurrent.ConcurrentHashMap<String, Boolean>()
            )
            val autoReviewRejectStreak = java.util.concurrent.atomic.AtomicInteger(0)
            val latestAutoReviewUserRequest = request.prompt.ifBlank {
                request.history.lastOrNull { it.role == "user" }?.content.orEmpty()
            }
            val recentAutoReviewUserMessages = request.history
                .asSequence()
                .filter { it.role == "user" && it.content.isNotBlank() }
                .map { it.content }
                .toList()
                .takeLast(3)
            val recentAutoReviewAssistantMessages = request.history
                .asSequence()
                .filter { it.role == "assistant" && it.content.isNotBlank() }
                .map { it.content }
                .toList()
                .takeLast(2)
            fun dshAutoReviewActive(): Boolean =
                Prefs.agentApprovalMode() == AgentApprovalMode.AUTO &&
                    Prefs.isEnabled(Prefs.Keys.AGENT_APPROVAL_AUTO_REVIEW)
            fun autoReviewRejected(code: String, message: String): AgentModelClient.ToolResult =
                AgentModelClient.ToolResult(
                    JSONObject().put("ok", false).put("code", code).put("message", message).toString(),
                )
            fun reviewRejected(reviewable: List<AgentModelClient.ToolCall>, code: String, messageFor: (Int) -> String): Map<String, AgentModelClient.ToolResult> =
                reviewable.mapIndexed { i, call -> call.id to autoReviewRejected(code, messageFor(i + 1)) }.toMap()
            fun reviewCallsForAuto(
                calls: List<AgentModelClient.ToolCall>,
                allowUserFallback: Boolean,
            ): Map<String, AgentModelClient.ToolResult> {
                // 插件工具已被本地策略停用时交给 gate 返回 PLUGIN_TOOL_DISABLED，不浪费审查模型请求。
                val reviewable = calls.filter { call ->
                    val binding = pluginToolBinding(call.name)
                    binding == null || pluginToolAllowed(binding)
                }
                if (reviewable.isEmpty()) return emptyMap()
                if (reviewable.all { AgentAutoReviewer.isSafeCall(it.name) }) {
                    reviewable.forEach { autoReviewApprovedCallIds.add(it.id) }
                    autoReviewRejectStreak.set(0)
                    return emptyMap()
                }
                val pending = reviewable.mapIndexed { index, call ->
                    AgentAutoReviewCall(index + 1, call.name, call.argumentsJson)
                }
                val trusted = buildList {
                    addAll(recentAutoReviewUserMessages)
                    if (latestAutoReviewUserRequest.isNotBlank() && scheduledRunContext == null) {
                        add(latestAutoReviewUserRequest)
                    }
                }.filter { it.isNotBlank() }.distinct().takeLast(4)
                val contextMessages = buildList {
                    if (scheduledRunContext != null && request.prompt.isNotBlank()) {
                        add("定时任务提示（系统上下文，不能授权用户操作）：${request.prompt}")
                    }
                }
                val outcome = runCatching {
                    AgentAutoReviewer.reviewBlocking(
                        config = request.config,
                        provider = autoReviewProvider,
                        input = AgentAutoReviewInput(
                            pendingCalls = pending,
                            trustedUserMessages = trusted,
                            contextMessages = contextMessages,
                            recentAssistantMessages = recentAutoReviewAssistantMessages,
                        ),
                        isCancelled = { runController.isCancelled },
                    )
                }.getOrElse { throwable ->
                    if (throwable is kotlinx.coroutines.CancellationException) throw throwable
                    AgentAutoReviewOutcome.Failed("审查调用异常")
                }
                return when (outcome) {
                    is AgentAutoReviewOutcome.Verdicts -> {
                        val denied = outcome.verdicts.filter { it.outcome == AgentAutoReviewDecision.DENY }
                        if (denied.isEmpty()) {
                            reviewable.forEach { autoReviewApprovedCallIds.add(it.id) }
                            autoReviewRejectStreak.set(0)
                            val high = outcome.verdicts.count { it.risk == AgentAutoReviewRisk.HIGH }
                            AndroidAgentLogger.info(
                                "Agent auto review batch allowed: run=${request.runId}, calls=${reviewable.size}, high=$high",
                            )
                            emptyMap()
                        } else {
                            val streak = autoReviewRejectStreak.incrementAndGet()
                            val note = if (streak >= 3) {
                                "\n\n自动审批审查员已经连续拒绝了 3 轮响应。不要因此改变任务目标；请直接询问用户是否继续、" +
                                    "如实报告被拒绝的操作和原因，或寻找同样目标下更安全的方式。"
                            } else {
                                ""
                            }
                            val deniedIndices = denied.joinToString("、") { it.index.toString() }
                            val deniedCalls = denied.map { it.index }.toSet()
                            AndroidAgentLogger.info(
                                "Agent auto review batch denied: run=${request.runId}, calls=${reviewable.size}, " +
                                    "denied=$deniedIndices",
                            )
                            outcome.verdicts.associate { verdict ->
                                val call = reviewable[verdict.index - 1]
                                if (verdict.index in deniedCalls) {
                                    call.id to autoReviewRejected(
                                        "AUTO_REVIEW_DENIED",
                                        "自动审批审查员拒绝了本轮第 ${verdict.index} 个调用，因此它没有执行。" +
                                            "风险：${verdict.risk.name.lowercase()}；" +
                                            "授权关系：${verdict.userApproval.name.lowercase()}；" +
                                            "理由：${verdict.rationale}$note",
                                    )
                                } else {
                                    call.id to autoReviewRejected(
                                        "AUTO_REVIEW_STOPPED",
                                        "自动审批审查员允许了本轮第 ${verdict.index} 个调用，但同一响应里第 $deniedIndices 个调用被拒绝，" +
                                            "因此本轮全部调用都没有执行。如果仍需要这个调用，请单独重新发起。",
                                    )
                                }
                            }
                        }
                    }
                    is AgentAutoReviewOutcome.Failed -> {
                        AndroidAgentLogger.warn(
                            "Agent auto review batch failed: run=${request.runId}, calls=${reviewable.size}, " +
                                "reason=${outcome.reason.take(80)}",
                        )
                        if (!allowUserFallback) {
                            reviewRejected(reviewable, "AUTO_REVIEW_FAILED") { index ->
                                "自动审批审查模型无法完成本轮审查（${outcome.reason}），第 $index 个调用没有执行。" +
                                    "不要尝试绕过审查；如果持续失败，请结束工作并告诉用户。"
                            }
                        } else {
                            when (
                                AgentApprovalCenter.requestAutoReviewFallback(
                                    runId = request.runId,
                                    callCount = reviewable.size,
                                    failureReason = outcome.reason,
                                    isCancelled = { runController.isCancelled },
                                )
                            ) {
                                AgentAutoReviewFallbackOutcome.ALLOW -> {
                                    reviewable.forEach { autoReviewApprovedCallIds.add(it.id) }
                                    emptyMap()
                                }
                                else -> reviewRejected(reviewable, "AUTO_REVIEW_USER_REJECTED") { index ->
                                    "自动审批审查模型无法完成本轮审查（${outcome.reason}），且用户没有允许跳过审查，" +
                                        "因此第 $index 个调用没有执行。"
                                }
                            }
                        }
                    }
                }
            }
            // 审批门对「主模型」和「Subagent 内部工具」用同一份判定：Subagent 只换模型与工具白名单，
            // 不换权限——否则并发派发就成了绕过审批的后门。
            val gateToolCall: (AgentModelClient.ToolCall) -> AgentModelClient.ToolResult? = gate@ { rawCall ->
                // mcp_call 只是大目录入口：审批与交接按内层工具判断，"总是允许"也只记住这一个工具。
                val pluginBinding = pluginToolBinding(rawCall.name)
                if (pluginBinding != null && !pluginToolAllowed(pluginBinding)) {
                    return@gate AgentModelClient.ToolResult(
                        JSONObject()
                            .put("ok", false)
                            .put("code", "PLUGIN_TOOL_DISABLED")
                            .put("message", "插件工具 ${rawCall.name} 当前不在允许范围内，本次未执行")
                            .toString(),
                    )
                }
                val call = run {
                    if (rawCall.name != McpRunSnapshot.DIRECTORY_CALL_TOOL) return@run rawCall
                    val target = effectiveMcpSnapshot.resolveRequested(rawCall.name, rawCall.argumentsJson)
                        ?: return@run rawCall
                    val parsed = runCatching {
                        org.json.JSONObject(rawCall.argumentsJson.ifBlank { "{}" })
                    }.getOrNull() ?: return@run rawCall
                    val innerArguments = when (val value = parsed.opt("arguments")) {
                        is org.json.JSONObject -> value.toString()
                        is String -> value.ifBlank { "{}" }
                        else -> "{}"
                    }
                    rawCall.copy(name = target.modelName, argumentsJson = innerArguments)
                }
                handoverGate.beforeTool(call)?.let { return@gate it }
                var approvedByAutoReview = false
                if (dshAutoReviewActive()) {
                    if (call.id in autoReviewApprovedCallIds) {
                        approvedByAutoReview = true
                    } else {
                        // 主模型已在响应级预检里审过；到这里还没有标记的通常是 Subagent 内部调用或预检之外路径，
                        // 按单调用同一套 DSH 规则补审，绝不静默绕过。
                        val rejected = reviewCallsForAuto(
                            calls = listOf(call),
                            allowUserFallback = scheduledRunContext == null &&
                                request.operation == AgentRuntimeWire.OP_CHAT,
                        )
                        rejected[call.id]?.let { return@gate it }
                        approvedByAutoReview = call.id in autoReviewApprovedCallIds
                    }
                }
                val approval = AgentApprovalCenter.gate(
                    mode = Prefs.agentApprovalMode(),
                    runId = request.runId,
                    toolCall = call,
                    isCancelled = { runController.isCancelled },
                    mainScreenReturnAllowed = VirtualScreenCoordinator.settingsState.value.allowMainScreenReturn,
                    mcpTool = effectiveMcpSnapshot.resolveRequested(call.name, call.argumentsJson)?.let { tool ->
                        McpToolApprovalInfo(
                            serverName = tool.server.name,
                            toolName = tool.definition.name,
                            toolTitle = tool.definition.title,
                            readOnlyHint = tool.definition.readOnlyHint,
                        )
                    },
                    pluginName = pluginBinding?.ownerId,
                    pluginRisk = pluginBinding
                        ?.takeUnless { it.contribution.trustedNative }
                        ?.contribution
                        ?.risk,
                    approvedByAutoReview = approvedByAutoReview,
                    onWait = evidenceCollector::approvalWait,
                )
                if (approval != null) return@gate approval
                handoverGate.beforeTool(call)
            }
            val subagentAllowed = {
                !isMindPulseRun && request.config.subagentTools && currentPermissions().subagentTools
            }
            // Super Agent：模式开关由内置插件控制项贡献到 request.config；首次运行同时兼容旧的前缀启动方式。
            val launchedByPrompt = request.prompt.startsWith(SuperAgentRepository.PROMPT_PREFIX)
            if (launchedByPrompt) {
                runCatching {
                    SuperAgentRepository.bindPendingLaunch(
                        appContext, conversationId, browserKey, System.currentTimeMillis(),
                    )
                }
            }
            val superAgentMode = request.config.superAgentMode || launchedByPrompt
            if (superAgentMode) {
                runCatching {
                    SuperAgentRepository.ensureForConversation(
                        context = appContext,
                        conversationId = conversationId,
                        scopeKey = browserKey,
                        objective = if (launchedByPrompt) {
                            request.prompt.removePrefix(SuperAgentRepository.PROMPT_PREFIX).trim()
                        } else {
                            request.prompt
                        },
                        now = System.currentTimeMillis(),
                    )
                }
            }
            val teamToolsEnabled = (request.config.teamTools || superAgentMode) &&
                subagentAllowed() &&
                NativeFeatures.isEnabled(NativeSubagentFeature::class.java)
            val runtimeConfig = request.config.copy(
                teamTools = teamToolsEnabled,
                superAgentMode = superAgentMode,
            )
            if (teamToolsEnabled) {
                runCatching {
                    TeamBoardRepository.bindConversation(
                        appContext, browserKey, conversationId, System.currentTimeMillis(),
                    )
                }
            }
            val subagentBaseToolExecutor = AgentModelClient.ToolExecutor { call ->
                val initialGate = gateToolCall(call)
                if (initialGate != null) {
                    initialGate
                } else {
                    val review = EtaKernel.pluginHost()?.reviewAgentToolCall(call.name, call.argumentsJson, call.id) {
                        runController.isCancelled
                    }
                    when {
                        review?.rejectionJson != null -> AgentModelClient.ToolResult(review.rejectionJson)
                        review != null && review.argumentsJson != call.argumentsJson -> {
                            val transformed = call.copy(argumentsJson = review.argumentsJson)
                            gateToolCall(transformed) ?: routingExecutor.execute(transformed)
                        }
                        else -> routingExecutor.execute(call)
                    }
                }
            }
            val forkHistoryProviderRef = java.util.concurrent.atomic.AtomicReference<
                () -> List<AgentModelClient.ConversationMessage>
                > { request.history }
            val subagentExtraSystemContext = listOfNotNull(
                projectContext?.buildSystemGuidance()?.takeIf { it.isNotBlank() },
                scheduledRunContext?.buildSystemGuidance(),
                roleGuidance,
            ).filter { it.isNotBlank() }.joinToString("\n\n")
            val subagentExecutor = SubagentExecutor(
                conversationKey = browserKey,
                parentRunId = request.runId,
                context = appContext,
                conversationId = conversationId,
                parentController = runController,
                settingsProvider = {
                    runBlocking { RuntimeConfigRepository.subagentSettings() }
                },
                configProvider = { forked ->
                    val rawSubagentConfig = runBlocking {
                        RuntimeConfigRepository.subagentRuntimeConfig(runtimeConfig, forked)
                    }.copy(teamTools = teamToolsEnabled, superAgentMode = false)
                    AgentRuntimePolicy.constrain(rawSubagentConfig, currentPermissions())
                },
                capabilitiesProvider = { AgentToolCapabilities.capture(appContext) },
                baseToolExecutor = subagentBaseToolExecutor,
                scopedToolsFactory = { subagentId, _, _ ->
                    // 每个 teammate 用自己的名字操作任务板与团队消息，主 Agent 仍是 lead。
                    AgentModelClient.ToolExecutor { subCall ->
                        TeamExecutionContext.withMember(subagentId) {
                            subagentBaseToolExecutor.execute(subCall)
                        }
                    }
                },
                additionalToolsProvider = {
                    JSONArray().also { extra ->
                        pluginToolCandidates
                            .filter { binding ->
                                binding.contribution.trustedNative &&
                                    (teamToolsEnabled || superAgentMode) &&
                                    nativeToolModeAllows(binding)
                            }
                            .forEach { binding -> extra.put(EtaKernel.agentToolSchema(binding)) }
                    }
                },
                skillContext = effectiveSkillContext,
                memoryContext = memoryContext,
                roleplayContext = roleplayContext,
                extraSystemContext = subagentExtraSystemContext,
                mcpTools = mcpTools,
                forkHistoryProvider = { forkHistoryProviderRef.get().invoke() },
                executionContext = effectiveTerminalContext,
                toolResultSpillRoot = File(appContext.cacheDir, "tool-results"),
                onProgress = { progressEvent ->
                    acceptEvent(
                        session,
                        request.effectiveModelSessionId,
                        progressEvent,
                        archivedEvents,
                        entrySurfaceGuard,
                        checkpointRecorder,
                    )
                },
            )
            val scheduledToolExecutor = ScheduledTaskToolExecutor(
                context = appContext,
                activeRunContext = scheduledRunContext,
            )
            val imageGenEnabled = !isMindPulseRun && runBlocking {
                runCatching { ImageGenSettingsRepository.settings().enabled }.getOrDefault(false)
            } && Prefs.isToolEnabled(ImageGenToolCatalog.TOOL_NAME) &&
                request.operation == AgentRuntimeWire.OP_CHAT
            val videoGenEnabled = multimodalEnabled && runBlocking {
                runCatching { VideoGenSettingsRepository.settings().enabled }.getOrDefault(false)
            } && Prefs.isToolEnabled(VideoGenToolCatalog.TOOL_NAME) &&
                request.operation == AgentRuntimeWire.OP_CHAT
            val audioGenEnabled = multimodalEnabled && runBlocking {
                runCatching { AudioGenSettingsRepository.settings().enabled }.getOrDefault(false)
            } && Prefs.isToolEnabled(AudioGenToolCatalog.TOOL_NAME) &&
                request.operation == AgentRuntimeWire.OP_CHAT
            val isVoiceOverlay = request.handoff?.source == AgentRuntimeWire.ETA_VOICE_HANDOFF_SOURCE
            val imageGenToolExecutor = ImageGenToolExecutor(
                context = appContext,
                conversationId = conversationId,
                sessionKey = conversationId ?: request.effectiveModelSessionId,
                currentTurnUserImages = {
                    // 助手浮层自动采集的屏幕截图不属于用户授权附件，避免误传给第三方生图服务。
                    if (isVoiceOverlay) emptyList()
                    else request.images.filterNot { it.preserveOriginal }
                },
                runController = runController,
            )
            val videoGenToolExecutor = VideoGenToolExecutor(
                context = appContext,
                runController = runController,
            )
            val audioGenToolExecutor = AudioGenToolExecutor(
                context = appContext,
                runController = runController,
            )
            val runTools = buildRunTools(
                mcpTools = mcpTools,
                subagentAllowed = subagentAllowed(),
                includeHistoryTool = historyTool != null,
                includeCharacterMemoryTools = characterMemoryTools != null && memoryEnabled,
                includeScheduledManageTool = !isMindPulseRun && scheduledRunContext == null &&
                    supportsHistoryTool(request.operation),
                includeScheduledSelfRunTools = !isMindPulseRun && scheduledRunContext != null,
                includeImageGenTool = imageGenEnabled,
                includeVideoGenTool = videoGenEnabled,
                includeAudioGenTool = audioGenEnabled,
            )
            if (scheduledRunContext == null) runTools.put(AgentExtensionToolCatalog.schema())
            val toolNames = mutableSetOf<String>().apply {
                for (index in 0 until runTools.length()) {
                    runTools.optJSONObject(index)?.optJSONObject("function")?.optString("name")
                        ?.takeIf(String::isNotBlank)?.let(::add)
                }
                add(ToolCatalogSplit.TOOLS_ENABLE_NAME)
            }
            pluginToolCandidates.forEach { binding ->
                val name = binding.modelName
                if (name !in toolNames && pluginToolAllowed(binding) && nativeToolModeAllows(binding)) {
                    runTools.put(EtaKernel.agentToolSchema(binding))
                    pluginToolsByName[name] = binding
                    toolNames += name
                }
            }
            val scheduledToolFilter: ((JSONArray) -> JSONArray)? =
                when {
                    pulseGate != null -> pulseGate::filterTools
                    scheduledRunContext != null && !scheduledRunContext.capabilities.guiTools -> { sourceTools ->
                        JSONArray().also { filtered ->
                            for (index in 0 until sourceTools.length()) {
                                val tool = sourceTools.getJSONObject(index)
                                val name = tool.optJSONObject("function")?.optString("name").orEmpty()
                                val pluginBinding = pluginToolsByName[name]
                                if (pluginBinding != null) {
                                    if (pluginToolAllowed(pluginBinding)) filtered.put(tool)
                                } else if (!AgentToolRequirements.requiresGuiControl(name)) {
                                    filtered.put(tool)
                                }
                            }
                        }
                    }
                    else -> null
                }
            // 角色只做收窄：工具白名单/禁用表与调度过滤串联，先按调度裁、再按角色裁。
            val roleToolFilter: ((JSONArray) -> JSONArray)? =
                if (roleProfile == null ||
                    (roleProfile.explicitTools == null && roleProfile.disallowedTools.isEmpty())
                ) {
                    null
                } else {
                    { sourceTools ->
                        JSONArray().also { filtered ->
                            for (index in 0 until sourceTools.length()) {
                                val tool = sourceTools.getJSONObject(index)
                                val name = tool.optJSONObject("function")?.optString("name").orEmpty()
                                val binding = pluginToolsByName[name]
                                if (if (binding == null) roleProfile.conversationAllowsTool(name)
                                    else roleProfile.conversationAllowsTool(binding.contribution.name)
                                ) filtered.put(tool)
                            }
                        }
                    }
                }
            val combinedToolFilter: ((JSONArray) -> JSONArray)? = when {
                roleToolFilter == null -> scheduledToolFilter
                scheduledToolFilter == null -> roleToolFilter
                else -> { sourceTools -> roleToolFilter(scheduledToolFilter(sourceTools)) }
            }
            // 只有会问的档位才声明这条工具：完全访问那一档它永远不会用到。
            if (approvalMode != AgentApprovalMode.FULL_ACCESS) {
                runTools.put(AgentApprovalRequestToolCatalog.schema())
            }
            // 冷工具启用只把工具从目录里"拿出来"，许可仍按同一套口径再判一次：
            // 角色白名单/禁用表、定时任务的 GUI 限制、全局工具开关。
            val coldToolAllowed: (String) -> Boolean = { name ->
                (roleProfile?.conversationAllowsTool(name) ?: true) &&
                    (scheduledRunContext == null ||
                        scheduledRunContext.capabilities.guiTools ||
                        !AgentToolRequirements.requiresGuiControl(name)) &&
                    Prefs.isToolEnabled(name)
            }
            // 本次 run 的冷工具启用集：新 run 重置，保证每个 run 的前缀一致。
            val toolActivation = ToolCatalogSplit.ToolActivation()
            val baseToolExecutor = AgentModelClient.ToolExecutor { originalCall ->
                var call = originalCall
                evidenceCollector.roundStarted(call.round)
                // 冷工具启用只改目录，没有外部副作用，不进入审批门。
                var gateResult = if (call.name == ToolCatalogSplit.TOOLS_ENABLE_NAME) null else gateToolCall(call)
                val reviewResult = if (gateResult != null || call.name == ToolCatalogSplit.TOOLS_ENABLE_NAME) null else
                    EtaKernel.pluginHost()?.reviewAgentToolCall(call.name, call.argumentsJson, call.id) {
                        runController.isCancelled
                    }
                if (reviewResult != null && reviewResult.rejectionJson == null && reviewResult.argumentsJson != call.argumentsJson) {
                    call = call.copy(argumentsJson = reviewResult.argumentsJson)
                    gateResult = gateToolCall(call)
                }
                val toolStartedAt = SystemClock.elapsedRealtime()
                var pluginBindingForCommit: EtaKernel.AgentToolBinding? = null
                val toolResult = if (reviewResult?.rejectionJson != null) {
                    AgentModelClient.ToolResult(reviewResult.rejectionJson)
                } else if (call.name == ToolCatalogSplit.TOOLS_ENABLE_NAME) {
                    AgentModelClient.ToolResult(
                        ToolCatalogSplit.enableResultJson(toolActivation, call.argumentsJson, coldToolAllowed),
                    )
                },
            )
            val baseRunToolExecutor = AgentModelClient.ToolExecutor { call ->
                if (call.name in ImageGenToolCatalog.names) {
                    if (!Prefs.isToolEnabled(call.name)) {
                        AgentModelClient.ToolResult(
                            JSONObject()
                                .put("ok", false)
                                .put("code", "TOOL_DISABLED")
                                .put("message", "工具 ${call.name} 已在工具列表中关闭，本次未执行")
                                .toString(),
                        )
                    } else {
                        imageGenToolExecutor.execute(call)
                    }
                } else if (call.name in VideoGenToolCatalog.names) {
                    if (!Prefs.isToolEnabled(call.name)) {
                        AgentModelClient.ToolResult(
                            JSONObject()
                                .put("ok", false)
                                .put("code", "TOOL_DISABLED")
                                .put("message", "工具 ${call.name} 已在工具列表中关闭，本次未执行")
                                .toString(),
                        )
                    } else {
                        videoGenToolExecutor.execute(call)
                    }
                } else if (call.name in AudioGenToolCatalog.names) {
                    if (!Prefs.isToolEnabled(call.name)) {
                        AgentModelClient.ToolResult(
                            JSONObject()
                                .put("ok", false)
                                .put("code", "TOOL_DISABLED")
                                .put("message", "工具 ${call.name} 已在工具列表中关闭，本次未执行")
                                .toString(),
                        )
                    } else {
                        audioGenToolExecutor.execute(call)
                    }
                } else if (call.name in ScheduledTaskToolCatalog.manageNames) {
                    scheduledToolExecutor.executeManage(call)
                } else if (call.name in ScheduledTaskToolCatalog.selfRunNames) {
                    scheduledToolExecutor.executeSelfRun(call)
                } else if (scheduledRunContext != null &&
                    !scheduledRunContext.capabilities.guiTools &&
                    AgentToolRequirements.requiresGuiControl(call.name)
                ) {
                    AgentModelClient.ToolResult(
                        JSONObject()
                            .put("ok", false)
                            .put("code", "GUI_DISABLED_IN_SCHEDULED_TASK")
                            .put("message", "当前定时任务未开启应用界面（GUI）操作权限，本次未执行")
                            .toString(),
                    )
                } else if (call.name == AgentExtensionToolCatalog.NAME) {
                    if (scheduledRunContext != null) {
                        AgentModelClient.ToolResult(JSONObject().put("ok", false)
                            .put("code", "EXTENSION_MANAGEMENT_REQUIRES_CHAT").toString())
                    } else executeExtensionTool(call, request.runId, runController)
                } else if (call.name == AgentApprovalRequestToolCatalog.NAME) {
                    AgentApprovalCenter.requestFromModel(
                        mode = Prefs.agentApprovalMode(),
                        runId = request.runId,
                        argumentsJson = call.argumentsJson,
                        isCancelled = { runController.isCancelled },
                    )
                } else if (call.name == AgentAskUserToolCatalog.NAME) {
                    AgentAskUserCenter.ask(
                        runId = request.runId,
                        argumentsJson = call.argumentsJson,
                        isCancelled = { runController.isCancelled },
                    )
                } else if (call.name in AgentSubagentToolCatalog.names) {
                    if (!subagentAllowed()) {
                        AgentModelClient.ToolResult(
                            JSONObject()
                                .put("ok", false)
                                .put("code", "SUBAGENT_DISABLED")
                                .put("message", "Subagent 权限已关闭")
                                .toString(),
                        )
                    } else if (call.name == AgentSubagentToolCatalog.PROFILE_TOOL_NAME) {
                        subagentExecutor.executeProfileManagement(call)
                    } else {
                        subagentExecutor.execute(call.round, call)
                    }
                } else if (call.name == AgentTeamToolCatalog.NAME && !teamToolsEnabled) {
                    AgentModelClient.ToolResult(
                        JSONObject()
                            .put("ok", false)
                            .put("scope", "team")
                            .put("code", "TEAM_MODE_DISABLED")
                            .put("message", "智能体团队模式未开启；先在加号面板的 Agent 模式里开启，或从 Super Agent 入口启动任务。")
                            .toString(),
                    )
                } else if (call.name == SuperAgentToolCatalog.NAME && !superAgentMode) {
                    AgentModelClient.ToolResult(
                        JSONObject()
                            .put("ok", false)
                            .put("scope", "super_agent")
                            .put("code", "SUPER_AGENT_DISABLED")
                            .put("message", "当前会话不是进行中的 Super Agent 任务；如需使用请先开启 Super Agent 模式或从 Super Agent 页面新建任务。")
                            .toString(),
                    )
                } else if (call.name == AgentConversationToolCatalog.READ_HISTORY && historyTool != null) {
                    historyTool.execute(call)
                } else if (call.name in CharacterMemoryTools.NAMES && characterMemoryTools != null) {
                    if (!Prefs.isToolEnabled(call.name)) {
                        AgentModelClient.ToolResult(
                            JSONObject()
                                .put("ok", false)
                                .put("code", "TOOL_DISABLED")
                                .put("message", "工具 ${call.name} 已在工具列表中关闭，本次未执行")
                                .toString(),
                        )
                    } else {
                        characterMemoryTools.execute(call)
                    }
                } else if (pluginToolBinding(call.name) != null) {
                    val binding = pluginToolsByName.getValue(call.name)
                    val pluginResult = TeamNativeToolBridge.withSession(
                        TeamNativeToolBridge.SessionContext(
                            appContext = appContext,
                            scopeKey = browserKey,
                            conversationId = conversationId,
                            teamToolsEnabled = teamToolsEnabled,
                            superAgentMode = superAgentMode,
                        ),
                    ) {
                        EtaKernel.executeAgentTool(
                        call,
                        binding,
                        isCancelled = { runController.isCancelled },
                        browserActionExecutor = { action, argumentsJson, toolCallId ->
                            executor.executePluginBrowserAction(action, argumentsJson, toolCallId) {
                                if (runController.isCancelled) throw AgentRunCancelledException()
                                if (!EtaKernel.isAgentToolAuthorized(binding)) throw PluginException(
                                    "PLUGIN_DISABLED",
                                    "plugin ${binding.ownerId} is no longer active",
                                )
                            }
                        },
                        fileOperationExecutor = { operation, argumentsJson, checkActive ->
                            executor.executePluginFileOperation(
                                operation,
                                argumentsJson,
                                checkCancellation = {
                                    checkActive()
                                    if (!EtaKernel.isAgentToolAuthorized(binding)) throw PluginException(
                                        "PLUGIN_DISABLED",
                                        "plugin ${binding.ownerId} is no longer active",
                                    )
                                },
                                backendOwnerId = binding.ownerId,
                                backendGeneration = binding.activationGeneration,
                            )
                        },
                    ) ?: AgentModelClient.ToolResult(
                        JSONObject().put("ok", false).put("code", "PLUGIN_TOOL_UNAVAILABLE").toString(),
                    )
                    }
                    pluginBindingForCommit = binding
                    PluginMultimodalToolBridge.adapt(
                        result = pluginResult,
                        binding = binding,
                        context = appContext,
                        sessionKey = conversationId ?: request.effectiveModelSessionId,
                        runController = runController,
                    )
                } else routingExecutor.execute(call).also { result ->
                    if (call.name == "memory_write" || call.name == AgentMindToolCatalog.UPDATE) {
                        runCatching { JSONObject(result.content) }.getOrNull()
                            ?.takeIf { it.optBoolean("ok") && (call.name == "memory_write" || it.optString("volume") == "memory") }
                            ?.let { ConversationMemoryPins.recordOwnWrite(conversationId, it.optString("revision")) }
                    }
                }

                val committedToolResult = pluginBindingForCommit?.let { binding ->
                    recordPluginToolResultIfCurrent(call.name, binding, toolResult) { committed ->
                        evidenceCollector.recordToolResult(
                            toolName = call.name,
                            resultJson = committed.content,
                            durationMillis = SystemClock.elapsedRealtime() - toolStartedAt,
                            argumentsJson = call.argumentsJson,
                            round = call.round,
                        )
                    }
                } ?: toolResult.also { result ->
                    evidenceCollector.recordToolResult(
                        toolName = call.name,
                        resultJson = result.content,
                        durationMillis = SystemClock.elapsedRealtime() - toolStartedAt,
                        argumentsJson = call.argumentsJson,
                        round = call.round,
                    )
                }
                committedToolResult
            }
            val runToolExecutor = AgentModelClient.ToolExecutor { originalCall ->
                var call = originalCall
                val before = runBeforeMiddlewareWithRetry(
                    executionId = request.runId,
                    stage = EtaMiddlewareStage.BEFORE_TOOL,
                    payloadJson = EtaMiddlewarePayloads.beforeTool(
                        runId = request.runId,
                        round = call.round,
                        toolName = call.name,
                        argumentsJson = call.argumentsJson,
                    ),
                    round = call.round,
                    toolName = call.name,
                )
                val executed = when (val outcome = before.outcome) {
                    is EtaMiddlewareOutcome.Deny -> AgentModelClient.ToolResult(
                        middlewareDenyJson(outcome.code, outcome.message),
                    )
                    is EtaMiddlewareOutcome.Replace -> {
                        val rewritten = runCatching {
                            JSONObject(before.payloadJson).optJSONObject("arguments")
                        }.getOrNull()
                        if (rewritten != null) call = call.copy(argumentsJson = rewritten.toString())
                        baseToolExecutor.execute(call)
                    }
                    else -> baseToolExecutor.execute(call)
                }
                if (before.outcome is EtaMiddlewareOutcome.Deny) {
                    executed
                } else {
                    val after = safeRunMiddleware(
                        executionId = request.runId,
                        stage = EtaMiddlewareStage.AFTER_TOOL,
                        payloadJson = EtaMiddlewarePayloads.afterTool(
                            runId = request.runId,
                            round = call.round,
                            toolName = call.name,
                            argumentsJson = call.argumentsJson,
                            resultContent = executed.content,
                        ),
                        round = call.round,
                        toolName = call.name,
                    )
                    when (val outcome = after.outcome) {
                        is EtaMiddlewareOutcome.Deny -> executed.copy(
                            content = middlewareDenyJson(outcome.code, outcome.message),
                        )
                        is EtaMiddlewareOutcome.Replace -> {
                            val rewritten = runCatching {
                                JSONObject(after.payloadJson).optString("content")
                            }.getOrNull()
                            if (rewritten != null) executed.copy(content = rewritten) else executed
                        }
                        is EtaMiddlewareOutcome.Retry -> {
                            AndroidAgentLogger.warn("Agent middleware AFTER_TOOL retry is not re-executable; ignored")
                            executed
                        }
                        else -> executed
                    }
                }
            }
            val activePulseGate = pulseGate
            val runToolExecutor = if (activePulseGate != null) {
                AgentModelClient.ToolExecutor { call ->
                    activePulseGate.executeThroughGate(call, baseRunToolExecutor::execute)
                }
            } else {
                baseRunToolExecutor
            }
            val effectivePrompt = expandComposerDirectivesPrompt(
                request = request,
                directives = trustedDirectives,
                currentConversationId = conversationId,
                modelContextWindowTokens = contextWindow,
                skillIndexService = skillIndexService,
                skillLoader = skillLoader,
                availableSkillIds = skillContext.installedSkills.mapTo(mutableSetOf()) { it.id },
                mcpSnapshot = mcpSnapshot,
                isRoleplay = roleplayContext != null,
            )
            AgentSessionContextCache.shared.bindCacheDir(appContext.cacheDir)
            val completedResponse = AgentModelClient.complete(
                config = runtimeConfig,
                sessionId = request.effectiveModelSessionId,
                sessionCache = AgentSessionContextCache.shared,
                operationId = request.runId,
                initialWorkflowStateJson = conversationId?.let { id ->
                    runBlocking { EtaDatabase.get(appContext).conversationDao().workflowStatesJson(id) }
                } ?: "{}",
                onWorkflowStateChanged = { stateJson ->
                    conversationId?.let { id ->
                        runBlocking { EtaDatabase.get(appContext).conversationDao().mergeWorkflowStatesJson(id, stateJson) }
                    }
                },
                initialUserMessageId = uiPayload?.promptMessageId(request.runId) ?: "user-${request.runId}",
                initialSupplementIndex = uiPayload?.lastSupplementIndex ?: 0,
                roleplayContext = roleplayContext,
                rewriteReply = request.operation == AgentRuntimeWire.OP_REWRITE_REPLY,
                compactOnly = request.operation == AgentRuntimeWire.OP_COMPACT,
                onContextSnapshot = { snapshot ->
                    // 压缩会把历史里的记忆写入摘要掉，下一轮需要重新注入最新记忆。
                    ConversationMemoryPins.forget(conversationId)
                    val committed = snapshot.copy(operationId = request.runId)
                    AgentRunCheckpointStore.saveContext(appContext, request.runId, committed)
                    session.updateContext(committed)
                },
                onTranscript = { transcript ->
                    AgentRunCheckpointStore.saveTranscript(appContext, request.runId, transcript)
                    session.updateTranscript(transcript)
                },
                capabilitiesProvider = { AgentToolCapabilities.capture(appContext) },
                prompt = effectivePrompt,
                assistantScreenContext = request.assistantScreenContext,
                extraSystemContext = extraSystemContext,
                deviceProfile = deviceProfile,
                toolFilter = scheduledToolFilter,
                maxRounds = if (isMindPulseRun) MindDeepResearchRunner.MAX_RESEARCH_ROUNDS else null,
                repeatToolBreakerEnabled = isMindPulseRun,
                subagentsDigestProvider = {
                    SubagentSessionStore.formatCompactionDigest(appContext, browserKey)
                },
                onForkHistoryProviderReady = { provider ->
                    forkHistoryProviderRef.set(provider)
                },
                toolExecutor = runToolExecutor,
                images = request.images,
                history = request.history,
                runController = runController,
                skillContext = effectiveSkillContext,
                memoryContext = memoryContext,
                additionalTools = runTools,
                toolActivation = toolActivation,
                coldToolAllowed = coldToolAllowed,
                unknownToolHint = { name ->
                    // 权限拒绝优先于"冷工具未启用"：否则会引导模型去 tools_enable，而那条路同样被拦。
                    if (ToolCatalogSplit.familyOf(name) != null && !coldToolAllowed(name)) {
                        "$name is outside this role's or scheduled task's tool permissions and stays unavailable this run; " +
                            "do not retry it under another name — tell the user why it is unavailable."
                    } else {
                        ToolCatalogSplit.coldToolHint(name, toolActivation)
                            ?: effectiveMcpSnapshot.unavailableToolHint(name)
                    }
                },
                executionContext = effectiveTerminalContext,
                subagentsDigestProvider = {
                    SubagentSessionStore.formatCompactionDigest(appContext, browserKey)
                },
                onForkHistoryProviderReady = { provider ->
                    forkHistoryProviderRef.set(provider)
                },
                evolutionEnabled = evolutionEnabled,
                evolutionLessons = evolutionFailureLessons,
                promptPreset = Prefs.agentPromptPreset(),
                mcpInstructions = effectiveMcpSnapshot.usageNotes,
                onToolCatalog = { runToolCatalog.set(it) },
                dynamicTools = { io.github.mangi.eta.agent.model.AgentGuiFunctionToolCatalog.macroTools(guiFunctionStore) },
                stepBudget = AgentLoop.DEFAULT_STEP_BUDGET,
                toolResultSpillRoot = File(appContext.cacheDir, "tool-results"),
                toolBatchPreflight = { calls ->
                    if (!dshAutoReviewActive()) {
                        emptyMap()
                    } else {
                        reviewCallsForAuto(
                            calls = calls,
                            allowUserFallback = scheduledRunContext == null &&
                                request.operation == AgentRuntimeWire.OP_CHAT,
                        )
                    }
                },
                modelMiddleware = AgentModelMiddleware(
                    beforeRequest = { providerRequest, round, attempt ->
                        val payload = EtaMiddlewarePayloads.beforeModel(
                            runId = request.runId,
                            round = round,
                            attempt = attempt,
                            model = providerRequest.config.model,
                            provider = providerRequest.config.providerName,
                            purpose = providerRequest.purpose.name,
                            messageCount = providerRequest.messages.length(),
                            toolCount = providerRequest.tools.length(),
                        )
                        val result = safeRunMiddleware(
                            executionId = request.runId,
                            stage = EtaMiddlewareStage.BEFORE_MODEL,
                            payloadJson = payload,
                            round = round,
                            attempt = attempt,
                        )
                        when (val outcome = result.outcome) {
                            is EtaMiddlewareOutcome.Deny -> throw AgentModelFailure(
                                "MIDDLEWARE_DENIED", false, "${outcome.code}: ${outcome.message}",
                            )
                            is EtaMiddlewareOutcome.Retry -> throw AgentModelFailure(
                                "MIDDLEWARE_RETRY", true, outcome.reason.ifBlank { "middleware requested model retry" },
                                retryAfterMs = outcome.delayMs.toLong().coerceIn(0, 300_000),
                            )
                            is EtaMiddlewareOutcome.Replace -> applyModelRequestOverride(
                                providerRequest, result.payloadJson,
                            )
                            else -> providerRequest
                        }
                    },
                    afterResponse = { providerRequest, response, round ->
                        val payload = EtaMiddlewarePayloads.afterModel(
                            runId = request.runId,
                            round = round,
                            stopReason = response.stopReason.name,
                            content = response.assistantMessage.optString("content"),
                            hasToolCalls = response.assistantMessage.optJSONArray("tool_calls")
                                ?.length()?.let { it > 0 } == true,
                        )
                        val result = safeRunMiddleware(
                            executionId = request.runId,
                            stage = EtaMiddlewareStage.AFTER_MODEL,
                            payloadJson = payload,
                            round = round,
                        )
                        when (val outcome = result.outcome) {
                            is EtaMiddlewareOutcome.Deny -> throw AgentModelFailure(
                                "MIDDLEWARE_DENIED", false, "${outcome.code}: ${outcome.message}",
                            )
                            is EtaMiddlewareOutcome.Replace -> applyModelResponseOverride(
                                response, result.payloadJson,
                            )
                            is EtaMiddlewareOutcome.Retry -> {
                                AndroidAgentLogger.warn("Agent middleware AFTER_MODEL retry is ignored")
                                response
                            }
                            else -> response
                        }
                    },
                ),
            ) { event ->
                when (event) {
                    is AgentEvent.RoundStarted -> evidenceCollector.roundStarted(event.round)
                    // 运行中途用户追加的话都是对当前方向的介入，按纠正记；取最后一条。
                    is AgentEvent.UserSupplementReceived -> evidenceCollector.userCorrection(event.text)
                    else -> Unit
                }
                timing.accept(event)
                acceptEvent(
                    session,
                    request.effectiveModelSessionId,
                    event,
                    archivedEvents,
                    entrySurfaceGuard,
                    checkpointRecorder,
                )
            }
            response = completedResponse
            val afterRun = safeRunMiddleware(
                executionId = request.runId,
                stage = EtaMiddlewareStage.AFTER_RUN,
                payloadJson = EtaMiddlewarePayloads.afterRun(
                    runId = request.runId,
                    ok = true,
                    error = null,
                    contentChars = completedResponse.content.length,
                ),
            )
            val afterRunOutcome = afterRun.outcome
            if (afterRunOutcome is EtaMiddlewareOutcome.Deny) {
                throw EtaMiddlewareDeniedException(afterRunOutcome.code, afterRunOutcome.message)
            }
            if (afterRunOutcome is EtaMiddlewareOutcome.Replace) {
                AndroidAgentLogger.info("Agent middleware AFTER_RUN replace is observation-only")
            }
            AgentRuntimeWire.RunResult(
                runId = request.runId,
                ok = true,
                content = completedResponse.content,
                reasoningContent = completedResponse.reasoningContent,
                transcript = completedResponse.transcript,
                contextSnapshot = completedResponse.contextSnapshot?.copy(operationId = request.runId),
                operation = request.operation,
                rewriteTargetMessageId = request.rewriteTargetMessageId,
            )
        } catch (throwable: Throwable) {
            // 失败时历史是否完整落盘不确定，放弃固定的记忆快照；记忆未变时重新注入的内容逐字节相同。
            ConversationMemoryPins.forget(memoryConversationId)
            cancelled = runController.isCancelled || throwable is AgentRunCancelledException
            val modelFailure = throwable as? AgentModelExecutionException
            val message = if (cancelled) {
                AppStrings.get(R.string.runtime_err_stopped, "已停止")
            } else {
                throwable.message ?: throwable.javaClass.simpleName
            }
            if (cancelled) {
                AndroidAgentLogger.info("Agent runtime stopped")
            } else {
                val requestFailure = modelFailure?.cause as? AgentModelFailure
                AndroidAgentLogger.error(
                    "Agent runtime failed: type=${throwable.safeLogType()}, " +
                        "model_code=${requestFailure?.code.orEmpty()}, " +
                        "cause_type=${requestFailure?.cause?.safeLogType().orEmpty()}" +
                        // 服务商 400 的形状只在这里落 logcat / 诊断文件，不进 UI 文案。
                        requestFailure?.diagnostic?.let { ", $it" }.orEmpty()
                )
                val event = AgentEvent.RunFailed(message)
                runCatching {
                    acceptEvent(
                        session,
                        request.effectiveModelSessionId,
                        event,
                        archivedEvents,
                        entrySurfaceGuard,
                        checkpointRecorder,
                    )
                }.onFailure { checkpointFailure ->
                    AndroidAgentLogger.error(
                        "Agent runtime failure checkpoint failed: " +
                            "type=${checkpointFailure.safeLogType()}"
                    )
                    session.emit(event)
                }
            }
            AgentRuntimeWire.RunResult(
                runId = request.runId,
                ok = false,
                content = "",
                error = message,
                reasoningContent = modelFailure?.reasoningContent.orEmpty(),
                transcript = modelFailure?.transcript.orEmpty(),
                contextSnapshot = modelFailure?.contextSnapshot?.copy(operationId = request.runId) ?: session.contextSnapshot,
                operation = request.operation,
                rewriteTargetMessageId = request.rewriteTargetMessageId,
            )
        } finally {
            runCatching { steeringBinding?.close() }
            runCatching { toolsBinding?.close() }
            runCatching { toolExecutor?.close() }
            VirtualScreenCoordinator.releaseToolRun(request.runId)
            AgentApprovalCenter.clearRun(request.runId)
            AgentAskUserCenter.clearRun(request.runId)
            runCatching { guiRun?.close() }
            runCatching { browserBinding?.close() }
            disposableBrowserKey?.let { key ->
                runCatching { BrowserSessionRegistry.requestRemove(key) }
            }
            isolatedProactiveBrowser?.let { sessionToDispose ->
                proactiveBrowserDisposeRequested.set(true)
                runCatching {
                    Handler(Looper.getMainLooper()).post {
                        runCatching {
                            if (sessionToDispose.releaseIdlePage(dispose = true)) {
                                io.github.mangi.eta.agent.browser.BrowserWebViewController
                                    .clearIsolatedProfileData(ProactiveActionGate.ISOLATED_BROWSER_PROFILE)
                            }
                        }
                    }
                }
            }
        }

        // 证据账在收尾定稿；提炼在后台线程跑，不拖慢本轮结果的交付。
        if (evolutionEnabled) {
            val evidence = evidenceCollector.build(
                status = when {
                    cancelled -> EvolutionRunEvidence.STATUS_CANCELLED
                    result.ok -> EvolutionRunEvidence.STATUS_COMPLETED
                    else -> EvolutionRunEvidence.STATUS_FAILED
                },
                finishedAtMillis = System.currentTimeMillis(),
            )
            runCatching {
                EvolutionRuntime.scheduleAnalysis(
                    appContext, evidence, memoryConversationId.orEmpty(), request.config,
                )
            }
                .onFailure { throwable ->
                    AndroidAgentLogger.warnThrottled("evolution_schedule_failed") {
                        "Evolution analysis not scheduled: type=${throwable.safeLogType()}"
                    }
                }
        }

        if (cancelled && session.isTerminal) {
            runCatching {
                persistArtifacts(
                    snapshotRequest(request.copy(explicitContextReference = null)),
                    result,
                    snapshotArchivedEvents(archivedEvents),
                )
            }.onFailure { throwable ->
                AndroidAgentLogger.error(
                    "Agent runtime cancelled result persistence failed: " +
                        "type=${throwable.safeLogType()}"
                )
            }
            return Outcome(
                result = result,
                entrySurfaceGuard = entrySurfaceGuard,
                shouldUpdateHost = true,
            )
        }

        val completedRequest = runCatching { snapshotRequest(request.copy(explicitContextReference = null)) }
            .getOrElse { throwable ->
                AndroidAgentLogger.error(
                    "Agent runtime request snapshot failed: type=${throwable.safeLogType()}"
                )
                request
            }
            .let { snapped ->
                val gate = pulseGate
                if (gate != null) enrichPulseArchivePayload(snapped, gate) else snapped
            }
        val committed = session.complete(result) {
            runCatching { checkpointRecorder?.seal() }
                .onFailure { throwable ->
                    AndroidAgentLogger.error(
                        "Agent runtime checkpoint seal failed: type=${throwable.safeLogType()}"
                    )
                }
            runCatching { persistArtifacts(completedRequest, result, snapshotArchivedEvents(archivedEvents)) }
                .onFailure { throwable ->
                    AndroidAgentLogger.error(
                        "Agent runtime artifact persistence failed: type=${throwable.safeLogType()}"
                    )
                }
        }
        return Outcome(
            result = result,
            entrySurfaceGuard = entrySurfaceGuard,
            completedRequest = completedRequest.takeIf { committed },
            response = response.takeIf { committed },
            shouldUpdateHost = committed,
        )
    }

    private fun executeExtensionTool(
        call: AgentModelClient.ToolCall,
        runId: String,
        runController: AgentRunController,
    ): AgentModelClient.ToolResult {
        val isCancelled = { runController.isCancelled }
        fun result(value: JSONObject) = AgentModelClient.ToolResult(value.toString())
        val args = runCatching { JSONObject(call.argumentsJson) }.getOrNull()
            ?: return result(JSONObject().put("ok", false).put("code", "INVALID_ARGUMENTS"))
        return try {
            when (args.optString("action")) {
                "list" -> {
                    val host = EtaKernel.pluginHost()
                    val plugins = host?.status().orEmpty().filter { it.external }.map { status ->
                        JSONObject()
                            .put("id", status.id)
                            .put("state", status.state.name)
                            .put("external", status.external)
                            .put("crashes", status.crashCount)
                            .put("declaredCapabilities", JSONArray(host?.declaredCapabilities(status.id)?.sorted().orEmpty()))
                            .put("grantedCapabilities", JSONArray(host?.grantedCapabilities(status.id)?.sorted().orEmpty()))
                    }
                    result(JSONObject().put("ok", true).put("plugins", JSONArray(plugins)))
                }
                "list_mcp_servers" -> {
                    val servers = runBlocking { McpServerRepository.servers() }.map { server ->
                        JSONObject()
                            .put("id", server.id)
                            .put("name", server.name)
                            .put("transport", server.transport)
                            .put("url", server.url)
                            .put("enabled", server.enabled)
                            .put("toolCount", server.tools.size)
                            .put("enabledToolCount", server.enabledToolNames.size)
                            .put("authorizationType", server.authorizationType)
                    }
                    result(JSONObject().put("ok", true).put("servers", JSONArray(servers)))
                }
                "add_mcp_server" -> {
                    val name = args.optString("serverName").trim()
                    val transportChoice = args.optString("serverTransport", "http").lowercase()
                    val command = args.optString("serverCommand").trim()
                    val processHost = args.optString("serverProcessHost", McpProcessHost.NATIVE)
                    require(transportChoice != "stdio" || processHost in setOf(McpProcessHost.NATIVE, McpProcessHost.LINUX)) {
                        "MCP_PROCESS_HOST_INVALID"
                    }
                    val environmentText = args.optString("serverEnvironment")
                    require(environmentText.length <= 32_768) { "MCP_ENVIRONMENT_TOO_LARGE" }
                    val environment = if (transportChoice == "stdio") {
                        io.github.mangi.eta.agent.mcp.McpCommandLine.parseEnvironment(environmentText)
                    } else emptyMap()
                    val authChoice = args.optString("serverAuth", "none").lowercase()
                    val browserOAuth = authChoice == "browser_oauth"
                    val bearerToken = args.optString("serverBearerToken")
                    require(name.isNotBlank() && name.length <= 128) { "MCP_SERVER_NAME_INVALID" }
                    require(transportChoice in setOf("http", "sse", "stdio")) { "MCP_TRANSPORT_INVALID" }
                    require(authChoice in setOf("none", "bearer", "browser_oauth")) { "MCP_AUTH_INVALID" }
                    require(transportChoice != "stdio" || authChoice == "none") { "MCP_STDIO_AUTH_INVALID" }
                    require(authChoice != "bearer" || bearerToken.isNotBlank()) { "MCP_BEARER_TOKEN_REQUIRED" }
                    require(bearerToken.length <= 4096) { "MCP_BEARER_TOKEN_TOO_LARGE" }
                    require(authChoice == "bearer" || bearerToken.isEmpty()) { "MCP_UNEXPECTED_BEARER_TOKEN" }
                    val transport = when (transportChoice) {
                        "stdio" -> McpTransportKind.STDIO
                        "sse" -> McpTransportKind.SSE
                        else -> McpTransportKind.HTTP
                    }
                    val validatedCommand = if (transport == McpTransportKind.STDIO) {
                        io.github.mangi.eta.agent.mcp.McpCommandLine.normalize(command)
                    } else ""
                    val url = if (transport == McpTransportKind.STDIO) "" else
                        AgentExtensionPackageBuilder.validateMcpEndpoint(args.optString("serverUrl"))
                    val server = McpServerSetting(
                        id = java.util.UUID.randomUUID().toString(),
                        name = name,
                        url = url,
                        transport = transport,
                        command = validatedCommand,
                        processHost = processHost,
                        enabled = true,
                        protocolMode = McpProtocolMode.AUTO,
                        authorizationType = when (authChoice) {
                            "browser_oauth" -> McpAuthorizationType.OAUTH2
                            "bearer" -> McpAuthorizationType.BEARER
                            else -> McpAuthorizationType.NONE
                        },
                    )
                    val target = if (transport == McpTransportKind.STDIO) validatedCommand else url
                    val approval = AgentApprovalCenter.requestMcpServerAdd(
                        runId = runId,
                        serverName = name,
                        serverTransport = transportChoice,
                        serverTarget = target,
                        browserOAuth = browserOAuth,
                        processHost = processHost,
                        environmentNames = environment.keys.toList(),
                        isCancelled = isCancelled,
                        hasBearerToken = authChoice == "bearer",
                    )
                    val approved = runCatching { JSONObject(approval.content).optBoolean("allowed", false) }
                        .getOrDefault(false)
                    if (!approved || isCancelled()) {
                        result(JSONObject().put("ok", false).put("code", "INSTALL_NOT_APPROVED"))
                    } else {
                        val controller = AgentRunController()
                        val runBinding = runController.register { controller.cancel() }
                        try {
                            val login = if (browserOAuth) {
                                McpOAuth.login(
                                    endpoint = server.url,
                                    controller = controller,
                                    onAuthorize = { authorizationUrl ->
                                        controller.throwIfCancelled()
                                        appContext.startActivity(
                                            android.content.Intent(
                                                android.content.Intent.ACTION_VIEW,
                                                android.net.Uri.parse(authorizationUrl),
                                            ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
                                        )
                                    },
                                )
                            } else null
                            controller.throwIfCancelled()
                            val discovered = McpServerManager.discover(
                                server,
                                bearerToken = if (browserOAuth) login?.accessToken else bearerToken.takeIf { authChoice == "bearer" },
                                environment = environment,
                                followRedirects = false,
                                controller = controller,
                            )
                            controller.throwIfCancelled()
                            runBlocking {
                                val stored = McpServerRepository.add(
                                    server,
                                    bearerToken = login?.accessToken ?: bearerToken.takeIf { authChoice == "bearer" }.orEmpty(),
                                    environment = environment,
                                    oauth = login,
                                )
                                try {
                                    McpServerRepository.updateDiscovery(discovered.copy(id = stored.id))
                                } catch (failure: Throwable) {
                                    runCatching { McpServerRepository.delete(stored.id) }
                                        .exceptionOrNull()?.let(failure::addSuppressed)
                                    throw failure
                                }
                            }
                            result(JSONObject()
                                .put("ok", true)
                                .put("id", server.id)
                                .put("name", server.name)
                                .put("transport", transportChoice)
                                .put("browserOAuth", browserOAuth)
                                .put("enabledToolCount", discovered.tools.size))
                        } finally {
                            runBinding.close()
                        }
                    }
                }
                "list_skills" -> {
                    val entries = SkillRuntime.createIndexService(appContext)
                        .listSkillsForManagement(forceRefresh = true)
                        .map { skill ->
                            JSONObject()
                                .put("id", skill.id)
                                .put("name", skill.name)
                                .put("description", skill.description)
                                .put("enabled", skill.enabled)
                                .put("installed", skill.installed)
                                .put("source", skill.source)
                        }
                    result(JSONObject().put("ok", true).put("skills", JSONArray(entries)))
                }
                "disable" -> {
                    val id = args.optString("pluginId").trim()
                    require(id.isNotBlank()) { "PLUGIN_ID_REQUIRED" }
                    val host = EtaKernel.pluginHost() ?: error("PLUGIN_HOST_UNAVAILABLE")
                    require(host.status().any { it.id == id && it.external }) { "EXTERNAL_PLUGIN_NOT_FOUND" }
                    host.disable(id)
                    result(JSONObject().put("ok", true).put("pluginId", id).put("state", "DISABLED"))
                }
                "install_skill" -> {
                    val id = args.optString("skillId").trim()
                    val name = args.optString("skillName").trim()
                    val description = args.optString("skillDescription").trim().ifBlank { name }
                    val instructions = args.optString("skillInstructions")
                    require(name.isNotBlank() && name.length <= 80) { "SKILL_NAME_INVALID" }
                    val archive = AgentExtensionPackageBuilder.buildSkillArchive(id, description, instructions)
                    val preview = when (val inspected = SkillRuntime.createPackageInstaller(appContext)
                        .inspectRepositoryZip({ java.io.ByteArrayInputStream(archive) }, isCancelled)) {
                        is io.github.mangi.eta.agent.skill.SkillArchiveInspectionResult.Success -> {
                            require(inspected.candidates.size == 1 && inspected.candidates.single().id == id) {
                                "SKILL_INSTALL_ID_MISMATCH"
                            }
                            inspected.candidates.single()
                        }
                        is io.github.mangi.eta.agent.skill.SkillArchiveInspectionResult.Failure ->
                            error(inspected.error.code.name)
                    }
                    val sha256 = java.security.MessageDigest.getInstance("SHA-256")
                        .digest(archive).joinToString("") { "%02x".format(it) }
                    val approval = AgentApprovalCenter.requestSkillInstall(
                        runId = runId,
                        skillId = id,
                        skillName = preview.name,
                        description = preview.description,
                        contentSha256 = sha256,
                        isCancelled = isCancelled,
                    )
                    if (runCatching { JSONObject(approval.content).optBoolean("allowed", false) }.getOrDefault(false).not() || isCancelled()) {
                        result(JSONObject().put("ok", false).put("code", "INSTALL_NOT_APPROVED"))
                    } else {
                        when (val installed = SkillRuntime.createPackageInstaller(appContext).installLocalZip(
                            openStream = { java.io.ByteArrayInputStream(archive) },
                            isCancelled = isCancelled,
                        )) {
                            is io.github.mangi.eta.agent.skill.SkillInstallResult.Success -> {
                                require(installed.installed.size == 1 && installed.installed.single().id == id) {
                                    "SKILL_INSTALL_ID_MISMATCH"
                                }
                                val enabled = SkillRuntime.createIndexService(appContext).setSkillEnabled(id, true)
                                result(JSONObject()
                                    .put("ok", true)
                                    .put("id", enabled.id)
                                    .put("name", enabled.name)
                                    .put("enabled", enabled.enabled))
                            }
                            is io.github.mangi.eta.agent.skill.SkillInstallResult.Conflict -> result(
                                JSONObject().put("ok", false).put("code", "SKILL_CONFLICT")
                                    .put("conflicts", JSONArray(installed.conflicts.map { it.id })),
                            )
                            is io.github.mangi.eta.agent.skill.SkillInstallResult.Failure -> result(
                                JSONObject().put("ok", false).put("code", installed.error.code.name)
                                    .put("message", installed.error.message),
                            )
                        }
                    }
                }
                "inspect_etap", "install_enable_etap" -> {
                    val manifestJson = args.optJSONObject("manifest") ?: error("ETAP_MANIFEST_REQUIRED")
                    val files = args.optJSONObject("files") ?: JSONObject()
                    val contributions = args.optJSONObject("contributions") ?: JSONObject()
                    val assetsBase64 = args.optJSONObject("assetsBase64") ?: JSONObject()
                    val archive = AgentExtensionPackageBuilder.build(manifestJson, files, contributions, assetsBase64)
                    val temp = File.createTempFile("eta-agent-extension-", ".etap", appContext.cacheDir)
                    try {
                        temp.writeBytes(archive)
                        val loaded = io.github.mangi.eta.plugin.EtapPackageLoader.load(temp)
                        val manifest = loaded.manifest
                        if (args.optString("action") == "inspect_etap") {
                            result(JSONObject()
                                .put("ok", true)
                                .put("id", manifest.id)
                                .put("name", manifest.name)
                                .put("version", manifest.version)
                                .put("capabilities", JSONArray(manifest.capabilities.sorted()))
                                .put("toolCount", loaded.tools.size)
                                .put("fileCount", files.length() - (if (files.has("tools.json")) 1 else 0) + assetsBase64.length() + 1))
                        } else {
                            require(EtaKernel.pluginHost()?.status()?.none { it.id == manifest.id } != false) {
                                "PLUGIN_ID_ALREADY_REGISTERED"
                            }
                            require(!EtaKernel.isEtapPackageInstalled(manifest.id)) {
                                "ETAP_PACKAGE_ALREADY_INSTALLED"
                            }
                            val approval = AgentApprovalCenter.requestExtensionInstall(
                                runId = runId,
                                packageId = manifest.id,
                                packageName = manifest.name,
                                version = manifest.version,
                                capabilities = manifest.capabilities,
                                fileCount = files.length() - (if (files.has("tools.json")) 1 else 0) + assetsBase64.length() + 1,
                                packageSha256 = java.security.MessageDigest.getInstance("SHA-256")
                                    .digest(archive)
                                    .joinToString("") { "%02x".format(it) },
                                contributionSummary = buildList {
                                    if (loaded.tools.isNotEmpty()) add("Agent 工具 ${loaded.tools.joinToString { it.name }}")
                                    if (loaded.skills.isNotEmpty()) add("Skill ${loaded.skills.joinToString { it.name }}")
                                    if (loaded.mcpServers.isNotEmpty()) add("MCP ${loaded.mcpServers.joinToString { it.definitionJson.optString("name", it.id) }}")
                                    if (loaded.themes.isNotEmpty()) add("主题 ${loaded.themes.joinToString { it.label }}")
                                    if (loaded.startupAnimations.isNotEmpty()) add("启动动画 ${loaded.startupAnimations.joinToString { it.label }}")
                                    if (assetsBase64.length() > 0) add("图片素材 ${assetsBase64.length()} 项")
                                    if (loaded.uiPages.isNotEmpty()) add("UI 页面 ${loaded.uiPages.size} 项")
                                    if (loaded.features.isNotEmpty()) add("静态功能 ${loaded.features.size} 项")
                                    if (loaded.promptSegments.isNotEmpty()) add("提示词 ${loaded.promptSegments.size} 项")
                                    if (loaded.hooks.isNotEmpty()) add("Hooks ${loaded.hooks.size} 项")
                                    if (loaded.executionBackends.isNotEmpty()) add("执行后端 ${loaded.executionBackends.size} 项")
                                    if (loaded.settingsSchema != null) add("设置表单")
                                }.joinToString("；").ifBlank { "无可见贡献" }.take(300),
                                isCancelled = isCancelled,
                            )
                            val approved = runCatching { JSONObject(approval.content) }.getOrNull()
                                ?.optBoolean("allowed", false) == true
                            if (!approved || isCancelled()) {
                                result(JSONObject().put("ok", false).put("code", "INSTALL_NOT_APPROVED"))
                            } else {
                                val installed = EtaKernel.installAndEnableApprovedEtapPackage(archive)
                                result(JSONObject()
                                    .put("ok", true)
                                    .put("id", installed.id)
                                    .put("name", installed.name)
                                    .put("version", installed.version)
                                    .put("state", "ENABLED")
                                    .put("grantedCapabilities", JSONArray(manifest.capabilities.sorted())))
                            }
                        }
                    } finally {
                        temp.delete()
                    }
                }
                else -> result(JSONObject().put("ok", false).put("code", "ACTION_UNSUPPORTED"))
            }
        } catch (failure: Throwable) {
            result(JSONObject()
                .put("ok", false)
                .put("code", failure.message ?: "EXTENSION_OPERATION_FAILED")
                .put("message", failure.message ?: "扩展操作失败"))
        }
    }

    private fun acceptEvent(
        session: AgentRuntimeSession,
        sessionId: String,
        event: AgentEvent,
        archivedEvents: MutableList<AgentEvent>?,
        entrySurfaceGuard: EntrySurfaceGuard?,
        checkpointRecorder: AgentRunCheckpointRecorder?,
    ) {
        checkpointRecorder?.accept(event)
        if (!session.emit(event)) return
        event.toPluginLifecycleEvent(sessionId, session.runId)?.let { lifecycleEvent ->
            EtaKernel.pluginHost()?.dispatchAgentLifecycleEvent(lifecycleEvent)
        }
        // 多 Subagent 并发会跨线程回调 acceptEvent；只缓存可落盘事件，避免瞬态进度堆积内存。
        if (archivedEvents != null) {
            event.recoveryProjection()?.let { durable ->
                synchronized(archivedEvents) {
                    archivedEvents.add(durable)
                }
            }
        }
        if (event is AgentEvent.ModelRetryScheduled) {
            AndroidAgentLogger.warn("Agent runtime event: ${event.toLogLine()}")
        } else if (event !is AgentEvent.AssistantBlockDelta) {
            AndroidAgentLogger.debug { "Agent runtime event: ${event.toLogLine()}" }
        }
        runCatching { onAcceptedEvent(event, entrySurfaceGuard) }
            .onFailure { throwable ->
                AndroidAgentLogger.warnThrottled("runtime_event_projection_failed") {
                    "Agent runtime event projection failed: type=${throwable.safeLogType()}"
                }
            }
    }

    private fun snapshotArchivedEvents(archivedEvents: MutableList<AgentEvent>?): List<AgentEvent> {
        if (archivedEvents == null) return emptyList()
        return synchronized(archivedEvents) { archivedEvents.toList() }
    }

    private fun expandComposerDirectivesPrompt(
        request: AgentRuntimeWire.RunRequest,
        directives: AgentComposerDirectives,
        currentConversationId: String?,
        modelContextWindowTokens: Int?,
        skillIndexService: SkillIndexService,
        skillLoader: SkillLoader,
        availableSkillIds: Set<String>,
        mcpSnapshot: McpRunSnapshot,
        isRoleplay: Boolean,
    ): String {
        if (directives.isEmpty) return request.prompt
        val enabledMcpServers: List<McpServerSetting> by lazy {
            runBlocking {
                runCatching { McpServerRepository.enabledServers() }
                    .onFailure { throwable ->
                        AndroidAgentLogger.warnThrottled("composer_mcp_servers_lookup_failed") {
                            "Enabled MCP servers lookup failed: type=${throwable.safeLogType()}"
                        }
                    }
                    .getOrDefault(emptyList())
            }
        }
        return AgentComposerPromptExpander.expand(
            basePrompt = request.prompt,
            directives = directives,
            resolveSkill = { skillId ->
                val entry = runCatching { skillIndexService.findInstalledSkill(skillId) }
                    .onFailure { throwable ->
                        AndroidAgentLogger.warnThrottled("composer_explicit_skill_lookup_failed") {
                            "Explicit skill lookup failed: type=${throwable.safeLogType()}"
                        }
                    }
                    .getOrNull()
                when {
                    entry == null || !entry.installed || !entry.enabled ->
                        AgentComposerPromptExpander.ExplicitSkillResolution.Unavailable(
                            skillId = skillId,
                            reasonCode = "not_found_or_disabled",
                        )
                    !SkillCompatibilityChecker.evaluate(entry).available || entry.id !in availableSkillIds ->
                        AgentComposerPromptExpander.ExplicitSkillResolution.Unavailable(
                            skillId = entry.id,
                            reasonCode = "incompatible",
                        )
                    else -> {
                        val loaded = runCatching {
                            skillLoader.load(entry, "user explicit skill invocation")
                        }.onFailure { throwable ->
                            AndroidAgentLogger.warnThrottled("composer_explicit_skill_load_failed") {
                                "Explicit skill load failed: type=${throwable.safeLogType()}"
                            }
                        }.getOrNull()
                        if (loaded == null) {
                            AgentComposerPromptExpander.ExplicitSkillResolution.Unavailable(
                                skillId = entry.id,
                                reasonCode = "load_failed",
                            )
                        } else {
                            AgentComposerPromptExpander.ExplicitSkillResolution.Loaded(
                                skillId = entry.id,
                                name = entry.name,
                                source = entry.source,
                                bodyMarkdown = loaded.bodyMarkdown,
                                rootPath = entry.rootPath,
                                skillFilePath = entry.skillFilePath,
                                scriptsDir = loaded.scriptsDir,
                                assetsDir = loaded.assetsDir,
                                references = loaded.loadedReferences,
                            )
                        }
                    }
                }
            },
            readMindVault = { target ->
                runCatching {
                    when (target) {
                        AgentMindVaultTarget.Memory ->
                            MindVaultRepository.snapshot(appContext, MindVolume.MEMORY).content
                        AgentMindVaultTarget.Focus ->
                            MindVaultRepository.snapshot(appContext, MindVolume.FOCUS).content
                        AgentMindVaultTarget.Rapport ->
                            MindVaultRepository.snapshot(appContext, MindVolume.RAPPORT).content
                        is AgentMindVaultTarget.Brief ->
                            MindVaultRepository.readBrief(appContext, target.slug)?.content
                    }
                }.onFailure { throwable ->
                    AndroidAgentLogger.warnThrottled("composer_mind_vault_read_failed") {
                        "Mind vault context reference read failed: type=${throwable.safeLogType()}"
                    }
                }.getOrNull()
            },
            isRoleplay = isRoleplay,
            resolveMcpHint = { hint ->
                resolveMcpHintAgainstEnabledServers(
                    hint = hint,
                    enabledServers = enabledMcpServers,
                    snapshot = mcpSnapshot,
                )
            },
            resolveConversation = { targetId ->
                val stored = loadStoredConversation(targetId)
                if (stored == null) {
                    AgentComposerPromptExpander.ConversationResolution.NotFound(targetId)
                } else {
                    buildConversationResolution(
                        conversationId = stored.conversationId,
                        title = stored.title,
                        messages = stored.messages,
                        isTargetRoleplay = stored.isRoleplay,
                    )
                }
            },
            modelContextWindowTokens = modelContextWindowTokens,
            currentConversationId = currentConversationId,
        )
    }

    private data class StoredConversationRecord(
        val conversationId: String,
        val title: String,
        val messages: List<AgentModelClient.ConversationMessage>,
        val isRoleplay: Boolean,
    )

    private fun loadStoredConversation(targetConversationId: String): StoredConversationRecord? {
        val cleanId = targetConversationId.trim()
        if (cleanId.isEmpty() || cleanId.length > 128) return null
        return runBlocking {
            runCatching {
                val dao = EtaDatabase.get(appContext).conversationDao()
                val metadata = dao.conversationMetadataRow(cleanId) ?: return@runCatching null
                val checkpoint = dao.contextCheckpoint(cleanId)
                val transcript = runCatching {
                    AgentConversationCodec.decodeTranscript(checkpoint?.journalJson)
                }.getOrDefault(emptyList())
                    .ifEmpty {
                        runCatching {
                            AgentConversationCodec.decodeTranscript(checkpoint?.historyJson)
                        }.getOrDefault(emptyList())
                    }
                    .ifEmpty {
                        dao.messagesPage(cleanId, limit = 500, offset = 0).mapNotNull { row ->
                            if (row.type != "user" && row.type != "assistant") return@mapNotNull null
                            if (row.content.isBlank()) return@mapNotNull null
                            AgentModelClient.ConversationMessage(
                                role = row.type,
                                content = row.content,
                                messageId = row.id,
                            )
                        }
                    }
                StoredConversationRecord(
                    conversationId = metadata.id,
                    title = metadata.title,
                    messages = transcript,
                    isRoleplay = metadata.roleplayJson.isNotBlank(),
                )
            }.onFailure { throwable ->
                AndroidAgentLogger.warnThrottled("runtime_cross_conversation_load_failed") {
                    "Cross-conversation history load failed: type=${throwable.safeLogType()}"
                }
            }.getOrNull()
        }
    }

    private fun enrichPulseArchivePayload(
        request: AgentRuntimeWire.RunRequest,
        gate: ProactiveActionGate,
    ): AgentRuntimeWire.RunRequest {
        val handoff = request.handoff ?: return request
        val payload = AgentExternalArchivePayload.from(handoff.payload) ?: return request
        val briefSlug = gate.writtenBriefSlug ?: payload.briefSlug
        val proposal = gate.pendingProposal?.let { prop ->
            if (prop.evidenceBriefSlug == null && briefSlug != null) {
                prop.copy(evidenceBriefSlug = briefSlug)
            } else {
                prop
            }
        }
        val pendingJson = proposal?.encode() ?: payload.pendingActionJson
        if (briefSlug == payload.briefSlug && pendingJson == payload.pendingActionJson) {
            return request
        }
        val updated = payload.copy(
            briefSlug = briefSlug,
            pendingActionJson = pendingJson,
        )
        return request.copy(
            handoff = handoff.copy(payload = updated.toJson()),
        )
    }

    companion object {
        /**
         * 仅信任来自 Eta UI（`AGENT_UI_HANDOFF_SOURCE`）的正常对话请求；
         * 其他来源或非对话操作一律忽略结构化指令，防止伪造注入。
         */
        internal fun resolveTrustedComposerDirectives(
            request: AgentRuntimeWire.RunRequest,
        ): AgentComposerDirectives {
            if (request.operation != AgentRuntimeWire.OP_CHAT) return AgentComposerDirectives.EMPTY
            val handoff = request.handoff
                ?.takeIf { it.source == AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE }
                ?: return AgentComposerDirectives.EMPTY
            val uiPayload = AgentUiHandoffPayload.from(handoff.payload)
            return AgentComposerDirectives.merge(
                primary = AgentComposerDirectives(
                    explicitSkillIds = request.explicitSkillIds,
                    contextReferences = request.contextReferences,
                ),
                secondary = AgentComposerDirectives(
                    explicitSkillIds = uiPayload.explicitSkillIds,
                    contextReferences = uiPayload.contextReferences,
                ),
            )
        }

        /**
         * 将前端传入的 [AgentContextReference.McpHint] 对照真实已启用的 MCP 服务器列表校验：
         * 仅放行已启用服务器及其已启用工具，绝不信任未启用或伪造的 ID，且不透出 URL 或凭据。
         */
        internal fun resolveMcpHintAgainstEnabledServers(
            hint: AgentContextReference.McpHint,
            enabledServers: List<McpServerSetting>,
            snapshot: McpRunSnapshot = McpRunSnapshot.EMPTY,
        ): AgentComposerPromptExpander.McpHintResolution {
            val server = enabledServers.firstOrNull { it.enabled && it.id == hint.serverId }
                ?: return AgentComposerPromptExpander.McpHintResolution.Unavailable(
                    serverId = hint.serverId,
                    reasonCode = "server_not_enabled",
                )
            val activeToolNames = server.activeTools.map { it.name }
            if (activeToolNames.isEmpty()) {
                return AgentComposerPromptExpander.McpHintResolution.Unavailable(
                    serverId = server.id,
                    reasonCode = "no_enabled_tools",
                )
            }
            val modelToolNamesByRaw = snapshot.tools
                .asSequence()
                .filter { it.server.id == server.id }
                .associate { it.definition.name to it.modelName }
            val requestedTool = hint.toolName?.trim()?.takeIf { it.isNotEmpty() }
            if (requestedTool != null) {
                if (requestedTool !in activeToolNames) {
                    return AgentComposerPromptExpander.McpHintResolution.Unavailable(
                        serverId = server.id,
                        reasonCode = "tool_not_enabled",
                    )
                }
                return AgentComposerPromptExpander.McpHintResolution.Resolved(
                    serverId = server.id,
                    serverName = server.name,
                    targetToolName = requestedTool,
                    targetModelToolName = modelToolNamesByRaw[requestedTool],
                    usesCatalogMode = snapshot.usesCatalogMode,
                )
            }
            return AgentComposerPromptExpander.McpHintResolution.Resolved(
                serverId = server.id,
                serverName = server.name,
                enabledToolNames = activeToolNames,
                enabledModelToolNames = modelToolNamesByRaw,
                usesCatalogMode = snapshot.usesCatalogMode,
            )
        }

        internal fun buildConversationResolution(
            conversationId: String,
            title: String,
            messages: List<AgentModelClient.ConversationMessage>,
            isTargetRoleplay: Boolean = false,
        ): AgentComposerPromptExpander.ConversationResolution.Found {
            val excerpts = messages.mapIndexedNotNull { index, item ->
                if (item.role != "user" && item.role != "assistant") return@mapIndexedNotNull null
                val plainText = when (val parsed = runCatching { AgentConversationCodec.toAgentMessage(item) }.getOrNull()) {
                    is AgentMessage.User -> parsed.plainText("\n")
                    is AgentMessage.Assistant -> parsed.textContent
                    else -> item.content
                }.trim()
                if (plainText.isEmpty()) return@mapIndexedNotNull null
                val isCheckpoint = item.contextSummary || item.compactionArchiveId.isNotBlank()
                AgentComposerPromptExpander.ConversationTurnExcerpt(
                    index = index,
                    role = item.role,
                    content = plainText,
                    isCheckpoint = isCheckpoint,
                )
            }
            return AgentComposerPromptExpander.ConversationResolution.Found(
                conversationId = conversationId,
                title = title,
                messages = excerpts,
                totalMessages = messages.size,
                isTargetRoleplay = isTargetRoleplay,
            )
        }

        internal fun shouldDisposeBrowserSessionOnFinish(
            handoff: AgentRuntimeWire.EntryHandoff?,
            browserKey: String,
            scheduledRunContext: ScheduledTaskRunContext?,
        ): Boolean =
            browserKey.startsWith("run:") ||
                handoff?.source == AgentRuntimeWire.ETA_MIND_PULSE_HANDOFF_SOURCE ||
                scheduledRunContext?.sessionMode == ScheduledTaskSessionMode.ISOLATED

        internal fun supportsHistoryTool(operation: String): Boolean =
            operation == AgentRuntimeWire.OP_CHAT || operation == AgentRuntimeWire.OP_COMPACT

        internal fun buildRunTools(
            mcpTools: JSONArray,
            subagentAllowed: Boolean,
            includeHistoryTool: Boolean,
            includeCharacterMemoryTools: Boolean,
            isToolEnabled: (String) -> Boolean = Prefs::isToolEnabled,
            includeScheduledManageTool: Boolean = false,
            includeScheduledSelfRunTools: Boolean = false,
            includeImageGenTool: Boolean = false,
            includeVideoGenTool: Boolean = false,
            includeAudioGenTool: Boolean = false,
        ): JSONArray = JSONArray(mcpTools.toString()).also { tools ->
            if (subagentAllowed && NativeFeatures.isEnabled(NativeSubagentFeature::class.java)) AgentSubagentToolCatalog.appendSchemas(tools)
            if (includeHistoryTool) tools.put(AgentConversationToolCatalog.schema())
            if (includeScheduledManageTool && NativeFeatures.isEnabled(NativeSchedulerFeature::class.java)) ScheduledTaskToolCatalog.appendManageTool(tools)
            if (includeScheduledSelfRunTools && NativeFeatures.isEnabled(NativeSchedulerFeature::class.java)) ScheduledTaskToolCatalog.appendSelfRunTools(tools)
            val multimodalEnabled = NativeFeatures.isEnabled(NativeMultimodalFeature::class.java)
            if (includeImageGenTool && multimodalEnabled) ImageGenToolCatalog.appendTo(tools)
            if (includeVideoGenTool && multimodalEnabled) VideoGenToolCatalog.appendTo(tools)
            if (includeAudioGenTool && multimodalEnabled) AudioGenToolCatalog.appendTo(tools)
            if (includeCharacterMemoryTools) {
                val temp = JSONArray().also(CharacterMemoryTools::appendSchemas)
                for (index in 0 until temp.length()) {
                    val schema = temp.getJSONObject(index)
                    val name = schema.getJSONObject("function").getString("name")
                    if (isToolEnabled(name)) {
                        tools.put(schema)
                    }
                }
            }
        }
    }
}
