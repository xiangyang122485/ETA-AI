package io.github.mangi.eta.agent.terminal

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.UUID

/**
 * 常驻 shell 会话的状态行协议：命令与状态 printf 拼成**一条** stdin 行，由 shell 在命令退出后
 * 自己输出退出码与执行后的 PWD；marker 含随机 UUID，正常命令输出不会与之混淆。
 *
 * 状态行不能当作独立的一行喂进 stdin——那样交互式命令（`read`、REPL、未闭合引号续行）会把它
 * 吃掉，宿主侧永远等不到结束标志。
 */
internal object SessionStatusProtocol {

    /** marker 本身 41 个字符，加上 `%s:%s` 的退出码与 PWD，留 4 KiB 足够装下整行。 */
    const val MARKER_TAIL_BYTES = 4_096

    fun newMarker(): String = "__ETA_STATUS_${UUID.randomUUID().toString().replace("-", "")}"

    /**
     * 单逻辑行协议：命令经 eval 执行，状态 printf 与命令在同一行，由 shell 在命令退出后自己输出。
     * 会话运行期间写入 stdin 的用户输入不会被状态行抢占，也完整留给前台进程。
     */
    fun commandLine(marker: String, command: String): String =
        "eval ${shellQuote(command)}; eta_ec=\$?; printf '\\n$marker:%s:%s\\n' \"\$eta_ec\" \"\$PWD\""

    fun isStatusLine(line: String, marker: String): Boolean = line.startsWith("$marker:")

    /**
     * 在一段输出里找**写完的**状态行：必须以换行收尾，行首要么是换行要么是这段文本的开头。
     *
     * 半行不能解析——状态行是 `marker:退出码:PWD`，只到 `marker:0` 就断开会读成退出码 -1
     * 并把命令的真实输出连同后面的半行一起丢掉。
     * 允许行首＝串头，是因为按页窗口取尾时正好可能从状态行的第一个字符切起。
     */
    fun findStatusLine(text: String, marker: String): Status? {
        val start = text.indexOf("$marker:")
        if (start < 0) return null
        if (start > 0 && text[start - 1] != '\n') return null
        val end = text.indexOf('\n', start)
        if (end < 0) return null
        return parseStatusLine(text.substring(start, end), marker)
    }

    /** 解析状态行；cwd 为空（空行段）时返回 null，由调用方回退到会话当前 cwd。 */
    fun parseStatusLine(line: String, marker: String): Status? {
        if (!isStatusLine(line, marker)) return null
        val status = line.removePrefix("$marker:")
        val separator = status.indexOf(':')
        if (separator <= 0) return Status(exitCode = -1, cwd = null)
        return Status(
            exitCode = status.take(separator).toIntOrNull() ?: -1,
            cwd = status.drop(separator + 1).ifBlank { null },
        )
    }

    data class Status(val exitCode: Int, val cwd: String?)
}

/** 常驻会话每条流留住的字节上限；agent 侧与用户侧共用一个数，别各写一份。 */
internal const val SESSION_STREAM_MAX_BYTES = 1024 * 1024

/**
 * 用户终端面板那条流的页尾窗口。
 *
 * 状态行只要 4 KiB 就够判命令结束，但页首被上限削掉之后，面板看得见的那段就停在上限处；
 * 这一窗口是命令结束时补出末尾的唯一来源，所以按可读的末尾一截来给，不按状态行给。
 */
internal const val SESSION_PANEL_TAIL_BYTES = 64 * 1024

/**
 * 有界输出收集器：读取线程持续排空管道，超过上限后丢弃后续内容并标记截断。
 *
 * [tailCapacityBytes] > 0 时另外留住**最后**这么多字节（[tailText]）。常驻会话按末尾的状态行
 * 判命令结束，只留页首的话，一条输出超过上限的命令会把状态行一起挤掉，宿主侧只能一直等到超时
 * 或被无限期挂住；页尾窗口让"输出很长"和"命令结束了"这两件事各自成立。
 */
