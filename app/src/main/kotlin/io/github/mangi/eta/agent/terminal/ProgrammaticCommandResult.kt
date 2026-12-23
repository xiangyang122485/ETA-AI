package io.github.mangi.eta.agent.terminal

/**
 * [RootShellTerminalController.runProgrammatic] 的结果。`errorCode` 非空表示命令没被执行（预检不通过），
 * 此时 `exitCode` 为 -1、输出为空。
 */
internal data class ProgrammaticCommandResult(
    val exitCode: Int,
    val stdout: ByteArray,
    val stderr: ByteArray,
    val stdoutTruncated: Boolean = false,
    val stderrTruncated: Boolean = false,
    val errorCode: String? = null,
    val errorMessage: String? = null,
) {
    val succeeded: Boolean get() = errorCode == null && exitCode == 0

    companion object {
        fun failure(code: String, message: String): ProgrammaticCommandResult =
            ProgrammaticCommandResult(
                exitCode = -1,
                stdout = ByteArray(0),
                stderr = ByteArray(0),
                errorCode = code,
                errorMessage = message,
            )
    }
}
