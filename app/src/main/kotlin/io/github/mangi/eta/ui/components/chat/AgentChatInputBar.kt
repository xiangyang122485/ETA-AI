package io.github.mangi.eta.ui.components.chat

import android.content.SharedPreferences
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.flowOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.eta.R
import io.github.mangi.eta.kernel.EtaSidecarManager
import io.github.mangi.eta.agent.model.AgentPresetCatalog
import io.github.mangi.eta.plugin.EtaKernel
import io.github.mangi.eta.agent.model.AgentPresetProfile
import io.github.mangi.eta.data.model.ReasoningEffort
import io.github.mangi.eta.config.AgentApprovalMode
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.data.repository.SpeechSettingsRepository
import io.github.mangi.eta.ui.markdown.EditorialLineHeightStyle
import io.github.mangi.eta.ui.model.AgentContextUsageUi
import io.github.mangi.eta.ui.model.PendingFileReferenceUi
import io.github.mangi.eta.ui.model.PendingImageUi
import io.github.mangi.eta.ui.model.QueuedMessageUi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import io.github.mangi.eta.ui.components.SpeechDictationButton
import io.github.mangi.eta.ui.components.SpeechInputFeedback
import io.github.mangi.eta.ui.components.chat.composer.ComposerGhostArgumentHint
import io.github.mangi.eta.ui.components.chat.composer.ComposerTextFieldSyncEffect
import io.github.mangi.eta.ui.components.chat.composer.composerHardwareKeyHandler
import io.github.mangi.eta.ui.components.chat.composer.drawComposerInlineTokenPills
import io.github.mangi.eta.ui.components.chat.composer.rememberComposerInputTransformation
import io.github.mangi.eta.ui.components.chat.composer.rememberComposerOutputTransformation
import io.github.mangi.eta.ui.components.rememberSpeechInput
import io.github.mangi.eta.ui.model.ComposerCallbacks
import io.github.mangi.eta.ui.model.ComposerTriggerKind
import io.github.mangi.eta.ui.model.ComposerUiState
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Slider
import top.yukonga.miuix.kmp.basic.SliderDefaults
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.blur.Backdrop
import top.yukonga.miuix.kmp.glass.GlassPopupItem
import top.yukonga.miuix.kmp.glass.GlassPopupSizing
import top.yukonga.miuix.kmp.glass.GlassTransformPopup
import top.yukonga.miuix.kmp.glass.glassPanel
import top.yukonga.miuix.kmp.glass.glassPopupAnchor
import top.yukonga.miuix.kmp.glass.glassPress
import top.yukonga.miuix.kmp.glass.rememberGlassPopupAnchor
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Close
import top.yukonga.miuix.kmp.icon.symbol.Send
import top.yukonga.miuix.kmp.symbol.rememberSymbolPainter
import top.yukonga.miuix.kmp.material.GlassDefaults
import top.yukonga.miuix.kmp.material.GlassEdgeStrokes
import top.yukonga.miuix.kmp.material.GlassMaterials
import top.yukonga.miuix.kmp.material.GlassShadows
import top.yukonga.miuix.kmp.material.GlassShape
import top.yukonga.miuix.kmp.material.isRuntimeShaderSupported
import top.yukonga.miuix.kmp.squircle.squircleBorder
import top.yukonga.miuix.kmp.squircle.squircleSurface
import top.yukonga.miuix.kmp.theme.MiuixTheme
import io.github.mangi.eta.ui.components.EtaPreferenceColors
import io.github.mangi.eta.ui.components.EtaSwitch
import io.github.mangi.eta.ui.components.LocalChatImagePreviewer
import io.github.mangi.eta.ui.components.LocalRoleplayChat
import io.github.mangi.eta.ui.components.StatusError
import io.github.mangi.eta.ui.components.StatusSuccess
import io.github.mangi.eta.ui.components.TopLayer
import io.github.mangi.eta.ui.components.color
import io.github.mangi.eta.ui.components.currentGlassOverlayBackdrop
import io.github.mangi.eta.ui.components.label
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import io.github.mangi.eta.ui.components.reasoningEffortDescription
import io.github.mangi.eta.ui.components.reasoningEffortLabel
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.ui.platform.LocalDensity
import top.yukonga.miuix.kmp.basic.ListPopupDefaults
import androidx.compose.foundation.layout.statusBars
import kotlin.math.roundToInt

private val SendButtonVisualSize = ChatInputActionIconSize
private val SendIconSize = 16.dp
private val StopIconSize = 10.dp
private const val MentionQuoteLimit = 800
private const val MentionPanelMaxHeight = 280

internal enum class ChatMentionKind { TEXT, IMAGE, FILE }

/** 输入框 @ 的候选项：只引用当前会话里真实出现过的对话、图片和文件。 */
internal data class ChatContextMention(
    val id: String,
    val author: String,
    val snippet: String,
    /** 只对 TEXT 有意义：插入光标处的引用原文。 */
    val quote: String = "",
    val kind: ChatMentionKind = ChatMentionKind.TEXT,
    /** IMAGE 为 URI，FILE 为绝对路径。 */
    val payload: String = "",
    /** 文件路径、图片地址这类副标题。 */
    val detail: String = "",
)

/**
 * @ 面板由聊天主体渲染在消息区域上方；输入框只登记选区与选中结果的回调。
 * 这样打开面板时输入框的尺寸、位置和键盘都不动。
 */
@Stable
internal class ChatMentionController {
    var query by mutableStateOf<String?>(null)
        internal set
    internal var insert: ((ChatContextMention) -> Unit)? = null
    internal var dismissInput: (() -> Unit)? = null

    fun choose(candidate: ChatContextMention) {
        insert?.invoke(candidate)
    }

    fun dismiss() {
        dismissInput?.invoke()
    }
}

/** 光标前正在输入的 @ 片段；start 指向 @ 本身。 */
private data class ActiveMention(val start: Int, val query: String)

private fun activeMention(text: String, cursor: Int): ActiveMention? {
    if (cursor <= 0 || cursor > text.length) return null
    var index = cursor - 1
    while (index >= 0) {
        val char = text[index]
        if (char == '@') {
            val before = if (index == 0) ' ' else text[index - 1]
            // 只在词首触发，邮箱、代码里的 @ 不弹层。
            if (!before.isWhitespace()) return null
            return ActiveMention(index, text.substring(index + 1, cursor))
        }
        if (char.isWhitespace() || char == '@') return null
        index--
    }
    return null
}

internal fun String.mentionSnippet(): String =
    lineSequence()
        .firstOrNull { it.isNotBlank() }
        .orEmpty()
        .replace(Regex("\\s+"), " ")
        .trim()
        .let { if (it.length > 60) it.take(60) + "…" else it }

internal fun String.mentionQuote(author: String): String {
    val body = trim().let { if (it.length > MentionQuoteLimit) it.take(MentionQuoteLimit) + "…" else it }
    val quoted = body.lineSequence().joinToString("\n") { "> $it" }
    return "> 【$author】\n$quoted\n"
}

internal data class AgentChatInputBarState(
    val input: String,
    val isCompacting: Boolean,
    val contextUsage: AgentContextUsageUi,
    val showContextUsage: Boolean,
    val isStreaming: Boolean,
    val reasoningEffort: ReasoningEffort,
    val availableReasoningEfforts: List<ReasoningEffort>,
    val supportsFastMode: Boolean,
    val pendingImages: List<PendingImageUi>,
    val pendingFileReferences: List<PendingFileReferenceUi>,
    val mentionCandidates: List<ChatContextMention>,
    val mentionController: ChatMentionController?,
    val queuedMessages: List<QueuedMessageUi>,
    val inputSyncVersion: Int,
    val focusInputOnSync: Boolean,
    val isEditingMessage: Boolean,
    val editHasLaterTurns: Boolean,
    val preserveFollowingMessages: Boolean,
)

internal data class AgentChatInputBarControls(
    val canCompactContext: Boolean,
    val contextSources: List<io.github.mangi.eta.plugin.ContextSourceDescriptor>,
    val selectedContextSource: io.github.mangi.eta.plugin.ContextSourceDescriptor?,
    val onSelectContextSource: (io.github.mangi.eta.plugin.ContextSourceDescriptor?) -> Unit,
    val workflowDescriptors: List<io.github.mangi.eta.plugin.AgentWorkflowDescriptor>,
    val selectedWorkflowId: String?,
    val onSelectWorkflow: (String?) -> Unit,
    val agentPreset: io.github.mangi.eta.agent.model.AgentPresetProfile,
    val onSelectAgentPreset: (String) -> Unit,
    val enabledAgentControlIds: Set<String>,
    val onToggleAgentControl: (String, Boolean) -> Unit,
    val selectedComposerReferenceIds: Set<String>,
    val hasComposerReferences: Boolean,
    val onToggleComposerReference: (String, String, String) -> Unit,
    /** 仅新会话/空会话展示输入框上方的预设胶囊；选定或开始对话后收起，不再占位。 */
    val showAgentPresetChip: Boolean,
)

internal data class AgentChatInputBarActions(
    val onReasoningEffortChange: (ReasoningEffort) -> Unit,
    val onCompactContext: () -> Unit,
    val onSubmit: (String) -> Unit,
    val onInterruptAndSubmit: (String) -> Unit,
    val onSteerQueuedMessage: (String) -> Unit,
    val onGuideQueuedMessage: (String) -> Unit,
    val onQueueQueuedMessage: (String) -> Unit,
    val onRecallQueuedMessage: (String, String) -> Unit,
    val onRemoveQueuedMessage: (String) -> Unit,
    val onStop: () -> Unit,
    val onAttachImage: (String) -> Unit,
    val onRemoveImage: (String) -> Unit,
    val onAttachFiles: (List<String>) -> Unit,
    val onAttachFolder: (String) -> Unit,
    val onAttachFilePath: (String) -> Unit,
    val onInviteRole: (() -> Unit)?,
    val onRemoveFileReference: (String) -> Unit,
    val onCancelMessageEdit: () -> Unit,
    val onDictationActiveChange: (Boolean) -> Unit,
)

