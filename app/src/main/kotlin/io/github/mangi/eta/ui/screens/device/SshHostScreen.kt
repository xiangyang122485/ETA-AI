package io.github.mangi.eta.ui.screens.device

import android.widget.Toast
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.device.SshTunnel
import io.github.mangi.eta.agent.device.StandardSsh
import io.github.mangi.eta.data.model.SshAuth
import io.github.mangi.eta.data.model.SshHost
import io.github.mangi.eta.data.repository.DeviceSpaceRepository
import io.github.mangi.eta.ui.components.EtaPreferenceDivider
import io.github.mangi.eta.ui.components.EtaPreferenceGroup
import io.github.mangi.eta.ui.components.EtaTextButton
import io.github.mangi.eta.ui.components.EtaWindowDialog
import io.github.mangi.eta.ui.components.DialogActions
import io.github.mangi.eta.ui.components.ScaffoldPage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.theme.MiuixTheme

private sealed interface SshPhase {
    data object Connecting : SshPhase
    data class Ready(val fingerprint: String) : SshPhase
    data class Failed(val message: String) : SshPhase
}

private data class SshLine(val text: String, val stderr: Boolean)

/**
 * 标准 SSH 控制台：连的是电脑自己的 OpenSSH（默认 22 端口），电脑上不需要装任何 Eta 组件。
 * 每条命令独立执行，命令之间不保留工作目录。
 */
