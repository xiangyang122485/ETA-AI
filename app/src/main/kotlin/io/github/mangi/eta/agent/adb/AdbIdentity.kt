package io.github.mangi.eta.agent.adb

import android.annotation.SuppressLint
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPrivateKey
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.RSAKeyGenParameterSpec
import java.security.spec.RSAPublicKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.net.ssl.SSLContext
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509ExtendedTrustManager

/**
 * adb 客户端身份：一对 RSA 密钥 + 由它自签的 TLS 证书 + adbd 认的公钥编码。
 *
 * 这里刻意不碰 AndroidKeyStore 与 SharedPreferences：协议层只要拿到密钥对就能工作，
 * 于是同一份代码既能跑在手机上，也能在 JVM 单测里吃一把外部私钥对着真机回环验证。
 * 私钥的落盘与加密归 [AdbKey] 管。
 */
internal class AdbIdentity(
    val keyPair: KeyPair,
    val commonName: String = KEY_COMMON_NAME,
) {

    private val privateKey: RSAPrivateKey = keyPair.private as RSAPrivateKey
    private val publicKey: RSAPublicKey = keyPair.public as RSAPublicKey
    private val certificate: X509Certificate = AdbCertificate.selfSigned(commonName, keyPair)

    /** A_AUTH / ADB_AUTH_RSAPUBLICKEY 负载：base64(公钥结构) + " " + 名字 + NUL。 */
    val adbPublicKey: ByteArray = encodeAdbPublicKey(publicKey, commonName)

    /** adbd 只要求客户端出示一张证书，链与名字都不校验，所以这里必须保持"信任所有"。 */
    val sslContext: SSLContext by lazy {
        SSLContext.getInstance("TLSv1.3").apply {
            init(arrayOf(clientKeyManager()), arrayOf(acceptAllTrustManager()), SecureRandom())
        }
    }

    /**
     * 对 20 字节 token 做 adbd 期望的签名。
     *
     * 不能直接用 Signature("SHA256withRSA")：那会先哈希输入，而 adbd 送来的 token 本身
     * 就是要被签的"摘要"，所以只能手工拼 PKCS#1 v1.5 块再走 NoPadding。
     */
    fun sign(token: ByteArray): ByteArray {
        val modulusBytes = privateKey.modulus.bitLength() / 8
        if (token.size > modulusBytes - PADDING_OVERHEAD) {
            throw AdbException("认证 token 超出 RSA 容量：${token.size}", AdbException.CODE_PROTOCOL)
        }
        val block = ByteArray(modulusBytes)
        block[0] = 0x00
        block[1] = 0x01
        val separator = modulusBytes - SHA256_DIGEST_INFO.size - token.size - 1
        for (i in 2 until separator) block[i] = 0xFF.toByte()
        block[separator] = 0x00
        SHA256_DIGEST_INFO.copyInto(block, separator + 1)
        token.copyInto(block, separator + 1 + SHA256_DIGEST_INFO.size)

        return Cipher.getInstance("RSA/ECB/NoPadding").run {
            init(Cipher.ENCRYPT_MODE, privateKey)
            doFinal(block)
        }
    }

    /** 指纹用于把界面上的"这台设备"和已授权记录对上，只存公钥派生值。 */
    fun publicKeyFingerprint(): String = runCatching {
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(publicKey.encoded)
        digest.joinToString(":") { "%02x".format(it) }
    }.getOrDefault("")

    private fun clientKeyManager() = object : X509ExtendedKeyManager() {
        override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out java.security.Principal>?, socket: java.net.Socket?): String? =
            keyType?.firstOrNull { it == "RSA" }?.let { ALIAS }

        override fun getCertificateChain(alias: String?): Array<X509Certificate>? =
            if (alias == ALIAS) arrayOf(certificate) else null

        override fun getPrivateKey(alias: String?): java.security.PrivateKey? =
            if (alias == ALIAS) privateKey else null

        override fun getClientAliases(keyType: String?, issuers: Array<out java.security.Principal>?): Array<String>? = null
        override fun chooseServerAlias(keyType: String?, issuers: Array<out java.security.Principal>?, socket: java.net.Socket?): String? = null
        override fun getServerAliases(keyType: String?, issuers: Array<out java.security.Principal>?): Array<String>? = null
    }

    @SuppressLint("TrustAllX509TrustManager")
    private fun acceptAllTrustManager() = object : X509ExtendedTrustManager() {
        override fun checkClientTrusted(chain: Array<out java.security.cert.X509Certificate>?, authType: String?, socket: java.net.Socket?) = Unit
        override fun checkClientTrusted(chain: Array<out java.security.cert.X509Certificate>?, authType: String?, engine: javax.net.ssl.SSLEngine?) = Unit
        override fun checkClientTrusted(chain: Array<out java.security.cert.X509Certificate>?, authType: String?) = Unit
        override fun checkServerTrusted(chain: Array<out java.security.cert.X509Certificate>?, authType: String?, socket: java.net.Socket?) = Unit
        override fun checkServerTrusted(chain: Array<out java.security.cert.X509Certificate>?, authType: String?, engine: javax.net.ssl.SSLEngine?) = Unit
        override fun checkServerTrusted(chain: Array<out java.security.cert.X509Certificate>?, authType: String?) = Unit
        override fun getAcceptedIssuers(): Array<java.security.cert.X509Certificate> = emptyArray()
    }

    companion object {
        private const val ALIAS = "eta"
        private const val KEY_COMMON_NAME = "Eta"
        private const val PADDING_OVERHEAD = 11

        private const val MODULUS_BYTES = 2048 / 8
        private const val MODULUS_WORDS = MODULUS_BYTES / 4
        private const val RSA_PUBLIC_KEY_STRUCT_SIZE = 524

        /** DigestInfo(SHA-256)：30 21 30 09 06 05 2b 0e 03 02 1a 05 00 04 14。 */
        private val SHA256_DIGEST_INFO = byteArrayOf(
            0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e, 0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14,
        )

        fun generate(): KeyPair = KeyPairGenerator.getInstance("RSA").apply {
            initialize(RSAKeyGenParameterSpec(2048, RSAKeyGenParameterSpec.F4))
        }.generateKeyPair()

        /** 从 PKCS#8 字节恢复密钥对：adbd 只要模数与 e=65537，公钥直接反推，不另行保存。 */
        fun keyPairFromPkcs8(encoded: ByteArray): KeyPair {
            val keyFactory = KeyFactory.getInstance("RSA")
            val privateKey = keyFactory.generatePrivate(PKCS8EncodedKeySpec(encoded)) as RSAPrivateKey
            return KeyPair(
                keyFactory.generatePublic(RSAPublicKeySpec(privateKey.modulus, RSAKeyGenParameterSpec.F4)),
                privateKey,
            )
        }

        /**
         * adbd 解析的 RSAPublicKey 结构（小端）：
         * { int32 len; int32 n0inv; uint32 modulus[len]; uint32 rr[len]; int32 exponent }
         */
        fun encodeAdbPublicKey(key: RSAPublicKey, name: String): ByteArray {
            val r32 = java.math.BigInteger.ZERO.setBit(32)
            val n0inv = key.modulus.remainder(r32).modInverse(r32).negate()
            val r = java.math.BigInteger.ZERO.setBit(MODULUS_BYTES * 8)
            val rr = r.modPow(java.math.BigInteger.TWO, key.modulus)

            val buffer = ByteBuffer.allocate(RSA_PUBLIC_KEY_STRUCT_SIZE)
                .order(ByteOrder.LITTLE_ENDIAN)
            buffer.putInt(MODULUS_WORDS)
            buffer.putInt(n0inv.toInt())
            writeLittleEndianWords(buffer, key.modulus, MODULUS_WORDS)
            writeLittleEndianWords(buffer, rr, MODULUS_WORDS)
            buffer.putInt(key.publicExponent.toInt())

            val encoded = Base64.getEncoder().encode(buffer.array())
            val suffix = " $name\u0000".toByteArray()
            return encoded + suffix
        }

        private fun writeLittleEndianWords(buffer: ByteBuffer, value: java.math.BigInteger, words: Int) {
            var remaining = value
            val limbs = IntArray(words)
            val mask = java.math.BigInteger.ZERO.setBit(32) - java.math.BigInteger.ONE
            for (i in 0 until words) {
                limbs[i] = remaining.and(mask).toInt()
                remaining = remaining.shiftRight(32)
            }
            limbs.forEach(buffer::putInt)
        }
    }
}
