package io.github.mangi.eta.ui.screens.subagent

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.skill.SkillRuntime
import io.github.mangi.eta.agent.subagent.SubagentProfile
import io.github.mangi.eta.agent.subagent.SubagentProfileCatalog
import io.github.mangi.eta.data.repository.McpServerRepository
import io.github.mangi.eta.ui.components.DialogActions
import io.github.mangi.eta.ui.components.ScaffoldPage
import io.github.mangi.eta.ui.components.StatusError
import io.github.mangi.eta.ui.components.currentGlassOverlayBackdrop
import io.github.mangi.eta.ui.components.glassOverlayFieldBackgroundColor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.InputField
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.glass.GlassBottomSheet
import top.yukonga.miuix.kmp.glass.GlassDialog
import top.yukonga.miuix.kmp.glass.GlassTextField
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.glass.Ok
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.squircle.squircleSurface
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** 从角色目录只取角色库条目（带部门），用户自定义档案留在 Subagent 设置页。 */
internal suspend fun loadRoleLibraryProfiles(): List<SubagentProfile> = withContext(Dispatchers.IO) {
    SubagentProfileCatalog.listCustom().filter { it.group != null }
}

/** 分组顺序与工具索引一致：按条目数降序，同级按部门名。 */
internal fun List<SubagentProfile>.groupedForDisplay(): List<Pair<String, List<SubagentProfile>>> =
    groupBy { it.group.orEmpty() }
        .entries
        .sortedWith(compareByDescending<Map.Entry<String, List<SubagentProfile>>> { it.value.size }.thenBy { it.key })
        .map { it.key to it.value.sortedBy { profile -> profile.roleName.orEmpty() } }

/** 智能体配置草稿：改描述、指令、工具边界与角色绑定的模型/Skill/MCP/能力档。 */
private class RoleEditDraft(val original: SubagentProfile) {
    val description = TextFieldState(original.summary)
    val instruction = TextFieldState(original.roleInstruction)
    val tools = TextFieldState(
        original.explicitTools?.takeUnless { it == setOf("*") }?.joinToString(", ").orEmpty(),
    )
    val disallowed = TextFieldState(original.disallowedTools.joinToString(", "))
    var modelId by mutableStateOf(original.modelId)
    var skillIds by mutableStateOf(original.skillIds)
    var mcpServers by mutableStateOf(original.mcpServers)
    var disabledCapabilities by mutableStateOf(original.disabledCapabilities)

    fun setCapabilityAllowed(key: String, allowed: Boolean) {
        disabledCapabilities = if (allowed) disabledCapabilities - key else disabledCapabilities + key
    }
}

private enum class RoleChoicePicker { Model, Skills, Mcp }

/** 角色可收窄的能力档；键与 SubagentProfile.disabledCapabilities 对齐。 */
private val RoleCapabilityKeys = listOf(
    "terminal" to R.string.role_editor_cap_terminal,
    "browser" to R.string.role_editor_cap_browser,
    "device" to R.string.role_editor_cap_device,
    "sensitiveRead" to R.string.role_editor_cap_sensitive_read,
    "sensitiveAction" to R.string.role_editor_cap_sensitive_action,
    "subagent" to R.string.role_editor_cap_subagent,
)

