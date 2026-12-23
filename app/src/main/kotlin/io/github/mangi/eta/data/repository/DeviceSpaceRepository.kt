package io.github.mangi.eta.data.repository

import android.content.Context
import io.github.mangi.eta.data.datastore.SettingsDataStore
import io.github.mangi.eta.data.model.DeviceEndpoint
import io.github.mangi.eta.data.model.SshAuth
import io.github.mangi.eta.data.model.SshHost
import java.util.UUID
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/** 设备空间：设备清单在 DataStore，令牌在 Keystore。 */
internal object DeviceSpaceRepository {
    @Volatile
    private lateinit var applicationContext: Context
    private lateinit var secretStore: DeviceSecretStore

    fun init(context: Context) {
        applicationContext = context.applicationContext
        secretStore = DeviceSecretStore(applicationContext)
    }

    fun devicesFlow(): Flow<List<DeviceEndpoint>> =
        SettingsDataStore.deviceSpaceSettingsFlow().map { it.devices }

    suspend fun devices(): List<DeviceEndpoint> =
        SettingsDataStore.deviceSpaceSettings().devices

    suspend fun device(id: String): DeviceEndpoint? = devices().firstOrNull { it.id == id }

    fun sshHostsFlow(): Flow<List<SshHost>> =
        SettingsDataStore.deviceSpaceSettingsFlow().map { it.sshHosts }

    suspend fun sshHost(id: String): SshHost? =
        SettingsDataStore.deviceSpaceSettings().sshHosts.firstOrNull { it.id == id }

    suspend fun addSshHost(
        name: String,
        host: String,
        port: Int,
        user: String,
        auth: SshAuth,
        secret: String,
    ): SshHost {
        val entry = SshHost(
            id = UUID.randomUUID().toString(),
            name = name.trim().ifBlank { host.trim() },
            host = host.trim(),
            port = port,
            user = user.trim(),
            auth = auth,
        )
        // 先落凭据再写清单：凭据写失败时清单里不会出现一台没有密钥的主机。
        // 凭据允许留空，之后在连接页补填。
        if (secret.isNotBlank()) {
            when (auth) {
                SshAuth.PASSWORD -> secretStore.setSshPassword(entry.id, secret)
                SshAuth.KEY -> secretStore.setPrivateKey(entry.id, secret)
            }
        }
        val current = SettingsDataStore.deviceSpaceSettings()
        SettingsDataStore.setDeviceSpaceSettings(current.copy(sshHosts = current.sshHosts + entry))
        return entry
    }

    suspend fun removeSshHost(id: String) {
        val current = SettingsDataStore.deviceSpaceSettings()
        SettingsDataStore.setDeviceSpaceSettings(
            current.copy(sshHosts = current.sshHosts.filterNot { it.id == id }),
        )
        secretStore.clear(id)
    }

    /** 连接时补填密码或私钥；空值不再覆盖已保存的凭据。 */
    suspend fun setSshSecret(hostId: String, auth: SshAuth, secret: String) {
        val current = SettingsDataStore.deviceSpaceSettings()
        if (current.sshHosts.none { it.id == hostId }) return
        if (secret.isNotBlank()) {
            when (auth) {
                SshAuth.PASSWORD -> secretStore.setSshPassword(hostId, secret)
                SshAuth.KEY -> secretStore.setPrivateKey(hostId, secret)
            }
        }
        SettingsDataStore.setDeviceSpaceSettings(
            current.copy(
                sshHosts = current.sshHosts.map {
                    if (it.id == hostId) it.copy(auth = auth) else it
                },
            ),
        )
    }

    suspend fun pinSshFingerprint(id: String, fingerprint: String) {
        val current = SettingsDataStore.deviceSpaceSettings()
        SettingsDataStore.setDeviceSpaceSettings(
            current.copy(
                sshHosts = current.sshHosts.map { if (it.id == id) it.copy(fingerprint = fingerprint) else it },
            ),
        )
    }

    fun sshPassword(hostId: String): String? = secretStore.sshPassword(hostId)

    fun token(deviceId: String): String? = secretStore.token(deviceId)

    fun privateKey(deviceId: String): String? = secretStore.privateKey(deviceId)

    fun storePrivateKey(deviceId: String, pem: String) = secretStore.setPrivateKey(deviceId, pem)

    suspend fun addDevice(name: String, host: String, port: Int, token: String): DeviceEndpoint {
        val normalizedHost = host.trim()
        val device = DeviceEndpoint(
            id = UUID.randomUUID().toString(),
            name = name.trim().ifBlank { normalizedHost },
            host = normalizedHost,
            port = port,
        )
        // 同上：令牌先写入 Keystore，清单最后落盘。
        secretStore.setToken(device.id, token)
        val current = SettingsDataStore.deviceSpaceSettings()
        SettingsDataStore.setDeviceSpaceSettings(current.copy(devices = current.devices + device))
        return device
    }

    /** 电脑换了地址（换网络、重新拨号）时只改指向，令牌和 SSH 配置都保留。 */
    suspend fun updateAddress(deviceId: String, host: String, port: Int): DeviceEndpoint? {
        val normalizedHost = host.trim()
        if (normalizedHost.isBlank() || port !in 1..65535) return null
        val current = SettingsDataStore.deviceSpaceSettings()
        var updated: DeviceEndpoint? = null
        SettingsDataStore.setDeviceSpaceSettings(
            current.copy(
                devices = current.devices.map { device ->
                    if (device.id != deviceId) {
                        device
                    } else {
                        device.copy(host = normalizedHost, port = port).also { updated = it }
                    }
                },
            ),
        )
        return updated
    }

    suspend fun removeDevice(deviceId: String) {
        val current = SettingsDataStore.deviceSpaceSettings()
        SettingsDataStore.setDeviceSpaceSettings(
            current.copy(devices = current.devices.filterNot { it.id == deviceId }),
        )
        secretStore.clear(deviceId)
    }

    suspend fun updateSsh(
        deviceId: String,
        enabled: Boolean,
        port: Int,
        user: String,
        fingerprint: String?,
        privateKeyPem: String?,
    ) {
        if (privateKeyPem != null) secretStore.setPrivateKey(deviceId, privateKeyPem)
        val current = SettingsDataStore.deviceSpaceSettings()
        SettingsDataStore.setDeviceSpaceSettings(
            current.copy(
                devices = current.devices.map { device ->
                    if (device.id != deviceId) {
                        device
                    } else {
                        device.copy(
                            sshEnabled = enabled,
                            sshPort = port,
                            sshUser = user,
                            sshFingerprint = fingerprint ?: device.sshFingerprint,
                        )
                    }
                },
            ),
        )
    }
}
