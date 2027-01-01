package io.github.mangi.eta.ui.state

import io.github.mangi.eta.ui.model.ComposerReferenceUi

import io.github.mangi.eta.agent.team.SuperAgentRepository
import io.github.mangi.eta.agent.model.AgentControlCatalog
import io.github.mangi.eta.agent.model.AgentPresetCatalog
import io.github.mangi.eta.agent.model.AgentPresetProfile
import io.github.mangi.eta.agent.model.AgentContextSnapshot
import io.github.mangi.eta.agent.model.AgentWorkflowBinding

import android.content.Context
import android.content.SharedPreferences
import android.widget.Toast
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import io.github.mangi.eta.EtaApp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.device.RootAccess
import io.github.mangi.eta.agent.device.AgentFileReferenceGateway
import io.github.mangi.eta.agent.evolution.EvolutionSkillSuggestion
import io.github.mangi.eta.agent.media.AgentImageCodec
import io.github.mangi.eta.agent.model.AgentFileReference
import io.github.mangi.eta.agent.model.AgentFileReferenceKind
import io.github.mangi.eta.agent.model.AgentFileReferencePolicy
import io.github.mangi.eta.agent.model.AgentFileReferencePromptCodec
import io.github.mangi.eta.agent.model.AgentPromptReference
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.model.ConversationTitleGenerator
import io.github.mangi.eta.agent.roleplay.CharacterCardCodec
import io.github.mangi.eta.agent.roleplay.CharacterMacros
import io.github.mangi.eta.agent.roleplay.CharacterProfile
import io.github.mangi.eta.agent.roleplay.RoleplayBinding
import io.github.mangi.eta.agent.roleplay.RoleplayMessageLink
import io.github.mangi.eta.agent.roleplay.RoleplayMessageState
import io.github.mangi.eta.data.repository.ConversationBranchUnavailable
import io.github.mangi.eta.data.repository.CharacterRepository
import io.github.mangi.eta.agent.runtime.ipc.AgentEvent
import io.github.mangi.eta.agent.runtime.AgentConversationIdentity
import io.github.mangi.eta.agent.runtime.AgentConversationIdentity.archiveConversationId
import io.github.mangi.eta.agent.browser.BrowserSessionRegistry
import io.github.mangi.eta.agent.browser.browserPagePool
import io.github.mangi.eta.agent.runtime.AgentExecutionService
import io.github.mangi.eta.agent.runtime.archive.AgentExternalArchivePayload
import io.github.mangi.eta.agent.runtime.archive.AgentRunArchiveStore
import io.github.mangi.eta.agent.runtime.archive.AgentRunCheckpointStore
import io.github.mangi.eta.agent.runtime.ipc.AgentRuntimeClient
import io.github.mangi.eta.agent.runtime.ipc.AgentRuntimeWire
import io.github.mangi.eta.agent.subagent.RoleLibraryCatalog
import io.github.mangi.eta.agent.subagent.SubagentProfileCatalog
import io.github.mangi.eta.agent.runtime.ipc.AgentUiHandoffPayload
import io.github.mangi.eta.agent.scheduler.ScheduledTaskRunContext
import io.github.mangi.eta.config.AgentSendMode
import io.github.mangi.eta.data.model.ScheduledTaskSessionMode
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.safeLogType
import io.github.mangi.eta.data.model.ModelReasoningCapabilities
import io.github.mangi.eta.data.model.Project
import io.github.mangi.eta.data.model.ProjectWorkingDirKind
import io.github.mangi.eta.data.model.ProviderSetting
import io.github.mangi.eta.data.model.ReasoningEffort
import io.github.mangi.eta.data.model.enabledModel
import io.github.mangi.eta.data.repository.McpServerRepository
import io.github.mangi.eta.data.repository.ProjectRepository
import io.github.mangi.eta.data.repository.backup.EtaBackupRepository
import io.github.mangi.eta.data.repository.backup.EtaBackupSummary
import io.github.mangi.eta.data.repository.migration.EtaMigrationManifest
import io.github.mangi.eta.data.repository.migration.EtaMigrationRepository
import io.github.mangi.eta.data.repository.migration.EtaMigrationSummary
import io.github.mangi.eta.data.repository.ProviderRepository
import io.github.mangi.eta.data.repository.RuntimeConfigRepository
import io.github.mangi.eta.ui.IncomingShareRequest
import io.github.mangi.eta.ui.model.AgentChatHomeUiState
import io.github.mangi.eta.ui.model.AgentChatMessageUi
import io.github.mangi.eta.ui.model.AgentMessageUi
import io.github.mangi.eta.ui.model.AgentModelPickerProjector
import io.github.mangi.eta.ui.model.AgentModelPickerUiState
import io.github.mangi.eta.ui.model.ConnectorSuggestionUi
import io.github.mangi.eta.ui.model.ConversationPaneUiState
import io.github.mangi.eta.ui.model.ConversationHistoryLoadState
import io.github.mangi.eta.ui.model.MessageEditUiState
import io.github.mangi.eta.ui.model.usableModelProviders
import io.github.mangi.eta.ui.model.PendingFileReferenceUi
import io.github.mangi.eta.ui.model.PendingImageUi
import io.github.mangi.eta.ui.model.ProjectSummaryUi
import io.github.mangi.eta.ui.model.QueuedMessageUi
import io.github.mangi.eta.ui.model.RoleChatBadgeUi
import io.github.mangi.eta.ui.model.SystemNoticeCode
import io.github.mangi.eta.ui.model.SystemNoticeMessageUi
import io.github.mangi.eta.ui.model.UserMessageUi
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import io.github.mangi.eta.ui.app.AgentRunAutoResume
import io.github.mangi.eta.ui.screens.mcp.ConnectorRecommendationInbox
import io.github.mangi.eta.ui.screens.mcp.ConnectorRecommendationStore
import io.github.mangi.eta.plugin.ContextSourceDescriptor
import io.github.mangi.eta.plugin.AgentWorkflowDescriptor
import io.github.mangi.eta.plugin.EtaKernel
import io.github.mangi.eta.plugin.DshGoNativeBridge

