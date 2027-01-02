package io.github.mangi.eta.ui.components.pane

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.input.pointer.pointerInput
import kotlinx.coroutines.launch
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.CreateNewFolder
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Clear
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.eta.R
import io.github.mangi.eta.ui.model.ConversationPaneUiState
import io.github.mangi.eta.ui.model.ConversationSummaryUi
import io.github.mangi.eta.ui.model.ProactiveDispatchUi
import io.github.mangi.eta.ui.model.ProjectSummaryUi
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.CardDefaults
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.blur.Backdrop
import top.yukonga.miuix.kmp.glass.GlassDropdownPopup
import top.yukonga.miuix.kmp.glass.GlassPopupDefaults
import top.yukonga.miuix.kmp.glass.GlassPopupItem
import top.yukonga.miuix.kmp.glass.GlassTransformPopup
import top.yukonga.miuix.kmp.glass.glassPopupAnchor
import top.yukonga.miuix.kmp.glass.glassPopupAnchorContent
import top.yukonga.miuix.kmp.glass.rememberGlassPopupAnchor
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Add
import top.yukonga.miuix.kmp.icon.symbol.AddFolder
import top.yukonga.miuix.kmp.icon.symbol.Copy
import top.yukonga.miuix.kmp.icon.symbol.Bookmark
import top.yukonga.miuix.kmp.icon.symbol.ChevronForward
import top.yukonga.miuix.kmp.icon.symbol.Close
import top.yukonga.miuix.kmp.icon.symbol.Computer
import top.yukonga.miuix.kmp.icon.symbol.Delete
import top.yukonga.miuix.kmp.icon.symbol.Download
import top.yukonga.miuix.kmp.icon.symbol.Edit
import top.yukonga.miuix.kmp.icon.symbol.ExpandList
import top.yukonga.miuix.kmp.icon.symbol.Folder
import top.yukonga.miuix.kmp.icon.symbol.More
import top.yukonga.miuix.kmp.icon.symbol.MoveFile
import top.yukonga.miuix.kmp.icon.symbol.MultiSelect
import top.yukonga.miuix.kmp.icon.symbol.Processor
import top.yukonga.miuix.kmp.icon.symbol.RemoveCircle
import top.yukonga.miuix.kmp.icon.symbol.Search
import top.yukonga.miuix.kmp.icon.symbol.Clock
import top.yukonga.miuix.kmp.symbol.VariableSymbol
import top.yukonga.miuix.kmp.symbol.rememberSymbolPainter
import io.github.mangi.eta.ui.components.rememberSymbolVector
import top.yukonga.miuix.kmp.squircle.squircleSurface
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.overScrollVertical
import top.yukonga.miuix.kmp.utils.scrollEndHaptic
import io.github.mangi.eta.ui.components.CharacterAvatar
import io.github.mangi.eta.ui.components.TopLayer
import io.github.mangi.eta.ui.components.captureGlassBackdrop
import io.github.mangi.eta.ui.components.color
import io.github.mangi.eta.ui.components.currentGlassOverlayBackdrop
import io.github.mangi.eta.ui.components.label
import io.github.mangi.eta.ui.components.rememberGlassBackdrop
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue

@Stable
private class PaneBarInsets {
    var top by mutableStateOf(0.dp)
    var bottom by mutableStateOf(0.dp)
}

