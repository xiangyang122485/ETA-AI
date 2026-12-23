package io.github.mangi.eta.agent.browser

import org.junit.Assert.assertArrayEquals
import org.junit.Test

/**
 * AES 本体交给平台 JCE（在真机验证）：这里覆盖两处自己写的逻辑，
 * 一是 PKCS#7 填充的剥离，二是缺省 IV 的大端序号。
 */
class HlsAes128Test {

    @Test
    fun `strips valid pkcs7 padding`() {
        val plain = "hello".toByteArray()
        val valid = plain + ByteArray(11) { 11 }
        assertArrayEquals(plain, HlsAes128.stripPadding(valid))
    }

    @Test
    fun `keeps blocks whose tail is not padding`() {
        val block = ByteArray(32) { (it + 3).toByte() }
        assertArrayEquals(block, HlsAes128.stripPadding(block))

        val almost = ByteArray(16) { 5 }
        almost[15] = 9
        assertArrayEquals(almost, HlsAes128.stripPadding(almost))
    }

    @Test
    fun `sequence iv is written big endian into sixteen bytes`() {
        assertArrayEquals(ByteArray(16) { if (it == 15) 42 else 0 }, HlsAes128.sequenceIv(42))
        assertArrayEquals(ByteArray(16) { if (it >= 8) 7 else 0 }, HlsAes128.sequenceIv(0x0707070707070707L))
    }
}
