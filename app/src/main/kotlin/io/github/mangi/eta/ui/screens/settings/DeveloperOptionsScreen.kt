package io.github.mangi.eta.ui.screens.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.LifecycleResumeEffect
import io.github.mangi.eta.R
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.ui.components.EtaArrowPreference
import io.github.mangi.eta.ui.components.EtaPreferenceGroup
import io.github.mangi.eta.ui.components.ScaffoldPage
import top.yukonga.miuix.kmp.basic.SmallTitle

/**
 * 开发者选项一级菜单。提示词编辑、导入导出在二级页，后续调试项也从这里进。
 */
@Composable
internal fun DeveloperOptionsScreen(
    onBack: () -> Unit,
    onOpenPrompt: () -> Unit,
    onOpenDoctor: () -> Unit,
) {
    val context = LocalContext.current
    remember {
        Prefs.localAgentPreferences() ?: run {
            Prefs.initLocal(context.applicationContext)
            Prefs.localAgentPreferences()
        }
    }
    var customized by remember { mutableStateOf(Prefs.devCoreRulesOverride() != null) }
    LifecycleResumeEffect(Unit) {
        customized = Prefs.devCoreRulesOverride() != null
        onPauseOrDispose {}
    }

    ScaffoldPage(
        title = stringResource(R.string.settings_developer_options),
        onBack = onBack,
    ) {
        item(key = "developer_prompt_entry") {
            SmallTitle(stringResource(R.string.developer_system_prompt_title))
            EtaPreferenceGroup {
                EtaArrowPreference(
                    title = stringResource(R.string.developer_prompt_entry_title),
                    summary = stringResource(
                        if (customized) {
                            R.string.developer_prompt_entry_custom
                        } else {
                            R.string.developer_prompt_entry_builtin
                        },
                    ),
                    onClick = onOpenPrompt,
                )
            }
        }
        item(key = "developer_diagnostics_entry") {
            SmallTitle(stringResource(R.string.developer_diagnostics_title))
            EtaPreferenceGroup {
                EtaArrowPreference(
                    title = stringResource(R.string.doctor_title),
                    summary = stringResource(R.string.doctor_entry_summary),
                    onClick = onOpenDoctor,
                )
            }
        }
    }
}
