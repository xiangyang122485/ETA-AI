package io.github.mangi.eta.ui.model

import androidx.compose.runtime.Immutable
import io.github.mangi.eta.agent.cloud.CloudDriveAccount
import io.github.mangi.eta.agent.cloud.QrLogin
import io.github.mangi.eta.agent.cloud.QrLoginState

@Immutable
internal data class AgentCloudDriveUiState(
    val isLoading: Boolean = true,
    /** 已连接的 provider id（"115"/"123"）；和工具投影同源。 */
    val connected: Set<String> = emptySet(),
    val accounts: Map<String, CloudDriveAccount> = emptyMap(),
    /** 正在等 115 扫码或完成换令牌。 */
    val signingIn: Boolean = false,
    val qr: QrLogin? = null,
    val qrState: QrLoginState? = null,
    val qrMessage: String = "",
    /** 哪一家正在连接/断开，用来禁掉这一组的按钮。 */
    val busyProvider: String? = null,
    val notice: String? = null,
)

internal sealed interface AgentCloudDriveAction {
    data object Refresh : AgentCloudDriveAction
    data class StartQrLogin(val clientId: String) : AgentCloudDriveAction
    data object CancelQrLogin : AgentCloudDriveAction
    data class Connect123(val clientId: String, val clientSecret: String) : AgentCloudDriveAction
    data class Disconnect(val providerId: String) : AgentCloudDriveAction
    data object DismissNotice : AgentCloudDriveAction
}