@Composable
internal fun RoleLibraryScreen(
    onBack: () -> Unit,
    onStartChat: (String) -> Unit = {},
    onBindToCurrent: (String) -> Unit = {},
    loadModels: suspend () -> List<Pair<String, String>> = { emptyList() },
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var profiles by remember { mutableStateOf<List<SubagentProfile>>(emptyList()) }
    var query by remember { mutableStateOf("") }
    var inspectedProfile by remember { mutableStateOf<SubagentProfile?>(null) }
    var retainedProfile by remember { mutableStateOf<SubagentProfile?>(null) }
    if (inspectedProfile != null) retainedProfile = inspectedProfile
    var deleteTarget by remember { mutableStateOf<SubagentProfile?>(null) }
    var editorDraft by remember { mutableStateOf<RoleEditDraft?>(null) }
    var retainedDraft by remember { mutableStateOf<RoleEditDraft?>(null) }
    if (editorDraft != null) retainedDraft = editorDraft
    var editorError by remember { mutableStateOf<String?>(null) }
    var choicePicker by remember { mutableStateOf<RoleChoicePicker?>(null) }
    var modelChoices by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
    var skillChoices by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
    var mcpChoices by remember { mutableStateOf<List<String>>(emptyList()) }
    val saveFailedText = stringResource(R.string.subagent_settings_save_failed)

    LaunchedEffect(editorDraft != null) {
        if (editorDraft == null) return@LaunchedEffect
        modelChoices = runCatching { loadModels() }.getOrDefault(emptyList())
        skillChoices = withContext(Dispatchers.IO) {
            runCatching {
                SkillRuntime.createIndexService(context).listInstalledSkills()
                    .map { skill -> skill.id to skill.name.ifBlank { skill.id } }
            }.getOrDefault(emptyList())
        }
        mcpChoices = withContext(Dispatchers.IO) {
            runCatching { McpServerRepository.enabledServers().map { it.name } }.getOrDefault(emptyList())
        }
    }

    fun reload() {
        scope.launch { profiles = loadRoleLibraryProfiles() }
    }

    val onSaveEdit: (RoleEditDraft) -> Unit = { draft ->
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    SubagentProfileCatalog.saveCustomProfile(
                        name = draft.original.name,
                        description = draft.description.text.toString(),
                        prompt = draft.instruction.text.toString(),
                        whenToUse = draft.original.whenToUse,
                        tools = draft.tools.text.toString().split(",").map { it.trim() }.filter { it.isNotEmpty() },
                        disallowedTools = draft.disallowed.text.toString().split(",").map { it.trim() }.filter { it.isNotEmpty() },
                        roleName = draft.original.roleName,
                        group = draft.original.group,
                        emoji = draft.original.emoji,
                        modelId = draft.modelId,
                        skillIds = draft.skillIds.orEmpty().toList(),
                        mcpServers = draft.mcpServers.orEmpty().toList(),
                        disabledCapabilities = draft.disabledCapabilities.toList(),
                    )
                }
            }
            result.fold(
                onSuccess = {
                    editorDraft = null
                    editorError = null
                    reload()
                },
                onFailure = { error ->
                    editorError = error.message ?: saveFailedText
                },
            )
        }
    }

    LaunchedEffect(Unit) { reload() }

    val filtered = remember(profiles, query) {
        val normalized = query.trim().lowercase()
        if (normalized.isEmpty()) emptyList() else profiles.filter { it.matchesQuery(normalized) }
    }

    ScaffoldPage(
        title = stringResource(R.string.role_library_title),
        onBack = onBack,
        overlay = {
            val overlayBackdrop = currentGlassOverlayBackdrop()
            val currentProfile = inspectedProfile ?: retainedProfile
            GlassBottomSheet(
                show = inspectedProfile != null,
                backdrop = overlayBackdrop,
                progressiveBlur = false,
                title = currentProfile?.displayName.orEmpty(),
                onDismissRequest = { inspectedProfile = null },
                onDismissFinished = { if (inspectedProfile == null) retainedProfile = null },
            ) { innerPadding ->
                if (currentProfile != null) {
                    SubagentProfileDetailContent(
                        profile = currentProfile,
                        contentPadding = innerPadding,
                        onChat = { onStartChat(currentProfile.name) },
                        onBindCurrent = { onBindToCurrent(currentProfile.name) },
                        onEdit = {
                            editorError = null
                            editorDraft = RoleEditDraft(currentProfile)
                            inspectedProfile = null
                        },
                        onDelete = { deleteTarget = currentProfile },
                    )
                }
            }
            GlassDialog(
                show = deleteTarget != null,
                backdrop = overlayBackdrop,
                title = stringResource(R.string.subagent_settings_delete_title),
                onDismissRequest = { deleteTarget = null },
            ) {
                val pending = deleteTarget
                if (pending != null) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        Text(
                            text = stringResource(R.string.subagent_settings_delete_confirm, pending.displayName),
                            style = MiuixTheme.textStyles.body2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                        Spacer(modifier = Modifier.height(20.dp))
                        DialogActions(
                            confirmText = stringResource(R.string.action_delete),
                            destructive = true,
                            onCancel = { deleteTarget = null },
                            onConfirm = {
                                deleteTarget = null
                                inspectedProfile = null
                                retainedProfile = null
                                scope.launch {
                                    withContext(Dispatchers.IO) {
                                        SubagentProfileCatalog.deleteCustomProfile(pending.name)
                                    }
                                    reload()
                                }
                            },
                        )
                    }
                }
            }
            val activeDraft = editorDraft ?: retainedDraft
            GlassDialog(
                show = editorDraft != null,
                backdrop = overlayBackdrop,
                title = stringResource(R.string.role_editor_title),
                onDismissRequest = { editorDraft = null },
                onDismissFinished = { if (editorDraft == null) retainedDraft = null },
            ) {
                if (activeDraft != null) {
                    Column(modifier = Modifier.fillMaxWidth().heightIn(max = 540.dp)) {
                        Column(
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f, fill = false)
                                .verticalScroll(rememberScrollState()),
                        ) {
                            Text(
                                text = listOfNotNull(
                                    activeDraft.original.emoji,
                                    activeDraft.original.displayName,
                                    activeDraft.original.name,
                                ).joinToString(" "),
                                style = MiuixTheme.textStyles.footnote1,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                            GlassTextField(
                                state = activeDraft.description,
                                lineLimits = TextFieldLineLimits.SingleLine,
                                label = stringResource(R.string.subagent_settings_field_description),
                                modifier = Modifier.fillMaxWidth(),
                            )
                            GlassTextField(
                                state = activeDraft.instruction,
                                lineLimits = TextFieldLineLimits.MultiLine(minHeightInLines = 4, maxHeightInLines = 8),
                                label = stringResource(R.string.subagent_settings_field_prompt),
                                modifier = Modifier.fillMaxWidth(),
                            )
                            GlassTextField(
                                state = activeDraft.tools,
                                lineLimits = TextFieldLineLimits.SingleLine,
                                label = stringResource(R.string.subagent_settings_field_tools),
                                modifier = Modifier.fillMaxWidth(),
                            )
                            GlassTextField(
                                state = activeDraft.disallowed,
                                lineLimits = TextFieldLineLimits.SingleLine,
                                label = stringResource(R.string.role_editor_field_denied),
                                modifier = Modifier.fillMaxWidth(),
                            )
                            val modelSummary = activeDraft.modelId?.let { id ->
                                modelChoices.firstOrNull { it.first == id }?.second ?: id
                            } ?: stringResource(R.string.role_editor_model_follow)
                            Card(modifier = Modifier.fillMaxWidth()) {
                                ArrowPreference(
                                    title = stringResource(R.string.role_editor_model_title),
                                    summary = modelSummary,
                                    onClick = { choicePicker = RoleChoicePicker.Model },
                                )
                                ArrowPreference(
                                    title = stringResource(R.string.role_editor_skills_title),
                                    summary = activeDraft.skillIds?.let {
                                        stringResource(R.string.role_editor_selected_count, it.size)
                                    } ?: stringResource(R.string.role_editor_all),
                                    onClick = { choicePicker = RoleChoicePicker.Skills },
                                )
                                ArrowPreference(
                                    title = stringResource(R.string.role_editor_mcp_title),
                                    summary = activeDraft.mcpServers?.let {
                                        stringResource(R.string.role_editor_selected_count, it.size)
                                    } ?: stringResource(R.string.role_editor_all),
                                    onClick = { choicePicker = RoleChoicePicker.Mcp },
                                )
                            }
                            Text(
                                text = stringResource(R.string.role_editor_capability_section),
                                style = MiuixTheme.textStyles.footnote1,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                            RoleCapabilityKeys.forEach { (key, titleRes) ->
                                SwitchPreference(
                                    title = stringResource(titleRes),
                                    checked = key !in activeDraft.disabledCapabilities,
                                    onCheckedChange = { activeDraft.setCapabilityAllowed(key, it) },
                                )
                            }
                            editorError?.let { err ->
                                Text(
                                    text = err,
                                    style = MiuixTheme.textStyles.footnote1,
                                    color = StatusError,
                                )
                            }
                        }
                        Spacer(modifier = Modifier.height(16.dp))
                        DialogActions(
                            confirmText = stringResource(R.string.action_save),
                            onCancel = { editorDraft = null },
                            onConfirm = { editorDraft?.let(onSaveEdit) },
                        )
                    }
                }
            }
            val picker = choicePicker
            val pickerDraft = editorDraft ?: retainedDraft
            val choiceSheetHeight =
                with(LocalDensity.current) { LocalWindowInfo.current.containerSize.height.toDp() } * 0.72f
            GlassBottomSheet(
                show = picker != null && pickerDraft != null,
                backdrop = overlayBackdrop,
                progressiveBlur = false,
                title = when (picker) {
                    RoleChoicePicker.Model -> stringResource(R.string.role_editor_model_title)
                    RoleChoicePicker.Skills -> stringResource(R.string.role_editor_skills_title)
                    RoleChoicePicker.Mcp -> stringResource(R.string.role_editor_mcp_title)
                    null -> ""
                },
                onDismissRequest = { choicePicker = null },
                insideMargin = androidx.compose.ui.unit.DpSize(0.dp, 0.dp),
            ) { _ ->
                if (picker != null && pickerDraft != null) {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(choiceSheetHeight)
                            .navigationBarsPadding(),
                    ) {
                        if (picker == RoleChoicePicker.Model) {
                            item(key = "model-follow") {
                                RolePickerRow(
                                    title = stringResource(R.string.role_editor_model_follow),
                                    subtitle = null,
                                    emoji = null,
                                    selected = pickerDraft.modelId == null,
                                    onClick = {
                                        pickerDraft.modelId = null
                                        choicePicker = null
                                    },
                                )
                            }
                            items(modelChoices, key = { "model-${it.first}" }) { (id, label) ->
                                RolePickerRow(
                                    title = label,
                                    subtitle = null,
                                    emoji = null,
                                    selected = pickerDraft.modelId == id,
                                    onClick = {
                                        pickerDraft.modelId = id
                                        choicePicker = null
                                    },
                                )
                            }
                        } else {
                            val isSkills = picker == RoleChoicePicker.Skills
                            val selection: Set<String>? =
                                if (isSkills) pickerDraft.skillIds else pickerDraft.mcpServers
                            item(key = "choice-all") {
                                RolePickerRow(
                                    title = stringResource(R.string.role_editor_all),
                                    subtitle = null,
                                    emoji = null,
                                    selected = selection == null,
                                    onClick = {
                                        if (isSkills) pickerDraft.skillIds = null
                                        else pickerDraft.mcpServers = null
                                    },
                                )
                            }
                            val choices =
                                if (isSkills) skillChoices else mcpChoices.map { it to it }
                            items(choices, key = { "${picker.name}-${it.first}" }) { (id, label) ->
                                RolePickerRow(
                                    title = label,
                                    subtitle = label.takeIf { it != id },
                                    emoji = null,
                                    selected = selection?.contains(id) == true,
                                    onClick = {
                                        val base = selection.orEmpty()
                                        val next = if (id in base) base - id else base + id
                                        val normalized = next.ifEmpty { null }
                                        if (isSkills) pickerDraft.skillIds = normalized
                                        else pickerDraft.mcpServers = normalized
                                    },
                                )
                            }
                            if (choices.isEmpty()) {
                                item(key = "choice-empty") {
                                    Text(
                                        text = stringResource(R.string.role_library_empty),
                                        style = MiuixTheme.textStyles.body2,
                                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
    ) {
        item(key = "search") {
            InputField(
                query = query,
                onQueryChange = { query = it },
                onSearch = {},
                expanded = false,
                onExpandedChange = {},
                label = stringResource(R.string.role_library_search),
                color = glassOverlayFieldBackgroundColor(),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp)
                    .padding(top = 4.dp, bottom = 8.dp),
            )
        }
        if (query.isBlank()) {
            profiles.groupedForDisplay().forEach { (group, roles) ->
                item(key = "group-$group") {
                    Column {
                        SmallTitle(group)
                        Card(
                            modifier = Modifier
                                .padding(horizontal = 12.dp)
                                .padding(bottom = 12.dp),
                        ) {
                            roles.forEach { profile ->
                                RoleLibraryRow(
                                    profile = profile,
                                    showGroup = false,
                                    onClick = { inspectedProfile = profile },
                                )
                            }
                        }
                    }
                }
            }
        } else {
            item(key = "filtered") {
                Card(
                    modifier = Modifier
                        .padding(horizontal = 12.dp)
                        .padding(bottom = 12.dp),
                ) {
                    if (filtered.isEmpty()) {
                        Text(
                            text = stringResource(R.string.role_library_empty),
                            style = MiuixTheme.textStyles.body2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 20.dp, vertical = 40.dp),
                        )
                    } else {
                        filtered.forEach { profile ->
                            RoleLibraryRow(
                                profile = profile,
                                showGroup = true,
                                onClick = { inspectedProfile = profile },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RoleLibraryRow(
    profile: SubagentProfile,
    showGroup: Boolean,
    onClick: () -> Unit,
) {
    val summary = buildString {
        if (showGroup) {
            append(profile.group.orEmpty())
            if (profile.summary.isNotBlank()) append(" · ")
        }
        append(profile.summary)
    }
    ArrowPreference(
        title = listOfNotNull(profile.emoji, profile.displayName).joinToString(" "),
        summary = summary,
        onClick = onClick,
    )
}

/**
 * 会话角色选择弹层：搜索 + 按部门分组，附「不绑定角色」。
 * 只在非角色扮演会话出现；角色扮演由人物卡决定身份。
 */
@Composable
internal fun ConversationRolePickerSheet(
    show: Boolean,
    selectedRoleId: String?,
    onSelectRole: (String?) -> Unit,
    onDismissRequest: () -> Unit,
    titleRes: Int = R.string.role_picker_title,
) {
    var profiles by remember { mutableStateOf<List<SubagentProfile>>(emptyList()) }
    var query by remember { mutableStateOf("") }
    var loaded by remember { mutableStateOf(false) }
    LaunchedEffect(show) {
        if (show) profiles = loadRoleLibraryProfiles()
        loaded = true
    }
    val normalized = query.trim().lowercase()
    var pendingRoleId: String? by remember { mutableStateOf(null) }
    val effectiveSelected = if (pendingRoleId != null) pendingRoleId else selectedRoleId
    val entries: List<Any> = remember(profiles, normalized) {
        val matched = if (normalized.isEmpty()) profiles else profiles.filter { it.matchesQuery(normalized) }
        if (normalized.isNotEmpty()) {
            listOf(ConversationRoleEntry.None) + matched
        } else {
            listOf(ConversationRoleEntry.None) + matched.groupedForDisplay().flatMap { (group, roles) ->
                listOf(ConversationRoleEntry.Header(group)) + roles
            }
        }
    }
    val density = LocalDensity.current
    val sheetHeight = with(density) { LocalWindowInfo.current.containerSize.height.toDp() } * 0.72f

    GlassBottomSheet(
        show = show,
        backdrop = currentGlassOverlayBackdrop(),
        progressiveBlur = false,
        title = stringResource(titleRes),
        onDismissRequest = onDismissRequest,
        insideMargin = androidx.compose.ui.unit.DpSize(0.dp, 0.dp),
    ) { _ ->
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .height(sheetHeight)
                .navigationBarsPadding(),
        ) {
            InputField(
                query = query,
                onQueryChange = { query = it },
                onSearch = {},
                expanded = false,
                onExpandedChange = {},
                label = stringResource(R.string.role_library_search),
                color = glassOverlayFieldBackgroundColor(),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(top = 4.dp, bottom = 8.dp),
            )
            if (loaded && profiles.isEmpty()) {
                Text(
                    text = stringResource(R.string.role_library_empty),
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 40.dp),
                )
            }
            LazyColumn(
                contentPadding = PaddingValues(top = 2.dp, bottom = 16.dp),
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) {
                items(
                    items = entries,
                    // 必须显式 else：entries 声明为 List<Any>，不穷尽的 when 会被当成语句块、整条返回 Unit，
                    // 而 Unit 不是 Bundle 可存类型，LazyList 保存状态时会直接抛异常闪退。
                    key = { entry ->
                        when (entry) {
                            is ConversationRoleEntry.None -> "none"
                            is ConversationRoleEntry.Header -> "header-${entry.group}"
                            is SubagentProfile -> "role-${entry.name}"
                            else -> "unknown-${entry.hashCode()}"
                        }
                    },
                ) { entry ->
                    when (entry) {
                        is ConversationRoleEntry.Header -> Text(
                            text = entry.group,
                            style = MiuixTheme.textStyles.footnote1,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 24.dp)
                                .padding(top = 12.dp, bottom = 4.dp),
                        )
                        is ConversationRoleEntry.None -> RolePickerRow(
                            title = stringResource(R.string.role_picker_none),
                            subtitle = null,
                            emoji = null,
                            selected = effectiveSelected == null,
                            onClick = {
                                pendingRoleId = null
                                onSelectRole(null)
                            },
                        )
                        is SubagentProfile -> RolePickerRow(
                            title = entry.displayName,
                            subtitle = listOfNotNull(entry.group, entry.name).joinToString(" · "),
                            emoji = entry.emoji,
                            selected = entry.name == effectiveSelected,
                            onClick = {
                                pendingRoleId = entry.name
                                onSelectRole(entry.name)
                            },
                        )
                    }
                }
            }
        }
    }
}

private sealed interface ConversationRoleEntry {
    data object None : ConversationRoleEntry
    data class Header(val group: String) : ConversationRoleEntry
}

@Composable
private fun RolePickerRow(
    title: String,
    subtitle: String?,
    emoji: String?,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val isDark = MiuixTheme.colorScheme.background.luminance() < 0.5f
    val containerColor = if (selected) {
        MiuixTheme.colorScheme.primary.copy(alpha = if (isDark) 0.16f else 0.08f)
    } else {
        androidx.compose.ui.graphics.Color.Transparent
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 2.dp)
            .then(
                if (selected) {
                    Modifier.squircleSurface(color = containerColor, cornerRadius = 14.dp)
                } else {
                    Modifier.clip(RoundedCornerShape(14.dp))
                },
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (!emoji.isNullOrBlank()) {
            Text(text = emoji, style = MiuixTheme.textStyles.body1)
            Spacer(modifier = Modifier.width(12.dp))
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MiuixTheme.textStyles.body1,
                color = if (selected) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (subtitle != null) {
                Text(
                    text = subtitle,
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (selected) {
            Spacer(modifier = Modifier.width(8.dp))
            Icon(
                imageVector = MiuixIcons.Glass.Ok,
                contentDescription = null,
                tint = MiuixTheme.colorScheme.primary,
                modifier = Modifier.width(18.dp),
            )
        }
    }
}
