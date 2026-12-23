package io.github.mangi.eta.data.repository.migration

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class EtaMigrationCryptoTest {
    private val passphrase = "CorrectHorse9".toCharArray()

    @Before
    fun setUp() {
        dropConscryptProvider()
    }

    @Test
    fun roundTripsPlaintext() {
        val plaintext = """{"providerCredentials":[{"providerId":"p1","credential":"sk-secret"}]}"""
            .toByteArray(Charsets.UTF_8)
        val payload = EtaMigrationCrypto.encrypt(plaintext, passphrase)
        assertFalse(String(payload, Charsets.ISO_8859_1).contains("sk-secret"))
        assertArrayEquals(plaintext, EtaMigrationCrypto.decrypt(payload, passphrase))
    }

    @Test
    fun sameInputEncryptsToDifferentCiphertext() {
        val plaintext = "payload".toByteArray()
        val first = EtaMigrationCrypto.encrypt(plaintext, passphrase)
        val second = EtaMigrationCrypto.encrypt(plaintext, passphrase)
        assertFalse(first.contentEquals(second))
        assertArrayEquals(plaintext, EtaMigrationCrypto.decrypt(first, passphrase))
        assertArrayEquals(plaintext, EtaMigrationCrypto.decrypt(second, passphrase))
    }

    @Test
    fun wrongPassphraseReportsWrongPassphrase() {
        val payload = EtaMigrationCrypto.encrypt("payload".toByteArray(), passphrase)
        val failure = assertThrows(EtaMigrationException::class.java) {
            EtaMigrationCrypto.decrypt(payload, "WrongHorse99".toCharArray())
        }
        assertEquals("wrong_passphrase", failure.code)
    }

    @Test
    fun tamperedCiphertextReportsWrongPassphrase() {
        val payload = EtaMigrationCrypto.encrypt("payload".toByteArray(), passphrase)
        payload[payload.lastIndex] = (payload.last().toInt() xor 0x01).toByte()
        val failure = assertThrows(EtaMigrationException::class.java) {
            EtaMigrationCrypto.decrypt(payload, passphrase)
        }
        assertEquals("wrong_passphrase", failure.code)
    }

    @Test
    fun truncatedHeaderReportsCorruptPackage() {
        val payload = EtaMigrationCrypto.encrypt("payload".toByteArray(), passphrase)
        val failure = assertThrows(EtaMigrationException::class.java) {
            EtaMigrationCrypto.decrypt(payload.copyOfRange(0, 20), passphrase)
        }
        assertEquals("migration_package_corrupt", failure.code)
    }

    @Test
    fun tamperedMagicReportsCorruptPackage() {
        val payload = EtaMigrationCrypto.encrypt("payload".toByteArray(), passphrase)
        payload[0] = 'X'.code.toByte()
        val failure = assertThrows(EtaMigrationException::class.java) {
            EtaMigrationCrypto.decrypt(payload, passphrase)
        }
        assertEquals("migration_package_corrupt", failure.code)
    }

    @Test
    fun absurdIterationCountReportsCorruptPackage() {
        val payload = EtaMigrationCrypto.encrypt("payload".toByteArray(), passphrase)
        // 头 8 字节魔数之后是迭代次数（大端），清成 0 迫使拒绝，避免被包带着跑弱口令派生。
        for (index in 8..11) payload[index] = 0
        val failure = assertThrows(EtaMigrationException::class.java) {
            EtaMigrationCrypto.decrypt(payload, passphrase)
        }
        assertEquals("migration_package_corrupt", failure.code)
    }

    @Test
    fun shortPassphraseIsRejectedForExport() {
        val failure = assertThrows(IllegalArgumentException::class.java) {
            EtaMigrationCrypto.encrypt("payload".toByteArray(), "short".toCharArray())
        }
        assertTrue(failure !is EtaMigrationException)
    }
}
