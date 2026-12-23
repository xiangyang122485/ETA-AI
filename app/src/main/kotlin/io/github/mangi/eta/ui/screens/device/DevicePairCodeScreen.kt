package io.github.mangi.eta.ui.screens.device

import android.os.Build
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.device.BridgeAddress
import io.github.mangi.eta.agent.device.PairingClient
import io.github.mangi.eta.data.repository.DeviceSpaceRepository
import io.github.mangi.eta.ui.components.EtaTextButton
import io.github.mangi.eta.ui.components.ScaffoldPage
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** 手输 6 位配对码的通道：与扫码等价，只是不依赖相机。 */
@Composable
internal fun DevicePairCodeScreen(onPaired: () -> Unit, onBack: () -> Unit) {
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    var host by remember { mutableStateOf("127.0.0.1") }
    var port by remember { mutableStateOf("8765") }
    var code by remember { mutableStateOf("") }
    var phase by remember { mutableStateOf<PairPhase>(PairPhase.Scanning) }
    var busy by remember { mutableStateOf(false) }

    val portValue = port.trim().toIntOrNull()
    val canStart = !busy &&
        host.isNotBlank() &&
        portValue != null && portValue in 1..65535 &&
        code.trim().length == 6

    fun start() {
        if (!canStart) return
        val target = BridgeAddress(host.trim(), port.trim().toIntOrNull() ?: return)
        busy = true
        phase = PairPhase.Claiming
        scope.launch {
            try {
                val claim = PairingClient.claim(
                    address = target,
                    codeOrSecret = code.trim(),
                    phoneName = Build.MODEL ?: "Android",
                    model = Build.MODEL ?: "",
                )
                val pcName = claim.pcName ?: target.host
                val saved = DeviceSpaceRepository.addDevice(pcName, target.host, target.port, claim.token)
                phase = PairPhase.Waiting(pcName)
                val deadline = System.currentTimeMillis() + APPROVAL_TIMEOUT_MS
                while (System.currentTimeMillis() < deadline) {
                    delay(1500)
                    when (PairingClient.status(target, claim.token)) {
                        true -> {
                            phase = PairPhase.Done
                            return@launch
                        }
                        null -> {
                            DeviceSpaceRepository.removeDevice(saved.id)
                            phase = PairPhase.Failed(resources.getString(R.string.device_pair_denied))
                            return@launch
                        }
                        false -> Unit
                    }
                }
                phase = PairPhase.Failed(resources.getString(R.string.device_pair_timeout))
            } catch (failure: Exception) {
                phase = PairPhase.Failed(
                    resources.getString(R.string.device_pair_failed, failure.message ?: "error"),
                )
            } finally {
                busy = false
            }
        }
    }

    ScaffoldPage(title = stringResource(R.string.device_space_pair_code), onBack = onBack) {
        item(key = "form") {
            Column(Modifier.fillMaxWidth()) {
                TextField(
                    value = host,
                    onValueChange = { host = it },
                    label = stringResource(R.string.device_pair_code_address),
                    singleLine = true,
                    enabled = !busy && phase !is PairPhase.Waiting && phase !is PairPhase.Done,
                    modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
                )
                TextField(
                    value = port,
                    onValueChange = { port = it.filter { ch -> ch.isDigit() } },
                    label = stringResource(R.string.device_pair_code_port),
                    singleLine = true,
                    enabled = !busy && phase !is PairPhase.Waiting && phase !is PairPhase.Done,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
                )
                TextField(
                    value = code,
                    onValueChange = { code = it.filter { ch -> ch.isDigit() }.take(6) },
                    label = stringResource(R.string.device_pair_code_code),
                    singleLine = true,
                    enabled = !busy && phase !is PairPhase.Waiting && phase !is PairPhase.Done,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(12.dp))
                Text(
                    text = stringResource(R.string.device_pair_code_hint),
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                )
                when (val current = phase) {
                    is PairPhase.Claiming, is PairPhase.Waiting, is PairPhase.Failed -> {
                        Spacer(Modifier.height(12.dp))
                        Text(
                            text = when (current) {
                                is PairPhase.Claiming -> stringResource(R.string.device_pair_claiming)
                                is PairPhase.Waiting -> stringResource(R.string.device_pair_waiting, current.pcName)
                                is PairPhase.Failed -> current.message
                            },
                            style = MiuixTheme.textStyles.footnote1,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                        )
                    }
                    else -> Unit
                }
                Spacer(Modifier.height(16.dp))
                when (phase) {
                    is PairPhase.Done -> EtaTextButton(
                        text = stringResource(R.string.device_pair_finish),
                        onClick = onPaired,
                    )
                    is PairPhase.Failed -> EtaTextButton(
                        text = stringResource(R.string.device_pair_retry),
                        onClick = {
                            phase = PairPhase.Scanning
                            start()
                        },
                    )
                    else -> EtaTextButton(
                        text = stringResource(R.string.device_pair_code_start),
                        onClick = { start() },
                        enabled = canStart,
                    )
                }
            }
        }
    }
}

