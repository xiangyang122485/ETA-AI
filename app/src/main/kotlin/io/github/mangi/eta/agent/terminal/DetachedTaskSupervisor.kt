package io.github.mangi.eta.agent.terminal

import io.github.mangi.eta.agent.device.RootAccess
import io.github.mangi.eta.core.AgentLogger

import android.content.Context
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.json.JSONArray
import io.github.mangi.eta.agent.terminal.linux.LinuxEnvironmentPaths
import io.github.mangi.eta.agent.terminal.linux.ProotCommandBuilder
import io.github.mangi.eta.agent.terminal.linux.SharedFolderMount
import io.github.mangi.eta.plugin.EtaKernel
import io.github.mangi.eta.plugin.ExecutionEnvironmentIds
import io.github.mangi.eta.plugin.ExecutionSharedMount
import io.github.mangi.eta.plugin.ExecutionShellRequest
import io.github.mangi.eta.plugin.TerminalProfileBinding

/**
 * 守护任务（detached task）宿主：启动脱离任何命令会话进程组的长驻进程，并托管其生命周期。
 *
 * 与普通终端命令的差别在于回收语义：托管 shell 退出前会清理同组进程，守护任务通过
 * setsid 自立会话脱离这张回收网；输出重定向到工作区日志文件而非内存，任务记录落盘，
 * App 重启后按 pid + ownership token 认领仍存活的进程。
 *
 * 手机重启后任务全部失效；App 被强制停止时 user identity 任务会被系统连带终止，
 * root identity 任务不受影响。
 */
