package io.github.mangi.eta.ui.screens.team

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.subagent.SubagentProfile
import io.github.mangi.eta.ui.components.currentGlassOverlayBackdrop
import io.github.mangi.eta.ui.components.glassOverlayFieldBackgroundColor
import io.github.mangi.eta.ui.screens.subagent.loadRoleLibraryProfiles
import top.yukonga.miuix.kmp.basic.InputField
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.glass.GlassBottomSheet
import top.yukonga.miuix.kmp.squircle.squircleSurface
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 邀请智能体：选择角色后决定协作方式——加入智能体团队（登记为可派发 teammate）
 * 或交给 Super Agent 统筹（绑定角色并开启总控模式）。取代原来的“邀请角色”单角色绑定。
 */
@Composable
internal fun InviteAgentSheet(
    show: Boolean,
    selectedRoleId: String?,
    onInviteToTeam: (SubagentProfile) -> Unit,
    onInviteToSuperAgent: (SubagentProfile) -> Unit,
    onDismissRequest: () -> Unit,
) {
    var profiles by remember { mutableStateOf<List<SubagentProfile>>(emptyList()) }
    var loaded by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var forSuperAgent by remember(show) { mutableStateOf(false) }
    var selectedName by remember(show, selectedRoleId) { mutableStateOf(selectedRoleId) }

    LaunchedEffect(show) {
        if (show) {
            profiles = loadRoleLibraryProfiles()
            loaded = true
        }
    }

    val normalized = query.trim().lowercase()
    val filtered = remember(profiles, normalized) {
        if (normalized.isEmpty()) profiles else profiles.filter { it.matchesQuery(normalized) }
    }
    val chosen = profiles.firstOrNull { it.name == selectedName }
    val density = LocalDensity.current
    val sheetHeight = with(density) { LocalWindowInfo.current.containerSize.height.toDp() } * 0.78f

    GlassBottomSheet(
        show = show,
        backdrop = currentGlassOverlayBackdrop(),
        progressiveBlur = false,
        title = stringResource(R.string.agent_invite_sheet_title),
        onDismissRequest = onDismissRequest,
        insideMargin = DpSize(0.dp, 0.dp),
    ) { _ ->
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .height(sheetHeight)
                .navigationBarsPadding(),
        ) {
            Text(
                text = stringResource(R.string.agent_invite_sheet_summary),
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                modifier = Modifier.padding(horizontal = 20.dp).padding(top = 2.dp, bottom = 10.dp),
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                InviteModeCard(
                    title = stringResource(R.string.agent_invite_mode_team),
                    description = stringResource(R.string.agent_invite_mode_team_desc),
                    selected = !forSuperAgent,
                    onClick = { forSuperAgent = false },
                    modifier = Modifier.weight(1f),
                )
                InviteModeCard(
                    title = stringResource(R.string.agent_invite_mode_super),
                    description = stringResource(R.string.agent_invite_mode_super_desc),
                    selected = forSuperAgent,
                    onClick = { forSuperAgent = true },
                    modifier = Modifier.weight(1f),
                )
            }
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
                    .padding(top = 12.dp, bottom = 6.dp),
            )
            if (loaded && profiles.isEmpty()) {
                Text(
                    text = stringResource(R.string.role_library_empty),
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 32.dp),
                )
            }
            LazyColumn(
                contentPadding = PaddingValues(top = 2.dp, bottom = 12.dp),
                modifier = Modifier.weight(1f).fillMaxWidth(),
            ) {
                items(filtered, key = { it.name }) { profile ->
                    val selected = profile.name == selectedName
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 2.dp)
                            .then(
                                if (selected) Modifier.squircleSurface(
                                    color = MiuixTheme.colorScheme.primary.copy(alpha = 0.12f),
                                    cornerRadius = 14.dp,
                                ) else Modifier,
                            )
                            .clickable { selectedName = profile.name }
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (!profile.emoji.isNullOrBlank()) {
                            Text(text = profile.emoji, style = MiuixTheme.textStyles.body1)
                            Spacer(modifier = Modifier.width(10.dp))
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = profile.displayName,
                                style = MiuixTheme.textStyles.body1,
                                color = if (selected) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onSurface,
                                fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            val subtitle = listOfNotNull(profile.group, profile.name).joinToString(" · ")
                            if (subtitle.isNotBlank()) {
                                Text(
                                    text = subtitle,
                                    style = MiuixTheme.textStyles.footnote1,
                                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
            TextButton(
                text = if (forSuperAgent) {
                    stringResource(R.string.agent_invite_confirm_super)
                } else {
                    stringResource(R.string.agent_invite_confirm_team)
                },
                enabled = chosen != null,
                onClick = {
                    val profile = chosen ?: return@TextButton
                    if (forSuperAgent) onInviteToSuperAgent(profile) else onInviteToTeam(profile)
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 12.dp),
            )
        }
    }
}

@Composable
private fun InviteModeCard(
    title: String,
    description: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MiuixTheme.colorScheme
    Column(
        modifier = modifier
            .squircleSurface(
                color = if (selected) colors.primary.copy(alpha = 0.12f) else colors.surfaceContainer.copy(alpha = 0.55f),
                cornerRadius = 14.dp,
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 9.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Text(
            text = title,
            style = MiuixTheme.textStyles.body2,
            color = if (selected) colors.primary else colors.onSurface,
            fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = description,
            style = MiuixTheme.textStyles.footnote1,
            color = colors.onSurfaceVariantSummary,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
        )
    }
}