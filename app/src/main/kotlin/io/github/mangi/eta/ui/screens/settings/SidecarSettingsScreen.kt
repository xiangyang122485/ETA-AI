package io.github.mangi.eta.ui.screens.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.mangi.eta.R
import io.github.mangi.eta.kernel.EtaSidecarConfig
import io.github.mangi.eta.kernel.EtaSidecarManager
import io.github.mangi.eta.plugin.SidecarSettingsRepository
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

/** 可选 Node 侧车辅内核的设置与探活页。 */
@Composable
internal fun SidecarSettingsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val config by SidecarSettingsRepository.config.collectAsStateWithLifecycle()
    val status by EtaSidecarManager.status.collectAsStateWithLifecycle()

    var enabled by remember { mutableStateOf(config.enabled) }
    var endpoint by remember { mutableStateOf(config.endpoint) }
    var allowEval by remember { mutableStateOf(config.allowScriptEval) }
    var token by remember { mutableStateOf("") }
    var tokenLoaded by remember { mutableStateOf(false) }
    var tokenVisible by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }

    val endpointField = rememberDraftTextFieldState(endpoint) { endpoint = it }
    val tokenField = rememberDraftTextFieldState(token) { token = it }
    val invalidEndpointText = stringResource(R.string.eta_sidecar_invalid_endpoint)
    val savedText = stringResource(R.string.eta_sidecar_saved)

    LaunchedEffect(Unit) {
        val storedToken = withContext(Dispatchers.IO) { SidecarSettingsRepository.token(context) }
        token = storedToken
        tokenLoaded = true
        if (config.enabled) {
            withContext(Dispatchers.IO) { EtaSidecarManager.health() }
        }
    }

    fun apply(testOnly: Boolean) {
        if (busy) return
        scope.launch {
            busy = true
            error = null
            message = null
            val endpointError = if (enabled) {
                withContext(Dispatchers.IO) { SidecarSettingsRepository.validateEndpoint(endpoint) }
            } else {
                null
            }
            if (endpointError != null) {
                error = invalidEndpointText
                busy = false
                return@launch
            }
            val next = EtaSidecarConfig(
                enabled = enabled,
                endpoint = endpoint.trim(),
                timeoutMs = config.timeoutMs,
                allowScriptEval = allowEval,
            )
            val saved = withContext(Dispatchers.IO) {
                SidecarSettingsRepository.save(context, next, token.trim())
            }
            if (!saved) {
                error = invalidEndpointText
                busy = false
                return@launch
            }
            if (enabled) {
                withContext(Dispatchers.IO) { EtaSidecarManager.health() }
            }
            message = if (testOnly) null else savedText
            busy = false
        }
    }

    val statusText = when {
        !status.enabled -> stringResource(R.string.eta_sidecar_status_disabled)
        status.circuitOpen -> stringResource(R.string.eta_sidecar_status_circuit)
        status.available -> stringResource(R.string.eta_sidecar_status_available)
        else -> stringResource(R.string.eta_sidecar_status_unavailable)
    }

    ScaffoldPage(
        title = stringResource(R.string.eta_sidecar_settings_title),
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
                        Text(
                            text = stringResource(
                                R.string.eta_sidecar_status_capabilities,
                                status.capabilities.sorted().joinToString(", "),
                            ),
                            fontSize = 13.sp,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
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
                    enabled = tokenLoaded && !busy,
                    colors = ButtonDefaults.textButtonColorsPrimary(),
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    text = stringResource(R.string.eta_sidecar_action_test),
                    onClick = { apply(testOnly = true) },
                    enabled = tokenLoaded && !busy,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}