internal data class AgentChatInputBarAppearance(
    val leadingSlot: (@Composable () -> Unit)?,
    val trailingSlot: (@Composable () -> Unit)?,
    val glassBackdrop: Backdrop?,
    val placeholderOverride: String?,
    val modifier: Modifier,
)

/**
 * Agent 输入器始终保持同一空间结构，聚焦、输入和执行过程只改变状态，不搬动操作入口。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun AgentChatInputBar(
    conversationKey: String? = null,
    input: String,
    isCompacting: Boolean,
    contextUsage: AgentContextUsageUi,
    showContextUsage: Boolean,
    hasMessages: Boolean = showContextUsage,
    isStreaming: Boolean,
    reasoningEffort: ReasoningEffort,
    availableReasoningEfforts: List<ReasoningEffort>,
    pendingImages: List<PendingImageUi>,
    pendingFileReferences: List<PendingFileReferenceUi>,
    queuedMessages: List<QueuedMessageUi> = emptyList(),
    inputSyncVersion: Int = 0,
    focusInputOnSync: Boolean = true,
    isEditingMessage: Boolean,
    editHasLaterTurns: Boolean,
    preserveFollowingMessages: Boolean,
    onReasoningEffortChange: (ReasoningEffort) -> Unit,
    onCompactContext: () -> Unit,
    canCompactContext: Boolean,
    onSubmit: (String) -> Unit,
    onInterruptAndSubmit: (String) -> Unit = onSubmit,
    onSteerQueuedMessage: (String) -> Unit = {},
    onRecallQueuedMessage: (String, String) -> Unit = { _, _ -> },
    onRemoveQueuedMessage: (String) -> Unit = {},
    onStop: () -> Unit,
    onAttachImage: (String) -> Unit,
    onRemoveImage: (String) -> Unit,
    onAttachFiles: (List<String>) -> Unit,
    onAttachFolder: (String) -> Unit,
    onAttachFilePath: (String) -> Unit,
    onRemoveFileReference: (String) -> Unit,
    onCancelMessageEdit: () -> Unit,
    composerState: ComposerUiState = ComposerUiState(),
    composerCallbacks: ComposerCallbacks = ComposerCallbacks.Empty,
    onInputBarHeightChanged: ((Int) -> Unit)? = null,
    glassBackdrop: Backdrop? = null,
    placeholderOverride: String? = null,
    modifier: Modifier = Modifier,
) {
    val input = state.input
    val isCompacting = state.isCompacting
    val contextUsage = state.contextUsage
    val showContextUsage = state.showContextUsage
    val isStreaming = state.isStreaming
    val reasoningEffort = state.reasoningEffort
    val availableReasoningEfforts = state.availableReasoningEfforts
    val supportsFastMode = state.supportsFastMode
    val pendingImages = state.pendingImages
    val pendingFileReferences = state.pendingFileReferences
    val mentionCandidates = state.mentionCandidates
    val mentionController = state.mentionController
    val queuedMessages = state.queuedMessages
    val inputSyncVersion = state.inputSyncVersion
    val focusInputOnSync = state.focusInputOnSync
    val isEditingMessage = state.isEditingMessage
    val editHasLaterTurns = state.editHasLaterTurns
    val preserveFollowingMessages = state.preserveFollowingMessages
    val onReasoningEffortChange = actions.onReasoningEffortChange
    val onCompactContext = actions.onCompactContext
    val canCompactContext = controls.canCompactContext
    val contextSources = controls.contextSources
    val selectedContextSource = controls.selectedContextSource
    val onSelectContextSource = controls.onSelectContextSource
    val workflowDescriptors = controls.workflowDescriptors
    val selectedWorkflowId = controls.selectedWorkflowId
    val onSelectWorkflow = controls.onSelectWorkflow
    val agentPreset = controls.agentPreset
    val onSelectAgentPreset = controls.onSelectAgentPreset
    val enabledAgentControlIds = controls.enabledAgentControlIds
    val onToggleAgentControl = controls.onToggleAgentControl
    val selectedComposerReferenceIds = controls.selectedComposerReferenceIds
    val hasComposerReferences = controls.hasComposerReferences
    val onToggleComposerReference = controls.onToggleComposerReference
    val showAgentPresetChip = controls.showAgentPresetChip
    val onSubmit = actions.onSubmit
    val onInterruptAndSubmit = actions.onInterruptAndSubmit
    val onSteerQueuedMessage = actions.onSteerQueuedMessage
    val onGuideQueuedMessage = actions.onGuideQueuedMessage
    val onQueueQueuedMessage = actions.onQueueQueuedMessage
    val onRecallQueuedMessage = actions.onRecallQueuedMessage
    val onRemoveQueuedMessage = actions.onRemoveQueuedMessage
    val onStop = actions.onStop
    val onAttachImage = actions.onAttachImage
    val onRemoveImage = actions.onRemoveImage
    val onAttachFiles = actions.onAttachFiles
    val onAttachFolder = actions.onAttachFolder
    val onAttachFilePath = actions.onAttachFilePath
    val onInviteRole = actions.onInviteRole
    val leadingSlot = appearance.leadingSlot
    val trailingSlot = appearance.trailingSlot
    val onRemoveFileReference = actions.onRemoveFileReference
    val onCancelMessageEdit = actions.onCancelMessageEdit
    val onDictationActiveChange = actions.onDictationActiveChange
    val glassBackdrop = appearance.glassBackdrop
    val placeholderOverride = appearance.placeholderOverride
    val modifier = appearance.modifier

    val keyboard = LocalSoftwareKeyboardController.current
    val hapticFeedback = LocalHapticFeedback.current
    val focusRequester = remember { FocusRequester() }
    val textFieldState = rememberTextFieldState(initialText = input)
    val insertTextAtCursor: (String) -> Unit = { text ->
        if (text.isNotEmpty()) {
            textFieldState.edit {
                val range = selection
                replace(range.min, range.max, text)
                selection = TextRange(range.min + text.length)
            }
        }
    }
    val speechSettings by remember { SpeechSettingsRepository.settingsFlow() }.collectAsStateWithLifecycle(initialValue = null)
    val fastPrefs = remember { Prefs.localAgentPreferences() }
    var fastMode by remember(fastPrefs) {
        mutableStateOf(fastPrefs?.getBoolean(Prefs.Keys.AGENT_FAST_MODE, false) == true)
    }
    DisposableEffect(fastPrefs) {
        val targetPrefs = fastPrefs ?: return@DisposableEffect onDispose {}
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { changedPrefs, key ->
            if (key == Prefs.Keys.AGENT_FAST_MODE) {
                fastMode = changedPrefs?.getBoolean(Prefs.Keys.AGENT_FAST_MODE, false) == true
            }
        }
        targetPrefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { targetPrefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    val fastModeActive = supportsFastMode && fastMode
    val onFastModeChange: (Boolean) -> Unit = { enabled ->
        if (writeFastMode(fastPrefs, enabled)) fastMode = enabled
    }
    val recognitionEnabled = speechSettings?.recognitionEnabled == true
    val dictation = rememberSpeechInput(
        onHoldResult = { recognized ->
            val spoken = recognized.trim()
            if (spoken.isEmpty()) return@rememberSpeechInput
            val draft = textFieldState.text.toString()
            val toSubmit = if (draft.isBlank()) {
                spoken
            } else {
                textFieldState.edit {
                    val range = selection
                    replace(range.min, range.max, spoken)
                    selection = TextRange(range.min + spoken.length)
                }
                textFieldState.text.toString().trim()
            }
            textFieldState.clearText()
            onSubmit(toSubmit)
        },
        onResult = { recognized ->
            textFieldState.edit {
                val range = selection
                replace(range.min, range.max, recognized)
                selection = TextRange(range.min + recognized.length)
            }
        },
    )
    val dictationState by dictation.state.collectAsStateWithLifecycle()
    var holdCancelling by remember { mutableStateOf(false) }
    val isHoldingSpeech =
        dictationState.active && dictationState.holdToTalk &&
            dictationState.phase != io.github.mangi.eta.agent.voice.ui.EtaSpeechPhase.RECOGNIZING
    LaunchedEffect(isHoldingSpeech) {
        if (!isHoldingSpeech) holdCancelling = false
    }
    var syncedConversationKey by remember { mutableStateOf(conversationKey) }
    LaunchedEffect(conversationKey) {
        if (conversationKey != syncedConversationKey) {
            syncedConversationKey = conversationKey
            dictation.cancel()
            if (textFieldState.text.toString() != input) {
                textFieldState.setTextAndPlaceCursorAtEnd(input)
            }
        }
    }
    LaunchedEffect(isEditingMessage, recognitionEnabled) { dictation.cancel() }
    // 语音输入在场时让出输入框上方的状态胶囊；结束再恢复。
    LaunchedEffect(recognitionEnabled, dictationState.active) {
        onDictationActiveChange(recognitionEnabled && dictationState.active)
    }
    var wasEditingMessage by remember { mutableStateOf(isEditingMessage) }
    var syncedVersion by remember { mutableIntStateOf(inputSyncVersion) }
    // 直接读取草稿文本：流式执行期间继续输入时，按钮状态要立刻跟随输入刷新。
    val draftText = textFieldState.text.toString()
    val canSend = draftText.isNotBlank() ||
        pendingImages.isNotEmpty() ||
        pendingFileReferences.isNotEmpty() ||
        hasComposerReferences
    val mention = activeMention(textFieldState.text.toString(), textFieldState.selection.end)
    val insertMention: (ChatContextMention) -> Unit = { candidate ->
        mention?.let { active ->
            val replacement = if (candidate.kind == ChatMentionKind.TEXT) candidate.quote else ""
            textFieldState.edit {
                replace(active.start, active.start + 1 + active.query.length, replacement)
                selection = TextRange(active.start + replacement.length)
            }
            when (candidate.kind) {
                ChatMentionKind.TEXT -> Unit
                // 图片和文件走发送时的同一套附件通道，引用的是上下文里那一份，不再弹系统选择器。
                ChatMentionKind.IMAGE -> onAttachImage(candidate.payload)
                ChatMentionKind.FILE -> onAttachFilePath(candidate.payload)
            }
        }
    }
    val dismissMention: () -> Unit = {
        mention?.let { active ->
            textFieldState.edit {
                replace(active.start, active.start + 1 + active.query.length, "")
                selection = TextRange(active.start)
            }
        }
    }
    LaunchedEffect(mention?.query, mention != null) {
        mentionController?.query = if (mention == null) null else mention.query
    }
    SideEffect {
        mentionController?.insert = insertMention
        mentionController?.dismissInput = dismissMention
    }
    val matchedMentions = remember(mention?.query, mentionCandidates) {
        val query = mention?.query.orEmpty()
        if (query.isEmpty()) {
            mentionCandidates
        } else {
            mentionCandidates.filter {
                it.snippet.contains(query, ignoreCase = true) ||
                    it.author.contains(query, ignoreCase = true) ||
                    it.detail.contains(query, ignoreCase = true)
            }
        }
    }
    // 有控制器时由聊天主体在消息区域渲染完整面板，输入框这里不再撑出一层。
    val showMentions = mentionController == null && mention != null && matchedMentions.isNotEmpty()

    LaunchedEffect(isEditingMessage, inputSyncVersion) {
        // 编辑态与排队消息撤回由外部业务状态驱动；普通输入只保留在本地，避免每个字符把聊天舞台
        // 的消息流、滚动和 Markdown 一起带入重组。
        val versionChanged = inputSyncVersion != syncedVersion
        if (isEditingMessage || wasEditingMessage || versionChanged) {
            textFieldState.setTextAndPlaceCursorAtEnd(input)
        }
        if (isEditingMessage || (versionChanged && input.isNotEmpty() && focusInputOnSync)) {
            focusRequester.requestFocus()
            keyboard?.show()
        }
        wasEditingMessage = isEditingMessage
        syncedVersion = inputSyncVersion
    }

    ComposerTextFieldSyncEffect(
        textFieldState = textFieldState,
        composerState = composerState,
        callbacks = composerCallbacks,
    )

    Column(
        modifier = modifier
            .fillMaxWidth()
            .onSizeChanged { size ->
                onInputBarHeightChanged?.invoke(size.height)
            },
    ) {
        var contextMenuExpanded by remember { mutableStateOf(false) }
        var workflowMenuExpanded by remember { mutableStateOf(false) }
        val contextMenuAnchor = rememberGlassPopupAnchor()
        val workflowMenuAnchor = rememberGlassPopupAnchor()
        if (workflowDescriptors.isNotEmpty() || selectedWorkflowId != null) {
            Box(
                modifier = Modifier.padding(bottom = 6.dp).clickable { workflowMenuExpanded = true }
                    .glassPopupAnchor(anchor = workflowMenuAnchor, cornerRadius = 12.dp),
            ) {
                val selectedWorkflow = selectedWorkflowId?.let { selection ->
                    workflowDescriptors.singleOrNull { "${it.ownerId}/${it.workflowId}" == selection }
                        ?: workflowDescriptors.singleOrNull { it.workflowId == selection }
                }
                TopLayer {
                    GlassTransformPopup(
                        show = workflowMenuExpanded,
                        onDismissRequest = { workflowMenuExpanded = false },
                        anchor = workflowMenuAnchor,
                        backdrop = currentGlassOverlayBackdrop() ?: glassBackdrop,
                        sizing = GlassPopupSizing(maxWidth = 340.dp, safeMargin = 64.dp),
                        anchorContent = {
                            Text(selectedWorkflow?.let { "${it.ownerId}/${it.workflowId}" }
                                ?: selectedWorkflowId?.let { "Workflow inactive: $it" }
                                ?: "Workflow: Automatic (all active workflows)")
                        },
                    ) {
                        GlassPopupItem(text = "Automatic (all active workflows)", onClick = {
                            workflowMenuExpanded = false
                            onSelectWorkflow(null)
                        })
                        workflowDescriptors.forEach { descriptor ->
                            GlassPopupItem(
                                text = "${descriptor.ownerId}/${descriptor.workflowId}",
                                onClick = {
                                    workflowMenuExpanded = false
                                    onSelectWorkflow("${descriptor.ownerId}/${descriptor.workflowId}")
                                },
                            )
                        }
                        if (selectedWorkflowId != null && selectedWorkflow == null) {
                            GlassPopupItem(text = "Inactive: $selectedWorkflowId", onClick = { workflowMenuExpanded = false })
                        }
                    }
                }
            }
        }
        if (contextSources.isNotEmpty() || selectedContextSource != null) {
            Box(
                modifier = Modifier
                    .padding(bottom = 6.dp)
                    .clickable { contextMenuExpanded = true }
                    .glassPopupAnchor(anchor = contextMenuAnchor, cornerRadius = 12.dp),
            ) {
                TopLayer {
                    GlassTransformPopup(
                        show = contextMenuExpanded,
                        onDismissRequest = { contextMenuExpanded = false },
                        anchor = contextMenuAnchor,
                        backdrop = currentGlassOverlayBackdrop() ?: glassBackdrop,
                        sizing = GlassPopupSizing(maxWidth = 300.dp, safeMargin = 64.dp),
                        anchorContent = {
                            Text(selectedContextSource?.title ?: stringResource(R.string.chat_context_source))
                        },
                    ) {
                        GlassPopupItem(
                            text = stringResource(R.string.chat_context_source_none),
                            onClick = {
                                contextMenuExpanded = false
                                onSelectContextSource(null)
                            },
                        )
                        contextSources.forEach { source ->
                            GlassPopupItem(
                                text = source.title,
                                onClick = {
                                    contextMenuExpanded = false
                                    onSelectContextSource(source)
                                },
                            )
                        }
                    }
                }
            }
        }
        if (recognitionEnabled) SpeechInputFeedback(dictation, holdCancelling = holdCancelling)
        AnimatedVisibility(
            visible = queuedMessages.isNotEmpty(),
            enter = fadeIn(tween(160)) + expandVertically(
                animationSpec = spring(
                    dampingRatio = Spring.DampingRatioNoBouncy,
                    stiffness = Spring.StiffnessMediumLow,
                ),
                expandFrom = Alignment.Bottom,
            ),
            exit = fadeOut(tween(100)) + shrinkVertically(tween(150)),
        ) {
            AgentChatQueueStrip(
                queuedMessages = queuedMessages,
                isStreaming = isStreaming,
                onInterrupt = onSteerQueuedMessage,
                onGuide = onGuideQueuedMessage,
                onQueue = onQueueQueuedMessage,
                onEdit = { id -> onRecallQueuedMessage(id, textFieldState.text.toString()) },
                onRemove = onRemoveQueuedMessage,
                modifier = Modifier.padding(bottom = 8.dp),
            )
        }
        AnimatedVisibility(
            visible = pendingFileReferences.isNotEmpty(),
            enter = fadeIn(tween(180)) + expandVertically(
                animationSpec = spring(
                    dampingRatio = Spring.DampingRatioNoBouncy,
                    stiffness = Spring.StiffnessMediumLow,
                ),
                expandFrom = Alignment.Bottom,
            ),
            exit = fadeOut(tween(120)) + shrinkVertically(
                animationSpec = spring(
                    dampingRatio = Spring.DampingRatioNoBouncy,
                    stiffness = Spring.StiffnessMedium,
                ),
                shrinkTowards = Alignment.Bottom,
            ),
        ) {
            PendingFileReferenceStrip(
                references = pendingFileReferences,
                onRemoveReference = onRemoveFileReference,
                modifier = Modifier.padding(bottom = 8.dp),
            )
        }

        AnimatedVisibility(
            visible = pendingImages.isNotEmpty(),
            enter = fadeIn(tween(180)) + expandVertically(
                animationSpec = spring(
                    dampingRatio = Spring.DampingRatioNoBouncy,
                    stiffness = Spring.StiffnessMediumLow,
                ),
                expandFrom = Alignment.Bottom,
            ),
            exit = fadeOut(tween(120)) + shrinkVertically(
                animationSpec = spring(
                    dampingRatio = Spring.DampingRatioNoBouncy,
                    stiffness = Spring.StiffnessMedium,
                ),
                shrinkTowards = Alignment.Bottom,
            ),
        ) {
            PendingImageStrip(
                images = pendingImages,
                onRemoveImage = onRemoveImage,
                modifier = Modifier.padding(bottom = 8.dp),
            )
        }

        AnimatedVisibility(
            visible = isEditingMessage,
            enter = fadeIn(tween(160)),
            exit = fadeOut(tween(100)) + shrinkVertically(tween(140)),
        ) {
            Text(
                text = if (preserveFollowingMessages) {
                    stringResource(R.string.chat_edit_preserve_following)
                } else if (editHasLaterTurns) {
                    stringResource(R.string.chat_edit_replace_later)
                } else {
                    stringResource(R.string.chat_edit_replace_message)
                },
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                // 与输入框内正文同一起点（容器 10dp + 文本 8dp）。
                modifier = Modifier.padding(start = 18.dp, end = 18.dp, bottom = 8.dp),
            )
        }

        AnimatedVisibility(
            visible = showMentions,
            enter = fadeIn(tween(140)) + expandVertically(
                animationSpec = spring(
                    dampingRatio = Spring.DampingRatioNoBouncy,
                    stiffness = Spring.StiffnessMediumLow,
                ),
                expandFrom = Alignment.Bottom,
            ),
            exit = fadeOut(tween(100)) + shrinkVertically(tween(130), shrinkTowards = Alignment.Bottom),
        ) {
            ContextMentionPanel(
                mentions = matchedMentions,
                onSelect = insertMention,
                modifier = Modifier.padding(bottom = 8.dp),
            )
        }

        val isDark = MiuixTheme.colorScheme.surface.luminance() < 0.5f
        val inputBg = if (!isDark && MiuixTheme.colorScheme.surfaceContainer == MiuixTheme.colorScheme.surface) {
            Color(0xFFF5F6F8)
        } else {
            MiuixTheme.colorScheme.surfaceContainer
        }
        val defaultInputBorderColor = MiuixTheme.colorScheme.outline.copy(alpha = 0.5f)
        val inputBorderColor by animateColorAsState(
            targetValue = when {
                isHoldingSpeech && holdCancelling -> StatusError.copy(alpha = 0.45f)
                isHoldingSpeech -> MiuixTheme.colorScheme.primary.copy(alpha = 0.38f)
                else -> defaultInputBorderColor
            },
            animationSpec = tween(durationMillis = 180),
            label = "input_container_border",
        )
        val inputBorderWidth by animateDpAsState(
            targetValue = if (isHoldingSpeech) 1.dp else 0.5.dp,
            animationSpec = tween(durationMillis = 160),
            label = "input_container_border_width",
        )
        val inputShape = remember { GlassShape(24.dp) }
        var inputContainerTopPx by remember { mutableFloatStateOf(0f) }
        var inputContainerBottomPx by remember { mutableFloatStateOf(0f) }
        if (!isEditingMessage && showAgentPresetChip) {
            AgentPresetChip(
                preset = agentPreset,
                enabled = !isStreaming,
                glassBackdrop = glassBackdrop,
                onSelect = onSelectAgentPreset,
                modifier = Modifier.padding(start = 2.dp, bottom = 6.dp),
            )
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .onGloballyPositioned { coordinates ->
                    val bounds = coordinates.boundsInWindow()
                    inputContainerTopPx = bounds.top
                    inputContainerBottomPx = bounds.bottom
                },
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .glassPanel(
                        backdrop = glassBackdrop,
                        shape = inputShape,
                        style = GlassDefaults.style(isDark),
                        material = GlassMaterials.puredThinGlass(isDark),
                        stroke = GlassEdgeStrokes.forTheme(
                            isDark = isDark,
                            light = GlassEdgeStrokes.SmallLight,
                            dark = GlassEdgeStrokes.SmallDark,
                        ),
                        shadow = GlassShadows.Regular,
                        shading = false,
                        fallback = Modifier
                            .squircleSurface(
                                color = inputBg,
                                cornerRadius = 24.dp,
                            )
                            .squircleBorder(
                                width = inputBorderWidth,
                                color = inputBorderColor,
                                cornerRadius = 24.dp,
                            ),
                    )
                    .then(
                        if (isHoldingSpeech && glassBackdrop != null && isRuntimeShaderSupported()) {
                            Modifier.border(inputBorderWidth, inputBorderColor, inputShape)
                        } else {
                            Modifier
                        },
                    )
                    .padding(horizontal = 10.dp, vertical = 8.dp),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = 36.dp)
                        .padding(horizontal = 6.dp, vertical = 5.dp),
                    contentAlignment = Alignment.TopStart,
                ) {
                    // 占位文字与输入正文共用同一行高，首字输入时基线不跳动。
                    val inputTextStyle = MiuixTheme.textStyles.body1.copy(
                        lineHeight = 22.sp,
                        lineHeightStyle = EditorialLineHeightStyle,
                    )
                    val character = LocalRoleplayChat.current
                    if (textFieldState.text.isBlank()) {
                        val hintColor by animateColorAsState(
                            targetValue = when {
                                isHoldingSpeech && holdCancelling -> StatusError
                                isHoldingSpeech -> MiuixTheme.colorScheme.primary
                                else -> MiuixTheme.colorScheme.onSurfaceVariantSummary
                            },
                            animationSpec = tween(durationMillis = 150),
                            label = "input_hint_color",
                        )
                        Text(
                            text = when {
                                isHoldingSpeech && holdCancelling ->
                                    stringResource(R.string.speech_hold_release_to_cancel)
                                isHoldingSpeech -> stringResource(R.string.voice_release_to_send)
                                // 角色对话的占位文字跟随角色，避免“交给 Eta”打断沉浸感。
                                character != null && isStreaming ->
                                    stringResource(R.string.chat_character_typing, character.characterName)
                                character != null -> stringResource(R.string.chat_character_input_hint, character.characterName)
                                isStreaming -> stringResource(R.string.chat_eta_working)
                                !placeholderOverride.isNullOrBlank() -> placeholderOverride
                                hasMessages -> stringResource(R.string.chat_input_reply_hint)
                                else -> stringResource(R.string.chat_input_hint)
                            },
                            style = inputTextStyle,
                            color = hintColor,
                        )
                    }
                    val textScrollState = rememberScrollState()
                    var textLayoutResult by remember { mutableStateOf<TextLayoutResult?>(null) }
                    val composerInputTransformation = rememberComposerInputTransformation(
                        textFieldState = textFieldState,
                        tokens = composerState.inlineTokens,
                        armedTokenId = composerState.armedTokenId,
                        onSyncInlineTokens = composerCallbacks.onSyncInlineTokens,
                    )
                    val composerOutputTransformation = rememberComposerOutputTransformation(
                        tokens = composerState.inlineTokens,
                        armedTokenId = composerState.armedTokenId,
                    )
                    BasicTextField(
                        state = textFieldState,
                        modifier = Modifier
                            .fillMaxWidth()
                            .focusRequester(focusRequester)
                            .composerHardwareKeyHandler(
                                isPopupVisible = composerState.isPopupVisible,
                                isComposing = { textFieldState.composition != null },
                                callbacks = composerCallbacks,
                            )
                            .drawComposerInlineTokenPills(
                                textLayoutResultProvider = { textLayoutResult },
                                scrollState = textScrollState,
                                tokens = composerState.inlineTokens,
                                armedTokenId = composerState.armedTokenId,
                                primaryColor = MiuixTheme.colorScheme.primary,
                                isDark = isDark,
                            ),
                        inputTransformation = composerInputTransformation,
                        outputTransformation = composerOutputTransformation,
                        scrollState = textScrollState,
                        onTextLayout = { getResult -> textLayoutResult = getResult() },
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Default),
                        textStyle = inputTextStyle.copy(color = MiuixTheme.colorScheme.onSurface),
                        cursorBrush = SolidColor(MiuixTheme.colorScheme.primary),
                        lineLimits = TextFieldLineLimits.MultiLine(
                            minHeightInLines = 1,
                            maxHeightInLines = 6,
                        ),
                    )
                    ComposerGhostArgumentHint(
                        hint = composerState.ghostArgumentHint,
                        leadingCommandToken = composerState.claimedCommandToken,
                        textLayoutResult = textLayoutResult,
                        scrollState = textScrollState,
                        textStyle = inputTextStyle,
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    // 左侧工具栏在窄屏/多胶囊时横向滚动，避免挤压发送键变形成细条。
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .horizontalScroll(rememberScrollState()),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (isEditingMessage) {
                            IconButton(
                                onClick = onCancelMessageEdit,
                                minWidth = ChatInputActionSize,
                                minHeight = ChatInputActionSize,
                            ) {
                                Icon(
                                    painter = rememberSymbolPainter(MiuixIcons.Symbol.Close),
                                    contentDescription = stringResource(R.string.ui_cancel_edit_c698df),
                                    modifier = Modifier.size(ChatInputActionIconSize),
                                    tint = MiuixTheme.colorScheme.onSurface,
                                )
                            }
                        } else {
                            val triggerFromShortcut: (ComposerTriggerKind) -> Unit = { kind ->
                                focusRequester.requestFocus()
                                keyboard?.show()
                                composerCallbacks.onTriggerShortcut(kind)
                            }
                            AgentAttachmentPickerButton(
                                glassBackdrop = glassBackdrop,
                                inputContainerTopPx = inputContainerTopPx,
                                inputContainerBottomPx = inputContainerBottomPx,
                                onAttachImage = onAttachImage,
                                onAttachFiles = onAttachFiles,
                                onAttachFolder = onAttachFolder,
                                onAttachFilePath = onAttachFilePath,
                                onTriggerReference = { triggerFromShortcut(ComposerTriggerKind.AT) },
                                onTriggerCommand = { triggerFromShortcut(ComposerTriggerKind.SLASH) },
                            )

                            Spacer(modifier = Modifier.width(2.dp))

                            if (availableReasoningEfforts.isNotEmpty() || supportsFastMode) {
                                ThinkingEffortChip(
                                    effort = reasoningEffort,
                                    options = availableReasoningEfforts,
                                    enabled = !isStreaming,
                                    glassBackdrop = glassBackdrop,
                                    inputContainerTopPx = inputContainerTopPx,
                                    inputContainerBottomPx = inputContainerBottomPx,
                                    onEffortChange = onReasoningEffortChange,
                                    supportsFastMode = supportsFastMode,
                                    fastMode = fastModeActive,
                                    onFastModeChange = onFastModeChange,
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                            }

                            AgentApprovalShield(
                                glassBackdrop = glassBackdrop,
                                inputContainerTopPx = inputContainerTopPx,
                                inputContainerBottomPx = inputContainerBottomPx,
                            )
                        }

                        if (leadingSlot != null) {
                            leadingSlot()
                        }
                    }

                        if (trailingSlot != null) {
                            trailingSlot()
                            Spacer(modifier = Modifier.width(2.dp))
                        }

                        if (showContextUsage && contextUsage.contextTokens != null) {
                            AgentContextUsageButton(
                                usage = contextUsage,
                                onCompact = onCompactContext,
                                canCompact = canCompactContext && !isStreaming,
                            )
                            Spacer(modifier = Modifier.width(2.dp))
                        }

                        if (recognitionEnabled) {
                            SpeechDictationButton(
                                controller = dictation,
                                enabled = !isCompacting,
                                holdCancelling = holdCancelling,
                                onHoldCancellingChange = { holdCancelling = it },
                            )
                            Spacer(modifier = Modifier.width(2.dp))
                        }

                        // 运行中只要有草稿就显示发送键：普通点击按发送模式排队/引导，长按立即打断并发送。
                        val showStreamingSend = isStreaming && canSend
                        val submitCurrentDraft: (Boolean) -> Unit = { interrupt ->
                            if (canSend) {
                                dictation.cancel()
                                if (composerState.isPopupVisible) {
                                    composerCallbacks.onDismissPopup()
                                }
                                val submittedText = textFieldState.text.toString()
                                textFieldState.clearText()
                                if (interrupt) {
                                    onInterruptAndSubmit(submittedText)
                                } else {
                                    onSubmit(submittedText)
                                }
                            }
                        }

                        AnimatedVisibility(
                            visible = showStreamingSend,
                            enter = fadeIn(tween(140)) + scaleIn(tween(160), initialScale = 0.78f) + expandHorizontally(tween(160)),
                            exit = fadeOut(tween(100)) + scaleOut(tween(120), targetScale = 0.78f) + shrinkHorizontally(tween(140)),
                        ) {
                            IconButton(
                                onClick = onStop,
                                minWidth = ChatInputActionSize,
                                minHeight = ChatInputActionSize,
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(SendButtonVisualSize)
                                        .clip(CircleShape)
                                        .background(MiuixTheme.colorScheme.surfaceContainerHigh),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(
                                        painter = rememberSymbolPainter(MiuixIcons.Symbol.Close),
                                        contentDescription = stringResource(R.string.chat_stop),
                                        modifier = Modifier.size(StopIconSize),
                                        tint = MiuixTheme.colorScheme.onSurface,
                                    )
                                }
                            }
                        }

                        val showPrimaryStop = isStreaming && !showStreamingSend
                        val sendCircleSize = 32.dp
                        val ink = MiuixTheme.colorScheme.onSurface.copy(alpha = 1f)
                        val sendButtonColor by animateColorAsState(
                            targetValue = when {
                                showPrimaryStop -> MiuixTheme.colorScheme.onSurface
                                canSend -> MiuixTheme.colorScheme.primary
                                else -> ink.copy(alpha = if (isDark) 0.08f else 0.06f)
                            },
                            animationSpec = tween(durationMillis = 160),
                            label = "send_button_color",
                        )
                        Box(
                            modifier = Modifier
                                .size(36.dp)
                                .clip(CircleShape)
                                .combinedClickable(
                                    enabled = isStreaming || canSend,
                                    onClick = {
                                        if (showPrimaryStop) {
                                            onStop()
                                        } else {
                                            submitCurrentDraft(false)
                                        }
                                    },
                                    onLongClick = if (showStreamingSend) {
                                        {
                                            hapticFeedback.performHapticFeedback(HapticFeedbackType.LongPress)
                                            submitCurrentDraft(true)
                                        }
                                    } else {
                                        null
                                    },
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(sendCircleSize)
                                    .clip(CircleShape)
                                    .background(sendButtonColor),
                                contentAlignment = Alignment.Center,
                            ) {
                                AnimatedContent(
                                    targetState = showPrimaryStop,
                                    transitionSpec = {
                                        (fadeIn(tween(130)) + scaleIn(tween(160), initialScale = 0.72f))
                                            .togetherWith(
                                                fadeOut(tween(90)) +
                                                    scaleOut(tween(110), targetScale = 0.72f)
                                            )
                                    },
                                    label = "send_stop_icon",
                                ) { stopIcon ->
                                    Icon(
                                        painter = rememberSymbolPainter(
                                            if (stopIcon) {
                                                MiuixIcons.Symbol.Close
                                            } else {
                                                MiuixIcons.Symbol.Send
                                            },
                                        ),
                                        contentDescription = when {
                                            stopIcon -> stringResource(R.string.chat_stop)
                                            isEditingMessage && preserveFollowingMessages -> stringResource(R.string.chat_save_message)
                                            else -> stringResource(R.string.chat_send)
                                        },
                                        modifier = Modifier.size(if (stopIcon) 12.dp else 17.dp),
                                        tint = when {
                                            stopIcon -> MiuixTheme.colorScheme.surface
                                            canSend -> MiuixTheme.colorScheme.onPrimary
                                            else -> ink.copy(alpha = if (isDark) 0.28f else 0.24f)
                                        },
                                    )
                                }
                            }
                        }
                }
            }
        }
    }

}

/** @ 引用候选面板：紧凑列出最近消息，点一行就把原文引用插入光标处。 */
@Composable
private fun ContextMentionPanel(
    mentions: List<ChatContextMention>,
    onSelect: (ChatContextMention) -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(18.dp)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(max = MentionPanelMaxHeight.dp)
            .clip(shape)
            .background(MiuixTheme.colorScheme.surfaceContainer)
            .border(0.5.dp, MiuixTheme.colorScheme.outline.copy(alpha = 0.45f), shape)
            .verticalScroll(rememberScrollState())
            .padding(vertical = 4.dp),
    ) {
        Text(
            text = stringResource(R.string.chat_mention_title),
            style = MiuixTheme.textStyles.footnote1,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            modifier = Modifier.padding(start = 14.dp, end = 14.dp, top = 6.dp, bottom = 4.dp),
        )
        mentions.forEach { mention ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onSelect(mention) }
                    .padding(horizontal = 14.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = mention.author,
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.primary,
                    maxLines = 1,
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = mention.snippet,
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/**
 * 输入框内的 Agent 预设胶囊：常驻在聊天框顶部，随手可见可切换。
 * 点击后沿用 Miuix GlassTransformPopup 的锚点形变弹层，选中或点外部收起。
 */
@Composable
private fun AgentPresetChip(
    preset: AgentPresetProfile,
    enabled: Boolean,
    glassBackdrop: Backdrop?,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    var showPopup by remember { mutableStateOf(false) }
    var measuredPopupHeightPx by remember { mutableFloatStateOf(0f) }
    val popupAnchor = rememberGlassPopupAnchor()
    val interactionSource = remember { MutableInteractionSource() }
    LaunchedEffect(enabled) { if (!enabled) showPopup = false }
    // 面板从输入框上方胶囊向上展开：底边对齐胶囊底边，只占用原胶囊一格高度（同状态胶囊的 Miuix 锚点形变）。
    val density = LocalDensity.current
    val presetAnchorHeight = 30.dp
    val presetAnchorHeightPx = with(density) { presetAnchorHeight.toPx() }
    val effectiveHeightPx = if (measuredPopupHeightPx > 0f) measuredPopupHeightPx else with(density) { 156.dp.toPx() }
    val aboveGap = with(density) { -((effectiveHeightPx - presetAnchorHeightPx) / density.density).dp }
    val colors = MiuixTheme.colorScheme
    val isDark = colors.surface.luminance() < 0.5f
    val contentColor = colors.primary
    val bgColor = colors.primary.copy(alpha = if (isDark) 0.20f else 0.12f)
    val borderColor = colors.primary.copy(alpha = if (isDark) 0.34f else 0.24f)
    val accessibilityLabel = "Agent 预设：${preset.name}"
    val chipContent: @Composable () -> Unit = {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = Icons.Rounded.AutoAwesome,
                contentDescription = null,
                modifier = Modifier.size(14.5.dp),
                tint = contentColor,
            )
            Spacer(modifier = Modifier.width(5.dp))
            Text(
                text = preset.name,
                style = MiuixTheme.textStyles.footnote1.copy(
                    fontSize = 12.5.sp,
                    lineHeight = 16.sp,
                    fontWeight = FontWeight.Medium,
                ),
                color = contentColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(modifier = Modifier.width(2.dp))
            Icon(
                imageVector = Icons.Rounded.ExpandMore,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = contentColor,
            )
        }
    }
    Box(modifier = modifier) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .glassPopupAnchor(anchor = popupAnchor, cornerRadius = 15.dp)
                .heightIn(min = 30.dp)
                .clip(CircleShape)
                .background(bgColor, CircleShape)
                .border(0.5.dp, borderColor, CircleShape)
                .glassPress(interactionSource, enabled = enabled)
                .clickable(
                    interactionSource = interactionSource,
                    indication = null,
                    enabled = enabled,
                    role = Role.Button,
                    onClick = { showPopup = true },
                )
                .semantics { contentDescription = accessibilityLabel }
                .padding(horizontal = 10.dp, vertical = 5.dp),
        ) {
            chipContent()
        }
        val overlayBackdrop = currentGlassOverlayBackdrop() ?: glassBackdrop
        if (overlayBackdrop != null) {
            TopLayer {
                GlassTransformPopup(
                    show = showPopup && enabled,
                    onDismissRequest = { showPopup = false },
                    anchor = popupAnchor,
                    backdrop = overlayBackdrop,
                    gap = aboveGap,
                    sizing = GlassPopupSizing(
                        minWidth = 240.dp,
                        maxWidth = 320.dp,
                        maxHeight = 320.dp,
                    ),
                    onMeasured = { measuredPopupHeightPx = it.height },
                    anchorContent = { chipContent() },
                ) {
                    val surfaceRevision by (EtaKernel.pluginHost()?.surfaceRevision ?: flowOf(0L))
                        .collectAsStateWithLifecycle(initialValue = 0L)
                    val sidecarPresetRevision by EtaSidecarManager.presetRevision.collectAsStateWithLifecycle(initialValue = 0L)
                    val presets = remember(surfaceRevision, sidecarPresetRevision) { AgentPresetCatalog.all() }
                    // GlassPopupSurface 外层已经带滚动容器，这里不能再套 verticalScroll：
                    // 嵌套滚动会收到无限高度约束并在打开 Agent 预设弹层时直接崩溃。
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 4.dp, vertical = 4.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        presets.forEach { item ->
                            val selected = item.id == preset.id
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(
                                        if (selected) MiuixTheme.colorScheme.primary.copy(alpha = 0.10f)
                                        else Color.Transparent,
                                    )
                                    .clickable(role = Role.Button) {
                                        showPopup = false
                                        onSelect(item.id)
                                    }
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Text(
                                        text = item.name,
                                        style = MiuixTheme.textStyles.body1,
                                        color = if (selected) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onSurface,
                                        fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
                                        modifier = Modifier.weight(1f),
                                    )
                                    if (selected) {
                                        Icon(
                                            imageVector = Icons.Rounded.Check,
                                            contentDescription = null,
                                            tint = MiuixTheme.colorScheme.primary,
                                            modifier = Modifier.size(18.dp),
                                        )
                                    }
                                }
                                if (item.description.isNotBlank()) {
                                    Text(
                                        text = item.description,
                                        style = MiuixTheme.textStyles.footnote1,
                                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * 思考强度胶囊：仅含开关两态时单击直接切换，支持多档强度时展开菜单并在胶囊上直接标明英文档位。
 */
@Composable
private fun ThinkingEffortChip(
    effort: ReasoningEffort,
    options: List<ReasoningEffort>,
    enabled: Boolean,
    glassBackdrop: Backdrop?,
    inputContainerTopPx: Float,
    inputContainerBottomPx: Float,
    onEffortChange: (ReasoningEffort) -> Unit,
    supportsFastMode: Boolean = false,
    fastMode: Boolean = false,
    onFastModeChange: (Boolean) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    var showPopup by remember { mutableStateOf(false) }
    var chipTopPx by remember { mutableFloatStateOf(0f) }
    var chipBottomPx by remember { mutableFloatStateOf(0f) }
    var measuredPopupHeightPx by remember { mutableFloatStateOf(0f) }
    val fastActive = supportsFastMode && fastMode
    val active = effort != ReasoningEffort.OFF || fastActive
    val interactive = enabled && (options.size > 1 || supportsFastMode)
    val binaryToggleTarget = remember(options, effort, supportsFastMode) {
        if (!supportsFastMode && options.size == 2 && ReasoningEffort.OFF in options) {
            options.firstOrNull { it != effort }
        } else {
            null
        }
    }
    val popupAnchor = rememberGlassPopupAnchor()
    val haptic = LocalHapticFeedback.current
    LaunchedEffect(interactive) {
        if (!interactive) showPopup = false
    }

    val colors = MiuixTheme.colorScheme
    val isDark = colors.surface.luminance() < 0.5f
    val ink = colors.onSurface.copy(alpha = 1f)
    val contentColor by animateColorAsState(
        targetValue = if (active) {
            colors.primary
        } else {
            ink.copy(alpha = if (isDark) 0.58f else 0.54f)
        },
        animationSpec = tween(durationMillis = 160),
        label = "thinking_content",
    )
    val bgColor by animateColorAsState(
        targetValue = if (active) {
            colors.primary.copy(alpha = if (isDark) 0.18f else 0.10f)
        } else {
            ink.copy(alpha = if (isDark) 0.06f else 0.038f)
        },
        animationSpec = tween(durationMillis = 160),
        label = "thinking_bg",
    )
    val borderColor by animateColorAsState(
        targetValue = if (active) {
            colors.primary.copy(alpha = if (isDark) 0.30f else 0.22f)
        } else {
            ink.copy(alpha = if (isDark) 0.10f else 0.065f)
        },
        animationSpec = tween(durationMillis = 160),
        label = "thinking_border",
    )

    val effortLabel = reasoningEffortLabel(effort)
    val chipLabel = when (effort) {
        ReasoningEffort.OFF -> stringResource(R.string.reasoning_chip_off)
        ReasoningEffort.DEFAULT -> stringResource(R.string.reasoning_chip_default)
        else -> effortLabel
    }
    val fastBadge = stringResource(R.string.chat_fast_mode_badge)
    val displayLabel = if (fastActive) "$chipLabel · $fastBadge" else chipLabel
    val accessibilityLabel = stringResource(R.string.chat_reasoning_effort, effortLabel) +
        if (fastActive) " · $fastBadge" else ""
    val interactionSource = remember { MutableInteractionSource() }
    val useTransformPopup = binaryToggleTarget == null
    val popupLayout = rememberInputBarPopupLayout(
        inputContainerTopPx = inputContainerTopPx,
        inputContainerBottomPx = inputContainerBottomPx,
        anchorTopPx = chipTopPx,
        anchorBottomPx = chipBottomPx,
        measuredHeightPx = measuredPopupHeightPx,
    )
    val chipContent: @Composable () -> Unit = {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = ImageVector.vectorResource(R.drawable.ic_atom),
                contentDescription = null,
                modifier = Modifier.size(14.5.dp),
                tint = contentColor,
            )
            Spacer(modifier = Modifier.width(5.dp))
            Text(
                text = displayLabel,
                style = MiuixTheme.textStyles.footnote1.copy(
                    fontSize = 12.5.sp,
                    lineHeight = 16.sp,
                    fontWeight = FontWeight.Medium,
                ),
                color = contentColor,
                maxLines = 1,
            )
        }
    }

    Box(modifier = modifier) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .then(
                    if (useTransformPopup) {
                        Modifier
                            .glassPopupAnchor(
                                anchor = popupAnchor,
                                cornerRadius = 15.dp,
                            )
                            .onGloballyPositioned {
                                val bounds = it.boundsInWindow()
                                chipTopPx = bounds.top
                                chipBottomPx = bounds.bottom
                            }
                    } else {
                        Modifier
                    },
                )
                .heightIn(min = 30.dp)
                .clip(CircleShape)
                .background(bgColor, CircleShape)
                .border(0.5.dp, borderColor, CircleShape)
                .glassPress(interactionSource, enabled = interactive)
                .clickable(
                    interactionSource = interactionSource,
                    indication = null,
                    enabled = interactive,
                    role = Role.Button,
                    onClick = {
                        if (binaryToggleTarget != null) {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onEffortChange(binaryToggleTarget)
                        } else {
                            showPopup = true
                        }
                    },
                )
                .semantics {
                    contentDescription = accessibilityLabel
                }
                .padding(horizontal = 10.dp, vertical = 5.dp),
        ) {
            chipContent()
        }
        if (binaryToggleTarget == null) {
            val overlayBackdrop = currentGlassOverlayBackdrop() ?: glassBackdrop
            TopLayer {
                GlassTransformPopup(
                    show = showPopup && interactive,
                    onDismissRequest = { showPopup = false },
                    anchor = popupAnchor,
                    backdrop = overlayBackdrop,
                    gap = popupLayout.gap,
                    sizing = GlassPopupSizing(
                        minWidth = 300.dp,
                        maxWidth = 324.dp,
                        maxHeight = popupLayout.maxHeight,
                    ),
                    onMeasured = { measuredPopupHeightPx = it.height },
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 12.dp),
                    anchorContent = {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .heightIn(min = 30.dp)
                                .clip(CircleShape)
                                .background(bgColor, CircleShape)
                                .border(0.5.dp, borderColor, CircleShape)
                                .padding(horizontal = 10.dp, vertical = 5.dp),
                        ) {
                            chipContent()
                        }
                    },
                ) {
                    ThinkingEffortSliderContent(
                        effort = effort,
                        options = options,
                        onEffortChange = onEffortChange,
                        supportsFastMode = supportsFastMode,
                        fastMode = fastMode,
                        onFastModeChange = onFastModeChange,
                    )
                }
            }
        }
    }
}