internal class DetachedTaskSupervisor(
    private val logger: AgentLogger,
    private val recordsFile: File,
    private val linuxRootfsPath: String? = null,
    private val linuxRootfsPathProvider: ((TerminalEnvironment, String?) -> String?)? = null,
    private val daemonDir: String = DEFAULT_DAEMON_DIR,
    private val linuxSharedMountsProvider: () -> List<SharedFolderMount> = { emptyList() },
    private val rootAvailable: () -> Boolean = { TerminalRuntime.rootAvailable },
    private val oneShotSupervisor: ShellProcessSupervisor = ShellProcessSupervisor(rootAvailable = rootAvailable),
    private val acquireUserLease: (String, () -> Unit) -> Boolean = TerminalRuntime::acquireUserTask,
    private val releaseUserLease: (String) -> Unit = TerminalRuntime::releaseUserTask,
    private val registerProfileProcess: (TerminalProfileBinding, Boolean, String?, () -> Unit) -> AutoCloseable? =
        { binding, surviveHostStop, processKey, revoke ->
            EtaKernel.registerTerminalProfileProcess(
                binding = binding,
                surviveHostStop = surviveHostStop,
                processKey = processKey,
                revoke = revoke,
            )
        },
    private val isProfileTaskActive: (DetachedTask) -> Boolean = { it.terminalProfileActive() },
    private val profileBindingProvider: (String) -> TerminalProfileBinding? = EtaKernel::terminalProfileBinding,
    private val stopTaskProcessOverride: ((DetachedTask, Boolean) -> Boolean)? = null,
    private val probeTaskLiveness: ((List<DetachedTask>) -> Map<String, Boolean>)? = null,
    private val profileTaskLeaseAttachTimeoutMs: Long = PROFILE_TASK_LEASE_ATTACH_TIMEOUT_MS,
) {
    private class ProfileTaskLeaseSlot(val binding: TerminalProfileBinding) {
        val ready = CountDownLatch(1)
        @Volatile var lease: AutoCloseable? = null
        @Volatile var released: Boolean = false
        @Volatile var revoked: Boolean = false
    }

    companion object {
        const val DEFAULT_DAEMON_DIR = "/data/local/tmp/eta/daemon"
        const val LINUX_DAEMON_DIR = "/workspace/daemon"
        const val MAX_TASKS = 8
        const val MAX_RETAINED_RECORDS = 32
        const val MAX_LOG_READ_BYTES = 64 * 1024

        /** 同一次回话里我们在正文前面垫一行「文件长度 实际起点」，收集预算要给它留出位子。 */
        const val HEADER_LINE_BYTES = 128

        private const val ADOPT_FAST_POLL_MS = 2_000L
        private const val ADOPT_SLOW_POLL_MS = 30_000L
        private const val ADOPT_BACKOFF_AFTER_READS = 5
        private const val PROFILE_TASK_LEASE_ATTACH_TIMEOUT_MS = 2_000L

        // 进程内允许 AI 侧与 UI 侧各持一个实例；记录文件的读-改-写必须经同一把锁串行。
        private val RECORDS_LOCK = Any()
        private val COMMAND_PROCESSES = java.util.concurrent.ConcurrentHashMap<String, CommandProcess>()
        private val USER_WAITERS = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        private val PROFILE_TASK_LOCK = Any()
        private val PROFILE_TASK_LEASES = mutableMapOf<String, ProfileTaskLeaseSlot>()

        /** AI 工具侧与 UI 侧共用同一份记录文件，路径只能在这里定义一次。 */
        fun defaultRecordsFile(context: Context): File =
            File(context.filesDir, "terminal-daemons.json")
    }

    /** command/cwd/identity/environment 必须已由调用方归一化。 */
    fun start(
        command: String,
        cwd: String,
        identity: ExecutionIdentity,
        environment: TerminalEnvironment,
        commandTask: Boolean = false,
        description: String = "",
        timeoutMs: Long = 0,
        terminalProfileId: String? = null,
        terminalProfileBinding: TerminalProfileBinding? = null,
    ): DaemonStartResult {
        val resolvedProfile = terminalProfileBinding?.let { binding ->
            ResolvedTerminalProfile(binding, binding.terminalEnvironmentOrNull() ?: return DaemonStartResult.Failed(
                "TERMINAL_PROFILE_UNAVAILABLE",
                "所选终端环境已不可用",
            ))
        } ?: terminalProfileId?.let(::resolveTerminalProfile)
        if (terminalProfileBinding != null && terminalProfileBinding.profile.id != terminalProfileId) {
            return DaemonStartResult.Failed("TERMINAL_PROFILE_UNAVAILABLE", "所选终端环境已不可用")
        }
        if (terminalProfileId != null && (
                resolvedProfile == null ||
                    resolvedProfile.environment != environment ||
                    !resolvedProfile.profile.supportsBlockTerminal ||
                    (environment == TerminalEnvironment.CUSTOM_LINUX && resolvedProfile.profile.rootfsBackend == null)
            )
        ) {
            return DaemonStartResult.Failed("TERMINAL_PROFILE_UNAVAILABLE", "所选终端环境已不可用")
        }
        // 认领、租约和记录都建立在本地进程与自有目录上，adb 还没有对应实现。
        if (identity == ExecutionIdentity.ADB) {
            return DaemonStartResult.Failed("ADB_DAEMON_UNSUPPORTED", "后台任务由本地进程承载，不支持 adb 身份")
        }
        if (identity == ExecutionIdentity.ROOT && !rootAvailable()) return DaemonStartResult.Failed("ROOT_REQUIRED", "Root 授权不可用")
        val selectedRootfs = rootfsPath(environment, terminalProfileId)
        if (environment.isLinux && !LinuxEnvironmentPaths.rootfsReady(selectedRootfs)) {
            return DaemonStartResult.Failed("LINUX_ENVIRONMENT_NOT_READY", "所选 Linux 环境尚未就绪")
        }
        if (resolvedProfile != null && !resolvedProfile.matchesRootfsBackend(selectedRootfs)) {
            return DaemonStartResult.Failed("TERMINAL_PROFILE_UNAVAILABLE", "所选 Linux profile 与 rootfs backend 不匹配")
        }
        val selectedBackend = LinuxEnvironmentPaths.backendOf(selectedRootfs)
        if (identity == ExecutionIdentity.USER && environment.isLinux && selectedBackend != LinuxExecutionBackend.PROOT) {
            return DaemonStartResult.Failed("LINUX_ENVIRONMENT_REQUIRES_ROOT", "所选 Linux 环境需要 Root")
        }
        if (identity == ExecutionIdentity.ROOT && environment.isLinux && selectedBackend == LinuxExecutionBackend.PROOT) {
            return DaemonStartResult.Failed("INVALID_IDENTITY", "免 Root Linux 使用普通应用身份")
        }
        if (list().count { it.running } >= MAX_TASKS) {
            return DaemonStartResult.Failed("MAX_TASKS_REACHED", "守护任务数量已达上限 $MAX_TASKS，请先停止不用的任务")
        }
        val id = (if (commandTask) "job_" else "dm_") + UUID.randomUUID().toString().take(8)
        val token = UUID.randomUUID().toString().replace("-", "")
        if (resolvedProfile != null && !terminalProfileIsActive(
                terminalProfileId,
                environment,
                supportsConsole = false,
                expectedOwnerId = resolvedProfile.ownerId,
                expectedGeneration = resolvedProfile.binding.profileGeneration,
            )
        ) {
            return DaemonStartResult.Failed("TERMINAL_PROFILE_UNAVAILABLE", "所选终端环境已不可用")
        }
        if (commandTask) return startCommand(
            id, command, cwd, identity, environment, description, timeoutMs, terminalProfileId, selectedRootfs, resolvedProfile,
        )
        if (identity == ExecutionIdentity.USER) return startUserDaemon(
            id, token, command, cwd, environment, terminalProfileId, selectedRootfs, resolvedProfile,
        )
        val wireDir = wireDaemonDir(environment)
        val wirePidFile = "$wireDir/$id.pid"
        val wireLogFile = "$wireDir/$id.log"
        // 内层 sh 先落 pidfile 再 exec 目标命令，PID 在 exec 前后不变。
        val innerScript = "echo \$\$ > ${shellQuote(wirePidFile)}; " +
            "export $ETA_PROCESS_OWNER_ENV=${shellQuote(token)}; " +
            "exec sh -c ${shellQuote(command)} >> ${shellQuote(wireLogFile)} 2>&1"
        val launcherScript = buildString {
            appendLine("mkdir -p ${shellQuote(wireDir)} || exit 1")
            appendLine("rm -f ${shellQuote(wirePidFile)}")
            appendLine("cd ${shellQuote(cwd)} || exit 1")
            // 两个分支都必须后台化：setsid 只是脱离会话，调用方仍会前台等待长驻命令结束。
            appendLine("if command -v setsid >/dev/null 2>&1; then")
            appendLine("  setsid sh -c ${shellQuote(innerScript)} < /dev/null &")
            appendLine("else")
            appendLine("  sh -c ${shellQuote(innerScript)} < /dev/null &")
            appendLine("fi")
            appendLine("i=0")
            appendLine("while [ \$i -lt 30 ]; do")
            appendLine("  [ -s ${shellQuote(wirePidFile)} ] && break")
            appendLine("  i=\$((i+1))")
            appendLine("  sleep 0.1")
            appendLine("done")
            append("cat ${shellQuote(wirePidFile)} 2>/dev/null")
        }
        // 启动器必须裸跑：托管壳的 wait 会卡住已后台化的子进程，退出前的同组清理也会杀死它们。
        val result = launchRaw(
            identity, environment, launcherScript, timeoutSeconds = 10,
            terminalProfileId = terminalProfileId,
            terminalProfileBinding = resolvedProfile?.binding,
            rootfsPath = selectedRootfs,
        )
        val outputText = result.output.decodeToString().trim()
        val pid = outputText.lineSequence().map { it.trim() }.lastOrNull { it.isNotEmpty() }?.toLongOrNull()
        if (result.exitCode != 0 || pid == null || pid <= 1) {
            val message = outputText.ifBlank { "exit=${result.exitCode}" }
            logger.warn(
                "Agent terminal daemon action=start outcome=failed environment=${environment.wireName} " +
                    "exitCode=${result.exitCode} errorChars=${message.length}"
            )
            return DaemonStartResult.Failed("DAEMON_START_FAILED", message)
        }
        val task = DetachedTask(
            id = id,
            pid = pid,
            token = token,
            command = command,
            cwd = cwd,
            identity = identity,
            environment = environment,
            logPath = "$wireDir/$id.log",
            startedAt = System.currentTimeMillis(),
            commandTask = commandTask,
            description = description,
            timeoutMs = timeoutMs,
            terminalProfileId = terminalProfileId,
            terminalProfileOwnerId = resolvedProfile?.ownerId,
            terminalProfileGeneration = resolvedProfile?.binding?.profileGeneration,
        )
        if (resolvedProfile != null && !isProfileTaskActive(task)) {
            if (stopTaskProcess(task)) {
                return DaemonStartResult.Failed("TERMINAL_PROFILE_UNAVAILABLE", "所选终端环境已不可用")
            }
            val recorded = synchronized(RECORDS_LOCK) { saveTasksLocked(loadTasksLocked() + task) }
            val message = if (recorded) {
                "所选终端环境已不可用，后台任务无法自动停止，请使用 task_id=$id 手动停止"
            } else {
                "所选终端环境已不可用，后台任务无法自动停止且任务记录保存失败；task_id=$id"
            }
            return DaemonStartResult.Failed("TERMINAL_PROFILE_UNAVAILABLE", message)
        }
        if (!synchronized(RECORDS_LOCK) { saveTasksLocked(loadTasksLocked() + task) }) {
            stopTaskProcess(task)
            return DaemonStartResult.Failed("RECORDS_WRITE_FAILED", "无法保存后台任务，请检查内部存储")
        }
        if (!attachProfileTaskLease(task, resolvedProfile?.binding)) {
            val recorded = findTask(id) != null
            return DaemonStartResult.Failed(
                "TERMINAL_PROFILE_UNAVAILABLE",
                if (recorded) {
                    "所选终端环境已不可用；后台任务无法自动停止，请使用 task_id=$id 手动停止"
                } else {
                    "所选终端环境已不可用；后台任务记录保存失败，请立即停止 task_id=$id"
                },
            )
        }
        logger.info(
            "Agent terminal daemon action=start outcome=started taskId=$id " +
                "environment=${environment.wireName} identity=${identity.wireName} commandChars=${command.length}"
        )
        return DaemonStartResult.Started(task)
    }

    /** 巡检全部记录：活着的重新认领，死掉的保留记录供查看日志，并清理超额的已退出记录。 */
    fun list(): List<DetachedTaskStatus> {
        val records = synchronized(RECORDS_LOCK) { loadTasksLocked() }
        val (tasks, unavailableTasks) = records.partition(isProfileTaskActive)
        val unavailable = unavailableTasks.map { task ->
                // Detached commands restored after their provider disappears remain queryable by task_id.
                // The live revoke lease handles an in-process disable; after restart, do not infer that a
                // missing/unknown provider means the command exited or may be safely auto-stopped.
                val stopped = !task.commandTask && task.completedAt == null &&
                    !(task.identity == ExecutionIdentity.ROOT && !rootAvailable()) &&
                    stopTaskProcess(task, removeFiles = false)
                val reportedTask = if (stopped) completeDaemon(task.id, "terminal profile unavailable") ?: task else task
                if (stopped) releaseProfileTaskLease(task.id)
                DetachedTaskStatus(
                    reportedTask,
                    running = task.completedAt == null && !stopped,
                    liveness = if (task.completedAt != null || stopped) {
                        LivenessOutcome.CONFIRMED_EXITED
                    } else {
                        LivenessOutcome.PROFILE_UNAVAILABLE
                    },
                )
            }
        if (tasks.isEmpty()) return unavailable
        // 不同身份分组巡检：/proc/<pid>/environ 只有进程属主与 root 可读，用任务自身身份探测最稳。
        val aliveById = mutableMapOf<String, Boolean>()
        val probeFailedByIdentity = mutableSetOf<ExecutionIdentity>()
        val probeTasks = tasks.filter { it.completedAt == null }
        val injectedLiveness = probeTaskLiveness?.invoke(probeTasks)
        if (injectedLiveness != null) {
            aliveById.putAll(injectedLiveness)
        } else {
            probeTasks.groupBy { it.identity }.forEach { (identity, group) ->
                if (identity == ExecutionIdentity.ROOT && !rootAvailable()) return@forEach
                val probeScript = aliveCheckFunction() + "\n" + group.joinToString("\n") { task ->
                    "if eta_alive ${task.pid} ${shellQuote(ownerProof(task))}; " +
                        "then echo '${task.id} 1'; else echo '${task.id} 0'; fi"
                }
                val result = runOneShotShell(
                    processSupervisor = oneShotSupervisor,
                    identity = identity,
                    command = probeScript,
                    timeoutSeconds = 15,
                )
                if (result.exitCode == 0) {
                    result.output.decodeToString().lineSequence().forEach { line ->
                        val parts = line.trim().split(" ")
                        if (parts.size == 2) aliveById[parts[0]] = parts[1] == "1"
                    }
                } else {
                    probeFailedByIdentity += identity
                    logger.warn(
                        "Agent terminal daemon action=list outcome=probe_failed identity=${identity.wireName} exitCode=${result.exitCode}"
                    )
                }
            }
        }
        // 探测失败的任务保守视为仍在运行，不误报死亡；确认死亡的才允许被 prune 清掉。
        // 「视为」不是「观测到」，所以判定来源随状态一起给出去，读的人不会把默认值当成实况。
        val statuses = tasks.map { task ->
            if (task.completedAt != null) return@map DetachedTaskStatus(task, false, LivenessOutcome.CONFIRMED_EXITED)
            var running = aliveById[task.id] ?: true
            var liveness = livenessOutcome(aliveById[task.id], task.identity, rootAvailable(), task.identity in probeFailedByIdentity)
            if (running && task.terminalProfileId != null && !attachProfileTaskLease(task)) {
                val refreshed = findTask(task.id)
                if (refreshed?.completedAt != null) {
                    running = false
                    liveness = LivenessOutcome.CONFIRMED_EXITED
                } else {
                    liveness = LivenessOutcome.PROFILE_UNAVAILABLE
                }
            }
            if (running && !task.commandTask && task.identity == ExecutionIdentity.USER && aliveById[task.id] == true && !adoptUserTask(task)) {
                running = false
                liveness = LivenessOutcome.NOT_ADOPTED
            }
            if (task.commandTask && !running) {
                val exitCode = readCommandExit(task)
                val completed = completeCommand(task.id, exitCode, if (exitCode == null) "interrupted" else null)
                releaseProfileTaskLease(task.id)
                DetachedTaskStatus(completed ?: task, false, LivenessOutcome.CONFIRMED_EXITED)
            } else if (!running && aliveById[task.id] == false) {
                val completed = if (!task.commandTask) completeDaemon(task.id, "process exited") else null
                releaseProfileTaskLease(task.id)
                DetachedTaskStatus(completed ?: task, false, LivenessOutcome.CONFIRMED_EXITED)
            } else DetachedTaskStatus(task, running, liveness)
        }
        if (aliveById.isNotEmpty()) {
            pruneExitedRecords(statuses)
        }
        return statuses + unavailable
    }

    /**
     * 读守护任务日志文件的一段.
     *
     * 不传 [offsetBytes] 时读**结尾**——正在跑的命令要看最新几行；传了就按绝对字节偏移从文件头数过去。
     * 两种都给精确总长，所以"窗口外面还有一段"是算出来的，不是猜的，也不再只有一句 truncated。
     */
    fun readLogs(
        id: String,
        maxBytes: Int = MAX_LOG_READ_BYTES,
        offsetBytes: Int? = null,
    ): DaemonLogsResult {
        val task = synchronized(RECORDS_LOCK) { loadTasksLocked() }.firstOrNull { it.id == id }
            ?: return DaemonLogsResult(ok = false, code = "TASK_NOT_FOUND", message = "未找到守护任务：$id")
        if (task.identity == ExecutionIdentity.ROOT && !rootAvailable()) return DaemonLogsResult(ok = false, code = "ROOT_REQUIRED", message = "Root 授权不可用")
        val limit = maxBytes.coerceIn(1_024, MAX_LOG_READ_BYTES)
        val start = offsetBytes?.coerceAtLeast(0)?.toLong()
        val path = shellQuote(hostDaemonPath(task, task.logPath))
        // 设备侧没有"按字节区间读"的现成原语，用仓里已经用过的 head/tail 拼：head 取到 start+limit，
        // 再截这段的最后 limit 个字节，正好是 [start, start+limit)。
        // 管道会把 head 的失败盖在 tail 的 0 退出码下面，所以先自己判可读——读不到不等于日志是空的。
        // 偏移越界要在设备侧夹住：head|tail 在越界时会悄悄退回文件尾巴，那样报出来的起点和正文就对不上。
        // 夹过之后实际用的起点随长度一起回传，客户端只信这个数。
        val window = if (start == null) {
            "s=\$((t - $limit)); [ \$s -gt 0 ] || s=0" to "tail -c $limit $path"
        } else {
            "s=$start; c=\$((t - $limit)); [ \$c -gt 0 ] || c=0; [ \$s -gt \$c ] && s=\$c" to
                "head -c \$((s + $limit)) $path | tail -c $limit"
        }
        val result = runOneShotShell(
            processSupervisor = oneShotSupervisor,
            identity = task.identity,
            command = "[ -r $path ] || { echo unreadable >&2; exit 9; }; " +
                "t=\$(stat -c %s $path); ${window.first}; printf '%s %s\\n' \"\$t\" \"\$s\"; ${window.second}",
            timeoutSeconds = 15,
            maxOutputBytes = limit + HEADER_LINE_BYTES,
        )
        if (result.exitCode != 0) {
            return DaemonLogsResult(ok = false, code = "LOGS_UNAVAILABLE", message = "日志不可用：exit=${result.exitCode}")
        }
        val separator = result.output.indexOf('\n'.code.toByte())
        if (separator <= 0) {
            return DaemonLogsResult(ok = false, code = "LOGS_UNAVAILABLE", message = "日志的长度和起点没回来")
        }
        val header = result.output.decodeToString(0, separator).trim().split(' ').filter { it.isNotBlank() }
        val totalBytes = header.firstOrNull()?.toLongOrNull()
            ?: return DaemonLogsResult(ok = false, code = "LOGS_UNAVAILABLE", message = "日志长度不是个数")
        val actualStart = header.getOrNull(1)?.toLongOrNull()
            ?: return DaemonLogsResult(ok = false, code = "LOGS_UNAVAILABLE", message = "日志实际起点没报回来")
        val raw = result.output.copyOfRange(separator + 1, result.output.size)
        val page = TerminalOutputPager.filePage(totalBytes, actualStart, raw)
        return DaemonLogsResult(
            ok = true,
            text = page.text,
            window = page.window,
            totalBytes = totalBytes,
        )
    }

    fun findTask(id: String): DetachedTask? = synchronized(RECORDS_LOCK) { loadTasksLocked().firstOrNull { it.id == id } }

    private class CommandProcess(val process: Process, val supervisor: ShellProcessSupervisor) {
        @Volatile var stopReason: String? = null
    }

    private fun startCommand(
        id: String,
        command: String,
        cwd: String,
        identity: ExecutionIdentity,
        environment: TerminalEnvironment,
        description: String,
        timeoutMs: Long,
        terminalProfileId: String?,
        rootfsPath: String?,
        resolvedProfile: ResolvedTerminalProfile?,
    ): DaemonStartResult {
        val workspace = if (identity == ExecutionIdentity.USER) TerminalRuntime.userWorkspacePath else TerminalRuntime.ROOT_WORKSPACE_PATH
        val wireDir = when {
            environment.isLinux -> LINUX_DAEMON_DIR
            identity == ExecutionIdentity.USER && daemonDir == DEFAULT_DAEMON_DIR -> "$workspace/daemon"
            else -> daemonDir
        }
        val logPath = "$wireDir/$id.log"
        val script = "mkdir -p ${shellQuote(wireDir)} && { cd ${shellQuote(cwd)} && " +
            commandPayload(command, "$wireDir/$id.exit") + "; } > ${shellQuote(logPath)} 2>&1"
        val process = oneShotSupervisor.startShellProcess(
            identity = identity,
            command = script,
            mergeStderr = true,
            environment = environment,
            linuxRootfsPath = rootfsPath,
            linuxSharedMounts = linuxSharedMountsProvider(),
            terminalProfileId = terminalProfileId,
            terminalProfileBinding = resolvedProfile?.binding,
            profileRevocationManagedExternally = resolvedProfile != null,
        )
            ?: return DaemonStartResult.Failed("PROCESS_START_FAILED", "无法启动后台命令")
        if (resolvedProfile != null && !terminalProfileIsActive(
                terminalProfileId,
                environment,
                supportsConsole = false,
                expectedOwnerId = resolvedProfile.ownerId,
                expectedGeneration = resolvedProfile.binding.profileGeneration,
            )
        ) {
            oneShotSupervisor.terminateAndReap(process)
            oneShotSupervisor.unregisterProcess(process)
            return DaemonStartResult.Failed("TERMINAL_PROFILE_UNAVAILABLE", "所选终端环境已不可用")
        }
        val ownership = oneShotSupervisor.ownershipOf(process)
        if (ownership == null) {
            oneShotSupervisor.terminateAndReap(process)
            oneShotSupervisor.unregisterProcess(process)
            return DaemonStartResult.Failed("PROCESS_START_FAILED", "后台命令未完成进程归属确认")
        }
        val task = DetachedTask(id, ownership.pid, ownership.token, command, cwd, identity, environment,
            logPath, System.currentTimeMillis(), LinuxEnvironmentPaths.backendOf(rootfsPath), workspace,
            commandTask = true, description = description, timeoutMs = timeoutMs, isolatedGroup = ownership.isolatedGroup,
            terminalProfileId = terminalProfileId,
            terminalProfileOwnerId = resolvedProfile?.ownerId,
            terminalProfileGeneration = resolvedProfile?.binding?.profileGeneration)
        if (!synchronized(RECORDS_LOCK) { saveTasksLocked(loadTasksLocked() + task) }) {
            oneShotSupervisor.terminateAndReap(process)
            oneShotSupervisor.unregisterProcess(process)
            return DaemonStartResult.Failed("RECORDS_WRITE_FAILED", "无法保存后台命令")
        }
        val running = CommandProcess(process, oneShotSupervisor)
        COMMAND_PROCESSES[id] = running
        val profileLeaseReady = attachProfileTaskLease(task, resolvedProfile?.binding)
        process.outputStream.close()
        val reader = thread(name = "eta-command-output", isDaemon = true) {
            process.inputStream.use { ByteArrayOutputCollector().readFrom(it, 8_192) }
        }
        thread(name = "eta-command-completion", isDaemon = true) {
            try {
                val exitCode = process.waitFor()
                reader.join(500)
                completeCommand(id, if (running.stopReason == null) exitCode else null, running.stopReason)
                releaseProfileTaskLease(id)
            } finally {
                oneShotSupervisor.retireExitedProcess(process)
                COMMAND_PROCESSES.remove(id, running)
            }
        }
        if (!profileLeaseReady) {
            return DaemonStartResult.Failed(
                "TERMINAL_PROFILE_UNAVAILABLE",
                "所选终端环境已不可用；请检查后台命令 task_id=$id",
            )
        }
        return DaemonStartResult.Started(task)
    }

    fun stopCommand(id: String, reason: String = "stopped"): Boolean {
        val task = findTask(id)?.takeIf { it.commandTask } ?: return false
        if (task.completedAt != null) return true
        if (task.identity == ExecutionIdentity.ROOT && !rootAvailable()) return false
        COMMAND_PROCESSES[id]?.stopReason = reason
        if (!stopTaskProcess(task, removeFiles = false)) return false
        val completed = completeCommand(id, null, reason) != null
        if (completed) releaseProfileTaskLease(id)
        return completed
    }

    fun markCompletionNotified(id: String): Boolean = synchronized(RECORDS_LOCK) {
        val tasks = loadTasksLocked()
        val index = tasks.indexOfFirst { it.id == id && it.completedAt != null }
        if (index < 0) return@synchronized false
        tasks[index] = tasks[index].copy(completionNotified = true)
        saveTasksLocked(tasks)
    }

    private fun completeCommand(id: String, exitCode: Int?, reason: String?): DetachedTask? = synchronized(RECORDS_LOCK) {
        val tasks = loadTasksLocked()
        val index = tasks.indexOfFirst { it.id == id }
        if (index < 0) return@synchronized null
        val existing = tasks[index]
        if (existing.completedAt != null) return@synchronized existing
        val completed = existing.copy(completedAt = System.currentTimeMillis(), exitCode = exitCode, endReason = reason)
        tasks[index] = completed
        if (saveTasksLocked(tasks)) completed else null
    }

    private fun stopProfileTask(id: String): Boolean {
        val task = findTask(id) ?: return false
        if (task.commandTask) return stopCommand(id, reason = "terminal profile revoked")
        if (task.identity == ExecutionIdentity.ROOT && !rootAvailable()) return false
        if (!stopTaskProcess(task, removeFiles = false)) return false
        if (completeDaemon(id, "terminal profile revoked") == null) return false
        if (task.identity == ExecutionIdentity.USER) releaseUserLease("daemon:$id")
        return true
    }

    private fun completeDaemon(id: String, reason: String): DetachedTask? = synchronized(RECORDS_LOCK) {
        val tasks = loadTasksLocked()
        val index = tasks.indexOfFirst { it.id == id }
        if (index < 0) return@synchronized null
        val existing = tasks[index]
        if (existing.completedAt != null) return@synchronized existing
        val completed = existing.copy(completedAt = System.currentTimeMillis(), endReason = reason)
        tasks[index] = completed
        if (saveTasksLocked(tasks)) completed else null
    }

    private fun attachProfileTaskLease(
        task: DetachedTask,
        binding: TerminalProfileBinding? = null,
    ): Boolean {
        val profileId = task.terminalProfileId ?: return true
        if (task.completedAt != null) return true
        val activeBinding = binding ?: profileBindingProvider(profileId)
        if (activeBinding == null || !isProfileTaskActive(task) ||
            activeBinding.profile.id != profileId ||
            activeBinding.ownerId != task.terminalProfileOwnerId ||
            activeBinding.profileGeneration != task.terminalProfileGeneration
        ) {
            if (!stopProfileTask(task.id)) {
                logger.warn("Agent terminal daemon action=profile_revoke outcome=stop_failed taskId=${task.id}")
            }
            return false
        }
        var created = false
        val slot = synchronized(PROFILE_TASK_LOCK) {
            val existing = PROFILE_TASK_LEASES[task.id]
            if (existing != null) {
                if (existing.binding.profile.id != activeBinding.profile.id ||
                    existing.binding.ownerId != activeBinding.ownerId ||
                    existing.binding.profileGeneration != activeBinding.profileGeneration
                ) return@synchronized null
                existing
            } else {
                created = true
                ProfileTaskLeaseSlot(activeBinding).also { PROFILE_TASK_LEASES[task.id] = it }
            }
        } ?: return false
        if (!created) {
            val ready = try {
                slot.ready.await(profileTaskLeaseAttachTimeoutMs, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }
            return ready && !slot.released && !slot.revoked
        }
        val lease = try {
            registerProfileProcess(activeBinding, true, task.id) {
                slot.revoked = true
                if (!stopProfileTask(task.id)) {
                    logger.warn("Agent terminal daemon action=profile_revoke outcome=stop_failed taskId=${task.id}")
                } else {
                    releaseProfileTaskLease(task.id, slot)
                }
            }
        } catch (failure: Throwable) {
            synchronized(PROFILE_TASK_LOCK) {
                slot.released = true
                PROFILE_TASK_LEASES.remove(task.id, slot)
                slot.ready.countDown()
            }
            logger.warn("Agent terminal daemon action=profile_lease outcome=failed error=${failure.javaClass.simpleName}")
            if (!stopProfileTask(task.id)) {
                logger.warn("Agent terminal daemon action=profile_revoke outcome=stop_failed taskId=${task.id}")
            }
            if (failure is Exception) return false
            throw failure
        }
        var closeLease = false
        synchronized(PROFILE_TASK_LOCK) {
            if (slot.released) {
                closeLease = lease != null
            } else if (lease == null) {
                slot.released = true
                PROFILE_TASK_LEASES.remove(task.id, slot)
            } else {
                slot.lease = lease
            }
            slot.ready.countDown()
        }
        if (closeLease) lease?.close()
        if (lease == null) {
            // Provider 不接受 lease 时，不能让已启动任务脱离插件停用的生命周期。
            // stopProfileTask 校验 ROOT 授权，并经 owner-token 证明后才向进程发信号；失败时保留 task_id。
            if (!stopProfileTask(task.id)) {
                logger.warn("Agent terminal daemon action=profile_revoke outcome=stop_failed taskId=${task.id}")
            } else {
                releaseProfileTaskLease(task.id, slot)
            }
            return false
        }
        return !slot.released && !slot.revoked
    }

    private fun releaseProfileTaskLease(taskId: String, expected: ProfileTaskLeaseSlot? = null) {
        val slot = synchronized(PROFILE_TASK_LOCK) {
            val current = PROFILE_TASK_LEASES[taskId] ?: return
            if (expected != null && current !== expected) return
            PROFILE_TASK_LEASES.remove(taskId)
            current.released = true
            current.ready.countDown()
            current
        }
        slot.lease?.close()
    }

    private fun readCommandExit(task: DetachedTask): Int? {
        val path = hostDaemonPath(task, task.logPath.removeSuffix(".log") + ".exit")
        val result = runOneShotShell(
            processSupervisor = oneShotSupervisor,
            identity = task.identity,
            command = "head -c 32 ${shellQuote(path)} 2>/dev/null",
            timeoutSeconds = 5,
            maxOutputBytes = 32,
        )
        return if (result.exitCode == 0) result.output.decodeToString().trim().toIntOrNull() else null
    }

    private fun commandPayload(command: String, exitPath: String): String {
        val payload = "$command\neta_command_status=${'$'}?\nwait\nexit ${'$'}eta_command_status"
        // 命令自身可调用 exit；在子壳执行后由宿主壳原子记录退出码，App 重启后仍可确认结果。
        return "{ sh -c ${shellQuote(payload)}; eta_status=$?; " +
            "printf '%s\\n' \"${'$'}eta_status\" > ${shellQuote("$exitPath.tmp")} && " +
            "mv ${shellQuote("$exitPath.tmp")} ${shellQuote(exitPath)}; exit \"${'$'}eta_status\"; }"
    }

    /** 停止并删除记录与日志；进程已退出时等价于清理记录。 */
    fun stop(id: String): Boolean {
        val tasks = synchronized(RECORDS_LOCK) { loadTasksLocked() }
        val task = tasks.firstOrNull { it.id == id } ?: return false
        if (task.commandTask && task.completedAt == null) return stopCommand(id)
        if (task.identity == ExecutionIdentity.ROOT && !rootAvailable()) return false
        if (!stopTaskProcess(task)) return false
        synchronized(RECORDS_LOCK) {
            saveTasksLocked(loadTasksLocked().filterNot { it.id == id })
        }
        logger.info(
            "Agent terminal daemon action=stop outcome=stopped taskId=$id " +
                "environment=${task.environment.wireName}"
        )
        releaseProfileTaskLease(id)
        if (task.identity == ExecutionIdentity.USER) releaseUserLease("daemon:$id")
        return true
    }

    private fun stopTaskProcess(task: DetachedTask, removeFiles: Boolean = true): Boolean {
        if (task.pid <= 1L) return false
        stopTaskProcessOverride?.let { return it(task, removeFiles) }
        COMMAND_PROCESSES[task.id]?.let { live ->
            live.supervisor.terminateAndReap(live.process)
            if (!removeFiles) return true
        }
        val stopScript = buildString {
            appendLine(aliveCheckFunction())
            appendLine("eta_signal_task() {")
            appendLine("  eta_signal=${'$'}1")
            appendLine("  if [ -r /proc/${task.pid}/stat ]; then")
            appendLine("    eta_stat=${'$'}(cat /proc/${task.pid}/stat 2>/dev/null)")
            appendLine("    eta_stat_rest=${'$'}{eta_stat##*) }")
            appendLine("    set -- ${'$'}eta_stat_rest")
            appendLine("    eta_pgrp=${'$'}3")
            when (task.isolatedGroup) {
                true -> appendLine("    kill -${'$'}eta_signal -${task.pid} 2>/dev/null")
                false -> appendLine("    kill -${'$'}eta_signal ${task.pid} 2>/dev/null")
                null -> appendLine("    if [ \"${'$'}eta_pgrp\" = \"${task.pid}\" ]; then kill -${'$'}eta_signal -${task.pid} 2>/dev/null; else kill -${'$'}eta_signal ${task.pid} 2>/dev/null; fi")
            }
            appendLine("  else")
            appendLine("    kill -${'$'}eta_signal ${task.pid} 2>/dev/null")
            appendLine("  fi")
            appendLine("}")
            appendLine("if eta_alive ${task.pid} ${shellQuote(ownerProof(task))}; then")
            appendLine("  eta_signal_task TERM")
            appendLine("  sleep 1")
            appendLine("  if eta_alive ${task.pid} ${shellQuote(ownerProof(task))}; then eta_signal_task 9; fi")
            appendLine("  sleep 0.1")
            appendLine("  eta_alive ${task.pid} ${shellQuote(ownerProof(task))} && exit 81")
            appendLine("fi")
            if (removeFiles) append("rm -f ${shellQuote(hostDaemonPath(task, task.logPath))} ${shellQuote(hostDaemonPath(task, task.logPath.removeSuffix(".log") + ".pid"))} ${shellQuote(hostDaemonPath(task, task.logPath.removeSuffix(".log") + ".exit"))}")
        }
        val result = runHostControlShell(
            identity = task.identity,
            command = stopScript,
            timeoutSeconds = 10,
        )
        return result.exitCode == 0
    }

    private fun runHostControlShell(
        identity: ExecutionIdentity,
        command: String,
        timeoutSeconds: Long,
    ): OneShotShellResult {
        if (identity == ExecutionIdentity.ROOT && !rootAvailable()) {
            return OneShotShellResult(-1, ByteArray(0), "Root 授权不可用".toByteArray())
        }
        val process = runCatching {
            val builder = if (identity == ExecutionIdentity.ROOT) {
                ProcessBuilder(RootAccess.suBinary, "-c", command)
            } else {
                ProcessBuilder("sh", "-c", command)
            }
            builder.redirectErrorStream(true).start()
        }.getOrElse {
            return OneShotShellResult(-1, ByteArray(0), it.message.orEmpty().toByteArray())
        }
        runCatching { process.outputStream.close() }
        val output = ByteArrayOutputCollector()
        val reader = thread(name = "eta-task-control-reader", isDaemon = true) {
            process.inputStream.use { output.readFrom(it, 64 * 1024) }
        }
        if (!runCatching { process.waitFor(timeoutSeconds, TimeUnit.SECONDS) }.getOrDefault(false)) {
            process.destroyForcibly()
            runCatching { reader.join(500) }
            return OneShotShellResult(-2, output.bytes(), "任务控制命令超时".toByteArray())
        }
        runCatching { reader.join(500) }
        return OneShotShellResult(process.exitValue(), output.bytes(), ByteArray(0))
    }

    /** 存活判定校验 ownership token：PID 被系统复用时不会把无关进程当作本任务。无 /proc 的环境退化为存在性探测。 */
    private fun aliveCheckFunction(): String =
        "eta_alive() { " +
            "if [ -d /proc ]; then " +
                "[ -d /proc/\$1 ] && " +
                "tr '\\000' '\\n' < /proc/\$1/environ 2>/dev/null | grep -Fqx \"\$2\"; " +
            "else kill -0 \"\$1\" 2>/dev/null; fi; " +
            "}"

    private fun ownerProof(task: DetachedTask): String = "$ETA_PROCESS_OWNER_ENV=${task.token}"

    /** 普通守护任务保留完整宿主壳和 tracer；guest 内不能再次脱离 PRoot 的生命周期。 */
    private fun startUserDaemon(
        id: String,
        token: String,
        command: String,
        cwd: String,
        environment: TerminalEnvironment,
        terminalProfileId: String?,
        rootfsPath: String?,
        resolvedProfile: ResolvedTerminalProfile?,
    ): DaemonStartResult {
        val workspace = if (environment.isLinux || daemonDir == DEFAULT_DAEMON_DIR) TerminalRuntime.userWorkspacePath else File(daemonDir).parent!!
        val hostDir = if (environment.isLinux || daemonDir == DEFAULT_DAEMON_DIR) File(workspace, "daemon") else File(daemonDir)
        if (!hostDir.mkdirs() && !hostDir.isDirectory) return DaemonStartResult.Failed("WORKSPACE_UNAVAILABLE", "工作目录不可访问")
        val pidFile = File(hostDir, "$id.pid")
        val logFile = File(hostDir, "$id.log")
        val commandBody = "exec sh -c ${shellQuote(command)}"
        val environmentCommand = "cd ${shellQuote(cwd)} && $commandBody"
        val rootfs = rootfsPath
        if (environment.isLinux && !LinuxEnvironmentPaths.rootfsReady(rootfs)) {
            return DaemonStartResult.Failed("LINUX_ENVIRONMENT_NOT_READY", "Linux 环境尚未安装")
        }
        if (environment.isLinux && LinuxEnvironmentPaths.backendOf(rootfs) == LinuxExecutionBackend.PROOT &&
            !ProotCommandBuilder.available()
        ) return DaemonStartResult.Failed("PROOT_UNAVAILABLE", "当前设备没有可用的免 Root Linux 运行组件")
        val legacyPayload = if (environment.isLinux) {
            ProotCommandBuilder.payload(
                requireNotNull(rootfs),
                environmentCommand,
                linuxSharedMountsProvider(),
                workspace = workspace,
            )
        } else environmentCommand
        val lease = "daemon:$id"
        val stopped = java.util.concurrent.atomic.AtomicBoolean(false)
        val launchLock = Any()
        // 停止先标记意图，再等启动临界区结束；记录建立前的停止不会被丢弃。
        return synchronized(launchLock) {
            if (!acquireUserLease(lease) {
                    stopped.set(true)
                    synchronized(launchLock) { stop(id) }
                }) return@synchronized DaemonStartResult.Failed("BACKGROUND_START_NOT_ALLOWED", "请返回 Eta 后重新启动后台任务")
            if (stopped.get()) {
                releaseUserLease(lease)
                return@synchronized DaemonStartResult.Failed("TASK_CANCELLED", "后台任务已取消")
            }
            val process = try {
                val hostLaunch: (String) -> Process = { payload ->
                    val hostScript = "printf '%s\\n' \"${'$'}${'$'}\" > ${shellQuote(pidFile.absolutePath)}; $payload"
                    val hostLauncher = "if command -v setsid >/dev/null 2>&1; then exec setsid -w sh -c ${shellQuote(hostScript)}; else exec sh -c ${shellQuote(hostScript)}; fi"
                    ProcessBuilder("sh", "-c", hostLauncher).apply {
                        environment()[ETA_PROCESS_OWNER_ENV] = token
                        if (environment == TerminalEnvironment.ANDROID) environment()["HOME"] = workspace
                        redirectInput(File("/dev/null"))
                        redirectOutput(logFile)
                        redirectErrorStream(true)
                    }.start()
                }
                if (resolvedProfile != null) {
                    EtaKernel.withTerminalProfilePayload(
                        resolvedProfile.binding,
                        ExecutionShellRequest(
                            environmentId = resolvedProfile.executionEnvironmentId,
                            identity = ExecutionIdentity.USER.wireName,
                            command = environmentCommand,
                            rootfsPath = rootfs,
                            sharedMounts = linuxSharedMountsProvider().map { ExecutionSharedMount(it.name, it.sourcePath) },
                            interactivePty = false,
                            termType = "dumb",
                        ),
                        hostLaunch,
                    )
                } else if (environment == TerminalEnvironment.ANDROID) {
                    EtaKernel.withExecutionShellPayload(
                        ExecutionShellRequest(
                            environmentId = ExecutionEnvironmentIds.ANDROID,
                            identity = ExecutionIdentity.USER.wireName,
                            command = environmentCommand,
                            rootfsPath = null,
                            sharedMounts = emptyList(),
                            interactivePty = false,
                            termType = "dumb",
                        ),
                        hostLaunch,
                    )
                } else {
                    hostLaunch(legacyPayload)
                }
            } catch (_: Exception) {
                releaseUserLease(lease)
                return@synchronized DaemonStartResult.Failed("PROCESS_START_FAILED", "无法启动后台任务")
            }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (pidFile.length() == 0L && process.isAlive && System.nanoTime() < deadline) Thread.sleep(10)
            val pid = if (pidFile.isFile) pidFile.readText().trim().toLongOrNull() else null
            if (pid == null || pid <= 1) {
                process.destroyForcibly()
                releaseUserLease(lease)
                return@synchronized DaemonStartResult.Failed("PROCESS_START_FAILED", "后台任务未完成启动")
            }
            val task = DetachedTask(
                id = id,
                pid = pid,
                token = token,
                command = command,
                cwd = cwd,
                identity = ExecutionIdentity.USER,
                environment = environment,
                logPath = if (environment.isLinux) "$LINUX_DAEMON_DIR/$id.log" else logFile.absolutePath,
                startedAt = System.currentTimeMillis(),
                backend = if (environment.isLinux) LinuxExecutionBackend.PROOT else LinuxExecutionBackend.CHROOT,
                hostWorkspace = workspace,
                terminalProfileId = terminalProfileId,
                terminalProfileOwnerId = resolvedProfile?.ownerId,
                terminalProfileGeneration = resolvedProfile?.binding?.profileGeneration,
            )
            if (resolvedProfile != null && !isProfileTaskActive(task)) {
                if (stopTaskProcess(task)) {
                    process.destroyForcibly()
                    releaseUserLease(lease)
                    return@synchronized DaemonStartResult.Failed("TERMINAL_PROFILE_UNAVAILABLE", "所选终端环境已不可用")
                }
                USER_WAITERS.add(id)
                val recorded = synchronized(RECORDS_LOCK) { saveTasksLocked(loadTasksLocked() + task) }
                thread(name = "eta-daemon-wait", isDaemon = true) {
                    try { process.waitFor() } finally {
                        USER_WAITERS.remove(id)
                        releaseUserLease(lease)
                    }
                }
                val message = if (recorded) {
                    "所选终端环境已不可用，后台任务无法自动停止，请使用 task_id=$id 手动停止"
                } else {
                    "所选终端环境已不可用，后台任务无法自动停止且任务记录保存失败"
                }
                return@synchronized DaemonStartResult.Failed("TERMINAL_PROFILE_UNAVAILABLE", message)
            }
            USER_WAITERS.add(id)
            if (!synchronized(RECORDS_LOCK) { saveTasksLocked(loadTasksLocked() + task) }) {
                USER_WAITERS.remove(id)
                stopTaskProcess(task)
                process.destroyForcibly()
                releaseUserLease(lease)
                return@synchronized DaemonStartResult.Failed("RECORDS_WRITE_FAILED", "无法保存后台任务，请检查内部存储")
            }
            if (!attachProfileTaskLease(task, resolvedProfile?.binding)) {
                thread(name = "eta-daemon-wait", isDaemon = true) {
                    try { process.waitFor() } finally {
                        USER_WAITERS.remove(id)
                        releaseUserLease(lease)
                    }
                }
                return@synchronized DaemonStartResult.Failed(
                    "TERMINAL_PROFILE_UNAVAILABLE",
                    "所选终端环境已不可用；后台任务无法自动停止，请使用 task_id=$id 手动停止",
                )
            }
            thread(name = "eta-daemon-wait", isDaemon = true) {
                try {
                    process.waitFor()
                    completeDaemon(id, "process exited")
                } finally {
                    USER_WAITERS.remove(id)
                    releaseProfileTaskLease(id)
                    releaseUserLease(lease)
                }
            }
            if (stopped.get()) {
                stop(id)
                DaemonStartResult.Failed("TASK_CANCELLED", "后台任务已取消")
            } else DaemonStartResult.Started(task)
        }
    }

    /** App 进程重建后只认领已确认归属的普通任务，避免后台 tracer 失去通知和停止入口。 */
    private fun adoptUserTask(task: DetachedTask): Boolean {
        if (!USER_WAITERS.add(task.id)) return true
        val lease = "daemon:${task.id}"
        val stopped = java.util.concurrent.atomic.AtomicBoolean(false)
        if (!acquireUserLease(lease) { stopped.set(true); stop(task.id) }) {
            USER_WAITERS.remove(task.id)
            return !stop(task.id)
        }
        thread(name = "eta-daemon-adopt", isDaemon = true) {
            try {
                var unconfirmed = 0
                while (!stopped.get()) {
                    val result = runOneShotShell(
                        processSupervisor = oneShotSupervisor, identity = ExecutionIdentity.USER,
                        command = aliveCheckFunction() + "\nif eta_alive ${task.pid} ${shellQuote(ownerProof(task))}; then echo alive; else echo exited; fi",
                        timeoutSeconds = 5,
                    )
                    val output = result.output.decodeToString().trim()
                    val poll = nextAdoptPoll(
                        exitCode = result.exitCode, output = output, previousUnconfirmedReads = unconfirmed,
                        fastMs = ADOPT_FAST_POLL_MS, slowMs = ADOPT_SLOW_POLL_MS, backoffAfterReads = ADOPT_BACKOFF_AFTER_READS,
                    )
                    if (poll.stopWatching) break
                    if (poll.explainBackoff) {
                        logger.warn(
                            "Daemon adopt outcome=unconfirmed task=${task.id} exit=${result.exitCode} " +
                                "output=${output.take(80)} interval_ms=$ADOPT_SLOW_POLL_MS"
                        )
                    }
                    unconfirmed = poll.unconfirmedReads
                    Thread.sleep(poll.intervalMs)
                }
            } finally {
                USER_WAITERS.remove(task.id)
                releaseUserLease(lease)
            }
        }
        return !stopped.get()
    }

    /**
     * 裸启动器：不经过 [ShellProcessSupervisor] 的托管壳（壳的 wait 与退出清理正是守护任务要逃离的回收语义），
     * 只做启动、输出收集与超时防御。Linux 环境仍复用同一套 unshare + chroot 包装。
     */
    private fun launchRaw(
        identity: ExecutionIdentity,
        environment: TerminalEnvironment,
        script: String,
        timeoutSeconds: Long,
        terminalProfileId: String? = null,
        terminalProfileBinding: TerminalProfileBinding? = null,
        rootfsPath: String? = null,
    ): OneShotShellResult {
        val rootfs = if (environment.isLinux) rootfsPath else null
        if (environment.isLinux && rootfs == null) {
            return OneShotShellResult(-1, ByteArray(0), "Linux rootfs 未配置".toByteArray())
        }
        val request = ExecutionShellRequest(
            environmentId = terminalProfileBinding?.executionEnvironment?.id ?: environment.wireName,
            identity = identity.wireName,
            command = script,
            rootfsPath = rootfs,
            sharedMounts = linuxSharedMountsProvider().map { ExecutionSharedMount(it.name, it.sourcePath) },
            interactivePty = false,
            termType = "dumb",
        )
        val launch: (String) -> Process = { payload ->
            val builder = if (identity == ExecutionIdentity.ROOT) {
                ProcessBuilder(RootAccess.suBinary, "-c", payload)
            } else {
                ProcessBuilder("sh", "-c", payload)
            }
            builder.redirectErrorStream(true).start()
        }
        val process = runCatching {
            if (terminalProfileBinding != null) {
                EtaKernel.withTerminalProfilePayload(terminalProfileBinding, request, launch)
            } else if (terminalProfileId != null) {
                EtaKernel.withTerminalProfilePayload(terminalProfileId, request, launch)
            } else {
                EtaKernel.withExecutionShellPayload(request, launch)
            }
        }.getOrElse {
            return OneShotShellResult(-1, ByteArray(0), (it.message ?: "无法启动进程").toByteArray())
        }
        // 一次性命令不往 stdin 写：不当场交回，父进程这一端的 fd 就一直挂到 GC。
        runCatching { process.outputStream.close() }
        val output = ByteArrayOutputCollector()
        val reader = thread(name = "agent-daemon-launch-reader", isDaemon = true) {
            process.inputStream.use { input -> output.readFrom(input) }
        }
        val finished = runCatching { process.waitFor(timeoutSeconds, TimeUnit.SECONDS) }.getOrDefault(false)
        if (!finished) {
            runCatching { process.destroyForcibly() }
            runCatching { reader.join(500) }
            return OneShotShellResult(-2, output.bytes(), "命令执行超时".toByteArray())
        }
        runCatching { reader.join(500) }
        return OneShotShellResult(process.exitValue(), output.bytes(), ByteArray(0))
    }

    private fun wireDaemonDir(environment: TerminalEnvironment): String =
        if (environment.isLinux) LINUX_DAEMON_DIR else daemonDir

    /**
     * Linux 任务的 /workspace 是宿主工作目录的 bind 视图，日志与 pid 文件的物理位置仍在宿主。
     * 读写一律走宿主路径，避免为读日志专门进入 chroot。
     */
    internal fun hostDaemonPath(task: DetachedTask, wirePath: String): String =
        if (task.environment.isLinux && wirePath.startsWith(LINUX_DAEMON_DIR)) {
            (task.hostWorkspace?.let { "$it/daemon" } ?: DEFAULT_DAEMON_DIR) + wirePath.removePrefix(LINUX_DAEMON_DIR)
        } else {
            wirePath
        }

    private fun rootfsPath(environment: TerminalEnvironment, profileId: String? = null): String? =
        resolveTerminalRootfsPath(environment, profileId, linuxRootfsPathProvider, linuxRootfsPath)

    private fun pruneExitedRecords(statuses: List<DetachedTaskStatus>) {
        val excess = statuses.size - MAX_RETAINED_RECORDS
        if (excess <= 0) return
        val victims = statuses
            .filter { !it.running && (!it.task.commandTask || it.task.completionNotified) }
            .sortedBy { it.task.startedAt }
            .take(excess)
        if (victims.isEmpty()) return
        victims.groupBy { it.task.identity }.forEach { (identity, group) ->
            val removeScript = group.joinToString("\n") {
                "rm -f ${shellQuote(hostDaemonPath(it.task, it.task.logPath))} " +
                    shellQuote(hostDaemonPath(it.task, it.task.logPath.removeSuffix(".log") + ".pid")) + " " +
                    shellQuote(hostDaemonPath(it.task, it.task.logPath.removeSuffix(".log") + ".exit"))
            }
            runOneShotShell(
                processSupervisor = oneShotSupervisor,
                identity = identity,
                command = removeScript,
                timeoutSeconds = 10,
            )
        }
        val victimIds = victims.mapTo(mutableSetOf()) { it.task.id }
        val recordsRemoved = synchronized(RECORDS_LOCK) {
            saveTasksLocked(loadTasksLocked().filterNot { it.id in victimIds })
        }
        if (recordsRemoved) victimIds.forEach(::releaseProfileTaskLease)
    }

    private fun loadTasksLocked(): MutableList<DetachedTask> {
        if (!recordsFile.exists()) return mutableListOf()
        return runCatching { JSONArray(recordsFile.readText()) }
            .getOrElse {
                logger.warn("Agent terminal daemon records corrupted, resetting")
                return mutableListOf()
            }
            .let { array ->
                (0 until array.length()).mapNotNullTo(mutableListOf()) { index ->
                    runCatching { array.getJSONObject(index).toDetachedTask() }
                        .onFailure { logger.warn("Agent terminal daemon record unavailable index=$index") }
                        .getOrNull()
                }
            }
    }

    private fun readUnsupportedTaskRecordsLocked(): List<Any> {
        if (!recordsFile.exists()) return emptyList()
        val records = runCatching { JSONArray(recordsFile.readText()) }.getOrNull() ?: return emptyList()
        return (0 until records.length()).mapNotNull { index ->
            val record = records.get(index)
            val task = runCatching { (record as? org.json.JSONObject)?.toDetachedTask() }.getOrNull()
            if (task == null) record else null
        }
    }

    private fun saveTasksLocked(tasks: List<DetachedTask>): Boolean =
        runCatching {
            recordsFile.parentFile?.mkdirs()
            val array = JSONArray()
            tasks.forEach { array.put(it.toRecordJson()) }
            readUnsupportedTaskRecordsLocked().forEach { array.put(it) }
            val tmp = File(recordsFile.parentFile, recordsFile.name + ".tmp")
            tmp.writeText(array.toString())
            if (!tmp.renameTo(recordsFile)) {
                recordsFile.writeText(array.toString())
            }
            true
        }.getOrElse {
            logger.warn("Agent terminal daemon records save failed")
            false
        }

}
