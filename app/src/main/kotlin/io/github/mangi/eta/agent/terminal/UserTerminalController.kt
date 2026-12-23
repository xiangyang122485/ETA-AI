package io.github.mangi.eta.agent.terminal

import io.github.mangi.eta.core.AgentLogger
import kotlin.concurrent.thread
import io.github.mangi.eta.agent.terminal.linux.LinuxEnvironmentPaths
import io.github.mangi.eta.agent.terminal.linux.SharedFolderMount
import io.github.mangi.eta.plugin.EtaKernel
import io.github.mangi.eta.plugin.TerminalProfileBinding

/**
 * 用户手动终端的会话控制器：多个常驻 shell 会话并存，每个会话的 cwd 与环境变量跨命令保持。
 *
 * 与面向模型的 [RootShellTerminalController] 分层独立：
 * - 无执行超时——命令何时结束由用户决定（“停止”终止对应会话）；
 * - 输出经 onDelta 流式回调，不走模型工具的 JSON 合同与截断策略；
 * - 生命周期归属 App 级 UI 状态，不随单次 run 回收。
 *
 * 进程启动、所有权识别与进程树终止复用 [ShellProcessSupervisor]；会话内启动的后台子进程
 * 随会话存活，会话退出时由 launcher 清场，与 AI 终端语义一致。
 */
