package io.github.mangi.eta.agent.device

import io.github.mangi.eta.agent.adb.AdbAccess
import io.github.mangi.eta.agent.adb.AdbException
import io.github.mangi.eta.agent.adb.AdbSession
import io.github.mangi.eta.core.AgentLogger
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * 设备控制器真正需要的唯一能力：以某个身份把一条 shell 命令跑掉，并拿回原始字节。
 *
 * 这条接缝之前只有 root 一个实现，于是 `input`、`screencap`、`uiautomator dump` 这些
 * uid 2000 本来就允许的命令也被一起标成了"需要 Root"。身份收敛成接口后，控制器只关心
 * "有没有人肯跑这条命令"，跑它的是 su 还是 adbd 由 [ShellDeviceBackends] 现场决定。
 */
internal interface ShellDeviceBackend {
    /** 结果与日志里的身份标识，例如 root / adb。工具输出必须能说明这条是谁跑的。 */
    val label: String

    /** 不可用时回给模型的错误码。 */
    val unavailableCode: String

    /** 不可用时回给模型的人话，要说清缺的是哪个身份。 */
    val unavailableMessage: String

    /** 每次调用都现场判定：授权会被撤销，无线连接会掉，不能缓存成构造期的常量。 */
    fun isAvailable(): Boolean

    fun run(command: String, timeoutSeconds: Long, maxOutputBytes: Int): ShellOutcome

    /** stdout 刻意保持字节：截图是 PNG，走字符串往返会直接毁掉。 */
    data class ShellOutcome(
        val exitCode: Int,
        val stdout: ByteArray,
        val stderr: String,
        val unavailable: Boolean = false,
    ) {
        /** 与旧的 ShellTextResult.output 同形：stdout 与 stderr 合并、去空白，供纯文本调用方判断。 */
        fun outputText(): String = listOf(
            String(stdout, StandardCharsets.UTF_8),
            stderr,
        ).filter(String::isNotBlank).joinToString("\n").trim()
    }
}

/** 挑一个当前可用的执行后端：root 已授权优先走 su，其次无线调试的 adb；两者都没有才是占位实现。 */
internal object ShellDeviceBackends {
    fun provider(logger: AgentLogger): () -> ShellDeviceBackend {
        val root = RootShellDeviceBackend(logger)
        return {
            when {
                root.isAvailable() -> root
                AdbShellDeviceBackend.isAvailable() -> AdbShellDeviceBackend
                else -> NoShellDeviceBackend
            }
        }
    }
}

/** 两个身份都没有时的占位实现，让控制器只有一条"不可用"出口，不必到处判 null。 */
internal object NoShellDeviceBackend : ShellDeviceBackend {
    override val label: String = "none"
    override val unavailableCode: String = "SHELL_IDENTITY_REQUIRED"
    override val unavailableMessage: String = "此操作需要 root 或 adb 执行身份（特权通道），当前没有可用的特权通道"
    override fun isAvailable(): Boolean = false
    override fun run(command: String, timeoutSeconds: Long, maxOutputBytes: Int): ShellDeviceBackend.ShellOutcome =
        ShellDeviceBackend.ShellOutcome(-1, ByteArray(0), unavailableMessage, unavailable = true)
}

/** 以 `su -c` 执行；沿用命令信封标记来区分"没授权"和"命令自己失败"。 */
internal class RootShellDeviceBackend(private val logger: AgentLogger) : ShellDeviceBackend {
    override val label: String = "root"
    override val unavailableCode: String = "ROOT_REQUIRED"
    override val unavailableMessage: String = "此操作需要设备 Root 权限"

    override fun isAvailable(): Boolean = RootAccess.isGranted

    override fun run(command: String, timeoutSeconds: Long, maxOutputBytes: Int): ShellDeviceBackend.ShellOutcome {
        if (!isAvailable()) {
            return ShellDeviceBackend.ShellOutcome(-1, ByteArray(0), unavailableMessage, unavailable = true)
        }
        val envelope = RootCommandEnvelope(command)
        val result = runProcess(timeoutSeconds, RootAccess.suBinary, "-c", envelope.script, maxOutputBytes = maxOutputBytes)
        val rootOutput = envelope.inspect(result.stderr.decodeToString())
        if (rootOutput.denied(result.stderrComplete)) {
            RootAccess.markDenied()
            logger.warn("Agent root access outcome=denied code=ROOT_REQUIRED")
            // su 这次被拒不代表 adb 也不能用：退回无线调试那条路，别让一次拒绝断掉整套设备工具。
            if (AdbShellDeviceBackend.isAvailable()) {
                return AdbShellDeviceBackend.run(command, timeoutSeconds, maxOutputBytes)
            }
            return ShellDeviceBackend.ShellOutcome(
                exitCode = -1,
                stdout = ByteArray(0),
                stderr = "ROOT_REQUIRED",
                unavailable = true,
            )
        }
        return ShellDeviceBackend.ShellOutcome(
            exitCode = result.exitCode,
            stdout = result.output,
            stderr = rootOutput.stderr,
        )
    }

