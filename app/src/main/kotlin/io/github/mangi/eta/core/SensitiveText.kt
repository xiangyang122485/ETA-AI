package io.github.mangi.eta.core

/**
 * 落盘前的敏感内容判据。
 *
 * 这里只拦"一旦写进持久记忆就会长期留在设备上"的高危凭据形态，不做通用内容审查：
 * 判据越宽，越会把正常笔记挡在门外；判据漏掉的，由写入方的说明与人工确认兜住。
 */
internal object SensitiveText {
    private val secretPatterns = listOf(
        Regex("""\bsk-[A-Za-z0-9_\-]{8,}"""),
        Regex("""\bAKIA[0-9A-Z]{12,}"""),
        Regex("""\bghp_[A-Za-z0-9]{20,}"""),
        Regex("""-----BEGIN [A-Z ]*PRIVATE KEY-----"""),
        Regex("""(?i)\bbearer\s+[A-Za-z0-9._\-]{16,}"""),
        Regex("""(?i)(验证码|校验码|otp)[^0-9]{0,6}\d{4,8}"""),
    )

    fun isSensitive(text: String): Boolean = secretPatterns.any { it.containsMatchIn(text) }
}