/**
 * 思考强度线性滑层内容：标题、当前档位说明和离散档位滑杆。
 * 外层沿用 [ThinkingEffortChip] 的 GlassTransformPopup，跟随思考胶囊做原生锚点形变展开/收起。
 */
@Composable
private fun ThinkingEffortSliderContent(
    effort: ReasoningEffort,
    options: List<ReasoningEffort>,
    onEffortChange: (ReasoningEffort) -> Unit,
    supportsFastMode: Boolean,
    fastMode: Boolean,
    onFastModeChange: (Boolean) -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val selectedIndex = options.indexOf(effort).coerceIn(0, (options.size - 1).coerceAtLeast(0))
    val selected = options.getOrNull(selectedIndex) ?: effort
    var sliderValue by remember(options) { mutableFloatStateOf(selectedIndex.toFloat()) }
    LaunchedEffect(effort, options) {
        val index = options.indexOf(effort)
        if (index >= 0) sliderValue = index.toFloat()
    }
    val maxOption = options.lastOrNull()
    var wasAtMax by remember(options) {
        mutableStateOf(options.size > 1 && selected == maxOption)
    }
    var burstTrigger by remember { mutableIntStateOf(0) }
    LaunchedEffect(selected, options) {
        val atMax = options.size > 1 && selected == maxOption
        if (atMax && !wasAtMax) burstTrigger += 1
        wasAtMax = atMax
    }
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = stringResource(
                if (options.isNotEmpty()) R.string.reasoning_effort_popup_title else R.string.chat_fast_mode_title,
            ),
            style = MiuixTheme.textStyles.title4.copy(fontWeight = FontWeight.SemiBold),
            color = colors.onSurface,
            textAlign = TextAlign.Center,
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 10.dp),
        )
        if (options.isNotEmpty()) {
            Box(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(20.dp))
                        .background(colors.surfaceContainerHigh)
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                ) {
                    Text(
                        text = reasoningEffortLabel(selected),
                        style = MiuixTheme.textStyles.title3.copy(fontWeight = FontWeight.SemiBold),
                        color = colors.onSurface,
                    )
                    Spacer(modifier = Modifier.height(3.dp))
                    Text(
                        text = reasoningEffortDescription(selected),
                        style = MiuixTheme.textStyles.footnote1,
                        color = colors.onSurfaceVariantSummary,
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    if (options.size > 1) {
                        Slider(
                            value = sliderValue,
                            onValueChange = { raw ->
                                val index = raw.roundToInt().coerceIn(options.indices)
                                sliderValue = index.toFloat()
                                val picked = options[index]
                                if (picked != effort) onEffortChange(picked)
                            },
                            modifier = Modifier.fillMaxWidth(),
                            valueRange = 0f..options.lastIndex.toFloat(),
                            steps = (options.size - 2).coerceAtLeast(0),
                            showKeyPoints = true,
                            keyPoints = options.indices.map { it.toFloat() },
                            magnetThreshold = 0.08f,
                            hapticEffect = SliderDefaults.SliderHapticEffect.Step,
                        )
                    }
                }
                if (burstTrigger > 0) {
                    UltraParticleBurst(
                        trigger = burstTrigger,
                        accent = colors.primary,
                        modifier = Modifier.matchParentSize(),
                    )
                }
            }
        }
        if (supportsFastMode) {
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(20.dp))
                    .background(colors.surfaceContainerHigh)
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.chat_fast_mode_title),
                        style = MiuixTheme.textStyles.title3.copy(fontWeight = FontWeight.SemiBold),
                        color = colors.onSurface,
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = stringResource(R.string.chat_fast_mode_hint),
                        style = MiuixTheme.textStyles.footnote1,
                        color = colors.onSurfaceVariantSummary,
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                EtaSwitch(
                    checked = fastMode,
                    onCheckedChange = onFastModeChange,
                )
            }
        }
    }
}

