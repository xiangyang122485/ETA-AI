package io.github.mangi.eta.agent.device

import io.github.mangi.eta.agent.adb.AdbAccess
import io.github.mangi.eta.agent.adb.AdbSession
import io.github.mangi.eta.core.AndroidAgentLogger
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * 特权命令的统一入口：root 已授权先走 su，失败再退回无线调试的 adbd。
 *
 * 显示、Frida 这些功能原来直接绑死 adb。有 root 的机器应当恢复官方那条 root 链路，
 * 没有 root 的机器保持原样——身份选择只在这一处决定，调用方拿到的结果类型也一致。
 */
internal object PrivilegedShell {

    val available: Boolean get() = RootAccess.isGranted || AdbAccess.isEnabled

    val identity: String
        get() = when {
            RootAccess.isGranted -> "root"
            AdbAccess.isEnabled -> "adb"
            else -> "none"
        }

    fun execute(
        command: String,
        timeoutMillis: Long = AdbSession.DEFAULT_TIMEOUT_MS,
        maxOutputBytes: Int = AdbSession.DEFAULT_MAX_OUTPUT_BYTES,
        input: ByteArray? = null,
    ): AdbSession.Result {
        if (RootAccess.isGranted) {
            val rooted = BoundedRootCommandExecutor(AndroidAgentLogger).use {
                it.execute(command, timeoutMillis, maxOutputBytes, input)
            }
            if (rooted.errorCode != "ROOT_REQUIRED" && rooted.errorCode != "ROOT_UNAVAILABLE") {
                return AdbSession.Result(
                    exitCode = rooted.exitCode,
                    stdout = rooted.stdout,
                    stderr = rooted.stderr,
                    timedOut = rooted.timedOut,
                    truncated = rooted.truncated,
                    errorCode = rooted.errorCode,
                )
            }
            AndroidAgentLogger.warn(
                "PrivilegedShell: root 执行失败（${rooted.errorCode}），改用 adb 通道",
            )
        }
        if (AdbAccess.isEnabled) {
            return AdbAccess.execute(command, timeoutMillis, maxOutputBytes, input)
        }
        return AdbSession.Result.failed(
            "ROOT_REQUIRED",
            "需要 root 或 adb 执行身份：请在系统增强里授予 root 或开启无线调试",
        )
    }

    fun executeBytes(
        command: String,
        timeoutMillis: Long = AdbSession.DEFAULT_TIMEOUT_MS,
        maxOutputBytes: Int = AdbSession.DEFAULT_MAX_OUTPUT_BYTES,
        input: ByteArray? = null,
    ): AdbSession.ByteResult {
        if (RootAccess.isGranted) {
            val rooted = runSu(command, timeoutMillis, maxOutputBytes, input)
            if (rooted.errorCode != "ROOT_REQUIRED" && rooted.errorCode != "ROOT_UNAVAILABLE") {
                return rooted
            }
            AndroidAgentLogger.warn(
                "PrivilegedShell: root 执行失败（${rooted.errorCode}），改用 adb 通道",
            )
        }
        if (AdbAccess.isEnabled) {
            return AdbAccess.executeBytes(command, timeoutMillis, maxOutputBytes, input)
        }
        return AdbSession.ByteResult.failed(
            "ROOT_REQUIRED",
            "需要 root 或 adb 执行身份：请在系统增强里授予 root 或开启无线调试",
        )
    }

    /**
     * su 的字节通道。退出码 0 但 stderr 为空才算成功；su 被拒或不存在时给出明确错误码，
     * 让上层有机会退回 adb。
     */
    private fun runSu(
        command: String,
        timeoutMillis: Long,
        maxOutputBytes: Int,
        input: ByteArray?,
    ): AdbSession.ByteResult {
        val process = try {
            ProcessBuilder(RootAccess.suBinary, "-c", command).start()
        } catch (failure: Exception) {
            return AdbSession.ByteResult.failed(
                "ROOT_UNAVAILABLE",
                failure.message ?: "su 无法启动",
            )
        }
        var stdout = ByteArray(0)
        var stderr = ""
        var stdoutTruncated = false
        val outThread = thread(isDaemon = true) {
            val buffer = ByteArrayOutputStream()
            val chunk = ByteArray(8 * 1024)
            process.inputStream.use { stream ->
                while (true) {
                    val read = stream.read(chunk)
                    if (read <= 0) break
                    val room = maxOutputBytes - buffer.size()
                    if (room <= 0) {
                        stdoutTruncated = true
                        continue
                    }
                    buffer.write(chunk, 0, minOf(read, room))
                    if (read > room) stdoutTruncated = true
                }
            }
            stdout = buffer.toByteArray()
        }
        val errThread = thread(isDaemon = true) {
            stderr = process.errorStream.bufferedReader().use { it.readText() }
        }
        if (input != null) {
            runCatching { process.outputStream.use { it.write(input) } }
        } else {
            runCatching { process.outputStream.close() }
        }
        val finished = runCatching {
            process.waitFor(timeoutMillis, TimeUnit.MILLISECONDS)
        }.getOrDefault(false)
        if (!finished) {
            process.destroyForcibly()
            outThread.join(500)
            errThread.join(500)
            return AdbSession.ByteResult(
                exitCode = -1,
                stdout = stdout,
                stderr = stderr,
                timedOut = true,
                truncated = stdoutTruncated,
            )
        }
        outThread.join(2_000)
        errThread.join(2_000)
        val exit = process.exitValue()
        val denied = exit != 0 &&
            (stderr.contains("Permission denied") || stderr.contains("not found"))
        return AdbSession.ByteResult(
            exitCode = exit,
            stdout = stdout,
            stderr = stderr,
            timedOut = false,
            truncated = stdoutTruncated,
            errorCode = if (denied) "ROOT_REQUIRED" else "",
        )
    }
}
