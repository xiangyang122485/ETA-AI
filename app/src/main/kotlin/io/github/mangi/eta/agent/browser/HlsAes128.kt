package io.github.mangi.eta.agent.browser

import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** HLS 用的 AES-128-CBC：密钥与 IV 都是 16 字节，分片按块加密。 */
internal object HlsAes128 {

    /** 返回 null 表示长度不合法或解密失败；调用方据此删掉半截文件。 */
    fun decrypt(data: ByteArray, key: ByteArray, iv: ByteArray): ByteArray? {
        if (key.size != 16 || iv.size != 16) return null
        if (data.isEmpty() || data.size % 16 != 0) return null
        val plain = runCatching {
            Cipher.getInstance("AES/CBC/NoPadding").run {
                init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
                doFinal(data)
            }
        }.getOrNull() ?: return null
        return stripPadding(plain)
    }

    /** 规范要求 PKCS#7 填充；个别源没补，尾部不是合法填充时保持原样。 */
    internal fun stripPadding(plain: ByteArray): ByteArray {
        val pad = plain.lastOrNull()?.toInt()?.and(0xff) ?: return plain
        val padded = pad in 1..16 && plain.size >= pad &&
            plain.copyOfRange(plain.size - pad, plain.size).all { it.toInt().and(0xff) == pad }
        return if (padded) plain.copyOfRange(0, plain.size - pad) else plain
    }

    /** 播放列表没写 IV 时，默认 IV 是分片序号的大端 16 字节。 */
    fun sequenceIv(sequence: Long): ByteArray {
        val iv = ByteArray(16)
        var value = sequence
        for (index in 15 downTo 0) {
            iv[index] = (value and 0xff).toByte()
            value = value shr 8
        }
        return iv
    }
}