private data class UltraParticle(
    val angleDeg: Float,
    val distanceDp: Float,
    val sizeDp: Float,
    val trailDp: Float,
    val delay: Float,
    val cyan: Boolean,
)

private val UltraParticles = listOf(
    UltraParticle(angleDeg = -148f, distanceDp = 82f, sizeDp = 4.6f, trailDp = 26f, delay = 0.02f, cyan = true),
    UltraParticle(angleDeg = -112f, distanceDp = 64f, sizeDp = 3.4f, trailDp = 20f, delay = 0.08f, cyan = false),
    UltraParticle(angleDeg = -76f, distanceDp = 92f, sizeDp = 4.0f, trailDp = 30f, delay = 0.00f, cyan = true),
    UltraParticle(angleDeg = -38f, distanceDp = 70f, sizeDp = 3.2f, trailDp = 22f, delay = 0.10f, cyan = false),
    UltraParticle(angleDeg = -8f, distanceDp = 58f, sizeDp = 3.8f, trailDp = 18f, delay = 0.06f, cyan = true),
    UltraParticle(angleDeg = -164f, distanceDp = 54f, sizeDp = 2.8f, trailDp = 16f, delay = 0.14f, cyan = false),
    UltraParticle(angleDeg = -132f, distanceDp = 44f, sizeDp = 2.4f, trailDp = 14f, delay = 0.18f, cyan = true),
    UltraParticle(angleDeg = -54f, distanceDp = 48f, sizeDp = 2.6f, trailDp = 15f, delay = 0.16f, cyan = true),
)

