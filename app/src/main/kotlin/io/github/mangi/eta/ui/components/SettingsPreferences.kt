package io.github.mangi.eta.ui.components

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.MenuBook
import androidx.compose.material.icons.rounded.AccessibilityNew
import androidx.compose.material.icons.rounded.AccountTree
import androidx.compose.material.icons.rounded.Alarm
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.ChatBubble
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.Dashboard
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.FilterAlt
import androidx.compose.material.icons.rounded.GppMaybe
import androidx.compose.material.icons.rounded.Hearing
import androidx.compose.material.icons.rounded.ImportContacts
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Inventory
import androidx.compose.material.icons.rounded.Inventory2
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.OpenInBrowser
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.Psychology
import androidx.compose.material.icons.rounded.ScreenshotMonitor
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.SettingsVoice
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Smartphone
import androidx.compose.material.icons.rounded.SupportAgent
import androidx.compose.material.icons.rounded.SwipeUp
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.TravelExplore
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.mangi.eta.BuildConfig
import io.github.mangi.eta.EtaApp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.accessibility.AccessibilityProtectionClient
import io.github.mangi.eta.agent.accessibility.AgentAccessibilityService
import io.github.mangi.eta.agent.boot.AutostartVerification
import io.github.mangi.eta.agent.model.AgentPresetCatalog
import io.github.mangi.eta.agent.model.AgentPromptPreset
import io.github.mangi.eta.config.AgentApprovalMode
import io.github.mangi.eta.config.AgentSendMode
import io.github.mangi.eta.config.LinkBrowserTarget
import io.github.mangi.eta.config.PowerAssistantTarget
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.core.DiagnosticFileLog
import io.github.mangi.eta.data.model.ReasoningEffort
import io.github.mangi.eta.data.model.enabledModel
import io.github.mangi.eta.data.repository.ProviderRepository
import io.github.mangi.eta.plugin.EtaKernel
import io.github.mangi.eta.data.repository.RuntimeConfigRepository
import io.github.mangi.eta.data.update.AppLatestRelease
import io.github.mangi.eta.data.update.AppUpdateChecker
import io.github.mangi.eta.ui.state.EnhancementSettingsHistory
import io.github.mangi.eta.ui.app.PromotedNotificationAccess
import io.github.mangi.eta.ui.state.rememberDeviceCapabilities
import io.github.mangi.eta.ui.app.requestBootAutostart
import io.github.mangi.eta.ui.components.EtaOverlayDropdownPreference
import io.github.mangi.eta.ui.components.ItemDescriptionDialog
import io.github.mangi.eta.ui.components.LanguagePreference
import io.github.mangi.eta.ui.components.DialogActions
import io.github.mangi.eta.ui.components.StatusSuccess
import io.github.mangi.eta.ui.components.StatusWarning
import io.github.mangi.eta.ui.model.AgentModelPickerProjector
import io.github.mangi.eta.ui.navigation.AppRoute
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.layout.DialogDefaults
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.OverlayDropdownPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.window.WindowDialog