@Composable
internal fun ConversationPanePanel(
    state: ConversationPaneUiState,
    width: Dp,
    listState: LazyListState,
    isRevealed: Boolean,
    hasPermissionAttention: Boolean,
    onSearchChange: (String) -> Unit,
    onNewConversation: () -> Unit,
    onInviteRole: () -> Unit = {},
    onConversationSelected: (String) -> Unit,
    onConversationTogglePin: (ConversationSummaryUi) -> Unit,
    onConversationRename: (ConversationSummaryUi) -> Unit,
    onConversationExport: (ConversationSummaryUi) -> Unit,
    onConversationCopyId: (ConversationSummaryUi) -> Unit = {},
    onConversationDelete: (ConversationSummaryUi) -> Unit,
    onConversationQuickDelete: (ConversationSummaryUi) -> Unit = onConversationDelete,
    onConversationsDelete: (List<ConversationSummaryUi>, () -> Unit) -> Unit = { _, _ -> },
    onCreateProject: () -> Unit = {},
    onProjectNewConversation: (String) -> Unit = {},
    onProjectEdit: (String) -> Unit = {},
    onProjectDelete: (String) -> Unit = {},
    onOpenProjectFiles: (String) -> Unit = {},
    onOpenProjectTerminal: (String) -> Unit = {},
    onConversationMoveToProject: (ConversationSummaryUi) -> Unit = {},
    onConversationRemoveFromProject: (ConversationSummaryUi) -> Unit = {},
    onConversationsMoveToProject: (List<ConversationSummaryUi>, () -> Unit) -> Unit = { _, _ -> },
    onOpenSettings: () -> Unit,
    onOpenModelProviders: () -> Unit,
    onOpenScheduledTasks: () -> Unit = {},
    onOpenPermissions: () -> Unit,
    onRequestCloseDrawer: () -> Unit = {},
    showEdgeBorder: Boolean = true,
    modifier: Modifier = Modifier,
) {
    // state.conversations 已由 AgentAppState 按标题、预览与消息内容过滤。
    val query = state.searchQuery.trim()
    val isSearching = query.isNotBlank()
    // 非搜索模式下项目内对话收纳在项目文件夹下，其余（含置顶、角色）沿用本地分节。
    val drawerConversations = remember(state.conversations, isSearching) {
        if (isSearching) state.conversations else state.conversations.filter { it.projectId == null }
    }
    val groups = remember(drawerConversations) { drawerConversations.groupForDrawer() }
    val conversationsByProjectId = remember(state.conversations) {
        state.conversations
            .filter { it.projectId != null }
            .groupBy { requireNotNull(it.projectId) }
    }
    var expandedProjectIds by remember { mutableStateOf(setOfNotNull(state.activeProjectId)) }
    var showAllProjectIds by remember { mutableStateOf(emptySet<String>()) }
    var batchSelectedIds by remember { mutableStateOf(emptySet<String>()) }
    val selectionMode = batchSelectedIds.isNotEmpty()
    LaunchedEffect(state.conversations) {
        if (batchSelectedIds.isNotEmpty()) {
            val aliveIds = state.conversations.mapTo(mutableSetOf()) { it.id }
            val pruned = batchSelectedIds.intersect(aliveIds)
            if (pruned != batchSelectedIds) batchSelectedIds = pruned
        }
    }
    LaunchedEffect(state.activeProjectId) {
        val activeId = state.activeProjectId ?: return@LaunchedEffect
        if (activeId !in expandedProjectIds) {
            expandedProjectIds = expandedProjectIds + activeId
        }
    }
    val containerColor = conversationPaneContainerColor()
    val paneBackdrop = rememberGlassBackdrop(containerColor)
    val barInsets = remember { PaneBarInsets() }
    val keyboard = LocalSoftwareKeyboardController.current
    LaunchedEffect(listState.isScrollInProgress) {
        if (listState.isScrollInProgress) keyboard?.hide()
    }
    val bodyCaptureModifier = if (isRevealed && paneBackdrop != null) {
        Modifier.captureGlassBackdrop(paneBackdrop)
    } else {
        Modifier
    }
    val listScrollModifier = Modifier
        .scrollEndHaptic()
        .overScrollVertical()
    val flingBehavior = androidx.compose.foundation.gestures.ScrollableDefaults.flingBehavior()

    Box(
        modifier = modifier
            .width(width)
            .fillMaxHeight()
            .background(containerColor),
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            // 测量顶栏与底栏真实高度（含安全区与 IME），同步给滚动画布的 contentPadding，
            // 使列表自然穿梭于顶底浮层之下并分别被各自 backdrop 采样，同时避免 Subcompose 重组开销。
            Layout(
                modifier = Modifier.fillMaxSize(),
                content = {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(containerColor)
                            .then(bodyCaptureModifier),
                    ) {
                        LazyColumn(
                            state = listState,
                            modifier = Modifier
                                .fillMaxSize()
                                .clipToBounds()
                                .windowInsetsPadding(
                                    WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal),
                                )
                                .then(listScrollModifier),
                            contentPadding = PaddingValues(
                                top = barInsets.top + 10.dp,
                                bottom = barInsets.bottom + 10.dp,
                            ),
                            verticalArrangement = Arrangement.spacedBy(ConversationPanelMetrics.RowGap),
                            flingBehavior = flingBehavior,
                            overscrollEffect = null,
                        ) {
                            if (!isSearching) {
                                item(key = "pane_workbench") {
                                    PaneWorkbenchSection(
                                        activeModelLabel = activeModelLabel,
                                        onOpenModelProviders = onOpenModelProviders,
                                        onOpenScheduledTasks = onOpenScheduledTasks,
                                        onOpenMcpConnectors = onOpenMcpConnectors,
                                        onOpenKnowledge = onOpenKnowledge,
                                    )
                                }
                            }

                            val visibleProactiveInbox = if (!isSearching) {
                                state.proactiveDispatches.take(3)
                            } else {
                                emptyList()
                            }

                            if (visibleProactiveInbox.isNotEmpty()) {
                                item(key = "section-proactive-inbox") {
                                    PaneSectionHeader(
                                        label = stringResource(R.string.mind_inbox_section_title),
                                        isFirstSection = true,
                                        hasShortcutsAbove = true,
                                        collapsible = false,
                                        expanded = true,
                                        dimmedBySelection = selectionProgressProvider,
                                        onToggleExpand = {},
                                    )
                                }
                                items(
                                    items = visibleProactiveInbox,
                                    key = { "proactive-${it.id}" },
                                ) { dispatch ->
                                    ProactiveInboxRow(
                                        item = dispatch,
                                        enabled = !selectionMode,
                                        selectionProgress = selectionProgressProvider,
                                        onClick = {
                                            state.onOpenProactiveDispatch(dispatch)
                                            onRequestCloseDrawer()
                                        },
                                        onDismiss = {
                                            state.onDismissProactiveDispatch(dispatch.id)
                                        },
                                    )
                                }
                            }

                            if (pinnedConversations.isNotEmpty()) {
                                val showPinnedItems = pinnedExpanded || selectionMode
                                item(key = "section-pinned") {
                                    PaneSectionHeader(
                                        label = stringResource(R.string.conversation_section_pinned),
                                        isFirstSection = visibleProactiveInbox.isEmpty(),
                                        hasShortcutsAbove = !isSearching,
                                        collapsible = !selectionMode,
                                        expanded = showPinnedItems,
                                        onToggleExpand = { pinnedExpanded = !pinnedExpanded },
                                    )
                                }
                                if (state.projects.isEmpty()) {
                                    item(key = "project_create_row") {
                                        PaneCreateProjectRow(onClick = onCreateProject)
                                    }
                                } else {
                                    state.projects.forEach { project ->
                                        val isProjectExpanded = project.id in expandedProjectIds
                                        val isDraftActive = state.selectedConversationId == null &&
                                            state.activeProjectId == project.id
                                        val allProjectChats = conversationsByProjectId[project.id].orEmpty()
                                        item(key = "project-${project.id}") {
                                            PaneProjectRow(
                                                project = project,
                                                expanded = isProjectExpanded,
                                                isDraftActive = isDraftActive,
                                                backdrop = paneBackdrop,
                                                onToggleExpand = {
                                                    expandedProjectIds = if (isProjectExpanded) {
                                                        expandedProjectIds - project.id
                                                    } else {
                                                        expandedProjectIds + project.id
                                                    }
                                                } else {
                                                    onConversationSelected(conversation.id)
                                                }
                                            },
                                            onTogglePin = { onConversationTogglePin(conversation) },
                                            onRename = { onConversationRename(conversation) },
                                            onMoveToProject = { onConversationMoveToProject(conversation) },
                                            onRemoveFromProject = { onConversationRemoveFromProject(conversation) },
                                            onExport = { onConversationExport(conversation) },
                                            onCopyId = { onConversationCopyId(conversation) },
                                            onEnterSelectionMode = {
                                                selectionMode = true
                                                selectedIds = setOf(conversation.id)
                                            },
                                            onDelete = { onConversationDelete(conversation) },
                                        )
                                    }
                                }
                            }

                            if (!isSearching) {
                                item(key = "section-projects") {
                                    PaneSectionHeader(
                                        label = stringResource(R.string.project_section_title),
                                        isFirstSection = pinnedConversations.isEmpty() && visibleProactiveInbox.isEmpty(),
                                        hasShortcutsAbove = true,
                                        collapsible = !selectionMode,
                                        expanded = projectsExpanded,
                                        dimmedBySelection = selectionProgressProvider,
                                        onToggleExpand = { projectsExpanded = !projectsExpanded },
                                        trailingAction = if (state.projects.isNotEmpty()) {
                                            {
                                                val createLabel = stringResource(R.string.project_create)
                                                Box(
                                                    modifier = Modifier.size(20.dp),
                                                    contentAlignment = Alignment.Center,
                                                ) {
                                                    Box(
                                                        modifier = Modifier
                                                            .requiredSize(32.dp)
                                                            .clip(CircleShape)
                                                            .clickable(
                                                                enabled = !selectionMode,
                                                                role = Role.Button,
                                                                onClickLabel = createLabel,
                                                                onClick = onCreateProject,
                                                            ),
                                                        contentAlignment = Alignment.Center,
                                                    ) {
                                                        Icon(
                                                            painter = rememberSymbolPainter(MiuixIcons.Symbol.AddFolder),
                                                            contentDescription = createLabel,
                                                            modifier = Modifier.size(18.dp),
                                                            tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                                        )
                                                    }
                                                    onProjectNewConversation(project.id)
                                                },
                                                onEdit = { onProjectEdit(project.id) },
                                                onOpenFiles = { onOpenProjectFiles(project.id) },
                                                onOpenTerminal = { onOpenProjectTerminal(project.id) },
                                                onDelete = { onProjectDelete(project.id) },
                                            )
                                        }
                                        if (isProjectExpanded) {
                                            if (allProjectChats.isEmpty()) {
                                                item(key = "project-empty-${project.id}") {
                                                    PaneProjectEmptyRow(
                                                        onClick = { onProjectNewConversation(project.id) },
                                                    )
                                                }
                                            } else {
                                                val showingAll = project.id in showAllProjectIds
                                                val visibleChats = if (showingAll) {
                                                    allProjectChats
                                                } else {
                                                    allProjectChats.take(PROJECT_COLLAPSED_PREVIEW_LIMIT)
                                                }
                                                items(
                                                    items = visibleChats,
                                                    key = { "project-${project.id}-${it.id}" },
                                                ) { conversation ->
                                                    ConversationHistoryRow(
                                                        conversation = conversation,
                                                        selected = conversation.id == state.selectedConversationId,
                                                        backdrop = paneBackdrop,
                                                        leadingIndent = ProjectChildIndent,
                                                        onClick = { onConversationSelected(conversation.id) },
                                                        onTogglePin = { onConversationTogglePin(conversation) },
                                                        onRename = { onConversationRename(conversation) },
                                                        onExport = { onConversationExport(conversation) },
                                                        onDelete = { onConversationDelete(conversation) },
                                                        selectionMode = selectionMode,
selectedForBatch = conversation.id in batchSelectedIds,
onToggleSelect = {
    batchSelectedIds = if (conversation.id in batchSelectedIds) {
        batchSelectedIds - conversation.id
    } else {
        batchSelectedIds + conversation.id
    }
},
onStartSelect = { batchSelectedIds = setOf(conversation.id) },
                                                        onMoveToProject = { onConversationMoveToProject(conversation) },
                                                        onRemoveFromProject = { onConversationRemoveFromProject(conversation) },
                                                    )
                                                }
                                                val hiddenCount = allProjectChats.size - PROJECT_COLLAPSED_PREVIEW_LIMIT
                                                if (hiddenCount > 0) {
                                                    item(key = "project-more-${project.id}") {
                                                        PaneProjectMoreRow(
                                                            showingAll = showingAll,
                                                            hiddenCount = hiddenCount,
                                                            onClick = {
                                                                showAllProjectIds = if (showingAll) {
                                                                    showAllProjectIds - project.id
                                                                } else {
                                                                    showAllProjectIds + project.id
                                                                }
                                                            },
                                                            onTogglePin = { onConversationTogglePin(conversation) },
                                                            onRename = { onConversationRename(conversation) },
                                                            onMoveToProject = { onConversationMoveToProject(conversation) },
                                                            onRemoveFromProject = { onConversationRemoveFromProject(conversation) },
                                                            onExport = { onConversationExport(conversation) },
                                                            onCopyId = { onConversationCopyId(conversation) },
                                                            onEnterSelectionMode = {
                                                                selectionMode = true
                                                                selectedIds = setOf(conversation.id)
                                                            },
                                                            onDelete = { onConversationDelete(conversation) },
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }

                            if (historyConversations.isNotEmpty()) {
                                item(key = "section-history") {
                                    PaneSectionHeader(
                                        label = stringResource(R.string.conversation_section_history),
                                        isFirstSection = isSearching && pinnedConversations.isEmpty(),
                                        hasShortcutsAbove = !isSearching,
                                        collapsible = false,
                                        expanded = true,
                                        onToggleExpand = {},
                                    )
                                }
                                items(
                                    items = historyConversations,
                                    key = { it.id },
                                ) { conversation ->
                                    val isChecked = conversation.id in selectedIds
                                    ConversationHistoryRow(
                                        conversation = conversation,
                                        isCurrentConversation = conversation.id == state.selectedConversationId,
                                        showProjectBadge = isSearching,
                                        selectionMode = selectionMode,
                                        keepSelectionSlot = isSelectionTransitionActive,
                                        selectionProgress = selectionProgressProvider,
                                        checked = isChecked,
                                        backdrop = paneBackdrop,
                                        onClick = {
                                            if (selectionMode) {
                                                selectedIds = if (isChecked) {
                                                    selectedIds - conversation.id
                                                } else {
                                                    selectedIds + conversation.id
                                                }
                                            } else {
                                                onConversationSelected(conversation.id)
                                            }
                                        },
                                        onTogglePin = { onConversationTogglePin(conversation) },
                                        onRename = { onConversationRename(conversation) },
                                        onMoveToProject = { onConversationMoveToProject(conversation) },
                                        onRemoveFromProject = { onConversationRemoveFromProject(conversation) },
                                        onExport = { onConversationExport(conversation) },
                                        onCopyId = { onConversationCopyId(conversation) },
                                        onEnterSelectionMode = {
                                            selectionMode = true
                                            selectedIds = setOf(conversation.id)
                                        },
                                        onDelete = { onConversationDelete(conversation) },
                                    )
                                }
                            } else if (isSearching || state.projects.isEmpty()) {
                                item(key = "pane_empty_conversations") {
                                    EmptyConversations(isSearching = isSearching)
                                }
                            }
                        }
                    }
                    ConversationPaneTopBar(
                        containerColor = containerColor,
                        backdrop = paneBackdrop,
                        onNewConversation = onNewConversation,
                        onInviteRole = onInviteRole,
                    )
                    if (selectionMode) {
                        PaneSelectionBar(
                            count = batchSelectedIds.size,
                            onCancel = { batchSelectedIds = emptySet() },
                            onDelete = {
                                val items = state.conversations.filter { it.id in batchSelectedIds }
                                if (items.isNotEmpty()) {
                                    onConversationsDelete(items) { batchSelectedIds = emptySet() }
                                }
                            },
                        )
                    } else {
                        ConversationPaneBottomDock(
                            query = state.searchQuery,
                            isRevealed = isRevealed,
                            hasPermissionAttention = hasPermissionAttention,
                            containerColor = containerColor,
                            backdrop = paneBackdrop,
                            onSearchChange = onSearchChange,
                            onOpenPermissions = onOpenPermissions,
                            onOpenSettings = onOpenSettings,
                        )
                    }
                },
            ) { measurables, constraints ->
                val looseConstraints = constraints.copy(minWidth = 0, minHeight = 0)
                val topBar = measurables[1].measure(looseConstraints)
                val bottomDock = measurables[2].measure(looseConstraints)
                val topDp = topBar.height.toDp()
                val bottomDp = bottomDock.height.toDp()
                if (barInsets.top != topDp) barInsets.top = topDp
                if (barInsets.bottom != bottomDp) barInsets.bottom = bottomDp
                val body = measurables[0].measure(constraints)
                layout(constraints.maxWidth, constraints.maxHeight) {
                    body.placeRelative(0, 0)
                    topBar.placeRelative(0, 0)
                    bottomDock.placeRelative(0, constraints.maxHeight - bottomDock.height)
                }
            }

            // 侧栏物理右侧细微收边，保证浅/深/纯黑模式下与右侧聊天舞台始终保持利落边界。
            if (showEdgeBorder) {
                Box(
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .fillMaxHeight()
                        .width(0.5.dp)
                        .background(conversationPaneEdgeBorderColor()),
                )
            }
        }
    }
}

private data class WorkbenchEntry(
    val icon: ImageVector,
    val title: String,
    val trailingValue: String? = null,
    val onClick: () -> Unit,
)

@Composable
private fun PaneWorkbenchSection(
    activeModelLabel: String?,
    onOpenModelProviders: () -> Unit,
    onOpenScheduledTasks: () -> Unit = {},
    onOpenMcpConnectors: () -> Unit,
    onOpenKnowledge: () -> Unit,
) {
    val modelSummary = activeModelLabel?.takeIf { it.isNotBlank() }
        ?: stringResource(R.string.conversation_model_unconfigured)
    val entries = listOf(
        WorkbenchEntry(
            icon = MiuixIcons.Glass.Processor,
            title = stringResource(R.string.conversation_dock_models),
            trailingValue = modelSummary,
            onClick = onOpenModelProviders,
        ),
        PaneShortcutEntry(
            icon = MiuixIcons.Symbol.Clock,
            title = stringResource(R.string.route_scheduled_tasks),
            onClick = onOpenScheduledTasks,
        ),
        WorkbenchEntry(
            icon = ConversationPaneIcons.Connectors,
            title = stringResource(R.string.conversation_dock_connectors),
            onClick = onOpenMcpConnectors,
        ),
        WorkbenchEntry(
            icon = ConversationPaneIcons.Knowledge,
            title = stringResource(R.string.route_knowledge),
            onClick = onOpenKnowledge,
        ),
    )

    val cardColor = conversationPaneCardColor()
    val dividerIndent = ConversationPanelMetrics.WorkbenchRowHorizontalPadding +
        ConversationPanelMetrics.WorkbenchIconSize +
        ConversationPanelMetrics.WorkbenchIconGap

    val colors = MiuixTheme.colorScheme
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = ConversationPanelMetrics.PaneHorizontalPadding),
        colors = CardDefaults.defaultColors(color = cardColor),
    ) {
        entries.forEachIndexed { index, entry ->
            WorkbenchRow(entry = entry)
            if (index < entries.lastIndex) {
                HorizontalDivider(
                    modifier = Modifier.padding(
                        start = dividerIndent,
                        end = ConversationPanelMetrics.WorkbenchRowHorizontalPadding,
                    ),
                    thickness = 0.5.dp,
                    color = colors.dividerLine.copy(alpha = 0.45f),
                )
            }
        }
    }
}

@Composable
private fun WorkbenchRow(entry: WorkbenchEntry) {
    val colors = MiuixTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = ConversationPanelMetrics.WorkbenchRowMinHeight)
            .clickable(role = Role.Button, onClick = entry.onClick)
            .padding(
                horizontal = ConversationPanelMetrics.WorkbenchRowHorizontalPadding,
                vertical = 11.dp,
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = entry.icon,
            contentDescription = null,
            modifier = Modifier.size(ConversationPanelMetrics.WorkbenchIconSize),
            tint = colors.onSurface.copy(alpha = 0.85f),
        )
        Spacer(Modifier.width(ConversationPanelMetrics.WorkbenchIconGap))
        Text(
            text = entry.title,
            style = MiuixTheme.textStyles.body1.copy(fontSize = 15.sp),
            color = colors.onSurface,
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (!entry.trailingValue.isNullOrEmpty()) {
            Text(
                text = entry.trailingValue,
                style = MiuixTheme.textStyles.footnote1,
                color = colors.onSurfaceVariantSummary,
                modifier = Modifier
                    .widthIn(max = 136.dp)
                    .padding(start = 8.dp),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Icon(
            imageVector = MiuixIcons.Glass.ChevronForward,
            contentDescription = null,
            modifier = Modifier
                .padding(start = 4.dp)
                .size(15.dp),
            tint = colors.onSurfaceVariantActions,
        )
    }
}

@Composable
private fun ProactiveInboxRow(
    item: ProactiveDispatchUi,
    enabled: Boolean,
    selectionProgress: () -> Float,
    onClick: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val isDark = colors.surface.luminance() < 0.5f
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()
    val pressAlpha by animateFloatAsState(
        targetValue = if (isPressed && enabled) {
            if (isDark) 0.06f else 0.045f
        } else {
            0f
        },
        animationSpec = tween(durationMillis = if (isPressed) 60 else 90),
        label = "ProactiveInboxRowPress",
    )
    val rowBg = resolvePaneRowBackground(
        activeColor = Color.Transparent,
        highlightAlpha = 0f,
        pressColor = if (isDark) Color.White else Color.Black,
        pressAlpha = pressAlpha,
    )
    val dismissLabel = stringResource(R.string.mind_inbox_dismiss_desc)

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = ConversationPanelMetrics.PaneHorizontalPadding)
            .graphicsLayer { alpha = 1f - 0.52f * selectionProgress() },
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = ConversationPanelMetrics.RowMinHeight)
                .squircleSurface(
                    color = rowBg,
                    cornerRadius = ConversationPanelMetrics.RowCornerRadius,
                )
                .clickable(
                    interactionSource = interactionSource,
                    indication = null,
                    enabled = enabled,
                    role = Role.Button,
                    onClick = onClick,
                )
                .padding(
                    start = ConversationPanelMetrics.RowHorizontalPadding,
                    end = 6.dp,
                ),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(ConversationPanelMetrics.ActiveDotSize)
                    .clip(CircleShape)
                    .background(colors.primary),
            )
            Spacer(modifier = Modifier.width(10.dp))
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(vertical = ConversationPanelMetrics.RowVerticalPadding),
            ) {
                Text(
                    text = item.title,
                    style = MiuixTheme.textStyles.body1.copy(fontSize = 15.sp),
                    fontWeight = FontWeight.Medium,
                    color = colors.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (item.preview.isNotBlank()) {
                    Text(
                        text = item.preview,
                        style = MiuixTheme.textStyles.footnote1.copy(fontSize = 12.sp),
                        color = colors.onSurfaceVariantSummary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }
            }
            Spacer(modifier = Modifier.width(4.dp))
            Box(
                modifier = Modifier
                    .size(28.dp)
                    .clip(CircleShape)
                    .clickable(
                        enabled = enabled,
                        role = Role.Button,
                        onClickLabel = dismissLabel,
                        onClick = onDismiss,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painter = rememberSymbolPainter(MiuixIcons.Symbol.Close),
                    contentDescription = dismissLabel,
                    modifier = Modifier.size(14.dp),
                    tint = colors.onSurfaceVariantActions,
                )
            }
        }
    }
}

