package io.github.mangi.eta.agent.adb

import java.io.ByteArrayInputStream
import java.security.KeyPair
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.security.auth.x500.X500Principal

/**
 * 生成 adbd TLS 握手需要的自签 X.509 v3 证书。
 *
 * 手写 DER 而不是引入 BouncyCastle：这里的证书形状完全固定（RSA + SHA-256、无扩展、
 * subject 等于 issuer），而 adbd 只做"存在客户端证书"检查、不校验链与名字；
 * 为一个结构引入数 MB 依赖会明显推高包体。
 */
internal object AdbCertificate {

    /** adbd 不校验有效期，但 Java 侧解析要求 notBefore<=now<notAfter；UTCTime 只能表达到 2049。 */
    private val NOT_BEFORE = Date(0)
    private val NOT_AFTER = Date(2461449600_000L)

    fun selfSigned(commonName: String, keyPair: KeyPair): X509Certificate {
        val subject = X500Principal("CN=$commonName").encoded
        val algorithmIdentifier = derSequence(OID_SHA256_RSA, DER_NULL)
        val tbs = derSequence(
            tagged(0xA0, derInteger(2)),
            derInteger(1),
            algorithmIdentifier,
            subject,
            derSequence(utcTime(NOT_BEFORE), utcTime(NOT_AFTER)),
            subject,
            keyPair.public.encoded,
        )
        val signature = Signature.getInstance("SHA256withRSA").run {
            initSign(keyPair.private)
            update(tbs)
            sign()
        }
        // BIT STRING 前面那个 0x00 是"未使用位数"，不是数据。
        val certificate = derSequence(tbs, algorithmIdentifier, derBitString(signature))
        return CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(certificate)) as X509Certificate
    }

    private fun derSequence(vararg elements: ByteArray): ByteArray =
        der(0x30, elements.fold(ByteArray(0)) { acc, part -> acc + part })

    private fun derInteger(value: Int): ByteArray {
        // 这里只需要 1 和 2 这类小常数；最高位为 1 时要补 0x00，否则会被当成负数。
        val body = if (value and 0x80 != 0) byteArrayOf(0, value.toByte()) else byteArrayOf(value.toByte())
        return der(0x02, body)
    }

    private fun derBitString(payload: ByteArray): ByteArray =
        der(0x03, byteArrayOf(0) + payload)

    private fun utcTime(date: Date): ByteArray {
        val format = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.ROOT)
        format.timeZone = TimeZone.getTimeZone("UTC")
        return der(0x17, format.format(date).toByteArray())
    }

    private fun tagged(tag: Int, body: ByteArray): ByteArray = der(tag, body)

    /** 定长标签 + DER 长度（短格式或长格式）+ 内容，一次拷完。 */
    private fun der(tag: Int, content: ByteArray): ByteArray {
        val length = if (content.size < 0x80) {
            byteArrayOf(content.size.toByte())
        } else {
            val high = ArrayList<Byte>()
            var remaining = content.size
            while (remaining > 0) {
                high.add(0, (remaining and 0xFF).toByte())
                remaining = remaining shr 8
            }
            byteArrayOf((0x80 or high.size).toByte()) + high.toByteArray()
        }
        return byteArrayOf(tag.toByte()) + length + content
    }

    // DER 编码好的常量：OID 1.2.840.113549.1.1.11 (sha256WithRSAEncryption) 与 NULL。
    private val OID_SHA256_RSA = byteArrayOf(
        0x06, 0x09, 0x2a.toByte(), 0x86.toByte(), 0x48, 0x86.toByte(), 0xf7.toByte(),
        0x0d, 0x01, 0x01, 0x0b,
    )
    private val DER_NULL = byteArrayOf(0x05, 0x00)
}
