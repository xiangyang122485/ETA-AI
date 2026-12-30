package io.github.mangi.eta.ui.screens.team

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.EtaApp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.team.SuperAgentMission
import io.github.mangi.eta.agent.team.SuperAgentRepository
import io.github.mangi.eta.agent.team.SuperAgentStatus
import io.github.mangi.eta.agent.subagent.SubagentProfile
import io.github.mangi.eta.agent.team.TeamBoardRepository
import io.github.mangi.eta.agent.team.TeamBoardSnapshot
import io.github.mangi.eta.agent.team.TeamTaskStatus
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.data.repository.RuntimeConfigRepository
import io.github.mangi.eta.ui.components.DialogActions
import io.github.mangi.eta.ui.components.ScaffoldPage
import io.github.mangi.eta.ui.components.TopBarActionButton
import io.github.mangi.eta.ui.components.currentGlassOverlayBackdrop
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Surface
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.glass.GlassDialog
import top.yukonga.miuix.kmp.glass.GlassTextField
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.glass.Refresh
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

private class MissionDraft {
    val title = TextFieldState("")
    val objective = TextFieldState("")
}

private class TaskDraft {
    val subject = TextFieldState("")
    val description = TextFieldState("")
}

/**
 * 智能体团队与 Super Agent 管理页。
 *
 * 上半部分是团队模式开关与持久化任务板概览；下半部分创建 / 查看 Super Agent 任务。
 * 任务真正执行仍回到普通聊天会话（复用模型、权限、审批、虚拟屏与后台执行），这里不另起运行时。
 */
