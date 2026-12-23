package io.github.mangi.eta.agent.device

import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.JSch
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.KeyPair
import com.jcraft.jsch.Session
import com.jcraft.jsch.UserInfo
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.Base64

/** Eta 侧的 SSH 客户端：密钥登录、主机指纹固定、本地端口转发、单条命令执行。 */
class SshTunnel(
    private val host: String,
    private val port: Int,
    private val user: String,
    private val privateKeyPem: String,
) : AutoCloseable {

    private val jsch = JSch()
    private var session: Session? = null

    /** 连接并返回主机指纹（SHA256:…）。expected 非空时指纹不符会直接断开并抛错。 */
    fun connect(expectedFingerprint: String? = null, timeoutMs: Int = 10_000): String {
        check(session == null) { "already connected" }
        jsch.addIdentity("eta-key", privateKeyPem.toByteArray(Charsets.UTF_8), null, null)
        // 指纹在密钥交换阶段就校验，早于认证：否则密码或私钥签名已经发给冒充的主机了。
        val pinned = PinnedHostKeyRepository(expectedFingerprint)
        jsch.hostKeyRepository = pinned
        val s = jsch.getSession(user, host, port)
        s.setConfig("PreferredAuthentications", "publickey")
        s.serverAliveInterval = 30_000
        try {
            s.connect(timeoutMs)
        } catch (failure: JSchException) {
            throw pinned.mismatchOr(failure, expectedFingerprint)
        }
        session = s
        return fingerprint(s.hostKey)
    }

    /** 绑定 127.0.0.1:localPort，把连接转发到 SSH 服务器侧的 remoteHost:remotePort。返回实际绑定端口。 */
    fun openLocalForward(localPort: Int, remoteHost: String = "127.0.0.1", remotePort: Int): Int {
        val s = requireNotNull(session) { "not connected" }
        return s.setPortForwardingL("127.0.0.1", localPort, remoteHost, remotePort)
    }

    fun exec(command: String, timeoutMs: Int = 20_000): String {
        val s = requireNotNull(session) { "not connected" }
        val channel = s.openChannel("exec") as ChannelExec
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        channel.setCommand(command)
        channel.setInputStream(null)
        channel.setErrStream(err, false)
        channel.outputStream = out
        channel.connect(timeoutMs)
        try {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (!channel.isClosed) {
                if (System.currentTimeMillis() > deadline) throw SshCommandTimeoutException(command)
                Thread.sleep(50)
            }
            val code = channel.exitStatus
            if (code != 0) {
                throw SshCommandFailedException(command, code, err.toString(Charsets.UTF_8.name()))
            }
            return out.toString(Charsets.UTF_8.name())
        } finally {
            channel.disconnect()
        }
    }

    override fun close() {
        session?.disconnect()
        session = null
    }

    companion object {
        // JSch 能读 ed25519 但导不出其私钥；RSA 3072 读写都支持，配合 OpenSSH 的 rsa-sha2 足够。
        fun generateKeyPair(comment: String = "eta-android"): SshKeyMaterial {
            val jsch = JSch()
            val kp = KeyPair.genKeyPair(jsch, KeyPair.RSA, 3072)
            try {
                val priv = ByteArrayOutputStream().use { kp.writePrivateKey(it); it.toString(Charsets.UTF_8.name()) }
                val pub = ByteArrayOutputStream().use { kp.writePublicKey(it, comment); it.toString(Charsets.UTF_8.name()) }
                return SshKeyMaterial(privatePem = priv, authorizedKey = pub.trim())
            } finally {
                kp.dispose()
            }
        }

        /** 从私钥重新导出公钥：私钥单独存在 Keystore 里，公钥按需重建。 */
        fun publicKeyOf(privatePem: String, comment: String = "eta-android"): String {
            val jsch = JSch()
            val kp = KeyPair.load(jsch, privatePem.toByteArray(Charsets.UTF_8), null)
            try {
                return ByteArrayOutputStream().use { out ->
                    kp.writePublicKey(out, comment)
                    out.toString(Charsets.UTF_8.name()).trim()
                }
            } finally {
                kp.dispose()
            }
        }

        fun fingerprint(hostKey: HostKey): String {
            val raw = Base64.getDecoder().decode(hostKey.key)
            val digest = MessageDigest.getInstance("SHA-256").digest(raw)
            return "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(digest)
        }

        internal fun sameFingerprint(expected: String, actual: String): Boolean =
            expected.trim().removePrefix("SHA256:").trimEnd('=') == actual.removePrefix("SHA256:").trimEnd('=')
    }
}

/**
 * 固定主机指纹的 JSch 仓库：首连放行（TOFU，连上后由界面让用户确认并保存），
 * 之后指纹不符就在密钥交换阶段返回 CHANGED，JSch 会在认证前中止连接。
 */
internal class PinnedHostKeyRepository(private val expected: String?) : HostKeyRepository {
    @Volatile
    var seen: String? = null
        private set

    override fun check(host: String, key: ByteArray): Int {
        val actual = runCatching { SshTunnel.fingerprint(HostKey(host, key)) }.getOrNull()
        seen = actual
        if (expected == null) return HostKeyRepository.OK
        return if (actual != null && SshTunnel.sameFingerprint(expected, actual)) {
            HostKeyRepository.OK
        } else {
            HostKeyRepository.CHANGED
        }
    }

    /** 连接失败时把「指纹变了」转成可读异常；网络不通等失败原样抛出。 */
    fun mismatchOr(failure: JSchException, pinnedExpected: String?): Throwable {
        val actual = seen ?: return failure
        return if (pinnedExpected != null && !SshTunnel.sameFingerprint(pinnedExpected, actual)) {
            SshHostKeyMismatchException(pinnedExpected, actual)
        } else {
            failure
        }
    }

    override fun add(hostkey: HostKey, ui: UserInfo?) = Unit
    override fun remove(host: String, type: String) = Unit
    override fun remove(host: String, type: String, key: ByteArray) = Unit
    override fun getKnownHostsRepositoryID(): String = "eta-pinned"
    override fun getHostKey(): Array<HostKey> = emptyArray()
    override fun getHostKey(host: String, type: String?): Array<HostKey> = emptyArray()
}

data class SshKeyMaterial(val privatePem: String, val authorizedKey: String)

class SshHostKeyMismatchException(expected: String, actual: String) :
    IllegalStateException("SSH host key mismatch: expected $expected, got $actual")

class SshCommandFailedException(command: String, exitCode: Int, stderr: String) :
    IllegalStateException("SSH command failed ($exitCode): $command\n$stderr")

class SshCommandTimeoutException(command: String) :
    IllegalStateException("SSH command timed out: $command")