@Composable
private fun PaneSectionHeader(
    label: String,
    isFirstSection: Boolean,
    hasWorkbenchAbove: Boolean,
) {
    val label = group.localizedLabel()
    val topPadding = when {
        isFirstSection && hasWorkbenchAbove -> ConversationPanelMetrics.FirstSectionTopPadding
        isFirstSection -> 8.dp
        else -> ConversationPanelMetrics.SectionTopPadding
    }
    val horizontalInset = ConversationPanelMetrics.PaneHorizontalPadding +
        ConversationPanelMetrics.RowHorizontalPadding

    Text(
        text = label,
        style = MiuixTheme.textStyles.footnote1,
        fontWeight = FontWeight.Medium,
        color = MiuixTheme.colorScheme.onBackgroundVariant,
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                start = horizontalInset,
                top = topPadding,
                end = horizontalInset,
                bottom = ConversationPanelMetrics.SectionBottomPadding,
            )
            .semantics { heading() },
    )
}

private const val PROJECT_COLLAPSED_PREVIEW_LIMIT = 5
private val ProjectChildIndent =
    ConversationPanelMetrics.WorkbenchIconSize + ConversationPanelMetrics.WorkbenchIconGap

@Composable
private fun ProjectSectionHeader(onCreateProject: () -> Unit) {
    val horizontalInset = ConversationPanelMetrics.PaneHorizontalPadding +
        ConversationPanelMetrics.RowHorizontalPadding
    val createLabel = stringResource(R.string.project_create)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                start = horizontalInset,
                top = ConversationPanelMetrics.SectionTopPadding,
                end = horizontalInset,
                bottom = ConversationPanelMetrics.SectionBottomPadding,
            )
            .semantics { heading() },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = stringResource(R.string.project_section_title),
            style = MiuixTheme.textStyles.footnote1,
            fontWeight = FontWeight.Medium,
            color = MiuixTheme.colorScheme.onBackgroundVariant,
            modifier = Modifier.weight(1f),
        )
        Box(
            modifier = Modifier
                .size(28.dp)
                .clip(CircleShape)
                .clickable(role = Role.Button, onClickLabel = createLabel, onClick = onCreateProject),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Rounded.CreateNewFolder,
                contentDescription = createLabel,
                modifier = Modifier.size(20.dp),
                tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
        }
    }
}