internal class AgentAppState(
    context: Context,
    private val scope: CoroutineScope,
    initialConversations: AgentConversationStore.Snapshot = AgentConversationStore.loadMetadata(context),
    private val titleGenerator: ConversationTitleGenerator = ConversationTitleGenerator(),
) {
    private val appContext = context.applicationContext
    private val connectorRecommendationStore = ConnectorRecommendationStore(appContext)
    private val runMessageProjector = AgentRunMessageProjector()
    private val runStore = AgentRunStore(scope) { runId, event -> applyRunEvent(runId, event) }
    private val pendingConversationDeletes = mutableSetOf<String>()
    private val persistenceLock = Any()
    private var persistenceJob: Job? = null
    @Volatile
    private var persistenceFailureReported = false
    // 导入期间暂停保存：旧状态的增量保存会删除刚导入的会话；导入成功后整体重载，失败时数据库已回滚。
    private var persistencePaused = false
    private val runtimeRecoveryInProgress = AtomicBoolean(false)
    @Volatile
    private var conversationPersistence = AgentConversationPersistence(initialConversations)
    private var currentReasoningCapabilities: ModelReasoningCapabilities? = null
    private var currentDraftReasoningCustomized = false
    private var localPrefsListener: SharedPreferences.OnSharedPreferenceChangeListener? = null
    private var providers: List<ProviderSetting> = emptyList()
    private var defaultModelId: String? = null
    private var defaultProviderId: String? = null
    private val attachmentController = AgentAttachmentController(
        appContext = appContext,
        scope = scope,
        currentHomeState = { homeState },
        selectedConversationId = { selectedConversationId },
        createConversation = { createConversation() },
        updateCurrentConversation = { next, updateTimestamp ->
            updateCurrentConversation(next, updateTimestamp = updateTimestamp)
        },
    )
    private val summaryProjector = ConversationSummaryProjector(
        appContext = appContext,
        noticeText = ::noticeText,
        guiStatus = runStore::guiStatus,
        roleIdentity = ::roleIdentity,
    )
    private val conversationLoadMutex = Mutex()
    private val conversationContentPins = mutableMapOf<String, Int>()
    private var conversationSelectionJob: Job? = null
    private var conversationSelectionVersion = 0L
    private var historyPageJob: Job? = null
    private var historyPageVersion = 0L
    private var historyPageReleasesEarlier = false
    private var conversationSearchJob: Job? = null
    private var persistedSearchMatches: Set<String> = emptySet()
    private val pendingAutoTitleFallbacks = mutableMapOf<String, String>()
    private val autoTitleAttemptedIds = mutableSetOf<String>()
    private val autoGeneratedTitleIds = mutableSetOf<String>()
    private val manuallyRenamedConversationIds = mutableSetOf<String>()
    private val titleGenerationJobs = mutableMapOf<String, Job>()
    /** 目标模式自动续跑计数，防止模型反复不输出完成标记导致无限续跑。 */
    private val goalContinuationCounts = mutableMapOf<String, Int>()

    private var branchingConversationId by mutableStateOf<String?>(null)
    val isBranchingCurrentConversation: Boolean
        get() = branchingConversationId != null && branchingConversationId == selectedConversationId

    var isLoadingConversation by mutableStateOf(false)
        private set
    var conversationLoadFailed by mutableStateOf(false)
        private set
    var historyLoadState by mutableStateOf(ConversationHistoryLoadState.Idle)
        private set
    val isLoadingEarlierMessages: Boolean get() = historyLoadState == ConversationHistoryLoadState.Loading

    private var selectedConversationId: String? = initialConversations.selectedConversationId
    private val contextSourceSelection = ContextSourceSelection()
    private val workflowSelection = WorkflowSelection()
    private var conversationsById: Map<String, AgentChatHomeUiState> = initialConversations.conversationsById
    private var conversationTitles: Map<String, String> = initialConversations.titles
    private var conversationUpdatedAt: Map<String, Long> = initialConversations.updatedAt
    private var conversationPinnedIds: Set<String> = initialConversations.pinnedIds
    private var conversationProjectIds: Map<String, String> = initialConversations.projectIds

    var projects by mutableStateOf<List<Project>>(initialConversations.projects)
        private set

    /** 尚未落盘的新建对话所归属的项目 ID（来自项目行新建按钮或项目内新建对话）。 */
    private var draftProjectId by mutableStateOf<String?>(null)

    val currentConversationProject: Project?
        get() {
            val projectId = selectedConversationId?.let(conversationProjectIds::get) ?: draftProjectId
            return projectId?.let { id -> projects.firstOrNull { it.id == id } }
        }

    val activeContextSources: List<ContextSourceDescriptor>
        get() = EtaKernel.activeContextSources()

    val selectedContextSourceDescriptor: ContextSourceDescriptor?
        get() = contextSourceSelection.selected

    val activeAgentWorkflows: List<AgentWorkflowDescriptor>
        get() = EtaKernel.activeAgentWorkflowDescriptors()

    val selectedWorkflowId: String?
        get() = homeState.workflowId

    fun selectWorkflow(workflowId: String?) {
        if (!homeState.isConversationLoaded || homeState.isStreaming) return
        workflowSelection.select(workflowId)
        updateCurrentConversation(homeState.copy(workflowId = workflowSelection.selectedWorkflowId))
        if (selectedConversationId != null) persistConversations()
    }

    /** 切换当前会话的 Agent 预设；已有会话立即持久化，草稿会话在首次落盘时随会话保存。 */
    fun selectAgentPreset(presetId: String) {
        if (!homeState.isConversationLoaded || homeState.isStreaming) return
        val resolved = AgentPresetCatalog.find(presetId).id
        if (homeState.agentPresetId == resolved) return
        updateCurrentConversation(homeState.copy(agentPresetId = resolved))
        if (selectedConversationId != null) persistConversations()
    }

    val currentAgentPreset: AgentPresetProfile
        get() = AgentPresetCatalog.find(homeState.agentPresetId)

    /** 切换当前会话的插件 Agent 控制项（计划/目标/省 Token 等），按会话持久化。 */
    fun toggleAgentControl(controlId: String, enabled: Boolean) {
        if (!homeState.isConversationLoaded || homeState.isStreaming) return
        val current = homeState.enabledAgentControlIds
        val next = if (enabled) current + controlId else current - controlId
        if (next == current) return
        val turnedOffGoal = AgentControlCatalog.active(current).any { it.goalMode && it.id !in next }
        if (controlId == AgentControlCatalog.SUPER_AGENT_CONTROL_ID) {
            val conversationId = selectedConversationId
            // 开启 Super Agent 模式本身不创建任务：任务要等真正发送目标或从任务页新建时再创建，
            // 否则反复开关会留下多条“等待用户给目标”的重复卡片。关闭时仍把进行中任务标记为已关闭。
            if (!enabled && conversationId != null) {
                SuperAgentRepository.disableForConversation(appContext, conversationId, System.currentTimeMillis())
            }
        }
        updateCurrentConversation(
            homeState.copy(
                enabledAgentControlIds = next,
                goal = if (turnedOffGoal) "" else homeState.goal,
            )
        )
        if (turnedOffGoal && selectedConversationId != null) {
            AgentSessionExtrasStore.setGoal(appContext, selectedConversationId!!, "")
            goalContinuationCounts.remove(selectedConversationId)
        }
        if (selectedConversationId != null) persistConversations()
    }

    /** 关闭目标模式：清空当前目标并关闭所有 goalMode 控制项。 */
    fun clearGoal() {
        val conversationId = selectedConversationId
        val state = homeState
        val goalControlIds = AgentControlCatalog.active(state.enabledAgentControlIds)
            .filter { it.goalMode }
            .map { it.id }
            .toSet()
        if (state.goal.isBlank() && goalControlIds.isEmpty()) return
        val next = state.copy(goal = "", enabledAgentControlIds = state.enabledAgentControlIds - goalControlIds)
        updateCurrentConversation(next)
        if (conversationId != null) {
            AgentSessionExtrasStore.setGoal(appContext, conversationId, "")
            goalContinuationCounts.remove(conversationId)
            persistConversations()
        }
    }

    /** 点击 Skill / 插件行：在输入框上方快速引用或取消引用。 */
    fun toggleComposerReference(kind: String, id: String, name: String) {
        val state = homeState
        val existing = state.composerReferences
        val next = if (existing.any { it.kind == kind && it.id == id }) {
            existing.filterNot { it.kind == kind && it.id == id }
        } else {
            existing + ComposerReferenceUi(kind, id, name)
        }
        updateCurrentConversation(state.copy(composerReferences = next))
        if (selectedConversationId != null) persistConversations()
    }

    fun removeComposerReference(kind: String, id: String) {
        val state = homeState
        val next = state.composerReferences.filterNot { it.kind == kind && it.id == id }
        if (next.size == state.composerReferences.size) return
        updateCurrentConversation(state.copy(composerReferences = next))
        if (selectedConversationId != null) persistConversations()
    }

    fun selectContextSource(descriptor: ContextSourceDescriptor?) {
        contextSourceSelection.select(descriptor, activeContextSources)
    }

    fun reconcileContextSourceSelection() {
        contextSourceSelection.reconcile(activeContextSources)
    }

    private fun consumeContextSourceReference(): ContextSourceDescriptor? =
        contextSourceSelection.consume(activeContextSources)

    var homeState by mutableStateOf(
        selectedConversationId?.let(conversationsById::get) ?: emptyChatState(defaultReasoningEffort(null))
    )
        private set

    var modelPickerState by mutableStateOf(AgentModelPickerUiState())
        private set

    /** 聊天页里的一次性连接器推荐；发送消息时异步匹配目录，不阻塞主链路。 */
    var connectorSuggestion by mutableStateOf<ConnectorSuggestionUi?>(null)
        private set

    var conversationPaneState by mutableStateOf(
        ConversationPaneUiState(
            conversations = emptyList(),
            selectedConversationId = selectedConversationId,
            searchQuery = "",
        )
    )
        private set

    /** 顶栏身份徽标：仅当当前会话绑定了角色库角色时返回。 */
    val homeRoleBadge: RoleChatBadgeUi?
        get() = homeState.roleId?.let(::roleIdentity)

    private fun roleIdentity(roleId: String): RoleChatBadgeUi {
        val entry = RoleLibraryCatalog.find(appContext, roleId)
        return RoleChatBadgeUi(name = entry?.name ?: roleId, emoji = entry?.emoji)
    }

    val currentConversationTitle: String?
        get() {
            val state = homeState
            if (state.roleplay == null && state.messages.isEmpty() && !state.hasEarlierMessages) return null
            val id = conversationPaneState.selectedConversationId ?: return null
            return conversationTitles[id]?.takeIf(String::isNotBlank)
        }

    init {
        refreshConversationSummaries()
        observeRuntimeSelection()
        observeDefaultReasoningPreferences()
        observeConnectorRecommendations()
        observeCharacterUpdates()
        // 冷启动只加载元数据；选中会话的内容在 IO 上异步补齐，避免构造期解码大 history。
        selectedConversationId
            ?.takeIf { conversationsById[it]?.isConversationLoaded == false }
            ?.let(::selectConversation)
        runtimeRecoveryInProgress.set(true)
        scope.launch(Dispatchers.IO) {
            try {
                recoverRuntimeRuns()
                importArchivedExternalRuns()
            } finally {
                runtimeRecoveryInProgress.set(false)
            }
        }
    }

    private fun observeRuntimeSelection() {
        scope.launch(Dispatchers.IO) {
            combine(
                RuntimeConfigRepository.selectedProviderIdFlow(),
                RuntimeConfigRepository.selectedModelIdFlow(),
                ProviderRepository.providersFlow(),
            ) { providerId, modelId, providers ->
                Triple(providerId, modelId, providers)
            }
                .distinctUntilChanged()
                .collectLatest { (providerId, modelId, providers) ->
                    withContext(Dispatchers.Main) {
                        this@AgentAppState.providers = providers
                        defaultProviderId = providerId
                        defaultModelId = modelId
                        refreshConversationModel()
                    }
                }
        }
    }

    private fun observeCharacterUpdates() {
        scope.launch(Dispatchers.IO) {
            CharacterRepository.characterUpdates().collect { profile ->
                val cardJson = CharacterCardCodec.encodeJson(profile.card)
                withContext(Dispatchers.Main.immediate) {
                    syncCharacterProfile(profile, cardJson)
                }
            }
        }
    }

    private fun syncCharacterProfile(profile: CharacterProfile, cardJson: String) {
        val newName = profile.card.name
        val newAvatar = profile.avatarPath
        val updatedConversations = conversationsById.toMutableMap()
        val updatedTitles = conversationTitles.toMutableMap()
        val unloadedMatchedIds = mutableSetOf<String>()
        var changed = false

        for ((id, state) in conversationsById) {
            val loadedRoleplay = state.roleplay
            when {
                state.isConversationLoaded && loadedRoleplay?.characterId == profile.id -> {
                    val updatedBinding = loadedRoleplay.copy(
                        cardSnapshotJson = cardJson,
                        characterName = newName,
                        avatarPath = newAvatar,
                    )
                    if (updatedBinding != loadedRoleplay) {
                        updatedConversations[id] = state.copy(roleplay = updatedBinding)
                        changed = true
                    }
                    if (id !in manuallyRenamedConversationIds &&
                        updatedTitles[id] == loadedRoleplay.characterName &&
                        loadedRoleplay.characterName != newName
                    ) {
                        updatedTitles[id] = newName
                        if (pendingAutoTitleFallbacks[id] == loadedRoleplay.characterName) {
                            pendingAutoTitleFallbacks[id] = newName
                        }
                        changed = true
                    }
                }

                !state.isConversationLoaded && state.conversationCharacterId == profile.id -> {
                    unloadedMatchedIds += id
                    val oldName = state.conversationCharacterName
                    if (oldName != newName || state.conversationCharacterAvatarPath != newAvatar) {
                        updatedConversations[id] = state.copy(
                            conversationCharacterName = newName,
                            conversationCharacterAvatarPath = newAvatar,
                        )
                        changed = true
                    }
                    if (oldName != null &&
                        id !in manuallyRenamedConversationIds &&
                        updatedTitles[id] == oldName &&
                        oldName != newName
                    ) {
                        updatedTitles[id] = newName
                        changed = true
                    }
                }
            }
        }

        if (!changed && unloadedMatchedIds.isEmpty()) return
        if (changed) {
            conversationsById = updatedConversations
            conversationTitles = updatedTitles
            selectedConversationId?.let { id ->
                updatedConversations[id]?.let { homeState = it }
            }
            refreshConversationSummaries()
        }
        if (unloadedMatchedIds.isNotEmpty()) {
            synchronized(persistenceLock) {
                if (!persistencePaused) {
                    val previous = persistenceJob
                    persistenceJob = scope.launch(Dispatchers.IO) {
                        try {
                            previous?.join()
                            AgentConversationStore.syncCharacterBindings(
                                context = appContext,
                                conversationIds = unloadedMatchedIds,
                                characterId = profile.id,
                                cardSnapshotJson = cardJson,
                                characterName = newName,
                                avatarPath = newAvatar,
                            )
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Throwable) {
                            AndroidAgentLogger.error(
                                "Character conversation sync failed: type=${failure.safeLogType()}",
                            )
                        }
                    }
                }
            }
        }
        if (changed) {
            persistConversations()
        }
    }

    /**
     * 选择器、思考强度与上下文窗口统一投影自当前会话的有效模型：
     * 会话绑定的模型仍可用时用它，否则用默认模型。回落只影响显示与发送，不改写会话绑定，
     * 模型重新启用后会话自动回到原模型；真正发送后才把实际模型写入绑定。
     */
    private fun refreshConversationModel() {
        val bound = providers.enabledModel(homeState.modelId)
        val pickerState = if (bound != null) {
            AgentModelPickerProjector.project(providers, bound.provider.id, bound.model.id)
        } else {
            AgentModelPickerProjector.project(providers, defaultProviderId, defaultModelId)
        }
        modelPickerState = pickerState.copy(isChanging = modelPickerState.isChanging)
        val effective = bound ?: providers.enabledModel(pickerState.selectedModel?.id)
        currentReasoningCapabilities = effective?.let { (provider, model) ->
            RuntimeConfigRepository.reasoningCapabilities(provider, model)
        }
        if (!homeState.isConversationLoaded) return
        val resolved = if (isUnboundBlankDraft() && !currentDraftReasoningCustomized) {
            val effort = defaultReasoningEffort(currentReasoningCapabilities)
            homeState.copy(
                thinkingEnabled = effort.enablesReasoning,
                reasoningEffort = effort,
                availableReasoningEfforts = currentReasoningCapabilities?.selectableEfforts.orEmpty(),
            )
        } else {
            homeState.withCurrentReasoningCapabilities()
        }
        val conversationId = selectedConversationId
        if (conversationId == null) homeState = resolved
        else updateConversation(conversationId, resolved, updateTimestamp = false)
    }

    private fun isUnboundBlankDraft(): Boolean =
        selectedConversationId == null &&
            homeState.messages.isEmpty() &&
            !homeState.hasEarlierMessages

    private fun defaultReasoningEffort(
        capabilities: ModelReasoningCapabilities? = currentReasoningCapabilities,
    ): ReasoningEffort {
        if (!agentBooleanForUi(Prefs.Keys.AGENT_THINKING_ENABLED)) {
            return capabilities?.normalize(ReasoningEffort.OFF) ?: ReasoningEffort.OFF
        }
        val requested = Prefs.defaultReasoningEffort(Prefs.localAgentPreferences())
        return capabilities?.normalize(requested) ?: requested
    }

    private fun observeDefaultReasoningPreferences() {
        val prefs = Prefs.localAgentPreferences() ?: return
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key != Prefs.Keys.AGENT_THINKING_ENABLED &&
                key != Prefs.Keys.AGENT_DEFAULT_REASONING_EFFORT
            ) {
                return@OnSharedPreferenceChangeListener
            }
            scope.launch(Dispatchers.Main.immediate) {
                syncUnboundDraftDefaultReasoning()
            }
        }
        localPrefsListener = listener
        prefs.registerOnSharedPreferenceChangeListener(listener)
        scope.coroutineContext[Job]?.invokeOnCompletion {
            prefs.unregisterOnSharedPreferenceChangeListener(listener)
        }
    }

    private fun syncUnboundDraftDefaultReasoning() {
        if (!homeState.isConversationLoaded || !isUnboundBlankDraft() || currentDraftReasoningCustomized) return
        val effort = defaultReasoningEffort(currentReasoningCapabilities)
        homeState = homeState.copy(
            thinkingEnabled = effort.enablesReasoning,
            reasoningEffort = effort,
            availableReasoningEfforts = currentReasoningCapabilities?.selectableEfforts.orEmpty(),
        )
    }

    private fun AgentChatHomeUiState.withCurrentReasoningCapabilities(): AgentChatHomeUiState {
        val capabilities = currentReasoningCapabilities
        if (capabilities == null) {
            if (isUnboundBlankDraft()) {
                val effort = defaultReasoningEffort(null)
                return copy(
                    thinkingEnabled = effort.enablesReasoning,
                    reasoningEffort = effort,
                    availableReasoningEfforts = emptyList(),
                )
            }
            return copy(availableReasoningEfforts = emptyList())
        }
        val normalized = capabilities.normalize(reasoningEffort)
        return copy(
            thinkingEnabled = normalized.enablesReasoning,
            reasoningEffort = normalized,
            availableReasoningEfforts = capabilities.selectableEfforts,
        )
    }

    private val AgentChatHomeUiState.effectiveModelId: String?
        get() = providers.enabledModel(modelId)?.model?.id
            ?: AgentModelPickerProjector.project(providers, defaultProviderId, defaultModelId).selectedModel?.id

    fun refreshRuntimeResults() {
        if (!runtimeRecoveryInProgress.compareAndSet(false, true)) return
        scope.launch(Dispatchers.IO) {
            try {
                recoverRuntimeRuns()
                importArchivedExternalRuns()
            } finally {
                runtimeRecoveryInProgress.set(false)
            }
        }
    }

    suspend fun exportBackup(output: OutputStream): EtaBackupSummary =
        EtaBackupRepository.export(appContext, output)

    suspend fun exportMigrationPackage(output: OutputStream, passphrase: String?): EtaMigrationSummary =
        EtaMigrationRepository.export(appContext, output, passphrase)

    suspend fun inspectMigrationPackage(input: InputStream): EtaMigrationManifest =
        EtaMigrationRepository.inspect(appContext, input)

    suspend fun importMigrationPackage(input: InputStream, passphrase: String?): EtaMigrationSummary =
        runExclusiveAgentImport { onCommitted ->
            EtaMigrationRepository.import(appContext, input, passphrase, onCommitted)
        }

    suspend fun importBackup(input: InputStream): EtaBackupSummary =
        runExclusiveAgentImport { onCommitted ->
            EtaBackupRepository.import(appContext, input, onCommitted = onCommitted)
        }

    /** 普通备份与完整迁移包共用：先确认没有运行的 Agent 任务，再暂停会话持久化后整包替换。 */
    private suspend fun <T> runExclusiveAgentImport(
        importBlock: suspend (onCommitted: () -> Unit) -> T,
    ): T {
        val locallyBusy = withContext(Dispatchers.Main.immediate) {
            branchingConversationId != null || runStore.hasActiveRuns || conversationsById.values.any { it.isStreaming }
        }
        if (locallyBusy) {
            throw IllegalStateException(appContext.getString(R.string.ui_misc_backup_stop_active_runs))
        }

        val activeRunQuery = withContext(Dispatchers.IO) {
            AgentRuntimeClient(appContext, AndroidAgentLogger).queryActiveRuns()
        }
        when (val active = activeRunQuery) {
            is AgentRuntimeClient.ActiveRunsQuery.Known -> {
                if (active.runIds.isNotEmpty()) {
                    throw IllegalStateException(appContext.getString(R.string.ui_misc_backup_stop_active_runs))
                }
            }
            AgentRuntimeClient.ActiveRunsQuery.Unavailable -> {
                throw IllegalStateException(appContext.getString(R.string.ui_misc_backup_runtime_unavailable))
            }
        }

        val pendingPersistence = synchronized(persistenceLock) {
            check(!persistencePaused && branchingConversationId == null) {
                appContext.getString(R.string.ui_misc_backup_wait_persistence)
            }
            persistencePaused = true
            persistenceJob
        }
        var imported = false
        var reloaded = false
        try {
            pendingPersistence?.join()
            return conversationLoadMutex.withLock {
                try {
                    val summary = importBlock({ imported = true })
                    reloadConversations()
                    reloaded = true
                    summary
                } catch (failure: Throwable) {
                    if (imported && !reloaded) {
                        try {
                            withContext(NonCancellable) { reloadConversations() }
                            reloaded = true
                        } catch (reloadFailure: Throwable) {
                            failure.addSuppressed(reloadFailure)
                        }
                    }
                    throw failure
                }
            }
        } finally {
            // 导入已提交但重载失败时内存仍是旧状态，继续暂停，避免覆盖导入结果；重启后按库内数据加载。
            if (!imported || reloaded) {
                synchronized(persistenceLock) { persistencePaused = false }
            }
            // 仅提交前失败才回写旧内存；提交后的清理失败或取消仍以导入数据为准。
            if (!imported) withContext(Dispatchers.Main.immediate + NonCancellable) { persistConversations() }
        }
    }

    /** 从磁盘整段重载会话快照；启动时由 ViewModel 在 IO 上调用，避免构造期阻塞主线程。 */
    internal suspend fun reloadConversations() {
        val snapshot = withContext(Dispatchers.IO) {
            AgentConversationStore.load(appContext)
        }
        withContext(Dispatchers.Main.immediate) {
            conversationSelectionVersion += 1
            cancelHistoryPageLoad()
            conversationSelectionJob?.cancel()
            isLoadingConversation = false
            conversationLoadFailed = false
            summaryProjector.clearCache()
            conversationSearchJob?.cancel()
            persistedSearchMatches = emptySet()
            titleGenerationJobs.values.forEach(Job::cancel)
            titleGenerationJobs.clear()
            pendingAutoTitleFallbacks.clear()
            autoTitleAttemptedIds.clear()
            autoGeneratedTitleIds.clear()
            manuallyRenamedConversationIds.clear()
            selectedConversationId = snapshot.selectedConversationId
            conversationsById = snapshot.conversationsById
            conversationTitles = snapshot.titles
            conversationUpdatedAt = snapshot.updatedAt
            conversationPinnedIds = snapshot.pinnedIds
            conversationProjectIds = snapshot.projectIds
            projects = snapshot.projects
            draftProjectId = null
            conversationPersistence = AgentConversationPersistence(snapshot)
            attachmentController.invalidatePendingOwner()
            currentDraftReasoningCustomized = false
            homeState = selectedConversationId
                ?.let(conversationsById::get)
                ?: emptyChatState(defaultReasoningEffort(null))
            refreshConversationModel()
            conversationPaneState = conversationPaneState.copy(
                selectedConversationId = selectedConversationId,
                searchQuery = "",
            )
            refreshConversationSummaries()
        }
    }

    /** 用 checkpoint、终态 outbox 与 active session 一次性对账，避免用进程存活推断 run 状态。 */
    private suspend fun recoverRuntimeRuns() {
        val client = AgentRuntimeClient(appContext, AndroidAgentLogger)
        val checkpoints = withContext(Dispatchers.IO) {
            AgentRunCheckpointStore.list(appContext)
        }
        val initialCompletedQuery = client.queryCompletedRuns()
        if (initialCompletedQuery is AgentRuntimeClient.CompletedRunsQuery.Unavailable) {
            AndroidAgentLogger.warnThrottled("agent_ui_drain_results_failed") {
                "Agent UI pending result recovery failed"
            }
        }
        val initialCompletedRuns =
            (initialCompletedQuery as? AgentRuntimeClient.CompletedRunsQuery.Known)
                ?.runs
                .orEmpty()
        val activeRunQuery = client.queryActiveRuns()
        val terminalRaceQuery = if (
            activeRunQuery is AgentRuntimeClient.ActiveRunsQuery.Known
        ) {
            client.queryCompletedRuns()
        } else {
            initialCompletedQuery
        }
        val terminalRaceCompletedRuns =
            (terminalRaceQuery as? AgentRuntimeClient.CompletedRunsQuery.Known)
                ?.runs
                .orEmpty()
        val completedRuns = (initialCompletedRuns + terminalRaceCompletedRuns)
            .associateBy { completed ->
                completed.result.runId.ifBlank { completed.handoff.id }
            }
            .values
            .toList()
        val activeStateKnown = activeRunQuery is AgentRuntimeClient.ActiveRunsQuery.Known
        val terminalStateKnown = terminalRaceQuery is AgentRuntimeClient.CompletedRunsQuery.Known
        val activeRunIds = (activeRunQuery as? AgentRuntimeClient.ActiveRunsQuery.Known)?.runIds.orEmpty()
        val locallyObservedRunIds = withContext(Dispatchers.Main) { runStore.observedRunIds }
        val plan = AgentRunRecoveryCoordinator.plan(
            checkpoints = checkpoints,
            completedRuns = completedRuns,
            activeStateKnown = activeStateKnown,
            terminalStateKnown = terminalStateKnown,
            activeRunIds = activeRunIds,
            locallyObservedRunIds = locallyObservedRunIds,
        )
        val knownRunIds = checkpoints.mapTo(mutableSetOf()) { it.runId }.apply {
            addAll(completedRuns.map { it.result.runId.ifBlank { it.handoff.id } })
            addAll(locallyObservedRunIds)
        }
        val preparingRuns = (activeRunQuery as? AgentRuntimeClient.ActiveRunsQuery.Known)?.runs.orEmpty()
            .filter { it.handoffSource == AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE && it.runId !in knownRunIds }
        val recoveringConversationIds = buildSet {
            plan.completed.forEach { add(AgentUiHandoffPayload.from(it.result.handoff.payload).conversationId) }
            plan.interrupted.forEach { add(AgentUiHandoffPayload.from(it.handoff.payload).conversationId) }
            plan.reattach.forEach { add(AgentUiHandoffPayload.from(it.handoff.payload).conversationId) }
            preparingRuns.forEach { add(it.conversationId) }
        }
        withLoadedConversations(recoveringConversationIds) {
            val orphanRewrites = if (activeStateKnown && terminalStateKnown) withContext(Dispatchers.Main) {
                val observed = checkpoints.mapTo(mutableSetOf()) { it.runId }.apply {
                    addAll(completedRuns.map { it.result.runId })
                    addAll(activeRunIds)
                    addAll(runStore.observedRunIds)
                }
                conversationsById.flatMap { (id, state) ->
                    state.roleplayMessages.pendingRewrites.keys.filterNot { it in observed }.map { id to it }
                }
            } else emptyList()
            if (
                plan.completed.isEmpty() &&
                plan.interrupted.isEmpty() &&
                plan.reattach.isEmpty() && preparingRuns.isEmpty() && orphanRewrites.isEmpty()
            ) {
                return@withLoadedConversations
            }

            val acknowledgeAfterSave = mutableListOf<String>()
            val removeAfterSave = mutableListOf<String>()
            val changed = withContext(Dispatchers.Main) {
                var stateChanged = false
                plan.completed.forEach { recoveryPlan ->
                    val completedRun = recoveryPlan.result
                    val runId = completedRun.result.runId.ifBlank { completedRun.handoff.id }
                    val payload = AgentUiHandoffPayload.from(completedRun.handoff.payload)
                    val conversationId = payload.conversationId
                    val state = conversationsById[conversationId]
                    if (state == null) {
                        // App 请求先保存会话才启动；缺失会话的结果已被用户删除或备份替换，不能重新建会话。
                        acknowledgeAfterSave += runId
                        return@forEach
                    }
                    recoveryPlan.checkpoint?.let { checkpoint ->
                        stateChanged = restoreCheckpointTrace(
                            checkpoint = checkpoint,
                            interrupted = false,
                        ) || stateChanged
                    }
                    val result = completedRun.result
                    val recovery = AgentPendingResultRecovery.apply(
                        state = conversationsById[conversationId] ?: state,
                        runId = runId,
                        result = result,
                        promptSupplement = payload.promptSupplement,
                        supplements = payload.supplements,
                    )
                    if (recovery.alreadyApplied) {
                        acknowledgeAfterSave += runId
                        return@forEach
                    }
                    updateConversation(conversationId, recovery.state)
                    acknowledgeAfterSave += runId
                    stateChanged = true
                }

                plan.interrupted.forEach { checkpoint ->
                    removeAfterSave += checkpoint.runId
                    stateChanged = restoreCheckpointTrace(
                        checkpoint = checkpoint,
                        interrupted = true,
                    ) || stateChanged
                }
                orphanRewrites.forEach { (conversationId, runId) ->
                    conversationsById[conversationId]?.let { state ->
                        updateConversation(conversationId, RoleplayConversationReducer.applyRewrite(state, runId,
                            AgentRuntimeWire.RunResult(runId, false, "", appContext.getString(R.string.ui_misc_rewrite_interrupted),
                                operation = AgentRuntimeWire.OP_REWRITE_REPLY)))
                        stateChanged = true
                    }
                }
                if (stateChanged) refreshConversationSummaries()
                stateChanged || acknowledgeAfterSave.isNotEmpty() || removeAfterSave.isNotEmpty()
            }

            if (changed) {
                val saved = withContext(Dispatchers.Main) { persistConversations() }.await()
                if (saved) {
                    val acknowledged = acknowledgeAfterSave.filterTo(mutableSetOf(), client::ackResult)
                    removeAfterSave.forEach { runId ->
                        AgentRunCheckpointStore.remove(appContext, runId)
                    }
                    withContext(Dispatchers.Main) {
                        plan.completed.forEach { completed ->
                            val runId = completed.result.result.runId.ifBlank { completed.result.handoff.id }
                            val id = AgentUiHandoffPayload.from(completed.result.handoff.payload).conversationId
                            if (id in pendingConversationDeletes && runStore.activeRunId(id) == null) {
                                if (runId in acknowledged) deleteSettledConversation(id)
                                else abortPendingConversationDelete(id)
                            }
                        }
                        plan.interrupted.forEach { checkpoint ->
                            val id = AgentUiHandoffPayload.from(checkpoint.handoff.payload).conversationId
                            if (id in pendingConversationDeletes && runStore.activeRunId(id) == null) {
                                deleteSettledConversation(id)
                            }
                        }
                    }
                }
            }

            plan.reattach.forEach { checkpoint ->
                withContext(Dispatchers.Main) {
                    startReattachedRun(checkpoint.runId,
                        AgentUiHandoffPayload.from(checkpoint.handoff.payload).conversationId,
                        checkpoint.operation, checkpoint.rewriteTargetMessageId)
                }
            }
            preparingRuns.forEach { run ->
                withContext(Dispatchers.Main) { startReattachedRun(run.runId, run.conversationId, run.operation) }
            }
            // 中断的普通对话在trace恢复后自动续跑；预算与窗口由 AgentRunAutoResume 判定。
            val autoResumeCandidates = if (plan.interrupted.isEmpty()) {
                emptyList()
            } else {
                val snapshots = withContext(Dispatchers.Main) { conversationsById.toMap() }
                val conversationIds = snapshots.keys
                val busyIds = withContext(Dispatchers.Main) {
                    snapshots.keys.filterTo(mutableSetOf()) { runStore.activeRunId(it) != null }
                }
                val resumableIds = withContext(Dispatchers.IO) {
                    snapshots.filterValues { state ->
                        RuntimeConfigRepository.runtimeConfigFor(state.effectiveModelId) != null
                    }.keys
                }
                AgentRunAutoResume.plan(
                    interrupted = plan.interrupted,
                    now = System.currentTimeMillis(),
                    conversationIds = conversationIds,
                    busyConversationIds = busyIds,
                    resumableConversationIds = resumableIds,
                )
            }
            autoResumeCandidates.forEach { candidate ->
                withContext(Dispatchers.Main) { launchAutoResumeRun(candidate) }
            }
        }
    }

    /** 用恢复后的会话状态发起一次续跑；界面留一条"已自动继续"的通知，不把机器指令当用户发言展示。 */
    private fun launchAutoResumeRun(candidate: AgentRunAutoResume.Candidate) {
        val conversationId = candidate.conversationId
        if (conversationId in pendingConversationDeletes) return
        if (runStore.activeRunId(conversationId) != null) return
        val state = conversationsById[conversationId] ?: return
        val runId = "run-${UUID.randomUUID()}"
        launchConversationRun(
            conversationId = conversationId,
            runId = runId,
            prompt = AgentRunAutoResume.RESUME_PROMPT,
            images = emptyList(),
            history = state.history,
            userHistoryMessage = AgentModelClient.buildUserHistoryMessage(
                AgentRunAutoResume.RESUME_PROMPT,
                emptyList(),
            ),
            messages = state.messages + SystemNoticeMessageUi(
                id = "resumed-$runId",
                code = SystemNoticeCode.Resumed,
            ),
            state = state,
            reasoningEffort = state.reasoningEffort,
            autoResumeCount = candidate.resumeCount,
        )
    }

    /** 把安全事件恢复为 UI 轨迹；半截回复不进入模型 history，设备工具也不会重放。 */
    private fun restoreCheckpointTrace(
        checkpoint: AgentRunCheckpointStore.Checkpoint,
        interrupted: Boolean,
    ): Boolean {
        val runId = checkpoint.runId
        if (runId.isBlank()) return false
        val conversationId = AgentUiHandoffPayload
            .from(checkpoint.handoff.payload)
            .conversationId
        val existing = conversationsById[conversationId] ?: return false
        if (AgentRuntimeHistoryReducer.wasApplied(existing, runId)) return false
        if (checkpoint.operation == AgentRuntimeWire.OP_REWRITE_REPLY) {
            val restored = RoleplayConversationReducer.restorePendingRewrite(existing, runId, checkpoint.rewriteTargetMessageId)
            if (interrupted) updateConversation(conversationId, RoleplayConversationReducer.applyRewrite(
                restored, runId, AgentRuntimeWire.RunResult(runId, false, "", appContext.getString(R.string.ui_misc_rewrite_interrupted),
                    operation = AgentRuntimeWire.OP_REWRITE_REPLY, rewriteTargetMessageId = checkpoint.rewriteTargetMessageId),
            )) else updateConversation(conversationId, restored)
            return interrupted || restored != existing
        }

        if (!runStore.register(runId, conversationId, observed = false)) return false
        updateConversation(conversationId, existing.copy(isStreaming = true, isCompacting = checkpoint.operation == AgentRuntimeWire.OP_COMPACT))
        restoreRunEvents(runId, checkpoint.events, replayEpochMs = checkpoint.updatedAt)
        flushPendingRunDelta(runId)
        updateRunTrace(runId) { messages ->
            val finalizedThinking = runMessageProjector.finalizeThinking(runId, messages)
            val finalizedText = runMessageProjector.finalizeText(runId, finalizedThinking)
            if (interrupted) {
                val interruptedTools = runMessageProjector.interruptRunningTools(
                    reason = appContext.getString(R.string.system_notice_interrupted),
                    messages = runMessageProjector.finishContextCompaction(
                        runId,
                        finalizedText,
                        appContext.getString(R.string.ui_misc_compaction_interrupted),
                    ),
                )
                val noticeId = "interrupted-$runId"
                if (interruptedTools.any { it.id == noticeId }) {
                    interruptedTools
                } else {
                    interruptedTools + SystemNoticeMessageUi(
                        id = noticeId,
                        code = SystemNoticeCode.Interrupted,
                    )
                }
            } else {
                runMessageProjector.finalizeRun(runId, finalizedText)
            }
        }
        if (interrupted && (checkpoint.contextSnapshot != null || checkpoint.transcript.isNotEmpty())) {
            applyConversationHistoryResult(runId, checkpoint.transcript, checkpoint.contextSnapshot, true)
        }
        conversationsById[conversationId]?.let { state ->
            updateConversation(conversationId, RoleplayConversationReducer.linkRun(state, runId))
        }
        setConversationStreaming(runId, false)
        runMessageProjector.clearRun(runId)
        runStore.remove(runId)
        conversationUpdatedAt = conversationUpdatedAt +
            (conversationId to checkpoint.updatedAt)
        return true
    }

    private fun startReattachedRun(
        runId: String,
        conversationId: String,
        operation: String,
        rewriteTargetMessageId: String? = null,
    ) {
        val existing = conversationsById[conversationId] ?: return
        if (AgentRuntimeHistoryReducer.wasApplied(existing, runId) ||
            !runStore.register(runId, conversationId)) return
        val restored = if (operation == AgentRuntimeWire.OP_REWRITE_REPLY) {
            RoleplayConversationReducer.restorePendingRewrite(existing, runId, rewriteTargetMessageId)
        } else existing
        updateConversation(conversationId, restored.copy(isStreaming = true, isCompacting = operation == AgentRuntimeWire.OP_COMPACT))
        refreshConversationSummaries()
        val observationJob = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            val client = AgentRuntimeClient(appContext, AndroidAgentLogger)
            val outcome = client.attachRun(
                runId = runId,
                onReplay = { events -> restoreRunEvents(runId, events, replayEpochMs = System.currentTimeMillis()) },
                onEvent = { event -> enqueueRunEvent(runId, event) },
            )
            when (outcome) {
                is AgentRuntimeClient.AttachOutcome.Completed -> {
                    withContext(Dispatchers.Main) {
                        applyRunResult(
                            runId = runId,
                            result = outcome.result,
                            acknowledgeRuntimeResult = true,
                        )
                    }
                    AgentRunArchiveStore.remove(appContext, runId)
                }
                AgentRuntimeClient.AttachOutcome.NotActive -> {
                    withContext(Dispatchers.Main) {
                        setConversationStreaming(runId, false)
                        runStore.remove(runId)
                    }
                    recoverRuntimeRuns()
                    withContext(Dispatchers.Main) {
                        if (runStore.activeRunId(conversationId) == null) abortPendingConversationDelete(conversationId)
                    }
                }
                AgentRuntimeClient.AttachOutcome.Unavailable -> withContext(Dispatchers.Main) {
                    setConversationStreaming(runId, false)
                    runStore.remove(runId)
                    abortPendingConversationDelete(conversationId)
                    refreshConversationSummaries()
                }
            }
        }
        runStore.observe(runId, observationJob)
        observationJob.start()
    }

    private suspend fun importArchivedExternalRuns(
        includeIsolatedScheduledKey: String? = null,
    ) {
        val archivedRuns = withContext(Dispatchers.IO) {
            AgentRunArchiveStore.list(appContext)
                .filter { run ->
                    val payload = AgentExternalArchivePayload.from(run.handoff.payload) ?: return@filter false
                    if (run.handoff.source != AgentRuntimeWire.SCHEDULED_TASK_HANDOFF_SOURCE) return@filter true
                    val scheduled = ScheduledTaskRunContext.fromAdapterPayload(payload.adapterPayload)
                    scheduled?.sessionMode == ScheduledTaskSessionMode.DEDICATED ||
                        (includeIsolatedScheduledKey != null && payload.conversationKey == includeIsolatedScheduledKey)
                }
        }
        if (archivedRuns.isEmpty()) return

        for (archivedRun in archivedRuns) {
            val payload = AgentExternalArchivePayload.from(archivedRun.handoff.payload) ?: continue
            val conversationId = archiveConversationId(archivedRun.handoff.source, payload.conversationKey)
            val saved = withLoadedConversations(setOf(conversationId)) {
                val importedRunId = withContext(Dispatchers.Main) {
                    importExternalRun(archivedRun).also { refreshConversationSummaries() }
                } ?: return@withLoadedConversations true
                if (!withContext(Dispatchers.Main) { persistConversations() }.await()) return@withLoadedConversations false
                AgentRunArchiveStore.remove(appContext, importedRunId)
                true
            }
            if (!saved) break
        }
    }

    suspend fun openAssistantConversation(conversationKey: String): Boolean =
        openArchivedConversation(AgentRuntimeWire.ETA_VOICE_HANDOFF_SOURCE, conversationKey)

    /** 打开外部入口按 [source] 与 [conversationKey] 归档的会话；先导入尚未入库的归档结果。 */
    suspend fun openArchivedConversation(source: String, conversationKey: String): Boolean {
        if (source.isBlank() || conversationKey.isBlank()) return false
        val targetScheduledKey = if (source == AgentRuntimeWire.SCHEDULED_TASK_HANDOFF_SOURCE) {
            conversationKey
        } else {
            null
        }
        importArchivedExternalRuns(includeIsolatedScheduledKey = targetScheduledKey)
        val conversationId = archiveConversationId(
            source = source,
            conversationKey = conversationKey,
        )
        val exists = withContext(Dispatchers.Main.immediate) { conversationsById[conversationId] != null }
        if (!exists) return false
        ensureConversationLoaded(conversationId)
        withContext(Dispatchers.Main.immediate) {
            selectConversation(conversationId)
        }
        return true
    }

    /**
     * 打开定时任务的某次运行：
     * - 若该次 run 正在后台运行，立即在主聊天中挂载实时事件流（回放已有轨迹 + 实时流式更新）；
     * - 若该次 run 已完成，按需导入归档并切到对应会话以供阅读和继续追问。
     */
    suspend fun openScheduledTaskRun(
        runId: String,
        archiveConversationKey: String,
        taskTitle: String,
        taskPrompt: String,
        isRunning: Boolean,
    ): Boolean {
        if (archiveConversationKey.isBlank()) return false
        importArchivedExternalRuns(includeIsolatedScheduledKey = archiveConversationKey)
        val conversationId = archiveConversationId(
            source = AgentRuntimeWire.SCHEDULED_TASK_HANDOFF_SOURCE,
            conversationKey = archiveConversationKey,
        )
        val shouldAttachLive = isRunning && runId.isNotBlank() && run {
            val active = withContext(Dispatchers.IO) {
                AgentRuntimeClient(appContext, AndroidAgentLogger).queryActiveRuns()
            }
            active is AgentRuntimeClient.ActiveRunsQuery.Known && runId in active.runIds
        }

        if (shouldAttachLive) {
            if (withContext(Dispatchers.Main.immediate) { conversationsById[conversationId] != null }) {
                ensureConversationLoaded(conversationId)
            }
            withContext(Dispatchers.Main.immediate) {
                val now = System.currentTimeMillis()
                val effort = defaultReasoningEffort(null)
                val existing = conversationsById[conversationId] ?: emptyChatState(effort)
                if (conversationTitles[conversationId].isNullOrBlank()) {
                    conversationTitles = conversationTitles + (conversationId to taskTitle.ifBlank {
                        appContext.getString(R.string.ui_misc_scheduled_task_default_title)
                    })
                }
                val alreadyHasRun = AgentRuntimeHistoryReducer.wasApplied(existing, runId) ||
                    runStore.activeRunId(conversationId) == runId ||
                    existing.messages.any { it.id == "assistant-$runId" || it.id.startsWith("assistant-$runId-") }
                if (!alreadyHasRun) {
                    updateConversation(
                        conversationId,
                        existing.copy(
                            input = "",
                            isStreaming = true,
                            messages = existing.messages +
                                UserMessageUi(
                                    id = "user-$runId",
                                    content = taskPrompt,
                                ) +
                                AgentMessageUi(
                                    id = "assistant-$runId",
                                    content = "",
                                    isStreaming = true,
                                    renderMarkdown = false,
                                ),
                        ),
                    )
                    conversationUpdatedAt = conversationUpdatedAt + (conversationId to now)
                    startReattachedRun(
                        runId = runId,
                        conversationId = conversationId,
                        operation = AgentRuntimeWire.OP_CHAT,
                    )
                } else {
                    if (conversationsById[conversationId] == null) {
                        updateConversation(conversationId, existing)
                    }
                    if (runStore.activeRunId(conversationId) != runId &&
                        !AgentRuntimeHistoryReducer.wasApplied(existing, runId)
                    ) {
                        startReattachedRun(
                            runId = runId,
                            conversationId = conversationId,
                            operation = AgentRuntimeWire.OP_CHAT,
                        )
                    }
                }
                refreshConversationSummaries()
                selectConversation(conversationId)
            }
            return true
        }

        // 若刚刚在查询活跃态瞬间结束，再补扫一次归档避免漏掉最后几十毫秒落盘的结果。
        importArchivedExternalRuns(includeIsolatedScheduledKey = archiveConversationKey)
        val exists = withContext(Dispatchers.Main.immediate) { conversationsById[conversationId] != null }
        if (!exists) return false
        ensureConversationLoaded(conversationId)
        withContext(Dispatchers.Main.immediate) {
            selectConversation(conversationId)
        }
        return true
    }

    private fun importExternalRun(archivedRun: AgentRunArchiveStore.ArchivedRun): String? {
        val runId = archivedRun.result.runId.ifBlank { archivedRun.handoff.id }
        if (runId.isBlank()) return null
        val payload = AgentExternalArchivePayload.from(archivedRun.handoff.payload) ?: return null
        val conversationId = archiveConversationId(
            source = archivedRun.handoff.source,
            conversationKey = payload.conversationKey,
        )
        val archivedEffort = payload.reasoningEffort
            ?: payload.thinkingEnabled?.let(ReasoningEffort::fromLegacy)
            ?: defaultReasoningEffort(null)
        val existingState = conversationsById[conversationId] ?: emptyChatState(
            archivedEffort.enablesReasoning
        ).copy(reasoningEffort = archivedEffort)
        val alreadyImported = AgentRuntimeHistoryReducer.wasApplied(existingState, runId) ||
            existingState.messages.any {
                it is AgentMessageUi &&
                    (it.id == "assistant-$runId" || it.id.startsWith("assistant-$runId-")) &&
                    !it.isStreaming
            }
        if (alreadyImported) return runId

        if (conversationTitles[conversationId].isNullOrBlank()) {
            conversationTitles = conversationTitles + (conversationId to payload.title)
        }
        if (runStore.activeRunId(conversationId) != null ||
            !runStore.register(runId, conversationId, observed = false)) return null
        updateConversation(
            conversationId,
            existingState.copy(
                input = "",
                isStreaming = true,
                thinkingEnabled = archivedEffort.enablesReasoning,
                reasoningEffort = archivedEffort,
                pendingImages = emptyList(),
                messages = existingState.messages +
                    UserMessageUi(
                        id = "user-$runId",
                        content = payload.userText,
                        images = archivedRun.userImagePreviews,
                    ) +
                    AgentMessageUi(
                        id = "assistant-$runId",
                        content = "",
                        isStreaming = true,
                        renderMarkdown = false,
                    ),
            )
        )
        archivedRun.events.forEach { event -> applyRunEvent(runId, event) }
        applyRunResult(runId, archivedRun.result)
        conversationUpdatedAt = conversationUpdatedAt + (conversationId to archivedRun.createdAt)
        return runId
    }

    fun updateThinkingEnabled(enabled: Boolean) {
        updateReasoningEffort(ReasoningEffort.fromLegacy(enabled))
    }

    fun updateReasoningEffort(effort: ReasoningEffort) {
        if (!homeState.isConversationLoaded) return
        val normalized = currentReasoningCapabilities?.normalize(effort) ?: ReasoningEffort.OFF
        if (isUnboundBlankDraft()) {
            currentDraftReasoningCustomized = true
        }
        updateCurrentConversation(
            homeState.copy(
                thinkingEnabled = normalized.enablesReasoning,
                reasoningEffort = normalized,
            )
        )
        if (selectedConversationId != null) persistConversations()
    }

    /** 聊天内切换同时改当前会话绑定与默认模型；默认模型供新会话和系统助手入口使用。 */
    fun selectModel(modelId: String) {
        if (
            !homeState.isConversationLoaded ||
            homeState.isStreaming ||
            modelPickerState.isChanging ||
            modelPickerState.selectedModel?.id == modelId
        ) {
            return
        }
        updateCurrentConversation(homeState.copy(modelId = modelId))
        refreshConversationModel()
        if (selectedConversationId != null) persistConversations()
        modelPickerState = modelPickerState.copy(isChanging = true)
        scope.launch(Dispatchers.IO) {
            try {
                RuntimeConfigRepository.setSelectedModelId(modelId)
                RuntimeConfigRepository.syncToRemotePreferences(EtaApp.serviceInstance)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(appContext, appContext.getString(R.string.state_ui_model_switching_failed_please_try_again_later_4af439), Toast.LENGTH_SHORT).show()
                }
            } finally {
                withContext(Dispatchers.Main) {
                    modelPickerState = modelPickerState.copy(isChanging = false)
                }
            }
        }
    }

    /** 只改当前会话的角色绑定；null 表示解绑。默认角色不存在，新会话从空白开始。 */
    fun selectRole(roleId: String?) {
        // 角色扮演会话由人物卡定型，角色绑定在这里没有生效位置，直接忽略。
        if (!homeState.isConversationLoaded || homeState.isStreaming || homeState.roleplay != null) return
        val normalized = roleId?.trim()?.takeUnless { it.isEmpty() }
        if (homeState.roleId == normalized) return
        updateCurrentConversation(homeState.copy(roleId = normalized))
        refreshConversationSummaries()
        if (selectedConversationId != null) persistConversations()
        if (normalized != null) applyRoleModelBinding(normalized)
    }

    /** 角色编辑器可绑定的模型：服务商与模型都启用，id 与会话绑定判定一致。 */
    suspend fun bindableModels(): List<Pair<String, String>> = withContext(Dispatchers.Main) {
        providers.usableModelProviders().flatMap { provider ->
            provider.models.filter { it.isEnabled }
                .map { model -> model.id to "${provider.name} / ${model.displayName}" }
        }
    }

    /** 角色自带的模型只在本机已启用时随邀请一并生效；否则沿用会话原模型。 */
    private fun applyRoleModelBinding(roleId: String) {
        val targetConversationId = selectedConversationId ?: return
        scope.launch(Dispatchers.IO) {
            val modelId = SubagentProfileCatalog.get(roleId)?.modelId ?: return@launch
            if (providers.usableModelProviders().enabledModel(modelId) == null) return@launch
            withContext(Dispatchers.Main) {
                if (selectedConversationId != targetConversationId) return@withContext
                val current = conversationsById[targetConversationId] ?: return@withContext
                if (current.roleId != roleId || current.modelId == modelId) return@withContext
                updateConversation(targetConversationId, current.copy(modelId = modelId))
                refreshConversationModel()
                persistConversations()
            }
        }
    }

    fun updateSearchQuery(query: String) {
        conversationPaneState = conversationPaneState.copy(searchQuery = query)
        conversationSearchJob?.cancel()
        persistedSearchMatches = emptySet()
        summaryProjector.clearCache()
        refreshConversationSummaries()
        if (query.isBlank()) return
        conversationSearchJob = scope.launch {
            delay(200)
            try {
                persistedSearchMatches = AgentConversationStore.searchConversationIds(
                    appContext, query.trim(),
                    SystemNoticeCode.entries.filter { noticeText(it).contains(query.trim(), ignoreCase = true) },
                )
                refreshConversationSummaries()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                AndroidAgentLogger.warn("Agent conversation search failed: type=${failure.safeLogType()}")
            }
        }
    }

    fun selectConversation(conversationId: String) {
        if (homeState.messageEdit != null) cancelMessageEdit()
        val state = conversationsById[conversationId] ?: return
        val selectionVersion = ++conversationSelectionVersion
        cancelHistoryPageLoad()
        conversationSelectionJob?.cancel()
        attachmentController.invalidatePendingOwner()
        currentDraftReasoningCustomized = false
        contextSourceSelection.select(null, emptyList())
        draftProjectId = null
        selectedConversationId = conversationId
        homeState = state
        conversationLoadFailed = false
        isLoadingConversation = !state.isConversationLoaded
        conversationPaneState = conversationPaneState.copy(
            selectedConversationId = conversationId,
            activeProjectId = conversationProjectIds[conversationId],
        )
        conversationSelectionJob = scope.launch {
            try {
                if (!ensureConversationLoaded(conversationId)) {
                    if (conversationSelectionVersion == selectionVersion) conversationLoadFailed = true
                    return@launch
                }
                if (conversationSelectionVersion != selectionVersion) return@launch
                refreshConversationModel()
                if (homeState.roleplayMessages.pendingRewrites.isNotEmpty()) refreshRuntimeResults()
                if (homeState.modelId != null && providers.enabledModel(homeState.modelId) == null) {
                    modelPickerState.selectedModel?.let { fallback ->
                        Toast.makeText(appContext, appContext.getString(
                            R.string.conversation_model_unavailable, fallback.displayName,
                        ), Toast.LENGTH_SHORT).show()
                    }
                }
                persistConversations()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                AndroidAgentLogger.error("Agent conversation load failed: type=${failure.safeLogType()}")
                if (conversationSelectionVersion == selectionVersion) conversationLoadFailed = true
            } finally {
                if (conversationSelectionVersion == selectionVersion) isLoadingConversation = false
            }
        }
    }

    fun retryConversationLoad() {
        selectedConversationId?.let(::selectConversation)
    }

    private suspend fun ensureConversationLoaded(conversationId: String): Boolean =
        withContext(Dispatchers.Main.immediate) {
            conversationLoadMutex.withLock {
                val state = conversationsById[conversationId] ?: return@withLock false
                if (state.isConversationLoaded) return@withLock true
                synchronized(persistenceLock) { persistenceJob }?.join()
                var loaded = AgentConversationStore.loadConversation(appContext, conversationId)
                    ?: return@withLock false
                val current = conversationsById[conversationId] ?: return@withLock false
                if (current.conversationCharacterId != null &&
                    loaded.roleplay?.characterId == current.conversationCharacterId &&
                    (loaded.roleplay.characterName != current.conversationCharacterName ||
                        loaded.roleplay.avatarPath != current.conversationCharacterAvatarPath)
                ) {
                    synchronized(persistenceLock) { persistenceJob }?.join()
                    loaded = AgentConversationStore.loadConversation(appContext, conversationId)
                        ?: return@withLock false
                }
                val restored = loaded.copy(
                    input = current.input,
                    pendingImages = current.pendingImages,
                    pendingFileReferences = current.pendingFileReferences,
                    // 冷启动异步加载可能与运行恢复并发；这些运行期状态不在库里，不能被磁盘快照覆盖。
                    isStreaming = current.isStreaming,
                    isCompacting = current.isCompacting,
                    queuedMessages = current.queuedMessages,
                )
                conversationPersistence.adoptConversation(
                    conversationId, restored, conversationTitles[conversationId].orEmpty(),
                    conversationUpdatedAt[conversationId] ?: 0L,
                    conversationId in conversationPinnedIds,
                    projectId = conversationProjectIds[conversationId],
                )
                val latest = conversationsById[conversationId] ?: return@withLock false
                updateConversation(conversationId, restored.copy(
                    input = latest.input,
                    pendingImages = latest.pendingImages,
                    pendingFileReferences = latest.pendingFileReferences,
                    isStreaming = latest.isStreaming || restored.isStreaming,
                    isCompacting = latest.isCompacting || restored.isCompacting,
                    queuedMessages = latest.queuedMessages,
                ), updateTimestamp = false)
                refreshConversationSummaries()
                true
            }
        }

    private suspend fun <T> withLoadedConversations(ids: Set<String>, block: suspend () -> T): T {
        withContext(Dispatchers.Main.immediate) {
            ids.forEach { conversationContentPins[it] = (conversationContentPins[it] ?: 0) + 1 }
        }
        try {
            ids.forEach { id ->
                val loaded = ensureConversationLoaded(id)
                check(loaded || withContext(Dispatchers.Main.immediate) { id !in conversationsById }) {
                    "Conversation content unavailable"
                }
            }
            return block()
        } finally {
            withContext(Dispatchers.Main.immediate + NonCancellable) {
                ids.forEach { id ->
                    val count = (conversationContentPins[id] ?: 1) - 1
                    if (count == 0) conversationContentPins.remove(id) else conversationContentPins[id] = count
                }
                if (ids.isNotEmpty()) persistConversations()
            }
        }
    }

    fun loadEarlierMessages() = changeMessageWindow(loadEarlier = true)

    fun updateHistoryViewport(atLatest: Boolean) {
        if (!atLatest) {
            if (historyPageReleasesEarlier) cancelHistoryPageLoad()
        } else if (AgentConversationStore.shouldReleaseEarlierMessages(homeState.messages.size)) {
            changeMessageWindow(loadEarlier = false)
        }
    }

    private fun changeMessageWindow(loadEarlier: Boolean) {
        val conversationId = selectedConversationId ?: return
        if (historyPageJob?.isActive == true || !homeState.isConversationLoaded ||
            (loadEarlier && !homeState.hasEarlierMessages) ||
            homeState.isStreaming || homeState.messageEdit != null) return
        val pageVersion = ++historyPageVersion
        historyPageReleasesEarlier = !loadEarlier
        historyLoadState = ConversationHistoryLoadState.Loading
        historyPageJob = scope.launch {
            try {
                conversationLoadMutex.withLock {
                    if (historyPageVersion != pageVersion) return@withLock
                    // 翻页或释放旧页都先提交当前窗口，避免覆盖编辑结果或丢弃未保存的记录。
                    val state = conversationsById[conversationId] ?: return@withLock
                    val title = conversationTitles[conversationId].orEmpty()
                    val updatedAt = conversationUpdatedAt[conversationId] ?: 0L
                    check(persistConversations().await()) { "Conversation persistence failed" }
                    if (historyPageVersion != pageVersion) return@withLock
                    val page = if (loadEarlier) {
                        AgentConversationStore.loadEarlierMessages(appContext, conversationId, state.messageStartIndex)
                    } else {
                        AgentConversationStore.loadRecentMessages(appContext, conversationId)
                    }
                    if (historyPageVersion != pageVersion) return@withLock
                    val current = conversationsById[conversationId] ?: return@withLock
                    if (!current.canReplaceMessageWindowOf(state)) return@withLock
                    var window = RoleplayConversationReducer.decorate(state.copy(
                        messages = if (loadEarlier) page.messages + state.messages else page.messages,
                        messageStartIndex = page.startIndex,
                        hasEarlierMessages = page.hasEarlierMessages,
                    ))
                    window = window.copy(roleplayOriginalContents = AgentConversationStore.loadRoleplayMessageContents(
                        appContext, conversationId, RoleplayConversationReducer.requiredOriginalContentIds(window),
                    ))
                    // 取消发生在最后一个挂起点之后时，不再提交已作废的旧窗口，避免回滚刚发起的下一次翻页。
                    if (historyPageVersion != pageVersion) return@withLock
                    conversationPersistence.adoptConversation(
                        conversationId, window, title, updatedAt,
                        conversationId in conversationPinnedIds,
                        projectId = conversationProjectIds[conversationId],
                    )
                    val latest = conversationsById[conversationId] ?: return@withLock
                    if (historyPageVersion != pageVersion || !latest.canReplaceMessageWindowOf(state)) return@withLock
                    updateConversation(conversationId, latest.copy(
                        messages = window.messages,
                        messageStartIndex = window.messageStartIndex,
                        hasEarlierMessages = window.hasEarlierMessages,
                        roleplayOriginalContents = window.roleplayOriginalContents,
                    ), updateTimestamp = false)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                AndroidAgentLogger.error("Agent message page load failed: type=${failure.safeLogType()}")
                if (historyPageVersion == pageVersion && loadEarlier) {
                    historyLoadState = ConversationHistoryLoadState.Failed
                }
            } finally {
                if (historyPageVersion == pageVersion) {
                    historyPageReleasesEarlier = false
                    if (historyLoadState == ConversationHistoryLoadState.Loading) {
                        historyLoadState = ConversationHistoryLoadState.Idle
                    }
                }
            }
        }
    }

    private fun cancelHistoryPageLoad() {
        historyPageVersion += 1
        historyPageReleasesEarlier = false
        historyPageJob?.cancel()
        historyPageJob = null
        historyLoadState = ConversationHistoryLoadState.Idle
    }

    private suspend fun releaseInactiveConversations(saved: Map<String, AgentChatHomeUiState>) {
        conversationLoadMutex.withLock {
            for ((id, state) in saved) {
                // 较旧的排队保存可能在卸载后重新持有该会话基线，必须再次释放。
                if (conversationsById[id]?.isConversationLoaded != true) {
                    conversationPersistence.forgetConversation(id)
                    continue
                }
                if (!state.isConversationLoaded || id == selectedConversationId || id in conversationContentPins ||
                    state.isStreaming || runStore.activeRunId(id) != null ||
                    state.messageEdit != null || conversationsById[id] !== state) continue
                conversationPersistence.forgetConversation(id)
                if (id == selectedConversationId || id in conversationContentPins ||
                    runStore.activeRunId(id) != null || conversationsById[id] !== state) continue
                conversationsById = conversationsById + (id to AgentConversationStore.unloadConversation(state))
                summaryProjector.evict(id)
            }
        }
    }

    fun createConversation(projectId: String? = null) {
        val validProjectId = projectId?.takeIf { id -> projects.any { it.id == id } }
        conversationSelectionVersion += 1
        cancelHistoryPageLoad()
        conversationSelectionJob?.cancel()
        isLoadingConversation = false
        conversationLoadFailed = false
        if (homeState.messageEdit != null) cancelMessageEdit()
        attachmentController.invalidatePendingOwner()
        currentDraftReasoningCustomized = false
        contextSourceSelection.select(null, emptyList())
        selectedConversationId = null
        draftProjectId = validProjectId
        val defaultControlIds = if (Prefs.isEnabled(Prefs.Keys.AGENT_TEAM_MODE)) {
            setOf(AgentControlCatalog.TEAM_CONTROL_ID)
        } else {
            emptySet()
        }
        homeState = emptyChatState(defaultReasoningEffort()).copy(enabledAgentControlIds = defaultControlIds)
        refreshConversationModel()
        conversationPaneState = conversationPaneState.copy(
            selectedConversationId = null,
            activeProjectId = validProjectId,
            searchQuery = "",
        )
        refreshConversationSummaries()
        persistConversations()
    }

    /** 确保存在一个可持久化的团队会话，并开启团队模式控制项，供团队页手动建任务/邀请专家使用。 */
    fun ensureTeamConversation(): String =
        ensurePersistedConversation(AgentControlCatalog.TEAM_CONTROL_ID, "新团队")

    /** 确保存在一个可持久化的 Super Agent 会话，并开启 Super Agent 模式控制项。 */
    fun ensureSuperAgentConversation(): String =
        ensurePersistedConversation(AgentControlCatalog.SUPER_AGENT_CONTROL_ID, "Super Agent")

    private fun ensurePersistedConversation(controlId: String, defaultTitle: String): String {
        val existing = selectedConversationId
        if (existing != null) {
            if (controlId !in homeState.enabledAgentControlIds) {
                toggleAgentControl(controlId, true)
            }
            return existing
        }
        createConversation()
        val id = newConversationId()
        selectedConversationId = id
        homeState = emptyChatState(defaultReasoningEffort()).withCurrentReasoningCapabilities().copy(
            enabledAgentControlIds = setOf(controlId),
        )
        conversationTitles = conversationTitles + (id to defaultTitle)
        updateConversation(id, homeState)
        conversationPaneState = conversationPaneState.copy(selectedConversationId = id, searchQuery = "")
        refreshConversationSummaries()
        persistConversations()
        return id
    }

    fun createProject(
        name: String,
        instructions: String = "",
        workingDirKind: ProjectWorkingDirKind = ProjectWorkingDirKind.NONE,
        workingDirPath: String? = null,
        createDirIfMissing: Boolean = false,
        openAfterCreate: Boolean = true,
        moveConversationIds: Collection<String> = emptyList(),
        onCreated: (Project) -> Unit = {},
    ) {
        val cleanName = name.trim()
        if (cleanName.isEmpty()) return
        scope.launch {
            try {
                val created = ProjectRepository.create(
                    context = appContext,
                    name = cleanName,
                    instructions = instructions,
                    workingDirKind = workingDirKind,
                    workingDirPath = workingDirPath,
                    createDirIfMissing = createDirIfMissing,
                )
                withContext(Dispatchers.Main.immediate) {
                    projects = listOf(created) + projects.filterNot { it.id == created.id }
                    if (moveConversationIds.isNotEmpty()) {
                        moveConversationsToProject(moveConversationIds, created.id)
                    } else {
                        refreshConversationSummaries()
                    }
                    if (openAfterCreate) {
                        createConversation(projectId = created.id)
                    }
                    onCreated(created)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                AndroidAgentLogger.error("Create project failed: type=${failure.safeLogType()}")
                Toast.makeText(appContext, R.string.project_save_failed, Toast.LENGTH_LONG).show()
            }
        }
    }

    fun updateProject(
        project: Project,
        createDirIfMissing: Boolean = false,
    ) {
        if (project.name.trim().isEmpty()) return
        scope.launch {
            try {
                val updated = ProjectRepository.update(
                    context = appContext,
                    project = project,
                    createDirIfMissing = createDirIfMissing,
                )
                withContext(Dispatchers.Main.immediate) {
                    projects = (listOf(updated) + projects.filterNot { it.id == updated.id })
                        .sortedByDescending { it.updatedAt }
                    refreshConversationSummaries()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                AndroidAgentLogger.error("Update project failed: type=${failure.safeLogType()}")
                Toast.makeText(appContext, R.string.project_save_failed, Toast.LENGTH_LONG).show()
            }
        }
    }

    fun deleteProject(projectId: String) {
        if (projects.none { it.id == projectId }) return
        scope.launch {
            try {
                ProjectRepository.deleteAndDetach(appContext, projectId)
                withContext(Dispatchers.Main.immediate) {
                    projects = projects.filterNot { it.id == projectId }
                    conversationProjectIds = conversationProjectIds.filterValues { it != projectId }
                    if (draftProjectId == projectId) {
                        draftProjectId = null
                    }
                    refreshConversationSummaries()
                    persistConversations()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                AndroidAgentLogger.error("Delete project failed: type=${failure.safeLogType()}")
                Toast.makeText(appContext, R.string.project_delete_failed, Toast.LENGTH_LONG).show()
            }
        }
    }

    fun moveConversationsToProject(conversationIds: Collection<String>, projectId: String?) {
        val validTarget = projectId?.takeIf { id -> projects.any { it.id == id } }
        if (projectId != null && validTarget == null) return
        val targets = conversationIds.distinct().filter { it in conversationsById }
        if (targets.isEmpty()) return
        val updated = conversationProjectIds.toMutableMap()
        var changed = false
        targets.forEach { id ->
            val previous = updated[id]
            if (previous != validTarget) {
                if (validTarget == null) updated.remove(id) else updated[id] = validTarget
                changed = true
            }
        }
        if (!changed) return
        conversationProjectIds = updated
        if (validTarget != null) {
            val now = System.currentTimeMillis()
            projects = projects.map { if (it.id == validTarget) it.copy(updatedAt = now) else it }
                .sortedByDescending { it.updatedAt }
            scope.launch(Dispatchers.IO) {
                try {
                    ProjectRepository.touch(appContext, validTarget, now)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Throwable) {
                    AndroidAgentLogger.warn("Touch project failed: type=${failure.safeLogType()}")
                }
            }
        }
        refreshConversationSummaries()
        persistConversations()
    }

    fun branchConversation(conversationId: String, messageId: String, draftText: String = homeState.input) {
        if (selectedConversationId != conversationId || branchingConversationId != null || persistencePaused ||
            !homeState.isConversationLoaded || homeState.isStreaming || homeState.isCompacting ||
            homeState.messageEdit != null || homeState.roleplayMessages.pendingRewrites.isNotEmpty() ||
            runStore.activeRunId(conversationId) != null || conversationId in pendingConversationDeletes) return
        val selectionVersion = conversationSelectionVersion
        val branchId = newConversationId()
        val baseTitle = appContext.getString(R.string.conversation_branch_title,
            conversationTitles[conversationId].orEmpty().ifBlank { appContext.getString(R.string.conversation_unnamed) })
        val taken = conversationTitles.values.toSet()
        var title = baseTitle
        var number = 2
        while (title in taken) title = "$baseTitle ${number++}"
        branchingConversationId = conversationId
        updateCurrentConversation(homeState.copy(input = draftText), updateTimestamp = false)
        val sourceSaved = persistConversations()
        scope.launch {
            try {
                check(sourceSaved.await()) { "conversation_branch_source_save_failed" }
                // 事务提交后必须完成保存基线和 Main 状态的登记；页面销毁不能留下会被旧快照删除的分支。
                withContext(NonCancellable) {
                    val now = System.currentTimeMillis()
                    val created = synchronized(persistenceLock) {
                        check(!persistencePaused) { "conversation_branch_persistence_paused" }
                        val previous = persistenceJob
                        val persistence = conversationPersistence
                        async(Dispatchers.IO) {
                            previous?.join()
                            persistence.branch(appContext, conversationId, messageId, branchId, title, now,
                                projectId = conversationProjectIds[conversationId])
                        }.also { persistenceJob = it }
                    }.await()
                    withContext(Dispatchers.Main.immediate) {
                        conversationTitles = conversationTitles + (branchId to title)
                        conversationUpdatedAt = conversationUpdatedAt + (branchId to now)
                        conversationProjectIds[conversationId]?.let { projectId ->
                            conversationProjectIds = conversationProjectIds + (branchId to projectId)
                        }
                        updateConversation(branchId, created, updateTimestamp = false)
                        refreshConversationSummaries()
                        if (selectedConversationId == conversationId && conversationSelectionVersion == selectionVersion && !homeState.isStreaming) {
                            selectConversation(branchId)
                        }
                        persistConversations()
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: ConversationBranchUnavailable) {
                Toast.makeText(appContext, R.string.conversation_branch_unavailable, Toast.LENGTH_LONG).show()
            } catch (failure: Exception) {
                AndroidAgentLogger.error("Conversation branch failed: type=${failure.safeLogType()}")
                Toast.makeText(appContext, R.string.conversation_branch_failed, Toast.LENGTH_LONG).show()
            } finally {
                branchingConversationId = null
            }
        }
    }

    fun startCharacterConversation(binding: RoleplayBinding, greeting: String) {
        createConversation()
        val id = newConversationId()
        val greetingId = "greeting-$id"
        val text = CharacterMacros.expand(
            text = greeting, card = CharacterCardCodec.decodeJson(binding.cardSnapshotJson),
            userName = binding.userName, userDescription = binding.userDescription,
        )
        val transcript = if (text.isBlank()) emptyList() else listOf(
            AgentModelClient.ConversationMessage(role = "assistant", content = text, messageId = greetingId),
        )
        currentDraftReasoningCustomized = false
        selectedConversationId = id
        homeState = emptyChatState(defaultReasoningEffort()).withCurrentReasoningCapabilities().copy(
            roleplay = binding,
            history = transcript,
            journal = transcript,
            messages = if (text.isBlank()) emptyList() else listOf(AgentMessageUi(greetingId, text, characterEditable = true)),
            roleplayMessages = RoleplayMessageState(links = if (text.isBlank()) emptyMap() else mapOf(
                greetingId to RoleplayMessageLink(greetingId),
            )),
        )
        conversationTitles = conversationTitles + (id to binding.characterName)
        updateConversation(id, homeState)
        conversationPaneState = conversationPaneState.copy(selectedConversationId = id, searchQuery = "")
        refreshConversationSummaries()
        persistConversations()
    }

    /**
     * 采纳技能建议：新建会话并发出第一轮请求，让 Agent 先确认方案，再创建或更新技能。
     * 这里不写技能文件，也不假设用户一定同意建议里的步骤。
     */
    fun startEvolutionSkillAdoption(suggestion: EvolutionSkillSuggestion) {
        createConversation()
        val id = newConversationId()
        val prompt = buildString {
            appendLine("用户采纳了一条来自历史任务复盘的本机技能建议，建议编号：${suggestion.id}。")
            appendLine("第一步先用 evolution_status 读取这条建议的完整内容。")
            appendLine("第二步向用户确认方案：用 ask_user 询问是否按建议创建或更新技能、技能名称与适用范围，")
            appendLine("以及哪些步骤需要调整。选项里给出「按原方案创建」「调整后创建」「暂不创建」这类明确选择。")
            appendLine("第三步只在用户确认后写入技能文件；若用户选择调整，先复述调整后的方案再写入。")
            appendLine("第四步重新读取技能内容，核对名称、适用场景与步骤是否与确认的方案一致，并把核对结果告诉用户。")
            append("不要在确认之前写入任何文件，也不要把建议里的步骤直接当成用户已经同意的内容。")
        }
        selectedConversationId = id
        homeState = emptyChatState(defaultReasoningEffort(null)).withCurrentReasoningCapabilities().copy(
            input = prompt,
        )
        conversationTitles = conversationTitles + (id to suggestion.name)
        updateConversation(id, homeState)
        conversationPaneState = conversationPaneState.copy(selectedConversationId = id, searchQuery = "")
        refreshConversationSummaries()
        persistConversations()
        sendCurrentMessage(prompt, draftWasCleared = true)
    }

    fun selectReplyCandidate(messageId: String, index: Int) {
        if (homeState.isStreaming || homeState.messageEdit != null || isBranchingCurrentConversation) return
        val updated = RoleplayConversationReducer.select(homeState, messageId, index) ?: return
        updateCurrentConversation(updated)
        refreshConversationSummaries()
        persistConversations()
    }

    fun deleteConversation(conversationId: String) {
        val runId = runStore.activeRunId(conversationId)
        if (runId != null) {
            pendingConversationDeletes.add(conversationId)
            stopRun(runId)
            return
        }
        deleteSettledConversation(conversationId)
    }

    private fun deleteSettledConversation(conversationId: String) {
        pendingConversationDeletes.remove(conversationId)
        titleGenerationJobs.remove(conversationId)?.cancel()
        pendingAutoTitleFallbacks.remove(conversationId)
        autoTitleAttemptedIds.remove(conversationId)
        autoGeneratedTitleIds.remove(conversationId)
        manuallyRenamedConversationIds.remove(conversationId)
        BrowserSessionRegistry.requestRemove(conversationId)
        browserPagePool.dropConversation(conversationId)
        io.github.mangi.eta.agent.subagent.SubagentSessionStore.clearConversation(conversationId)
        summaryProjector.evict(conversationId)
        val wasSelected = selectedConversationId == conversationId
        conversationsById = conversationsById - conversationId
        conversationTitles = conversationTitles - conversationId
        conversationUpdatedAt = conversationUpdatedAt - conversationId
        conversationPinnedIds = conversationPinnedIds - conversationId
        conversationProjectIds = conversationProjectIds - conversationId
        if (wasSelected) {
            conversationSelectionVersion += 1
            cancelHistoryPageLoad()
            conversationSelectionJob?.cancel()
            isLoadingConversation = false
            conversationLoadFailed = false
            attachmentController.invalidatePendingOwner()
            val nextId = conversationsById.keys.firstOrNull()
            if (nextId != null) {
                selectedConversationId = nextId
                homeState = conversationsById.getValue(nextId)
            } else {
                currentDraftReasoningCustomized = false
                selectedConversationId = null
                homeState = emptyChatState(defaultReasoningEffort())
            }
            if (nextId != null) selectConversation(nextId) else refreshConversationModel()
        }
        conversationPaneState = conversationPaneState.copy(selectedConversationId = selectedConversationId)
        refreshConversationSummaries()
        persistConversations()
    }

    private fun abortPendingConversationDelete(conversationId: String) {
        if (pendingConversationDeletes.remove(conversationId)) {
            Toast.makeText(appContext, R.string.conversation_delete_save_failed, Toast.LENGTH_LONG).show()
        }
    }

    fun renameConversation(conversationId: String, title: String) {
        val trimmed = title.trim()
        if (trimmed.isBlank()) return
        titleGenerationJobs.remove(conversationId)?.cancel()
        pendingAutoTitleFallbacks.remove(conversationId)
        autoTitleAttemptedIds.remove(conversationId)
        autoGeneratedTitleIds.remove(conversationId)
        manuallyRenamedConversationIds.add(conversationId)
        conversationTitles = conversationTitles + (conversationId to trimmed)
        conversationUpdatedAt = conversationUpdatedAt + (conversationId to System.currentTimeMillis())
        refreshConversationSummaries()
        persistConversations()
    }

    fun toggleConversationPin(conversationId: String) {
        if (conversationId !in conversationsById) return
        conversationPinnedIds = if (conversationId in conversationPinnedIds) {
            conversationPinnedIds - conversationId
        } else {
            conversationPinnedIds + conversationId
        }
        refreshConversationSummaries()
        persistConversations()
    }

    /**
     * 流式导出会话 Markdown：分页读取并直接写入 [output]，不构造完整字符串或全部块列表。
     * 调用方负责关闭 [output]；会话不存在返回 false。
     */
    suspend fun exportConversationMarkdown(conversationId: String, output: OutputStream): Boolean {
        if (conversationId !in conversationsById) return false
        if (!persistConversations().await()) error(appContext.getString(R.string.conversation_persistence_failed))
        val title = conversationTitles[conversationId]?.takeIf { it.isNotBlank() }
            ?: appContext.getString(R.string.conversation_unnamed)
        val labels = ConversationMarkdownExporter.Labels(
            user = appContext.getString(R.string.conversation_export_user),
            assistant = appContext.getString(R.string.conversation_export_assistant),
            thinking = appContext.getString(R.string.conversation_export_thinking),
            toolLineFormat = appContext.getString(R.string.conversation_export_tool_line),
            toolsLineFormat = appContext.getString(R.string.conversation_export_tools_line),
            argumentsFormat = appContext.getString(R.string.conversation_export_tool_arguments),
            resultFormat = appContext.getString(R.string.conversation_export_tool_result),
            imagesFormat = appContext.getString(R.string.conversation_export_images),
            toolStatusRunning = appContext.getString(R.string.tool_status_running),
            toolStatusSuccess = appContext.getString(R.string.tool_status_success),
            toolStatusFailed = appContext.getString(R.string.tool_status_failed),
            toolStatusUnknown = appContext.getString(R.string.tool_status_unknown),
            noticeStopped = noticeText(SystemNoticeCode.Stopped),
            noticeEmptyResult = noticeText(SystemNoticeCode.EmptyResult),
            noticeModelRetry = noticeText(SystemNoticeCode.ModelRetry),
            noticeContextCompaction = noticeText(SystemNoticeCode.ContextCompaction),
            noticeRuntimeFailed = noticeText(SystemNoticeCode.RuntimeFailed),
            noticeInterrupted = noticeText(SystemNoticeCode.Interrupted),
            noticeResumed = noticeText(SystemNoticeCode.Resumed),
        )
        withContext(Dispatchers.IO) {
            val writer = output.bufferedWriter(Charsets.UTF_8)
            writer.write(ConversationMarkdownExporter.header(title))
            AgentConversationStore.forEachMessagePage(appContext, conversationId) { page ->
                page.forEach { message ->
                    ConversationMarkdownExporter.block(message, labels)?.let(writer::write)
                }
            }
            writer.flush()
        }
        return true
    }

    private fun noticeText(code: SystemNoticeCode): String = appContext.getString(
        when (code) {
            SystemNoticeCode.Stopped -> R.string.system_notice_stopped
            SystemNoticeCode.EmptyResult -> R.string.system_notice_empty_result
            SystemNoticeCode.ContextCompaction -> R.string.context_compaction
            SystemNoticeCode.ModelRetry -> R.string.system_notice_model_retry
            SystemNoticeCode.RuntimeFailed -> R.string.system_notice_runtime_failed
            SystemNoticeCode.Interrupted -> R.string.system_notice_interrupted
            SystemNoticeCode.Resumed -> R.string.system_notice_resumed
        },
    )

    fun sendCurrentMessage(submittedText: String? = null, draftWasCleared: Boolean = false) {
        maybeRecommendConnector(submittedText ?: homeState.input)
        when (Prefs.agentSendMode()) {
            AgentSendMode.SYSTEM, AgentSendMode.QUEUE ->
                submitOrQueueCurrentMessage(submittedText, immediateInterrupt = false, draftWasCleared = draftWasCleared)
            AgentSendMode.INTERRUPT ->
                submitOrQueueCurrentMessage(submittedText, immediateInterrupt = true, draftWasCleared = draftWasCleared)
            AgentSendMode.GUIDE -> submitGuideOrQueueCurrentMessage(submittedText, draftWasCleared)
        }
    }

    /**
     * 引导发送只在“正在运行、纯文本、没有编辑目标”时走补充通道；
     * 其余情况（带图、改消息、未在运行）没有可用的补充语义，按排队处理。
     */
    private fun submitGuideOrQueueCurrentMessage(submittedText: String?, draftWasCleared: Boolean) {
        val prompt = (submittedText ?: homeState.input).trim()
        val conversationId = selectedConversationId
        val runId = conversationId?.let { runStore.activeRunId(it) }
        val canGuide = homeState.isConversationLoaded && homeState.isStreaming && !homeState.isCompacting &&
            homeState.messageEdit == null && homeState.pendingImages.isEmpty() &&
            homeState.pendingFileReferences.isEmpty() && prompt.isNotBlank() &&
            runId != null && conversationId !in pendingConversationDeletes
        if (!canGuide) {
            submitOrQueueCurrentMessage(submittedText, immediateInterrupt = false, draftWasCleared = draftWasCleared)
            return
        }
        val targetConversationId = conversationId ?: return
        val targetRunId = runId ?: return
        contextSourceSelection.select(null, emptyList())
        scope.launch(Dispatchers.IO) {
            if (AgentRuntimeClient(appContext, AndroidAgentLogger).supplementRun(targetRunId, prompt)) return@launch
            withContext(Dispatchers.Main) {
                val queued = QueuedMessageUi(
                    id = "queue-${UUID.randomUUID()}",
                    content = prompt,
                    pendingImages = emptyList(),
                    pendingFileReferences = emptyList(),
                    immediateInterrupt = false,
                )
                if (selectedConversationId == targetConversationId) {
                    updateCurrentConversation(AgentMessageQueueReducer.enqueue(homeState, queued), updateTimestamp = false)
                } else {
                    conversationsById[targetConversationId]?.let { state ->
                        updateConversation(
                            targetConversationId,
                            AgentMessageQueueReducer.enqueue(state, queued),
                            updateTimestamp = false,
                        )
                    }
                }
            }
        }
    }

    fun interruptAndSendCurrentMessage(submittedText: String? = null, draftWasCleared: Boolean = false) {
        maybeRecommendConnector(submittedText ?: homeState.input)
        submitOrQueueCurrentMessage(submittedText, immediateInterrupt = true, draftWasCleared = draftWasCleared)
    }

    /** 用户点了“忽略”：该连接器以后不再推荐。 */
    fun dismissConnectorSuggestion() {
        connectorSuggestion?.let { connectorRecommendationStore.dismiss(it.id) }
        connectorSuggestion = null
    }

    /** 用户点了“去连接”：返回连接器 id，由界面跳转到连接器表单。 */
    fun acceptConnectorSuggestion(): String? {
        val current = connectorSuggestion ?: return null
        connectorRecommendationStore.accept(current.id)
        connectorSuggestion = null
        return current.id
    }

    /** 模型按能力缺口调用 connector_recommend 后，把推荐卡片落到当前会话；无会话或角色场景不打断。 */
    private fun observeConnectorRecommendations() {
        scope.launch(Dispatchers.Main.immediate) {
            ConnectorRecommendationInbox.events.collect { event ->
                val current = selectedConversationId
                if (event.conversationId != null && current != null && event.conversationId != current) return@collect
                if (homeState.messageEdit != null || homeState.roleplay != null) return@collect
                connectorSuggestion = event.suggestion
            }
        }
    }

    private fun maybeRecommendConnector(rawText: String) {
        val prompt = rawText.trim()
        if (prompt.length < 2 || connectorSuggestion != null || homeState.messageEdit != null || homeState.roleplay != null) {
            return
        }
        scope.launch {
            val servers = try {
                McpServerRepository.enabledServers()
            } catch (failure: Throwable) {
                return@launch
            }
            val suggestion = connectorRecommendationStore.maybeRecommend(prompt, servers) ?: return@launch
            withContext(Dispatchers.Main) {
                if (connectorSuggestion == null && homeState.messageEdit == null && homeState.roleplay == null) {
                    connectorSuggestion = suggestion
                }
            }
        }
    }

    fun steerQueuedMessage(id: String) {
        if (!homeState.isConversationLoaded) return
        // 压缩进行中的插话会被 promoteToInterrupt 弹出队列，但无论「立即打断」还是「立刻发出」
        // 都要等这一轮收尾，两条路当时都不会走；卡片就此消失且什么都没发。留在队列里，压完按原顺序发出。
        if (homeState.isCompacting) return
        val target = homeState.queuedMessages.firstOrNull { it.id == id } ?: return
        if (homeState.isStreaming && !homeState.isCompacting) {
            if (target.pendingImages.isNotEmpty()) {
                val headState = AgentMessageQueueReducer.promoteToQueueHead(homeState, id)
                if (headState !== homeState) {
                    updateCurrentConversation(headState, updateTimestamp = false)
                }
                Toast.makeText(
                    appContext,
                    appContext.getString(R.string.chat_queue_steer_images_deferred),
                    Toast.LENGTH_SHORT,
                ).show()
                return
            }
            val fileReferences = target.pendingFileReferences.map { it.reference }
            if (
                !AgentFileReferencePolicy.canSend(
                    references = fileReferences,
                    terminalToolsEnabled = agentBooleanForUi(Prefs.Keys.AGENT_TERMINAL_TOOLS) &&
                        (Prefs.isToolEnabled("read_file") || Prefs.isToolEnabled("terminal")),
                )
            ) {
                Toast.makeText(
                    appContext,
                    appContext.getString(R.string.state_ui_file_path_reference_requires_opening_the_termina_deca4c),
                    Toast.LENGTH_SHORT,
                ).show()
                return
            }
            val (nextState, promoted) = AgentMessageQueueReducer.promoteToInterrupt(homeState, id)
            if (promoted == null) return
            updateCurrentConversation(nextState, updateTimestamp = false)
            steerToActiveRun(selectedConversationId, promoted)
        } else if (!homeState.isStreaming) {
            val (nextState, promoted) = AgentMessageQueueReducer.promoteToInterrupt(homeState, id)
            if (promoted == null) return
            updateCurrentConversation(nextState, updateTimestamp = false)
            dispatchQueuedMessage(selectedConversationId, promoted)
        }
    }

    /**
     * 把排队消息作为补充指令交给正在运行的一轮，成功后从队列移除。
     *
     * 补充通道只承载文本：带附件的消息只能打断或排队，这里直接忽略。
     * 当前已空闲时没有可引导的运行，改成立即发出这条消息。
     */
    fun guideQueuedMessage(id: String) {
        if (!homeState.isConversationLoaded) return
        if (homeState.isCompacting) return
        val item = homeState.queuedMessages.firstOrNull { it.id == id } ?: return
        if (item.content.isBlank()) return
        if (item.pendingImages.isNotEmpty() || item.pendingFileReferences.isNotEmpty()) return
        val conversationId = selectedConversationId ?: return
        if (!homeState.isStreaming) {
            updateCurrentConversation(AgentMessageQueueReducer.remove(homeState, id), updateTimestamp = false)
            dispatchQueuedMessage(conversationId, item)
            return
        }
        val targetRunId = runStore.activeRunId(conversationId) ?: return
        scope.launch(Dispatchers.IO) {
            if (!AgentRuntimeClient(appContext, AndroidAgentLogger).supplementRun(targetRunId, item.content)) return@launch
            withContext(Dispatchers.Main) {
                if (selectedConversationId != conversationId) return@withContext
                val nextState = AgentMessageQueueReducer.remove(homeState, id)
                if (nextState !== homeState) {
                    updateCurrentConversation(nextState, updateTimestamp = false)
                }
            }
        }
    }

    /** 把队列里已标记打断的消息退回普通排队。 */
    fun queueQueuedMessage(id: String) {
        if (!homeState.isConversationLoaded) return
        val nextState = AgentMessageQueueReducer.markQueued(homeState, id)
        if (nextState !== homeState) {
            updateCurrentConversation(nextState, updateTimestamp = false)
        }
    }

    fun recallQueuedMessage(id: String, currentDraftText: String) {
        if (!homeState.isConversationLoaded) return
        val nextState = AgentMessageQueueReducer.recallToDraft(
            state = homeState,
            currentInputText = currentDraftText,
            id = id,
        ) ?: return
        updateCurrentConversation(nextState, updateTimestamp = false)
    }

    fun removeQueuedMessage(id: String) {
        if (!homeState.isConversationLoaded) return
        val nextState = AgentMessageQueueReducer.remove(homeState, id)
        if (nextState !== homeState) {
            updateCurrentConversation(nextState, updateTimestamp = false)
        }
    }

    /**
     * 输入框在把正文交给这里之前就已经清空了本地文本，被拒绝的这一次提交只有写回状态才会重新出现在框里。
     * 版本号用来让输入框接受外部写入，普通打字不会走这里，不会每字符重建聊天界面。
     * [draftWasCleared] 为假时提交方没动过输入框（建议芯片替用户发），这时写回会覆盖用户正在框里打的草稿，所以干脆不写。
     */
    /** DSH Go 原生插件的 insert 效果：把文本追加进当前草稿并让输入框同步。 */
    fun insertDraftText(text: String) {
        if (!homeState.isConversationLoaded || text.isEmpty()) return
        if (homeState.input.length + text.length > 200_000) return
        updateCurrentConversation(
            state = homeState.copy(
                input = homeState.input + text,
                inputSyncVersion = homeState.inputSyncVersion + 1,
            ),
            updateTimestamp = false,
        )
    }

    private fun keepRejectedDraft(submittedText: String?, draftWasCleared: Boolean) {
        if (!draftWasCleared) return
        val text = submittedText ?: return
        if (text.isBlank()) return
        updateCurrentConversation(
            state = homeState.copy(input = text, inputSyncVersion = homeState.inputSyncVersion + 1),
            updateTimestamp = false,
        )
    }

    private fun submitOrQueueCurrentMessage(
        submittedText: String?,
        immediateInterrupt: Boolean,
        draftWasCleared: Boolean,
    ) {
        if (!homeState.isConversationLoaded ||
            (homeState.isCompacting && !homeState.isStreaming) ||
            selectedConversationId in pendingConversationDeletes) {
            keepRejectedDraft(submittedText, draftWasCleared)
            return
        }
        var prompt = (submittedText ?: homeState.input).trim()
        val beforeSend = kotlinx.coroutines.runBlocking(kotlinx.coroutines.Dispatchers.IO) {
            runCatching { DshGoNativeBridge.hook("dshgo-chat-ui", "before-send", text = prompt) }.getOrNull()
        }
        if (beforeSend != null) {
            if (!beforeSend.optBoolean("allow", true)) {
                val warning = beforeSend.optString("warning").ifBlank { "插件已拦截本次发送" }
                Toast.makeText(appContext, warning, Toast.LENGTH_SHORT).show()
                keepRejectedDraft(submittedText, draftWasCleared)
                return
            }
            val modified = beforeSend.optString("modifiedText")
            if (modified.isNotBlank() && modified != prompt) prompt = modified.trim()
            beforeSend.optString("warning").takeIf { it.isNotBlank() }?.let {
                Toast.makeText(appContext, it, Toast.LENGTH_SHORT).show()
            }
        }
        val pendingImages = homeState.pendingImages
        val pendingFileReferences = homeState.pendingFileReferences
        val pendingComposerReferences = homeState.composerReferences
        if (prompt.isBlank() && pendingImages.isEmpty() && pendingFileReferences.isEmpty() && pendingComposerReferences.isEmpty()) {
            return
        }
        if (!homeState.isStreaming) {
            homeState.messageEdit?.takeIf { it.preserveFollowingMessages }?.let { edit ->
                contextSourceSelection.select(null, emptyList())
                val updated = RoleplayConversationReducer.edit(homeState, edit.targetMessageId, prompt)
                if (updated == null) {
                    keepRejectedDraft(submittedText, draftWasCleared)
                    return
                }
                updateCurrentConversation(updated.copy(
                    input = edit.previousInput,
                    pendingImages = edit.previousImages,
                    pendingFileReferences = edit.previousFileReferences,
                    messageEdit = null,
                ))
                refreshConversationSummaries()
                persistConversations()
                return
            }
        }
        val fileReferences = pendingFileReferences.map { it.reference }
        if (
            !AgentFileReferencePolicy.canSend(
                references = fileReferences,
                terminalToolsEnabled = agentBooleanForUi(Prefs.Keys.AGENT_TERMINAL_TOOLS) &&
                    (Prefs.isToolEnabled("read_file") || Prefs.isToolEnabled("terminal")),
            )
        ) {
            Toast.makeText(
                appContext,
                appContext.getString(R.string.state_ui_file_path_reference_requires_opening_the_termina_deca4c),
                Toast.LENGTH_SHORT,
            ).show()
            keepRejectedDraft(submittedText, draftWasCleared)
            return
        }

        if (homeState.isStreaming) {
            contextSourceSelection.select(null, emptyList())
            // 上下文压缩期间不强行打断，先把消息排进队列，压缩结束后自动发出。
            val interruptNow = immediateInterrupt && !homeState.isCompacting
            val queued = QueuedMessageUi(
                id = "queue-${UUID.randomUUID()}",
                content = prompt,
                pendingImages = pendingImages,
                pendingFileReferences = pendingFileReferences,
                composerReferences = pendingComposerReferences,
                immediateInterrupt = interruptNow && pendingImages.isEmpty(),
            )
            if (interruptNow && pendingImages.isNotEmpty()) {
                updateCurrentConversation(
                    state = AgentMessageQueueReducer.enqueueAtHead(homeState, queued).copy(composerReferences = emptyList()),
                    updateTimestamp = false,
                )
                Toast.makeText(
                    appContext,
                    appContext.getString(R.string.chat_queue_steer_images_deferred),
                    Toast.LENGTH_SHORT,
                ).show()
                return
            }
            updateCurrentConversation(
                state = AgentMessageQueueReducer.enqueue(homeState, queued).copy(composerReferences = emptyList()),
                updateTimestamp = false,
            )
            if (interruptNow) {
                steerToActiveRun(selectedConversationId, queued)
            }
            return
        }

        val edit = homeState.messageEdit
        if (edit == null && selectedConversationId?.isReadOnlyExternalArchiveConversation() == true) {
            moveCurrentDraftToNewConversation()
        }

        val editBoundary = edit?.let {
            AgentConversationRevisionReducer.boundary(homeState, it.targetMessageId)
        }
        if (edit != null && editBoundary == null) {
            cancelMessageEdit()
            return
        }

        val conversationId = selectedConversationId ?: newConversationId().also { newId ->
            selectedConversationId = newId
            val assignedProjectId = draftProjectId
            if (assignedProjectId != null && projects.any { it.id == assignedProjectId }) {
                conversationProjectIds = conversationProjectIds + (newId to assignedProjectId)
                val now = System.currentTimeMillis()
                projects = projects.map { if (it.id == assignedProjectId) it.copy(updatedAt = now) else it }
                    .sortedByDescending { it.updatedAt }
                scope.launch(Dispatchers.IO) {
                    try {
                        ProjectRepository.touch(appContext, assignedProjectId, now)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Throwable) {
                        AndroidAgentLogger.warn("Touch project failed: type=${failure.safeLogType()}")
                    }
                }
            }
            draftProjectId = null
        }
        val goalModeActive = AgentControlCatalog.active(homeState.enabledAgentControlIds).any { it.goalMode }
        var dispatchState = homeState
        if (editBoundary == null && goalModeActive && homeState.goal.isBlank() && prompt.isNotBlank()) {
            dispatchState = homeState.copy(goal = prompt)
            updateCurrentConversation(dispatchState)
        }
        goalContinuationCounts.remove(conversationId)
        dispatchMessageToConversation(
            conversationId = conversationId,
            state = dispatchState,
            prompt = prompt,
            pendingImages = pendingImages,
            pendingFileReferences = pendingFileReferences,
            composerReferences = pendingComposerReferences,
            editBoundary = editBoundary,
            explicitContextSource = if (editBoundary == null) consumeContextSourceReference() else null,
        )
    }

    private fun steerToActiveRun(
        conversationId: String?,
        item: QueuedMessageUi,
    ) {
        val targetConversationId = conversationId ?: return
        fun demoteToQueueHead() {
            val current = conversationsById[targetConversationId] ?: return
            val demoted = AgentMessageQueueReducer.clearInterruptFlag(current, item.id)
            if (demoted !== current) {
                updateConversation(targetConversationId, demoted, updateTimestamp = false)
            }
        }
        val activeRunId = runStore.activeRunId(targetConversationId)
        val steerPrompt = AgentFileReferencePromptCodec.format(
            item.content,
            item.pendingFileReferences.map { it.reference },
            item.composerReferences.map { AgentPromptReference(it.kind, it.id, it.name) },
        ).trim()
        if (activeRunId == null || steerPrompt.isBlank()) {
            demoteToQueueHead()
            return
        }
        scope.launch(Dispatchers.IO) {
            val outcome = AgentRuntimeClient(appContext, AndroidAgentLogger).steerRun(activeRunId, steerPrompt)
            withContext(Dispatchers.Main) {
                val current = conversationsById[targetConversationId] ?: return@withContext
                if (current.queuedMessages.none { it.id == item.id }) return@withContext
                when (outcome) {
                    is AgentRuntimeClient.SteerOutcome.Accepted -> {
                        val updated = AgentMessageQueueReducer.remove(current, item.id)
                        if (updated !== current) {
                            updateConversation(targetConversationId, updated, updateTimestamp = false)
                        }
                        if (outcome.supplementIndex > 0) {
                            insertSupplementMessage(
                                runId = activeRunId,
                                index = outcome.supplementIndex,
                                text = steerPrompt,
                                persist = true,
                            )
                        }
                    }
                    AgentRuntimeClient.SteerOutcome.Rejected,
                    AgentRuntimeClient.SteerOutcome.Unavailable,
                    -> demoteToQueueHead()
                }
            }
        }
    }

    private fun dispatchQueuedMessage(
        conversationId: String?,
        item: QueuedMessageUi,
    ) {
        val targetConversationId = conversationId ?: return
        if (targetConversationId in pendingConversationDeletes) return
        val state = conversationsById[targetConversationId] ?: return
        if (state.isStreaming || state.isCompacting) return
        val fileReferences = item.pendingFileReferences.map { it.reference }
        if (
            !AgentFileReferencePolicy.canSend(
                references = fileReferences,
                terminalToolsEnabled = agentBooleanForUi(Prefs.Keys.AGENT_TERMINAL_TOOLS) &&
                    (Prefs.isToolEnabled("read_file") || Prefs.isToolEnabled("terminal")),
            )
        ) {
            Toast.makeText(
                appContext,
                appContext.getString(R.string.state_ui_file_path_reference_requires_opening_the_termina_deca4c),
                Toast.LENGTH_SHORT,
            ).show()
            return
        }
        dispatchMessageToConversation(
            conversationId = targetConversationId,
            state = state,
            prompt = item.content,
            pendingImages = item.pendingImages,
            pendingFileReferences = item.pendingFileReferences,
            composerReferences = item.composerReferences,
            editBoundary = null,
            preserveCurrentDraft = true,
        )
    }

    private fun dispatchMessageToConversation(
        conversationId: String,
        state: AgentChatHomeUiState,
        prompt: String,
        pendingImages: List<PendingImageUi>,
        pendingFileReferences: List<PendingFileReferenceUi>,
        composerReferences: List<ComposerReferenceUi> = emptyList(),
        editBoundary: AgentConversationRevisionReducer.Boundary?,
        preserveCurrentDraft: Boolean = false,
        explicitContextSource: ContextSourceDescriptor? = null,
        /** 目标模式自动续跑：合成指令仍进入模型历史，但不作为一条用户气泡显示在聊天里。 */
        hiddenUserMessage: Boolean = false,
    ) {
        val fileReferences = pendingFileReferences.map { it.reference }
        val promptReferences = composerReferences.map { AgentPromptReference(it.kind, it.id, it.name) }
        val runtimePrompt = AgentFileReferencePromptCodec.format(prompt, fileReferences, promptReferences)
        val runId = "run-${UUID.randomUUID()}"
        val userMessage = UserMessageUi(
            id = editBoundary?.userMessage?.id ?: "user-$runId",
            content = runtimePrompt,
            images = pendingImages.map { it.dataUrl },
            isEdited = editBoundary != null,
        )
        val history = editBoundary?.historyPrefix ?: state.history
        val messages = when {
            hiddenUserMessage && editBoundary == null -> state.messages
            editBoundary == null -> state.messages + userMessage
            else -> state.messages.take(editBoundary.userMessageIndex) + userMessage
        }
        val userHistoryMessage = AgentModelClient.buildUserHistoryMessage(
            text = runtimePrompt,
            images = pendingImages.toHistoryImages(),
        ).copy(messageId = userMessage.id)

        val currentTitle = conversationTitles[conversationId]
        val roleplay = state.roleplay
        val oldAutoTitle = editBoundary
            ?.takeIf { it.userMessageIndex == 0 }
            ?.userMessage
            ?.content
            ?.defaultConversationTitleFromMessage()
        val nextAutoTitle = defaultConversationTitle(prompt, fileReferences)
        val hasPriorUserMessages = state.hasEarlierMessages || state.messages.any { it is UserMessageUi }
        val isInitialTurn = editBoundary == null &&
            !conversationId.isReadOnlyExternalArchiveConversation() &&
            if (roleplay == null) {
                state.messages.isEmpty() && !state.hasEarlierMessages
            } else {
                // 角色会话在用户首次发言前可能已包含开场白，按是否存在用户消息判定首轮。
                !hasPriorUserMessages
            }
        val canAutoTitleInitialTurn = isInitialTurn &&
            conversationId !in manuallyRenamedConversationIds &&
            conversationId !in autoGeneratedTitleIds &&
            (currentTitle.isNullOrBlank() || (roleplay != null && currentTitle == roleplay.characterName))
        val isEditingFirstTurnWithAutoTitle = editBoundary?.userMessageIndex == 0 &&
            roleplay == null &&
            conversationId !in manuallyRenamedConversationIds &&
            (currentTitle == oldAutoTitle || currentTitle.isNullOrBlank() || conversationId in autoGeneratedTitleIds)
        val title = when {
            isEditingFirstTurnWithAutoTitle -> nextAutoTitle
            canAutoTitleInitialTurn -> nextAutoTitle.ifBlank { roleplay?.characterName.orEmpty() }
            else -> currentTitle?.takeIf(String::isNotBlank) ?: nextAutoTitle
        }
        if (canAutoTitleInitialTurn || isEditingFirstTurnWithAutoTitle) {
            titleGenerationJobs.remove(conversationId)?.cancel()
            autoTitleAttemptedIds.remove(conversationId)
            autoGeneratedTitleIds.remove(conversationId)
            pendingAutoTitleFallbacks[conversationId] = title
        } else {
            pendingAutoTitleFallbacks.remove(conversationId)
        }

        conversationTitles = conversationTitles + (conversationId to title)
        if (selectedConversationId == conversationId) {
            conversationPaneState = conversationPaneState.copy(selectedConversationId = conversationId)
        }
        launchConversationRun(
            conversationId = conversationId,
            runId = runId,
            prompt = runtimePrompt,
            images = pendingImages,
            history = history,
            userHistoryMessage = userHistoryMessage,
            messages = messages,
            state = if (preserveCurrentDraft) {
                state.copy(
                    history = history,
                    journal = editBoundary?.journalPrefix ?: state.journal,
                    messageEdit = null,
                )
            } else {
                state.copy(
                    history = history,
                    journal = editBoundary?.journalPrefix ?: state.journal,
                    input = "",
                    pendingImages = emptyList(),
                    pendingFileReferences = emptyList(),
                    composerReferences = emptyList(),
                    messageEdit = null,
                )
            },
            reasoningEffort = state.reasoningEffort,
            explicitContextSource = explicitContextSource,
        )
    }

    fun beginMessageEdit(messageId: String) {
        if (homeState.isStreaming || homeState.messageEdit != null || isBranchingCurrentConversation) return
        if (homeState.roleplay != null) {
            if (messageId !in homeState.roleplayMessages.links) return
            val content = when (val message = homeState.messages.firstOrNull { it.id == messageId }) {
                is UserMessageUi -> message.content
                is AgentMessageUi -> message.content
                else -> return
            }
            updateCurrentConversation(homeState.copy(
                input = content, pendingImages = emptyList(), pendingFileReferences = emptyList(),
                messageEdit = MessageEditUiState(messageId, homeState.input, homeState.pendingImages,
                    homeState.pendingFileReferences, hasLaterTurns = false, preserveFollowingMessages = true),
            ))
            return
        }
        val boundary = revisionBoundary(messageId) ?: return
        val images = boundary.userMessage.images.mapIndexed { index, dataUrl ->
            PendingImageUi(
                id = "edit-${boundary.userMessage.id}-$index",
                uri = dataUrl,
                dataUrl = dataUrl,
                mimeType = dataUrl.imageMimeType(),
            )
        }
        val parsedPrompt = AgentFileReferencePromptCodec.parse(boundary.userMessage.content)
        val composerReferences = parsedPrompt.promptReferences.map { ComposerReferenceUi(it.kind, it.id, it.name) }
        val fileReferences = parsedPrompt.references.mapIndexed { index, reference ->
            PendingFileReferenceUi(
                id = "edit-${boundary.userMessage.id}-file-$index",
                reference = reference,
            )
        }
        updateCurrentConversation(
            homeState.copy(
                input = parsedPrompt.request,
                pendingImages = images,
                pendingFileReferences = fileReferences,
                composerReferences = composerReferences,
                messageEdit = MessageEditUiState(
                    targetMessageId = boundary.userMessage.id,
                    previousInput = homeState.input,
                    previousImages = homeState.pendingImages,
                    previousFileReferences = homeState.pendingFileReferences,
                    previousComposerReferences = homeState.composerReferences,
                    hasLaterTurns = boundary.laterTurnCount > 0,
                ),
            )
        )
        if (boundary.contextWasCompacted) showCompactedRevisionNotice()
    }

    fun cancelMessageEdit() {
        val edit = homeState.messageEdit ?: return
        updateCurrentConversation(
            homeState.copy(
                input = edit.previousInput,
                pendingImages = edit.previousImages,
                pendingFileReferences = edit.previousFileReferences,
                composerReferences = edit.previousComposerReferences,
                messageEdit = null,
            )
        )
    }

    fun messageRevisionImpact(messageId: String): MessageRevisionImpact? =
        if (homeState.roleplay != null && messageId.startsWith("greeting-")) MessageRevisionImpact(0)
        else revisionBoundary(messageId)?.let { boundary ->
            MessageRevisionImpact(laterTurnCount = boundary.laterTurnCount)
        }

    private fun revisionBoundary(messageId: String): AgentConversationRevisionReducer.Boundary? =
        AgentConversationRevisionReducer.boundary(homeState, messageId).also { boundary ->
            if (boundary == null && homeState.hasEarlierMessages) {
                Toast.makeText(appContext, R.string.conversation_load_turn_start, Toast.LENGTH_SHORT).show()
            }
        }

    fun deleteMessageTurn(messageId: String) {
        if (homeState.isStreaming || homeState.messageEdit != null || isBranchingCurrentConversation) return
        val conversationId = selectedConversationId ?: return
        if (homeState.roleplay != null && messageId.startsWith("greeting-")) {
            val originalId = homeState.roleplayMessages.links[messageId]?.transcriptMessageId ?: return
            val updated = homeState.copy(
                messages = homeState.messages.filterNot { it.id == messageId },
                journal = homeState.journal.filterNot { it.messageId == originalId },
                history = homeState.history.filterNot { it.messageId == originalId || it.contextSummary },
                roleplayMessages = homeState.roleplayMessages.copy(
                    links = homeState.roleplayMessages.links - messageId,
                    revisions = homeState.roleplayMessages.revisions - messageId,
                ),
            )
            val history = RoleplayConversationReducer.projectJournal(updated) ?: return
            updateConversation(conversationId, updated.copy(history = history))
            refreshConversationSummaries()
            persistConversations()
            return
        }
        if (revisionBoundary(messageId) == null) return
        val removed = AgentConversationRevisionReducer.deleteFromTurn(homeState, messageId) ?: return
        val removedIds = homeState.messages.mapTo(mutableSetOf()) { it.id }.apply {
            removeAll(removed.messages.map { it.id }.toSet())
        }
        val revised = if (removed.roleplay == null) removed else removed.copy(roleplayMessages = removed.roleplayMessages.copy(
            links = removed.roleplayMessages.links.filterKeys { it !in removedIds },
            revisions = removed.roleplayMessages.revisions.filterKeys { it !in removedIds },
        ))
        if (revised.messages.isEmpty() && !revised.hasEarlierMessages) {
            titleGenerationJobs.remove(conversationId)?.cancel()
            pendingAutoTitleFallbacks.remove(conversationId)
            autoTitleAttemptedIds.remove(conversationId)
            autoGeneratedTitleIds.remove(conversationId)
            manuallyRenamedConversationIds.remove(conversationId)
            conversationsById = conversationsById - conversationId
            conversationTitles = conversationTitles - conversationId
            conversationUpdatedAt = conversationUpdatedAt - conversationId
            conversationProjectIds = conversationProjectIds - conversationId
            attachmentController.invalidatePendingOwner()
            currentDraftReasoningCustomized = false
            selectedConversationId = null
            homeState = emptyChatState(defaultReasoningEffort())
            refreshConversationModel()
            conversationPaneState = conversationPaneState.copy(selectedConversationId = null)
            refreshConversationSummaries()
            persistConversations()
            return
        }
        updateConversation(conversationId, revised)
        refreshConversationSummaries()
        persistConversations()
    }

    fun regenerateMessage(messageId: String) {
        if (homeState.isStreaming || homeState.messageEdit != null || isBranchingCurrentConversation) return
        val conversationId = selectedConversationId ?: return
        if (homeState.roleplay != null) {
            val target = homeState.messages.filterIsInstance<AgentMessageUi>().firstOrNull { it.id == messageId } ?: return
            val prefix = RoleplayConversationReducer.rewriteHistory(homeState, messageId) ?: return
            val runId = "run-${UUID.randomUUID()}"
            launchConversationRun(
                conversationId, runId, target.content, emptyList(), prefix, null, homeState.messages,
                homeState.copy(roleplayMessages = homeState.roleplayMessages.copy(
                    pendingRewrites = homeState.roleplayMessages.pendingRewrites + (runId to messageId),
                )), homeState.reasoningEffort, operation = AgentRuntimeWire.OP_REWRITE_REPLY,
                rewriteTargetMessageId = messageId,
            )
            return
        }
        val boundary = revisionBoundary(messageId) ?: return
        val images = boundary.userMessage.images.mapIndexed { index, dataUrl ->
            PendingImageUi(
                id = "regenerate-${boundary.userMessage.id}-$index",
                uri = dataUrl,
                dataUrl = dataUrl,
                mimeType = dataUrl.imageMimeType(),
            )
        }
        val runId = "run-${UUID.randomUUID()}"
        val userHistoryMessage = AgentModelClient.buildUserHistoryMessage(
            text = boundary.userMessage.content,
            images = images.toHistoryImages(),
        )
        if (boundary.contextWasCompacted) showCompactedRevisionNotice()
        launchConversationRun(
            conversationId = conversationId,
            runId = runId,
            prompt = boundary.userMessage.content,
            images = images,
            history = boundary.historyPrefix,
            userHistoryMessage = userHistoryMessage,
            messages = homeState.messages.take(boundary.userMessageIndex + 1),
            state = homeState.copy(
                history = boundary.historyPrefix,
                journal = boundary.journalPrefix,
            ),
            reasoningEffort = homeState.reasoningEffort,
        )
    }

    fun compactCurrentContext() {
        val conversationId = selectedConversationId ?: return
        if (isBranchingCurrentConversation || runStore.activeRunId(conversationId) != null || !homeState.canCompactContext || modelPickerState.isChanging) return
        launchConversationRun(
            conversationId = conversationId,
            runId = java.util.UUID.randomUUID().toString(),
            prompt = "", images = emptyList(), history = homeState.history,
            userHistoryMessage = null, messages = homeState.messages, state = homeState,
            reasoningEffort = homeState.reasoningEffort, operation = AgentRuntimeWire.OP_COMPACT,
        )
    }

    private fun launchConversationRun(
        conversationId: String,
        runId: String,
        prompt: String,
        images: List<PendingImageUi>,
        history: List<AgentModelClient.ConversationMessage>,
        userHistoryMessage: AgentModelClient.ConversationMessage?,
        messages: List<AgentChatMessageUi>,
        state: AgentChatHomeUiState,
        reasoningEffort: ReasoningEffort,
        operation: String = AgentRuntimeWire.OP_CHAT,
        rewriteTargetMessageId: String? = null,
        autoResumeCount: Int = 0,
        explicitContextSource: ContextSourceDescriptor? = null,
    ) {
        if (conversationId in pendingConversationDeletes || !runStore.register(runId, conversationId)) return
        // 发送即绑定：会话记住本轮实际使用的模型，回落到默认模型时也随之更新。
        val runModelId = state.effectiveModelId
        val runReasoningEffort = providers.enabledModel(runModelId)?.let { (provider, model) ->
            RuntimeConfigRepository.reasoningCapabilities(provider, model)?.normalize(reasoningEffort)
        } ?: ReasoningEffort.OFF

        updateConversation(
            conversationId,
            state.copy(
                modelId = runModelId,
                isStreaming = true,
                history = if (operation == AgentRuntimeWire.OP_REWRITE_REPLY) state.history else history + listOfNotNull(userHistoryMessage),
                journal = state.journal.ifEmpty { state.history } + listOfNotNull(userHistoryMessage),
                isCompacting = operation == AgentRuntimeWire.OP_COMPACT,
                messages = messages,
                messageEdit = null,
            )
        )
        refreshConversationSummaries()
        val initialPersistence = persistConversations()

        val preparationJob = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            // write-ahead：用户消息未提交前不把可能产生副作用的 run 交给 Runtime。
            if (!initialPersistence.await()) {
                withContext(Dispatchers.Main) {
                    applyRunResult(
                        runId,
                        AgentRuntimeWire.RunResult(
                            runId = runId,
                            ok = false,
                            content = "",
                            error = appContext.getString(R.string.conversation_persistence_failed),
                        )
                    )
                }
                return@launch
            }
            state.roleplay?.let { binding ->
                try {
                    CharacterRepository.initialize(appContext)
                    CharacterRepository.get(binding.characterId)?.let { profile ->
                        val updatedBinding = binding.copy(
                            cardSnapshotJson = CharacterCardCodec.encodeJson(profile.card),
                            characterName = profile.card.name, avatarPath = profile.avatarPath,
                        )
                        val saved = withContext(Dispatchers.Main) {
                            conversationsById[conversationId]?.let { current ->
                                updateConversation(conversationId, current.copy(roleplay = updatedBinding))
                            }
                            persistConversations()
                        }.await()
                        check(saved) { appContext.getString(R.string.ui_misc_character_save_failed) }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    AndroidAgentLogger.warnThrottled("character_run_prepare_failed") {
                        "Character preparation failed: type=${failure.safeLogType()}"
                    }
                    withContext(Dispatchers.Main) {
                        applyRunResult(runId, AgentRuntimeWire.RunResult(runId, false, "", appContext.getString(R.string.ui_misc_character_prepare_failed),
                            operation = operation, rewriteTargetMessageId = rewriteTargetMessageId))
                    }
                    return@launch
                }
            }
            // 会话角色只能收窄能力档：角色禁用的档位即使在设置里打开也不生效。
            val roleProfile = state.roleId?.let(SubagentProfileCatalog::get)
            val presetProfile = AgentPresetCatalog.find(state.agentPresetId)
            val activeControls = AgentControlCatalog.active(state.enabledAgentControlIds)
            val disableReasoning = activeControls.any { it.disableReasoning }
            val disableSubagent = activeControls.any { it.disableSubagent }
            val compactInstructions = activeControls.any { it.compactInstructions }
            val controlGuidance = activeControls
                .mapNotNull { it.promptGuidance.takeIf(String::isNotBlank) }
                .joinToString("\n\n")
            val goalGuidance = if (activeControls.any { it.goalMode } && state.goal.isNotBlank()) {
                "当前会话目标（必须持续推进并验证完成）：" + state.goal.trim()
            } else ""
            val baseRuntimeConfig = RuntimeConfigRepository.runtimeConfigFor(runModelId)
            val reasoningCapabilities = baseRuntimeConfig?.reasoningCapabilities
            val runEffort = when {
                !disableReasoning -> runReasoningEffort
                reasoningCapabilities?.mandatory != true -> ReasoningEffort.OFF
                else -> {
                    // 强制思考模型不允许 Off：省 Token 模式退而选择其可选的最低非 Off 档位。
                    val selectable = reasoningCapabilities.selectableEfforts.filter { it != ReasoningEffort.OFF }
                    selectable.filter { it != ReasoningEffort.DEFAULT }.minByOrNull { it.rank }
                        ?: selectable.minByOrNull { it.rank }
                        ?: runReasoningEffort
                }
            }
            fun capabilityEnabled(key: String, prefKey: String): Boolean =
                roleProfile?.allowsCapability(key) != false && agentBooleanForUi(prefKey)
            // Agent 预设可以显式关闭能力；显式开启仍需角色允许，但不受全局设置禁用影响。
            fun presetCapability(key: String, prefKey: String, override: Boolean?): Boolean = when {
                override == false -> false
                roleProfile?.allowsCapability(key) == false -> false
                override == true -> true
                else -> agentBooleanForUi(prefKey)
            }
            // 绑定角色后，名字提示改用角色名，避免系统同时声明「你叫 Eta」和「你叫某角色」。
            val roleIdentityName = roleProfile?.takeUnless { it.builtin }?.displayName
            val activeControlIds = activeControls.mapTo(mutableSetOf()) { it.id }
            val superAgentControl = AgentControlCatalog.SUPER_AGENT_CONTROL_ID in activeControlIds
            val teamControl = superAgentControl || AgentControlCatalog.TEAM_CONTROL_ID in activeControlIds
            val config = baseRuntimeConfig?.copy(
                teamTools = teamControl && presetProfile.subagentTools != false && !disableSubagent,
                superAgentMode = superAgentControl,
                terminalTools = presetCapability("terminal", Prefs.Keys.AGENT_TERMINAL_TOOLS, presetProfile.terminalTools),
                browserTools = presetCapability("browser", Prefs.Keys.AGENT_BROWSER_TOOLS, presetProfile.browserTools),
                deviceDirectTools = presetCapability("device", Prefs.Keys.AGENT_DEVICE_DIRECT_TOOLS, presetProfile.deviceDirectTools),
                deviceSensitiveReadTools =
                    presetCapability("sensitiveRead", Prefs.Keys.AGENT_DEVICE_SENSITIVE_READ_TOOLS, presetProfile.deviceSensitiveReadTools),
                deviceSensitiveActionTools =
                    presetCapability("sensitiveAction", Prefs.Keys.AGENT_DEVICE_SENSITIVE_ACTION_TOOLS, presetProfile.deviceSensitiveActionTools),
                subagentTools = presetCapability("subagent", Prefs.Keys.AGENT_SUBAGENT_ENABLED, presetProfile.subagentTools) &&
                    !disableSubagent,
                agentPresetId = presetProfile.id,
                thinkingEnabled = runEffort.enablesReasoning,
                reasoningEffort = runEffort,
                assistantName = roleIdentityName ?: Prefs.assistantName(),
                userAppellation = Prefs.userAppellation(),
                compactInstructions = compactInstructions,
                userInstructions = listOf(Prefs.userInstructions(), controlGuidance, goalGuidance)
                    .filter { it.isNotBlank() }
                    .joinToString("\n\n"),
            )
            if (config == null) {
                withContext(Dispatchers.Main) {
                    applyRunResult(
                        runId,
                        AgentRuntimeWire.RunResult(
                            runId = runId,
                            ok = false,
                            content = "",
                            error = appContext.getString(R.string.state_ui_please_configure_the_model_provider_and_model_fi_a36e15),
                        )
                    )
                }
                return@launch
            }
            val modelImages = images.map { p ->
                AgentModelClient.ModelImage(
                    reference = p.uri,
                    mimeType = p.mimeType,
                    bytes = 0,
                    source = "user_attach",
                )
            }
            if (withContext(Dispatchers.Main) { runStore.isStopRequested(runId) }) {
                withContext(Dispatchers.Main) {
                    applyRunResult(runId, AgentRuntimeWire.RunResult(runId, false, "", "已停止", operation = operation))
                }
                return@launch
            }
            val result = runInterruptible {
                AgentRuntimeClient(appContext, AndroidAgentLogger).run(
                    request = AgentRuntimeWire.RunRequest(
                        operation = operation,
                        rewriteTargetMessageId = rewriteTargetMessageId,
                        runId = runId,
                        explicitContextReference = currentContextSourceReference(
                            explicitContextSource,
                            EtaKernel.activeContextSources(),
                        ),
                        prompt = prompt,
                        config = config.copy(supportsSearchSuggestions = true),
                        images = modelImages,
                        history = history,
                        workflowId = AgentWorkflowBinding.forRun(state.workflowId, EtaKernel.activeAgentWorkflowDescriptors()),
                        handoff = AgentRuntimeWire.EntryHandoff(
                            id = runId,
                            source = AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE,
                            // 续跑次数随载荷落进 checkpoint，进程再死一次时还能接着计数。
                            payload = if (autoResumeCount > 0) {
                                AgentUiHandoffPayload(
                                    conversationId = conversationId,
                                    autoResumeCount = autoResumeCount,
                                ).toJson()
                            } else {
                                conversationId
                            },
                        ),
                    ),
                    onEvent = { event -> enqueueRunEvent(runId, event) },
                )
            }
            withContext(Dispatchers.Main) {
                applyRunResult(runId, result, acknowledgeRuntimeResult = true)
            }
        }
        runStore.observe(runId, preparationJob)
        if (!RootAccess.isGranted) {
            val leaseId = "prepare:$runId"
            val acquired = AgentExecutionService.acquire(appContext, leaseId) {
                scope.launch(Dispatchers.Main.immediate) {
                    if (runId in runStore.observedRunIds) stopRun(runId)
                }
            }
            if (!acquired) {
                preparationJob.cancel()
                applyRunResult(runId, AgentRuntimeWire.RunResult(
                    runId = runId,
                    ok = false,
                    content = "",
                    error = appContext.getString(R.string.capability_background_failed),
                ))
                return
            }
            preparationJob.invokeOnCompletion { AgentExecutionService.release(leaseId) }
        }
        preparationJob.start()
    }

    private fun List<PendingImageUi>.toHistoryImages(): List<AgentModelClient.ModelImage> =
        map { image ->
            AgentModelClient.ModelImage(
                reference = image.dataUrl,
                mimeType = image.mimeType,
                bytes = image.dataUrl.length,
                source = image.uri,
            )
        }

    private fun String.imageMimeType(): String =
        takeIf { startsWith("data:") }
            ?.substringAfter("data:")
            ?.substringBefore(';')
            ?.takeIf { it.startsWith("image/") }
            ?: "image/jpeg"

    private fun String.defaultConversationTitle(): String =
        lineSequence().firstOrNull().orEmpty().trim().take(MAX_TITLE_CHARS)

    private fun defaultConversationTitle(
        request: String,
        references: List<AgentFileReference>,
    ): String = AgentFileReferencePolicy
        .titleSource(request, references)
        .defaultConversationTitle()

    private fun String.defaultConversationTitleFromMessage(): String {
        val parsed = AgentFileReferencePromptCodec.parse(this)
        return defaultConversationTitle(parsed.request, parsed.references)
    }

    private fun showCompactedRevisionNotice() {
        Toast.makeText(
            appContext,
            appContext.getString(R.string.state_ui_the_earlier_context_has_been_compressed_and_will_cf6c86),
            Toast.LENGTH_LONG,
        ).show()
    }

    /**
     * 插件市场投稿准备完成后交给聊天模型：把本地投稿目录作为文件引用挂到当前会话，
     * 再作为普通用户消息发出。App 不直接调用 GitHub API，PR 由模型通过 GitHub 连接器提交。
     */
    fun submitMarketSubmission(prompt: String, stagedDirectoryPath: String) {
        if (!homeState.isConversationLoaded) {
            createConversation()
        }
        val resolution = AgentFileReferenceGateway(AndroidAgentLogger).resolveAbsolutePath(
            stagedDirectoryPath,
            AgentFileReferenceKind.Directory,
        )
        val reference = (resolution as? AgentFileReferenceGateway.Resolution.Success)?.reference
        if (reference == null) {
            insertDraftText(prompt)
            Toast.makeText(
                appContext,
                "无法读取投稿暂存目录，已把投稿说明放进输入框",
                Toast.LENGTH_LONG,
            ).show()
            return
        }
        if (homeState.messageEdit != null) cancelMessageEdit()
        val current = homeState
        val pending = PendingFileReferenceUi(
            id = "file-${UUID.randomUUID()}",
            reference = reference,
        )
        updateCurrentConversation(
            current.copy(
                input = prompt,
                inputSyncVersion = current.inputSyncVersion + 1,
                pendingFileReferences = current.pendingFileReferences
                    .filterNot { it.reference.absolutePath == reference.absolutePath } + pending,
            ),
            updateTimestamp = true,
        )
        sendCurrentMessage(prompt, draftWasCleared = false)
    }

    fun attachImage(uri: String) = attachmentController.attachImage(uri)

    fun removePendingImage(id: String) = attachmentController.removePendingImage(id)

    fun attachFiles(uris: List<String>) = attachmentController.attachFiles(uris)

    fun attachFolder(uri: String) = attachmentController.attachFolder(uri)

    fun attachFilePath(path: String) = attachmentController.attachFilePath(path)

    fun removePendingFileReference(id: String) = attachmentController.removePendingFileReference(id)

    fun acceptSharedContent(request: IncomingShareRequest) = attachmentController.acceptSharedContent(request)

    fun stopCurrentRun() {
        val runId = runStore.activeRunId(selectedConversationId) ?: return
        stopRun(runId)
    }

    private fun stopRun(runId: String) {
        conversationIdForRun(runId)?.let { id ->
            conversationsById[id]?.let { state ->
                val cleared = AgentMessageQueueReducer.clearInterruptFlags(state)
                if (cleared !== state) {
                    updateConversation(id, cleared, updateTimestamp = false)
                }
            }
        }
        requestCancelRun(runId, byUser = true)
    }

    private fun requestCancelRun(runId: String, byUser: Boolean = false) {
        if (!runStore.requestStop(runId, byUser)) return
        scope.launch(Dispatchers.IO) {
            AgentRuntimeClient(appContext, AndroidAgentLogger).cancelRun(runId)
        }
    }

    private fun isReplyRewrite(runId: String): Boolean =
        conversationsById[conversationIdForRun(runId)]?.roleplayMessages?.pendingRewrites?.containsKey(runId) == true

    private fun restoreRunEvents(
        runId: String,
        events: List<AgentEvent>,
        replayEpochMs: Long? = null,
    ) {
        if (isReplyRewrite(runId)) return
        // 恢复是完整快照：先清除同一 run 的旧投影，再一次发布，避免历史增量重复追加
        // 或中途的 Running 状态使已结束的思考重新展开、播放动画。
        Snapshot.withMutableSnapshot {
            flushPendingRunDelta(runId)
            updateMessages(runId, updateTimestamp = false) { messages ->
                runMessageProjector.resetForReplay(
                    runId = runId,
                    messages = messages,
                    replaySupplementIndexes = events.filterIsInstance<AgentEvent.UserSupplementReceived>()
                        .mapTo(mutableSetOf()) { it.index },
                )
            }
            events.forEach { event ->
                applyRunEvent(runId, event, persistSupplement = false, replayEpochMs = replayEpochMs)
            }
        }
    }

    private fun enqueueRunEvent(runId: String, event: AgentEvent) {
        runStore.enqueue(runId, event)
    }

    private fun flushPendingRunDelta(runId: String) {
        runStore.flush(runId)
    }

    private fun applyRunEvent(
        runId: String,
        event: AgentEvent,
        persistSupplement: Boolean = true,
        replayEpochMs: Long? = null,
    ) {
        if (isReplyRewrite(runId)) {
            if (event is AgentEvent.RunStarted && runStore.isStopRequested(runId)) scope.launch(Dispatchers.IO) {
                AgentRuntimeClient(appContext, AndroidAgentLogger).cancelRun(runId)
            }
            return
        }
        when (event) {
            is AgentEvent.GuiControlChanged -> {
                runStore.updateGuiStatus(runId, event.status)
                refreshConversationSummaries()
            }
            is AgentEvent.UserSupplementReceived ->
                insertSupplementMessage(runId, event.index, event.text, persist = persistSupplement)
            is AgentEvent.RunStarted -> if (runStore.isStopRequested(runId)) scope.launch(Dispatchers.IO) {
                AgentRuntimeClient(appContext, AndroidAgentLogger).cancelRun(runId)
            }
            // 流式增量与 Subagent 过程快照只刷新消息，不推进会话时间戳，也不重算侧栏摘要；其余可见变化两者都更新。
            is AgentEvent.AssistantBlockDelta,
            is AgentEvent.SubagentProgress,
            -> updateMessages(runId, updateTimestamp = false) { messages ->
                runMessageProjector.applyEvent(runId, event, messages, replayEpochMs = replayEpochMs)
            }
            else -> updateRunTrace(runId) { messages ->
                runMessageProjector.applyEvent(runId, event, messages, replayEpochMs = replayEpochMs)
            }
        }
    }

    private fun applyRunResult(
        runId: String,
        result: AgentRuntimeWire.RunResult,
        acknowledgeRuntimeResult: Boolean = false,
    ) {
        flushPendingRunDelta(runId)
        val completedConversationId = conversationIdForRun(runId) ?: return
        if (!runStore.beginSettlement(runId)) return
        val explicitlyStoppedByUser = runStore.wasStoppedByUser(runId)
        val rewriting = result.operation == AgentRuntimeWire.OP_REWRITE_REPLY || isReplyRewrite(runId)
        if (rewriting) {
            val conversationId = conversationIdForRun(runId)
            val existing = conversationsById[conversationId]
            if (conversationId != null && existing != null && result.contextSnapshotRef.isBlank()) {
                updateConversation(conversationId, RoleplayConversationReducer.applyRewrite(existing, runId, result).copy(isStreaming = true))
            }
            runMessageProjector.clearRun(runId)
            refreshConversationSummaries()
            persistRunResult(runId, completedConversationId, result, acknowledgeRuntimeResult,
                explicitlyStoppedByUser, resumeQueue = false)
            return
        }
        val compactionErrorDetail = if (isStoppedResultError(result.error)) {
            appContext.getString(R.string.ui_misc_compaction_stopped)
        } else {
            result.error
        }
        updateRunTrace(runId) { messages ->
            runMessageProjector.finishContextCompaction(runId,
                runMessageProjector.finalizeRun(runId, messages),
                if (result.ok) {
                    appContext.getString(R.string.ui_misc_compaction_completed)
                } else {
                    compactionErrorDetail ?: appContext.getString(R.string.ui_misc_compaction_stopped)
                })
        }
        if (result.contextSnapshotRef.isBlank()) {
            applyConversationHistoryResult(runId, result.transcript, result.contextSnapshot, !result.ok || result.contextSnapshot != null)
        }
        when {
            result.operation == AgentRuntimeWire.OP_COMPACT ||
                conversationsById[conversationIdForRun(runId)]?.isCompacting == true -> updateMessages(runId) { messages ->
                    AgentRunMessageProjector.mergeCompactionResultNotice(
                        runId = runId,
                        messages = messages,
                        ok = result.ok,
                        detail = if (result.ok) {
                            appContext.getString(R.string.ui_misc_compaction_completed)
                        } else {
                            compactionErrorDetail ?: appContext.getString(R.string.ui_misc_compaction_failed)
                        },
                    )
                }
            else -> {
                val notice = when {
                    result.ok && result.content.isNotBlank() -> null
                    result.ok -> SystemNoticeCode.EmptyResult
                    isStoppedResultError(result.error) ->
                        SystemNoticeCode.Stopped
                    else -> SystemNoticeCode.RuntimeFailed
                }
                updateMessages(runId) { messages ->
                    AgentRunMessageProjector.applyResult(
                        runId, messages, result.content, notice,
                        detail = result.error.takeIf { notice == SystemNoticeCode.RuntimeFailed },
                    )
                }
            }
        }
        conversationIdForRun(runId)?.let { id -> conversationsById[id]?.let {
            updateConversation(id, RoleplayConversationReducer.linkRun(it, runId))
        } }
        runMessageProjector.clearRun(runId)
        refreshConversationSummaries()
        persistRunResult(runId, completedConversationId, result, acknowledgeRuntimeResult,
            explicitlyStoppedByUser, resumeQueue = true)
    }

    private fun isStoppedResultError(error: String?): Boolean {
        if (error.isNullOrBlank()) return false
        return error == LEGACY_STOPPED_ERROR ||
            error == SYNTHETIC_STATUS_STOPPED ||
            error == "Stopped" ||
            error == appContext.getString(R.string.runtime_err_stopped)
    }

    private fun persistRunResult(
        runId: String,
        conversationId: String,
        result: AgentRuntimeWire.RunResult,
        acknowledgeRuntimeResult: Boolean,
        explicitlyStoppedByUser: Boolean,
        resumeQueue: Boolean,
    ) {
        var acknowledged = !acknowledgeRuntimeResult
        val saved = persistConversations(
            onSaved = if (acknowledgeRuntimeResult && result.contextSnapshotRef.isBlank()) {
                {
                    acknowledged = AgentRuntimeClient(appContext, AndroidAgentLogger).ackResult(runId)
                }
            } else {
                null
            }
        )
        scope.launch {
            val resultSaved = saved.await() && result.contextSnapshotRef.isBlank()
            val stoppedDuringSettlement = runStore.wasStoppedByUser(runId)
            setConversationStreaming(runId, false)
            runStore.remove(runId)
            refreshConversationSummaries()
            if (conversationId in pendingConversationDeletes) {
                if (resultSaved && acknowledged) {
                    deleteSettledConversation(conversationId)
                } else {
                    abortPendingConversationDelete(conversationId)
                }
                return@launch
            }
            if (!resultSaved || !resumeQueue || runStore.activeRunId(conversationId) != null) return@launch
            if (acknowledgeRuntimeResult && result.operation == AgentRuntimeWire.OP_CHAT &&
                result.ok && result.content.isNotBlank()
            ) {
                maybeGenerateConversationTitle(conversationId, result.content)
            }
            val stoppedByUser = explicitlyStoppedByUser || stoppedDuringSettlement ||
                (!result.ok && isStoppedResultError(result.error))
            val finishedState = conversationsById[conversationId]
            if (finishedState != null && finishedState.queuedMessages.isNotEmpty()) {
                val (afterPopState, nextQueued) = AgentMessageQueueReducer.pollNextToSendAfterRun(
                    state = finishedState,
                    stoppedByUser = stoppedByUser,
                )
                updateConversation(conversationId, afterPopState, updateTimestamp = false)
                if (nextQueued != null) {
                    dispatchQueuedMessage(conversationId, nextQueued)
                    return@launch
                }
            }
            maybeContinueGoal(conversationId, result, stoppedByUser)
        }
    }

    /**
     * 目标模式：一轮结束后若目标尚未完成，自动发起下一轮继续推进，直到模型验证完成并输出标记。
     * 用户主动停止、运行失败或存在排队消息时不自动续跑。
     */
    private fun maybeContinueGoal(
        conversationId: String,
        result: AgentRuntimeWire.RunResult,
        stoppedByUser: Boolean,
    ) {
        if (stoppedByUser || !result.ok || result.operation != AgentRuntimeWire.OP_CHAT) return
        if (conversationId in pendingConversationDeletes || runStore.activeRunId(conversationId) != null) return
        val state = conversationsById[conversationId] ?: return
        if (!state.isConversationLoaded) return
        val goalControl = AgentControlCatalog.active(state.enabledAgentControlIds).firstOrNull { it.goalMode } ?: return
        val goal = state.goal.trim()
        if (goal.isEmpty()) return
        if (result.content.contains(GOAL_DONE_MARKER, ignoreCase = true)) {
            goalContinuationCounts.remove(conversationId)
            updateConversation(
                conversationId,
                state.copy(
                    goal = "",
                    enabledAgentControlIds = state.enabledAgentControlIds - goalControl.id,
                ),
            )
            persistConversations()
            return
        }
        val count = goalContinuationCounts[conversationId] ?: 0
        if (count >= MAX_GOAL_CONTINUATIONS) {
            Toast.makeText(
                appContext,
                appContext.getString(R.string.agent_goal_auto_continue_limit, MAX_GOAL_CONTINUATIONS),
                Toast.LENGTH_SHORT,
            ).show()
            return
        }
        goalContinuationCounts[conversationId] = count + 1
        dispatchMessageToConversation(
            conversationId = conversationId,
            state = state,
            prompt = GOAL_CONTINUE_PROMPT,
            pendingImages = emptyList(),
            pendingFileReferences = emptyList(),
            editBoundary = null,
            preserveCurrentDraft = true,
            hiddenUserMessage = true,
        )
    }

    internal fun maybeGenerateConversationTitle(
        conversationId: String,
        assistantReply: String,
    ) {
        if (conversationId in pendingConversationDeletes ||
            conversationId in manuallyRenamedConversationIds ||
            conversationId.isReadOnlyExternalArchiveConversation()
        ) {
            pendingAutoTitleFallbacks.remove(conversationId)
            return
        }
        val state = conversationsById[conversationId] ?: return
        // 消费首轮待生成标记，避免生成失败或关闭开关时在后续轮次反复触发改写。
        val pendingFallback = pendingAutoTitleFallbacks.remove(conversationId)
        val users = state.messages.filterIsInstance<UserMessageUi>()
        val expectedFallback = pendingFallback ?: run {
            if (state.hasEarlierMessages ||
                users.size != 1 ||
                conversationId in autoTitleAttemptedIds ||
                conversationId in autoGeneratedTitleIds
            ) {
                return@run null
            }
            users.first().content.defaultConversationTitleFromMessage()
                .ifBlank { state.roleplay?.characterName.orEmpty() }
        } ?: return
        val currentTitle = conversationTitles[conversationId].orEmpty()
        if (currentTitle != expectedFallback && currentTitle.isNotBlank()) return
        autoTitleAttemptedIds.add(conversationId)
        val firstUserPrompt = users.firstOrNull()?.content.orEmpty()
        val conversationModelId = state.modelId
        titleGenerationJobs.remove(conversationId)?.cancel()
        val job = scope.launch {
            val generatedTitle = try {
                titleGenerator.generate(
                    userPrompt = firstUserPrompt,
                    assistantReply = assistantReply,
                    conversationModelId = conversationModelId,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                AndroidAgentLogger.warnThrottled("auto_conversation_title_failed") {
                    "Auto conversation title generation failed: type=${failure.safeLogType()}"
                }
                null
            }
            if (generatedTitle.isNullOrBlank()) return@launch
            if (conversationId !in conversationsById ||
                conversationId in pendingConversationDeletes ||
                conversationId in manuallyRenamedConversationIds
            ) {
                return@launch
            }
            val latestTitle = conversationTitles[conversationId].orEmpty()
            if (latestTitle != expectedFallback && latestTitle.isNotBlank()) return@launch
            autoGeneratedTitleIds.add(conversationId)
            conversationTitles = conversationTitles + (conversationId to generatedTitle)
            refreshConversationSummaries()
            persistConversations()
        }
        titleGenerationJobs[conversationId] = job
        job.invokeOnCompletion {
            if (titleGenerationJobs[conversationId] === job) {
                titleGenerationJobs.remove(conversationId)
            }
        }
    }

    private fun updateRunTrace(
        runId: String,
        transform: (List<AgentChatMessageUi>) -> List<AgentChatMessageUi>,
    ) {
        if (updateMessages(runId, transform = transform)) refreshConversationSummaries()
    }

    private fun insertSupplementMessage(
        runId: String,
        index: Int,
        text: String,
        persist: Boolean = true,
    ) {
        updateMessages(runId) { messages ->
            val id = AgentPendingResultRecovery.supplementMessageId(runId, index)
            if (messages.any { it.id == id }) {
                messages
            } else {
                messages + UserMessageUi(id = id, content = text)
            }
        }
        refreshConversationSummaries()
        if (persist) persistConversations()
    }

    private fun updateMessages(
        runId: String,
        updateTimestamp: Boolean = true,
        transform: (List<AgentChatMessageUi>) -> List<AgentChatMessageUi>,
    ): Boolean {
        val conversationId = conversationIdForRun(runId) ?: return false
        val state = conversationsById[conversationId] ?: return false
        val messages = transform(state.messages)
        // 投影对无可见变化的事件返回原列表；此时不推进会话时间戳，避免请求开始、轮次开始等事件改变排序。
        if (messages === state.messages) return false
        updateConversation(
            conversationId = conversationId,
            state = state.copy(messages = messages),
            updateTimestamp = updateTimestamp,
        )
        return true
    }

    private fun applyConversationHistoryResult(
        runId: String,
        additions: List<AgentModelClient.ConversationMessage>,
        snapshot: AgentContextSnapshot? = null,
        retainPendingSupplements: Boolean = snapshot != null,
    ) {
        val conversationId = conversationIdForRun(runId) ?: return
        val state = conversationsById[conversationId] ?: return
        val outcome = AgentRuntimeHistoryReducer.apply(state, runId, additions, snapshot, retainPendingSupplements)
        if (!outcome.alreadyApplied) updateConversation(conversationId, outcome.state)
    }

    private fun updateCurrentConversation(
        state: AgentChatHomeUiState,
        updateTimestamp: Boolean = true,
    ) {
        val conversationId = selectedConversationId
        if (conversationId == null) {
            homeState = state
        } else {
            updateConversation(conversationId, state, updateTimestamp = updateTimestamp)
        }
    }

    private fun moveCurrentDraftToNewConversation() {
        val draft = homeState
        selectedConversationId = null
        draftProjectId = currentConversationProject?.id
        currentDraftReasoningCustomized = draft.reasoningEffort != defaultReasoningEffort()
        homeState = emptyChatState(defaultReasoningEffort()).copy(
            input = draft.input,
            thinkingEnabled = draft.reasoningEffort.enablesReasoning,
            reasoningEffort = draft.reasoningEffort,
            availableReasoningEfforts = currentReasoningCapabilities?.selectableEfforts.orEmpty(),
            pendingImages = draft.pendingImages,
            pendingFileReferences = draft.pendingFileReferences,
            modelId = draft.modelId,
            roleId = draft.roleId,
            agentPresetId = draft.agentPresetId,
        )
        conversationPaneState = conversationPaneState.copy(selectedConversationId = null)
    }

    private fun updateConversation(
        conversationId: String,
        state: AgentChatHomeUiState,
        updateTimestamp: Boolean = true,
    ) {
        conversationsById = conversationsById + (conversationId to state)
        if (updateTimestamp) {
            conversationUpdatedAt = conversationUpdatedAt + (conversationId to System.currentTimeMillis())
        }
        if (conversationId == selectedConversationId) {
            homeState = state
        }
    }

    private fun setConversationStreaming(runId: String, isStreaming: Boolean) {
        val conversationId = conversationIdForRun(runId) ?: return
        val state = conversationsById[conversationId] ?: return
        updateConversation(conversationId, state.copy(isStreaming = isStreaming, isCompacting = state.isCompacting && isStreaming))
    }

    private fun conversationIdForRun(runId: String): String? = runStore.conversationId(runId)

    private fun conversationStateForRun(runId: String): AgentChatHomeUiState {
        val conversationId = conversationIdForRun(runId) ?: return emptyChatState(defaultReasoningEffort())
        return conversationsById[conversationId] ?: emptyChatState(defaultReasoningEffort())
    }

    private fun refreshConversationSummaries() {
        val projectNames = projects.associate { it.id to it.name }
        val conversationCounts = conversationProjectIds.values.groupingBy { it }.eachCount()
        val projectSummaries = projects.map { project ->
            ProjectSummaryUi(
                id = project.id,
                name = project.name,
                workingDirLabel = project.displayWorkingDirLabel(),
                hasInstructions = project.instructions.isNotBlank(),
                conversationCount = conversationCounts[project.id] ?: 0,
            )
        }
        conversationPaneState = conversationPaneState.copy(
            selectedConversationId = selectedConversationId,
            activeProjectId = currentConversationProject?.id,
            projects = projectSummaries,
            conversations = summaryProjector.project(
                conversationsById = conversationsById,
                titles = conversationTitles,
                updatedAt = conversationUpdatedAt,
                pinnedIds = conversationPinnedIds,
                searchQuery = conversationPaneState.searchQuery,
                persistedSearchMatches = persistedSearchMatches,
                projectIds = conversationProjectIds,
                projectNames = projectNames,
            ),
        )
    }

    private fun persistConversations(onSaved: (() -> Unit)? = null): Deferred<Boolean> {
        val selected = selectedConversationId
        val conversations = conversationsById
        val titles = conversationTitles
        val timestamps = conversationUpdatedAt
        val pinned = conversationPinnedIds
        val projectIds = conversationProjectIds
        return synchronized(persistenceLock) {
            // 未保存会阻止结果回执和 write-ahead 运行，由导入后的重载或失败后的补写收尾。
            if (persistencePaused) return CompletableDeferred(false)
            val previous = persistenceJob
            val persistence = conversationPersistence
            scope.async(Dispatchers.IO) {
                try {
                    previous?.join()
                    persistence.save(appContext,
                        AgentConversationStore.Snapshot(selected, conversations, titles, timestamps, pinned, projectIds))
                    persistenceFailureReported = false
                    onSaved?.invoke()
                    scope.launch(Dispatchers.Main.immediate) { releaseInactiveConversations(conversations) }
                    true
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (throwable: Throwable) {
                    AndroidAgentLogger.error(
                        "Agent conversation persistence failed: type=${throwable.safeLogType()}"
                    )
                    reportPersistenceFailure()
                    false
                }
            }.also { persistenceJob = it }
        }
    }

    // 失败时界面仍显示着没落盘的消息；同一段失败只提示一次，重新保存成功才再次允许提示。
    private fun reportPersistenceFailure() {
        if (persistenceFailureReported) return
        persistenceFailureReported = true
        scope.launch(Dispatchers.Main.immediate) {
            Toast.makeText(appContext, R.string.conversation_persistence_failed, Toast.LENGTH_LONG).show()
        }
    }

    private companion object {
        const val MAX_GOAL_CONTINUATIONS = 8
        const val GOAL_DONE_MARKER = "<!--GOAL_DONE-->"
        const val GOAL_CONTINUE_PROMPT = "继续推进当前目标，检查是否已真正完成。若已完成，请在最终回复末尾单独输出 <!--GOAL_DONE-->；否则直接继续执行下一步，不要向用户提问是否继续。"
        const val MAX_TITLE_CHARS = 24
        const val LEGACY_STOPPED_ERROR = "已停止"
        const val SYNTHETIC_STATUS_STOPPED = "eta_status:stopped"

        fun emptyChatState(thinkingEnabled: Boolean): AgentChatHomeUiState =
            emptyChatState(ReasoningEffort.fromLegacy(thinkingEnabled))

        fun emptyChatState(reasoningEffort: ReasoningEffort): AgentChatHomeUiState =
            AgentChatHomeUiState(
                messages = emptyList(),
                history = emptyList(),
                journal = emptyList(),
                input = "",
                isStreaming = false,
                thinkingEnabled = reasoningEffort.enablesReasoning,
                reasoningEffort = reasoningEffort,
                agentPresetId = AgentPresetCatalog.find(Prefs.defaultAgentPresetId()).id,
            )

        fun newConversationId(): String = "conv-${UUID.randomUUID()}"
    }
}

internal data class MessageRevisionImpact(
    val laterTurnCount: Int,
)

private fun AgentChatHomeUiState.canReplaceMessageWindowOf(saved: AgentChatHomeUiState): Boolean =
    isConversationLoaded && !isStreaming && messageEdit == null &&
        messages === saved.messages && messageStartIndex == saved.messageStartIndex &&
        history === saved.history && journal === saved.journal && roleplayMessages == saved.roleplayMessages

private fun String.isReadOnlyExternalArchiveConversation(): Boolean =
    startsWith(AgentConversationIdentity.EXTERNAL_ARCHIVE_PREFIX)

private fun agentBooleanForUi(key: String): Boolean {
    return Prefs.isEnabled(key)
}