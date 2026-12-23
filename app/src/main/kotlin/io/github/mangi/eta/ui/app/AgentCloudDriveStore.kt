package io.github.mangi.eta.ui.app

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.cloud.CloudDriveAccount
import io.github.mangi.eta.agent.cloud.CloudDriveProvider
import io.github.mangi.eta.agent.cloud.Pan115Client
import io.github.mangi.eta.agent.cloud.Pan123Client
import io.github.mangi.eta.agent.cloud.QrLogin
import io.github.mangi.eta.agent.cloud.QrLoginState
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.safeLogType
import io.github.mangi.eta.data.repository.CloudDriveStore
import io.github.mangi.eta.ui.model.AgentCloudDriveUiState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.security.SecureRandom

/**
 * 云盘页的授权与账号状态：115 走官方设备码（扫码）流程，123 走开放平台凭证换令牌。
 *
 * 只把令牌交给 [CloudDriveStore] 加密落盘；页面与工具结果都不回显它。
 */
internal class AgentCloudDriveStore(
    context: Context,
    private val scope: CoroutineScope,
) {
    private val appContext = context.applicationContext
    private val store = CloudDriveStore(appContext)
    private val pan115 = Pan115Client(store)
    private val pan123 = Pan123Client(store)

    var state by mutableStateOf(AgentCloudDriveUiState())
        private set

    private var pollJob: Job? = null
    private var codeVerifier = ""
    private var clientId115 = ""

    fun refresh() {
        if (state.signingIn) return
        state = state.copy(isLoading = true)
        scope.launch {
            val loaded = withContext(Dispatchers.IO) {
                CloudDriveProvider.entries.mapNotNull { provider ->
                    val credential = runCatching { store.load(provider) }.getOrNull()
                    if (credential?.signedIn != true) return@mapNotNull null
                    val account = runCatching {
                        when (provider) {
                            CloudDriveProvider.Pan115 -> pan115.userInfo()
                            CloudDriveProvider.Pan123 -> pan123.userInfo()
                        }
                    }
                    account.onFailure {
                        AndroidAgentLogger.warn("Cloud drive account load failed: type=${it.safeLogType()}")
                    }
                    provider.id to account.getOrNull()
                }
            }
            withContext(Dispatchers.Main) {
                state = state.copy(
                    isLoading = false,
                    connected = loaded.map { it.first }.toSet(),
                    accounts = loaded.mapNotNull { (id, account) -> account?.let { id to it } }.toMap(),
                )
            }
        }
    }

    fun startQrLogin(clientId: String) {
        val id = clientId.trim()
        if (id.isBlank()) {
            state = state.copy(notice = appContext.getString(R.string.cloud_drive_notice_credentials_required))
            return
        }
        if (state.signingIn) return
        clientId115 = id
        codeVerifier = newVerifier()
        state = state.copy(
            signingIn = true,
            qr = null,
            qrState = null,
            qrMessage = "",
            busyProvider = CloudDriveProvider.Pan115.id,
            notice = null,
        )
        pollJob = scope.launch {
            val started = withContext(Dispatchers.IO) { runCatching { pan115.loginStart(id, codeVerifier) } }
            val login = started.getOrNull()
            if (login == null) {
                fail(started.exceptionOrNull())
                return@launch
            }
            state = state.copy(qr = login, qrState = QrLoginState.Waiting)
            pollUntilConfirmed(login)
        }
    }

    private suspend fun pollUntilConfirmed(login: QrLogin) {
        while (currentCoroutineContext().isActive) {
            delay(POLL_INTERVAL_MILLIS)
            val polled = withContext(Dispatchers.IO) {
                runCatching { pan115.loginPoll(login.uid, login.time, login.sign) }
            }
            val status = polled.getOrNull()
            if (status == null) {
                // 取消时正在飞的请求会以 CancellationException 结束；那不是授权失败，不弹错误。
                val failure = polled.exceptionOrNull()
                if (failure is kotlinx.coroutines.CancellationException) return
                fail(failure)
                return
            }
            state = state.copy(qrState = status.state, qrMessage = status.message)
            when (status.state) {
                QrLoginState.Confirmed -> {
                    completeLogin(login)
                    return
                }
                QrLoginState.Expired -> {
                    finishSigning()
                    state = state.copy(notice = status.message.ifBlank { null })
                    return
                }
                else -> Unit
            }
        }
    }

    private suspend fun completeLogin(login: QrLogin) {
        val result = withContext(Dispatchers.IO) {
            runCatching { pan115.loginComplete(clientId115, login.uid, codeVerifier) }
        }
        val account = result.getOrNull()
        if (account == null) {
            fail(result.exceptionOrNull())
            return
        }
        finishSigning()
        state = state.copy(
            qr = null,
            qrState = null,
            qrMessage = "",
            connected = state.connected + CloudDriveProvider.Pan115.id,
            accounts = state.accounts + (CloudDriveProvider.Pan115.id to account),
            notice = appContext.getString(R.string.cloud_drive_notice_connected, describe(account, "115")),
        )
    }

    fun cancelQrLogin() {
        pollJob?.cancel()
        pollJob = null
        finishSigning()
        state = state.copy(qr = null, qrState = null, qrMessage = "")
    }

    fun connect123(clientId: String, clientSecret: String) {
        val id = clientId.trim()
        val secret = clientSecret.trim()
        if (id.isBlank() || secret.isBlank()) {
            state = state.copy(notice = appContext.getString(R.string.cloud_drive_notice_credentials_required))
            return
        }
        state = state.copy(busyProvider = CloudDriveProvider.Pan123.id, notice = null)
        scope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { pan123.connect(id, secret) } }
            withContext(Dispatchers.Main) {
                val account = result.getOrNull()
                if (account == null) {
                    fail(result.exceptionOrNull())
                    return@withContext
                }
                state = state.copy(
                    busyProvider = null,
                    connected = state.connected + CloudDriveProvider.Pan123.id,
                    accounts = state.accounts + (CloudDriveProvider.Pan123.id to account),
                    notice = appContext.getString(R.string.cloud_drive_notice_connected, describe(account, "123")),
                )
            }
        }
    }

    fun disconnect(providerId: String) {
        val provider = CloudDriveProvider.fromId(providerId) ?: return
        state = state.copy(busyProvider = provider.id, notice = null)
        scope.launch {
            withContext(Dispatchers.IO) {
                runCatching {
                    when (provider) {
                        CloudDriveProvider.Pan115 -> pan115.disconnect()
                        CloudDriveProvider.Pan123 -> pan123.disconnect()
                    }
                }
            }
            withContext(Dispatchers.Main) {
                state = state.copy(
                    busyProvider = null,
                    connected = state.connected - provider.id,
                    accounts = state.accounts - provider.id,
                )
            }
        }
    }

    fun dismissNotice() {
        state = state.copy(notice = null)
    }

    private fun finishSigning() {
        pollJob = null
        state = state.copy(signingIn = false, busyProvider = null)
    }

    private fun fail(error: Throwable?) {
        AndroidAgentLogger.warn("Cloud drive action failed: type=${error?.safeLogType()}")
        finishSigning()
        state = state.copy(
            qr = null,
            qrState = null,
            qrMessage = "",
            notice = error?.message ?: appContext.getString(R.string.cloud_drive_notice_action_failed),
        )
    }

    private fun describe(account: CloudDriveAccount, fallback: String): String =
        account.displayName.ifBlank { fallback }

    private companion object {
        const val POLL_INTERVAL_MILLIS = 2_000L
        const val VERIFIER_LENGTH = 64
        const val VERIFIER_CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~"

        /** PKCE 要求 43–128 位、只用 unreserved 字符；官方示例也是这个形状。 */
        fun newVerifier(): String {
            val random = SecureRandom()
            return buildString(VERIFIER_LENGTH) {
                repeat(VERIFIER_LENGTH) { append(VERIFIER_CHARS[random.nextInt(VERIFIER_CHARS.length)]) }
            }
        }
    }
}