@Composable
private fun PaneCreateProjectRow(onClick: () -> Unit) {
    val colors = MiuixTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = ConversationPanelMetrics.PaneHorizontalPadding)
            .heightIn(min = ConversationPanelMetrics.RowMinHeight)
            .squircleSurface(color = Color.Transparent, cornerRadius = ConversationPanelMetrics.RowCornerRadius)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = ConversationPanelMetrics.RowHorizontalPadding),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = Icons.Rounded.CreateNewFolder,
            contentDescription = null,
            modifier = Modifier.size(ConversationPanelMetrics.WorkbenchIconSize),
            tint = colors.onSurface.copy(alpha = 0.82f),
        )
        Spacer(Modifier.width(ConversationPanelMetrics.WorkbenchIconGap))
        Text(
            text = stringResource(R.string.project_create),
            style = MiuixTheme.textStyles.body1.copy(fontSize = 15.sp),
            color = colors.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PaneProjectRow(
    project: ProjectSummaryUi,
    expanded: Boolean,
    isDraftActive: Boolean,
    backdrop: Backdrop?,
    onToggleExpand: () -> Unit,
    onNewConversation: () -> Unit,
    onEdit: () -> Unit,
    onOpenFiles: () -> Unit,
    onOpenTerminal: () -> Unit,
    onDelete: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val isDark = colors.surface.luminance() < 0.5f
    val hapticFeedback = LocalHapticFeedback.current
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()
    val moreAnchor = rememberGlassPopupAnchor()
    var showMenu by remember { mutableStateOf(false) }
    var rowBounds by remember { mutableStateOf(Rect.Zero) }
    val showMoreButton = expanded || isActiveProject
    val selectedRowColor = if (isDark) Color.White.copy(alpha = 0.09f) else conversationPaneCardColor()
    val highlightAlpha by animateFloatAsState(
        targetValue = if (isDraftActive) 1f else 0f,
        animationSpec = tween(140),
        label = "PaneProjectRowHighlight",
    )
    val pressAlpha by animateFloatAsState(
        targetValue = if (isPressed && enabled) {
            if (isDark) 0.06f else 0.045f
        } else {
            0f
        },
        animationSpec = tween(durationMillis = if (isPressed) 60 else 90),
        label = "PaneProjectRowPress",
    )
    val bg = resolvePaneRowBackground(
        activeColor = selectedRowColor,
        highlightAlpha = highlightAlpha,
        pressColor = if (isDark) Color.White else Color.Black,
        pressAlpha = if (isPressed || !isDraftActive) pressAlpha else 0f,
    )
    // 展开态下将文件夹标题 softly 降权，让下方缩进展开的子对话成为清晰焦点。
    val labelColor = when {
        isDraftActive -> colors.onSurface
        expanded -> colors.onSurfaceVariantSummary
        else -> colors.onSurface
    }
    val folderTint = when {
        isDraftActive -> colors.primary
        expanded -> colors.onSurfaceVariantSummary.let { it.copy(alpha = it.alpha * 0.85f) }
        else -> colors.onSurface.copy(alpha = 0.82f)
    }
    val labelColor = if (expanded && !isDraftActive) colors.onSurfaceVariantSummary else colors.onSurface
    val folderTint = if (isDraftActive) colors.primary else colors.onSurface.copy(alpha = 0.82f)
    val actionTint = colors.onSurfaceVariantActions
    val moreLabel = stringResource(R.string.action_more)
    val newChatLabel = stringResource(R.string.project_new_chat_desc, project.name)

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = ConversationPanelMetrics.PaneHorizontalPadding),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = ConversationPanelMetrics.RowMinHeight)
                .onGloballyPositioned { rowBounds = it.boundsInWindow() }
                .squircleSurface(color = rowBackground, cornerRadius = ConversationPanelMetrics.RowCornerRadius)
                .combinedClickable(
                    interactionSource = interactionSource,
                    indication = null,
                    enabled = enabled,
                    onClick = onToggleExpand,
                    onLongClick = {
                        hapticFeedback.performHapticFeedback(HapticFeedbackType.LongPress)
                        showMenu = true
                    },
                )
                .padding(
                    start = ConversationPanelMetrics.RowHorizontalPadding,
                    end = 6.dp,
                    top = ConversationPanelMetrics.RowVerticalPadding,
                    bottom = ConversationPanelMetrics.RowVerticalPadding,
                ),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Rounded.Folder,
                contentDescription = null,
                modifier = Modifier.size(ConversationPanelMetrics.WorkbenchIconSize),
                tint = folderTint,
            )
            Spacer(Modifier.width(ConversationPanelMetrics.WorkbenchIconGap))
            Text(
                text = project.name,
                style = MiuixTheme.textStyles.body1.copy(fontSize = 15.sp),
                fontWeight = if (isDraftActive) FontWeight.SemiBold else FontWeight.Normal,
                color = labelColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Box(
                modifier = Modifier
                    .glassPopupAnchor(anchor = moreAnchor, cornerRadius = 14.dp)
                    .size(28.dp)
                    .clip(CircleShape)
                    .clickable(role = Role.Button, onClickLabel = moreLabel) { showMenu = true },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = MiuixIcons.Glass.More,
                    contentDescription = moreLabel,
                    modifier = Modifier
                        .size(20.dp)
                        .glassPopupAnchorContent(moreAnchor),
                    tint = actionTint,
                )
            }
            Box(
                modifier = Modifier
                    .size(28.dp)
                    .clip(CircleShape)
                    .clickable(role = Role.Button, onClickLabel = newChatLabel, onClick = onNewConversation),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.Add,
                    contentDescription = newChatLabel,
                    modifier = Modifier.size(20.dp),
                    tint = actionTint,
                )
            }
        }

        val overlayBackdrop = currentGlassOverlayBackdrop() ?: backdrop
        val menuContent: @Composable ColumnScope.() -> Unit = {
            GlassPopupItem(
                text = stringResource(R.string.project_edit),
                icon = MiuixIcons.Glass.Edit,
                onClick = {
                    showMenu = false
                    onEdit()
                },
            )
            if (!project.workingDirLabel.isNullOrBlank()) {
                GlassPopupItem(
                    text = stringResource(R.string.project_hub_open_files),
                    icon = Icons.Rounded.Folder,
                    onClick = {
                        showMenu = false
                        onOpenFiles()
                    },
                )
                GlassPopupItem(
                    text = stringResource(R.string.project_hub_open_terminal),
                    icon = Icons.Rounded.Computer,
                    onClick = {
                        showMenu = false
                        onOpenTerminal()
                    },
                )
            }
            HorizontalDivider(
                modifier = Modifier.padding(
                    horizontal = GlassPopupDefaults.DividerPaddingHorizontal,
                    vertical = GlassPopupDefaults.DividerPaddingVertical,
                ),
                thickness = GlassPopupDefaults.DividerThickness,
            )
            GlassPopupItem(
                text = stringResource(R.string.project_delete),
                icon = MiuixIcons.Glass.Delete,
                contentColor = colors.error,
                onClick = {
                    showMenu = false
                    onDelete()
                },
            )
        }
        TopLayer {
            if (expanded) {
                GlassTransformPopup(
                    show = showMenu,
                    onDismissRequest = { showMenu = false },
                    anchor = moreAnchor,
                    backdrop = overlayBackdrop,
                    anchorContent = {
                        Icon(
                            imageVector = MiuixIcons.Glass.More,
                            contentDescription = null,
                            modifier = Modifier.size(20.dp),
                            tint = actionTint,
                        )
                    },
                    content = menuContent,
                )
            } else {
                GlassDropdownPopup(
                    show = showMenu && enabled,
                    onDismissRequest = { showMenu = false },
                    anchorBounds = rowBounds,
                    backdrop = overlayBackdrop,
                    content = menuContent,
                )
            }
        }
    }
}

