package io.github.mangi.eta.ui.app

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.notes.VivoNotesCli
import io.github.mangi.eta.ui.components.DialogActions
import io.github.mangi.eta.ui.model.NOTES_CLI_PERMISSION_ITEM_ID
import io.github.mangi.eta.ui.model.PermissionHealthItemUi
import io.github.mangi.eta.ui.model.PermissionStatusUi
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.layout.DialogDefaults
import top.yukonga.miuix.kmp.window.WindowDialog

/**
 * 便签这条来源的入口。
 *
 * 这台机器上便签的 provider 没导出、私有目录读不到，能走的只有原子笔记自带的本地 HTTP 服务；
 * 那把令牌只能在便签 App 里亲手生成，Eta 代替不了这一步，所以入口做的是"填令牌"，不是"授权"。
 */
internal fun notesCliPermissionHealthItem(context: Context): PermissionHealthItemUi? {
    if (VivoNotesCli.notesPackage(context) == null) return null
    val configured = VivoNotesCli.configured(context)
    return PermissionHealthItemUi(
        id = NOTES_CLI_PERMISSION_ITEM_ID,
        title = context.getString(R.string.permission_notes_cli_title),
        summary = context.getString(
            if (configured) R.string.permission_notes_cli_summary else R.string.permission_notes_cli_missing,
        ),
        status = if (configured) PermissionStatusUi.Available else PermissionStatusUi.Missing,
        primaryActionLabel = context.getString(R.string.permission_notes_cli_action),
    )
}

@Composable
internal fun rememberNotesCliTokenRequest(onResult: () -> Unit): () -> Unit {
    val context = LocalContext.current
    var showEditor by remember { mutableStateOf(false) }
    // 用 remember 而不是 rememberSaveable：进程被杀时系统会把 saved state 落盘，凭据不该进那里。
    var draft by remember { mutableStateOf("") }
    if (showEditor) {
        WindowDialog(
            show = true,
            cornerRadius = DialogDefaults.CornerRadius,
            title = stringResource(R.string.permission_notes_cli_title),
            summary = stringResource(R.string.permission_notes_cli_dialog),
            onDismissRequest = { showEditor = false },
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                TextField(
                    value = draft,
                    onValueChange = { draft = it },
                    label = stringResource(R.string.permission_notes_cli_field),
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            DialogActions(
                modifier = Modifier.padding(bottom = 16.dp),
                confirmText = stringResource(R.string.permission_notes_cli_save),
                onCancel = { showEditor = false },
                onConfirm = {
                    VivoNotesCli.saveToken(context, draft)
                    VivoNotesCli.dropRememberedPort(context)
                    showEditor = false
                    onResult()
                },
            )
        }
    }
    return {
        draft = ""
        showEditor = true
    }
}