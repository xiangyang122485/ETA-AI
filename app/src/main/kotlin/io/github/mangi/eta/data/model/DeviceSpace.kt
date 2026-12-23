package io.github.mangi.eta.data.model

import kotlinx.serialization.Serializable

/**
 * One PC that runs the Eta Bridge. The bearer token is never stored here —
 * it lives as Keystore ciphertext in DeviceSecretStore, keyed by [id].
 */
@Serializable
data class DeviceEndpoint(
    val id: String,
    val name: String,
    val host: String,
    val port: Int = 8765,
    /** 启用后设备空间的请求全部改走 SSH 本地转发，而不是直连 HTTP。 */
    val sshEnabled: Boolean = false,
    val sshPort: Int = 2222,
    val sshUser: String = "",
    /** 首次连接时记录的主机指纹；之后再出现不同指纹就拒绝连接。 */
    val sshFingerprint: String? = null,
) {
    val baseUrl: String
        get() = "http://$host:$port"
}

/**
 * A machine reachable through its own standard SSH server (OpenSSH on port 22 by default).
 * Nothing Eta-specific is needed on that machine; credentials stay in DeviceSecretStore.
 */
@Serializable
data class SshHost(
    val id: String,
    val name: String,
    val host: String,
    val port: Int = 22,
    val user: String,
    val auth: SshAuth = SshAuth.PASSWORD,
    /** Pinned on first successful connect (trust on first use); a later mismatch aborts. */
    val fingerprint: String? = null,
)

@Serializable
enum class SshAuth { PASSWORD, KEY }

@Serializable
data class DeviceSpaceSettings(
    val devices: List<DeviceEndpoint> = emptyList(),
    val sshHosts: List<SshHost> = emptyList(),
    /** 已接入的第三方家居平台账号（涂鸦 / Home Assistant）。 */
    val homeAccounts: List<HomePlatformAccount> = emptyList(),
    /** 各平台最近一次同步下来的设备快照；控制后即时更新。 */
    val homeDevices: List<HomeDevice> = emptyList(),
    /** QQ 机器人：官方开放平台或 OneBot v11。 */
    val qqBot: QqBotSettings = QqBotSettings(),
)