/**
 * 思考强度拉到最高档时的一次性「核心迸发科技粒子」动画，致敬《纳米核心》开场意象。
 * 只在到达最高档的那一下播放约 1.1 秒，不做常驻循环，避免打扰操作和额外耗电。
 * 核心定位在滑杆右端圆点处，粒子向外放射并逐帧衰减。
 */
@Composable
private fun UltraParticleBurst(
    trigger: Int,
    accent: Color,
    modifier: Modifier = Modifier,
) {
    val progress = remember { Animatable(1f) }
    LaunchedEffect(trigger) {
        progress.snapTo(0f)
        progress.animateTo(
            targetValue = 1f,
            animationSpec = tween(
                durationMillis = 1150,
                easing = LinearOutSlowInEasing,
            ),
        )
    }
    val cyan = Color(0xFF45D6FF)
    Canvas(modifier = modifier) {
        val p = progress.value
        if (p >= 1f) return@Canvas
        val fade = (1f - p).coerceIn(0f, 1f)
        val core = Offset(
            x = size.width - 26.dp.toPx(),
            y = size.height - 28.dp.toPx(),
        )
        val flash = (1f - p / 0.32f).coerceIn(0f, 1f)

        // 核心光晕：蓝青径向渐变，随进度扩散但很快衰减。
        val glowRadius = 22.dp.toPx() + 46.dp.toPx() * p
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(
                    cyan.copy(alpha = 0.58f * fade),
                    accent.copy(alpha = 0.24f * fade),
                    Color.Transparent,
                ),
                center = core,
                radius = glowRadius,
            ),
            radius = glowRadius,
            center = core,
        )

        // 两圈扩散能量环，填充与描边交替，保持克制不遮挡文字。
        val ringRadius = 9.dp.toPx() + 58.dp.toPx() * p
        drawCircle(
            color = cyan.copy(alpha = 0.42f * fade),
            radius = ringRadius,
            center = core,
            style = Stroke(width = (1.8f * fade + 0.4f).dp.toPx()),
        )
        val outerRing = 5.dp.toPx() + 78.dp.toPx() * p
        drawCircle(
            color = accent.copy(alpha = 0.24f * fade),
            radius = outerRing,
            center = core,
            style = Stroke(width = 1.dp.toPx()),
        )

        // 两段旋转弧线，带一点机械/能量核心的科技感。
        val arcRadius = 16.dp.toPx() + 44.dp.toPx() * p
        val arcTopLeft = Offset(core.x - arcRadius, core.y - arcRadius)
        val arcSize = Size(arcRadius * 2f, arcRadius * 2f)
        drawArc(
            color = cyan.copy(alpha = 0.52f * fade),
            startAngle = -150f + 110f * p,
            sweepAngle = 62f,
            useCenter = false,
            topLeft = arcTopLeft,
            size = arcSize,
            style = Stroke(width = 1.6.dp.toPx(), cap = StrokeCap.Round),
        )
        drawArc(
            color = accent.copy(alpha = 0.38f * fade),
            startAngle = 30f + 80f * p,
            sweepAngle = 46f,
            useCenter = false,
            topLeft = arcTopLeft,
            size = arcSize,
            style = Stroke(width = 1.2.dp.toPx(), cap = StrokeCap.Round),
        )

        // 核心本体：亮白核心 + 蓝青光点，起手瞬间略微放大。
        drawCircle(
            color = Color(0xFFC4F5FF).copy(alpha = (0.35f + 0.65f * flash) * (0.4f + 0.6f * fade)),
            radius = 6.2.dp.toPx() * (1f + 0.28f * flash),
            center = core,
        )
        drawCircle(
            color = Color.White.copy(alpha = 0.92f * fade),
            radius = 2.8.dp.toPx() * (1f + 0.18f * flash),
            center = core,
        )

        // 科技粒子：从核心向外飞散，带短拖尾、空心环和亮度衰减。
        UltraParticles.forEach { particle ->
            val local = ((p - particle.delay) / (1f - particle.delay)).coerceIn(0f, 1f)
            if (local <= 0f) return@forEach
            val eased = 1f - (1f - local) * (1f - local)
            val angle = particle.angleDeg * PI.toFloat() / 180f
            val direction = Offset(cos(angle), sin(angle))
            val distance = particle.distanceDp.dp.toPx() * eased
            val position = core + direction * distance
            val alpha = (1f - local * local).coerceIn(0f, 1f)
            val color = if (particle.cyan) cyan else accent
            val tail = particle.trailDp.dp.toPx() * (0.35f + 0.65f * eased)
            drawLine(
                color = color.copy(alpha = alpha * 0.72f),
                start = position - direction * tail,
                end = position,
                strokeWidth = (particle.sizeDp * 0.46f).dp.toPx(),
                cap = StrokeCap.Round,
            )
            drawCircle(
                color = color.copy(alpha = alpha),
                radius = particle.sizeDp.dp.toPx() * 0.62f,
                center = position,
                style = Stroke(width = 1.dp.toPx()),
            )
            drawCircle(
                color = Color.White.copy(alpha = alpha * 0.88f),
                radius = particle.sizeDp.dp.toPx() * 0.28f,
                center = position,
            )
        }
    }
}

