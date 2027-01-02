package io.github.mangi.eta.ui.state

import android.content.Context
import androidx.compose.runtime.Immutable
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.terminal.commandStatus
import io.github.mangi.eta.agent.terminal.DetachedTaskStatus
import io.github.mangi.eta.agent.terminal.ExecutionIdentity
import io.github.mangi.eta.agent.terminal.DetachedTaskSupervisor
import io.github.mangi.eta.agent.terminal.linux.LinuxEnvironmentPaths
import io.github.mangi.eta.agent.terminal.linux.SharedFolderMounts
import io.github.mangi.eta.agent.terminal.TerminalEnvironment
import io.github.mangi.eta.agent.terminal.TerminalRuntime
import io.github.mangi.eta.agent.terminal.UserTerminalController
import io.github.mangi.eta.agent.terminal.isLinux
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.data.repository.LinuxEnvironmentSettingsRepository
import io.github.mangi.eta.ui.components.ansiPlainText
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.mangi.eta.ui.app.TerminalSessionLease
import io.github.mangi.eta.agent.terminal.terminalEnvironment
import io.github.mangi.eta.agent.terminal.TerminalEnvironmentOption
import io.github.mangi.eta.agent.terminal.terminalEnvironmentOptions
import io.github.mangi.eta.agent.terminal.resolveTerminalProfile
import io.github.mangi.eta.agent.terminal.terminalProfileIdFor
import io.github.mangi.eta.plugin.EtaKernel

@Immutable
internal data class TerminalBlockUi(
    val id: Long,
    val isSystem: Boolean = false,
    val command: String = "",
    val cwdAtStart: String = "",
    val output: String = "",
    val exitCode: Int? = null,
    val running: Boolean = false,
    val truncated: Boolean = false,
    val revision: Long = 0L,
)

@Immutable
internal data class DaemonTaskUi(
    val id: String,
    val command: String,
    val environment: TerminalEnvironment,
    val identity: String,
    val running: Boolean,
    val startedAt: Long,
    val description: String = "",
    val status: String = "",
)

@Immutable
internal data class TerminalSessionUi(
    val id: String,
    val environment: TerminalEnvironment,
    val profileId: String = environment.wireName,
    val cwd: String,
    val running: Boolean = false,
    val alive: Boolean = true,
    /** 从项目进入终端时创建的会话所属项目；再次从该项目进入时优先复用。 */
    val projectId: String? = null,
)

/**
 * 一块输出的显示窗口：前 [headBudget] 个字符算页首，之后的先进页尾窗口，页尾窗口只留最后
 * [tailBudget] 个字符，被页尾挤出去的那段计入 [droppedChars]。
 *
 * 只留页首的话，长命令的末尾进不了面板——而失败信息一般写在末尾——命令还在跑时面板也再无变化。
 * 头尾都留，接缝处由调用方给出被省略的字符数。
 */
internal class TerminalOutputWindow(
    private val headBudget: Int,
    private val tailBudget: Int,
) {
    private val head = StringBuilder()
    private val tail = StringBuilder()

    var droppedChars: Int = 0
        private set

    fun append(text: String) {
        val headRoom = headBudget - head.length
        if (headRoom >= text.length) {
            head.append(text)
            return
        }
        if (headRoom > 0) head.append(text, 0, headRoom)
        tail.append(text, headRoom, text.length)
        val overflow = tail.length - tailBudget
        if (overflow > 0) {
            tail.delete(0, overflow)
            droppedChars += overflow
        }
    }

    /** 没有字符被省略时不出现 [gapLine]。 */
    fun render(gapLine: String): String = when {
        tail.isEmpty() -> head.toString()
        droppedChars == 0 -> head.toString() + tail
        else -> head.toString() + "\n" + gapLine + "\n" + tail
    }
}

@Immutable
internal data class UserTerminalUiState(
    val sessions: List<TerminalSessionUi> = emptyList(),
    val activeSessionId: String? = null,
    /** 当前会话的命令块；每个会话的块列表独立保存。 */
    val blocks: List<TerminalBlockUi> = emptyList(),
    /** 环境 tab 的选择；与当前会话环境一致，无会话时表示新建会话的目标环境。 */
    val environment: TerminalEnvironment = TerminalEnvironment.ANDROID,
    val profileId: String = TerminalEnvironment.ANDROID.wireName,
    val cwd: String = "",
    val running: Boolean = false,
    val linuxReady: Boolean = false,
    val linuxEnvironment: TerminalEnvironment = TerminalEnvironment.ALPINE,
    val daemonTasks: List<DaemonTaskUi> = emptyList(),
    val failMessage: String? = null,
)

