package io.github.mangi.eta.ui.screens.plugins

import androidx.compose.foundation.layout.padding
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
import io.github.mangi.eta.R
import io.github.mangi.eta.plugin.PluginProviderHub
import io.github.mangi.eta.ui.components.EtaOverlayDropdownPreference
import io.github.mangi.eta.ui.components.EtaPreferenceGroup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** 统一接管中心：一处查看/切换所有核心链路的接管插件与最近失败信息。 */
@Composable
internal fun PluginProviderHubSection(revision: Long) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var states by remember { mutableStateOf<List<PluginProviderHub.State>?>(null) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(revision) {
        states = withContext(Dispatchers.IO) { PluginProviderHub.snapshot() }
    }

    SmallTitle(stringResource(R.string.provider_hub_title))
    EtaPreferenceGroup {
        val loaded = states
        if (loaded == null) {
            Text(
                text = stringResource(R.string.provider_hub_loading),
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
        } else {
            loaded.forEach { state ->
                val labels = buildList {
                    add(stringResource(R.string.provider_hub_builtin))
                    state.providers.forEach { add(it.label) }
                }
                val selectedIndex = state.providers.indexOfFirst { it.key == state.selectedKey }
                    .let { if (it >= 0) it + 1 else 0 }
                val status = when {
                    state.selectedKey.isBlank() -> null
                    !state.selectedAvailable -> stringResource(R.string.provider_hub_missing)
                    else -> stringResource(R.string.provider_hub_active)
                }
                val health = state.health?.let { health ->
                    buildList {
                        health.lastError?.let { add(context.getString(R.string.provider_hub_health_failure, it)) }
                        health.lastSuccessMs?.let { add(context.getString(R.string.provider_hub_health_success, it)) }
                    }.joinToString(" · ")
                }
                EtaOverlayDropdownPreference(
                    title = stringResource(state.domain.titleRes),
                    items = labels,
                    selectedIndex = selectedIndex,
                    summary = listOfNotNull(status, health).joinToString("\n")
                        .ifBlank { stringResource(R.string.provider_hub_builtin_note) },
                    enabled = !busy,
                    onSelectedIndexChange = { index ->
                        val targetKey = if (index == 0) "" else state.providers.getOrNull(index - 1)?.key.orEmpty()
                        scope.launch {
                            busy = true
                            val result = withContext(Dispatchers.IO) {
                                PluginProviderHub.select(state.domain, targetKey)
                            }
                            if (result.isSuccess) {
                                states = withContext(Dispatchers.IO) { PluginProviderHub.snapshot() }
                                message = context.getString(R.string.provider_hub_saved)
                            } else {
                                val failure = result.exceptionOrNull()
                                message = context.getString(
                                    R.string.provider_hub_save_failed,
                                    failure?.message ?: failure?.javaClass?.simpleName.orEmpty(),
                                )
                            }
                            busy = false
                        }
                    },
                )
            }
        }
    }
    if (states?.all { it.providers.isEmpty() } == true) {
        Text(
            text = stringResource(R.string.provider_hub_empty),
            style = MiuixTheme.textStyles.footnote1,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
        )
    }
    Text(
        text = message ?: stringResource(R.string.provider_hub_summary),
        style = MiuixTheme.textStyles.footnote1,
        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
    )
}
