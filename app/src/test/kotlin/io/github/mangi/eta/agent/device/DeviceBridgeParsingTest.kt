package io.github.mangi.eta.agent.device

import java.io.IOException
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Test

class DeviceBridgeParsingTest {
    @Test
    fun `host accepts plain, port and url forms`() {
        assertEquals(BridgeAddress("192.168.1.5", 8765), parseBridgeAddress("192.168.1.5", ""))
        assertEquals(BridgeAddress("192.168.1.5", 9000), parseBridgeAddress("192.168.1.5", "9000"))
        assertEquals(BridgeAddress("192.168.1.5", 8765), parseBridgeAddress("http://192.168.1.5:8765/", ""))
        assertEquals(BridgeAddress("pc.lan", 8765), parseBridgeAddress("pc.lan", "8765"))
    }

    @Test
    fun `host rejects empty, path and bad port`() {
        assertNull(parseBridgeAddress("", ""))
        assertNull(parseBridgeAddress("http://pc.lan/a/b", ""))
        assertNull(parseBridgeAddress("pc lan", ""))
        assertNull(parseBridgeAddress("pc.lan", "70000"))
        assertNull(parseBridgeAddress("pc.lan", "abc"))
    }

    @Test
    fun `mjpeg reader splits frames by content length`() {
        val first = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2, 3)
        val second = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 4, 5)
        val buffer = Buffer().apply {
            writeUtf8("--etaframe\r\nContent-Type: image/jpeg\r\nContent-Length: ${first.size}\r\nX-Frame-Size: 10x10\r\n\r\n")
            write(first)
            writeUtf8("\r\n")
            writeUtf8("--etaframe\r\nContent-Length: ${second.size}\r\n\r\n")
            write(second)
            writeUtf8("\r\n--etaframe--\r\n")
        }
        val source = buffer
        val frame1 = MjpegFrames.readFrame(source, "etaframe")
        assertNotNull(frame1)
        assertArrayEquals(first, frame1!!.bytes)
        assertEquals("10x10", frame1.headers["x-frame-size"])
        val frame2 = MjpegFrames.readFrame(source, "etaframe")
        assertNotNull(frame2)
        assertArrayEquals(second, frame2!!.bytes)
        assertNull(MjpegFrames.readFrame(source, "etaframe"))
    }

    @Test
    fun `mjpeg reader skips preamble and rejects missing length`() {
        val buffer = Buffer().apply {
            writeUtf8("preamble line\r\n--etaframe\r\nContent-Type: image/jpeg\r\n\r\nno-length")
        }
        try {
            MjpegFrames.readFrame(buffer, "etaframe")
            fail("缺 Content-Length 的帧必须报错")
        } catch (expected: IOException) {
            // ok
        }
    }

    @Test
    fun `mjpeg reader rejects oversized frames`() {
        val buffer = Buffer().apply {
            writeUtf8("--etaframe\r\nContent-Length: 999999999\r\n\r\n")
        }
        try {
            MjpegFrames.readFrame(buffer, "etaframe", maxBytes = 1024)
            fail("超大帧必须报错")
        } catch (expected: IOException) {
            // ok
        }
    }
}
