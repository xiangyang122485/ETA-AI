package io.github.mangi.eta.ui.screens.tools

import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowForwardIos
import androidx.compose.material.icons.rounded.Info
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.tool.AgentToolCapabilities
import io.github.mangi.eta.agent.tool.RootRequirement
import io.github.mangi.eta.ui.components.ItemDescriptionDialog
import io.github.mangi.eta.ui.components.iconForTool
import io.github.mangi.eta.ui.model.AgentToolsAction
import io.github.mangi.eta.ui.model.ToolItemUi
import io.github.mangi.eta.ui.model.actualToolName
import io.github.mangi.eta.ui.model.toolCardAction
import io.github.mangi.eta.ui.model.toolCardRequirement
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun ToolSwitchRow(
    tool: ToolItemUi,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    rootGranted: Boolean,
    capabilities: AgentToolCapabilities,
    onAction: (AgentToolsAction) -> Unit,
    modifier: Modifier = Modifier,
) {
    var showDescription by remember(tool.id) { mutableStateOf(false) }
    val description = if (!rootGranted && tool.id == "terminal") {
        stringResource(R.string.capability_terminal_ordinary_summary)
    } else {
        tool.summary
    }
    val requirementText = toolRequirementText(tool.id, capabilities)
    val fullDescription = listOfNotNull(description, requirementText).joinToString("\n\n")
    val action = toolCardAction(tool.id, capabilities)
    val actionLabel = when (action) {
        AgentToolsAction.OpenWebToolsSettings -> stringResource(R.string.web_tools_configure_action)
        AgentToolsAction.OpenImageGenSettings -> stringResource(R.string.image_gen_configure_action)
        AgentToolsAction.OpenVideoGenSettings -> stringResource(R.string.video_gen_configure_action)
        AgentToolsAction.OpenAudioGenSettings -> stringResource(R.string.audiogen_settings_title)
        AgentToolsAction.OpenBrowser -> stringResource(R.string.action_open_browser)
        AgentToolsAction.OpenPermissions -> stringResource(R.string.tools_manage_permissions)
        AgentToolsAction.OpenEnhancements -> null
        else -> null
    }
    val iconVector = iconForTool(tool.id)

    BasicComponent(
        modifier = modifier,
        onClick = { onCheckedChange(!checked) },
        role = Role.Switch,
        startAction = {
            Box(
                modifier = Modifier
                    .padding(end = 4.dp)
                    .size(24.dp),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = iconVector,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                    tint = if (checked) {
                        MiuixTheme.colorScheme.primary
                    } else {
                        MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.65f)
                    },
                )
            }
        },
        endActions = {
            Box(
                modifier = Modifier
                    .size(28.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .clickable(role = Role.Button) { showDescription = true }
                    .align(Alignment.CenterVertically),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.Info,
                    contentDescription = stringResource(R.string.ui_description_named, tool.title),
                    modifier = Modifier.size(16.dp),
                    tint = MiuixTheme.colorScheme.onSurfaceVariantActions.copy(alpha = 0.7f),
                )
            }
            Spacer(Modifier.width(8.dp))
            Switch(
                checked = checked,
                onCheckedChange = onCheckedChange,
                modifier = Modifier.align(Alignment.CenterVertically),
            )
        },
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = tool.title,
                fontSize = MiuixTheme.textStyles.headline1.fontSize,
                fontWeight = FontWeight.Medium,
                color = MiuixTheme.colorScheme.onBackground,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (requirementText != null) {
                Box(
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .clip(RoundedCornerShape(6.dp))
                        .background(MiuixTheme.colorScheme.onSurface.copy(alpha = 0.06f))
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                ) {
                    Text(
                        text = requirementText,
                        style = MiuixTheme.textStyles.footnote1.copy(fontSize = 11.sp),
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier.basicMarquee(),
                    )
                }
            }
        }
        Text(
            text = description,
            style = MiuixTheme.textStyles.body2,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 2.dp),
        )
        if (action != null && actionLabel != null) {
            Row(
                modifier = Modifier
                    .padding(top = 4.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .clickable(role = Role.Button) { onAction(action) }
                    .padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Text(
                    text = actionLabel,
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.primary,
                    maxLines = 1,
                )
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.ArrowForwardIos,
                    contentDescription = null,
                    modifier = Modifier.size(10.dp),
                    tint = MiuixTheme.colorScheme.primary,
                )
            }
        }
    }

    ItemDescriptionDialog(
        show = showDescription,
        title = tool.title,
        description = fullDescription,
        onDismiss = { showDescription = false },
    )
}

