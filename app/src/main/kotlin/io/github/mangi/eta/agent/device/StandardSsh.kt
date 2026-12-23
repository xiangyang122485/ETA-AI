package io.github.mangi.eta.agent.device

import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.JSch
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.Session
import io.github.mangi.eta.data.model.SshAuth
import io.github.mangi.eta.data.model.SshHost
import java.io.ByteArrayOutputStream

/**
 * Plain SSH client for machines that only run their own SSH server (OpenSSH and friends).
 * No Eta component is required on the remote side: password or key auth, host-key pinning,
 * and one command per call through an exec channel.
 */
internal class StandardSsh(
    private val host: SshHost,
    private val password: String?,
    private val privateKeyPem: String?,
) : AutoCloseable {
    private val jsch = JSch()
    private var session: Session? = null
    private val lock = Any()

    /** Connects and returns the host fingerprint (SHA256:…). Throws if a pinned key changed. */
    fun connect(timeoutMs: Int = 12_000): String {
        synchronized(lock) {
            check(session == null) { "already connected" }
            if (host.auth == SshAuth.KEY) {
                jsch.addIdentity(
                    "eta-ssh-host",
                    requireNotNull(privateKeyPem?.takeIf { it.isNotBlank() }) { "缺少 SSH 私钥" }.toByteArray(Charsets.UTF_8),
                    null,
                    null,
                )
            }
            val s = jsch.getSession(host.user, host.host, host.port)
            if (host.auth == SshAuth.PASSWORD) {
                s.setPassword(requireNotNull(password?.takeIf { it.isNotBlank() }) { "缺少 SSH 密码" })
            }
            // 指纹在密钥交换阶段就校验，早于认证：否则密码或私钥签名已经发给冒充的主机了。
            val pinned = PinnedHostKeyRepository(host.fingerprint)
            jsch.hostKeyRepository = pinned
            s.setConfig("PreferredAuthentications", if (host.auth == SshAuth.KEY) "publickey" else "password,keyboard-interactive")
            s.serverAliveInterval = 30_000
            try {
                s.connect(timeoutMs)
            } catch (failure: JSchException) {
                throw pinned.mismatchOr(failure, host.fingerprint)
            }
            session = s
            return fingerprint(s)
        }
    }

    /**
     * Runs one command; stdout/stderr stream through [onOutput] while the command is alive.
     * Returns the exit status.
     */
    fun exec(
        command: String,
        onOutput: (text: String, isStderr: Boolean) -> Unit,
    ): Int {
        val s = requireNotNull(session) { "not connected" }
        val channel = s.openChannel("exec") as ChannelExec
        val err = ByteArrayOutputStream()
        channel.setCommand(command)
        channel.setInputStream(null)
        channel.setErrStream(err, false)
        val out = channel.inputStream
        channel.connect(12_000)
        try {
            val buffer = ByteArray(8 * 1024)
            var stderrOffset = 0
            while (true) {
                while (out.available() > 0) {
                    val read = out.read(buffer)
                    if (read <= 0) break
                    onOutput(String(buffer, 0, read, Charsets.UTF_8), false)
                }
                val errText = err.toString(Charsets.UTF_8.name())
                if (errText.length > stderrOffset) {
                    onOutput(errText.substring(stderrOffset), true)
                    stderrOffset = errText.length
                }
                if (channel.isClosed && out.available() == 0) break
                Thread.sleep(40)
            }
            return channel.exitStatus
        } finally {
            channel.disconnect()
        }
    }

    override fun close() {
        synchronized(lock) {
            session?.disconnect()
            session = null
        }
    }

    private fun fingerprint(s: Session): String = SshTunnel.fingerprint(s.hostKey)
}