/**
 * 用户手动终端的 App 级状态所有者：把 [UserTerminalController] 的多会话线程模型映射为 Compose 状态。
 * 普通会话由前台执行服务持有，离开终端页、旋转屏幕不会中断；App 进程死亡则会话随之结束。
 */
internal class UserTerminalStore(
    context: Context,
    private val scope: CoroutineScope,
) {
    internal companion object {
        const val MAX_BLOCKS = 200
        const val MAX_BLOCK_OUTPUT_CHARS = 64_000

        /** 页首与页尾各留多少：一块输出的显示上限由这两段分担，末尾那份占大头。 */
        const val MAX_BLOCK_HEAD_CHARS = MAX_BLOCK_OUTPUT_CHARS / 4
        const val MAX_BLOCK_TAIL_CHARS = MAX_BLOCK_OUTPUT_CHARS - MAX_BLOCK_HEAD_CHARS
        const val FLUSH_INTERVAL_MS = 120L
    }

    private val appContext = context.applicationContext
    private val sessionLeases = ConcurrentHashMap<String, TerminalSessionLease>()
    private val controller = UserTerminalController(
        logger = AndroidAgentLogger,
        linuxRootfsPathProvider = { environment, profileId ->
            LinuxEnvironmentPaths.rootfsDir(appContext, environment, profileId)?.absolutePath
        },
        linuxSharedMountsProvider = { SharedFolderMounts.current() },
        onSessionExit = { sessionId ->
            sessionLeases.remove(sessionId)?.release()
            scope.launch { updateSessionEntry(sessionId) { it.copy(alive = false) } }
        },
    )
    private val daemonSupervisor = DetachedTaskSupervisor(
        logger = AndroidAgentLogger,
        recordsFile = DetachedTaskSupervisor.defaultRecordsFile(appContext),
        linuxRootfsPathProvider = { environment, profileId ->
            LinuxEnvironmentPaths.rootfsDir(appContext, environment, profileId)?.absolutePath
        },
        linuxSharedMountsProvider = { SharedFolderMounts.current() },
    )
    private val initialLinuxEnvironment =
        LinuxEnvironmentSettingsRepository.current(appContext).terminalEnvironment
    private val initialLinuxProfileId = terminalProfileIdFor(initialLinuxEnvironment)
    private val initialEnvironment = if (isReady(initialLinuxEnvironment, initialLinuxProfileId)) {
        initialLinuxEnvironment
    } else {
        TerminalEnvironment.ANDROID
    }
    private val initialProfileId = terminalProfileIdFor(initialEnvironment)

    private val _uiState = MutableStateFlow(
        UserTerminalUiState(
            environment = initialEnvironment,
            profileId = initialProfileId,
            linuxEnvironment = initialLinuxEnvironment,
            linuxReady = isReady(initialEnvironment, initialProfileId),
            environmentOptions = environmentOptions(
                initialLinuxEnvironment,
                initialEnvironment,
                initialProfileId,
            ),
        )
    )
    val uiState: StateFlow<UserTerminalUiState> = _uiState.asStateFlow()

    private var blockId = 0L
    private var projectTarget: TerminalProjectTarget? = null

    /** 每个会话独立的块列表与流式输出缓冲；只有当前会话投影进 uiState.blocks。 */
    private val sessionBlocks = mutableMapOf<String, List<TerminalBlockUi>>()
    private val sessionBuffers = mutableMapOf<String, SessionOutput>()

    fun refreshLinuxReady() {
        val selectedLinux = LinuxEnvironmentSettingsRepository.current(appContext).terminalEnvironment
        _uiState.update { state ->
            val active = if (state.activeSessionId == null && state.environment.isLinux) {
                resolveTerminalProfile(state.profileId)
                    ?.takeIf {
                        it.profile.supportsBlockTerminal &&
                            (it.environment == TerminalEnvironment.CUSTOM_LINUX || it.environment == selectedLinux)
                    }
            } else null
            val environment = if (state.activeSessionId == null && state.environment.isLinux) {
                active?.environment ?: selectedLinux
            } else {
                state.environment
            }
            val profileId = if (state.activeSessionId == null && state.environment.isLinux) {
                active?.profileId ?: terminalProfileIdFor(environment)
            } else {
                state.profileId
            }
            state.copy(
                linuxEnvironment = selectedLinux,
                environment = environment,
                profileId = profileId,
                linuxReady = isReady(environment, profileId),
                environmentOptions = environmentOptions(
                    selectedLinux,
                    environment,
                    profileId,
                ),
            )
        }
    }

    private fun environmentOptions(
        linuxEnvironment: TerminalEnvironment = _uiState.value.linuxEnvironment,
        selectedEnvironment: TerminalEnvironment = _uiState.value.environment,
        selectedProfileId: String = _uiState.value.profileId,
    ): List<TerminalEnvironmentOption> = terminalEnvironmentOptions(
        profiles = EtaKernel.terminalProfileBindings(),
        linuxEnvironment = linuxEnvironment,
        selectedEnvironment = selectedEnvironment,
        selectedProfileId = selectedProfileId,
        supportsConsole = false,
        profileAvailable = { binding ->
            binding.profile.kind != io.github.mangi.eta.plugin.TerminalProfileKind.LINUX_ROOTFS ||
                LinuxEnvironmentPaths.rootfsReady(appContext, binding)
        },
    )

    fun refreshDaemonTasks() {
        scope.launch {
            val statuses = withContext(Dispatchers.IO) { daemonSupervisor.list() }
            val sorted = statuses
                .map(::toDaemonTaskUi)
                .sortedWith(
                    compareByDescending<DaemonTaskUi> { it.running }
                        .thenByDescending { it.startedAt },
                )
            _uiState.update { state ->
                state.copy(daemonTasks = sorted)
            }
        }
    }

    fun stopDaemonTask(id: String) {
        scope.launch {
            withContext(Dispatchers.IO) { daemonSupervisor.stop(id) }
            refreshDaemonTasks()
        }
    }

    fun clearFinishedDaemonTasks() {
        scope.launch {
            withContext(Dispatchers.IO) { daemonSupervisor.clearFinished() }
            refreshDaemonTasks()
        }
    }

    /** 读取守护任务日志尾部；ANSI 序列剥离为纯文本，失败时返回可展示的原因文本。 */
    suspend fun daemonLogs(id: String): String = withContext(Dispatchers.IO) {
        val result = daemonSupervisor.readLogs(id)
        when {
            result.ok && result.text.isBlank() -> appContext.getString(R.string.terminal_daemon_logs_empty)
            result.ok -> ansiPlainText(result.text.trimEnd())
            else -> result.message.ifBlank { appContext.getString(R.string.terminal_daemon_logs_empty) }
        }
    }

    /**
     * 进入终端时指定项目上下文：已有该项目的存活会话则切过去，否则回到空态，
     * 下一条命令在项目目录新建会话。传 null 只清除项目上下文，不打断当前会话。
     */
    fun focusProject(target: TerminalProjectTarget?) {
        projectTarget = target
        if (target == null) return
        val state = _uiState.value
        val owned = state.sessions.filter { it.alive && it.projectId == target.projectId }
        val reusable = owned.lastOrNull { it.environment == state.environment } ?: owned.lastOrNull()
        when {
            reusable != null -> if (reusable.id != state.activeSessionId) switchSession(reusable.id)
            state.activeSessionId != null -> _uiState.update {
                it.copy(activeSessionId = null, blocks = emptyList(), cwd = "", running = false)
            }
        }
    }

    /** 以当前环境新建会话并切换过去。 */
    fun newSession() {
        val profileId = _uiState.value.profileId
        scope.launch {
            openSessionInternal(profileId)
        }
    }

    /** 切换当前会话；块列表、cwd 与运行态随之换绑。 */
    fun switchSession(sessionId: String) {
        val session = _uiState.value.sessions.find { it.id == sessionId } ?: return
        if (session.alive && !controller.sessionAlive(sessionId)) {
            updateSessionEntry(sessionId) { it.copy(alive = false, running = false) }
            return
        }
        _uiState.update { state ->
            state.copy(
                activeSessionId = sessionId,
                blocks = sessionBlocks[sessionId].orEmpty(),
                environment = session.environment,
                profileId = session.profileId,
                linuxReady = isReady(session.environment, session.profileId),
                environmentOptions = environmentOptions(
                    selectedEnvironment = session.environment,
                    selectedProfileId = session.profileId,
                ),
                cwd = session.cwd,
                running = session.running,
            )
        }
    }

    /** 关闭指定会话；关闭当前会话时切换到剩余最近的会话，没有则回到空态。 */
    fun closeSession(sessionId: String) {
        scope.launch {
            withContext(Dispatchers.IO) { controller.stopSession(sessionId) }
            sessionLeases.remove(sessionId)?.release()
            sessionBlocks.remove(sessionId)
            sessionBuffers.remove(sessionId)
            _uiState.update { state ->
                val sessions = state.sessions.filterNot { it.id == sessionId }
                if (state.activeSessionId != sessionId) {
                    state.copy(sessions = sessions)
                } else {
                    val next = sessions.lastOrNull()
                    state.copy(
                        sessions = sessions,
                        activeSessionId = next?.id,
                        blocks = next?.let { sessionBlocks[it.id].orEmpty() }.orEmpty(),
                        cwd = next?.cwd ?: "",
                        running = next?.running == true,
                        environment = next?.environment ?: state.environment,
                        profileId = next?.profileId ?: state.profileId,
                        linuxReady = isReady(
                            next?.environment ?: state.environment,
                            next?.profileId ?: state.profileId,
                        ),
                        environmentOptions = environmentOptions(
                            selectedEnvironment = next?.environment ?: state.environment,
                            selectedProfileId = next?.profileId ?: state.profileId,
                        ),
                    )
                }
            }
        }
    }

    /** 重启指定会话：终止后按原环境与 cwd 重开，命令块保留并追加提示。 */
    fun restartSession(sessionId: String) {
        scope.launch {
            val entry = _uiState.value.sessions.find { it.id == sessionId } ?: return@launch
            withContext(Dispatchers.IO) { controller.stopSession(sessionId) }
            sessionLeases.remove(sessionId)?.release()
            val opened = withContext(Dispatchers.IO) {
                openLeasedSession(entry.profileId, entry.cwd)
            }
            when (opened) {
                is UserTerminalController.OpenResult.Failed -> {
                    updateSessionEntry(sessionId) { it.copy(alive = false, running = false) }
                    appendSystemBlock(sessionId, opened.message)
                }
                is UserTerminalController.OpenResult.Ready -> {
                    replaceSession(sessionId, opened)
                    appendSystemBlock(
                        opened.sessionId,
                        appContext.getString(R.string.terminal_session_restarted),
                    )
                }
            }
        }
    }

    fun send(rawCommand: String) {
        val command = rawCommand.trim()
        if (command.isEmpty()) return
        if (command.length > 16_000) return
        val state = _uiState.value
        if (state.running) return
        val profileId = state.profileId
        scope.launch {
            val sessionId = ensureSession(state, profileId) ?: return@launch
            val cwdAtStart = _uiState.value.sessions.find { it.id == sessionId }?.cwd.orEmpty()
            val id = ++blockId
            appendBlock(
                sessionId,
                TerminalBlockUi(
                    id = id,
                    command = command,
                    cwdAtStart = cwdAtStart,
                    running = true,
                ),
            )
            updateSessionEntry(sessionId) { it.copy(running = true) }
            sessionBuffers[sessionId] = SessionOutput()
            val result = withContext(Dispatchers.IO) {
                controller.exec(sessionId, command) { text, _ -> onOutputDelta(sessionId, id, text) }
            }
            flushOutput(sessionId, id)
            finalizeBlock(sessionId, id, result)
        }
    }

    /** 运行中向当前会话 stdin 发送一行输入，并以暗色回显到当前块（管道没有 tty 回显）。 */
    fun sendInput(rawInput: String) {
        val text = rawInput.trim()
        if (text.isEmpty()) return
        val sessionId = _uiState.value.activeSessionId ?: return
        if (!_uiState.value.running) return
        scope.launch(Dispatchers.IO) { controller.writeInput(sessionId, text + "\n") }
        updateSessionBlocks(sessionId) { blocks ->
            blocks.map { block ->
                if (block.running) {
                    appendTerminalBlockOutput(block, "\u001B[2m" + text + "\u001B[0m\n")
                } else {
                    block
                }
            }
        }
    }

    /** 终止当前会话及其运行中的命令。 */
    fun stop() {
        val sessionId = _uiState.value.activeSessionId ?: return
        if (!_uiState.value.running) return
        scope.launch(Dispatchers.IO) { controller.stopSession(sessionId) }
    }

    /** 切换环境 tab：只改目标环境；有该环境的存活会话则切过去，否则进入空态待新建。 */
    fun switchEnvironment(profileId: String) {
        val state = _uiState.value
        val currentOptions = environmentOptions(selectedProfileId = state.profileId)
        val option = currentOptions.firstOrNull { it.profileId == profileId && it.available }
        val selected = resolveTerminalProfile(profileId)
        val usingAndroidDefault = selected == null && profileId == TerminalEnvironment.ANDROID.wireName && option?.available == true
        if ((option == null || !option.available) ||
            (selected == null && !usingAndroidDefault) ||
            (selected != null && !selected.profile.supportsBlockTerminal)
        ) {
            _uiState.update { it.copy(environmentOptions = currentOptions) }
            return
        }
        if (state.profileId == profileId && state.activeSessionId != null) return
        val target = projectTarget
        val reusable = state.sessions.lastOrNull {
            it.profileId == profileId && it.alive &&
                (target == null || it.projectId == target.projectId) && controller.sessionAlive(it.id)
        }
        if (reusable != null) {
            switchSession(reusable.id)
        } else {
            val selectedEnvironment = selected?.environment ?: TerminalEnvironment.ANDROID
            val selectedProfileId = selected?.profileId ?: TerminalEnvironment.ANDROID.wireName
            _uiState.update {
                it.copy(
                    environment = selectedEnvironment,
                    profileId = selectedProfileId,
                    environmentOptions = environmentOptions(
                        selectedEnvironment = selectedEnvironment,
                        selectedProfileId = selectedProfileId,
                    ),
                    linuxReady = isReady(selectedEnvironment, selectedProfileId),
                    activeSessionId = null,
                    blocks = emptyList(),
                    cwd = "",
                    running = false,
                )
            }
        }
    }

    fun close() {
        controller.close()
        sessionLeases.values.forEach { it.release() }
        sessionLeases.clear()
    }

    private fun openLeasedSession(profileId: String, cwd: String? = null): UserTerminalController.OpenResult {
        val resolved = resolveTerminalProfile(profileId)?.takeIf { it.profile.supportsBlockTerminal }
        if (resolved == null && profileId != TerminalEnvironment.ANDROID.wireName) {
            return UserTerminalController.OpenResult.Failed("TERMINAL_PROFILE_UNAVAILABLE", "所选终端环境已不可用")
        }
        val environment = resolved?.environment ?: TerminalEnvironment.ANDROID
        val rootfs = resolved?.let { LinuxEnvironmentPaths.rootfsDir(appContext, it.binding)?.absolutePath }
        val identity = TerminalRuntime.localIdentity(environment, rootfs)
        val lease = if (identity == ExecutionIdentity.USER) {
            TerminalSessionLease.acquire(appContext) { sessionId -> scope.launch { closeSession(sessionId) } }
                ?: return UserTerminalController.OpenResult.Failed("BACKGROUND_START_NOT_ALLOWED", appContext.getString(R.string.capability_background_failed))
        } else null
        val result = try {
            controller.openSession(
                environment = environment,
                cwd = cwd,
                identity = identity,
                profileId = resolved?.profileId ?: TerminalEnvironment.ANDROID.wireName,
                terminalProfileId = resolved?.profileId,
            )
        } catch (failure: Throwable) {
            lease?.release()
            throw failure
        }
        if (result is UserTerminalController.OpenResult.Ready && lease != null) {
            sessionLeases[result.sessionId] = lease
            if (!lease.attach(result.sessionId) || !controller.sessionAlive(result.sessionId)) {
                controller.stopSession(result.sessionId)
                sessionLeases.remove(result.sessionId)?.release()
                return UserTerminalController.OpenResult.Failed("TERMINAL_CLOSED", appContext.getString(R.string.terminal_session_closed))
            }
        } else if (result is UserTerminalController.OpenResult.Failed) {
            lease?.release()
        }
        return result
    }

    /**
     * 确保有一个可用于执行的会话：当前存活会话直接复用；已退出的当前会话重开并提示；
     * 没有当前会话时优先复用同环境存活会话，否则新建。返回可用的 sessionId。
     */
    private suspend fun ensureSession(
        state: UserTerminalUiState,
        profileId: String,
    ): String? {
        val activeId = state.activeSessionId
        val active = state.sessions.find { it.id == activeId }
        if (active != null && active.profileId == profileId) {
            val alive = withContext(Dispatchers.IO) { controller.sessionAlive(active.id) }
            if (alive) return active.id
            // 已退出：原环境原 cwd 重开，块保留。
            val reopened = withContext(Dispatchers.IO) {
                openLeasedSession(active.profileId, active.cwd)
            }
            return when (reopened) {
                is UserTerminalController.OpenResult.Failed -> {
                    updateSessionEntry(active.id) { it.copy(alive = false) }
                    appendSystemBlock(active.id, reopened.message)
                    null
                }
                is UserTerminalController.OpenResult.Ready -> {
                    replaceSession(active.id, reopened)
                    appendSystemBlock(
                        reopened.sessionId,
                        appContext.getString(R.string.terminal_session_restarted),
                    )
                    reopened.sessionId
                }
            }
        }
        val reusable = state.sessions.lastOrNull {
            it.profileId == profileId && it.alive && controller.sessionAlive(it.id)
        }
        if (reusable != null) {
            switchSession(reusable.id)
            return reusable.id
        }
        return openSessionInternal(profileId)
    }

    /** 新建会话并设为当前；失败时在当前块列表追加原因。返回新 sessionId。 */
    private suspend fun openSessionInternal(profileId: String): String? {
        _uiState.update { it.copy(failMessage = null) }
        val target = projectTarget
        val opened = withContext(Dispatchers.IO) {
            val projectCwd = target?.cwdFor(resolveTerminalProfile(profileId)?.environment ?: TerminalEnvironment.ANDROID)
            val inProject = projectCwd?.let { openLeasedSession(profileId, it) }
            // 项目目录尚未创建或当前身份无权进入时，退回环境默认目录，不让终端无法打开。
            inProject?.takeIf { it is UserTerminalController.OpenResult.Ready } ?: openLeasedSession(profileId)
        }
        return when (opened) {
            is UserTerminalController.OpenResult.Failed -> {
                val activeId = _uiState.value.activeSessionId
                if (activeId != null) appendSystemBlock(activeId, opened.message)
                else _uiState.update { it.copy(failMessage = opened.message) }
                null
            }
            is UserTerminalController.OpenResult.Ready -> {
                val session = TerminalSessionUi(
                    id = opened.sessionId,
                    environment = opened.environment,
                    profileId = opened.profileId,
                    cwd = opened.cwd,
                    projectId = target?.projectId,
                )
                sessionBlocks[opened.sessionId] = emptyList()
                _uiState.update { state ->
                    state.copy(
                        sessions = state.sessions + session,
                        activeSessionId = opened.sessionId,
                        blocks = emptyList(),
                        environment = opened.environment,
                        profileId = opened.profileId,
                        linuxReady = isReady(opened.environment, opened.profileId),
                        environmentOptions = environmentOptions(
                            selectedEnvironment = opened.environment,
                            selectedProfileId = opened.profileId,
                        ),
                        cwd = opened.cwd,
                        running = false,
                    )
                }
                opened.sessionId
            }
        }
    }

    /** 重启/重开场景：新 sessionId 接替旧会话的位置，命令块随 id 迁移。 */
    private fun replaceSession(oldId: String, opened: UserTerminalController.OpenResult.Ready) {
        sessionLeases.remove(oldId)?.release()
        val inheritedBlocks = sessionBlocks.remove(oldId).orEmpty()
        sessionBlocks[opened.sessionId] = inheritedBlocks
        sessionBuffers.remove(oldId)
        val inheritedProjectId = _uiState.value.sessions.find { it.id == oldId }?.projectId
        _uiState.update { state ->
            val sessions = state.sessions.map { session ->
                if (session.id == oldId) {
                    TerminalSessionUi(
                        id = opened.sessionId,
                        environment = opened.environment,
                        profileId = opened.profileId,
                        cwd = opened.cwd,
                        projectId = inheritedProjectId,
                    )
                } else {
                    session
                }
            }
            if (state.activeSessionId == oldId) {
                state.copy(
                    sessions = sessions,
                    activeSessionId = opened.sessionId,
                    blocks = inheritedBlocks,
                    environment = opened.environment,
                    profileId = opened.profileId,
                    linuxReady = isReady(opened.environment, opened.profileId),
                    environmentOptions = environmentOptions(
                        selectedEnvironment = opened.environment,
                        selectedProfileId = opened.profileId,
                    ),
                    cwd = opened.cwd,
                    running = false,
                )
            } else {
                state.copy(sessions = sessions)
            }
        }
    }

    /** 输出保留原始 ANSI 序列，渲染层解析为颜色与样式；运行日志/复制场景由渲染层剥离。 */
    private fun onOutputDelta(sessionId: String, blockId: Long, text: String) {
        if (text.isEmpty()) return
        val buffer = sessionBuffers[sessionId] ?: return
        synchronized(buffer.lock) { buffer.text.append(text) }
        val now = System.currentTimeMillis()
        if (now - buffer.lastFlushMs >= FLUSH_INTERVAL_MS) {
            flushOutput(sessionId, blockId)
        }
    }

    private fun flushOutput(sessionId: String, blockId: Long) {
        val buffer = sessionBuffers[sessionId] ?: return
        val chunk = synchronized(buffer.lock) {
            if (buffer.text.isEmpty()) null else buffer.text.toString().also { buffer.text.setLength(0) }
        } ?: return
        buffer.lastFlushMs = System.currentTimeMillis()
        pushWindow(sessionId, blockId, chunk)
    }

    /**
     * 新到的一段文本并进那块的头尾窗口，再整块刷新。
     *
     * 窗口是这块显示内容的唯一来源，连键入回显也走它，否则下一次整块刷新会把回显覆盖掉。
     */
    private fun pushWindow(sessionId: String, blockId: Long, text: String) {
        val buffer = sessionBuffers[sessionId] ?: return
        val view = synchronized(buffer.lock) {
            buffer.window.append(text)
            val dropped = buffer.window.droppedChars
            buffer.window.render(appContext.getString(R.string.terminal_output_gap, dropped)) to dropped
        }
        updateSessionBlocks(sessionId) { blocks ->
            blocks.map { block ->
                if (block.id != blockId) {
                    block
                } else {
                    appendTerminalBlockOutput(block, chunk)
                }
            }
        }
    }

    private fun finalizeBlock(sessionId: String, blockId: Long, result: UserTerminalController.ExecResult) {
        updateSessionBlocks(sessionId) { blocks ->
            blocks.map { block ->
                if (block.id == blockId) {
                    block.copy(running = false, exitCode = result.exitCode)
                } else {
                    block
                }
            }
        }
        updateSessionEntry(sessionId) {
            it.copy(running = false, cwd = result.cwd, alive = !result.sessionClosed)
        }
        if (result.sessionClosed) {
            sessionLeases.remove(sessionId)?.release()
            appendSystemBlock(
                sessionId,
                appContext.getString(
                    if (result.interrupted) R.string.terminal_interrupted else R.string.terminal_session_closed
                ),
            )
        }
    }

    private fun appendBlock(sessionId: String, block: TerminalBlockUi) {
        updateSessionBlocks(sessionId) { blocks -> (blocks + block).takeLast(MAX_BLOCKS) }
    }

    private fun appendSystemBlock(sessionId: String, message: String) {
        appendBlock(
            sessionId,
            TerminalBlockUi(
                id = ++blockId,
                isSystem = true,
                output = message,
            ),
        )
    }

    private fun updateSessionBlocks(sessionId: String, transform: (List<TerminalBlockUi>) -> List<TerminalBlockUi>) {
        val updated = transform(sessionBlocks[sessionId].orEmpty())
        sessionBlocks[sessionId] = updated
        _uiState.update { state ->
            if (state.activeSessionId == sessionId) state.copy(blocks = updated) else state
        }
    }

    private fun updateSessionEntry(sessionId: String, transform: (TerminalSessionUi) -> TerminalSessionUi) {
        _uiState.update { state ->
            val sessions = state.sessions.map { if (it.id == sessionId) transform(it) else it }
            if (state.activeSessionId == sessionId) {
                val active = sessions.firstOrNull { it.id == sessionId }
                state.copy(
                    sessions = sessions,
                    running = active?.running == true,
                    cwd = active?.cwd ?: state.cwd,
                )
            } else {
                state.copy(sessions = sessions)
            }
        }
    }

    private fun isReady(environment: TerminalEnvironment, profileId: String): Boolean {
        if (!environment.isLinux) return false
        val profile = resolveTerminalProfile(profileId)?.takeIf { it.environment == environment } ?: return false
        return LinuxEnvironmentPaths.rootfsReady(appContext, profile.binding)
    }

    private fun toDaemonTaskUi(status: DetachedTaskStatus) = DaemonTaskUi(
        id = status.task.id,
        command = status.task.command,
        environment = status.task.environment,
        identity = status.task.identity.wireName,
        running = status.running,
        startedAt = status.task.startedAt,
        description = status.task.description,
        status = if (status.task.commandTask) status.task.commandStatus else "",
    )

    private class SessionOutput {
        val lock = Any()
        val text = StringBuilder()
        var lastFlushMs = 0L
        val window = TerminalOutputWindow(MAX_BLOCK_HEAD_CHARS, MAX_BLOCK_TAIL_CHARS)
    }
}

