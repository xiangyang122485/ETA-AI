package io.github.mangi.eta.agent.adb

import java.io.InputStream
import java.net.SocketTimeoutException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 读循环的空闲判定：30 秒没流量只是连接空闲，不能当成故障把连接掐掉
 * （真机上表现为每条连接活不过 30 秒、每条命令都要重连一次）。
 * 但帧读到一半才超时是失步，必须判死——这两件事混成一件就会把字节流解错位。
 */
class AdbIdleReadTest {

    @Test
    fun timeout_before_any_byte_is_idle_not_failure() {
        assertFalse(
            "空闲超时应当告诉读循环继续等",
            readHeader(ScriptedInput(), ByteArray(HEADER), idleOk = true),
        )
    }

    /** 握手阶段同样一次空闲超时，必须当场失败：那时对端还没完成 CNXN，等到 30 秒就该报错。 */
    @Test
    fun the_same_timeout_is_fatal_when_idle_is_not_expected() {
        val error = failureOf { readHeader(ScriptedInput(), ByteArray(HEADER), idleOk = false) }
        assertEquals(AdbException.CODE_UNREACHABLE, error.code)
    }

    @Test
    fun timeout_in_the_middle_of_a_frame_is_fatal_even_when_idle_is_allowed() {
        val error = failureOf {
            readHeader(ScriptedInput(byteArrayOf(1, 2, 3)), ByteArray(HEADER), idleOk = true)
        }
        assertEquals(AdbException.CODE_UNREACHABLE, error.code)
    }

    @Test
    fun a_header_split_across_reads_is_assembled_in_order() {
        val header = ByteArray(HEADER)
        val first = ByteArray(10) { (it + 1).toByte() }
        val second = ByteArray(HEADER - 10) { (it + 11).toByte() }
        assertTrue(readHeader(ScriptedInput(first, second), header, idleOk = true))
        assertEquals((1..HEADER).toList(), header.map { it.toInt() })
    }

    @Test
    fun end_of_stream_is_reported_as_a_closed_connection() {
        val error = failureOf { readHeader(ScriptedInput(Eof), ByteArray(HEADER), idleOk = true) }
        assertEquals(AdbException.CODE_UNREACHABLE, error.code)
    }

    private fun failureOf(block: () -> Unit): AdbException {
        try {
            block()
        } catch (e: AdbException) {
            return e
        }
        throw AssertionError("应当抛 AdbException，实际没有抛")
    }

    /** 依次吐出预设内容；吐完就当作读超时（socket 上长时间没数据的样子）。 */
    private class ScriptedInput(private vararg val chunks: Any) : InputStream() {
        private var index = 0

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (index >= chunks.size) throw SocketTimeoutException("Read timed out")
            return when (val next = chunks[index++]) {
                is ByteArray -> {
                    val count = minOf(len, next.size)
                    System.arraycopy(next, 0, b, off, count)
                    count
                }
                Eof -> -1
                is Throwable -> throw next
                else -> throw IllegalStateException("脚本内容无效")
            }
        }

        override fun read(): Int = throw UnsupportedOperationException()
    }

    private object Eof

    private companion object {
        const val HEADER = 24
    }
}