@Composable
internal fun SwitchPref(
    context: Context,
    prefs: SharedPreferences?,
    title: String,
    summary: String? = null,
    key: String,
    icon: ImageVector,
    iconTint: Color,
) {
    val enabled = prefs != null
    val history = remember(context.applicationContext) { EnhancementSettingsHistory(context) }
    val default = Prefs.Keys.BOOLEAN_DEFAULTS[key] ?: true
    var checked by remember(prefs, key) {
        mutableStateOf(prefs?.getBoolean(key, default) ?: history.checked(key, default))
    }
    DisposableEffect(prefs, key) {
        val targetPrefs = prefs ?: return@DisposableEffect onDispose {}
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { changedPrefs, changedKey ->
            if (changedKey == key) {
                checked = changedPrefs.getBoolean(key, default)
            }
        }
        targetPrefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { targetPrefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    val onToggle: (Boolean) -> Unit = { value ->
        val targetPrefs = prefs
        if (targetPrefs != null) {
            if (putBooleanSync(targetPrefs, key, value)) {
                checked = value
                history.recordCommittedBoolean(key, value)
                if (key in Prefs.Keys.LOCAL_AGENT_KEYS) {
                    Prefs.reconcileAgentPreferences(EtaApp.serviceInstance)
                }
            } else {
                Toast.makeText(
                    context.applicationContext,
                    context.getString(R.string.settings_write_failed),
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }

    SwitchPreference(
        title = title,
        summary = summary,
        checked = checked,
        onCheckedChange = onToggle,
        startAction = {
            SettingsIcon(icon = icon, enabled = enabled, tint = iconTint)
        },
        enabled = enabled,
    )
}

private fun putBooleanSync(
    prefs: SharedPreferences,
    key: String,
    value: Boolean,
): Boolean =
    runCatching { prefs.edit().putBoolean(key, value).commit() }.getOrDefault(false)

private fun putStringSync(
    prefs: SharedPreferences,
    key: String,
    value: String,
): Boolean =
    runCatching { prefs.edit().putString(key, value).commit() }.getOrDefault(false)

/**
 * 「点开链接用哪个浏览器」。链接落点只由 App 自己裁决，不经过 Hook，所以读写都在本地配置里。
 */
@Composable
internal fun LinkBrowserPref(prefs: SharedPreferences?) {
    val context = LocalContext.current
    val entries = LinkBrowserTarget.entries
    var target by remember(prefs) { mutableStateOf(Prefs.linkBrowserTarget(prefs)) }
    DisposableEffect(prefs) {
        val targetPrefs = prefs ?: return@DisposableEffect onDispose {}
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { changedPrefs, key ->
            if (key == Prefs.Keys.BROWSER_LINK_TARGET) target = Prefs.linkBrowserTarget(changedPrefs)
        }
        targetPrefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { targetPrefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    val title = stringResource(R.string.settings_link_browser_title)
    val summary = stringResource(R.string.settings_link_browser_summary)
    val writeFailed = stringResource(R.string.settings_write_failed)
    val labels = entries.map { it.displayName(context) }
    DropdownRow(
        title = title,
        summary = summary,
        items = labels,
        selectedIndex = entries.indexOf(target),
        enabled = prefs != null,
        icon = { enabled ->
            DropdownRowIcon(
                icon = Icons.Rounded.OpenInBrowser,
                tint = SettingsIconColors.Blue,
                enabled = enabled,
            )
        },
        onSelectedIndexChange = { index ->
            val preferences = prefs
            val picked = entries.getOrNull(index)
            if (preferences != null && picked != null) {
                if (putStringSync(preferences, Prefs.Keys.BROWSER_LINK_TARGET, picked.persistedValue)) {
                    target = picked
                } else {
                    Toast.makeText(
                        context.applicationContext,
                        writeFailed,
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }
        },
    )
}

/**
 * 「访问审批」三档。和链接落点一样只由 App 自己裁决，读写都在本地配置里；
 * 聊天页输入框上的盾牌改的是同一个键，两处会互相刷新。
 */
@Composable
internal fun AgentApprovalPref(prefs: SharedPreferences?) {
    val context = LocalContext.current
    val writeFailed = stringResource(R.string.settings_write_failed)
    val entries = AgentApprovalMode.entries
    var mode by remember(prefs) { mutableStateOf(Prefs.agentApprovalMode(prefs)) }
    DisposableEffect(prefs) {
        val targetPrefs = prefs ?: return@DisposableEffect onDispose {}
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { changedPrefs, key ->
            if (key == Prefs.Keys.AGENT_APPROVAL_MODE) mode = Prefs.agentApprovalMode(changedPrefs)
        }
        targetPrefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { targetPrefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    DropdownRow(
        title = stringResource(R.string.agent_approval_settings_title),
        info = stringResource(R.string.agent_approval_settings_summary),
        items = entries.map { it.displayName(context) },
        selectedIndex = entries.indexOf(mode),
        enabled = prefs != null,
        icon = { enabled ->
            DropdownRowIcon(
                icon = Icons.Rounded.Shield,
                tint = SettingsIconColors.Orange,
                enabled = enabled,
            )
        },
        onSelectedIndexChange = { index ->
            val preferences = prefs
            val picked = entries.getOrNull(index)
            if (preferences != null && picked != null) {
                if (putStringSync(preferences, Prefs.Keys.AGENT_APPROVAL_MODE, picked.persistedValue)) {
                    mode = picked
                } else {
                    Toast.makeText(
                        context.applicationContext,
                        writeFailed,
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }
        },
    )
}

/**
 * 「Eta 回复期间再发消息」四档：系统默认把新消息先入队，由排队横幅逐条选择打断、引导或排队；
 * 其余三档直接按设置处理。和访问审批一样只由 App 裁决，读写都在本地配置里。
 */
@Composable
internal fun AgentSendModePref(prefs: SharedPreferences?) {
    val context = LocalContext.current
    val writeFailed = stringResource(R.string.settings_write_failed)
    val entries = AgentSendMode.entries
    var mode by remember(prefs) { mutableStateOf(Prefs.agentSendMode(prefs)) }
    DisposableEffect(prefs) {
        val targetPrefs = prefs ?: return@DisposableEffect onDispose {}
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { changedPrefs, key ->
            if (key == Prefs.Keys.AGENT_SEND_MODE) mode = Prefs.agentSendMode(changedPrefs)
        }
        targetPrefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { targetPrefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    DropdownRow(
        title = stringResource(R.string.conversation_flow_send_mode),
        summary = stringResource(mode.summaryRes()),
        info = stringResource(R.string.conversation_flow_send_mode_summary),
        items = entries.map { it.displayName(context) },
        selectedIndex = entries.indexOf(mode),
        enabled = prefs != null,
        icon = { enabled ->
            DropdownRowIcon(
                icon = Icons.Rounded.SwipeUp,
                tint = SettingsIconColors.Blue,
                enabled = enabled,
            )
        },
        onSelectedIndexChange = { index ->
            val preferences = prefs
            val picked = entries.getOrNull(index)
            if (preferences != null && picked != null) {
                if (putStringSync(preferences, Prefs.Keys.AGENT_SEND_MODE, picked.persistedValue)) {
                    mode = picked
                } else {
                    Toast.makeText(
                        context.applicationContext,
                        writeFailed,
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }
        },
    )
}

/**
 * 一段用户手写的单值配置（称呼、名字、欢迎语、长期指令）。
 * 摘要显示已保存内容的精简形式；点开弹窗保存后立刻写盘，清空即恢复默认。
 */
@Composable
internal fun AgentTextPref(
    prefs: SharedPreferences?,
    title: String,
    summary: String,
    key: String,
    icon: ImageVector,
    iconTint: Color,
    maxLength: Int,
    singleLine: Boolean,
) {
    val context = LocalContext.current
    var saved by remember(prefs, key) {
        mutableStateOf(prefs?.getString(key, "").orEmpty())
    }
    var draft by remember { mutableStateOf<String?>(null) }
    DisposableEffect(prefs, key) {
        val targetPrefs = prefs ?: return@DisposableEffect onDispose {}
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { changedPrefs, changedKey ->
            if (changedKey == key) saved = changedPrefs.getString(key, "").orEmpty()
        }
        targetPrefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { targetPrefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    val enabled = prefs != null
    val displaySummary = saved.ifBlank { stringResource(R.string.conversation_flow_not_set) }
    val writeFailed = stringResource(R.string.settings_write_failed)
    val commit: () -> Unit = {
        val preferences = prefs
        val text = draft.orEmpty().trim()
        if (preferences != null) {
            if (putStringSync(preferences, key, text)) {
                saved = text
                draft = null
            } else {
                Toast.makeText(
                    context.applicationContext,
                    writeFailed,
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }

    ArrowPreference(
        title = title,
        summary = displaySummary,
        startAction = { SettingsIcon(icon = icon, enabled = enabled, tint = iconTint) },
        enabled = enabled,
        onClick = { draft = saved },
    )

    val draftText = draft ?: return
    val counter = stringResource(R.string.conversation_flow_text_counter, draftText.length, maxLength)
    WindowDialog(
        show = true,
        cornerRadius = DialogDefaults.CornerRadius,
        title = title,
        summary = summary,
        onDismissRequest = { draft = null },
    ) {
        Column {
            TextField(
                value = draftText,
                onValueChange = { draft = it.take(maxLength) },
                singleLine = singleLine,
                maxLines = if (singleLine) 1 else 8,
                modifier = Modifier.fillMaxWidth(),
            )
            Text(
                text = counter,
                style = MiuixTheme.textStyles.footnote2,
                color = if (draftText.length >= maxLength) {
                    MiuixTheme.colorScheme.error
                } else {
                    MiuixTheme.colorScheme.onSurfaceVariantSummary
                },
                modifier = Modifier.padding(top = 6.dp),
            )
            DialogActions(
                confirmText = stringResource(R.string.action_save),
                onCancel = { draft = null },
                onConfirm = commit,
                modifier = Modifier.padding(top = 12.dp),
            )
        }
    }
}

private fun AgentSendMode.displayName(context: Context): String = context.getString(
    when (this) {
        AgentSendMode.SYSTEM -> R.string.conversation_flow_send_mode_system
        AgentSendMode.INTERRUPT -> R.string.conversation_flow_send_mode_interrupt
        AgentSendMode.QUEUE -> R.string.conversation_flow_send_mode_queue
        AgentSendMode.GUIDE -> R.string.conversation_flow_send_mode_guide
    },
)

private fun AgentSendMode.summaryRes(): Int = when (this) {
    AgentSendMode.SYSTEM -> R.string.conversation_flow_send_mode_system_summary
    AgentSendMode.INTERRUPT -> R.string.conversation_flow_send_mode_interrupt_summary
    AgentSendMode.QUEUE -> R.string.conversation_flow_send_mode_queue_summary
    AgentSendMode.GUIDE -> R.string.conversation_flow_send_mode_guide_summary
}

/**
 * 「回答风格预设」：一键切换风格指令与工具范围。和访问审批一样只由 App 裁决，读写都在本地配置里。
 * 摘要显示当前预设的作用，工具范围的变化在这里能直接看出来。
 */
@Composable
internal fun AgentPromptPresetPref(prefs: SharedPreferences?) {
    val context = LocalContext.current
    val writeFailed = stringResource(R.string.settings_write_failed)
    val entries = AgentPromptPreset.ALL
    var preset by remember(prefs) { mutableStateOf(Prefs.agentPromptPreset(prefs)) }
    DisposableEffect(prefs) {
        val targetPrefs = prefs ?: return@DisposableEffect onDispose {}
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { changedPrefs, key ->
            if (key == Prefs.Keys.AGENT_PROMPT_PRESET) preset = Prefs.agentPromptPreset(changedPrefs)
        }
        targetPrefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { targetPrefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    DropdownRow(
        title = stringResource(R.string.agent_prompt_preset_settings_title),
        info = preset.description(context),
        items = entries.map { it.displayName(context) },
        selectedIndex = entries.indexOf(preset),
        enabled = prefs != null,
        icon = { enabled ->
            DropdownRowIcon(
                icon = Icons.Rounded.AutoAwesome,
                tint = SettingsIconColors.Blue,
                enabled = enabled,
            )
        },
        onSelectedIndexChange = { index ->
            val preferences = prefs
            val picked = entries.getOrNull(index)
            if (preferences != null && picked != null) {
                if (putStringSync(preferences, Prefs.Keys.AGENT_PROMPT_PRESET, picked.id)) {
                    preset = picked
                } else {
                    Toast.makeText(
                        context.applicationContext,
                        writeFailed,
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }
        },
    )
}

/**
 * 思考内容翻译服务：只影响 UI 层的思考翻译，不参与模型请求。
 */
@Composable
internal fun ThinkingTranslationProviderPref(prefs: SharedPreferences?) {
    val context = LocalContext.current
    val writeFailed = stringResource(R.string.settings_write_failed)
    val options = listOf("auto", "bing", "google", "mymemory", "mozhi", "libretranslate")
    val labels = listOf(
        stringResource(R.string.conversation_flow_translation_provider_auto),
        stringResource(R.string.conversation_flow_translation_provider_bing),
        stringResource(R.string.conversation_flow_translation_provider_google),
        stringResource(R.string.conversation_flow_translation_provider_mymemory),
        stringResource(R.string.conversation_flow_translation_provider_mozhi),
        stringResource(R.string.conversation_flow_translation_provider_libretranslate),
    )
    var provider by remember(prefs) { mutableStateOf(Prefs.thinkingTranslationProvider(prefs)) }
    DisposableEffect(prefs) {
        val targetPrefs = prefs ?: return@DisposableEffect onDispose {}
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { changedPrefs, key ->
            if (key == Prefs.Keys.AGENT_THINKING_TRANSLATION_PROVIDER) {
                provider = Prefs.thinkingTranslationProvider(changedPrefs)
            }
        }
        targetPrefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { targetPrefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    var showInfo by remember { mutableStateOf(false) }
    EtaOverlayDropdownPreference(
        title = stringResource(R.string.conversation_flow_translation_provider),
        summary = stringResource(R.string.conversation_flow_translation_provider_summary),
        items = labels,
        selectedIndex = options.indexOf(provider).takeIf { it >= 0 } ?: 0,
        enabled = prefs != null,
        infoAction = { showInfo = true },
        startAction = {
            SettingsIcon(
                icon = Icons.Rounded.Language,
                tint = SettingsIconColors.Blue,
                enabled = prefs != null,
            )
        },
        onSelectedIndexChange = { index ->
            val picked = options.getOrNull(index)
            val targetPrefs = prefs
            if (picked != null && targetPrefs != null) {
                if (putStringSync(targetPrefs, Prefs.Keys.AGENT_THINKING_TRANSLATION_PROVIDER, picked)) {
                    provider = picked
                } else {
                    Toast.makeText(
                        context.applicationContext,
                        writeFailed,
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }
        },
    )
    if (showInfo) {
        ItemDescriptionDialog(
            show = showInfo,
            title = stringResource(R.string.conversation_flow_translation_provider),
            description = stringResource(R.string.conversation_flow_translation_provider_summary) +
                "\n\n" + stringResource(R.string.conversation_flow_translation_provider_notice),
            onDismiss = { showInfo = false },
        )
    }
}

/**
 * 默认思考强度：跟随当前选中的模型能力列出可选档位；没有能力信息时给出不可用提示。
 */
@Composable
internal fun DefaultThinkingStrengthPref(prefs: SharedPreferences?) {
    val context = LocalContext.current
    val initialProviders = remember { ProviderRepository.cachedProviders() }
    val initialProviderId = remember { RuntimeConfigRepository.cachedSelectedProviderId() }
    val initialModelId = remember { RuntimeConfigRepository.cachedSelectedModelId() }
    val providers by ProviderRepository.providersFlow().collectAsState(initial = initialProviders)
    val selectedProviderId by RuntimeConfigRepository.selectedProviderIdFlow()
        .collectAsState(initial = initialProviderId)
    val selectedModelId by RuntimeConfigRepository.selectedModelIdFlow()
        .collectAsState(initial = initialModelId)
    val pickerState = remember(providers, selectedProviderId, selectedModelId) {
        AgentModelPickerProjector.project(providers, selectedProviderId, selectedModelId)
    }
    val effectivePrimary = remember(providers, pickerState.selectedModel?.id) {
        providers.enabledModel(pickerState.selectedModel?.id)
    }
    val capabilities = remember(effectivePrimary) {
        effectivePrimary?.let { (provider, model) ->
            RuntimeConfigRepository.reasoningCapabilities(provider, model)
        }
    }
    val options = remember(capabilities) {
        capabilities?.selectableEfforts?.filter { it != ReasoningEffort.OFF }.orEmpty()
    }
    val providerDefaultLabel = stringResource(R.string.conversation_title_settings_reasoning_provider_default)
    val labels = remember(options, providerDefaultLabel, context) {
        options.map { effort ->
            when (effort) {
                ReasoningEffort.DEFAULT -> providerDefaultLabel
                else -> context.getString(reasoningEffortLabelRes(effort))
            }
        }
    }
    var savedEffort by remember(prefs) { mutableStateOf(Prefs.defaultReasoningEffort(prefs)) }
    DisposableEffect(prefs) {
        val targetPrefs = prefs ?: return@DisposableEffect onDispose {}
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { changedPrefs, key ->
            if (key == Prefs.Keys.AGENT_DEFAULT_REASONING_EFFORT) {
                savedEffort = Prefs.defaultReasoningEffort(changedPrefs)
            }
        }
        targetPrefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { targetPrefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    val effectiveSelected = remember(capabilities, savedEffort) {
        capabilities?.normalize(savedEffort) ?: ReasoningEffort.DEFAULT
    }
    val selectedIndex = remember(options, effectiveSelected) {
        options.indexOf(effectiveSelected).takeIf { it >= 0 } ?: 0
    }
    val thinkingKey = Prefs.Keys.AGENT_THINKING_ENABLED
    val thinkingFallback = Prefs.Keys.BOOLEAN_DEFAULTS[thinkingKey] ?: true
    var thinkingEnabled by remember(prefs) {
        mutableStateOf(prefs?.getBoolean(thinkingKey, thinkingFallback) ?: thinkingFallback)
    }
    DisposableEffect(prefs) {
        val targetPrefs = prefs ?: return@DisposableEffect onDispose {}
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { changedPrefs, key ->
            if (key == thinkingKey) {
                thinkingEnabled = changedPrefs.getBoolean(thinkingKey, thinkingFallback)
            }
        }
        targetPrefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { targetPrefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    val title = stringResource(R.string.settings_default_reasoning_effort)
    val enabled = prefs != null && thinkingEnabled && options.size > 1
    if (options.size > 1) {
        EtaOverlayDropdownPreference(
            title = title,
            items = labels,
            selectedIndex = selectedIndex,
            enabled = enabled,
            startAction = { SettingsIcon(icon = Icons.Rounded.Tune, tint = SettingsIconColors.Blue, enabled = enabled) },
            onSelectedIndexChange = { index ->
                val picked = options.getOrNull(index)
                val targetPrefs = prefs
                if (picked != null && targetPrefs != null) {
                    if (targetPrefs.edit().putString(Prefs.Keys.AGENT_DEFAULT_REASONING_EFFORT, picked.wireValue).commit()) {
                        savedEffort = picked
                    } else {
                        Toast.makeText(
                            context.applicationContext,
                            context.getString(R.string.settings_write_failed),
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                }
            },
        )
    } else {
        BasicComponent(
            title = title,
            summary = stringResource(R.string.conversation_title_settings_reasoning_unsupported),
            startAction = { SettingsIcon(icon = Icons.Rounded.Tune, tint = SettingsIconColors.Blue, enabled = false) },
            enabled = false,
        )
    }
}

/**
 * 新会话默认 Agent 预设：选项来自当前启用的插件贡献（含内置的标准/创造/聊天），
 * 只影响之后新建的会话，已有会话继续使用各自绑定的预设。
 */
@Composable
internal fun AgentPresetDefaultPref(prefs: SharedPreferences?) {
    val context = LocalContext.current
    val writeFailed = stringResource(R.string.settings_write_failed)
    val pluginHost = EtaKernel.pluginHost()
    val revision by (pluginHost?.surfaceRevision ?: flowOf(0L)).collectAsState(initial = 0L)
    val profiles = remember(revision) {
        AgentPresetCatalog.all().ifEmpty { listOf(AgentPresetCatalog.find(null)) }
    }
    var selectedId by remember(prefs) { mutableStateOf(Prefs.defaultAgentPresetId(prefs)) }
    DisposableEffect(prefs) {
        val targetPrefs = prefs ?: return@DisposableEffect onDispose {}
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { changedPrefs, key ->
            if (key == Prefs.Keys.AGENT_DEFAULT_AGENT_PRESET) {
                selectedId = Prefs.defaultAgentPresetId(changedPrefs)
            }
        }
        targetPrefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { targetPrefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    val selected = remember(profiles, selectedId) {
        profiles.firstOrNull { it.id == selectedId } ?: AgentPresetCatalog.find(selectedId)
    }
    val selectedIndex = profiles.indexOfFirst { it.id == selected.id }.coerceAtLeast(0)
    var showInfo by remember { mutableStateOf(false) }
    EtaOverlayDropdownPreference(
        title = stringResource(R.string.conversation_flow_default_agent_preset),
        summary = selected.description.ifBlank { stringResource(R.string.conversation_flow_default_agent_preset_summary) },
        items = profiles.map { profile ->
            if (profile.id.startsWith("plugin:")) "${profile.name} · 插件" else profile.name
        },
        selectedIndex = selectedIndex,
        enabled = prefs != null,
        infoAction = { showInfo = true },
        startAction = {
            SettingsIcon(
                icon = Icons.Rounded.AutoAwesome,
                tint = SettingsIconColors.Blue,
                enabled = prefs != null,
            )
        },
        onSelectedIndexChange = { index ->
            val picked = profiles.getOrNull(index)
            val targetPrefs = prefs
            if (picked != null && targetPrefs != null) {
                if (putStringSync(targetPrefs, Prefs.Keys.AGENT_DEFAULT_AGENT_PRESET, picked.id)) {
                    selectedId = picked.id
                } else {
                    Toast.makeText(
                        context.applicationContext,
                        writeFailed,
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }
        },
    )
    if (showInfo) {
        ItemDescriptionDialog(
            show = showInfo,
            title = stringResource(R.string.conversation_flow_default_agent_preset),
            description = stringResource(R.string.conversation_flow_default_agent_preset_summary),
            onDismiss = { showInfo = false },
        )
    }
}

@Composable
private fun DropdownRow(
    title: String,
    items: List<String>,
    selectedIndex: Int,
    enabled: Boolean,
    icon: @Composable (Boolean) -> Unit,
    onSelectedIndexChange: (Int) -> Unit,
    summary: String? = null,
    info: String? = null,
) {
    var showInfo by remember { mutableStateOf(false) }
    val openInfo: (() -> Unit)? = info?.let { { showInfo = true } }
    EtaOverlayDropdownPreference(
        title = title,
        summary = summary,
        items = items,
        selectedIndex = selectedIndex,
        startAction = { icon(enabled) },
        enabled = enabled,
        infoAction = openInfo,
        onSelectedIndexChange = onSelectedIndexChange,
    )
    if (showInfo && info != null) {
        ItemDescriptionDialog(
            show = showInfo,
            title = title,
            description = info,
            onDismiss = { showInfo = false },
        )
    }
}

@Composable
private fun DropdownRowIcon(
    icon: ImageVector,
    tint: Color,
    enabled: Boolean,
) {
    SettingsIcon(icon = icon, tint = tint, enabled = enabled)
}

private fun LinkBrowserTarget.displayName(context: Context): String = when (this) {
    LinkBrowserTarget.BUILT_IN -> context.getString(R.string.settings_link_browser_builtin)
    LinkBrowserTarget.SYSTEM -> context.getString(R.string.settings_link_browser_system)
}

private fun AgentApprovalMode.displayName(context: Context): String = context.getString(
    when (this) {
        AgentApprovalMode.ASK_EVERY -> R.string.agent_approval_mode_ask
        AgentApprovalMode.AUTO -> R.string.agent_approval_mode_auto
        AgentApprovalMode.FULL_ACCESS -> R.string.agent_approval_mode_full
    },
)

private fun AgentPromptPreset.displayName(context: Context): String = context.getString(
    when (id) {
        AgentPromptPreset.CONCISE.id -> R.string.agent_prompt_preset_concise_name
        AgentPromptPreset.RIGOROUS.id -> R.string.agent_prompt_preset_rigorous_name
        AgentPromptPreset.TECHNICAL.id -> R.string.agent_prompt_preset_technical_name
        AgentPromptPreset.LIFE.id -> R.string.agent_prompt_preset_life_name
        AgentPromptPreset.RESEARCH.id -> R.string.agent_prompt_preset_research_name
        AgentPromptPreset.CODING.id -> R.string.agent_prompt_preset_coding_name
        AgentPromptPreset.ROAST.id -> R.string.agent_prompt_preset_roast_name
        else -> R.string.agent_prompt_preset_default_name
    },
)

private fun AgentPromptPreset.description(context: Context): String = context.getString(
    when (id) {
        AgentPromptPreset.CONCISE.id -> R.string.agent_prompt_preset_concise_desc
        AgentPromptPreset.RIGOROUS.id -> R.string.agent_prompt_preset_rigorous_desc
        AgentPromptPreset.TECHNICAL.id -> R.string.agent_prompt_preset_technical_desc
        AgentPromptPreset.LIFE.id -> R.string.agent_prompt_preset_life_desc
        AgentPromptPreset.RESEARCH.id -> R.string.agent_prompt_preset_research_desc
        AgentPromptPreset.CODING.id -> R.string.agent_prompt_preset_coding_desc
        AgentPromptPreset.ROAST.id -> R.string.agent_prompt_preset_roast_desc
        else -> R.string.agent_prompt_preset_default_desc
    },
)

private fun PowerAssistantTarget.displayName(context: Context): String =
    when (this) {
        PowerAssistantTarget.OEM -> context.getString(R.string.power_assistant_system_default)
        PowerAssistantTarget.GEMINI -> "Gemini"
        PowerAssistantTarget.ETA -> "Eta"
    }

private fun isAgentAccessibilityEnabled(context: Context): Boolean {
    val expected = ComponentName(
        context,
        AgentAccessibilityService::class.java,
    ).flattenToString()
    val enabledServices = Settings.Secure.getString(
        context.contentResolver,
        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
    ).orEmpty()
    return enabledServices.split(':').any { it.equals(expected, ignoreCase = true) }
}