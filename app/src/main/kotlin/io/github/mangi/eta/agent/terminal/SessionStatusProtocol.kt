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

/** 有界输出收集器：读取线程持续排空管道；默认留头截尾，keepTail=true 时滚动保留末尾字节。 */
internal class ByteArrayOutputCollector {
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
                        // 超过 2 倍预算时压缩回最近 maxBytes，避免大输出长期占内存。
                        if (output.size() > maxBytes) {
                            truncated = true
                            val limit = if (maxBytes <= Int.MAX_VALUE / 2) maxBytes * 2 else Int.MAX_VALUE
                            if (output.size() >= limit) {
                                compactTailLocked(maxBytes)
                            }
                        }
                    }
                }
            }
            if (keepTail && maxBytes > 0) {
                synchronized(this) {
                    if (output.size() > maxBytes) {
                        compactTailLocked(maxBytes)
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
        // 尾部滚动截断可能落在 UTF-8 多字节字符中间，跳过开头的续字节（10xxxxxx）。
        var start = 0
        while (start < raw.size && start < 4 && (raw[start].toInt() and 0xC0) == 0x80) {
            start++
        }
        return raw.decodeToString(startIndex = start)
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
