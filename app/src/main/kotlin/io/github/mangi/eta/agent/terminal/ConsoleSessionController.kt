package io.github.mangi.eta.agent.terminal

import io.github.mangi.eta.core.AgentLogger
import kotlin.concurrent.thread
import io.github.mangi.eta.agent.terminal.linux.LinuxEnvironmentPaths
import io.github.mangi.eta.agent.terminal.linux.SharedFolderMount
import io.github.mangi.eta.plugin.EtaKernel
import io.github.mangi.eta.plugin.TerminalProfileBinding

/**
 * 控制台会话控制器：PTY 字节流原样透传，无状态行协议、无输出截断。
 *
 * 与 [UserTerminalController] 的差别在于交互模型：控制台面向全屏 TUI 与交互式 CLI，
 * 输入直接写 stdin（含方向键、Ctrl 组合键的转义字节），输出由调用方喂给
 * [TerminalScreenBuffer] 维护屏幕网格。多个控制台会话并存，按 sessionId 路由。
 */
internal class ConsoleSessionController(
    private val logger: AgentLogger,
    private val linuxRootfsPath: String? = null,
    private val linuxRootfsPathProvider: ((TerminalEnvironment, String?) -> String?)? = null,
    private val processSupervisor: ShellProcessSupervisor = ShellProcessSupervisor(),
    private val linuxSharedMountsProvider: () -> List<SharedFolderMount> = { emptyList() },
    private val rootAvailable: () -> Boolean = { TerminalRuntime.rootAvailable },
) : AutoCloseable {

    private companion object {
        const val DEFAULT_ANDROID_CWD = "/data/local/tmp/eta"
        const val MAX_SESSIONS = 6
    }

    internal fun buildBootstrapCommand(defaultCwd: String, cwd: String?): String {
        // 项目目录可能尚未创建或当前身份无权访问，进不去时落回环境默认目录。
        val enterCwd = cwd?.takeIf { it.isNotBlank() }
            ?.let { "{ cd ${shellQuote(it)} 2>/dev/null || cd ${shellQuote(defaultCwd)}; }" }
            ?: "cd ${shellQuote(defaultCwd)}"
        // Debian 的 /etc/profile 会重置 PATH，在 bash 会话里按 profile -> bashrc 顺序补齐，
        // 并在确认最后一条历史为本引导命令时将其移除，避免刚打开控制台按上箭头调出引导语句。
        return "mkdir -p ${shellQuote(defaultCwd)}; " +
            "[ -f /etc/profile ] && . /etc/profile; " +
            "[ -f \"\$HOME/.profile\" ] && . \"\$HOME/.profile\"; " +
            "if [ -n \"\${BASH_VERSION:-}\" ]; then " +
            "[ -f /etc/bash.bashrc ] && . /etc/bash.bashrc; " +
            "[ -f \"\$HOME/.bashrc\" ] && . \"\$HOME/.bashrc\"; " +
            "case \"\$(HISTTIMEFORMAT= history 1 2>/dev/null)\" in *'/etc/profile'*'clear') " +
            "history -d -1 2>/dev/null || history -d \$((HISTCMD-1)) 2>/dev/null;; esac; " +
            "fi; " +
            "$enterCwd && clear\n"
    }

    sealed interface OpenResult {
        data class Ready(val sessionId: String) : OpenResult
        data class Failed(val code: String, val message: String) : OpenResult
    }

    data class SessionInfo(
        val id: String,
        val environment: TerminalEnvironment,
        val alive: Boolean,
        val profileId: String = environment.wireName,
    )

    private val sessionLock = Any()
    private val sessions = LinkedHashMap<String, PtySession>()
    private var nextSessionNumber = 0

    fun listSessions(): List<SessionInfo> = synchronized(sessionLock) {
        sessions.map { (id, session) ->
            SessionInfo(
                id = id,
                environment = session.environment,
                alive = !session.closed && session.process.isAlive,
                profileId = session.profileId,
            )
        }
    }

    fun sessionAlive(sessionId: String): Boolean {
        val session = synchronized(sessionLock) { sessions[sessionId] } ?: return false
        if (session.closed || !session.process.isAlive) return false
        if (!terminalProfileIsActive(
            session.terminalProfileId,
            session.environment,
            supportsConsole = true,
            expectedOwnerId = session.profileOwnerId,
            expectedGeneration = session.profileGeneration,
            expectedActivationGeneration = session.profileActivationGeneration,
        )) {
            closeSession(sessionId)
            return false
        }
        return true
    }

    fun open(
        environment: TerminalEnvironment,
        cols: Int,
        rows: Int,
        onOutput: (sessionId: String, chunk: ByteArray) -> Unit,
        onExit: (sessionId: String) -> Unit,
        identity: ExecutionIdentity? = null,
        profileId: String = environment.wireName,
        terminalProfileId: String? = null,
        cwd: String? = null,
    ): OpenResult {
        val resolvedProfile = if (terminalProfileId != null) {
            if (terminalProfileId != profileId) {
                return OpenResult.Failed("TERMINAL_PROFILE_UNAVAILABLE", "所选终端环境已不可用")
            }
            resolveTerminalProfile(profileId)
                ?.takeIf { it.environment == environment && it.profile.supportsConsole }
                ?: return OpenResult.Failed("TERMINAL_PROFILE_UNAVAILABLE", "所选终端环境不支持控制台模式")
        } else {
            null
        }
        synchronized(sessionLock) {
            pruneDeadSessionsLocked()
            if (sessions.size >= MAX_SESSIONS) {
                return OpenResult.Failed("SESSION_LIMIT_REACHED", "会话数量已达上限")
            }
            val environmentRootfsPath = rootfsPath(environment, terminalProfileId)
            val identity = identity ?: TerminalRuntime.localIdentity(environment, environmentRootfsPath)
            if (identity == ExecutionIdentity.ADB) {
                return OpenResult.Failed("ADB_CONSOLE_UNSUPPORTED", "控制台会话由本地进程承载，不支持 adb 身份")
            }
            if (environment.isLinux && identity == ExecutionIdentity.USER &&
                LinuxEnvironmentPaths.backendOf(environmentRootfsPath) != LinuxExecutionBackend.PROOT) {
                return OpenResult.Failed("LINUX_ENVIRONMENT_REQUIRES_ROOT", "所选 Linux 环境需要 Root")
            }
            if (environment.isLinux && identity == ExecutionIdentity.ROOT &&
                LinuxEnvironmentPaths.backendOf(environmentRootfsPath) == LinuxExecutionBackend.PROOT) {
                return OpenResult.Failed("INVALID_IDENTITY", "免 Root Linux 使用普通应用身份")
            }
            if (identity == ExecutionIdentity.ROOT && !rootAvailable()) return OpenResult.Failed("ROOT_REQUIRED", "Root 授权不可用")
            if (environment.isLinux &&
                !LinuxEnvironmentPaths.rootfsReady(environmentRootfsPath)
            ) {
                return OpenResult.Failed("LINUX_ENVIRONMENT_NOT_READY", "Linux 工具环境尚未安装")
            }
            val process = processSupervisor.startShellProcess(
                identity = identity,
                command = null,
                mergeStderr = true,
                environment = environment,
                linuxRootfsPath = environmentRootfsPath,
                linuxSharedMounts = if (environment.isLinux) {
                    linuxSharedMountsProvider()
                } else {
                    emptyList()
                },
                pty = true,
                ptyCols = cols,
                ptyRows = rows,
                terminalProfileId = terminalProfileId,
                terminalProfileBinding = resolvedProfile?.binding,
                profileRevocationManagedExternally = resolvedProfile != null,
            ) ?: return OpenResult.Failed("PROCESS_START_FAILED", "无法启动控制台进程，请检查所选环境和终端组件")
            if (resolvedProfile != null && !terminalProfileIsActive(
                    terminalProfileId,
                    environment,
                    supportsConsole = true,
                    expectedOwnerId = resolvedProfile.ownerId,
                    expectedGeneration = resolvedProfile.binding.profileGeneration,
                    expectedActivationGeneration = resolvedProfile.binding.activationGeneration,
                )
            ) {
                processSupervisor.terminateProcessTree(process)
                return OpenResult.Failed("TERMINAL_PROFILE_UNAVAILABLE", "所选终端环境已不可用")
            }

            val sessionId = "c${++nextSessionNumber}"
            val newSession = PtySession(
                environment,
                profileId,
                terminalProfileId,
                resolvedProfile?.ownerId,
                resolvedProfile?.binding?.activationGeneration,
                resolvedProfile?.binding?.profileGeneration,
                process,
                identity,
            )
            sessions[sessionId] = newSession
            newSession.readerThread = thread(name = "console-pty-reader", isDaemon = true) {
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                try {
                    while (true) {
                        val read = process.inputStream.read(buffer)
                        if (read < 0) break
                        onOutput(sessionId, buffer.copyOf(read))
                    }
                } catch (_: Exception) {
                    // 进程死亡或关闭时读端断开，交给 waiter 统一上报退出。
                }
            }
            newSession.waiterThread = thread(name = "console-pty-waiter", isDaemon = true) {
                runCatching { process.waitFor() }
                newSession.closed = true
                newSession.profileLease?.close()
                processSupervisor.retireExitedProcess(process)
                onExit(sessionId)
            }
            val profileLease = resolvedProfile?.let { profile ->
                EtaKernel.registerTerminalProfileProcess(profile.binding, surviveHostStop = false) {
                    closeSession(sessionId)
                }
            }
            val acceptedLease = synchronized(sessionLock) {
                val current = sessions[sessionId]
                if (current == null || current.closed) {
                    false
                } else {
                    current.profileLease = profileLease
                    true
                }
            }
            if (!acceptedLease || resolvedProfile != null && profileLease == null) {
                profileLease?.close()
                closeSession(sessionId)
                return OpenResult.Failed("TERMINAL_PROFILE_UNAVAILABLE", "所选终端环境已不可用")
            }
            // 落到环境默认工作目录；clear 清掉这条引导命令本身的回显。
            // 用户工具的安装器常把 PATH 写进 profile；控制台 shell 不是 login shell，这里显式补齐。
            val defaultCwd = if (environment.isLinux) "/workspace" else TerminalRuntime.workspace(identity)
            val bootstrap = buildBootstrapCommand(defaultCwd = defaultCwd, cwd = cwd)
            runCatching {
                process.outputStream.write(PtyInputFrames.data(bootstrap.toByteArray(Charsets.UTF_8)))
                process.outputStream.flush()
            }
            logger.info("Console action=open outcome=succeeded environment=${environment.wireName} cols=$cols rows=$rows")
            return OpenResult.Ready(sessionId)
        }
    }

    /** 向指定控制台会话写入输入字节（键盘文本、方向键/功能键转义序列）。会话不可用时静默丢弃。 */
    fun write(sessionId: String, bytes: ByteArray) {
        if (bytes.isNotEmpty()) sendFrames(sessionId, PtyInputFrames.data(bytes))
    }

    fun write(sessionId: String, text: String) = write(sessionId, text.toByteArray(Charsets.UTF_8))

    /** 同步窗口尺寸；内核随后向前台进程组发送 SIGWINCH，TUI 据此重绘。 */
    fun resize(sessionId: String, cols: Int, rows: Int) {
        sendFrames(sessionId, PtyInputFrames.resize(rows = rows, cols = cols))
    }

    private fun sendFrames(sessionId: String, frames: ByteArray) {
        val current = synchronized(sessionLock) { sessions[sessionId] } ?: return
        if (current.closed || !current.process.isAlive) return
        if (!terminalProfileIsActive(
                current.terminalProfileId,
                current.environment,
                supportsConsole = true,
                expectedOwnerId = current.profileOwnerId,
                expectedGeneration = current.profileGeneration,
                expectedActivationGeneration = current.profileActivationGeneration,
            ) || current.identity == ExecutionIdentity.ROOT && !rootAvailable()
        ) {
            closeSession(sessionId)
            return
        }
        runCatching {
            // 帧必须整体写入，并发写者交错会破坏原生侧的帧边界。
            synchronized(current.stdinLock) {
                current.process.outputStream.write(frames)
                current.process.outputStream.flush()
            }
        }
    }

    /** 关闭单个会话；只回收该进程树，不影响其它会话，也不触发 supervisor 全局关闭。 */
    fun closeSession(sessionId: String) {
        synchronized(sessionLock) {
            closeSessionLocked(sessionId)
        }
    }

    override fun close() {
        processSupervisor.beginClosing()
        synchronized(sessionLock) {
            sessions.keys.toList().forEach { closeSessionLocked(it) }
        }
    }

    private fun closeSessionLocked(sessionId: String) {
        val current = sessions.remove(sessionId) ?: return
        current.closed = true
        runCatching { current.process.outputStream.close() }
        processSupervisor.terminateAndReap(current.process)
        runCatching { current.readerThread.join(500) }
        runCatching { current.waiterThread.join(500) }
        current.profileLease?.close()
        processSupervisor.unregisterProcess(current.process)
    }

    /** 回收已退出的会话槽位，避免死会话占用并发上限。 */
    private fun pruneDeadSessionsLocked() {
        val deadIds = sessions.filterValues { it.closed || !it.process.isAlive }.keys.toList()
        deadIds.forEach { closeSessionLocked(it) }
    }

    private fun rootfsPath(environment: TerminalEnvironment, profileId: String?): String? =
        resolveTerminalRootfsPath(environment, profileId, linuxRootfsPathProvider, linuxRootfsPath)

    private class PtySession(
        val environment: TerminalEnvironment,
        val profileId: String,
        val terminalProfileId: String?,
        val profileOwnerId: String?,
        val profileActivationGeneration: Long?,
        val profileGeneration: Long?,
        val process: Process,
        val identity: ExecutionIdentity,
    ) {
        val stdinLock = Any()

        @Volatile
        var closed: Boolean = false

        @Volatile
        var profileLease: AutoCloseable? = null

        lateinit var readerThread: Thread
        lateinit var waiterThread: Thread
    }
}