@Composable
private fun toolRequirementText(id: String, capabilities: AgentToolCapabilities): String? {
    val requirement = toolCardRequirement(id)
    val toolName = actualToolName(id)
    val unavailableCode = capabilities.unavailableCode(toolName)
    if (toolName == "app_functions") {
        return when (unavailableCode) {
            "DEVICE_UNSUPPORTED" -> stringResource(R.string.capability_android16_required)
            "ROOT_REQUIRED" -> stringResource(R.string.capability_root_or_assistant_required)
            "NO_APP_FUNCTION_PROVIDERS" -> stringResource(R.string.capability_no_app_function_providers)
            else -> null
        }
    }
    // 说明卡的原因码来自同一张归属表：卡片上写的"要什么"必须和模型目录裁掉它的理由是同一句，
    // 不能再按 RootRequirement 那个旧标签说话——本机最高的执行身份是 adb，它跟 su 没关系。
    return when {
        unavailableCode == "ADB_IDENTITY_REQUIRED" || unavailableCode == "SHELL_IDENTITY_REQUIRED" ->
            stringResource(R.string.capability_adb_identity_required)
        // ADB 关掉不等于这条工具没救：个人数据 provider 只要有运行时权限就能用应用身份读。
        unavailableCode == "PERSONAL_DATA_PERMISSION_REQUIRED" ->
            stringResource(R.string.capability_personal_data_permission_required)
        unavailableCode == "UNSUPPORTED_ON_DEVICE" ||
            unavailableCode == "VENDOR_API_ABSENT" ||
            unavailableCode == "CLOCK_NO_EXTERNAL_ACTION" ||
            unavailableCode == "NOTES_NO_DELETE_API" -> stringResource(R.string.capability_unavailable_on_device)
        // LSPosed 是模块框架，跟 Root 授权是两码事：以前并到"需要 Root"那一行，用户会去弄错东西。
        unavailableCode == "LSPOSED_REQUIRED" -> stringResource(R.string.capability_lsposed_required)
        unavailableCode == "ROOT_REQUIRED" -> stringResource(R.string.capability_root_required)
        !capabilities.accessibilityAvailable && requirement.accessibility -> stringResource(R.string.capability_accessibility_required)
        unavailableCode == "NOTIFICATION_ACCESS_REQUIRED" -> stringResource(R.string.capability_notification_access_required)
        unavailableCode == "APP_USAGE_ACCESS_REQUIRED" -> stringResource(R.string.capability_usage_access_required)
        unavailableCode == "LOCATION_PERMISSION_REQUIRED" -> stringResource(R.string.capability_location_access_required)
        requirement.colorOs -> stringResource(R.string.capability_coloros_required)
        // 硬件档缺失（手电筒/热点这类）排在 ColorOS 之后：同码 DEVICE_UNSUPPORTED 在这里的意思是"这台机器没这个"，
        // 不能把厂商系统的说明抢走。
        unavailableCode == "DEVICE_UNSUPPORTED" -> stringResource(R.string.capability_unavailable_on_device)
        !capabilities.privilegedAvailable && requirement.rootRequirement == RootRequirement.PARTIAL ->
            stringResource(R.string.capability_adb_identity_partial)
        else -> null
    }
}
