package io.github.mangi.eta.ui

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.MenuBook
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Hub
import androidx.compose.material.icons.rounded.ImportContacts
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.rounded.Psychology
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.SportsBar
import androidx.compose.material.icons.rounded.SupportAgent
import androidx.compose.material.icons.rounded.SwipeUp
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import io.github.mangi.eta.R
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.ui.navigation.AppRoute
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.preference.ArrowPreference
import io.github.mangi.eta.ui.components.SettingsGroupCard
import io.github.mangi.eta.ui.components.SettingsIcon
import io.github.mangi.eta.ui.components.SettingsIconColors
import io.github.mangi.eta.ui.components.SwitchPref
import io.github.mangi.eta.ui.components.ScaffoldPage
import io.github.mangi.eta.ui.components.AgentTextPref
import io.github.mangi.eta.ui.components.AgentSendModePref
import io.github.mangi.eta.ui.components.AgentPromptPresetPref
import io.github.mangi.eta.ui.components.AgentApprovalPref
import io.github.mangi.eta.ui.components.AgentPresetDefaultPref
import io.github.mangi.eta.ui.components.DefaultThinkingStrengthPref
import io.github.mangi.eta.ui.components.ThinkingTranslationProviderPref



/**
 * 对话流：一次回答怎么想、上下文怎么续、用谁的口吻回答。
 *
 * 全部键都只由 App 自己消费（本地配置），不经过 Hook，所以这里不依赖 LSPosed 是否连接。
 */
