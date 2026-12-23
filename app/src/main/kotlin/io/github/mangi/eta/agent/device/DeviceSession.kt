package io.github.mangi.eta.agent.device

import io.github.mangi.eta.data.model.DeviceEndpoint
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 一次设备操作背后的连接：SSH 开启时先建隧道，再把 HTTP 客户端指向本地转发端口。 */
internal class DeviceSession(
    val client: DeviceBridgeClient,
    private val tunnel: SshTunnel?,
) : AutoCloseable {
    override fun close() {
        runCatching { tunnel?.close() }
    }
}

internal suspend fun openDeviceSession(
    device: DeviceEndpoint,
    token: String,
    privateKeyPem: String?,
): DeviceSession = withContext(Dispatchers.IO) {
    if (!device.sshEnabled) return@withContext DeviceSession(DeviceBridgeClient(device, token), null)
    if (device.sshUser.isBlank()) throw IOException("SSH 用户名缺失")
    val pem = privateKeyPem?.takeIf { it.isNotBlank() } ?: throw IOException("SSH 私钥缺失")
    val tunnel = SshTunnel(device.host, device.sshPort, device.sshUser, pem)
    try {
        tunnel.connect(expectedFingerprint = device.sshFingerprint)
        val localPort = tunnel.openLocalForward(0, remotePort = device.port)
        val local = device.copy(host = "127.0.0.1", port = localPort)
        DeviceSession(DeviceBridgeClient(local, token, mediaEndpoint = device), tunnel)
    } catch (failure: Exception) {
        tunnel.close()
        throw failure
    }
}

internal data class SshEnablement(
    val user: String,
    val port: Int,
    val fingerprint: String,
    val privateKeyPem: String,
)

/**
 * 走当前的直连 HTTP 完成开启：复用或生成密钥、把公钥交给电脑，再用已知指纹（首次则记录）
 * 真实连一次 SSH。任何一步失败都抛错，调用方据此保持关闭状态。
 */
internal suspend fun enableDeviceSsh(
    device: DeviceEndpoint,
    client: DeviceBridgeClient,
    existingKeyPem: String?,
): SshEnablement = withContext(Dispatchers.IO) {
    val health = client.health()
    val reusedKey = existingKeyPem?.takeIf { it.isNotBlank() }
    val material = if (reusedKey != null) {
        SshKeyMaterial(privatePem = reusedKey, authorizedKey = SshTunnel.publicKeyOf(reusedKey))
    } else {
        SshTunnel.generateKeyPair()
    }
    val grant = client.authorizeSshKey(material.authorizedKey)
    val user = grant.user ?: health.sshUser
    if (user.isNullOrBlank()) throw IOException("电脑未报告 SSH 用户，请确认托盘里的 SSH 接入已打开")
    val port = grant.port ?: health.sshPort ?: 2222
    val tunnel = SshTunnel(device.host, port, user, material.privatePem)
    try {
        val fingerprint = try {
            tunnel.connect(expectedFingerprint = device.sshFingerprint)
        } catch (mismatch: SshHostKeyMismatchException) {
            throw mismatch
        } catch (failure: Exception) {
            throw IOException(
                "无法连接 SSH（${device.host}:$port）：${failure.message ?: failure.javaClass.simpleName}",
                failure,
            )
        }
        SshEnablement(user, port, fingerprint, material.privatePem)
    } finally {
        tunnel.close()
    }
}
