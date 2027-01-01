package io.github.mangi.eta.agent.device

import io.github.mangi.eta.core.AgentLogger
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 只执行 Eta 内部构造的固定特权命令。调用方不得把模型参数直接拼成脚本。
 *
 * 输出在读取时即截断，但仍持续排空管道，避免子进程因缓冲区写满而挂起。
 *
 * 通道优先：本机最高可用权限是无线调试的 adbd，[channel] 给了就走它；`su` 那条路保留，
 * 只在通道没开启时才用——所以未开启特权通道的普通 App 里行为与从前一致。
 */
internal class BoundedRootCommandExecutor(
    private val logger: AgentLogger,
    private val rootAvailable: () -> Boolean = { RootAccess.isGranted },
    private val channel: PrivilegedCommandChannel? = null,
) : AutoCloseable {
    private val activeProcesses = ConcurrentHashMap.newKeySet<Process>()
    private val closed = AtomicBoolean(false)

    fun execute(
        command: String,
        timeoutMillis: Long = DEFAULT_TIMEOUT_MS,
        maxOutputBytes: Int = DEFAULT_MAX_OUTPUT_BYTES,
        input: ByteArray? = null,
    ): Result {
        if (input != null && input.size > 128 * 1024) return Result.failed("ROOT_INPUT_LIMIT")
        if (closed.get()) return Result.failed("ROOT_EXECUTOR_CLOSED")
        // 官方原本的 root 链路优先：su 已授权就先走它；这条路真走不通再退回 adb 通道。
        // 反过来，没有 root 的机器仍然完全走 adb，行为与之前一致。
        if (rootAvailable()) {
            val rooted = executeAsRoot(command, timeoutMillis, maxOutputBytes, input)
            if (rooted.errorCode != "ROOT_REQUIRED" && rooted.errorCode != "ROOT_UNAVAILABLE") {
                return rooted
            }
        }
        val viaChannel = channel?.run(command, timeoutMillis, maxOutputBytes, input)
        if (viaChannel != null) {
            logOutcome(channel.name, viaChannel)
            return viaChannel
        }
        return Result.failed("ROOT_REQUIRED")
    }

    private fun executeAsRoot(
        command: String,
        timeoutMillis: Long,
        maxOutputBytes: Int,
        input: ByteArray?,
    ): Result {
        if (!rootAvailable()) return Result.failed("ROOT_REQUIRED")
        val envelope = RootCommandEnvelope(command)
        val process = runCatching {
            // 上游 4.0.3：用 su -mm 切入全局挂载命名空间，避免 App 数据隔离导致看不到其他应用目录。
            ProcessBuilder(RootAccess.suBinary, "-mm", "-c", envelope.script)
                .redirectErrorStream(false)
                .start()
        }.getOrElse {
            return Result.failed("ROOT_UNAVAILABLE")
        }
        if (!activeProcesses.add(process) || closed.get()) {
            terminate(process)
            return Result.failed("ROOT_EXECUTOR_CLOSED")
        }

        val ioPool = Executors.newFixedThreadPool(if (input == null) 2 else 3)
        return try {
            val stdoutFuture = ioPool.submit<BoundedOutput> {
                process.inputStream.use { it.readBounded(maxOutputBytes) }
            }
            val stderrFuture = ioPool.submit<BoundedOutput> {
                process.errorStream.use {
                    it.readBounded(maxOutputBytes.coerceIn(1, MAX_MAX_OUTPUT_BYTES) + envelope.markerBytes)
                }
            }
            // 正文从 stdin 传递，避免进入 su/app_process 的进程参数。
            val inputFuture = if (input == null) {
                process.outputStream.close()
                null
            } else ioPool.submit { process.outputStream.use { it.write(input) } }
            val completed = runCatching {
                process.waitFor(timeoutMillis.coerceIn(500L, MAX_TIMEOUT_MS), TimeUnit.MILLISECONDS)
            }.getOrDefault(false)
            if (!completed) {
                terminate(process)
            }
            val stdoutRead = runCatching { stdoutFuture.get(IO_JOIN_TIMEOUT_MS, TimeUnit.MILLISECONDS) }.getOrNull()
            val stdout = stdoutRead ?: BoundedOutput.EMPTY
            val stderrRead = runCatching { stderrFuture.get(IO_JOIN_TIMEOUT_MS, TimeUnit.MILLISECONDS) }.getOrNull()
            val stderr = stderrRead ?: BoundedOutput.EMPTY
            val rootOutput = envelope.inspect(stderr.text)
            // 写 stdin 失败多数只是子进程不读输入（true/echo/只读查询）触发的 Broken pipe，
            // 命令本身可能已经成功；成败只以退出码与超时为准，输入结果仅用于诊断日志。
            val inputWritten = inputFuture == null || runCatching { inputFuture.get(IO_JOIN_TIMEOUT_MS, TimeUnit.MILLISECONDS) }.isSuccess
            if (!inputWritten) logger.debug { "Agent privileged command stdin write skipped error=broken_pipe" }
            if (stderrRead != null && rootOutput.denied(completed)) {
                RootAccess.markDenied()
                logger.warn("Agent root access outcome=denied code=ROOT_REQUIRED")
                return Result.failed("ROOT_REQUIRED")
            }
            Result(
                exitCode = if (completed) runCatching { process.exitValue() }.getOrDefault(-1) else -2,
                stdout = stdout.text,
                stderr = rootOutput.stderr,
                timedOut = !completed,
                truncated = stdout.truncated || stderr.truncated,
                errorCode = when {
                    stdoutRead == null || stderrRead == null -> "ROOT_OUTPUT_FAILED"
                    else -> ""
                },
            )
        } finally {
            activeProcesses.remove(process)
            terminate(process)
            ioPool.shutdownNow()
        }.also { result -> logOutcome("su", result) }
    }

    /** 排空管道那段两条通道共用，所以耗时与截断也按同一条口径记下来。 */
    private fun logOutcome(channel: String, result: Result) {
        logger.debug {
            "Agent privileged command channel=$channel outcome=${if (result.ok) "completed" else "failed"} " +
                "exit=${result.exitCode} timeout=${result.timedOut} code=${result.errorCode} " +
                "output_chars=${result.stdout.length + result.stderr.length} " +
                "truncated=${result.truncated}"
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        activeProcesses.toList().forEach(::terminate)
        activeProcesses.clear()
    }

    private fun terminate(process: Process) {
        if (process.isAlive) {
            runCatching { process.destroy() }
            runCatching { process.waitFor(250L, TimeUnit.MILLISECONDS) }
        }
        if (process.isAlive) runCatching { process.destroyForcibly() }
        runCatching { process.outputStream.close() }
        runCatching { process.inputStream.close() }
        runCatching { process.errorStream.close() }
    }

    private fun InputStream.readBounded(maxBytes: Int): BoundedOutput {
        val limit = maxBytes.coerceIn(1, MAX_MAX_OUTPUT_BYTES)
        val collected = ByteArrayOutputStream(limit.coerceAtMost(32 * 1024))
        val buffer = ByteArray(8 * 1024)
        var truncated = false
        while (true) {
            val read = read(buffer)
            if (read < 0) break
            val remaining = limit - collected.size()
            if (remaining > 0) collected.write(buffer, 0, read.coerceAtMost(remaining))
            if (read > remaining) truncated = true
        }
        return BoundedOutput(
            text = collected.toString(StandardCharsets.UTF_8.name()),
            truncated = truncated,
        )
    }

    data class Result(
        val exitCode: Int,
        val stdout: String,
        val stderr: String,
        val timedOut: Boolean,
        val truncated: Boolean,
        val errorCode: String = "",
    ) {
        val ok: Boolean get() = exitCode == 0 && !timedOut && errorCode.isBlank()

        companion object {
            fun failed(code: String): Result = Result(
                exitCode = -1,
                stdout = "",
                stderr = "",
                timedOut = false,
                truncated = false,
                errorCode = code,
            )
        }
    }

    private data class BoundedOutput(
        val text: String,
        val truncated: Boolean,
    ) {
        companion object {
            val EMPTY = BoundedOutput("", truncated = false)
        }
    }

    private companion object {
        /** 调用方没写预算时的默认值；固定内部命令正常都在一两秒内返回。 */
        const val DEFAULT_TIMEOUT_MS = 15_000L

        /**
         * 一条固定特权命令的时间上限。以前是 30 秒：复制正在使用的数据库、扫全机存储统计
         * 这类工序会被静默截断成「命令超时」，调用方再按自己的预算重试也超不过这一格。
         */
        const val MAX_TIMEOUT_MS = 180_000L
        const val DEFAULT_MAX_OUTPUT_BYTES = 256 * 1024
        const val MAX_MAX_OUTPUT_BYTES = 2 * 1024 * 1024
        const val IO_JOIN_TIMEOUT_MS = 2_000L
    }
}
