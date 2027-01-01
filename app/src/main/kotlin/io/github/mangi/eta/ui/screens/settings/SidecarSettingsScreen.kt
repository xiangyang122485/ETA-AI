package io.github.mangi.eta.ui.screens.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.terminal.LinuxEnvironmentInstallHost
import io.github.mangi.eta.agent.terminal.LinuxEnvironmentInstallState
import io.github.mangi.eta.agent.terminal.LinuxEnvironmentStart
import io.github.mangi.eta.agent.terminal.LinuxEnvironmentTarget
import io.github.mangi.eta.data.repository.LinuxEnvironmentSettingsRepository
import io.github.mangi.eta.kernel.EtaSidecarConfig
import io.github.mangi.eta.kernel.EtaSidecarManager
import io.github.mangi.eta.data.provider.DshSidecarModelSync
import io.github.mangi.eta.kernel.EtaSidecarMode
import io.github.mangi.eta.plugin.SidecarPluginConfigRepository
import io.github.mangi.eta.plugin.SidecarSettingsRepository
import io.github.mangi.eta.ui.components.DialogActions
import io.github.mangi.eta.ui.components.EtaRadioButtonPreference
import io.github.mangi.eta.ui.components.ScaffoldPage
import io.github.mangi.eta.ui.components.SecureTextField
import io.github.mangi.eta.ui.components.StatusError
import io.github.mangi.eta.ui.components.rememberDraftTextFieldState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.window.WindowDialog

