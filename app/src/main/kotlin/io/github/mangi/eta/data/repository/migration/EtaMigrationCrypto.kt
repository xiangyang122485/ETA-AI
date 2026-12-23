package io.github.mangi.eta.data.repository.migration

import java.nio.ByteBuffer
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * 迁移包里唯一会跨设备解密的部分：Keystore 密钥不能跟着走，凭据只能另用口令加密。
 *
 * 容器自带算法参数（迭代次数、盐、IV），换机后不依赖本机任何状态；GCM 同时负责
 * 完整性与“口令对不对”——口令错、文件被改都会抛 [EtaMigrationException]。
 */
internal object EtaMigrationCrypto {
    const val MIN_PASSPHRASE_LENGTH = 8
    const val DEFAULT_ITERATIONS = 210_000

    private const val MAGIC = "ETAMIG01"
    private const val KDF = "PBKDF2WithHmacSHA256"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val MIN_ITERATIONS = 10_000
    private const val MAX_ITERATIONS = 1_000_000
    private const val SALT_SIZE = 16
    private const val IV_SIZE = 12
    private const val TAG_BITS = 128
    private const val HEADER_SIZE = 8 + 4
    private val AAD = "eta-migration-secrets-v1".toByteArray(Charsets.UTF_8)

    fun encrypt(plaintext: ByteArray, passphrase: CharArray): ByteArray {
        require(passphrase.size >= MIN_PASSPHRASE_LENGTH) {
            "迁移口令至少需要 $MIN_PASSPHRASE_LENGTH 位"
        }
        val random = SecureRandom()
        val salt = ByteArray(SALT_SIZE).also(random::nextBytes)
        val iv = ByteArray(IV_SIZE).also(random::nextBytes)
        val key = deriveKey(passphrase, salt, DEFAULT_ITERATIONS)
        try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
            cipher.updateAAD(AAD)
            val body = cipher.doFinal(plaintext)
            return ByteBuffer.allocate(HEADER_SIZE + SALT_SIZE + IV_SIZE + body.size)
                .put(MAGIC.toByteArray(Charsets.US_ASCII))
                .putInt(DEFAULT_ITERATIONS)
                .put(salt)
                .put(iv)
                .put(body)
                .array()
        } finally {
            key.destroyKey()
        }
    }

    fun decrypt(payload: ByteArray, passphrase: CharArray): ByteArray {
        if (payload.size < HEADER_SIZE + SALT_SIZE + IV_SIZE + 1) throw corrupt()
        val buffer = ByteBuffer.wrap(payload)
        val magic = ByteArray(MAGIC.length).also(buffer::get)
        if (String(magic, Charsets.US_ASCII) != MAGIC) throw corrupt()
        val iterations = buffer.int
        if (iterations !in MIN_ITERATIONS..MAX_ITERATIONS) throw corrupt()
        val salt = ByteArray(SALT_SIZE).also(buffer::get)
        val iv = ByteArray(IV_SIZE).also(buffer::get)
        val key = deriveKey(passphrase, salt, iterations)
        try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
            cipher.updateAAD(AAD)
            return cipher.doFinal(payload, buffer.position(), payload.size - buffer.position())
        } catch (_: AEADBadTagException) {
            throw EtaMigrationException("wrong_passphrase", "迁移口令不正确，或迁移包里的凭据已损坏")
        } finally {
            key.destroyKey()
        }
    }

    private fun deriveKey(passphrase: CharArray, salt: ByteArray, iterations: Int): SecretKeySpec {
        val spec = PBEKeySpec(passphrase, salt, iterations, 256)
        try {
            val bytes = SecretKeyFactory.getInstance(KDF).generateSecret(spec).encoded
            try {
                return SecretKeySpec(bytes, "AES")
            } finally {
                bytes.fill(0)
            }
        } finally {
            spec.clearPassword()
        }
    }

    private fun SecretKeySpec.destroyKey() {
        try {
            destroy()
        } catch (_: Exception) {
        }
    }

    private fun corrupt() = EtaMigrationException("migration_package_corrupt", "迁移包里的凭据区格式无效")
}

internal class EtaMigrationException(val code: String, message: String, cause: Throwable? = null) :
    IllegalArgumentException(message, cause)
