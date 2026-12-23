package io.github.mangi.eta.agent.adb

/** 所有 ADB 层失败都归到一个类型，便于上层把它映射成工具错误码而不是透传堆栈。 */
internal class AdbException(
    message: String,
    val code: String = "ADB_ERROR",
    cause: Throwable? = null,
) : Exception(message, cause) {
    companion object {
        const val CODE_UNREACHABLE = "ADB_UNREACHABLE"
        const val CODE_AUTH_DENIED = "ADB_AUTH_DENIED"
        const val CODE_NO_KEY = "ADB_KEY_NOT_AUTHORIZED"
        const val CODE_KEY_UNTRUSTED = "ADB_KEY_NOT_PAIRED"
        const val CODE_PROTOCOL = "ADB_PROTOCOL"
        const val CODE_CLOSED = "ADB_CLOSED"
        const val CODE_TLS = "ADB_TLS"
        const val CODE_PAIRING_FAILED = "ADB_PAIRING_FAILED"
    }
}