@Composable
internal fun ConversationFlowSettingsScreen(
    onNavigate: (AppRoute) -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val agentPrefs = remember { Prefs.localAgentPreferences() }

    ScaffoldPage(
        title = stringResource(R.string.conversation_flow_title),
        onBack = onBack,
    ) {
        item(key = "conversation_flow_new_session") {
            SmallTitle(stringResource(R.string.conversation_flow_group_new_session))
            SettingsGroupCard {
                AgentPresetDefaultPref(prefs = agentPrefs)
            }
        }
        item(key = "conversation_flow_reply") {
            SmallTitle(stringResource(R.string.conversation_flow_group_reply))
            SettingsGroupCard {
                SwitchPref(
                    context = context,
                    prefs = agentPrefs,
                    title = stringResource(R.string.ui_deep_thinking_enabled_by_default_c032d6),
                    key = Prefs.Keys.AGENT_THINKING_ENABLED,
                    icon = Icons.Rounded.Psychology,
                    iconTint = SettingsIconColors.Blue,
                )
                DefaultThinkingStrengthPref(prefs = agentPrefs)
                SwitchPref(
                    context = context,
                    prefs = agentPrefs,
                    title = stringResource(R.string.conversation_flow_thinking_translation),
                    summary = stringResource(R.string.conversation_flow_thinking_translation_summary),
                    key = Prefs.Keys.AGENT_THINKING_TRANSLATION,
                    icon = Icons.Rounded.Language,
                    iconTint = SettingsIconColors.Blue,
                )
                ThinkingTranslationProviderPref(prefs = agentPrefs)
                AgentPromptPresetPref(prefs = agentPrefs)
                AgentApprovalPref(prefs = agentPrefs)
                SwitchPref(
                    context = context,
                    prefs = agentPrefs,
                    title = stringResource(R.string.agent_approval_auto_review_title),
                    summary = stringResource(R.string.agent_approval_auto_review_summary),
                    key = Prefs.Keys.AGENT_APPROVAL_AUTO_REVIEW,
                    icon = Icons.Rounded.Shield,
                    iconTint = SettingsIconColors.Orange,
                )
                SwitchPref(
                    context = context,
                    prefs = agentPrefs,
                    title = stringResource(R.string.chat_fast_mode_title),
                    summary = stringResource(R.string.chat_fast_mode_summary),
                    key = Prefs.Keys.AGENT_FAST_MODE,
                    icon = Icons.Rounded.Bolt,
                    iconTint = SettingsIconColors.Blue,
                )
            }
        }
        item(key = "conversation_flow_context_window") {
            SmallTitle(stringResource(R.string.conversation_flow_group_context_window))
            SettingsGroupCard {
                SwitchPref(
                    context = context,
                    prefs = agentPrefs,
                    title = stringResource(R.string.settings_auto_compaction),
                    key = Prefs.Keys.AGENT_AUTO_COMPACTION_ENABLED,
                    icon = Icons.Rounded.Layers,
                    iconTint = SettingsIconColors.Blue,
                )
                ArrowPreference(
                    title = stringResource(R.string.conversation_title_settings_title),
                    startAction = { SettingsIcon(Icons.Rounded.AutoAwesome, SettingsIconColors.Blue) },
                    onClick = { onNavigate(AppRoute.ConversationTitleSettings) },
                )
            }
        }
        item(key = "conversation_flow_context") {
            SmallTitle(stringResource(R.string.conversation_flow_group_context))
            SettingsGroupCard {
                ArrowPreference(
                    title = stringResource(R.string.ui_memory_b55ff5),
                    startAction = { SettingsIcon(Icons.AutoMirrored.Rounded.MenuBook, SettingsIconColors.Blue) },
                    onClick = { onNavigate(AppRoute.Memory) },
                )
                ArrowPreference(
                    title = stringResource(R.string.conversation_dock_characters),
                    startAction = { SettingsIcon(Icons.Rounded.SportsBar, SettingsIconColors.Orange) },
                    onClick = { onNavigate(AppRoute.Characters) },
                )
            }
        }
        item(key = "conversation_flow_identity") {
            SmallTitle(stringResource(R.string.conversation_flow_group_identity))
            SettingsGroupCard {
                AgentTextPref(
                    prefs = agentPrefs,
                    title = stringResource(R.string.conversation_flow_assistant_name),
                    summary = stringResource(R.string.conversation_flow_assistant_name_summary),
                    key = Prefs.Keys.AGENT_ASSISTANT_NAME,
                    icon = Icons.Rounded.SupportAgent,
                    iconTint = SettingsIconColors.Blue,
                    maxLength = 40,
                    singleLine = true,
                )
                AgentTextPref(
                    prefs = agentPrefs,
                    title = stringResource(R.string.conversation_flow_user_appellation),
                    summary = stringResource(R.string.conversation_flow_user_appellation_summary),
                    key = Prefs.Keys.AGENT_USER_APPELLATION,
                    icon = Icons.Rounded.SupportAgent,
                    iconTint = SettingsIconColors.Blue,
                    maxLength = 40,
                    singleLine = true,
                )
                AgentTextPref(
                    prefs = agentPrefs,
                    title = stringResource(R.string.conversation_flow_welcome_message),
                    summary = stringResource(R.string.conversation_flow_welcome_message_summary),
                    key = Prefs.Keys.AGENT_WELCOME_MESSAGE,
                    icon = Icons.Rounded.Description,
                    iconTint = SettingsIconColors.Orange,
                    maxLength = 200,
                    singleLine = false,
                )
            }
        }
        item(key = "conversation_flow_instructions") {
            SmallTitle(stringResource(R.string.conversation_flow_group_instructions))
            SettingsGroupCard {
                AgentTextPref(
                    prefs = agentPrefs,
                    title = stringResource(R.string.conversation_flow_user_instructions),
                    summary = stringResource(R.string.conversation_flow_user_instructions_summary),
                    key = Prefs.Keys.AGENT_USER_INSTRUCTIONS,
                    icon = Icons.Rounded.ImportContacts,
                    iconTint = SettingsIconColors.Orange,
                    maxLength = 4000,
                    singleLine = false,
                )
            }
        }
        item(key = "conversation_flow_composer") {
            SmallTitle(stringResource(R.string.conversation_flow_group_composer))
            SettingsGroupCard {
                SwitchPref(
                    context = context,
                    prefs = agentPrefs,
                    title = stringResource(R.string.conversation_flow_show_file_changes),
                    summary = stringResource(R.string.conversation_flow_show_file_changes_summary),
                    key = Prefs.Keys.AGENT_SHOW_FILE_CHANGES,
                    icon = Icons.Rounded.Visibility,
                    iconTint = SettingsIconColors.Blue,
                )
                AgentSendModePref(prefs = agentPrefs)
            }
        }
    }
}

