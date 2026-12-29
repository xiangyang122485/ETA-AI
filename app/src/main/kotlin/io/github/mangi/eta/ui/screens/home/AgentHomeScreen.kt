package io.github.mangi.eta.ui.screens.home

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.ui.components.chat.AgentChatBody
import io.github.mangi.eta.ui.components.chat.AgentConversationLoadState
import io.github.mangi.eta.ui.components.LocalRoleplayChat
import io.github.mangi.eta.ui.components.LocalAgentBrowserSession
import io.github.mangi.eta.agent.browser.BrowserSessionRegistry
import io.github.mangi.eta.ui.components.chat.chatConversationCompositionKey
import io.github.mangi.eta.ui.model.AgentChatHomeUiState
import io.github.mangi.eta.ui.model.ConversationHistoryLoadState
import io.github.mangi.eta.ui.model.AgentHomeAction
import io.github.mangi.eta.ui.model.AgentModelPickerUiState
import io.github.mangi.eta.ui.model.roleplayChatUi
import io.github.mangi.eta.plugin.AgentWorkflowDescriptor

/**
 * AgentChatHome：首屏为聊天主舞台。
 *
 * 顶部入口统一由 [io.github.mangi.eta.ui.app.AgentAppShell] 提供，
 * 本 Screen 只负责消息流、Run trace、工具摘要和底部输入框。
 */
