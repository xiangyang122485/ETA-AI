package io.github.mangi.eta.agent.device

import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.JSchException
import io.github.mangi.eta.data.model.DeviceEndpoint
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

class SshTunnelTest {

    private fun sshItEnabled(): Boolean =
        System.getProperty("eta.ssh.it") == "1" || System.getenv("ETA_SSH_IT") == "1"

    @Test
    fun generatesKeyPairUsableByTheSameLibrary() {
        val material = SshTunnel.generateKeyPair(comment = "unit-test")
        assertTrue(material.authorizedKey.startsWith("ssh-rsa "))
        assertTrue(material.authorizedKey.endsWith(" unit-test"))
        assertTrue(material.privatePem.contains("PRIVATE KEY"))
        // 私钥必须能被同一个库重新读入，否则手机端存下来的密钥就是废的。
        val tunnel = SshTunnel("127.0.0.1", 1, "nobody", material.privatePem)
        tunnel.close()
    }

    @Test
    fun rebuildsPublicKeyFromStoredPrivateKey() {
        val material = SshTunnel.generateKeyPair(comment = "round-trip")
        val rebuilt = SshTunnel.publicKeyOf(material.privatePem, "round-trip")
        // 重新授权的公钥必须和首次生成的一致，否则重开开关会多出一条永远匹配不上的授权。
        assertEquals(material.authorizedKey.split(" ")[1], rebuilt.split(" ")[1])
        assertTrue(rebuilt.startsWith("ssh-rsa "))
    }

    @Test
    fun legacyDeviceJsonWithoutSshFieldsStillLoads() {
        val legacy = """{"devices":[{"id":"a","name":"PC","host":"127.0.0.1","port":8765}]}"""
        val settings = Json { ignoreUnknownKeys = true; coerceInputValues = true }
            .decodeFromString<io.github.mangi.eta.data.model.DeviceSpaceSettings>(legacy)
        val device = settings.devices.single()
        assertEquals(false, device.sshEnabled)
        assertEquals(2222, device.sshPort)
        assertEquals("", device.sshUser)
        assertEquals(null, device.sshFingerprint)
    }

    /** JSch 的 HostKeyRepository.check 拿到的是 SSH 线格式的主机公钥，不是 base64 文本。 */
    private fun hostKeyBlob(type: String, material: ByteArray): ByteArray {
        fun u32(value: Int) = byteArrayOf(
            (value ushr 24).toByte(), (value ushr 16).toByte(), (value ushr 8).toByte(), value.toByte(),
        )
        val name = type.toByteArray(Charsets.US_ASCII)
        return u32(name.size) + name + u32(material.size) + material
    }

    @Test
    fun pinnedRepositoryTrustsFirstContactAndRejectsChangedKey() {
        val keyA = hostKeyBlob("ssh-ed25519", byteArrayOf(1, 2, 3, 4))
        val keyB = hostKeyBlob("ssh-ed25519", byteArrayOf(9, 8, 7, 6))
        val fingerprint = SshTunnel.fingerprint(HostKey("example.com", keyA))

        // 首连没有指纹：放行，由界面让用户确认后写入。
        assertEquals(HostKeyRepository.OK, PinnedHostKeyRepository(null).check("example.com", keyA))
        // 已知指纹相同：放行。
        assertEquals(HostKeyRepository.OK, PinnedHostKeyRepository(fingerprint).check("example.com", keyA))
        // 指纹变了：返回 CHANGED，JSch 会在认证前中止。
        val changed = PinnedHostKeyRepository(fingerprint)
        assertEquals(HostKeyRepository.CHANGED, changed.check("example.com", keyB))
        assertTrue(changed.mismatchOr(JSchException("HostKey has been changed"), fingerprint) is SshHostKeyMismatchException)

        // 网络类失败不能被误报成指纹变化。
        val unrelated = PinnedHostKeyRepository(fingerprint).check("example.com", keyA)
        assertEquals(HostKeyRepository.OK, unrelated)
        val failure = JSchException("timeout")
        assertTrue(PinnedHostKeyRepository(fingerprint).mismatchOr(failure, fingerprint) === failure)
    }

    @Test
    fun connectsThroughLocalSshdAndForwardsBridge() {
        assumeTrue("pass -Peta.ssh.it=1 to run the live sshd test", sshItEnabled())
        val keyPath = System.getenv("ETA_SSH_KEY")
        assumeTrue("set ETA_SSH_KEY to the ssh client key file", !keyPath.isNullOrBlank())
        val keyFile = File(keyPath!!)
        assumeTrue("ssh client key not found: $keyPath", keyFile.isFile)
        val port = System.getenv("ETA_SSH_PORT")?.toIntOrNull() ?: 2222
        val user = System.getenv("ETA_SSH_USER") ?: System.getenv("USERNAME") ?: "admin"
        val remotePort = System.getenv("ETA_SSH_REMOTE_PORT")?.toIntOrNull() ?: 8765

        val tunnel = SshTunnel("127.0.0.1", port, user, keyFile.readText())
        try {
            val fingerprint = tunnel.connect()
            assertTrue(fingerprint.startsWith("SHA256:"))
            val who = tunnel.exec("whoami").trim()
            assertTrue(who.isNotBlank())

            val localPort = tunnel.openLocalForward(0, "127.0.0.1", remotePort)
            val conn = URL("http://127.0.0.1:$localPort/health").openConnection() as HttpURLConnection
            conn.connectTimeout = 5000
            conn.readTimeout = 5000
            assertEquals(200, conn.responseCode)
            val body = conn.inputStream.bufferedReader().readText()
            assertTrue(body.contains("eta-bridge"))

            val pinned = SshTunnel("127.0.0.1", port, user, keyFile.readText())
            pinned.connect(expectedFingerprint = fingerprint)
            pinned.close()
        } finally {
            tunnel.close()
        }
    }

    @Test
    fun openDeviceSessionRoutesBridgeTrafficThroughSsh() {
        assumeTrue("pass -Peta.ssh.it=1 to run the live sshd test", sshItEnabled())
        val keyPath = System.getenv("ETA_SSH_KEY")
        assumeTrue("set ETA_SSH_KEY to the ssh client key file", !keyPath.isNullOrBlank())
        val keyFile = File(keyPath!!)
        assumeTrue("ssh client key not found: $keyPath", keyFile.isFile)
        val port = System.getenv("ETA_SSH_PORT")?.toIntOrNull() ?: 2222
        val user = System.getenv("ETA_SSH_USER") ?: System.getenv("USERNAME") ?: "admin"
        val device = DeviceEndpoint(
            id = "live",
            name = "live",
            host = "127.0.0.1",
            port = 8765,
            sshEnabled = true,
            sshPort = port,
            sshUser = user,
        )
        val session = runBlocking { openDeviceSession(device, "unused-token", keyFile.readText()) }
        try {
            val health = runBlocking { session.client.health() }
            // 走隧道也要拿到真正的桥响应，而不是本地转发层的空转。
            assertTrue(health.protocol?.isNotBlank() == true)
        } finally {
            session.close()
        }
    }
}
