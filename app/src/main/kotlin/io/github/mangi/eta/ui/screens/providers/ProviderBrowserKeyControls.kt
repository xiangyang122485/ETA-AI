package io.github.mangi.eta.ui.screens.providers

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.TextButton

@Composable
internal fun ProviderBrowserKeyControls(
    state: ProviderLoginState,
    enabled: Boolean,
    browserError: String?,
    onLogin: () -> Unit,
    onOpenBrowser: () -> Unit,
    onCancel: () -> Unit,
) {
    val prompt = state.prompt
    val title = "浏览器登录"
    val summary = browserError ?: state.message ?: when (state.phase) {
        ProviderLoginPhase.Authorizing -> if (prompt == null) "正在准备授权…" else "请在浏览器中完成授权"
        ProviderLoginPhase.Saving -> "正在保存配置…"
        else -> "登录 OpenRouter 后自动填入 API Key"
    }
    val busy = state.isBusy
    BasicComponent(title = title, summary = summary)
    Column(modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp)) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            if (busy) {
                if (prompt != null) {
                    TextButton(text = "打开浏览器", onClick = onOpenBrowser, modifier = Modifier.weight(1f))
                }
                TextButton(text = "取消", onClick = onCancel, modifier = Modifier.weight(1f))
            } else {
                TextButton(
                    text = "在浏览器中登录 OpenRouter",
                    enabled = enabled,
                    onClick = onLogin,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
internal fun ProviderTokenPageControls(
    enabled: Boolean,
    browserError: String?,
    onOpen: () -> Unit,
) {
    val summary = browserError ?: "在魔搭网站创建访问令牌，粘贴到上方 API Key"
    BasicComponent(title = "访问令牌", summary = summary)
    Column(modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp)) {
        TextButton(
            text = "打开访问令牌页面",
            enabled = enabled,
            onClick = onOpen,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}