@Composable
private fun PaneProjectEmptyRow(onClick: () -> Unit) {
    val summaryColor = MiuixTheme.colorScheme.onSurfaceVariantSummary
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = ConversationPanelMetrics.PaneHorizontalPadding)
            .heightIn(min = 36.dp)
            .clip(CircleShape)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(
                start = ConversationPanelMetrics.RowHorizontalPadding + ProjectChildIndent,
                end = ConversationPanelMetrics.RowHorizontalPadding,
                top = 6.dp,
                bottom = 8.dp,
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = stringResource(R.string.project_empty_chats),
            style = MiuixTheme.textStyles.footnote1.copy(fontSize = 13.sp),
            color = summaryColor.copy(alpha = 0.75f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun PaneProjectMoreRow(
    showingAll: Boolean,
    hiddenCount: Int,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = ConversationPanelMetrics.PaneHorizontalPadding)
            .heightIn(min = 34.dp)
            .clip(CircleShape)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(
                start = ConversationPanelMetrics.RowHorizontalPadding + ProjectChildIndent,
                end = ConversationPanelMetrics.RowHorizontalPadding,
                top = 6.dp,
                bottom = 6.dp,
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = if (showingAll) {
                stringResource(R.string.project_show_less)
            } else {
                stringResource(R.string.project_show_more, hiddenCount)
            },
            style = MiuixTheme.textStyles.footnote1.copy(fontSize = 12.5.sp, fontWeight = FontWeight.Medium),
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            maxLines = 1,
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ConversationHistoryRow(
    conversation: ConversationSummaryUi,
    selected: Boolean,
    backdrop: Backdrop?,
    showProjectBadge: Boolean = false,
    leadingIndent: Dp = 0.dp,
    onClick: () -> Unit,
    onTogglePin: () -> Unit,
    onRename: () -> Unit,
    onExport: () -> Unit,
    onCopyId: () -> Unit,
    onEnterSelectionMode: () -> Unit,
    onDelete: () -> Unit,
    selectionMode: Boolean = false,
    selectedForBatch: Boolean = false,
    onToggleSelect: (() -> Unit)? = null,
    onStartSelect: (() -> Unit)? = null,
    onMoveToProject: (() -> Unit)? = null,
    onRemoveFromProject: (() -> Unit)? = null,
) {
    var showActionMenu by remember { mutableStateOf(false) }
    var rowBounds by remember { mutableStateOf(Rect.Zero) }
    val hapticFeedback = LocalHapticFeedback.current
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()
    val moreAnchor = rememberGlassPopupAnchor()
    val colors = MiuixTheme.colorScheme
    val isDark = colors.surface.luminance() < 0.5f
    val selected = !selectionMode && isCurrentConversation
    val isHighlighted = if (selectionMode) checked else selected

    // 同色相透明度过渡：避免浅色纯白块与 Color.Transparent（透明黑 #00000000）在 Oklab 插值时经由深灰/黑灰闪现。
    val activeColor = when {
        selectionMode -> colors.primary.copy(alpha = if (isDark) 0.16f else 0.09f)
        isDark -> Color.White.copy(alpha = 0.09f)
        else -> conversationPaneCardColor()
    }
    val highlightAlpha by animateFloatAsState(
        targetValue = if (isHighlighted) 1f else 0f,
        animationSpec = tween(140),
        label = "PaneRowHighlight",
    )
    // 仅按住期间给出轻量按压态；松手切入选中态时立刻归零，避免 MiuixIndication 的 200ms 延迟释放暗层盖在纯白浮块上。
    val pressAlpha by animateFloatAsState(
        targetValue = if (isPressed) {
            if (isDark) 0.06f else 0.045f
        } else {
            0f
        },
        animationSpec = tween(durationMillis = if (isPressed) 60 else 90),
        label = "PaneRowPress",
    )
    val rowBackground = resolvePaneRowBackground(
        activeColor = activeColor,
        highlightAlpha = highlightAlpha,
        pressColor = if (isDark) Color.White else Color.Black,
        pressAlpha = if (isPressed || !selected) pressAlpha else 0f,
    )
    val rowModifier = Modifier.squircleSurface(
        color = rowBackground,
        cornerRadius = ConversationPanelMetrics.RowCornerRadius,
    )

    val titleColor = colors.onSurface
    val summaryColor = colors.onSurfaceVariantSummary
    val accentColor = colors.primary
    val avatarBorderColor = if (isDark) {
        Color.White.copy(alpha = 0.14f)
    } else {
        Color.Black.copy(alpha = 0.08f)
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = ConversationPanelMetrics.PaneHorizontalPadding)
            .onSizeChanged { rowWidthPx = it.width }
            .clip(RoundedCornerShape(ConversationPanelMetrics.RowCornerRadius)),
    ) {
        // 左滑到底松手即触发既有删除确认弹窗；静止时底板完全透明。
        val swipeProgress = if (deleteThresholdPx > 0f) {
            (-dragOffset / deleteThresholdPx).coerceIn(0f, 1f)
        } else {
            0f
        }
        val deleteLabel = stringResource(R.string.action_delete)
        Box(
            modifier = Modifier
                .matchParentSize()
                .background(Color(0xFF3E86FF).copy(alpha = swipeProgress)),
            contentAlignment = Alignment.CenterEnd,
        ) {
            Row(
                modifier = Modifier
                    .padding(end = 16.dp)
                    .graphicsLayer {
                        alpha = swipeProgress
                        scaleX = 0.84f + 0.16f * swipeProgress
                        scaleY = 0.84f + 0.16f * swipeProgress
                    },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Icon(
                    imageVector = MiuixIcons.Glass.Delete,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = Color.White,
                )
                Text(
                    text = deleteLabel,
                    style = MiuixTheme.textStyles.footnote1.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold),
                    color = Color.White,
                    maxLines = 1,
                )
            }
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = ConversationPanelMetrics.RowMinHeight)
                .onGloballyPositioned {
                    rowBounds = it.boundsInWindow()
                    if (rowBounds.width > 0f && rowBounds.height > 0f) {
                        deleteController.registerAnchor("conversation:${conversation.id}", rowBounds)
                    }
                }
                .graphicsLayer { translationX = dragOffset }
                .drawWithContent {
                    val dissolve = dissolveState.value
                    if (dissolve > 0f) {
                        val raw = (dissolve / 0.43f).coerceIn(0f, 1f)
                        val cleared = raw * raw * (3f - 2f * raw)
                        val keep = 1f - cleared
                        if (keep > 0.004f) {
                            val w = size.width
                            val h = size.height
                            val edgeY = h * keep
                            val amp = (h * 0.10f * (0.30f + 0.70f * keep)).coerceAtMost(edgeY * 0.82f)
                            val phase = dissolve * 23f
                            val path = dissolveClipPath.apply {
                                reset()
                                moveTo(0f, 0f)
                                lineTo(w, 0f)
                                lineTo(w, (edgeY + kotlin.math.sin(phase + 2.1f) * amp * 0.6f).coerceIn(0f, h))
                                val steps = 14
                                for (i in steps downTo 0) {
                                    val fx = w * i / steps
                                    val u = fx / w
                                    val wave = kotlin.math.sin(u * 9.5f + phase) * amp +
                                        kotlin.math.sin(u * 21f - phase * 1.4f + 0.8f) * amp * 0.45f
                                    lineTo(fx, (edgeY + wave).coerceIn(0f, h))
                                }
                                close()
                            }
                            clipPath(path) { this@drawWithContent.drawContent() }
                        }
                    } else {
                        drawContent()
                    }
                }
                .pointerInput(conversation.id, selectionMode) {
                    if (selectionMode) return@pointerInput
                    detectHorizontalDragGestures(
                        onHorizontalDrag = { change, dragAmount ->
                            val next = (dragOffset + dragAmount).coerceIn(-maxSwipePx, 0f)
                            dragOffset = next
                            if (next < 0f) change.consume()
                        },
                        onDragEnd = {
                            if (deleteThresholdPx > 0f && -dragOffset >= deleteThresholdPx) {
                                hapticFeedback.performHapticFeedback(HapticFeedbackType.LongPress)
                                onDelete()
                            }
                            settleBack()
                        },
                        onDragCancel = { settleBack() },
                    )
                }
                .then(rowModifier)
                .combinedClickable(
                    interactionSource = interactionSource,
                    indication = null,
                    onClick = onClick,
                    onLongClick = if (selectionMode) {
                        null
                    } else {
                        {
                            hapticFeedback.performHapticFeedback(HapticFeedbackType.LongPress)
                            showActionMenu = true
                        }
                    },
                )
                .padding(
                    start = ConversationPanelMetrics.RowHorizontalPadding + leadingIndent,
                    end = if (selected) 8.dp else ConversationPanelMetrics.RowHorizontalPadding,
                    top = ConversationPanelMetrics.RowVerticalPadding,
                    bottom = ConversationPanelMetrics.RowVerticalPadding,
                ),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (keepSelectionSlot) {
                Box(
                    modifier = Modifier.layout { measurable, constraints ->
                        val p = selectionProgress().coerceIn(0f, 1f)
                        val placeable = measurable.measure(constraints.copy(minWidth = 0))
                        val slotWidth = ((placeable.width + 11.dp.roundToPx()) * p).fastRoundToInt()
                        layout(slotWidth, placeable.height) {
                            placeable.placeRelativeWithLayer(0, 0) {
                                alpha = p
                                val scale = 0.72f + 0.28f * p
                                scaleX = scale
                                scaleY = scale
                            }
                        }
                    },
                ) {
                    Checkbox(
                        checked = checked,
                        onCheckedChange = null,
                    )
                }
                Spacer(Modifier.width(ConversationPanelMetrics.CharacterAvatarGap))
            }

            Column(modifier = Modifier.weight(1f)) {
                val title = conversation.title.ifBlank { conversation.preview }
                Text(
                    text = title,
                    color = titleColor,
                    style = MiuixTheme.textStyles.body1.copy(fontSize = 15.sp),
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                // 标题与角色名相同（如尚未发起首轮对话的角色会话）时不再重复第二行。
                val subtitle = listOfNotNull(
                    conversation.roleDisplayName?.takeIf { it != title },
                    conversation.projectName?.takeIf { showProjectBadge && it != title && it != conversation.roleDisplayName },
                ).joinToString(" · ")
                if (subtitle.isNotEmpty()) {
                    Text(
                        text = subtitle,
                        style = MiuixTheme.textStyles.footnote1.copy(fontSize = 12.sp),
                        color = summaryColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }
                conversation.runStatus?.let { status ->
                    Text(
                        text = status,
                        style = MiuixTheme.textStyles.footnote1.copy(fontSize = 12.sp),
                        color = accentColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }
            }

            // 列表不再按日期分节，改为行尾时间，保留"今天/昨天"的时序判断。
            if (!selected && !conversation.isActiveRun && !selectionMode) {
                Text(
                    text = conversation.timeLabel,
                    style = MiuixTheme.textStyles.footnote1.copy(fontSize = 11.sp),
                    color = summaryColor.copy(alpha = 0.7f),
                    maxLines = 1,
                    modifier = Modifier.padding(start = 8.dp),
                )
            }

            if (conversation.isActiveRun) {
                Box(
                    modifier = Modifier
                        .padding(start = ConversationPanelMetrics.ActiveDotGap)
                        .size(ConversationPanelMetrics.ActiveDotSize)
                        .clip(CircleShape)
                        .background(accentColor),
                )
            } else if (conversation.isPinned) {
                Icon(
                    imageVector = MiuixIcons.Glass.Pin,
                    contentDescription = null,
                    modifier = Modifier
                        .padding(start = 6.dp)
                        .size(16.dp),
                    tint = summaryColor.copy(alpha = 0.72f),
                )
            }

            if (selected) {
                val moreLabel = stringResource(R.string.action_more)
                Box(
                    modifier = Modifier
                        .padding(start = 4.dp)
                        .glassPopupAnchor(
                            anchor = moreAnchor,
                            cornerRadius = 14.dp,
                        )
                        .size(28.dp)
                        .clip(CircleShape)
                        .clickable(
                            role = Role.Button,
                            onClickLabel = moreLabel,
                        ) {
                            showActionMenu = true
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = MiuixIcons.Glass.More,
                        contentDescription = moreLabel,
                        modifier = Modifier
                            .size(20.dp)
                            .glassPopupAnchorContent(moreAnchor),
                        tint = summaryColor,
                    )
                }
            }
        }


        // 将选中指示条放在左内边距留白区，普通与角色会话共用同一套选中反馈语言与左对齐节奏。
        if (selected) {
            Box(
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .padding(start = 5.5.dp)
                    .width(2.5.dp)
                    .height(16.dp)
                    .clip(CircleShape)
                    .background(accentColor),
            )
        }

        val pinText = stringResource(
            if (conversation.isPinned) {
                R.string.action_unpin_conversation
            } else {
                R.string.action_pin_conversation
            },
        )
        val renameText = stringResource(R.string.action_rename)
        val exportText = stringResource(R.string.action_export)
        val copyIdText = stringResource(R.string.action_copy_conversation_id)
        val multiSelectText = stringResource(R.string.action_multi_select)
        val deleteText = stringResource(R.string.action_delete)
        val moveToProjectText = stringResource(R.string.project_move_action)
        val removeFromProjectText = stringResource(R.string.project_remove_action)
        val overlayBackdrop = currentGlassOverlayBackdrop() ?: backdrop
        val menuContent: @Composable ColumnScope.() -> Unit = {
            if (onMoveToProject != null) {
                GlassPopupItem(
                    text = moveToProjectText,
                    icon = Icons.Rounded.Folder,
                    onClick = {
                        showActionMenu = false
                        onMoveToProject()
                    },
                )
            }
            if (conversation.projectId != null && onRemoveFromProject != null) {
                GlassPopupItem(
                    text = removeFromProjectText,
                    icon = Icons.Rounded.Clear,
                    onClick = {
                        showActionMenu = false
                        onRemoveFromProject()
                    },
                )
            }
            if (onStartSelect != null && !selectionMode) {
                GlassPopupItem(
                    text = stringResource(R.string.pane_select_conversations),
                    icon = MiuixIcons.Glass.GridView,
                    onClick = {
                        showActionMenu = false
                        onStartSelect()
                    },
                )
            }
            GlassPopupItem(
                text = pinText,
                icon = MiuixIcons.Glass.Pin,
                onClick = {
                    showActionMenu = false
                    onTogglePin()
                },
            )
            GlassPopupItem(
                text = renameText,
                icon = MiuixIcons.Glass.Edit,
                onClick = {
                    showActionMenu = false
                    onRename()
                },
            )
            GlassPopupItem(
                text = moveText,
                icon = rememberSymbolVector(MiuixIcons.Symbol.MoveFile),
                onClick = {
                    showActionMenu = false
                    onMoveToProject()
                },
            )
            if (conversation.projectId != null) {
                GlassPopupItem(
                    text = removeFromProjectText,
                    icon = rememberSymbolVector(MiuixIcons.Symbol.RemoveCircle),
                    onClick = {
                        showActionMenu = false
                        onRemoveFromProject()
                    },
                )
            }
            GlassPopupItem(
                text = copyIdText,
                icon = rememberSymbolVector(MiuixIcons.Symbol.Copy),
                onClick = {
                    showActionMenu = false
                    onCopyId()
                },
            )
            GlassPopupItem(
                text = exportText,
                icon = MiuixIcons.Glass.Download,
                onClick = {
                    showActionMenu = false
                    onExport()
                },
            )
            HorizontalDivider(
                modifier = Modifier.padding(
                    horizontal = GlassPopupDefaults.DividerPaddingHorizontal,
                    vertical = GlassPopupDefaults.DividerPaddingVertical,
                ),
                thickness = GlassPopupDefaults.DividerThickness,
            )
            GlassPopupItem(
                text = deleteText,
                icon = MiuixIcons.Glass.Delete,
                contentColor = MiuixTheme.colorScheme.error,
                onClick = {
                    showActionMenu = false
                    onDelete()
                },
            )
        }
        TopLayer {
            if (selected) {
                GlassTransformPopup(
                    show = showActionMenu,
                    onDismissRequest = { showActionMenu = false },
                    anchor = moreAnchor,
                    backdrop = overlayBackdrop,
                    anchorContent = {
                        Icon(
                            imageVector = MiuixIcons.Glass.More,
                            contentDescription = null,
                            modifier = Modifier.size(20.dp),
                            tint = summaryColor,
                        )
                    },
                    content = menuContent,
                )
            } else {
                GlassDropdownPopup(
                    show = showActionMenu && !selectionMode,
                    onDismissRequest = { showActionMenu = false },
                    anchorBounds = rowBounds,
                    backdrop = overlayBackdrop,
                    content = menuContent,
                )
            }
        }
    }
}

@Composable
private fun BatchSelectionMark(selected: Boolean) {
    val colors = MiuixTheme.colorScheme
    Box(
        modifier = Modifier
            .size(20.dp)
            .clip(CircleShape)
            .then(
                if (selected) {
                    Modifier.background(colors.primary)
                } else {
                    Modifier.border(1.5.dp, colors.onSurfaceVariantSummary.copy(alpha = 0.65f), CircleShape)
                },
            ),
        contentAlignment = Alignment.Center,
    ) {
        if (selected) {
            Icon(
                imageVector = Icons.Rounded.Check,
                contentDescription = null,
                modifier = Modifier.size(14.dp),
                tint = colors.onPrimary,
            )
        }
    }
}

@Composable
private fun PaneSelectionBar(
    count: Int,
    onCancel: () -> Unit,
    onDelete: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal))
            .padding(horizontal = 16.dp, vertical = 10.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .squircleSurface(color = conversationPaneCardColor(), cornerRadius = 22.dp)
                .padding(horizontal = 14.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(R.string.action_cancel),
                style = MiuixTheme.textStyles.body1.copy(fontSize = 14.sp),
                color = colors.onSurfaceVariantSummary,
                modifier = Modifier
                    .clip(CircleShape)
                    .clickable(role = Role.Button, onClick = onCancel)
                    .padding(horizontal = 8.dp, vertical = 6.dp),
            )
            Spacer(Modifier.weight(1f))
            Row(
                modifier = Modifier
                    .clip(CircleShape)
                    .clickable(role = Role.Button, enabled = count > 0, onClick = onDelete)
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Icon(
                    imageVector = MiuixIcons.Glass.Delete,
                    contentDescription = null,
                    modifier = Modifier.size(17.dp),
                    tint = colors.error,
                )
                Text(
                    text = stringResource(R.string.pane_selection_delete_count, count),
                    style = MiuixTheme.textStyles.body1.copy(fontSize = 14.sp, fontWeight = FontWeight.Medium),
                    color = colors.error,
                )
            }
        }
    }
}