/**
 * 审批档位入口：与「思考强度」同款的紧凑胶囊，图标按档配色（自动=绿、询问=蓝、完全访问=红），
 * 旁边带两字中文状态，解决单独一个盾牌图标看不出当前档位、位置也不够自然的问题。
 */
@Composable
private fun AgentApprovalShield(
    glassBackdrop: Backdrop?,
    inputContainerTopPx: Float,
    inputContainerBottomPx: Float,
    modifier: Modifier = Modifier,
) {
    val prefs = remember { Prefs.localAgentPreferences() }
    var mode by remember(prefs) { mutableStateOf(Prefs.agentApprovalMode(prefs)) }
    var showPopup by remember { mutableStateOf(false) }
    var anchorTopPx by remember { mutableFloatStateOf(0f) }
    var anchorBottomPx by remember { mutableFloatStateOf(0f) }
    var measuredPopupHeightPx by remember { mutableFloatStateOf(0f) }
    DisposableEffect(prefs) {
        val targetPrefs = prefs ?: return@DisposableEffect onDispose {}
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { changedPrefs, key ->
            if (key == Prefs.Keys.AGENT_APPROVAL_MODE) mode = Prefs.agentApprovalMode(changedPrefs)
        }
        targetPrefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { targetPrefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    val colors = MiuixTheme.colorScheme
    val isDark = colors.surface.luminance() < 0.5f
    val accent by animateColorAsState(
        targetValue = mode.shieldTint(),
        animationSpec = tween(durationMillis = 160),
        label = "approval_accent",
    )
    val bgColor by animateColorAsState(
        targetValue = accent.copy(alpha = if (isDark) 0.18f else 0.10f),
        animationSpec = tween(durationMillis = 160),
        label = "approval_bg",
    )
    val borderColor by animateColorAsState(
        targetValue = accent.copy(alpha = if (isDark) 0.32f else 0.24f),
        animationSpec = tween(durationMillis = 160),
        label = "approval_border",
    )
    val popupLayout = rememberInputBarPopupLayout(
        inputContainerTopPx = inputContainerTopPx,
        inputContainerBottomPx = inputContainerBottomPx,
        anchorTopPx = anchorTopPx,
        anchorBottomPx = anchorBottomPx,
        measuredHeightPx = measuredPopupHeightPx,
    )
    val popupAnchor = rememberGlassPopupAnchor()
    val interactionSource = remember { MutableInteractionSource() }
    val shieldLabel = stringResource(R.string.agent_approval_shield, mode.label())
    val shortLabel = stringResource(mode.shortLabelRes())
    val labelColor = colors.onSurface.copy(alpha = 0.92f)
    val chipContent: @Composable () -> Unit = {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = Icons.Rounded.Shield,
                contentDescription = null,
                modifier = Modifier.size(14.5.dp),
                tint = accent,
            )
            Spacer(modifier = Modifier.width(5.dp))
            Text(
                text = shortLabel,
                style = MiuixTheme.textStyles.footnote1.copy(
                    fontSize = 12.5.sp,
                    lineHeight = 16.sp,
                    fontWeight = FontWeight.Medium,
                ),
                color = labelColor,
                maxLines = 1,
            )
        }
    }
    Box(modifier = modifier) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .glassPopupAnchor(anchor = popupAnchor, cornerRadius = 15.dp)
                .onGloballyPositioned {
                    val bounds = it.boundsInWindow()
                    anchorTopPx = bounds.top
                    anchorBottomPx = bounds.bottom
                }
                .heightIn(min = 30.dp)
                .clip(CircleShape)
                .background(bgColor, CircleShape)
                .border(0.5.dp, borderColor, CircleShape)
                .glassPress(interactionSource, enabled = true)
                .clickable(
                    interactionSource = interactionSource,
                    indication = null,
                    role = Role.Button,
                    onClick = { showPopup = true },
                )
                .semantics { contentDescription = shieldLabel }
                .padding(horizontal = 10.dp, vertical = 5.dp),
        ) {
            chipContent()
        }
        val overlayBackdrop = currentGlassOverlayBackdrop() ?: glassBackdrop
        TopLayer {
            GlassTransformPopup(
                show = showPopup,
                onDismissRequest = { showPopup = false },
                anchor = popupAnchor,
                backdrop = overlayBackdrop,
                gap = popupLayout.gap,
                horizontalAlignment = Alignment.Start,
                sizing = GlassPopupSizing(
                    minWidth = 272.dp,
                    maxWidth = 300.dp,
                    maxHeight = popupLayout.maxHeight,
                ),
                onMeasured = { measuredPopupHeightPx = it.height },
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 12.dp),
                anchorContent = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .heightIn(min = 30.dp)
                            .clip(CircleShape)
                            .background(bgColor, CircleShape)
                            .border(0.5.dp, borderColor, CircleShape)
                            .padding(horizontal = 10.dp, vertical = 5.dp),
                    ) {
                        chipContent()
                    }
                },
            ) {
                AgentApprovalPopupContent(
                    mode = mode,
                    onSelect = { option ->
                        showPopup = false
                        if (writeApprovalMode(prefs, option)) mode = option
                    },
                )
            }
        }
    }
}

