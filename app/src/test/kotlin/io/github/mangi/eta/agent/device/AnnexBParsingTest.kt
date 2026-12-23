package io.github.mangi.eta.agent.device

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AnnexBParsingTest {
    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    @Test
    fun `header index points at the NAL type byte for 3 and 4 byte codes`() {
        // 00 00 01 67 (SPS) 00 00 00 01 68 (PPS) 00 00 01 65 (IDR)
        val stream = bytes(0, 0, 1, 0x67, 9, 9, 0, 0, 0, 1, 0x68, 8, 0, 0, 1, 0x65, 1, 2)
        val seen = mutableListOf<Int>()
        var start = AnnexB.findStartCode(stream, 0)
        while (start != null) {
            seen += stream[start.second].toInt() and 0x1f
            start = AnnexB.findStartCode(stream, start.second + 1)
        }
        assertEquals(listOf(7, 8, 5), seen)
    }

    @Test
    fun `type byte is not the start code marker`() {
        val stream = bytes(0, 0, 1, 0x67, 1, 2, 3)
        val (nalStart, header) = AnnexB.findStartCode(stream, 0)!!
        assertEquals(0, nalStart)
        assertEquals(0x67, stream[header].toInt() and 0xff)
    }

    @Test
    fun `partial trailing code is not reported`() {
        assertNull(AnnexB.findStartCode(bytes(1, 2, 0, 0), 0))
    }

    @Test
    fun `csd strips both start code lengths`() {
        val expected = bytes(0x67, 1)
        assertArrayEquals(expected, AnnexB.withoutStartCode(bytes(0, 0, 1, 0x67, 1)))
        assertArrayEquals(expected, AnnexB.withoutStartCode(bytes(0, 0, 0, 1, 0x67, 1)))
    }
}