@Composable
private fun EmptyConversations(isSearching: Boolean) {
    val primaryTextColor = MiuixTheme.colorScheme.onSurfaceVariantSummary
    val badgeBg = conversationPaneCardColor()

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                horizontal = ConversationPanelMetrics.PaneHorizontalPadding + 12.dp,
                vertical = ConversationPanelMetrics.EmptyVerticalPadding,
            ),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            modifier = Modifier
                .size(44.dp)
                .squircleSurface(color = badgeBg, cornerRadius = 14.dp),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = if (isSearching) MiuixIcons.Glass.Search else ConversationPaneIcons.BrandEta,
                contentDescription = null,
                modifier = Modifier.size(if (isSearching) 24.dp else 20.dp),
                tint = primaryTextColor.copy(alpha = 0.72f),
            )
        }
        Spacer(Modifier.height(12.dp))
        Text(
            text = stringResource(
                if (isSearching) R.string.conversation_no_results else R.string.conversation_empty,
            ),
            color = primaryTextColor,
            style = MiuixTheme.textStyles.body2,
            fontWeight = FontWeight.Medium,
            textAlign = TextAlign.Center,
        )
        if (!isSearching) {
            Spacer(Modifier.height(4.dp))
            Text(
                text = stringResource(R.string.conversation_empty_hint),
                color = primaryTextColor.copy(alpha = 0.75f),
                style = MiuixTheme.textStyles.footnote1.copy(fontSize = 12.sp),
                textAlign = TextAlign.Center,
            )
        }
    }
}

internal fun resolvePaneRowBackground(
    activeColor: Color,
    highlightAlpha: Float,
    pressColor: Color,
    pressAlpha: Float,
): Color {
    val base = activeColor.copy(alpha = activeColor.alpha * highlightAlpha.coerceIn(0f, 1f))
    val overlayAlpha = pressAlpha.coerceIn(0f, 1f)
    return when {
        overlayAlpha <= 0.001f -> base
        base.alpha <= 0.001f -> pressColor.copy(alpha = overlayAlpha)
        else -> pressColor.copy(alpha = overlayAlpha).compositeOver(base)
    }
}
