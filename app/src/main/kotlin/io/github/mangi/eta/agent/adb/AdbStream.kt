package io.github.mangi.eta.agent.adb

import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * 一条 ADB 逻辑流。
 *
 * shell,v2,raw 的负载不是裸字节，而是若干 `id(1) + length(4, 小端) + data` 包，
 * 包头可能被 A_WRTE 分片从中间切断，所以要跨帧缓冲后再解析。
 */
internal class AdbStream(
    private val client: AdbClient,
    val localId: Int,
    val service: String,
) {

    sealed class Frame {
        class Stdout(val bytes: ByteArray) : Frame()
        class Stderr(val bytes: ByteArray) : Frame()
        class Exit(val code: Int) : Frame()

        /**
         * 表外的包类型。adbd 的 shell v2 id 取值只能实测，不能凭印象写死；
         * 认出错了必须看得见，否则调试时表现为"命令没有任何输出"这种最难查的样子。
         */
        class Unknown(val id: Int, val bytes: ByteArray) : Frame()
    }

    @Volatile
    var remoteId = -1
        private set

    @Volatile
    var ended = false
        private set

    @Volatile
    private var failure: Throwable? = null

    /** A_OPEN 的应答。用闩而不是队列，避免 OKAY 早于 awaitOpened 到达时丢掉信号。 */
    private val opened = java.util.concurrent.CountDownLatch(1)

    /** 这条流是被谁结束的：连接断开时有值，adbd 正常回 A_CLSE 时是 null。 */
    val endCause: Throwable? get() = failure

    /**
     * 还差一块才凑成完整包的字节数。
     *
     * 流结束时它不为零，说明对端最后一截没发完，而这段字节谁都不会再来取——调用方必须把它算作
     * "输出被切了"，不然一份少了几十字节的 stdout 看起来和完整的一模一样。
     */
    val pendingRemainder: Int get() = pending.size

    /**
     * 每发出一帧 A_WRTE，要等到对应 A_OKAY 才能发下一帧。
     *
     * 这里要的是监视器本身（`wait`／`notifyAll`），`kotlin.Any` 不暴露这两个方法，所以留着 java.lang.Object。
     */
    private val readyLock = Object()
    private var acknowledgements = 0
    internal val writeLock = Any()
    private val frames = LinkedBlockingQueue<Frame>()

    private var pending = ByteArray(0)

    private val isShellV2 get() = service.startsWith(AdbProtocol.SHELL_V2_FAMILY_PREFIX)

    fun awaitOpened() {
        if (!opened.await(OPEN_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
            throw AdbException("打开流超时：$service", AdbException.CODE_UNREACHABLE)
        }
        if (remoteId < 0) {
            // 连接先没了，不是 adbd 拒了这条流：读线程一死就放行这个闩，此时 remoteId 还是 -1，
            // 和"adbd 只回了一个 A_CLSE"长得一模一样。这两种必须分开报——AdbAccess 把 AUTH_DENIED
            // 映射成"去手机上点允许"，而断开时那一步压根没问题，把人引过去就是引到死路上。
            if (!client.isOpen) {
                val lost = failure ?: client.failureCause
                throw AdbException(
                    "adb 连接在打开流 ${service.take(80)} 期间断开：" +
                        (lost?.message ?: lost?.let { it::class.java.simpleName } ?: "连接已关闭"),
                    AdbException.CODE_UNREACHABLE,
                    lost,
                )
            }
            // adbd 在打开阶段只回一个 A_CLSE，不附带原因，所以这里只能把可能列全。
            // 对 localabstract 来说最常见的那一种是「那个 socket 根本没人监听」——那是正常答案，
            // 不是故障：判活要靠它，文案把它和"未授权"混在一起就会把人往授权那条死路上引。
            throw AdbException(
                "adbd 在打开阶段关掉了这条流：${service.take(80)}" +
                    "（本地 socket 无人监听／该服务不被支持／被 SELinux 或权限拦截）",
                AdbException.CODE_AUTH_DENIED,
            )
        }
    }

    fun awaitReady(timeoutMillis: Long) = synchronized(readyLock) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        while (acknowledgements == 0 && !ended) {
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0) throw AdbException("等待对端确认写入超时", AdbException.CODE_UNREACHABLE)
            TimeUnit.NANOSECONDS.timedWait(readyLock, remaining)
        }
        // 先到的真实确认仍然有效；关闭通知只唤醒等待，不能冒充确认。
        if (acknowledgements > 0) {
            acknowledgements--
        } else {
            ensureWritable()
        }
    }

    internal fun ensureWritable() {
        failure?.let {
            throw AdbException("写入通道已断开：${it.message}", AdbException.CODE_UNREACHABLE, it)
        }
        if (ended) throw AdbException("流已结束", AdbException.CODE_CLOSED)
    }

    /** 阻塞取下一个输出帧；返回 null 表示没有更多数据（配合 ended 判断是否结束）。 */
    fun poll(timeoutMillis: Long): Frame? = frames.poll(timeoutMillis, TimeUnit.MILLISECONDS)

    fun writeStdin(bytes: ByteArray) {
        if (bytes.isEmpty()) return
        sendPacket(SHELL_V2_STDIN, bytes)
    }

    /**
     * 往这条流上写一段裸数据。
     *
     * shell v2 家族要套 `id + 长度` 包头，其余服务（`localabstract:`、`sync:`、shell v1）的负载就是裸字节：
     * 给它们套上包头，对端读到的是 `00 00000005` 这五个凭空多出来的字节，socket 那头永远等不到它要的握手。
     * 分岔规则必须和接收侧 [onData] 用的是同一条，否则一边加、一边不加。
     */
    fun write(bytes: ByteArray) {
        if (bytes.isEmpty()) return
        client.writeStreamData(this, encodeWritePayload(service, bytes))
    }

    /**
     * 告诉 adbd「输入发完了」：一个 id=4、长度为 0 的包。
     *
     * 不是 id=0 的空包。真机实测（vivo 测试机 / adbd 37.0.1）：id=0 长度为 0 的包 adbd 照样
     * 回 A_OKAY，但子进程继续挂在读 stdin 上，`cat > f; echo AFTER_EOF` 一个字节都不回；
     * 换成 id=4 的空包，22ms 就打出 AFTER_EOF 并带退出码 0。PC 上参考客户端的
     * `ADB_TRACE=transport` 抓到它在 stdin 读完时写的正是 `04 00000000`，两边对得上。
     * 这个区别很贵：文件工具的 write_file（`cat > 路径`）和 list_directory（`sh -s`）都靠它收尾，
     * 收不到 EOF 就各自把 20 秒预算烧满后报 FILE_TIMEOUT。
     *
     * id=4 就是 [SHELL_V2_WINDOW_SIZE]：adbd 只在这个号上认 EOF，负载为 0 时不当窗口尺寸处理；
     * 带数据的 4 号包则被直接丢弃（实测用 4 号发 "y\n"，文件里 0 字节）。
     */
    fun closeStdin() {
        sendPacket(SHELL_V2_WINDOW_SIZE, ByteArray(0))
    }

    fun resize(columns: Int, rows: Int) {
        val payload = java.nio.ByteBuffer.allocate(16).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            .putInt(columns).putInt(rows).putInt(0).putInt(0).array()
        sendPacket(SHELL_V2_WINDOW_SIZE, payload)
    }

    /** 结束这条流；之后任何写入都会失败。 */
    fun close() {
        markEnded(null)
        client.closeStream(this)
    }

    /**
     * 发一个 shell v2 包。
     *
     * 包类型直接暴露给调用方：PTY 的窗口大小、stdin 的 EOF 都只是这条通道的不同用法，
     * 而实测 adbd 的 id 取值时也必须能手工指定 id。
     */
    fun sendPacket(id: Int, payload: ByteArray) {
        val header = java.nio.ByteBuffer.allocate(V2_HEADER_LENGTH).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            .put(id.toByte()).putInt(payload.size).array()
        client.writeStreamData(this, header + payload)
    }

    fun onOpenOkay(remoteId: Int) {
        this.remoteId = remoteId
        opened.countDown()
    }

    fun onWriteOkay() = synchronized(readyLock) {
        if (!ended) {
            acknowledgements++
            readyLock.notifyAll()
        }
    }

    fun onData(chunk: ByteArray) {
        if (chunk.isEmpty()) return
        if (!isShellV2) {
            frames.offer(Frame.Stdout(chunk))
            return
        }
        pending += chunk
        drainPackets()
    }

    private fun drainPackets() {
        while (pending.size >= V2_HEADER_LENGTH) {
            val id = pending[0].toInt() and 0xFF
            val length = java.nio.ByteBuffer.wrap(pending, 1, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).int
            if (length < 0 || length > MAX_V2_PACKET) {
                markEnded(AdbException("shell v2 包长度异常：$length", AdbException.CODE_PROTOCOL))
                return
            }
            if (pending.size < V2_HEADER_LENGTH + length) return
            val body = pending.copyOfRange(V2_HEADER_LENGTH, V2_HEADER_LENGTH + length)
            pending = pending.copyOfRange(V2_HEADER_LENGTH + length, pending.size)
            when (id) {
                SHELL_V2_STDOUT -> if (body.isNotEmpty()) frames.offer(Frame.Stdout(body))
                SHELL_V2_STDERR -> if (body.isNotEmpty()) frames.offer(Frame.Stderr(body))
                // 实测退出码是 1 字节负载（id=3 len=1 值为 0x07），不是 4 字节 int；
                // 取首字节对 4 字节小端也成立（shell 退出码本来就被截到 8 位）。
                // 负载为空或长度异常一律按未知包上报，绝不让解析异常从读线程逃出去。
                SHELL_V2_EXIT -> if (body.isNotEmpty()) {
                    frames.offer(Frame.Exit(body[0].toInt() and 0xFF))
                } else {
                    frames.offer(Frame.Unknown(id, body))
                }
                else -> frames.offer(Frame.Unknown(id, body))
            }
        }
    }

    fun onRemoteClosed() = markEnded(null)

    fun onFailure(cause: Throwable) = markEnded(cause)

    private fun markEnded(cause: Throwable?) {
        synchronized(readyLock) {
            if (ended) return
            failure = cause
            ended = true
            opened.countDown()
            readyLock.notifyAll()
        }
    }

    companion object {
        const val OPEN_TIMEOUT_MS = 10_000L
        const val WRITE_TIMEOUT_MS = 15_000L

        private const val V2_HEADER_LENGTH = 5
        private const val MAX_V2_PACKET = 1 shl 20

        /**
         * 发送侧的分帧规则。抽成纯函数是因为它是"写坏一条 socket"和"写对"之间唯一那道判断，
         * 而这道题不需要真连 adbd 就能判卷。
         */
        fun encodeWritePayload(service: String, bytes: ByteArray): ByteArray {
            if (!service.startsWith(AdbProtocol.SHELL_V2_FAMILY_PREFIX)) return bytes
            val header =
                java.nio.ByteBuffer
                    .allocate(V2_HEADER_LENGTH)
                    .order(java.nio.ByteOrder.LITTLE_ENDIAN)
                    .put(SHELL_V2_STDIN.toByte())
                    .putInt(bytes.size)
                    .array()
            return header + bytes
        }

        /**
         * shell v2 的包类型，取值来自真机 adbd（见 AdbWireProbeTest 的测量记录）：
         * `echo` 的内容回在 1、`>&2` 回在 2、退出码回在 3，用 0 发进去的一行会被 `cat` 原样回显。
         * adbd 与客户端共用同一份 ShellProtocol::Id，错位一位就等于把退出码当标准输出。
         *
         * 但"号为 0 的包 = stdin"这条规则不适用：EOF 走的是 4 号的零长度包，见 [closeStdin]。
         */
        const val SHELL_V2_STDIN = 0
        const val SHELL_V2_STDOUT = 1
        const val SHELL_V2_STDERR = 2
        const val SHELL_V2_EXIT = 3
        const val SHELL_V2_WINDOW_SIZE = 4
    }
}