internal val TerminalEnvironment.displayName: String
    get() = when (this) {
        TerminalEnvironment.ANDROID -> "Android"
        TerminalEnvironment.ALPINE -> "Alpine"
        TerminalEnvironment.DEBIAN -> "Debian"
        TerminalEnvironment.CUSTOM_LINUX -> "Linux"
    }

/**
 * 向块输出追加分片并推进版本号：超过字符上限时丢弃较早的头部、保留尾部最新输出，
 * 避免长日志在 64,000 字符后停滞。切分优先落在换行边界，否则避开代理对和 ANSI CSI 序列中间。
 */
internal fun appendTerminalBlockOutput(
    block: TerminalBlockUi,
    chunk: String,
    maxChars: Int = UserTerminalStore.MAX_BLOCK_OUTPUT_CHARS,
): TerminalBlockUi {
    if (chunk.isEmpty()) return block
    require(maxChars > 0) { "maxChars 必须为正" }
    val combined = block.output + chunk
    if (combined.length <= maxChars) {
        return block.copy(
            output = combined,
            revision = block.revision + 1,
        )
    }
    var start = combined.length - maxChars
    if (start > 0 && combined[start - 1] != '\n') {
        val nextNewline = combined.indexOf('\n', start)
        val maxLineAlignSkip = minOf(maxChars / 2, 1024)
        if (nextNewline in start until (combined.length - 1) && (nextNewline - start) <= maxLineAlignSkip) {
            start = nextNewline + 1
        }
    }
    start = advancePastSplitAnsiCsi(combined, start)
    if (start < combined.length - 1 && combined[start].isLowSurrogate()) {
        start++
    }
    return block.copy(
        output = combined.substring(start),
        truncated = true,
        revision = block.revision + 1,
    )
}

/** 截断点恰好落在 ESC [ ... <final> 中间时，前进到该控制序列之后，避免残留可见的 `[31m` 片段。 */
private fun advancePastSplitAnsiCsi(text: String, start: Int): Int {
    if (start <= 0 || start >= text.length) return start
    val scanLimit = (start - 32).coerceAtLeast(0)
    for (index in (start - 1) downTo scanLimit) {
        val ch = text[index]
        if (ch == '\u001B' && index + 1 < text.length && text[index + 1] == '[') {
            var end = index + 2
            while (end < text.length && text[end] !in '@'..'~') end++
            return if (end < text.length && end >= start) end + 1 else start
        }
        if (ch == '[' && index > 0 && text[index - 1] == '\u001B') {
            var end = index + 1
            while (end < text.length && text[end] !in '@'..'~') end++
            return if (end < text.length && end >= start) end + 1 else start
        }
        if (ch !in '0'..'?' && ch !in ' '..'/') return start
    }
    return start
}