/** 审批弹层：沿用思考强度弹层的标题 + 内嵌圆角卡片语言，每档写清边界，避免只看到三个词。 */
@Composable
private fun AgentApprovalPopupContent(
    mode: AgentApprovalMode,
    onSelect: (AgentApprovalMode) -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = stringResource(R.string.agent_approval_popup_title),
            style = MiuixTheme.textStyles.title4.copy(fontWeight = FontWeight.SemiBold),
            color = colors.onSurface,
            textAlign = TextAlign.Center,
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 10.dp),
        )
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(20.dp))
                .background(colors.surfaceContainerHigh)
                .padding(6.dp),
        ) {
            AgentApprovalMode.entries.forEach { option ->
                val selected = option == mode
                val accent = option.shieldTint()
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(if (selected) accent.copy(alpha = 0.11f) else Color.Transparent)
                        .clickable(
                            role = Role.RadioButton,
                            onClick = { onSelect(option) },
                        )
                        .padding(horizontal = 10.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Shield,
                        contentDescription = null,
                        modifier = Modifier.size(17.dp),
                        tint = accent,
                    )
                    Spacer(modifier = Modifier.width(9.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = option.label(),
                            style = MiuixTheme.textStyles.body1.copy(
                                fontSize = 14.5.sp,
                                lineHeight = 19.sp,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                            ),
                            color = colors.onSurface,
                        )
                        Spacer(modifier = Modifier.height(1.dp))
                        Text(
                            text = stringResource(option.descriptionRes()),
                            style = MiuixTheme.textStyles.footnote1.copy(
                                fontSize = 11.5.sp,
                                lineHeight = 15.sp,
                            ),
                            color = colors.onSurfaceVariantSummary,
                        )
                    }
                    if (selected) {
                        Spacer(modifier = Modifier.width(6.dp))
                        Icon(
                            imageVector = Icons.Rounded.Check,
                            contentDescription = null,
                            modifier = Modifier.size(17.dp),
                            tint = accent,
                        )
                    }
                }
            }
        }
    }
}