@Composable
internal fun AgentHomeScreen(
    state: AgentChatHomeUiState,
    modelPickerState: AgentModelPickerUiState,
    conversationKey: String?,
    onAction: (AgentHomeAction) -> Unit,
    contextSources: List<io.github.mangi.eta.plugin.ContextSourceDescriptor> = emptyList(),
    selectedContextSource: io.github.mangi.eta.plugin.ContextSourceDescriptor? = null,
    workflowDescriptors: List<AgentWorkflowDescriptor> = emptyList(),
    selectedWorkflowId: String? = null,
    agentPreset: io.github.mangi.eta.agent.model.AgentPresetProfile = io.github.mangi.eta.agent.model.AgentPresetCatalog.find(null),
    onSelectAgentPreset: (String) -> Unit = {},
    enabledAgentControlIds: Set<String> = emptySet(),
    onToggleAgentControl: (String, Boolean) -> Unit = { _, _ -> },
    goal: String = "",
    onClearGoal: () -> Unit = {},
    composerReferences: List<io.github.mangi.eta.ui.model.ComposerReferenceUi> = emptyList(),
    onToggleComposerReference: (String, String, String) -> Unit = { _, _, _ -> },
    onRemoveComposerReference: (String, String) -> Unit = { _, _ -> },
    isLoadingConversation: Boolean = false,
    conversationLoadFailed: Boolean = false,
    historyLoadState: ConversationHistoryLoadState = ConversationHistoryLoadState.Idle,
    isDrawerOpen: Boolean = false,
    isBranching: Boolean = false,
    onInviteRole: (() -> Unit)? = null,
    topInset: Dp = 0.dp,
    emptyContent: (@Composable (Modifier) -> Unit)? = null,
    inputPlaceholderOverride: String? = null,
    connectorSuggestion: io.github.mangi.eta.ui.model.ConnectorSuggestionUi? = null,
    onOpenConnectorSuggestion: () -> Unit = {},
    onDismissConnectorSuggestion: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    // key 内保持完整分支，避免提前返回遗留无法转换为 DEX 的编译器标记。
    key(chatConversationCompositionKey(conversationKey)) {
        if (!state.isConversationLoaded) {
            AgentConversationLoadState(
                isLoading = isLoadingConversation,
                failed = conversationLoadFailed,
                onRetry = { onAction(AgentHomeAction.RetryConversationLoad) },
                modifier = modifier,
            )
        } else {
            val browser = remember(conversationKey) {
                BrowserSessionRegistry.get(conversationKey ?: BrowserSessionRegistry.MANUAL_SESSION_KEY)
            }
            CompositionLocalProvider(
                LocalRoleplayChat provides state.roleplayChatUi(),
                LocalAgentBrowserSession provides browser,
            ) {
                AgentChatBody(
                    messages = state.messages,
                    history = state.history,
                    conversationId = conversationKey,
                    modelPickerState = modelPickerState,
                    topInset = topInset,
                    isCompacting = state.isCompacting,
                    isBranching = isBranching,
                    input = state.input,
                    isStreaming = state.isStreaming,
                    reasoningEffort = state.reasoningEffort,
                    availableReasoningEfforts = state.availableReasoningEfforts,
                    pendingImages = state.pendingImages,
                    pendingFileReferences = state.pendingFileReferences,
                    queuedMessages = state.queuedMessages,
                    inputSyncVersion = state.inputSyncVersion,
                    focusInputOnSync = state.focusInputOnSync,
                    messageEdit = state.messageEdit,
                    onReasoningEffortChange = { onAction(AgentHomeAction.ReasoningEffortChanged(it)) },
                    onCompactContext = { onAction(AgentHomeAction.CompactContext) },
                    canCompactContext = state.canCompactContext,
                    onModelSelected = { onAction(AgentHomeAction.ModelSelected(it)) },
                    contextSources = contextSources,
                    selectedContextSource = selectedContextSource,
                    onSelectContextSource = { onAction(AgentHomeAction.ContextSourceSelected(it)) },
                    workflowDescriptors = workflowDescriptors,
                    selectedWorkflowId = selectedWorkflowId,
                    onSelectWorkflow = { onAction(AgentHomeAction.WorkflowSelected(it)) },
                    agentPreset = agentPreset,
                    onSelectAgentPreset = onSelectAgentPreset,
                    enabledAgentControlIds = enabledAgentControlIds,
                    onToggleAgentControl = onToggleAgentControl,
                    goal = goal,
                    onClearGoal = onClearGoal,
                    composerReferences = composerReferences,
                    onToggleComposerReference = onToggleComposerReference,
                    onRemoveComposerReference = onRemoveComposerReference,
                    onSubmit = { text -> onAction(AgentHomeAction.SubmitMessage(text, draftWasCleared = true)) },
                    onDshGoInsertText = { text -> onAction(AgentHomeAction.InsertDraftText(text)) },
                    onInterruptAndSubmit = { text ->
                        onAction(AgentHomeAction.InterruptAndSubmitMessage(text, draftWasCleared = true))
                    },
                    onSteerQueuedMessage = { id -> onAction(AgentHomeAction.SteerQueuedMessage(id)) },
                    onGuideQueuedMessage = { id -> onAction(AgentHomeAction.GuideQueuedMessage(id)) },
                    onQueueQueuedMessage = { id -> onAction(AgentHomeAction.QueueQueuedMessage(id)) },
                    onRecallQueuedMessage = { id, draft -> onAction(AgentHomeAction.RecallQueuedMessage(id, draft)) },
                    onRemoveQueuedMessage = { id -> onAction(AgentHomeAction.RemoveQueuedMessage(id)) },
                    onStop = { onAction(AgentHomeAction.StopRun) },
                    onAttachImage = { uri -> onAction(AgentHomeAction.ImageAttached(uri)) },
                    onRemoveImage = { id -> onAction(AgentHomeAction.RemoveImage(id)) },
                    onAttachFiles = { uris -> onAction(AgentHomeAction.FilesAttached(uris)) },
                    onAttachFolder = { uri -> onAction(AgentHomeAction.FolderAttached(uri)) },
                    onAttachFilePath = { path -> onAction(AgentHomeAction.FilePathAttached(path)) },
                    onInviteRole = onInviteRole,
                    onRemoveFileReference = { id -> onAction(AgentHomeAction.RemoveFileReference(id)) },
                    onEditMessage = { id -> onAction(AgentHomeAction.EditMessage(id)) },
                    onCancelMessageEdit = { onAction(AgentHomeAction.CancelMessageEdit) },
                    onDeleteMessage = { id -> onAction(AgentHomeAction.DeleteMessage(id)) },
                    onRegenerateMessage = { id -> onAction(AgentHomeAction.RegenerateMessage(id)) },
                    onBranchMessage = { id ->
                        conversationKey?.let { onAction(AgentHomeAction.BranchConversation(it, id)) }
                    },
                    onSelectReplyCandidate = { id, index -> onAction(AgentHomeAction.SelectReplyCandidate(id, index)) },
                    onSuggestionClick = { prompt ->
                        // 建议芯片不清空输入框，被拒绝时不能把芯片正文写回去覆盖框里正在打的草稿。
                        onAction(AgentHomeAction.SubmitMessage(prompt, draftWasCleared = false))
                    },
                    onRunTraceClick = { onAction(AgentHomeAction.ExpandRunTrace) },
                    onOpenBrowser = { onAction(AgentHomeAction.OpenBrowser) },
                    hasEarlierMessages = state.hasEarlierMessages,
                    messageStartIndex = state.messageStartIndex,
                    historyLoadState = historyLoadState,
                    onLoadEarlierMessages = { onAction(AgentHomeAction.LoadEarlierMessages) },
                    onHistoryViewportChanged = { onAction(AgentHomeAction.HistoryViewportChanged(it)) },
                    isDrawerOpen = isDrawerOpen,
                    emptyContent = emptyContent,
                    inputPlaceholderOverride = inputPlaceholderOverride,
                    connectorSuggestion = connectorSuggestion,
                    onOpenConnectorSuggestion = onOpenConnectorSuggestion,
                    onDismissConnectorSuggestion = onDismissConnectorSuggestion,
                    modifier = modifier,
                )
            }
        }
    }
}
