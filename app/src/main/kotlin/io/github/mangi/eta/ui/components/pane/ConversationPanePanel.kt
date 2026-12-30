package io.github.mangi.eta.ui.components.pane

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import kotlinx.coroutines.launch
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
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
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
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
import io.github.mangi.eta.ui.model.ProjectSummaryUi
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.CardDefaults
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.blur.Backdrop
import top.yukonga.miuix.kmp.glass.GlassPopup
import top.yukonga.miuix.kmp.glass.GlassPopupDefaults
import top.yukonga.miuix.kmp.glass.GlassPopupItem
import top.yukonga.miuix.kmp.glass.GlassTransformPopup
import top.yukonga.miuix.kmp.glass.glassPopupAnchor
import top.yukonga.miuix.kmp.glass.glassPopupAnchorContent
import top.yukonga.miuix.kmp.glass.rememberGlassPopupAnchor
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.glass.ChevronForward
import top.yukonga.miuix.kmp.icon.glass.GridView
import top.yukonga.miuix.kmp.icon.glass.ClockOutline
import top.yukonga.miuix.kmp.icon.glass.Delete
import top.yukonga.miuix.kmp.icon.glass.Download
import top.yukonga.miuix.kmp.icon.glass.Edit
import top.yukonga.miuix.kmp.icon.glass.More
import top.yukonga.miuix.kmp.icon.glass.Pin
import top.yukonga.miuix.kmp.icon.glass.Processor
import top.yukonga.miuix.kmp.icon.glass.Search
import top.yukonga.miuix.kmp.icon.glass.ChevronForward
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
    activeModelLabel: String?,
    hasPermissionAttention: Boolean,
    onSearchChange: (String) -> Unit,
    onNewConversation: () -> Unit,
    onInviteRole: () -> Unit = {},
    onConversationSelected: (String) -> Unit,
    onConversationTogglePin: (ConversationSummaryUi) -> Unit,
    onConversationRename: (ConversationSummaryUi) -> Unit,
    onConversationExport: (ConversationSummaryUi) -> Unit,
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
    onOpenTools: () -> Unit,
    onOpenSkills: () -> Unit,
    onOpenScheduledTasks: () -> Unit = {},
    onOpenMcpConnectors: () -> Unit,
    onOpenKnowledge: () -> Unit,
    onOpenCharacters: () -> Unit,
    onOpenPermissions: () -> Unit,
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

                            if (!isSearching) {
                                item(key = "section-projects") {
                                    ProjectSectionHeader(onCreateProject = onCreateProject)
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
                                                },
                                                onNewConversation = {
                                                    if (project.id !in expandedProjectIds) {
                                                        expandedProjectIds = expandedProjectIds + project.id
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
                                                        onQuickDelete = { onConversationQuickDelete(conversation) },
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
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }

                            if (drawerConversations.isNotEmpty()) {
                                groups.forEachIndexed { groupIndex, group ->
                                    item(key = "section-${group.section}") {
                                        ConversationSectionHeader(
                                            group = group,
                                            isFirstSection = groupIndex == 0,
                                            hasWorkbenchAbove = !isSearching,
                                        )
                                    }
                                    items(
                                        items = group.items,
                                        key = { it.id },
                                    ) { conversation ->
                                        ConversationHistoryRow(
                                            conversation = conversation,
                                            selected = conversation.id == state.selectedConversationId,
                                            backdrop = paneBackdrop,
                                            showProjectBadge = isSearching,
                                            onClick = { onConversationSelected(conversation.id) },
                                            onTogglePin = { onConversationTogglePin(conversation) },
                                            onRename = { onConversationRename(conversation) },
                                            onExport = { onConversationExport(conversation) },
                                            onDelete = { onConversationDelete(conversation) },
                                            onQuickDelete = { onConversationQuickDelete(conversation) },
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
        WorkbenchEntry(
            icon = ConversationPaneIcons.Schedule,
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
private fun ConversationSectionHeader(
    group: ConversationDrawerGroup,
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
    val moreAnchor = rememberGlassPopupAnchor()
    var showMenu by remember { mutableStateOf(false) }
    var rowBounds by remember { mutableStateOf(Rect.Zero) }
    val rowBackground = when {
        isDraftActive -> colors.tertiaryContainer.copy(alpha = if (isDark) 0.72f else 0.90f)
        else -> Color.Transparent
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
                GlassPopup(
                    show = showMenu,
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
    onDelete: () -> Unit,
    onQuickDelete: () -> Unit,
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
    val moreAnchor = rememberGlassPopupAnchor()
    val colors = MiuixTheme.colorScheme
    val isDark = colors.surface.luminance() < 0.5f
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val deleteController = LocalDeleteParticleController.current
    val revealWidthPx = remember(density) { with(density) { 88.dp.toPx() } }
    val snapOpenThresholdPx = revealWidthPx * 0.40f
    var dragOffset by remember { mutableFloatStateOf(0f) }
    var isRevealed by remember { mutableStateOf(false) }
    var removing by remember { mutableStateOf(false) }
    val removalProgress = remember { Animatable(0f) }
    val settleTo: (Float, Boolean) -> Unit = { target, open ->
        scope.launch {
            animate(
                initialValue = dragOffset,
                targetValue = target,
                animationSpec = spring(dampingRatio = 0.84f, stiffness = 420f),
            ) { value, _ -> dragOffset = value }
            dragOffset = target
            isRevealed = open
        }
    }
    val closeReveal: () -> Unit = {
        if (!removing) settleTo(0f, false)
    }
    val startRemoval: () -> Unit = {
        if (!removing) {
            removing = true
            hapticFeedback.performHapticFeedback(HapticFeedbackType.LongPress)
            deleteController.burst(
                bounds = rowBounds.takeIf { it.width > 0f && it.height > 0f },
                seed = conversation.id.hashCode(),
            )
            scope.launch {
                removalProgress.animateTo(
                    targetValue = 1f,
                    animationSpec = tween(durationMillis = 360, easing = LinearEasing),
                )
                onQuickDelete()
            }
        }
    }

    val rowBackground = if (selected) {
        colors.tertiaryContainer.copy(alpha = if (isDark) 0.72f else 0.90f)
    } else {
        Color.Transparent
    }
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
            .clip(RoundedCornerShape(ConversationPanelMetrics.RowCornerRadius)),
    ) {
        // 左滑露出删除底板：静止时完全隐藏，划开后点按红色删除键才会真正删除，避免误滑直接删掉。
        val swipeProgress = if (revealWidthPx > 0f) {
            (-dragOffset / revealWidthPx).coerceIn(0f, 1f)
        } else {
            0f
        }
        val canTapDelete = (isRevealed || dragOffset < -1f) && !removing
        val deleteLabel = stringResource(R.string.action_delete)
        Box(
            modifier = Modifier
                .matchParentSize()
                .background(colors.error.copy(alpha = swipeProgress))
                .then(
                    if (canTapDelete) {
                        Modifier.clickable(
                            interactionSource = null,
                            indication = null,
                            onClickLabel = deleteLabel,
                            onClick = startRemoval,
                        )
                    } else {
                        Modifier
                    },
                ),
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
                .onGloballyPositioned { rowBounds = it.boundsInWindow() }
                .graphicsLayer {
                    translationX = dragOffset
                    val p = if (removing) removalProgress.value else 0f
                    alpha = (1f - p * 1.35f).coerceIn(0f, 1f)
                    scaleX = 1f - p * 0.12f
                    scaleY = 1f - p * 0.46f
                }
                .pointerInput(conversation.id, removing, selectionMode) {
                    if (removing || selectionMode) return@pointerInput
                    detectHorizontalDragGestures(
                        onHorizontalDrag = { change, dragAmount ->
                            if (removing) return@detectHorizontalDragGestures
                            val next = (dragOffset + dragAmount).coerceIn(-revealWidthPx, 0f)
                            dragOffset = next
                            if (next < 0f) change.consume()
                        },
                        onDragEnd = {
                            if (removing) return@detectHorizontalDragGestures
                            if (revealWidthPx > 0f && -dragOffset >= snapOpenThresholdPx) {
                                hapticFeedback.performHapticFeedback(HapticFeedbackType.LongPress)
                                settleTo(-revealWidthPx, true)
                            } else {
                                settleTo(0f, false)
                            }
                        },
                        onDragCancel = {
                            settleTo(if (isRevealed) -revealWidthPx else 0f, isRevealed)
                        },
                    )
                }
                .then(rowModifier)
                .combinedClickable(
                    onClick = {
                        when {
                            selectionMode -> onToggleSelect?.invoke()
                            isRevealed || dragOffset < -1f -> closeReveal()
                            else -> onClick()
                        }
                    },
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
            if (selectionMode) {
                BatchSelectionMark(selected = selectedForBatch)
                Spacer(Modifier.width(8.dp))
            }
            if (conversation.isRoleConversation) {
                val roleEmoji = conversation.roleEmoji
                if (roleEmoji != null && conversation.characterAvatarPath == null) {
                    Box(
                        modifier = Modifier
                            .size(ConversationPanelMetrics.CharacterAvatarSize)
                            .clip(CircleShape)
                            .background(colors.surfaceContainerHigh, CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = roleEmoji,
                            style = MiuixTheme.textStyles.footnote1.copy(fontSize = 13.sp),
                        )
                    }
                } else {
                    CharacterAvatar(
                        name = conversation.roleDisplayName ?: conversation.title,
                        avatarPath = conversation.characterAvatarPath,
                        size = ConversationPanelMetrics.CharacterAvatarSize,
                        shape = CircleShape,
                        borderWidth = 0.5.dp,
                        borderColor = avatarBorderColor,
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
                GlassPopup(
                    show = showActionMenu,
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

internal data class ConversationDrawerGroup(
    val section: ConversationDrawerSection,
    val items: List<ConversationSummaryUi>,
)

internal sealed interface ConversationDrawerSection {
    data object Pinned : ConversationDrawerSection
    data object Roles : ConversationDrawerSection
    data object Main : ConversationDrawerSection
}

@Composable
private fun ConversationDrawerGroup.localizedLabel(): String = when (section) {
    ConversationDrawerSection.Pinned -> stringResource(R.string.conversation_section_pinned)
    ConversationDrawerSection.Roles -> stringResource(R.string.conversation_section_roles)
    ConversationDrawerSection.Main -> stringResource(R.string.conversation_section_main)
}

// 置顶优先；角色对话与主对话按类型分节，避免两类会话混在同一条时间流里。
internal fun List<ConversationSummaryUi>.groupForDrawer(): List<ConversationDrawerGroup> {
    if (isEmpty()) return emptyList()
    val pinned = filter { it.isPinned }
    val unpinned = filterNot { it.isPinned }
    val roles = unpinned.filter { it.isRoleConversation }
    val main = unpinned.filterNot { it.isRoleConversation }
    return buildList {
        if (pinned.isNotEmpty()) add(ConversationDrawerGroup(ConversationDrawerSection.Pinned, pinned))
        if (roles.isNotEmpty()) add(ConversationDrawerGroup(ConversationDrawerSection.Roles, roles))
        if (main.isNotEmpty()) add(ConversationDrawerGroup(ConversationDrawerSection.Main, main))
    }
}
