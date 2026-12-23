package io.github.mangi.eta.agent.adb

import io.github.mangi.eta.core.AndroidAgentLogger
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

/**
 * Eta 侧使用 adb 的入口：持有一条长连接，把命令跑成有界、带退出码的结果。
 *
 * 字段刻意与 BoundedRootCommandExecutor.Result 对齐，等执行身份接口层收敛后
 * 两者共用同一个结果类型。
 */
internal class AdbSession private constructor(
    private val client: AdbClient,
    private val endpoint: String,
) {

    val identity: String = "adb"

    /** 连接是否还能用；无线 adbd 掉线后 socket 只会静默死掉，靠这个判断要不要重连。 */
    val isAlive: Boolean get() = client.isOpen

    /** 读循环因对端断开而终止时回调；主动 close 也会触发，调用方按身份判断是否还归自己管。 */
    internal fun onTerminated(listener: () -> Unit) {
        client.onTerminated = listener
    }

    /** adbd 在 A_CNXN 里回送的设备属性，用来在设置页显示"连的是哪台机器"。 */
    val remoteBanner: String get() = client.remoteBanner

    data class Result(
        val exitCode: Int,
        val stdout: String,
        val stderr: String,
        val timedOut: Boolean,
        val truncated: Boolean,
        val errorCode: String = "",
        val stdoutTruncated: Boolean = false,
        val stderrTruncated: Boolean = false,
    ) {
        val ok: Boolean get() = exitCode == 0 && !timedOut && errorCode.isBlank()

        companion object {
            fun failed(code: String, message: String = ""): Result =
                Result(-1, "", message, timedOut = false, truncated = false, errorCode = code)
        }
    }

    /**
     * 二进制安全的命令结局：stdout 原样保留字节。
     *
     * [Result] 把 stdout 解码成字符串，PNG 这类负载经 UTF-8 往返就毁了，所以 screencap
     * 之类的调用必须走这个类型，不能图省事复用文本结果。
     */
    data class ByteResult(
        val exitCode: Int,
        val stdout: ByteArray,
        val stderr: String,
        val timedOut: Boolean,
        val truncated: Boolean,
        val errorCode: String = "",
        val stdoutTruncated: Boolean = false,
        val stderrTruncated: Boolean = false,
    ) {
        val ok: Boolean get() = exitCode == 0 && !timedOut && errorCode.isBlank()

        companion object {
            fun failed(code: String, message: String = ""): ByteResult =
                ByteResult(-1, ByteArray(0), message, timedOut = false, truncated = false, errorCode = code)
        }
    }

    fun execute(
        command: String,
        timeoutMillis: Long = DEFAULT_TIMEOUT_MS,
        maxOutputBytes: Int = DEFAULT_MAX_OUTPUT_BYTES,
        input: ByteArray? = null,
    ): Result = run(command, timeoutMillis, maxOutputBytes, input).let { raw ->
        Result(
            exitCode = raw.exitCode,
            stdout = String(raw.stdout, StandardCharsets.UTF_8),
            stderr = raw.stderr,
            timedOut = raw.timedOut,
            truncated = raw.truncated,
            errorCode = raw.errorCode,
            stdoutTruncated = raw.stdoutTruncated,
            stderrTruncated = raw.stderrTruncated,
        )
    }

    /** 与 [execute] 同一条链路，但 stdout 不被解码，供截图等二进制输出使用。 */
    fun executeBytes(
        command: String,
        timeoutMillis: Long = DEFAULT_TIMEOUT_MS,
        maxOutputBytes: Int = DEFAULT_MAX_OUTPUT_BYTES,
        input: ByteArray? = null,
    ): ByteResult = run(command, timeoutMillis, maxOutputBytes, input)

    private fun run(
        command: String,
        timeoutMillis: Long,
        maxOutputBytes: Int,
        input: ByteArray?,
    ): ByteResult {
        val limit = maxOutputBytes.coerceIn(1, MAX_MAX_OUTPUT_BYTES)
        val started = System.currentTimeMillis()
        val stdout = ByteArrayOutputStream()
        val stderr = ByteArrayOutputStream()
        var exit = -1
        var timedOut = false
        var truncated = false
        var stdoutTruncated = false
        var stderrTruncated = false
        var unknownPacketId = -1
        var failure: AdbException? = null
        var lostCause: Throwable? = null
        var partialPacketBytes = 0
        var stream: AdbStream? = null
        try {
            stream = client.shell(command)
            if (input != null) {
                stream.writeStdin(input)
                // 空 stdin 包即 EOF，命令才能从读输入的地方往下走。
                stream.closeStdin()
            }
            val deadline = started + timeoutMillis.coerceAtMost(MAX_TIMEOUT_MS)
            while (true) {
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0) {
                    timedOut = true
                    break
                }
                val frame = stream.poll(remaining)
                if (frame == null) {
                    if (stream.ended) break
                    continue
                }
                when (frame) {
                    is AdbStream.Frame.Stdout -> {
                        val dropped = truncate(stdout, frame.bytes, limit)
                        stdoutTruncated = dropped || stdoutTruncated
                        truncated = dropped || truncated
                    }
                    is AdbStream.Frame.Stderr -> {
                        val dropped = truncate(stderr, frame.bytes, limit)
                        stderrTruncated = dropped || stderrTruncated
                        truncated = dropped || truncated
                    }
                    is AdbStream.Frame.Exit -> exit = frame.code
                    // 包类型不认识就等于这一帧被丢掉了，必须在结果里留痕，否则现场只看得到"没输出"。
                    is AdbStream.Frame.Unknown -> if (unknownPacketId < 0) unknownPacketId = frame.id
                }
                if (exit >= 0) break
            }
        } catch (e: AdbException) {
            failure = e
        } catch (e: Throwable) {
            failure = AdbException(e.message ?: "adb 连接中断", AdbException.CODE_UNREACHABLE)
        } finally {
            // 连接先没的时候，这里既拿不到异常（poll 只是返回 null），也拿不到退出码，
            // 于是结果里只剩 ADB_NO_EXIT_CODE——把断开的原因从流和连接上各捞一次，别让它只留在日志里。
            lostCause = if (exit < 0 && !timedOut && failure == null) stream?.endCause ?: client.failureCause else null
            partialPacketBytes = stream?.pendingRemainder ?: 0
            runCatching { stream?.close() }
        }
        val errorText = when {
            failure != null -> "\n[${failure.code}] ${failure.message ?: ""}"
            lostCause != null -> "\n[${lostCause.adbErrorCode()}] 连接在命令给出退出码之前断开：" +
                (lostCause.message ?: lostCause::class.java.simpleName)
            else -> ""
        }
        val unknownNote =
            if (unknownPacketId < 0 || failure != null) "" else "\n[ADB_UNKNOWN_PACKET id=$unknownPacketId]"
        // 缓冲区里那半包再没人来取了：不点名，一段被切短的 stdout 和一条本来就只输出这么多的命令长得一样。
        val partialNote = if (partialPacketBytes == 0) {
            ""
        } else {
            "\n[ADB_PARTIAL_PACKET $partialPacketBytes bytes] 对端最后一部分没有发完，上面的输出不完整"
        }
        return ByteResult(
            exitCode = if (timedOut || failure != null) -1 else exit,
            stdout = stdout.toByteArray(),
            stderr = String(stderr.toByteArray(), StandardCharsets.UTF_8) + errorText + unknownNote + partialNote,
            timedOut = timedOut,
            truncated = truncated || partialPacketBytes > 0,
            stdoutTruncated = stdoutTruncated,
            stderrTruncated = stderrTruncated,
            errorCode = when {
                failure != null -> failure.code
                timedOut -> "ADB_TIMED_OUT"
                lostCause != null -> lostCause.adbErrorCode()
                unknownPacketId >= 0 -> "ADB_UNKNOWN_PACKET"
                exit < 0 -> "ADB_NO_EXIT_CODE"
                else -> ""
            },
        ).also { result ->
            // 一条命令的耗时是他判断"工具那十几秒卡在哪"的唯一线索，但全量落盘会被截图之类的大输出刷满，
            // 所以只把慢的和失败的抬进诊断文件：快的那几十毫秒本来就不在答案里。
            val elapsed = System.currentTimeMillis() - started
            val line = "Agent adb command endpoint=$endpoint " +
                "outcome=${if (result.ok) "completed" else "failed"} " +
                "exit=${result.exitCode} code=${result.errorCode} timeout=${result.timedOut} " +
                "output_bytes=${result.stdout.size + result.stderr.length} " +
                "elapsed_ms=$elapsed " +
                "command=${command.take(120)}"
            if (!result.ok || elapsed >= SLOW_COMMAND_LOG_MS) {
                AndroidAgentLogger.info(line)
            } else {
                AndroidAgentLogger.debug { line }
            }
        }
    }

    /** 打开一条不经过 shell 解析的服务流，供 sync/file-sync 之类的协议扩展使用。 */
    fun openService(service: String): AdbStream = client.open(service)

    /**
     * 连到设备侧一个已存在的 abstract unix socket（对端用 `LocalServerSocket` 监听）。
     *
     * 用途是**连接态的判活**：与常驻的 shell-uid 进程（虚拟屏持有者那一类）之间，对端进程一退出，
     * adbd 立刻把这路流关掉、A_CLSE 到达本端 `stream.ended`——不用再拿账本心跳去猜它还在不在。
     * 对端没在听时 adbd 直接拒绝这条路（抛 [AdbException]），所以"连不上"本身就是答案。
     */
    fun openLocalSocket(name: String): AdbStream =
        client.open(AdbProtocol.LOCAL_ABSTRACT_PREFIX + name)

    fun close() {
        runCatching { client.close() }
    }

    private fun truncate(target: ByteArrayOutputStream, bytes: ByteArray, limit: Int): Boolean {
        val remaining = limit - target.size()
        if (remaining <= 0) return true
        target.write(bytes, 0, minOf(remaining, bytes.size))
        return bytes.size > remaining
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS = 15_000L
        const val DEFAULT_MAX_OUTPUT_BYTES = 256 * 1024
        /**
         * adb 这条链路上唯一的时间上限：`terminal` 目录对 `timeout_ms` 声明的那个最大值，两处必须同数。
         *
         * 上层执行器以前自己另写了一份更小的上限，模型按说明要 180 秒、实际只给 120 秒，
         * 回执里又没有这一秒是被谁削掉的。改成一个来源，由 TimeoutPromiseConsistencyGuardTest 钉住。
         *
         * 2026-11-11 从 180 秒放宽到 30 分钟：装包、编译、解包这类正常工序本来就超过三分钟，
         * 原来的上限会把做对的任务判成超时。默认值仍是 30 秒，只有模型明确要更久时才走到这个顶。
         */
        const val MAX_TIMEOUT_MS = 1_800_000L
        private const val SLOW_COMMAND_LOG_MS = 500L
        // 高分屏的无损 PNG 会超过 2 MB；上限太低不是省内存，而是把截图静默截成坏图。
        private const val MAX_MAX_OUTPUT_BYTES = 8 * 1024 * 1024

        /** 建立一条到 adbd 的连接；失败时抛 AdbException，由上层映射成工具错误码。 */
        fun connect(host: String, port: Int, identity: AdbIdentity): AdbSession {
            val client = AdbClient(host, port, identity)
            try {
                client.connect()
            } catch (e: Throwable) {
                runCatching { client.close() }
                throw e
            }
            return AdbSession(client, "$host:$port")
        }
    }
}

/**
 * 断开的原因归到一个错误码上。
 *
 * 读线程留下的可能是 SocketTimeoutException、EOFException 这类不带我们码的 JDK 异常。这里不猜它们各自
 * 意味着什么，只统一收成 [AdbException.CODE_CLOSED]：调用方要分清的是"对端没了"和"这条命令自己没回
 * 退出码"——前者是我们的连接，后者是设备侧的行为，处置完全不同，之前两者都只剩 ADB_NO_EXIT_CODE。
 */
internal fun Throwable.adbErrorCode(): String =
    (this as? AdbException)?.code ?: AdbException.CODE_CLOSED