/** 盾徽配色：他 2026-10-26 23:40 指定——自动=绿、每次询问=蓝、完全访问=红。 */
@Composable
private fun AgentApprovalMode.shieldTint(): Color = when (this) {
    AgentApprovalMode.AUTO -> StatusSuccess
    AgentApprovalMode.ASK_EVERY -> EtaPreferenceColors.Blue
    AgentApprovalMode.FULL_ACCESS -> StatusError
}

@Composable
private fun AgentApprovalMode.label(): String = stringResource(
    when (this) {
        AgentApprovalMode.ASK_EVERY -> R.string.agent_approval_mode_ask
        AgentApprovalMode.AUTO -> R.string.agent_approval_mode_auto
        AgentApprovalMode.FULL_ACCESS -> R.string.agent_approval_mode_full
    },
)

private fun AgentApprovalMode.shortLabelRes(): Int = when (this) {
    AgentApprovalMode.ASK_EVERY -> R.string.agent_approval_chip_ask
    AgentApprovalMode.AUTO -> R.string.agent_approval_chip_auto
    AgentApprovalMode.FULL_ACCESS -> R.string.agent_approval_chip_full
}

private fun AgentApprovalMode.descriptionRes(): Int = when (this) {
    AgentApprovalMode.ASK_EVERY -> R.string.agent_approval_mode_ask_desc
    AgentApprovalMode.AUTO -> R.string.agent_approval_mode_auto_desc
    AgentApprovalMode.FULL_ACCESS -> R.string.agent_approval_mode_full_desc
}

private fun writeFastMode(prefs: SharedPreferences?, enabled: Boolean): Boolean =
    runCatching {
        prefs?.edit()
            ?.putBoolean(Prefs.Keys.AGENT_FAST_MODE, enabled)
            ?.commit() == true
    }.getOrDefault(false)

/** 同步提交，写成功才改 UI：档位只由 App 自己消费，写坏了会让"要不要问"和实际行为不一致。 */
private fun writeApprovalMode(prefs: SharedPreferences?, mode: AgentApprovalMode): Boolean =
    runCatching {
        prefs?.edit()
            ?.putString(Prefs.Keys.AGENT_APPROVAL_MODE, mode.persistedValue)
            ?.commit() == true
    }.getOrDefault(false)

@Composable
private fun PendingImageStrip(
    images: List<PendingImageUi>,
    onRemoveImage: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val listState = rememberLazyListState()
    val imagePreviewer = LocalChatImagePreviewer.current
    val itemBounds = remember { HashMap<String, Rect>() }
    var previousCount by remember { mutableIntStateOf(images.size) }
    LaunchedEffect(images.size) {
        if (images.size > previousCount && images.isNotEmpty()) {
            listState.animateScrollToItem(images.lastIndex)
        }
        previousCount = images.size
    }
    LazyRow(
        state = listState,
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        itemsIndexed(
            items = images,
            key = { _, item -> item.id },
        ) { index, image ->
            Box(
                modifier = Modifier
                    .animateItem(
                        fadeInSpec = null,
                        placementSpec = spring(
                            dampingRatio = Spring.DampingRatioNoBouncy,
                            stiffness = Spring.StiffnessMediumLow,
                        ),
                        fadeOutSpec = tween(durationMillis = 120),
                    )
                    .attachmentItemEntrance()
                    .size(64.dp)
                    .onGloballyPositioned { coords ->
                        if (coords.isAttached) itemBounds[image.id] = coords.boundsInWindow()
                    }
                    .graphicsLayer {
                        alpha = if (imagePreviewer?.isPresenting(PendingImagesGroupKey, index) == true) 0f else 1f
                    }
                    .clip(RoundedCornerShape(12.dp))
                    .background(MiuixTheme.colorScheme.surfaceContainer)
                    .border(
                        width = 0.5.dp,
                        color = MiuixTheme.colorScheme.outline.copy(alpha = 0.55f),
                        shape = RoundedCornerShape(12.dp),
                    )
                    .then(
                        if (imagePreviewer != null) {
                            Modifier.clickable {
                                imagePreviewer.open(
                                    images = images.map { it.dataUrl },
                                    initialIndex = index,
                                    groupKey = PendingImagesGroupKey,
                                    sourceBoundsProvider = { page -> images.getOrNull(page)?.let { itemBounds[it.id] } },
                                    sourceCornerRadius = 12.dp,
                                )
                            }
                        } else {
                            Modifier
                        },
                    ),
            ) {
                rememberDataUrlBitmap(image.dataUrl)?.let { bitmap ->
                    Image(
                        bitmap = bitmap,
                        contentDescription = stringResource(R.string.chat_view_image),
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.Crop,
                    )
                }
                // 可见圆点保持小巧，触控区放大到右上角 32dp，避免误触缩略图。
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .size(32.dp)
                        .clickable(interactionSource = null, indication = null) { onRemoveImage(image.id) },
                    contentAlignment = Alignment.TopEnd,
                ) {
                    Box(
                        modifier = Modifier
                            .padding(4.dp)
                            .size(18.dp)
                            .clip(CircleShape)
                            .background(Color.Black.copy(alpha = 0.58f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            painter = rememberSymbolPainter(MiuixIcons.Symbol.Close),
                            contentDescription = stringResource(R.string.ui_remove_image_089db3),
                            modifier = Modifier.size(11.dp),
                            tint = Color.White,
                        )
                    }
                }
            }
        }
    }
}

private const val PendingImagesGroupKey = "pending_images_strip"