/** 可选 Node 侧车辅内核的设置、Linux 托管与探活页。 */
@Composable
internal fun SidecarSettingsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val config by SidecarSettingsRepository.config.collectAsStateWithLifecycle()
    val status by EtaSidecarManager.status.collectAsStateWithLifecycle()
    val hostState by SidecarSettingsRepository.hostState.collectAsStateWithLifecycle()
    val checking by SidecarSettingsRepository.checking.collectAsStateWithLifecycle()

    var enabled by remember { mutableStateOf(config.enabled) }
    var mode by remember { mutableStateOf(config.mode) }
    var endpoint by remember { mutableStateOf(config.endpoint) }
    var allowEval by remember { mutableStateOf(config.allowScriptEval) }
    var token by remember { mutableStateOf("") }
    var tokenLoaded by remember { mutableStateOf(false) }
    var tokenVisible by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var installing by remember { mutableStateOf(false) }
    var installStage by remember { mutableStateOf<String?>(null) }
    var installPercent by remember { mutableStateOf<Int?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var plugins by remember { mutableStateOf<List<SidecarPluginPanel.PluginSummary>>(emptyList()) }
    var pluginsLoading by remember { mutableStateOf(false) }
    var pluginsReloading by remember { mutableStateOf(false) }
    var pluginMessage by remember { mutableStateOf<String?>(null) }
    var pluginsError by remember { mutableStateOf<String?>(null) }
    var configEditing by remember { mutableStateOf<SidecarPluginPanel.PluginSummary?>(null) }
    var configText by remember { mutableStateOf("") }
    var configError by remember { mutableStateOf<SidecarPluginConfigRepository.ConfigError?>(null) }
    var configSaving by remember { mutableStateOf(false) }
    var capabilitiesExpanded by remember { mutableStateOf(false) }

    val endpointField = rememberDraftTextFieldState(endpoint) { endpoint = it }
    val tokenField = rememberDraftTextFieldState(token) { token = it }
    val invalidEndpointText = stringResource(R.string.eta_sidecar_invalid_endpoint)
    val savedText = stringResource(R.string.eta_sidecar_saved)
    val builtinMode = mode == EtaSidecarMode.ETA_LINUX

    LaunchedEffect(Unit) {
        val storedToken = withContext(Dispatchers.IO) { SidecarSettingsRepository.token(context) }
        token = storedToken
        tokenLoaded = true
        if (config.enabled) {
            withContext(Dispatchers.IO) { SidecarSettingsRepository.retry(context.applicationContext) }
        }
    }

    fun apply(testOnly: Boolean) {
        if (busy || installing) return
        scope.launch {
            busy = true
            error = null
            message = null
            val normalizedEndpoint = if (builtinMode) EtaSidecarConfig.DEFAULT_ENDPOINT else endpoint.trim()
            if (!builtinMode && enabled) {
                val endpointIssue = withContext(Dispatchers.IO) {
                    SidecarSettingsRepository.validateEndpoint(normalizedEndpoint)
                }
                if (endpointIssue != null) {
                    error = invalidEndpointText
                    busy = false
                    return@launch
                }
            }
            val next = EtaSidecarConfig(
                enabled = enabled,
                mode = mode,
                endpoint = normalizedEndpoint,
                timeoutMs = config.timeoutMs,
                allowScriptEval = allowEval,
            )
            val saved = withContext(Dispatchers.IO) {
                SidecarSettingsRepository.save(
                    context.applicationContext,
                    next,
                    if (builtinMode) null else token.trim(),
                )
            }
            if (!saved) {
                error = invalidEndpointText
                busy = false
                return@launch
            }
            if (testOnly) {
                withContext(Dispatchers.IO) { SidecarSettingsRepository.retry(context.applicationContext) }
            } else {
                message = savedText
            }
            busy = false
        }
    }

    fun installNodeRuntime() {
        if (installing || busy) return
        val desiredEnabled = enabled
        val desiredMode = mode
        val desiredEndpoint = if (builtinMode) EtaSidecarConfig.DEFAULT_ENDPOINT else endpoint.trim()
        val desiredAllowEval = allowEval
        scope.launch {
            installing = true
            installStage = null
            installPercent = null
            error = null
            message = null
            val startResult = withContext(Dispatchers.IO) {
                LinuxEnvironmentInstallHost.start(
                    context.applicationContext,
                    LinuxEnvironmentSettingsRepository.current(context.applicationContext),
                    LinuxEnvironmentTarget.NODE,
                )
            }
            val jobId = when (startResult) {
                is LinuxEnvironmentStart.Started -> startResult.job.id
                is LinuxEnvironmentStart.Busy -> {
                    error = context.getString(R.string.eta_sidecar_linux_busy)
                    installing = false
                    return@launch
                }
                is LinuxEnvironmentStart.Rejected -> {
                    error = context.getString(R.string.eta_sidecar_linux_install_failed, startResult.message)
                    installing = false
                    return@launch
                }
            }
            var succeeded = false
            var failureMessage: String? = null
            while (true) {
                val response = withContext(Dispatchers.IO) { LinuxEnvironmentInstallHost.waitFor(jobId, 1500) }
                val job = response.optJSONObject("job")
                installPercent = job?.optInt("progress_percent", -1)?.takeIf { it in 0..100 }
                val step = job?.optString("step").orEmpty().takeIf(String::isNotBlank)
                val stage = job?.optString("stage").orEmpty().takeIf(String::isNotBlank)
                installStage = listOfNotNull(step, stage).joinToString(" · ").takeIf(String::isNotBlank)
                if (response.optBoolean("wait_timed_out", false)) continue
                val state = job?.optString("state").orEmpty()
                if (state == LinuxEnvironmentInstallState.SUCCEEDED.wireName) {
                    succeeded = true
                } else {
                    val failure = job?.optJSONObject("failure")
                    failureMessage = failure?.optString("message").orEmpty().takeIf(String::isNotBlank)
                        ?: state.ifBlank { "failed" }
                }
                break
            }
            installing = false
            installStage = null
            installPercent = null
            if (succeeded) {
                val next = EtaSidecarConfig(
                    enabled = desiredEnabled,
                    mode = desiredMode,
                    endpoint = desiredEndpoint,
                    timeoutMs = config.timeoutMs,
                    allowScriptEval = desiredAllowEval,
                )
                withContext(Dispatchers.IO) {
                    SidecarSettingsRepository.save(context.applicationContext, next, null)
                }
                message = context.getString(R.string.eta_sidecar_saved)
            } else {
                error = context.getString(R.string.eta_sidecar_linux_install_failed, failureMessage.orEmpty())
            }
        }
    }

    val statusText = when {
        !status.enabled -> stringResource(R.string.eta_sidecar_status_disabled)
        status.circuitOpen -> stringResource(R.string.eta_sidecar_status_circuit)
        status.available -> stringResource(R.string.eta_sidecar_status_available)
        else -> stringResource(R.string.eta_sidecar_status_unavailable)
    }

    val hostErrorText: String? = when (hostState.error) {
        "LINUX_ENVIRONMENT_NOT_READY" -> stringResource(R.string.eta_sidecar_linux_error_environment)
        "NODE_RUNTIME_MISSING" -> stringResource(R.string.eta_sidecar_linux_error_node)
        "START_TIMEOUT" -> stringResource(R.string.eta_sidecar_linux_error_timeout)
        "HOST_WRITE_FAILED", "START_FAILED" -> stringResource(
            R.string.eta_sidecar_linux_error_start,
            hostState.detail ?: hostState.error.orEmpty(),
        )
        null -> null
        else -> stringResource(R.string.eta_sidecar_linux_error_start, hostState.detail ?: hostState.error.orEmpty())
    }
    val installProgressSuffix = listOfNotNull(
        installStage,
        installPercent?.let { "$it%" },
    ).joinToString(" · ")

    fun refreshPluginList(reload: Boolean = false) {
        if (pluginsLoading) return
        scope.launch {
            pluginsLoading = true
            pluginsReloading = reload
            pluginsError = null
            if (reload) pluginMessage = null
            val method = if (reload) "plugins.reload" else "plugins.list"
            val outcome = withContext(Dispatchers.IO) {
                runCatching { EtaSidecarManager.call(SidecarPluginPanel.OWNER_ID, method, "{}") }
            }
            outcome.onSuccess { raw ->
                plugins = SidecarPluginPanel.parse(raw)
                withContext(Dispatchers.IO) {
                    runCatching { DshSidecarModelSync.syncNow() }
                }
                if (reload) pluginMessage = context.getString(R.string.eta_sidecar_plugins_reloaded)
            }.onFailure { failure ->
                pluginsError = failure.message?.take(200) ?: failure.javaClass.simpleName
            }
            pluginsLoading = false
            pluginsReloading = false
        }
    }

    fun openConfigEditor(plugin: SidecarPluginPanel.PluginSummary) {
        val ownerId = plugin.ownerId ?: return
        configError = null
        scope.launch {
            val saved = withContext(Dispatchers.IO) {
                SidecarPluginConfigRepository.overrideFor(context.applicationContext, ownerId, plugin.id)
            }.orEmpty()
            configText = saved
            configEditing = plugin
        }
    }

    fun saveConfigEditor() {
        val plugin = configEditing ?: return
        val ownerId = plugin.ownerId ?: return
        if (configSaving) return
        configSaving = true
        configError = null
        scope.launch {
            val issue = withContext(Dispatchers.IO) {
                val saveIssue = SidecarPluginConfigRepository.saveOverride(
                    context.applicationContext,
                    ownerId,
                    plugin.id,
                    configText,
                )
                if (saveIssue == null) {
                    SidecarSettingsRepository.redeployBuiltin(context.applicationContext)
                }
                saveIssue
            }
            configSaving = false
            if (issue != null) {
                configError = issue
            } else {
                configEditing = null
                pluginMessage = context.getString(R.string.eta_sidecar_plugin_config_saved)
                refreshPluginList(reload = false)
            }
        }
    }

    LaunchedEffect(status.available, status.version) {
        if (status.available) {
            refreshPluginList(reload = false)
        } else {
            plugins = emptyList()
            pluginsError = null
            pluginMessage = null
        }
    }

    ScaffoldPage(
        title = "Node 兼容",
        onBack = onBack,
        modifier = Modifier.imePadding(),
    ) {
        item(key = "eta_sidecar_enable") {
            Card(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp).padding(top = 6.dp, bottom = 12.dp),
            ) {
                SwitchPreference(
                    title = stringResource(R.string.eta_sidecar_enabled_title),
                    summary = stringResource(R.string.eta_sidecar_enabled_summary),
                    checked = enabled,
                    onCheckedChange = { enabled = it },
                )
            }
        }
        item(key = "eta_sidecar_mode") {
            SmallTitle(text = stringResource(R.string.eta_sidecar_mode_section))
            Card(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp).padding(bottom = 12.dp),
            ) {
                Column {
                    EtaRadioButtonPreference(
                        title = stringResource(R.string.eta_sidecar_mode_builtin),
                        summary = stringResource(R.string.eta_sidecar_mode_builtin_summary),
                        selected = builtinMode,
                        onClick = { mode = EtaSidecarMode.ETA_LINUX },
                    )
                    EtaRadioButtonPreference(
                        title = stringResource(R.string.eta_sidecar_mode_external),
                        summary = stringResource(R.string.eta_sidecar_mode_external_summary),
                        selected = !builtinMode,
                        onClick = { mode = EtaSidecarMode.EXTERNAL },
                    )
                }
            }
        }
        if (builtinMode) {
            item(key = "eta_sidecar_linux_host") {
                SmallTitle(text = stringResource(R.string.eta_sidecar_linux_section))
                Card(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp).padding(bottom = 12.dp),
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        HostStateRow(
                            label = stringResource(R.string.eta_sidecar_linux_env_label),
                            ready = hostState.linuxEnvironmentReady,
                        )
                        HostStateRow(
                            label = stringResource(R.string.eta_sidecar_linux_node_label),
                            ready = hostState.nodeReady,
                        )
                        HostStateRow(
                            label = stringResource(R.string.eta_sidecar_linux_process_label),
                            ready = hostState.running && hostState.error == null,
                        )
                        Text(
                            text = stringResource(R.string.eta_sidecar_linux_prepare_hint),
                            fontSize = 12.sp,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                        if (installing) {
                            Text(
                                text = stringResource(R.string.eta_sidecar_linux_installing) +
                                    if (installProgressSuffix.isNotBlank()) " $installProgressSuffix" else "",
                                fontSize = 13.sp,
                                color = MiuixTheme.colorScheme.primary,
                            )
                        }
                        if (!hostErrorText.isNullOrBlank()) {
                            Text(text = hostErrorText, fontSize = 13.sp, color = StatusError)
                        }
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            if (!hostState.nodeReady || hostState.error != null) {
                                TextButton(
                                    text = stringResource(R.string.eta_sidecar_linux_install_node),
                                    onClick = { installNodeRuntime() },
                                    enabled = !installing && !busy,
                                    colors = ButtonDefaults.textButtonColorsPrimary(),
                                    modifier = Modifier.fillMaxWidth().height(46.dp),
                                )
                            }
                            TextButton(
                                text = if (checking) "正在检测…" else stringResource(R.string.eta_sidecar_linux_retry),
                                onClick = {
                                    scope.launch {
                                        withContext(Dispatchers.IO) {
                                            SidecarSettingsRepository.retry(context.applicationContext)
                                            EtaSidecarManager.health()
                                        }
                                    }
                                },
                                enabled = !installing && !busy && !checking,
                                modifier = Modifier.fillMaxWidth().height(46.dp),
                            )
                        }
                    }
                }
            }
        } else {
            item(key = "eta_sidecar_connection") {
                SmallTitle(text = stringResource(R.string.eta_sidecar_section_connection))
                Card(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp).padding(bottom = 12.dp),
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        TextField(
                            state = endpointField,
                            lineLimits = TextFieldLineLimits.SingleLine,
                            label = stringResource(R.string.eta_sidecar_endpoint_label),
                        )
                        SecureTextField(
                            state = tokenField,
                            label = stringResource(R.string.eta_sidecar_token_label),
                            enabled = tokenLoaded,
                            visible = tokenVisible,
                            trailingIcon = {
                                IconButton(onClick = { tokenVisible = !tokenVisible }) {
                                    Icon(
                                        imageVector = if (tokenVisible) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                        contentDescription = null,
                                    )
                                }
                            },
                        )
                        Text(
                            text = stringResource(R.string.eta_sidecar_token_hint),
                            fontSize = 12.sp,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                        Text(
                            text = stringResource(R.string.eta_sidecar_setup_hint),
                            fontSize = 12.sp,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                }
            }
        }
        item(key = "eta_sidecar_eval") {
            Card(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp).padding(bottom = 12.dp),
            ) {
                SwitchPreference(
                    title = stringResource(R.string.eta_sidecar_allow_eval_title),
                    summary = stringResource(R.string.eta_sidecar_allow_eval_summary),
                    checked = allowEval,
                    onCheckedChange = { allowEval = it },
                )
            }
        }
        item(key = "eta_sidecar_status") {
            SmallTitle(text = stringResource(R.string.eta_sidecar_section_status))
            Card(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp).padding(bottom = 12.dp),
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = statusText,
                        style = MiuixTheme.textStyles.body1,
                        color = if (status.available) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onSurface,
                    )
                    if (status.available && !status.version.isNullOrBlank()) {
                        Text(
                            text = stringResource(
                                R.string.eta_sidecar_status_detail,
                                status.version.orEmpty(),
                                status.protocol ?: 0,
                            ),
                            fontSize = 13.sp,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                    if (status.available && status.capabilities.isNotEmpty()) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                text = "能力 ${status.capabilities.size} 项 · 点击${if (capabilitiesExpanded) "收起" else "展开"}",
                                fontSize = 13.sp,
                                color = MiuixTheme.colorScheme.primary,
                                modifier = Modifier.clickable { capabilitiesExpanded = !capabilitiesExpanded },
                            )
                            if (capabilitiesExpanded) {
                                Text(
                                    text = status.capabilities.sorted().joinToString("\n"),
                                    fontSize = 12.sp,
                                    lineHeight = 18.sp,
                                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                )
                            }
                        }
                    }
                    if (!status.lastError.isNullOrBlank()) {
                        Text(
                            text = stringResource(R.string.eta_sidecar_last_error, status.lastError.orEmpty()),
                            fontSize = 13.sp,
                            color = StatusError,
                        )
                    }
                    if (!error.isNullOrBlank()) {
                        Text(text = error.orEmpty(), fontSize = 13.sp, color = StatusError)
                    }
                    if (!message.isNullOrBlank()) {
                        Text(
                            text = message.orEmpty(),
                            fontSize = 13.sp,
                            color = MiuixTheme.colorScheme.primary,
                        )
                    }
                }
            }
        }
        val showSidecarPlugins = status.available &&
            (plugins.isNotEmpty() || pluginsLoading || !pluginsError.isNullOrBlank() || !pluginMessage.isNullOrBlank())
        if (showSidecarPlugins) item(key = "eta_sidecar_plugins") {
            SmallTitle(text = stringResource(R.string.eta_sidecar_plugins_section))
            Card(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp).padding(bottom = 12.dp),
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (!status.available) {
                        Text(
                            text = stringResource(R.string.eta_sidecar_plugins_unavailable),
                            fontSize = 13.sp,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    } else {
                        if (pluginsLoading) {
                            Text(
                                text = stringResource(
                                    if (pluginsReloading) R.string.eta_sidecar_plugins_reloading
                                    else R.string.eta_sidecar_plugins_loading,
                                ),
                                fontSize = 13.sp,
                                color = MiuixTheme.colorScheme.primary,
                            )
                        }
                        if (!pluginMessage.isNullOrBlank()) {
                            Text(pluginMessage.orEmpty(), fontSize = 13.sp, color = MiuixTheme.colorScheme.primary)
                        }
                        if (!pluginsError.isNullOrBlank()) {
                            Text(pluginsError.orEmpty(), fontSize = 13.sp, color = StatusError)
                        }
                        if (!pluginsLoading && plugins.isEmpty() && pluginsError.isNullOrBlank()) {
                            Text(
                                text = stringResource(R.string.eta_sidecar_plugins_empty),
                                fontSize = 13.sp,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                        }
                        plugins.forEach { plugin ->
                            SidecarPluginRow(
                                plugin = plugin,
                                onEditConfig = if (plugin.ownerId != null) {
                                    { openConfigEditor(plugin) }
                                } else null,
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            TextButton(
                                text = stringResource(R.string.eta_sidecar_plugins_refresh),
                                onClick = { refreshPluginList(reload = false) },
                                enabled = !pluginsLoading && !busy && !installing,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(
                                text = stringResource(R.string.eta_sidecar_plugins_reload),
                                onClick = { refreshPluginList(reload = true) },
                                enabled = !pluginsLoading && !busy && !installing,
                                colors = ButtonDefaults.textButtonColorsPrimary(),
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }
        }
        item(key = "eta_sidecar_actions") {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp).padding(bottom = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                TextButton(
                    text = stringResource(
                        if (busy) R.string.eta_sidecar_action_saving else R.string.eta_sidecar_action_save,
                    ),
                    onClick = { apply(testOnly = false) },
                    enabled = (builtinMode || tokenLoaded) && !busy && !installing,
                    colors = ButtonDefaults.textButtonColorsPrimary(),
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    text = stringResource(R.string.eta_sidecar_action_test),
                    onClick = { apply(testOnly = true) },
                    enabled = (builtinMode || tokenLoaded) && !busy && !installing,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }

    val editingPlugin = configEditing
    if (editingPlugin != null) {
        WindowDialog(
            show = true,
            title = stringResource(R.string.eta_sidecar_plugin_config_dialog_title),
            summary = stringResource(R.string.eta_sidecar_plugin_config_dialog_summary),
            onDismissRequest = { if (!configSaving) configEditing = null },
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "${editingPlugin.name} · ${editingPlugin.id}",
                    fontSize = 12.sp,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
                TextField(
                    value = configText,
                    onValueChange = { if (!configSaving) configText = it.take(12000) },
                    minLines = 4,
                    maxLines = 10,
                    modifier = Modifier.fillMaxWidth(),
                )
                val issue = configError
                if (issue != null) {
                    Text(
                        text = stringResource(
                            when (issue) {
                                SidecarPluginConfigRepository.ConfigError.INVALID_ID -> R.string.eta_sidecar_plugin_config_error_invalid_id
                                SidecarPluginConfigRepository.ConfigError.INVALID_JSON -> R.string.eta_sidecar_plugin_config_error_invalid_json
                                SidecarPluginConfigRepository.ConfigError.NOT_OBJECT -> R.string.eta_sidecar_plugin_config_error_not_object
                                SidecarPluginConfigRepository.ConfigError.TOO_LARGE -> R.string.eta_sidecar_plugin_config_error_too_large
                            },
                        ),
                        fontSize = 12.sp,
                        color = StatusError,
                    )
                }
                DialogActions(
                    confirmText = stringResource(
                        if (configSaving) R.string.eta_sidecar_action_saving else R.string.action_confirm,
                    ),
                    confirmEnabled = !configSaving,
                    onCancel = { if (!configSaving) configEditing = null },
                    onConfirm = { saveConfigEditor() },
                )
            }
        }
    }
}

@Composable
private fun SidecarPluginRow(
    plugin: SidecarPluginPanel.PluginSummary,
    onEditConfig: (() -> Unit)? = null,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = plugin.name,
                    fontSize = 14.sp,
                    color = MiuixTheme.colorScheme.onSurface,
                )
                Text(
                    text = "${plugin.id} · v${plugin.version} · ${plugin.compat}",
                    fontSize = 11.sp,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
            Text(
                text = stringResource(
                    if (plugin.loaded) R.string.eta_sidecar_plugin_loaded else R.string.eta_sidecar_plugin_failed,
                ),
                fontSize = 12.sp,
                color = if (plugin.loaded) MiuixTheme.colorScheme.primary else StatusError,
            )
        }
        val exposed = plugin.tools.ifEmpty { plugin.methods }
        if (exposed.isNotEmpty()) {
            Text(
                text = stringResource(R.string.eta_sidecar_plugin_tools, exposed.joinToString(", ")),
                fontSize = 12.sp,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
        }
        if (plugin.promptSections.isNotEmpty()) {
            Text(
                text = stringResource(R.string.eta_sidecar_plugin_prompts, plugin.promptSections.joinToString(", ")),
                fontSize = 12.sp,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
        }
        if (plugin.configKeys.isNotEmpty()) {
            Text(
                text = stringResource(R.string.eta_sidecar_plugin_config_keys, plugin.configKeys.joinToString(", ")),
                fontSize = 12.sp,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
        }
        if (onEditConfig != null) {
            TextButton(
                text = stringResource(R.string.eta_sidecar_plugin_config_edit),
                onClick = onEditConfig,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
        Text(
            text = stringResource(
                R.string.eta_sidecar_plugin_stats,
                plugin.calls,
                plugin.failures,
                plugin.timeouts,
                plugin.lastDurationMs.toInt(),
            ),
            fontSize = 12.sp,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
        if (!plugin.error.isNullOrBlank()) {
            Text(
                text = stringResource(R.string.eta_sidecar_plugin_error, sidecarErrorLabel(plugin.error.orEmpty())),
                fontSize = 12.sp,
                color = StatusError,
            )
        } else if (!plugin.lastError.isNullOrBlank()) {
            Text(
                text = stringResource(R.string.eta_sidecar_plugin_error, sidecarErrorLabel(plugin.lastError.orEmpty())),
                fontSize = 12.sp,
                color = StatusError,
            )
        }
    }
}

@Composable
private fun HostStateRow(label: String, ready: Boolean) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = label,
            fontSize = 14.sp,
            color = MiuixTheme.colorScheme.onSurface,
        )
        Text(
            text = stringResource(
                if (ready) R.string.eta_sidecar_linux_ready else R.string.eta_sidecar_linux_missing,
            ),
            fontSize = 13.sp,
            color = if (ready) MiuixTheme.colorScheme.primary else StatusError,
        )
    }
}


private fun sidecarErrorLabel(raw: String): String {
    val code = raw.substringBefore(':').trim().uppercase()
    val friendly = when {
        code == "PLUGIN_SHADOW_FAILED" -> "插件运行隔离目录准备失败"
        code == "PLUGIN_IMPORT_FAILED" -> "插件代码加载失败，可能缺少兼容依赖"
        code.startsWith("PLUGIN_SETUP_TIMEOUT") || code == "PLUGIN_TIMEOUT" -> "插件启动超时"
        code == "PLUGIN_SERVICE_UNAVAILABLE" -> "插件依赖的宿主服务不可用"
        code == "PLUGIN_SERVICE_UNDECLARED" -> "插件声明了未提供的服务"
        else -> raw
    }
    return if (friendly == raw) raw else "$friendly（$raw）"
}