@Composable
internal fun SshHostScreen(hostId: String, onBack: () -> Unit) {
    val hosts by DeviceSpaceRepository.sshHostsFlow().collectAsState(initial = emptyList())
    val host = hosts.firstOrNull { it.id == hostId }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    var phase by remember(hostId) { mutableStateOf<SshPhase>(SshPhase.Connecting) }
    var input by remember { mutableStateOf("") }
    var running by remember { mutableStateOf(false) }
    /** 首次连接的主机指纹：不自动信任，等用户看过再保存。 */
    var pendingFingerprint by remember(hostId) { mutableStateOf<String?>(null) }
    /** 上一条命令结束时的目录，下一条命令先 cd 回去，跨命令保留工作目录。 */
    var cwd by remember(hostId) { mutableStateOf<String?>(null) }
    val lines = remember(hostId) { mutableStateListOf<SshLine>() }
    val ssh = remember(hostId) { mutableStateOf<StandardSsh?>(null) }
    val exitFormat = stringResource(R.string.device_ssh_exit)
    val copiedText = stringResource(R.string.device_ssh_copied)
    val missingKeyText = stringResource(R.string.device_ssh_public_key_missing)
    // 添加主机时凭据可以留空，连接失败后在这里补填。
    var credentialsOpen by remember(hostId) { mutableStateOf(false) }
    var credentialSecret by remember(hostId) { mutableStateOf("") }
    var credentialBusy by remember(hostId) { mutableStateOf(false) }
    var credentialError by remember(hostId) { mutableStateOf<String?>(null) }

    suspend fun loadCwd(client: StandardSsh) {
        cwd = withContext(Dispatchers.IO) {
            val output = StringBuilder()
            runCatching {
                client.exec("pwd") { text, isStderr ->
                    if (!isStderr) output.append(text)
                }
            }
            output.toString().trim().ifBlank { null }
        }
    }

    suspend fun connect(target: SshHost) {
        phase = SshPhase.Connecting
        pendingFingerprint = null
        cwd = null
        val client = StandardSsh(
            host = target,
            password = DeviceSpaceRepository.sshPassword(target.id),
            privateKeyPem = DeviceSpaceRepository.privateKey(target.id),
        )
        try {
            val fingerprint = withContext(Dispatchers.IO) { client.connect() }
            ssh.value?.close()
            ssh.value = client
            if (target.fingerprint == null) {
                pendingFingerprint = fingerprint
            } else {
                phase = SshPhase.Ready(fingerprint)
                loadCwd(client)
            }
        } catch (failure: Exception) {
            client.close()
            phase = SshPhase.Failed(failure.message ?: failure.javaClass.simpleName)
        }
    }

    LaunchedEffect(hostId) {
        val target = host ?: return@LaunchedEffect
        connect(target)
    }

    fun run() {
        val command = input.trim()
        val client = ssh.value ?: return
        if (command.isBlank() || running) return
        lines += SshLine("$ ${host?.user}@" + (host?.host ?: "") + " $command", false)
        input = ""
        running = true
        scope.launch {
            try {
                val isCd = command == "cd" || command.startsWith("cd ")
                val wrapped = when {
                    isCd -> "$command; pwd"
                    cwd != null -> "cd ${shellQuote(cwd!!)} && { $command; }"
                    else -> command
                }
                val captured = StringBuilder()
                val code = withContext(Dispatchers.IO) {
                    client.exec(wrapped) { text, isStderr ->
                        if (isCd && !isStderr) captured.append(text)
                        lines += SshLine(text.trimEnd('\n'), isStderr)
                    }
                }
                if (isCd) {
                    captured.lineSequence()
                        .lastOrNull { it.isNotBlank() }
                        ?.trim()
                        ?.let { cwd = it }
                }
                lines += SshLine(String.format(exitFormat, code), code != 0)
            } catch (failure: Exception) {
                lines += SshLine(failure.message ?: failure.javaClass.simpleName, true)
            } finally {
                running = false
                if (lines.size > MAX_LINES) lines.subList(0, lines.size - MAX_LINES).clear()
            }
        }
    }

    ScaffoldPage(title = host?.name ?: stringResource(R.string.device_ssh_hosts_title), onBack = onBack) {
        item(key = "target") {
            EtaPreferenceGroup {
                Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
                    Text(
                        text = host?.let { "${it.user}@${it.host}:${it.port}" } ?: "",
                        style = MiuixTheme.textStyles.body2,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = when (val current = phase) {
                            SshPhase.Connecting -> if (pendingFingerprint != null) {
                                stringResource(R.string.device_ssh_awaiting_trust)
                            } else {
                                stringResource(R.string.device_ssh_connecting)
                            }
                            is SshPhase.Ready -> stringResource(R.string.device_ssh_connected, current.fingerprint)
                            is SshPhase.Failed -> current.message
                        },
                        style = MiuixTheme.textStyles.footnote2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                    if (cwd != null) {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = stringResource(R.string.device_ssh_cwd, cwd!!),
                            style = MiuixTheme.textStyles.footnote2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                }
                if (host != null) {
                    EtaPreferenceDivider()
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                    ) {
                        EtaTextButton(
                            text = stringResource(R.string.device_ssh_copy_command),
                            onClick = {
                                clipboard.setText(
                                    AnnotatedString("ssh -p ${host.port} ${host.user}@${host.host}"),
                                )
                                Toast.makeText(context, copiedText, Toast.LENGTH_SHORT).show()
                            },
                        )
                        if (host.auth == SshAuth.KEY) {
                            EtaTextButton(
                                text = stringResource(R.string.device_ssh_copy_public_key),
                                onClick = {
                                    val pem = DeviceSpaceRepository.privateKey(host.id)
                                    if (pem.isNullOrBlank()) {
                                        Toast.makeText(context, missingKeyText, Toast.LENGTH_SHORT).show()
                                    } else {
                                        scope.launch {
                                            val publicKey = withContext(Dispatchers.IO) {
                                                runCatching { SshTunnel.publicKeyOf(pem) }.getOrNull()
                                            }
                                            if (publicKey == null) {
                                                Toast.makeText(context, missingKeyText, Toast.LENGTH_SHORT).show()
                                            } else {
                                                clipboard.setText(AnnotatedString(publicKey))
                                                Toast.makeText(context, copiedText, Toast.LENGTH_SHORT).show()
                                            }
                                        }
                                    }
                                },
                            )
                        }
                        if (phase is SshPhase.Failed) {
                            EtaTextButton(
                                text = stringResource(R.string.device_ssh_credentials),
                                onClick = {
                                    credentialSecret = ""
                                    credentialError = null
                                    credentialsOpen = true
                                },
                            )
                            EtaTextButton(
                                text = stringResource(R.string.device_ssh_reconnect),
                                onClick = { scope.launch { connect(host) } },
                            )
                            EtaTextButton(
                                text = stringResource(R.string.device_ssh_remove),
                                onClick = {
                                    scope.launch {
                                        ssh.value?.close()
                                        DeviceSpaceRepository.removeSshHost(hostId)
                                        onBack()
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }
        item(key = "hint") {
            Text(
                text = stringResource(R.string.device_ssh_hint),
                style = MiuixTheme.textStyles.footnote2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 8.dp),
            )
        }
        if (lines.isNotEmpty()) {
            item(key = "output") {
                EtaPreferenceGroup {
                    Row(
                        horizontalArrangement = Arrangement.End,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                    ) {
                        EtaTextButton(
                            text = stringResource(R.string.device_ssh_copy_output),
                            onClick = {
                                clipboard.setText(
                                    AnnotatedString(lines.joinToString("\n") { it.text }),
                                )
                                Toast.makeText(context, copiedText, Toast.LENGTH_SHORT).show()
                            },
                        )
                        EtaTextButton(
                            text = stringResource(R.string.device_ssh_clear),
                            onClick = { lines.clear() },
                        )
                    }
                    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp)) {
                        lines.forEach { line ->
                            Text(
                                text = line.text,
                                style = MiuixTheme.textStyles.footnote2,
                                fontFamily = FontFamily.Monospace,
                                color = if (line.stderr) MiuixTheme.colorScheme.onSurfaceVariantSummary else MiuixTheme.colorScheme.onSurface,
                            )
                        }
                    }
                }
            }
        }
        item(key = "input") {
            Column(Modifier.fillMaxWidth().padding(top = 8.dp)) {
                TextField(
                    value = input,
                    onValueChange = { input = it },
                    label = stringResource(R.string.device_ssh_command),
                    singleLine = true,
                    enabled = phase is SshPhase.Ready && !running,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = { run() }),
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(10.dp))
                EtaTextButton(
                    text = stringResource(if (running) R.string.device_ssh_running else R.string.device_ssh_run),
                    onClick = ::run,
                    enabled = phase is SshPhase.Ready && !running,
                )
                Spacer(Modifier.height(16.dp))
            }
        }
    }

    val untrustedText = stringResource(R.string.device_ssh_untrusted)
    pendingFingerprint?.let { fingerprint ->
        EtaWindowDialog(
            show = true,
            title = stringResource(R.string.device_ssh_trust_title),
            onDismissRequest = { /* 指纹未确认前不许直接关掉连接页以外的动作 */ },
        ) {
            Column {
                Text(
                    text = fingerprint,
                    style = MiuixTheme.textStyles.body2,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                )
                Text(
                    text = stringResource(R.string.device_ssh_trust_hint),
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
                )
                DialogActions(
                    confirmText = stringResource(R.string.device_ssh_trust_confirm),
                    cancelText = stringResource(R.string.device_ssh_trust_cancel),
                    onCancel = {
                        ssh.value?.close()
                        ssh.value = null
                        pendingFingerprint = null
                        phase = SshPhase.Failed(untrustedText)
                    },
                    onConfirm = {
                        val client = ssh.value
                        if (client == null) {
                            pendingFingerprint = null
                        } else {
                            scope.launch {
                                withContext(Dispatchers.IO) {
                                    DeviceSpaceRepository.pinSshFingerprint(hostId, fingerprint)
                                }
                                pendingFingerprint = null
                                phase = SshPhase.Ready(fingerprint)
                                loadCwd(client)
                            }
                        }
                    },
                )
            }
        }
    }

    host?.let { target ->
        if (credentialsOpen) {
            EtaWindowDialog(
                show = true,
                title = stringResource(R.string.device_ssh_credentials_title),
                onDismissRequest = { if (!credentialBusy) credentialsOpen = false },
            ) {
                Column {
                    TextField(
                        value = credentialSecret,
                        onValueChange = { credentialSecret = it },
                        label = stringResource(R.string.device_ssh_secret),
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        text = stringResource(R.string.device_ssh_secret_hint),
                        style = MiuixTheme.textStyles.footnote2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 4.dp, top = 6.dp, bottom = 8.dp),
                    )
                    credentialError?.let {
                        Text(
                            text = it,
                            style = MiuixTheme.textStyles.footnote2,
                            color = MiuixTheme.colorScheme.error,
                            modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                        )
                    }
                    DialogActions(
                        confirmText = stringResource(R.string.device_ssh_credentials_save),
                        cancelText = stringResource(R.string.device_space_cancel),
                        cancelEnabled = !credentialBusy,
                        confirmEnabled = !credentialBusy && credentialSecret.isNotBlank(),
                        onCancel = { if (!credentialBusy) credentialsOpen = false },
                        onConfirm = {
                            credentialBusy = true
                            credentialError = null
                            scope.launch {
                                try {
                                    val auth = if (
                                        credentialSecret.trimStart().startsWith("-----BEGIN")
                                    ) {
                                        SshAuth.KEY
                                    } else {
                                        SshAuth.PASSWORD
                                    }
                                    DeviceSpaceRepository.setSshSecret(
                                        hostId,
                                        auth,
                                        credentialSecret.trim(),
                                    )
                                    credentialsOpen = false
                                    credentialSecret = ""
                                    connect(target)
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (failure: Exception) {
                                    credentialError = failure.message ?: failure.javaClass.simpleName
                                } finally {
                                    credentialBusy = false
                                }
                            }
                        },
                    )
                }
            }
        }
    }
}

private fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

private const val MAX_LINES = 260
