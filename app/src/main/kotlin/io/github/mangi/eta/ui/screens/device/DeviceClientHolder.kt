package io.github.mangi.eta.ui.screens.device

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import io.github.mangi.eta.agent.device.DeviceBridgeClient
import io.github.mangi.eta.agent.device.DeviceSession
import io.github.mangi.eta.agent.device.SshTunnel
import io.github.mangi.eta.agent.device.openDeviceSession
import io.github.mangi.eta.data.model.DeviceEndpoint
import io.github.mangi.eta.data.repository.DeviceSpaceRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal sealed interface DeviceClientState {
    data object Opening : DeviceClientState
    data class Ready(val client: DeviceBridgeClient) : DeviceClientState
    data class Failed(val detail: String) : DeviceClientState
}

/** 建立并持有设备连接：SSH 开启时整段会话共用一条隧道，离开页面或切换设备时关闭。 */
@Composable
internal fun rememberDeviceClient(device: DeviceEndpoint?, token: String?): DeviceClientState {
    var state by remember(
        device?.id,
        device?.host,
        device?.port,
        device?.sshEnabled,
        device?.sshPort,
        device?.sshUser,
        device?.sshFingerprint,
        token,
    ) {
        mutableStateOf<DeviceClientState>(DeviceClientState.Opening)
    }
    var session by remember(device?.id) { mutableStateOf<DeviceSession?>(null) }

    LaunchedEffect(
        device?.id,
        device?.host,
        device?.port,
        device?.sshEnabled,
        device?.sshPort,
        device?.sshUser,
        device?.sshFingerprint,
        token,
    ) {
        state = DeviceClientState.Opening
        session?.close()
        session = null
        if (device == null || token.isNullOrBlank()) {
            state = DeviceClientState.Failed("设备不存在或缺少访问令牌")
            return@LaunchedEffect
        }
        state = try {
            val opened = openDeviceSession(device, token, DeviceSpaceRepository.privateKey(device.id))
            session = opened
            DeviceClientState.Ready(opened.client)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            DeviceClientState.Failed(failure.message ?: failure.javaClass.simpleName)
        }
    }

    DisposableEffect(device?.id) {
        onDispose {
            session?.close()
            session = null
        }
    }
    return state
}

/**
 * 取得（必要时生成）设备 SSH 私钥。生成后立刻入 Keystore，这样连接失败重试时会复用同一把钥匙，
 * 不会在电脑的 authorized_keys 里越堆越多。
 */
internal suspend fun ensureSshPrivateKey(deviceId: String): String = withContext(Dispatchers.IO) {
    DeviceSpaceRepository.privateKey(deviceId) ?: SshTunnel.generateKeyPair().privatePem.also { pem ->
        DeviceSpaceRepository.storePrivateKey(deviceId, pem)
    }
}