@Composable
internal fun AgentTeamScreen(
    onBack: () -> Unit,
    currentConversationId: String?,
    onEnsureTeamConversation: () -> String?,
    onSetConversationTeamControl: (Boolean) -> Unit,
    onStartSuperAgent: (SuperAgentMission) -> Unit,
    onInviteToSuperAgent: (SubagentProfile) -> Unit,
    onOpenConversation: (String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val agentPrefs = remember { Prefs.localAgentPreferences() }
    val defaultTeamMode = Prefs.Keys.BOOLEAN_DEFAULTS.getValue(Prefs.Keys.AGENT_TEAM_MODE)
    var teamMode by remember(agentPrefs) {
        mutableStateOf(agentPrefs?.getBoolean(Prefs.Keys.AGENT_TEAM_MODE, defaultTeamMode) ?: defaultTeamMode)
    }
    var refreshTick by remember { mutableIntStateOf(0) }
    var boards by remember { mutableStateOf<List<TeamBoardSnapshot>>(emptyList()) }
    var missions by remember { mutableStateOf<List<SuperAgentMission>>(emptyList()) }
    var draft by remember { mutableStateOf<MissionDraft?>(null) }
    var retainedDraft by remember { mutableStateOf<MissionDraft?>(null) }
    if (draft != null) retainedDraft = draft
    var createError by remember { mutableStateOf<String?>(null) }
    var taskDraft by remember { mutableStateOf<TaskDraft?>(null) }
    var retainedTaskDraft by remember { mutableStateOf<TaskDraft?>(null) }
    if (taskDraft != null) retainedTaskDraft = taskDraft
    var taskError by remember { mutableStateOf<String?>(null) }
    var inviteOpen by remember { mutableStateOf(false) }
    val timeFormat = remember { SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()) }

    fun reload() {
        scope.launch {
            val loaded = withContext(Dispatchers.IO) {
                TeamBoardRepository.snapshots(context) to SuperAgentRepository.list(context)
            }
            boards = loaded.first
            missions = loaded.second
        }
    }

    LaunchedEffect(refreshTick) { reload() }

    val onToggleTeam: (Boolean) -> Unit = { checked ->
        val targetPrefs = agentPrefs
        if (targetPrefs != null && targetPrefs.edit().putBoolean(Prefs.Keys.AGENT_TEAM_MODE, checked).commit()) {
            teamMode = checked
            onSetConversationTeamControl(checked)
            Prefs.reconcileAgentPreferences(EtaApp.serviceInstance)
            scope.launch {
                RuntimeConfigRepository.syncToRemotePreferences(EtaApp.serviceInstance)
            }
        }
    }

    ScaffoldPage(
        title = stringResource(R.string.agent_team_title),
        onBack = onBack,
        actions = {
            TopBarActionButton(
                icon = MiuixIcons.Glass.Refresh,
                contentDescription = stringResource(R.string.agent_team_refresh),
                onClick = { refreshTick += 1 },
            )
        },
        overlay = {
            val overlayBackdrop = currentGlassOverlayBackdrop()
            val activeTaskDraft = taskDraft ?: retainedTaskDraft
            GlassDialog(
                show = taskDraft != null,
                backdrop = overlayBackdrop,
                title = stringResource(R.string.agent_team_new_task_title),
                onDismissRequest = { taskDraft = null },
                onDismissFinished = { if (taskDraft == null) retainedTaskDraft = null },
            ) {
                if (activeTaskDraft != null) {
                    Column(
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 520.dp)
                            .verticalScroll(rememberScrollState()),
                    ) {
                        GlassTextField(
                            state = activeTaskDraft.subject,
                            lineLimits = TextFieldLineLimits.SingleLine,
                            label = stringResource(R.string.agent_team_task_subject),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        GlassTextField(
                            state = activeTaskDraft.description,
                            lineLimits = TextFieldLineLimits.MultiLine(minHeightInLines = 3, maxHeightInLines = 6),
                            label = stringResource(R.string.agent_team_task_description),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        if (currentConversationId == null) {
                            Text(
                                text = stringResource(R.string.agent_team_no_conversation_hint),
                                style = MiuixTheme.textStyles.footnote1,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                        }
                        taskError?.let { error ->
                            Text(
                                text = error,
                                style = MiuixTheme.textStyles.footnote1,
                                color = MiuixTheme.colorScheme.error,
                            )
                        }
                        Spacer(modifier = Modifier.height(4.dp))
                        DialogActions(
                            confirmText = stringResource(R.string.agent_team_task_create),
                            onCancel = { taskDraft = null },
                            onConfirm = {
                                val subject = activeTaskDraft.subject.text.toString().trim()
                                if (subject.isEmpty()) {
                                    taskError = context.getString(R.string.agent_team_task_subject_required)
                                } else {
                                    val conversationId = currentConversationId ?: onEnsureTeamConversation()
                                    if (conversationId == null) {
                                        taskError = context.getString(R.string.agent_team_task_create_failed, "no conversation")
                                    } else {
                                        val now = System.currentTimeMillis()
                                        TeamBoardRepository.bindConversation(context, conversationId, conversationId, now)
                                        val result = TeamBoardRepository.apply(
                                            context = context,
                                            scopeKey = conversationId,
                                            actor = "lead",
                                            action = "create",
                                            arguments = JSONObject()
                                                .put("subject", subject)
                                                .put("description", activeTaskDraft.description.text.toString().trim()),
                                            now = now,
                                        )
                                        if (result.ok) {
                                            taskError = null
                                            taskDraft = null
                                            retainedTaskDraft = null
                                            refreshTick += 1
                                        } else {
                                            taskError = context.getString(
                                                R.string.agent_team_task_create_failed,
                                                result.message.ifBlank { result.code },
                                            )
                                        }
                                    }
                                }
                            },
                        )
                    }
                }
            }
            val activeDraft = draft ?: retainedDraft
            GlassDialog(
                show = draft != null,
                backdrop = overlayBackdrop,
                title = stringResource(R.string.agent_team_super_new_title),
                onDismissRequest = { draft = null },
                onDismissFinished = { if (draft == null) retainedDraft = null },
            ) {
                if (activeDraft != null) {
                    Column(
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 520.dp)
                            .verticalScroll(rememberScrollState()),
                    ) {
                        GlassTextField(
                            state = activeDraft.title,
                            lineLimits = TextFieldLineLimits.SingleLine,
                            label = stringResource(R.string.agent_team_super_field_title),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        GlassTextField(
                            state = activeDraft.objective,
                            lineLimits = TextFieldLineLimits.MultiLine(minHeightInLines = 4, maxHeightInLines = 8),
                            label = stringResource(R.string.agent_team_super_field_objective),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Text(
                            text = stringResource(R.string.agent_team_super_new_hint),
                            style = MiuixTheme.textStyles.footnote1,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                        createError?.let { error ->
                            Text(
                                text = error,
                                style = MiuixTheme.textStyles.footnote1,
                                color = MiuixTheme.colorScheme.error,
                            )
                        }
                        Spacer(modifier = Modifier.height(4.dp))
                        DialogActions(
                            confirmText = stringResource(R.string.agent_team_super_start),
                            onCancel = { draft = null },
                            onConfirm = {
                                val objective = activeDraft.objective.text.toString().trim()
                                if (objective.isEmpty()) {
                                    createError = context.getString(R.string.agent_team_super_objective_required)
                                } else {
                                    val mission = SuperAgentRepository.createQueued(
                                        context = context,
                                        title = activeDraft.title.text.toString().trim(),
                                        objective = objective,
                                        now = System.currentTimeMillis(),
                                    )
                                    if (mission == null) {
                                        createError = context.getString(R.string.agent_team_super_objective_required)
                                    } else {
                                        createError = null
                                        draft = null
                                        retainedDraft = null
                                        onStartSuperAgent(mission)
                                    }
                                }
                            },
                        )
                    }
                }
            }
        },
    ) {
        item(key = "team_switch") {
            SmallTitle(stringResource(R.string.agent_team_section_mode))
            Card(
                modifier = Modifier
                    .padding(horizontal = 12.dp)
                    .padding(bottom = 12.dp),
            ) {
                Column {
                    SwitchPreference(
                        title = stringResource(R.string.agent_team_mode_title),
                        summary = stringResource(R.string.agent_team_mode_summary),
                        checked = teamMode,
                        enabled = agentPrefs != null,
                        onCheckedChange = onToggleTeam,
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        TeamActionButton(
                            text = stringResource(R.string.agent_team_invite_expert),
                            onClick = { inviteOpen = true },
                            modifier = Modifier.weight(1f),
                        )
                        TeamActionButton(
                            text = stringResource(R.string.agent_team_new_team_conversation),
                            onClick = {
                                val id = onEnsureTeamConversation()
                                if (id != null) onOpenConversation(id)
                            },
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }

        item(key = "team_boards") {
            SmallTitle(stringResource(R.string.agent_team_section_boards))
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp)
                    .padding(bottom = 12.dp),
            ) {
                TextButton(
                    text = stringResource(R.string.agent_team_new_task),
                    onClick = {
                        taskError = null
                        taskDraft = TaskDraft()
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 8.dp),
                )
            }
            if (boards.isEmpty()) {
                Card(
                    modifier = Modifier
                        .padding(horizontal = 12.dp)
                        .padding(bottom = 12.dp),
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text(
                            text = stringResource(R.string.agent_team_boards_empty_title),
                            style = MiuixTheme.textStyles.body1,
                            fontWeight = FontWeight.Medium,
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = stringResource(R.string.agent_team_boards_empty_summary),
                            style = MiuixTheme.textStyles.body2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                }
            } else {
                boards.take(4).forEach { snapshot ->
                    val pending = snapshot.board.tasks.count { it.status == TeamTaskStatus.PENDING }
                    val running = snapshot.board.tasks.count { it.status == TeamTaskStatus.IN_PROGRESS }
                    val completed = snapshot.board.tasks.count { it.status == TeamTaskStatus.COMPLETED }
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp)
                            .padding(bottom = 12.dp),
                    ) {
                        Column(modifier = Modifier.padding(16.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = snapshot.conversationId?.let {
                                            stringResource(R.string.agent_team_board_conversation, it.takeLast(6))
                                        } ?: stringResource(R.string.agent_team_board_scope, snapshot.scopeKey.take(8)),
                                        style = MiuixTheme.textStyles.body1,
                                        fontWeight = FontWeight.Medium,
                                    )
                                    Text(
                                        text = stringResource(
                                            R.string.agent_team_board_counts,
                                            running, pending, completed,
                                        ) + " · " + timeFormat.format(Date(snapshot.updatedAt)),
                                        style = MiuixTheme.textStyles.footnote1,
                                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                    )
                                }
                                if (completed > 0) {
                                    TextButton(
                                        text = stringResource(R.string.agent_team_board_clear_done),
                                        onClick = {
                                            TeamBoardRepository.clearCompleted(
                                                context, snapshot.scopeKey, System.currentTimeMillis(),
                                            )
                                            refreshTick += 1
                                        },
                                    )
                                }
                            }
                            if (snapshot.invitedAgents.isNotEmpty()) {
                                Text(
                                    text = stringResource(
                                        R.string.agent_team_invited_members,
                                        snapshot.invitedAgents.joinToString("、") { agent ->
                                            agent.displayName.ifBlank { agent.name }
                                        },
                                    ),
                                    style = MiuixTheme.textStyles.footnote1,
                                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                    modifier = Modifier.padding(top = 6.dp),
                                )
                            }
                            snapshot.conversationId?.takeIf { it.isNotBlank() }?.let { conversationId ->
                                TextButton(
                                    text = stringResource(R.string.agent_team_super_open),
                                    onClick = { onOpenConversation(conversationId) },
                                )
                            }
                            snapshot.board.views().take(8).forEach { view ->
                                val owner = view.task.owner ?: stringResource(R.string.agent_team_task_unowned)
                                val statusLabel = when (view.task.status) {
                                    TeamTaskStatus.PENDING -> if (view.ready) {
                                        stringResource(R.string.agent_team_status_ready)
                                    } else {
                                        stringResource(R.string.agent_team_status_blocked)
                                    }
                                    TeamTaskStatus.IN_PROGRESS -> stringResource(R.string.agent_team_status_running)
                                    TeamTaskStatus.COMPLETED -> stringResource(R.string.agent_team_status_completed)
                                }
                                Column(modifier = Modifier.padding(top = 10.dp)) {
                                    Text(
                                        text = "${view.task.id} · ${view.task.subject}",
                                        style = MiuixTheme.textStyles.body2,
                                        fontWeight = FontWeight.Medium,
                                    )
                                    Text(
                                        text = "$statusLabel · $owner · r${view.task.revision}" +
                                            if (view.blockedBy.isNotEmpty()) {
                                                " · " + stringResource(
                                                    R.string.agent_team_task_blocked_by,
                                                    view.blockedBy.joinToString(),
                                                )
                                            } else {
                                                ""
                                            },
                                        style = MiuixTheme.textStyles.footnote1,
                                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                    )
                                    view.writeScopeWarnings.firstOrNull()?.let { warning ->
                                        Text(
                                            text = warning,
                                            style = MiuixTheme.textStyles.footnote1,
                                            color = MiuixTheme.colorScheme.error,
                                        )
                                    }
                                }
                            }
                            if (snapshot.board.tasks.size > 8) {
                                Text(
                                    text = stringResource(
                                        R.string.agent_team_board_more,
                                        snapshot.board.tasks.size - 8,
                                    ),
                                    style = MiuixTheme.textStyles.footnote1,
                                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                    modifier = Modifier.padding(top = 8.dp),
                                )
                            }
                        }
                    }
                }
            }
        }

        item(key = "super_agent") {
            SmallTitle(stringResource(R.string.agent_team_section_super))
            Card(
                modifier = Modifier
                    .padding(horizontal = 12.dp)
                    .padding(bottom = 12.dp),
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = stringResource(R.string.agent_team_super_summary),
                        style = MiuixTheme.textStyles.body2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    TextButton(
                        text = stringResource(R.string.agent_team_super_new),
                        onClick = {
                            createError = null
                            draft = MissionDraft()
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            if (missions.isEmpty()) {
                Card(
                    modifier = Modifier
                        .padding(horizontal = 12.dp)
                        .padding(bottom = 12.dp),
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text(
                            text = stringResource(R.string.agent_team_super_empty_title),
                            style = MiuixTheme.textStyles.body1,
                            fontWeight = FontWeight.Medium,
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = stringResource(R.string.agent_team_super_empty_summary),
                            style = MiuixTheme.textStyles.body2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                }
            } else {
                missions.take(6).forEach { mission ->
                    val statusLabel = when (mission.status) {
                        SuperAgentStatus.PLANNING -> stringResource(R.string.agent_team_super_status_planning)
                        SuperAgentStatus.RUNNING -> stringResource(R.string.agent_team_super_status_running)
                        SuperAgentStatus.WAITING_USER -> stringResource(R.string.agent_team_super_status_waiting)
                        SuperAgentStatus.PAUSED -> stringResource(R.string.agent_team_super_status_paused)
                        SuperAgentStatus.COMPLETED -> stringResource(R.string.agent_team_super_status_completed)
                        SuperAgentStatus.STOPPED -> stringResource(R.string.agent_team_super_status_stopped)
                        SuperAgentStatus.FAILED -> stringResource(R.string.agent_team_super_status_failed)
                    }
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp)
                            .padding(bottom = 12.dp),
                    ) {
                        Column(modifier = Modifier.padding(16.dp)) {
                            Text(
                                text = mission.title,
                                style = MiuixTheme.textStyles.body1,
                                fontWeight = FontWeight.Medium,
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = "$statusLabel · ${timeFormat.format(Date(mission.updatedAt))}",
                                style = MiuixTheme.textStyles.footnote1,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = mission.objective,
                                style = MiuixTheme.textStyles.body2,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                maxLines = 3,
                            )
                            mission.question.takeIf { it.isNotBlank() }?.let { question ->
                                Spacer(modifier = Modifier.height(6.dp))
                                Text(
                                    text = stringResource(R.string.agent_team_super_question, question),
                                    style = MiuixTheme.textStyles.body2,
                                    color = MiuixTheme.colorScheme.error,
                                    maxLines = 3,
                                )
                            }
                            mission.report.takeIf { it.isNotBlank() && mission.status == SuperAgentStatus.COMPLETED }?.let { report ->
                                Spacer(modifier = Modifier.height(6.dp))
                                Text(
                                    text = stringResource(R.string.agent_team_super_report, report.take(240)),
                                    style = MiuixTheme.textStyles.footnote1,
                                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                    maxLines = 4,
                                )
                            }
                            mission.conversationId?.takeIf { it.isNotBlank() }?.let { conversationId ->
                                Spacer(modifier = Modifier.height(6.dp))
                                TextButton(
                                    text = stringResource(R.string.agent_team_super_open),
                                    onClick = { onOpenConversation(conversationId) },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
    InviteAgentSheet(
        show = inviteOpen,
        selectedRoleId = null,
        onInviteToTeam = { profile ->
            val conversationId = currentConversationId ?: onEnsureTeamConversation()
            if (conversationId != null) {
                val now = System.currentTimeMillis()
                TeamBoardRepository.bindConversation(context, conversationId, conversationId, now)
                TeamBoardRepository.inviteAgent(
                    context = context,
                    scopeKey = conversationId,
                    conversationId = conversationId,
                    roleId = profile.name,
                    displayName = profile.displayName,
                    now = now,
                )
                refreshTick += 1
            }
            inviteOpen = false
        },
        onInviteToSuperAgent = { profile ->
            inviteOpen = false
            onInviteToSuperAgent(profile)
        },
        onDismissRequest = { inviteOpen = false },
    )
}

@Composable
private fun TeamActionButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier
            .height(46.dp)
            .clip(RoundedCornerShape(14.dp))
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(14.dp),
        color = MiuixTheme.colorScheme.surfaceContainerHigh,
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text(
                text = text,
                style = MiuixTheme.textStyles.body2,
                color = MiuixTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