    private data class ProcessResult(
        val exitCode: Int,
        val output: ByteArray,
        val stderr: ByteArray,
        val stderrComplete: Boolean,
    )

    private fun runProcess(
        timeoutSeconds: Long,
        vararg command: String,
        maxOutputBytes: Int,
    ): ProcessResult {
        val process = runCatching {
            ProcessBuilder(*command).redirectErrorStream(false).start()
        }.getOrElse {
            return ProcessResult(-1, ByteArray(0), it.message.orEmpty().toByteArray(), true)
        }
        // 这条链路从不往 stdin 写东西：父进程这一端的管道不当场交回，就只有一个 fd 挂到 GC。
        runCatching { process.outputStream.close() }
        val output = BoundedByteCollector(maxOutputBytes)
        val stderr = BoundedByteCollector(maxOutputBytes)
        val outputThread = thread(name = "agent-shell-stdout") {
            process.inputStream.use { input -> output.readFrom(input) }
        }
        val stderrThread = thread(name = "agent-shell-stderr") {
            process.errorStream.use { input -> stderr.readFrom(input) }
        }
        if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            outputThread.join(500)
            stderrThread.join(500)
            return ProcessResult(
                ShellActionOutcomePolicy.PROCESS_TIMEOUT_EXIT_CODE,
                output.bytes(),
                "命令执行超时".toByteArray(),
                false,
            )
        }
        outputThread.join(500)
        stderrThread.join(500)
        return ProcessResult(process.exitValue(), output.bytes(), stderr.bytes(), stderr.completed)
    }

    /** root 与 adb 两条链路共用：读满为止，超出上限就停止累积但继续排空管道。 */
    private class BoundedByteCollector(private val limit: Int) {
        private val output = java.io.ByteArrayOutputStream()

        @Volatile
        var completed: Boolean = false
            private set

        fun readFrom(input: java.io.InputStream) {
            runCatching {
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) {
                        completed = true
                        break
                    }
                    output.write(buffer, 0, minOf(read, limit - output.size()))
                }
            }.onFailure { throwable ->
                if (throwable !is java.io.IOException) throw throwable
            }
        }

        fun bytes(): ByteArray = output.toByteArray()
    }
}

/** 以无线 adb 的 shell 身份（uid 2000）执行；连接不可用时把 adb 的错误码原样带出去。 */
internal object AdbShellDeviceBackend : ShellDeviceBackend {
    override val label: String = "adb"
    override val unavailableCode: String = "ADB_IDENTITY_REQUIRED"
    override val unavailableMessage: String = "此操作需要 adb 执行身份，请在系统增强里开启并连接"

    override fun isAvailable(): Boolean = AdbAccess.isConnected

    override fun run(command: String, timeoutSeconds: Long, maxOutputBytes: Int): ShellDeviceBackend.ShellOutcome {
        val result: AdbSession.ByteResult = AdbAccess.executeBytes(
            command,
            timeoutMillis = timeoutSeconds * 1000,
            maxOutputBytes = maxOutputBytes,
        )
        if (result.errorCode == AdbException.CODE_UNREACHABLE || result.errorCode == AdbException.CODE_NO_KEY ||
            result.errorCode == AdbException.CODE_KEY_UNTRUSTED || result.errorCode == AdbException.CODE_AUTH_DENIED
        ) {
            return ShellDeviceBackend.ShellOutcome(
                exitCode = -1,
                stdout = ByteArray(0),
                stderr = result.stderr,
                unavailable = true,
            )
        }
        return ShellDeviceBackend.ShellOutcome(
            exitCode = if (result.timedOut) ShellActionOutcomePolicy.PROCESS_TIMEOUT_EXIT_CODE else result.exitCode,
            stdout = result.stdout,
            stderr = result.stderr,
        )
    }
}
