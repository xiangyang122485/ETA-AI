package io.github.mangi.eta.agent.adb

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 发送侧的分帧规则。
 *
 * 这条规则错了不会报错，只会让设备侧的 socket 一直等一个永远不来的握手——
 * 因为多出来的那 5 个字节（id + 长度）在对端看来就是正文的开头。
 * `localabstract:` 和 `sync:` 都是裸字节服务，shell v2 家族才要套包，两边必须用同一条判据。
 */
class AdbStreamFramingTest {

    @Test
    fun shellV2ServicesWrapPayloadWithStdinIdAndLength() {
        val payload = "ls -l\n".toByteArray()
        val wire = AdbStream.encodeWritePayload(AdbProtocol.SHELL_V2_RAW_PREFIX + "ls", payload)

        assertEquals(AdbStream.SHELL_V2_STDIN, wire[0].toInt())
        assertEquals(payload.size, ByteBuffer.wrap(wire, 1, 4).order(ByteOrder.LITTLE_ENDIAN).int)
        assertArrayEquals(payload, wire.copyOfRange(5, wire.size))
    }

    @Test
    fun ptyFamilyIsAlsoFramed() {
        val wire = AdbStream.encodeWritePayload("shell,v2,pty:xxx", "hi".toByteArray())
        assertEquals(7, wire.size)
    }

    @Test
    fun localAbstractSocketGetsRawBytesOnly() {
        val payload = "PING-1\n".toByteArray()
        val wire = AdbStream.encodeWritePayload(AdbProtocol.LOCAL_ABSTRACT_PREFIX + "eta-vd", payload)
        assertArrayEquals("裸写：一个包头字节都不许多", payload, wire)
    }

    @Test
    fun shellV1AndSyncAreRawToo() {
        // shell v1 不带逗号后缀，前缀判据 `shell,` 不成立，负载本来就该原样出去。
        assertArrayEquals(
            "id\n".toByteArray(),
            AdbStream.encodeWritePayload("shell:/system/bin/sh", "id\n".toByteArray()),
        )
        assertArrayEquals(
            byteArrayOf(1, 2, 3),
            AdbStream.encodeWritePayload("sync:", byteArrayOf(1, 2, 3)),
        )
    }
}
