package io.github.mangi.eta.agent.terminal

import io.github.mangi.eta.agent.adb.AdbAccess
import io.github.mangi.eta.agent.adb.AdbException
import io.github.mangi.eta.agent.adb.AdbSession
import io.github.mangi.eta.agent.terminal.linux.SharedFolderMount
import io.github.mangi.eta.plugin.TerminalProfileBinding

/** 一次命令的输入；除命令文本外全是预算与目标环境。 */
internal data class CommandRequest(
    val command: String,
    val timeoutSeconds: Long,
    val stdin: ByteArray? = null,
    val environment: TerminalEnvironment = TerminalEnvironment.ANDROID,
    val linuxRootfsPath: String? = null,
    val linuxSharedMounts: List<SharedFolderMount> = emptyList(),
    val maxOutputBytes: Int = Int.MAX_VALUE,
    val terminalProfileId: String? = null,
    val terminalProfileBinding: TerminalProfileBinding? = null,
)

/**
 * 执行身份的唯一接缝：上层只交命令和预算，返回结果里的退出码由真正跑命令的一方给出。
 *
 * 约定退出码沿用 [runOneShotShell]：-1 没跑起来、-2 超时、-3 已取消，其余是被执行命令自己的退出码。
 */
internal interface CommandExecutor {
    val identity: ExecutionIdentity
    fun run(request: CommandRequest): OneShotShellResult
}

/** 本地进程执行器：user 用 sh，root 用 su，两者都由 supervisor 负责进程树回收。 */
internal class ShellCommandExecutor(
    override val identity: ExecutionIdentity,
    private val processSupervisor: ShellProcessSupervisor,
) : CommandExecutor {
    init {
        require(identity != ExecutionIdentity.ADB) { "adb 身份不走本地进程执行器" }
    }

    override fun run(request: CommandRequest): OneShotShellResult = runOneShotShell(
        processSupervisor = processSupervisor,
        identity = identity,
        command = request.command,
        timeoutSeconds = request.timeoutSeconds,
        stdin = request.stdin,
        environment = request.environment,
        linuxRootfsPath = request.linuxRootfsPath,
        linuxSharedMounts = request.linuxSharedMounts,
        maxOutputBytes = request.maxOutputBytes,
        terminalProfileId = request.terminalProfileId,
        terminalProfileBinding = request.terminalProfileBinding,
    )
}

/**
 * adb 执行器：命令经本机 adbd 的 shell v2 流运行，身份是 adbd 报告的 uid。
 *
 * 时间预算取 [AdbSession.MAX_TIMEOUT_MS]，不再自己写一份数字：这一路曾经声明 180 秒、执行器压到 120 秒，
 * 模型按说明填的数被削掉而回执里看不出来。
 */
internal class AdbCommandExecutor(
    override val identity: ExecutionIdentity = ExecutionIdentity.ADB,
) : CommandExecutor {
    override fun run(request: CommandRequest): OneShotShellResult {
        if (request.environment.isLinux) return unavailable("adb 执行身份只能跑 Android 命令环境")
        val timeoutMillis = request.timeoutSeconds.coerceIn(1L, AdbSession.MAX_TIMEOUT_MS / 1_000) * 1_000
        val result = try {
            AdbAccess.acquireSession()?.let { session ->
                // 走二进制通道：上层的 ProgrammaticCommandResult 与 shell 身份一样保留原始字节，
                // 文本消费方自己解码；在这里解码会把二进制负载烧成替换字符。
                session.executeBytes(request.command, timeoutMillis, request.maxOutputBytes, request.stdin)
            } ?: AdbSession.ByteResult.failed(
                AdbException.CODE_UNREACHABLE,
                if (AdbAccess.isEnabled) "adb 连接不可用：${AdbAccess.state.value.detail}" else "adb 执行身份未开启",
            )
        } catch (e: Throwable) {
            return unavailable("adb 命令执行失败：${e.message ?: e.javaClass.simpleName}")
        }
        return result.toOneShotShellResult()
    }

    private fun unavailable(message: String): OneShotShellResult =
        OneShotShellResult(-1, ByteArray(0), message.toByteArray())
}

/**
 * adb 的流式结果换算成一次性命令结局。
 *
 * 截断按流记账：stdout 与 stderr 各自吃一份 `maxOutputBytes`，共用一个总旗子会把「stderr 被削掉」
 * 讲成「stdout 被削掉」，两路各自被当成完整或残缺——上层 `capped` 里点名的就是这两面旗子。
 */
internal fun AdbSession.ByteResult.toOneShotShellResult(): OneShotShellResult = OneShotShellResult(
    exitCode = when {
        timedOut -> -2
        errorCode.isNotBlank() -> -1
        else -> exitCode
    },
    output = stdout,
    stderr = stderr.toByteArray(),
    outputTruncated = stdoutTruncated,
    stderrTruncated = stderrTruncated,
)

/** 按身份取执行器；身份不可用由调用方在执行前拦下，这里不做任何替换。 */
internal class CommandExecutors(
    private val processSupervisor: ShellProcessSupervisor,
    private val adbExecutor: CommandExecutor = AdbCommandExecutor(),
) {
    fun executor(identity: ExecutionIdentity): CommandExecutor = when (identity) {
        ExecutionIdentity.USER, ExecutionIdentity.ROOT -> ShellCommandExecutor(identity, processSupervisor)
        ExecutionIdentity.ADB -> adbExecutor
    }

    fun isAvailable(identity: ExecutionIdentity): Boolean = when (identity) {
        ExecutionIdentity.USER -> true
        ExecutionIdentity.ROOT -> TerminalRuntime.rootAvailable
        ExecutionIdentity.ADB -> AdbAccess.isEnabled
    }
}
