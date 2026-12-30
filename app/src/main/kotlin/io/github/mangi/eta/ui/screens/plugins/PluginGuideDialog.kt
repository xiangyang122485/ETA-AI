package io.github.mangi.eta.ui.screens.plugins

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.R
import io.github.mangi.eta.ui.components.EtaTextButton
import io.github.mangi.eta.ui.components.EtaWindowDialog
import top.yukonga.miuix.kmp.basic.Surface
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** 插件入门引导：说明来源、安装审查、授权启用与故障排查四个阶段。 */
@Composable
internal fun PluginGuideDialog(
    show: Boolean,
    onDismiss: () -> Unit,
) {
    if (!show) return
    EtaWindowDialog(
        show = true,
        title = stringResource(R.string.plugin_guide_title),
        onDismissRequest = onDismiss,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().heightIn(max = 480.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = stringResource(R.string.plugin_guide_intro),
                style = MiuixTheme.textStyles.body2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
            GuideStep(
                number = 1,
                title = stringResource(R.string.plugin_guide_step1_title),
                body = stringResource(R.string.plugin_guide_step1_body),
            )
            GuideStep(
                number = 2,
                title = stringResource(R.string.plugin_guide_step2_title),
                body = stringResource(R.string.plugin_guide_step2_body),
            )
            GuideStep(
                number = 3,
                title = stringResource(R.string.plugin_guide_step3_title),
                body = stringResource(R.string.plugin_guide_step3_body),
            )
            GuideStep(
                number = 4,
                title = stringResource(R.string.plugin_guide_step4_title),
                body = stringResource(R.string.plugin_guide_step4_body),
            )
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MiuixTheme.colorScheme.surfaceContainerHigh,
            ) {
                Text(
                    text = stringResource(R.string.plugin_guide_safety_note),
                    modifier = Modifier.padding(12.dp),
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
        }
        EtaTextButton(
            text = stringResource(R.string.action_close),
            onClick = onDismiss,
            modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
        )
    }
}

@Composable
private fun GuideStep(
    number: Int,
    title: String,
    body: String,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Surface(
            modifier = Modifier.size(28.dp).clip(CircleShape),
            shape = CircleShape,
            color = MiuixTheme.colorScheme.primary,
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    text = number.toString(),
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onPrimary,
                )
            }
        }
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(
                text = title,
                style = MiuixTheme.textStyles.body1,
                color = MiuixTheme.colorScheme.onSurface,
            )
            Text(
                text = body,
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
        }
    }
}