internal class ByteArrayOutputCollector(
    private val tailCapacityBytes: Int = 0,
) {
    private val output = ByteArrayOutputStream()
    private val tail = ByteArray(tailCapacityBytes.coerceAtLeast(0))
    private var tailLength = 0
    private var totalBytesRead = 0L
    private var truncated = false

    fun readFrom(input: java.io.InputStream, maxBytes: Int = Int.MAX_VALUE, keepTail: Boolean = false) {
        runCatching {
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                synchronized(this) {
                    totalBytesRead += read.toLong()
                    appendTail(buffer, read)
                    if (!keepTail) {
                        val allowed = (maxBytes - output.size()).coerceAtLeast(0)
                        if (allowed > 0) {
                            output.write(buffer, 0, read.coerceAtMost(allowed))
                        }
                        if (read > allowed) {
                            truncated = true
                        }
                    } else if (maxBytes <= 0) {
                        truncated = true
                    } else if (read >= maxBytes) {
                        output.reset()
                        output.write(buffer, read - maxBytes, maxBytes)
                        truncated = true
                    } else {
                        output.write(buffer, 0, read)
                        if (output.size() > maxBytes) {
                            truncated = true
                            val limit = if (maxBytes <= Int.MAX_VALUE / 2) maxBytes * 2 else Int.MAX_VALUE
                            if (output.size() >= limit) compactTailLocked(maxBytes)
                        }
                    }
                }
            }
            if (keepTail && maxBytes > 0) {
                synchronized(this) {
                    if (output.size() > maxBytes) compactTailLocked(maxBytes)
                }
            }
        }.onFailure { throwable ->
            if (throwable !is IOException) throw throwable
        }
    }

    private fun compactTailLocked(maxBytes: Int) {
        val current = output.toByteArray()
        if (current.size <= maxBytes) return
        val start = current.size - maxBytes
        output.reset()
        output.write(current, start, maxBytes)
    }

    fun bytes(): ByteArray = synchronized(this) { output.toByteArray() }

    fun text(): String {
        val raw = bytes()
        if (!isTruncated() || raw.isEmpty()) return raw.decodeToString()
        var start = 0
        while (start < raw.size && start < 4 && (raw[start].toInt() and 0xC0) == 0x80) start++
        return raw.decodeToString(startIndex = start)
    }

    /** 最近读到的这段，可能与 [text] 的末尾重叠，也可能整段都在被丢弃的中段之后。 */
    fun tailText(): String = synchronized(this) { tail.copyOfRange(0, tailLength).decodeToString() }

    /** 页首窗口实际留住的字节数。 */
    fun headBytes(): Int = synchronized(this) { output.size() }

    /**
     * 页尾窗口里绝对位置不低于 [fromByte] 的那段：前面的字节已经由 [text] 给过消费方，
     * 从这里起才是消费方没见过的内容。
     */
    fun tailTextSince(fromByte: Long): String = synchronized(this) {
        val windowStart = totalBytesRead - tailLength
        var cursor = (fromByte - windowStart).coerceIn(0L, tailLength.toLong()).toInt()
        // 切点落在多字节字符中间时，那半个字符已在页首窗口的末尾出现过，续字节不能再算一次。
        while (cursor < tailLength && (tail[cursor].toInt() and 0xC0) == 0x80) cursor++
        tail.copyOfRange(cursor, tailLength).decodeToString()
    }

    fun totalBytesRead(): Long = synchronized(this) { totalBytesRead }

    fun isTruncated(): Boolean = synchronized(this) { truncated }

    fun clear() {
        synchronized(this) {
            output.reset()
            tailLength = 0
            totalBytesRead = 0
            truncated = false
        }
    }

    /** 只保留最后 [tailCapacityBytes] 个字节：整段比窗口还长就取它的尾部，否则丢掉最旧的补齐。 */
    private fun appendTail(source: ByteArray, count: Int) {
        val capacity = tail.size
        if (capacity == 0 || count == 0) return
        if (count >= capacity) {
            source.copyInto(tail, 0, count - capacity, count)
        } else {
            val dropped = (tailLength + count - capacity).coerceAtLeast(0)
            if (dropped > 0) tail.copyInto(tail, 0, dropped, tailLength)
            source.copyInto(tail, tailLength - dropped, 0, count)
        }
        tailLength = minOf(tailLength + count, capacity)
    }
}