internal class UserTerminalController(
    private val logger: AgentLogger,
    private val linuxRootfsPath: String? = null,
    private val linuxRootfsPathProvider: ((TerminalEnvironment, String?) -> String?)? = null,
    private val processSupervisor: ShellProcessSupervisor = ShellProcessSupervisor(),
    private val linuxSharedMountsProvider: () -> List<SharedFolderMount> = { emptyList() },
    private val rootAvailable: () -> Boolean = { TerminalRuntime.rootAvailable },
    private val onSessionExit: (String) -> Unit = {},
) : AutoCloseable {

    private companion object {
        const val DEFAULT_CWD = "/data/local/tmp/eta"
        const val LINUX_DEFAULT_CWD = "/workspace"
        const val MAX_SESSIONS = 6
        const val POLL_INTERVAL_MS = 50L
        const val SETUP_TIMEOUT_MS = 5_000L
    }

    sealed interface OpenResult {
        data class Ready(
            val sessionId: String,
            val environment: TerminalEnvironment,
            val cwd: String,
            val profileId: String = environment.wireName,
        ) : OpenResult

        data class Failed(val code: String, val message: String) : OpenResult
    }

    /** exitCode 为 null 表示会话中断（停止或进程死亡），命令没有正常返回退出码。 */
    data class ExecResult(
        val exitCode: Int?,
        val cwd: String,
        val sessionClosed: Boolean,
        val interrupted: Boolean,
    )

    data class SessionInfo(
        val id: String,
        val environment: TerminalEnvironment,
        val cwd: String,
        val alive: Boolean,
        val profileId: String = environment.wireName,
    )

    private val sessionLock = Any()
    private val sessions = LinkedHashMap<String, Session>()
    private var nextSessionNumber = 0

    fun listSessions(): List<SessionInfo> = synchronized(sessionLock) {
        sessions.map { (id, session) ->
            SessionInfo(
                id = id,
                environment = session.environment,
                cwd = session.cwd,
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
            supportsConsole = false,
            expectedOwnerId = session.profileOwnerId,
            expectedGeneration = session.profileGeneration,
            expectedActivationGeneration = session.profileActivationGeneration,
        )) {
            stopSession(sessionId)
            return false
        }
        return true
    }

    /** 新建会话；已有会话保持存活。identity 预留给无 root 环境的降级与测试。 */
    fun openSession(
        environment: TerminalEnvironment,
        cwd: String? = null,
        identity: ExecutionIdentity? = null,
        profileId: String = environment.wireName,
        terminalProfileId: String? = null,
    ): OpenResult {
        val resolvedProfile = if (terminalProfileId != null) {
            if (terminalProfileId != profileId) {
                return OpenResult.Failed("TERMINAL_PROFILE_UNAVAILABLE", "所选终端环境已不可用")
            }
            resolveTerminalProfile(profileId)
                ?.takeIf { it.environment == environment && it.profile.supportsBlockTerminal }
                ?: return OpenResult.Failed("TERMINAL_PROFILE_UNAVAILABLE", "所选终端环境不支持当前终端模式")
        } else {
            null
        }
        val environmentRootfsPath = rootfsPath(environment, terminalProfileId)
        val selectedIdentity = identity ?: TerminalRuntime.localIdentity(environment, environmentRootfsPath)
        synchronized(sessionLock) {
            pruneDeadSessionsLocked()
            if (sessions.size >= MAX_SESSIONS) {
                return OpenResult.Failed("SESSION_LIMIT_REACHED", "会话数量已达上限")
            }
            if (selectedIdentity == ExecutionIdentity.ADB) {
                return OpenResult.Failed("ADB_TERMINAL_UNSUPPORTED", "应用内终端由本地进程承载，不支持 adb 身份")
            }
            if (environment.isLinux && selectedIdentity != ExecutionIdentity.ROOT && LinuxEnvironmentPaths.backendOf(environmentRootfsPath) != LinuxExecutionBackend.PROOT) {
                return OpenResult.Failed("LINUX_ENVIRONMENT_REQUIRES_ROOT", "Linux 工具环境仅支持 root identity")
            }
            if (selectedIdentity == ExecutionIdentity.ROOT && !rootAvailable()) return OpenResult.Failed("ROOT_REQUIRED", "Root 授权不可用")
            if (environment.isLinux &&
                !LinuxEnvironmentPaths.rootfsReady(environmentRootfsPath)
            ) {
                return OpenResult.Failed("LINUX_ENVIRONMENT_NOT_READY", "Linux 工具环境尚未安装")
            }
            val safeCwd = cwd?.takeIf { it.isNotBlank() } ?: if (environment.isLinux) LINUX_DEFAULT_CWD else TerminalRuntime.workspace(selectedIdentity)
            val process = processSupervisor.startShellProcess(
                identity = selectedIdentity,
                command = null,
                mergeStderr = false,
                environment = environment,
                terminalProfileId = terminalProfileId,
                terminalProfileBinding = resolvedProfile?.binding,
                profileRevocationManagedExternally = resolvedProfile != null,
                linuxRootfsPath = environmentRootfsPath,
                linuxSharedMounts = if (environment.isLinux) {
                    linuxSharedMountsProvider()
                } else {
                    emptyList()
                },
            ) ?: return OpenResult.Failed("PROCESS_START_FAILED", "无法启动终端进程")
            if (resolvedProfile != null && !terminalProfileIsActive(
                    terminalProfileId,
                    environment,
                    supportsConsole = false,
                    expectedOwnerId = resolvedProfile.ownerId,
                    expectedGeneration = resolvedProfile.binding.profileGeneration,
                    expectedActivationGeneration = resolvedProfile.binding.activationGeneration,
                )
            ) {
                processSupervisor.terminateProcessTree(process)
                return OpenResult.Failed("TERMINAL_PROFILE_UNAVAILABLE", "所选终端环境已不可用")
            }
            val newSession = Session(
                identity = selectedIdentity,
                environment = environment,
                profileId = profileId,
                terminalProfileId = terminalProfileId,
                profileOwnerId = resolvedProfile?.ownerId,
                profileActivationGeneration = resolvedProfile?.binding?.activationGeneration,
                profileGeneration = resolvedProfile?.binding?.profileGeneration,
                cwd = safeCwd,
                process = process,
                // 页尾另留一份：状态行是命令的最后一句，只留页首的话，长输出会把它挤掉、这一轮永远收不了尾。
                // 状态行只走 stdout，stderr 不必另开窗口。窗口按面板补末尾的需要给，比状态行那 4 KiB 宽。
                stdout = ByteArrayOutputCollector(SESSION_PANEL_TAIL_BYTES),
                stderr = ByteArrayOutputCollector(),
            )
            newSession.stdoutThread = thread(name = "user-terminal-stdout", isDaemon = true) {
                process.inputStream.use { input -> newSession.stdout.readFrom(input, SESSION_STREAM_MAX_BYTES) }
            }
            newSession.stderrThread = thread(name = "user-terminal-stderr", isDaemon = true) {
                process.errorStream.use { input -> newSession.stderr.readFrom(input, SESSION_STREAM_MAX_BYTES) }
            }
            val sessionId = "s${++nextSessionNumber}"
            newSession.waiterThread = thread(name = "user-terminal-waiter", isDaemon = true) {
                runCatching { process.waitFor() }
                newSession.closed = true
                newSession.profileLease?.close()
                processSupervisor.retireExitedProcess(process)
                onSessionExit(sessionId)
            }
            if (!processSupervisor.transferActiveProcess(process) { sessions[sessionId] = newSession }) {
                processSupervisor.terminateProcessTree(process)
                return OpenResult.Failed("TERMINAL_CLOSED", "终端控制器已关闭")
            }
            val profileLease = resolvedProfile?.let { profile ->
                EtaKernel.registerTerminalProfileProcess(profile.binding, surviveHostStop = false) { stopSession(sessionId) }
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
                stopSession(sessionId)
                return OpenResult.Failed("TERMINAL_PROFILE_UNAVAILABLE", "所选终端环境已不可用")
            }

            val setup = buildString {
                if (environment == TerminalEnvironment.ANDROID && safeCwd == TerminalRuntime.workspace(selectedIdentity)) {
                    append("mkdir -p ${shellQuote(safeCwd)} && ")
                }
                // 用户工具的安装器常把 PATH 写进 profile；常驻会话不是 login shell，这里显式补齐。
                append("[ -f /etc/profile ] && . /etc/profile; ")
                append("[ -f \"${'$'}HOME/.profile\" ] && . \"${'$'}HOME/.profile\"; ")
                append("cd ${shellQuote(safeCwd)} && export TERM=dumb NO_COLOR=1")
            }
            val setupResult = execInternal(newSession, setup, SETUP_TIMEOUT_MS, null)
            if (setupResult.exitCode != 0 || setupResult.timedOut) {
                closeSessionLocked(sessionId)
                logger.warn("User terminal action=open outcome=failed environment=${environment.wireName}")
                return OpenResult.Failed("SESSION_OPEN_FAILED", "终端会话初始化失败")
            }
            newSession.cwd = setupResult.cwd ?: safeCwd
            newSession.stdout.clear()
            newSession.stderr.clear()
            logger.info("User terminal action=open outcome=succeeded environment=${environment.wireName}")
            return OpenResult.Ready(sessionId, environment, newSession.cwd, profileId)
        }
    }

    /**
     * 在指定常驻会话中执行命令并流式回调输出。阻塞当前线程，调用方需在 IO 线程使用。
     * 无超时；用户停止或 shell 死亡（如执行 exit）时返回 sessionClosed=true。
     */
    fun exec(sessionId: String, command: String, onDelta: (text: String, isStderr: Boolean) -> Unit): ExecResult {
        val trimmed = command.trim()
        val current = synchronized(sessionLock) { sessions[sessionId] }
            ?: return ExecResult(
                exitCode = null,
                cwd = DEFAULT_CWD,
                sessionClosed = true,
                interrupted = false,
            )
        if (!terminalProfileIsActive(
                current.terminalProfileId,
                current.environment,
                supportsConsole = false,
                expectedOwnerId = current.profileOwnerId,
                expectedGeneration = current.profileGeneration,
                expectedActivationGeneration = current.profileActivationGeneration,
            ) || current.identity == ExecutionIdentity.ROOT && !rootAvailable()
        ) {
            stopSession(sessionId)
            return ExecResult(null, current.cwd, sessionClosed = true, interrupted = true)
        }
        if (trimmed.isBlank()) {
            return ExecResult(
                exitCode = null,
                cwd = current.cwd,
                sessionClosed = false,
                interrupted = false,
            )
        }
        val result = execInternal(current, trimmed, timeoutMs = null, onDelta = onDelta)
        val interrupted = current.stopRequested
        val outcome = when {
            result.sessionClosed -> if (interrupted) "interrupted" else "closed"
            result.exitCode == 0 -> "succeeded"
            else -> "failed"
        }
        val logMessage =
            "User terminal action=exec outcome=$outcome environment=${current.environment.wireName} " +
                "exitCode=${result.exitCode} commandChars=${trimmed.length}"
        if (result.exitCode == 0) {
            logger.info(logMessage)
        } else {
            logger.warn(logMessage)
        }
        return ExecResult(
            exitCode = result.exitCode,
            cwd = result.cwd ?: current.cwd,
            sessionClosed = result.sessionClosed,
            interrupted = interrupted,
        )
    }

    /** 终止指定会话及其进程组；该会话的后续 exec 前由调用方重新 openSession。 */
    fun stopSession(sessionId: String) {
        synchronized(sessionLock) {
            sessions[sessionId]?.stopRequested = true
            closeSessionLocked(sessionId)
        }
    }

    /**
     * 会话运行期间向 stdin 追加输入（模拟真实终端的键入），前台进程与后续 shell 命令都能读到。
     * 返回 false 表示会话已不可用。
     */
    fun writeInput(sessionId: String, text: String): Boolean {
        val current = synchronized(sessionLock) { sessions[sessionId] } ?: return false
        if (current.closed || !current.process.isAlive) return false
        if (!terminalProfileIsActive(
                current.terminalProfileId,
                current.environment,
                supportsConsole = false,
                expectedOwnerId = current.profileOwnerId,
                expectedGeneration = current.profileGeneration,
                expectedActivationGeneration = current.profileActivationGeneration,
            )
        ) {
            stopSession(sessionId)
            return false
        }
        if (current.identity == ExecutionIdentity.ROOT && !rootAvailable()) return false
        return runCatching {
            synchronized(current.stdinLock) {
                current.process.outputStream.write(text.toByteArray(Charsets.UTF_8))
                current.process.outputStream.flush()
            }
        }.isSuccess
    }

    override fun close() {
        processSupervisor.beginClosing()
        synchronized(sessionLock) {
            sessions.keys.toList().forEach { closeSessionLocked(it) }
        }
    }

    private fun closeSessionLocked(sessionId: String) {
        val current = sessions.remove(sessionId) ?: return
        synchronized(current) { current.closed = true }
        runCatching { current.process.outputStream.close() }
        processSupervisor.terminateAndReap(current.process)
        runCatching { current.stdoutThread.join(500) }
        runCatching { current.stderrThread.join(500) }
        runCatching { current.waiterThread.join(500) }
        current.profileLease?.close()
        processSupervisor.unregisterProcess(current.process)
    }

    /** 回收已退出的会话槽位，避免死会话占用并发上限。 */
    private fun pruneDeadSessionsLocked() {
        val deadIds = sessions.filterValues { it.closed || !it.process.isAlive }.keys.toList()
        deadIds.forEach { closeSessionLocked(it) }
    }

    private fun defaultCwd(environment: TerminalEnvironment): String =
        if (environment.isLinux) LINUX_DEFAULT_CWD else DEFAULT_CWD

    private fun rootfsPath(environment: TerminalEnvironment, profileId: String?): String? =
        resolveTerminalRootfsPath(environment, profileId, linuxRootfsPathProvider, linuxRootfsPath)

    private data class InternalResult(
        val exitCode: Int?,
        val cwd: String?,
        val timedOut: Boolean,
        val sessionClosed: Boolean,
    )

    private fun execInternal(
        session: Session,
        command: String,
        timeoutMs: Long?,
        onDelta: ((text: String, isStderr: Boolean) -> Unit)?,
    ): InternalResult {
        synchronized(session.execLock) {
            if (session.closed || !session.process.isAlive || !session.profileActive()) {
                return InternalResult(
                    exitCode = null,
                    cwd = session.cwd,
                    timedOut = false,
                    sessionClosed = true,
                )
            }
            val marker = SessionStatusProtocol.newMarker()
            // 单逻辑行协议：状态 printf 不进 stdin，交互式命令读 stdin 不会吃掉标记。
            val commandBlock = SessionStatusProtocol.commandLine(marker, command) + "\n"
            runCatching {
                synchronized(session.stdinLock) {
                    session.process.outputStream.write(commandBlock.toByteArray(Charsets.UTF_8))
                    session.process.outputStream.flush()
                }
            }.getOrElse {
                session.closed = true
                return InternalResult(null, session.cwd, timedOut = false, sessionClosed = true)
            }

            val deadline = timeoutMs?.let { System.currentTimeMillis() + it }
            var stdoutOffset = 0
            var stderrOffset = 0
            while (true) {
                val stdoutNow = session.stdout.text()
                val stderrNow = session.stderr.text()
                // 先判状态行再发增量：状态行完整到达后（含结尾换行）不再是"尾部未完成行"，
                // 若先发出增量会把 marker 整行推给 UI。同时要求状态行以换行结束，
                // 避免按半行解析出截断的 cwd。
                // 页首被留档上限削掉时，状态行只剩页尾窗口里那一份——两处都找，命令才收得了尾。
                val status = SessionStatusProtocol.findStatusLine(stdoutNow, marker)
                    ?: SessionStatusProtocol.findStatusLine(session.stdout.tailText(), marker)
                if (status != null) {
                    if (onDelta != null) {
                        flushFinalStdout(session.stdout, stdoutNow, stdoutOffset, marker, onDelta)
                        if (stderrNow.length > stderrOffset) {
                            onDelta(stderrNow.substring(stderrOffset), true)
                        }
                    }
                    synchronized(session) {
                        if (session.closed || session.stopRequested || !session.profileActive()) {
                            return InternalResult(null, session.cwd, timedOut = false, sessionClosed = true)
                        }
                        session.stdout.clear()
                        session.stderr.clear()
                        val newCwd = status.cwd ?: session.cwd
                        session.cwd = newCwd
                        return InternalResult(status.exitCode, newCwd, timedOut = false, sessionClosed = false)
                    }
                }
                if (session.closed || !session.process.isAlive) {
                    // 会话已结束：残余输出原样冲出，不做状态行过滤。
                    if (onDelta != null) {
                        if (stdoutNow.length > stdoutOffset) onDelta(stdoutNow.substring(stdoutOffset), false)
                        if (stderrNow.length > stderrOffset) onDelta(stderrNow.substring(stderrOffset), true)
                    }
                    return InternalResult(null, session.cwd, timedOut = false, sessionClosed = true)
                }
                if (deadline != null && System.currentTimeMillis() >= deadline) {
                    return InternalResult(null, session.cwd, timedOut = true, sessionClosed = false)
                }
                if (onDelta != null) {
                    stdoutOffset = emitStdoutDelta(stdoutNow, stdoutOffset, marker, onDelta)
                    if (stderrNow.length > stderrOffset) {
                        onDelta(stderrNow.substring(stderrOffset), true)
                        stderrOffset = stderrNow.length
                    }
                }
                Thread.sleep(POLL_INTERVAL_MS)
            }
        }
    }

    /**
     * 尾部未完成行可能是状态行残片（marker 按 50ms 轮询随机截断到达），
     * 先扣住等完整，避免把 marker 闪现给用户。
     */
    private fun emitStdoutDelta(
        text: String,
        offset: Int,
        marker: String,
        onDelta: (String, Boolean) -> Unit,
    ): Int {
        if (text.length <= offset) return offset
        var end = text.length
        val tailStart = text.lastIndexOf('\n') + 1
        if (tailStart < end) {
            val tail = text.substring(tailStart)
            if ("$marker:".startsWith(tail) || tail.startsWith("$marker:")) {
                end = tailStart
            }
        }
        if (end > offset) {
            onDelta(text.substring(offset, end), false)
            return end
        }
        return offset
    }

    /**
     * 状态行已到达：冲出 marker 行之前的正文，末尾空白裁掉。
     *
     * 页首装不下的那段仍在页尾窗口里——不补这一步，超过留档上限的命令在面板里只有开头，
     * 而失败信息通常写在末尾。补的是绝对位置接得上页首的那一截，两边不重也不漏。
     */
    private fun flushFinalStdout(
        collector: ByteArrayOutputCollector,
        text: String,
        offset: Int,
        marker: String,
        onDelta: (String, Boolean) -> Unit,
    ) {
        val markerIndex = text.indexOf("\n$marker:")
        val content = if (markerIndex >= 0) text.substring(0, markerIndex) else text
        val trimmed = content.trimEnd()
        if (trimmed.length > offset) {
            onDelta(trimmed.substring(offset), false)
        }
        if (!collector.isTruncated()) return
        val overflow = collector.tailTextSince(collector.headBytes().toLong())
        val overflowMarker = overflow.indexOf(marker).takeIf { it >= 0 } ?: overflow.length
        val tailBody = overflow.substring(0, overflowMarker)
        if (tailBody.isNotEmpty()) {
            onDelta(tailBody, false)
        }
    }

    private fun Session.profileActive(): Boolean = terminalProfileIsActive(
        terminalProfileId,
        environment,
        supportsConsole = false,
        expectedOwnerId = profileOwnerId,
        expectedGeneration = profileGeneration,
        expectedActivationGeneration = profileActivationGeneration,
    )

    private class Session(
        val identity: ExecutionIdentity,
        val environment: TerminalEnvironment,
        val profileId: String,
        val terminalProfileId: String?,
        val profileOwnerId: String?,
        val profileActivationGeneration: Long?,
        val profileGeneration: Long?,
        var cwd: String,
        val process: Process,
        val stdout: ByteArrayOutputCollector,
        val stderr: ByteArrayOutputCollector,
    ) {
        @Volatile
        var profileLease: AutoCloseable? = null
        val execLock = Any()

        /** exec 的命令行写入与运行期的用户输入写入共用同一把锁，避免字节交错。 */
        val stdinLock = Any()

        @Volatile
        var closed: Boolean = false

        @Volatile
        var stopRequested: Boolean = false

        lateinit var stdoutThread: Thread
        lateinit var stderrThread: Thread
        lateinit var waiterThread: Thread
    }
}
