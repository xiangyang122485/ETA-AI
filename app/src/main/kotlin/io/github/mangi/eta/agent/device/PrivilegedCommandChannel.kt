package io.github.mangi.eta.agent.device

import io.github.mangi.eta.agent.adb.AdbAccess

/**
 * 特权命令的实际落地通道。
 *
 * 本机最高可用权限是无线调试的 adbd（实测 `uid=2000(shell)`），所以它排在 `su` 前面；
 * `su` 那条路保留在 [BoundedRootCommandExecutor] 里，只在通道返回 null（身份没开启）时才用。
 * 通道连不上却已经开启时**不能**悄悄换回普通 App 身份——那会把"没权限"变成"看起来有结果"，
 * 交回调用方按失败处理。
 */
internal interface PrivilegedCommandChannel {
    /** 落盘日志里要看得出这条命令究竟是谁跑的。 */
    val name: String
    /** 返回 null 表示这条通道当前没开，由调用方决定退路。 */
    fun run(
        command: String,
        timeoutMillis: Long,
        maxOutputBytes: Int,
        input: ByteArray?,
    ): BoundedRootCommandExecutor.Result?
}

/** [AdbAccess] 的结果摊成执行器认识的形状；stdout 已经在 adb 侧按字节预算截断。 */
internal object AdbPrivilegedCommandChannel : PrivilegedCommandChannel {
    override val name: String get() = "adb"

    override fun run(
        command: String,
        timeoutMillis: Long,
        maxOutputBytes: Int,
        input: ByteArray?,
    ): BoundedRootCommandExecutor.Result? {
        if (!AdbAccess.isEnabled) return null
        val result = AdbAccess.execute(command, timeoutMillis, maxOutputBytes, input)
        return BoundedRootCommandExecutor.Result(
            exitCode = result.exitCode,
            stdout = result.stdout,
            stderr = result.stderr,
            timedOut = result.timedOut,
            truncated = result.truncated,
            errorCode = if (result.ok) "" else adbErrorCode(result.errorCode),
        )
    }

    /** adb 侧的码本来就带 ADB_ 前缀，别再叠一层，否则日志里会出现 ADB_ADB_UNREACHABLE。 */
    private fun adbErrorCode(code: String): String = when {
        code.isBlank() -> "ADB_COMMAND_FAILED"
        code.startsWith("ADB_") -> code
        else -> "ADB_$code"
    }
}
