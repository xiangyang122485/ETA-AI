package io.github.mangi.eta.agent.adb

import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPublicKey
import java.security.spec.RSAKeyGenParameterSpec
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * adbd 把公钥按 524 字节的定长小端结构解析，字段顺序和取值只能照着它的要求逐条核对。
 * 名字与模数取反这类值写错了不会报错，只会在手机上表现为"配对成功但连接被拒"，
 * 所以这里把每个字段都算一遍而不是只测长度。
 */
class AdbPublicKeyEncodingTest {

    private fun rsaKey(): RSAPublicKey = KeyPairGenerator.getInstance("RSA").run {
        initialize(RSAKeyGenParameterSpec(2048, RSAKeyGenParameterSpec.F4))
        generateKeyPair().public as RSAPublicKey
    }

    private fun splitEncoded(encoded: ByteArray): Pair<ByteArray, String> {
        val separator = encoded.indexOfFirst { it == SPACE }
        assertTrue("编码结果缺少公钥与名字之间的空格", separator > 0)
        val keyBytes = Base64.getDecoder().decode(encoded.copyOfRange(0, separator))
        val tail = String(encoded.copyOfRange(separator, encoded.size), Charsets.UTF_8)
        return keyBytes to tail
    }

    @Test
    fun `struct is 524 bytes with the word count adbd expects`() {
        val (keyBytes, tail) = splitEncoded(AdbIdentity.encodeAdbPublicKey(rsaKey(), "Eta"))

        assertEquals(524, keyBytes.size)
        assertEquals(" Eta\u0000", tail)

        val buffer = ByteBuffer.wrap(keyBytes).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(2048 / 8 / 4, buffer.int)
    }

    @Test
    fun `n0inv is the negated modular inverse of the modulus low word`() {
        val key = rsaKey()
        val (keyBytes, _) = splitEncoded(AdbIdentity.encodeAdbPublicKey(key, "Eta"))
        val buffer = ByteBuffer.wrap(keyBytes).order(ByteOrder.LITTLE_ENDIAN)

        buffer.int // modulus_size_words
        val writtenN0inv = buffer.int
        val r32 = BigInteger.ONE.shiftLeft(32)
        val expected = key.modulus.remainder(r32).modInverse(r32).negate().toInt()

        assertEquals(expected, writtenN0inv)
    }

    @Test
    fun `modulus rr and exponent follow the android pubkey definition`() {
        val key = rsaKey()
        val (keyBytes, _) = splitEncoded(AdbIdentity.encodeAdbPublicKey(key, "Eta"))
        val buffer = ByteBuffer.wrap(keyBytes).order(ByteOrder.LITTLE_ENDIAN)
        val words = 2048 / 8 / 4

        buffer.int
        buffer.int
        val modulus = readLittleEndianWords(buffer, words)
        val rr = readLittleEndianWords(buffer, words)
        val exponent = buffer.int

        assertEquals(key.modulus, modulus)
        assertEquals(BigInteger.ONE.shiftLeft(2048).modPow(BigInteger.TWO, key.modulus), rr)
        assertEquals(65537, exponent)
        assertEquals(0, buffer.remaining())
    }

    private fun readLittleEndianWords(buffer: ByteBuffer, words: Int): BigInteger {
        var value = BigInteger.ZERO
        for (index in 0 until words) {
            value = value.or(BigInteger.valueOf(buffer.int.toLong() and 0xFFFFFFFFL)
                .shiftLeft(32 * index))
        }
        return value
    }

    private companion object {
        val SPACE = ' '.code.toByte()
    }
}
