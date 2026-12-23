package io.github.mangi.eta.agent.terminal

import io.github.mangi.eta.core.AgentLogger
import io.github.mangi.eta.agent.adb.AdbAccess
import io.github.mangi.eta.agent.tool.requiredText
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import org.json.JSONArray
import org.json.JSONObject
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.terminal.files.FileToolDispatcher
import io.github.mangi.eta.agent.terminal.files.FileToolException
import io.github.mangi.eta.agent.terminal.files.LocalFileToolBackend
import io.github.mangi.eta.agent.terminal.files.ShellFileToolBackend
import io.github.mangi.eta.agent.terminal.linux.LinuxEnvironmentPaths
import io.github.mangi.eta.agent.terminal.linux.SharedFolderMount
import io.github.mangi.eta.agent.terminal.files.FileToolBackend
import io.github.mangi.eta.plugin.EtaKernel
import io.github.mangi.eta.plugin.TerminalProfileBinding
import io.github.mangi.eta.plugin.EtapExecutionBackendRequest
import io.github.mangi.eta.plugin.EtapExecutionBackendResult
import io.github.mangi.eta.plugin.EtapExecutionBackendDeclaration

internal class RootShellTerminalController(
    private val logger: AgentLogger,
    linuxRootfsPath: String? = null,
    private val linuxRootfsPathProvider: ((TerminalEnvironment, String?) -> String?)? = null,
    private val processSupervisor: ShellProcessSupervisor = ShellProcessSupervisor(),
    private val executors: CommandExecutors = CommandExecutors(processSupervisor),
    private val detachedSupervisor: DetachedTaskSupervisor? = null,
    private val backgroundJobs: BackgroundTerminalJobs? = null,
    private val linuxSharedMountsProvider: () -> List<SharedFolderMount> = { emptyList() },
    selectedLinuxEnvironmentProvider: () -> TerminalEnvironment = {
        TerminalEnvironment.ALPINE
    },
    private val rootAvailable: () -> Boolean = { TerminalRuntime.rootAvailable },
    executionContext: TerminalExecutionContext? = null,
    private val executionBackend: (String, EtapExecutionBackendRequest, String?, Long?) -> EtapExecutionBackendResult =
        { backendId, request, ownerId, generation ->
            EtaKernel.executeExecutionBackend(backendId, request, ownerId, generation)
        },
) : AutoCloseable {
    private companion object {
        const val USER_STORAGE = "/storage/emulated/0"
        const val MAX_TIMEOUT_SECONDS = 1800
        const val MAX_OUTPUT_CHARS = 16_000
        const val MAX_COMMAND_OUTPUT_BYTES = 256 * 1024

        /** 一次文件操作的时间预算；文档生成走同一道闸，但按自己的工序放宽。 */
        const val FILE_TOOL_BUDGET_SECONDS = 60
    }

    private val sessions = linkedMapOf<String, TerminalSession>()
    private val cleanupStarted = AtomicBoolean(false)
    val executionContext: TerminalExecutionContext = executionContext ?: run {
        val linuxEnvironment = selectedLinuxEnvironmentProvider()
        TerminalExecutionContext(
            linuxEnvironment = linuxEnvironment,
            linuxRootfsPath = if (linuxRootfsPathProvider != null) {
                linuxRootfsPathProvider(linuxEnvironment, null)
            } else {
                linuxRootfsPath
            },
        )
    }

    fun executeTool(name: String, args: JSONObject): String = when (name) {
        "terminal" -> terminal(args)
        "terminal_job" -> terminalJob(args)
        "terminal_daemon" -> terminalDaemon(args)
        else -> errorJson("UNKNOWN_TOOL", "未知终端工具：$name")
    }

    /**
     * 供不经过命令行工具的流程复用的一次性命令：身份/环境预检、进程树回收、输出上限与 terminal 工具同一份。
     * 预检不通过时返回 [ProgrammaticCommandResult.errorCode]，不抛出。
     */
    fun runProgrammatic(
        identity: String,
        environment: String,
        command: String,
        timeoutSeconds: Long,
        stdin: ByteArray? = null,
        maxOutputBytes: Int = MAX_COMMAND_OUTPUT_BYTES,
    ): ProgrammaticCommandResult {
        val env = try {
            normalizeEnvironment(environment)
        } catch (failure: IllegalArgumentException) {
            return ProgrammaticCommandResult.failure("INVALID_ARGUMENT", failure.message ?: "environment 无效")
        }
        val execIdentity = try {
            identityOf(identity, env)
        } catch (failure: IllegalArgumentException) {
            return ProgrammaticCommandResult.failure("INVALID_ARGUMENT", failure.message ?: "identity 无效")
        }
        preflightFailure(execIdentity, env)?.let { failure ->
            return ProgrammaticCommandResult.failure(failure.code, failure.message)
        }
        val result = runProcess(
            identity = execIdentity,
            command = command,
            timeoutSeconds = timeoutSeconds.coerceIn(1, MAX_TIMEOUT_SECONDS.toLong()),
            stdin = stdin,
            environment = env,
            maxOutputBytes = maxOutputBytes,
        )
        return ProgrammaticCommandResult(
            exitCode = result.exitCode,
            stdout = result.output,
            stderr = result.stderr,
            stdoutTruncated = result.outputTruncated,
            stderrTruncated = result.stderrTruncated,
        )
    }

    private fun terminal(args: JSONObject): String {
        if (args.has("backend_id") && args.opt("backend_id") !is String ||
            args.has("backend_owner_id") && args.opt("backend_owner_id") !is String
        ) return errorJson("INVALID_ARGUMENT", "backend_id/backend_owner_id 必须是字符串")
        val action = args.optString("action", "exec").lowercase()
        if (args.optString("backend_id").isNotBlank() && action != "exec") {
            return errorJson("BACKEND_SELECTION_CONFLICT", "backend_id 仅支持 terminal exec")
        }
        return when (action) {
        "profiles" -> listTerminalProfiles()
        "open" -> openSession(
            identity = args.optString("identity"),
            cwd = args.optString("cwd").ifBlank { null },
            environment = args.optString("environment"),
            terminalProfileId = args.optString("terminal_profile_id").takeIf { it.isNotBlank() },
        )
        "exec" -> execInTerminal(
            command = args.requiredText("command"),
            cwd = args.optString("cwd").ifBlank { null },
            timeoutMs = args.optInt("timeout_ms", 30_000),
            identity = args.optString("identity"),
            environment = args.optString("environment"),
            mergeStderr = args.optBoolean("merge_stderr", false),
            sessionId = args.optString("session_id").ifBlank { null },
            terminalProfileId = args.optString("terminal_profile_id").takeIf { it.isNotBlank() },
            backendId = args.optString("backend_id").takeIf { it.isNotBlank() },
            backendOwnerId = args.optString("backend_owner_id").takeIf { it.isNotBlank() },
            backendGeneration = null,
        )
        "close" -> closeTerminal(args.optString("session_id"))
        "read_output" -> TerminalOutputPager.readJson(
            outputId = args.optString("output_id"),
            stream = args.optString("stream", "stdout"),
            offset = args.optInt("offset", 0).coerceAtLeast(0),
            pageChars = MAX_OUTPUT_CHARS,
            allowedStreams = setOf("stdout", "stderr"),
        )
        else -> errorJson("UNSUPPORTED_TERMINAL_ACTION", "terminal action 仅支持 exec/open/close/read_output/profiles")
        }
    }

    private fun terminalJob(args: JSONObject): String {
        val jobs = backgroundJobs ?: return errorJson("BACKGROUND_UNAVAILABLE", "后台命令宿主不可用")
        return when (args.optString("action").lowercase()) {
            "start" -> {
                if (processSupervisor.isClosing) return errorJson("TERMINAL_CLOSED", "当前运行已结束，不能再启动任务")
                val launcher = detachedSupervisor ?: return errorJson("BACKGROUND_UNAVAILABLE", "后台进程宿主不可用")
                val requestedIdentity = args.optString("identity").takeIf { it.isNotBlank() }?.let {
                    try {
                        ExecutionIdentity.require(it)
                    } catch (failure: IllegalArgumentException) {
                        return errorJson("INVALID_ARGUMENT", failure.message ?: "identity 无效")
                    }
                }
                if (requestedIdentity == ExecutionIdentity.ADB) {
                    return errorJson("ADB_JOB_UNSUPPORTED", "adb 身份暂不支持 terminal_job，请改用 terminal action=exec 并指定 identity=adb")
                }
                requireTerminalProfile(
                    args.optString("terminal_profile_id"),
                    args.optString("environment"),
                )?.let { return it }
                val selection = try {
                    terminalProfileSelection(args.optString("terminal_profile_id"), args.optString("environment"))
                } catch (failure: IllegalArgumentException) {
                    return errorJson("TERMINAL_PROFILE_UNAVAILABLE", failure.message ?: "所选终端环境已不可用")
                }
                val environment = selection.environment
                val identity = requestedIdentity ?: identityForTerminal(args.optString("identity"), environment, selection.profileId)
                environmentPreflight(identity, environment, rootfsPathFor(environment, selection.profileId))?.let { return it }
                val cwd = normalizeCwd(args.optString("cwd").ifBlank { null }, environment, identity)
                val command = args.requiredText("command")
                if (command.isBlank()) return errorJson("INVALID_ARGUMENT", "command 不能为空")
                jobs.start(launcher, command, cwd, identity, environment,
                    args.optString("description", "后台命令"), args.optLong("timeout_ms", 600_000),
                    selection.profileId, selection.profile?.binding)
            }
            "list" -> jobs.list(args.optBoolean("active_only", true))
            "read" -> jobs.read(args.requiredText("job_id"), args.optInt("max_bytes", 16_000), offsetBytesArg(args))
            "wait" -> jobs.waitFor(args.requiredText("job_id"), args.optLong("wait_ms", 30_000)) { processSupervisor.isClosing }
            "stop" -> jobs.stop(args.requiredText("job_id"))
            else -> errorJson("UNSUPPORTED_TERMINAL_ACTION", "terminal_job action 仅支持 start/list/read/wait/stop")
        }
    }

    private fun terminalDaemon(args: JSONObject): String = when (args.optString("action").lowercase()) {
        "start" -> daemonStart(
            command = args.requiredText("command"),
            cwd = args.optString("cwd").ifBlank { null },
            identity = args.optString("identity"),
            environment = args.optString("environment"),
            terminalProfileId = args.optString("terminal_profile_id").takeIf { it.isNotBlank() },
        )
        "list" -> daemonList()
        "logs" -> daemonLogs(args.optString("task_id"), offsetBytesArg(args))
        "stop" -> daemonStop(args.optString("task_id"))
        else -> errorJson("UNSUPPORTED_TERMINAL_ACTION", "terminal_daemon action 仅支持 start/list/logs/stop")
    }

    private fun listTerminalProfiles(): String {
        val profiles = JSONArray()
        EtaKernel.terminalProfileBindings().forEach { binding ->
            if (!binding.profile.supportsBlockTerminal) return@forEach
            val environment = binding.terminalEnvironmentOrNull() ?: return@forEach
            profiles.put(
                JSONObject()
                    .put("id", binding.profile.id)
                    .put("label", binding.profile.label)
                    .put("environment", environment.wireName)
                    .put("supports_block_terminal", binding.profile.supportsBlockTerminal)
                    .put("supports_console", binding.profile.supportsConsole)
                    .put("rootfs_ready", !environment.isLinux || LinuxEnvironmentPaths.rootfsReady(
                        rootfsPathFor(environment, binding.profile.id),
                    )),
            )
        }
        return JSONObject()
            .put("ok", true)
            .put("tool", "terminal")
            .put("action", "profiles")
            .put("profiles", profiles)
            .toString()
    }

    private fun openSession(
        identity: String,
        cwd: String?,
        environment: String,
        terminalProfileId: String?,
    ): String {
        if (identity.isNotBlank() && ExecutionIdentity.require(identity) == ExecutionIdentity.ADB) {
            return errorJson("ADB_SESSION_UNSUPPORTED", "adb 身份不支持 action=open 持久会话，请直接用 action=exec 并指定 identity=adb")
        }
        requireTerminalProfile(terminalProfileId, environment)?.let { return it }
        val selection = try {
            terminalProfileSelection(terminalProfileId.orEmpty(), environment)
        } catch (failure: IllegalArgumentException) {
            return errorJson("TERMINAL_PROFILE_UNAVAILABLE", failure.message ?: "所选终端环境已不可用")
        }
        val normalizedEnvironment = selection.environment
        val selectedProfileId = selection.profileId
        val normalizedIdentity = identityForTerminal(identity, normalizedEnvironment, selectedProfileId)
        if (normalizedIdentity == ExecutionIdentity.ADB && selectedProfileId != null) {
            return errorJson("ADB_PROFILE_UNSUPPORTED", "adb identity 暂不支持 terminal profile")
        }
        // 持久会话靠本地进程的 stdin 管道维持 cd 与环境变量，adb 那条流没有对应实现，只能显式拒绝。
        if (normalizedIdentity == ExecutionIdentity.ADB) {
            return errorJson("ADB_SESSION_UNSUPPORTED", "adb 身份不支持 action=open 持久会话，请直接用 action=exec 并指定 identity=adb")
        }
        val sessionRootfs = rootfsPathFor(normalizedEnvironment, selectedProfileId)
        environmentPreflight(normalizedIdentity, normalizedEnvironment, sessionRootfs)?.let { return it }
        val safeCwd = normalizeCwd(cwd, normalizedEnvironment, normalizedIdentity)
        val id = "term_" + UUID.randomUUID().toString().take(8)
        val process = startSessionProcess(
            normalizedIdentity,
            normalizedEnvironment,
            sessionRootfs,
            selectedProfileId,
            selection.profile?.binding,
        ) ?: return errorJson(
            "PROCESS_START_FAILED",
            "无法启动 ${normalizedEnvironment.wireName}/${normalizedIdentity.wireName} terminal session",
        )
        if (selection.profile != null && !terminalProfileIsActive(
                selectedProfileId,
                normalizedEnvironment,
                supportsConsole = false,
                expectedOwnerId = selection.profile.ownerId,
                expectedGeneration = selection.profile.binding.profileGeneration,
                expectedActivationGeneration = selection.profile.binding.activationGeneration,
            )
        ) {
            processSupervisor.terminateProcessTree(process)
            return errorJson("TERMINAL_PROFILE_UNAVAILABLE", "所选终端环境已不可用")
        }
        // 状态行只走 stdout，页尾窗口只为它开；两条流各自的上限与用户侧终端共用同一个数。
        val stdout = ByteArrayOutputCollector(SessionStatusProtocol.MARKER_TAIL_BYTES)
        val stderr = ByteArrayOutputCollector()
        val session = TerminalSession(
            id = id,
            identity = normalizedIdentity,
            environment = normalizedEnvironment,
            terminalProfileId = selectedProfileId,
            profileOwnerId = selection.profile?.ownerId,
            profileActivationGeneration = selection.profile?.binding?.activationGeneration,
            profileGeneration = selection.profile?.binding?.profileGeneration,
            rootfsPath = sessionRootfs,
            cwd = safeCwd,
            createdAt = System.currentTimeMillis(),
            process = process,
            stdout = stdout,
            stderr = stderr
        )
        session.stdoutThread = thread(name = "agent-terminal-session-stdout-$id", isDaemon = true) {
            process.inputStream.use { input -> stdout.readFrom(input, SESSION_STREAM_MAX_BYTES) }
        }
        session.stderrThread = thread(name = "agent-terminal-session-stderr-$id", isDaemon = true) {
            process.errorStream.use { input -> stderr.readFrom(input, SESSION_STREAM_MAX_BYTES) }
        }
        session.waiterThread = thread(name = "agent-terminal-session-waiter-$id", isDaemon = true) {
            runCatching { process.waitFor() }
            processSupervisor.retireExitedProcess(process)
        }
        if (!processSupervisor.transferActiveProcess(process) {
                synchronized(sessions) { sessions[id] = session }
            }
        ) {
            processSupervisor.terminateProcessTree(process)
            return errorJson("TERMINAL_CLOSED", "terminal controller 已关闭")
        }

        val mkdirDefault = if (safeCwd == androidWorkspace()) "mkdir -p ${shellQuote(safeCwd)} && " else ""
        val probeMarker = TerminalExecutionProbe.marker()
        val setup = "${mkdirDefault}cd ${shellQuote(safeCwd)} && export TERM=dumb NO_COLOR=1 && {\n${TerminalExecutionProbe.script(probeMarker, normalizedEnvironment)}\n}"
        val setupResult = runSessionCommand(session, setup, timeoutMs = 5_000)
        if (setupResult.exitCode != 0 || setupResult.timedOut) {
            closeSession(id)
            return errorJson("SESSION_OPEN_FAILED", setupResult.stderr.ifBlank { "exit=${setupResult.exitCode}" })
        }
        session.cwd = setupResult.cwd ?: safeCwd
        val probe = TerminalExecutionProbe.extract(setupResult.stdout, probeMarker, normalizedIdentity, normalizedEnvironment)
        session.runtime = probe.runtime
        session.runtimeNote = if (probe.incompleteProbe) TerminalExecutionProbe.INCOMPLETE_NOTE else null
        session.stdout.clear()
        session.stderr.clear()
        return JSONObject()
            .put("ok", true)
            .put("tool", "terminal")
            .put("action", "open")
            .put("session_id", id)
            .put("identity", normalizedIdentity.wireName)
            .put("environment", normalizedEnvironment.wireName)
            .put("terminal_profile_id", selectedProfileId)
            .put("cwd", session.cwd)
            .put("runtime", session.runtime ?: JSONObject.NULL)
            .apply { session.runtimeNote?.let { put("runtime_note", it) } }
            .put("status", "open")
            .toString()
    }

    private fun execInTerminal(
        command: String,
        cwd: String?,
        timeoutMs: Int,
        identity: String,
        environment: String,
        mergeStderr: Boolean,
        sessionId: String?,
        terminalProfileId: String?,
        backendId: String? = null,
        backendOwnerId: String? = null,
        backendGeneration: Long? = null,
    ): String {
        val session = sessionId?.takeIf { it.isNotBlank() }?.let { id ->
            synchronized(sessions) { sessions[id] }
                ?: return errorJson("SESSION_NOT_FOUND", "未找到 terminal session：$id")
        }
        if (session != null && terminalProfileId != null && terminalProfileId != session.terminalProfileId) {
            return errorJson("SESSION_PROFILE_MISMATCH", "terminal session 已绑定其他 terminal profile")
        }
        if (backendId != null) {
            if (session != null || terminalProfileId != null) {
                return errorJson("BACKEND_SELECTION_CONFLICT", "backend_id 不能与 session 或 terminal_profile_id 同时使用")
            }
            val selectedEnvironment = try {
                normalizeEnvironment(environment)
            } catch (failure: IllegalArgumentException) {
                return errorJson("INVALID_ARGUMENT", failure.message ?: "environment 无效")
            }
            val relativeCwd = cwd?.takeIf(String::isNotBlank)
            val result = try {
                executionBackend(
                    backendId,
                    EtapExecutionBackendRequest(
                        workspaceId = selectedEnvironment.wireName,
                        relativePath = relativeCwd,
                        command = command,
                    ),
                    backendOwnerId,
                    backendGeneration,
                )
            } catch (failure: IllegalArgumentException) {
                return errorJson("INVALID_ARGUMENT", failure.message ?: "backend request 无效")
            }
            return when (result) {
                is EtapExecutionBackendResult.Success -> result.value
                is EtapExecutionBackendResult.Failure -> errorJson(result.code, result.message)
            }
        }
        if (session != null && !terminalProfileIsActive(
                session.terminalProfileId,
                session.environment,
                supportsConsole = false,
                expectedOwnerId = session.profileOwnerId,
                expectedGeneration = session.profileGeneration,
                expectedActivationGeneration = session.profileActivationGeneration,
            )
        ) {
            closeSession(session.id)
            return errorJson("TERMINAL_PROFILE_UNAVAILABLE", "terminal session 所选环境插件当前不可用")
        }
        val selection = if (session == null) {
            try {
                terminalProfileSelection(terminalProfileId.orEmpty(), environment)
            } catch (failure: IllegalArgumentException) {
                return errorJson("TERMINAL_PROFILE_UNAVAILABLE", failure.message ?: "所选终端环境已不可用")
            }
        } else {
            TerminalProfileSelection(session.environment, session.terminalProfileId?.let(::resolveTerminalProfile))
        }
        val effectiveEnvironment = session?.environment ?: selection.environment
        val selectedProfileId = session?.terminalProfileId ?: selection.profileId
        val effectiveIdentity = session?.identity ?: identityForTerminal(identity, effectiveEnvironment, selectedProfileId)
        if (effectiveIdentity == ExecutionIdentity.ADB && selectedProfileId != null) {
            return errorJson("ADB_PROFILE_UNSUPPORTED", "adb identity 暂不支持 terminal profile")
        }
        val effectiveRootfs = session?.rootfsPath ?: rootfsPathFor(effectiveEnvironment, selectedProfileId)
        environmentPreflight(effectiveIdentity, effectiveEnvironment, effectiveRootfs)?.let { return it }
        if (session != null) {
            return execInSession(
                session = session,
                command = command,
                timeoutMs = timeoutMs,
                mergeStderr = mergeStderr
            )
        }
        return runCommand(
            command = command,
            cwd = cwd,
            timeoutSeconds = ((timeoutMs.coerceIn(1, MAX_TIMEOUT_SECONDS * 1000) + 999) / 1000)
                .coerceIn(1, MAX_TIMEOUT_SECONDS),
            identity = effectiveIdentity,
            environment = effectiveEnvironment,
            mergeStderr = mergeStderr,
            terminalProfileId = selection.profileId,
            terminalProfileBinding = selection.profile?.binding,
        )
    }

    private fun daemonStart(
        command: String,
        cwd: String?,
        identity: String,
        environment: String,
        terminalProfileId: String? = null,
    ): String {
        val supervisor = detachedSupervisor
            ?: return errorJson("DAEMON_UNAVAILABLE", "守护任务宿主不可用")
        val trimmed = command.trim()
        if (trimmed.isBlank()) return errorJson("INVALID_ARGUMENT", "command 不能为空")
        val requestedIdentity = identity.takeIf { it.isNotBlank() }?.let {
            try {
                ExecutionIdentity.require(it)
            } catch (failure: IllegalArgumentException) {
                return errorJson("INVALID_ARGUMENT", failure.message ?: "identity 无效")
            }
        }
        if (requestedIdentity == ExecutionIdentity.ADB) {
            return errorJson("ADB_DAEMON_UNSUPPORTED", "adb 身份暂不支持 terminal_daemon，请改用 terminal action=exec 并指定 identity=adb")
        }
        requireTerminalProfile(terminalProfileId, environment)?.let { return it }
        val selection = try {
            terminalProfileSelection(terminalProfileId.orEmpty(), environment)
        } catch (failure: IllegalArgumentException) {
            return errorJson("TERMINAL_PROFILE_UNAVAILABLE", failure.message ?: "所选终端环境已不可用")
        }
        val normalizedEnvironment = selection.environment
        val normalizedIdentity = identityForTerminal(identity, normalizedEnvironment, selection.profileId)
        // 守护任务的认领靠本地进程与自有目录，adb 侧还没有对应实现。
        if (normalizedIdentity == ExecutionIdentity.ADB) {
            return errorJson("ADB_DAEMON_UNSUPPORTED", "adb 身份暂不支持 terminal_daemon，请改用 terminal action=exec 并指定 identity=adb")
        }
        environmentPreflight(
            normalizedIdentity,
            normalizedEnvironment,
            rootfsPathFor(normalizedEnvironment, selection.profileId),
        )?.let { return it }
        val safeCwd = normalizeCwd(cwd, normalizedEnvironment, normalizedIdentity)
        return when (val result = supervisor.start(
            trimmed,
            safeCwd,
            normalizedIdentity,
            normalizedEnvironment,
            terminalProfileId = selection.profileId,
            terminalProfileBinding = selection.profile?.binding,
        )) {
            is DaemonStartResult.Started -> JSONObject()
                .put("ok", true)
                .put("tool", "terminal_daemon")
                .put("action", "start")
                .put("task_id", result.task.id)
                .put("pid", result.task.pid)
                .put("identity", result.task.identity.wireName)
                .put("environment", result.task.environment.wireName)
                .put("terminal_profile_id", result.task.terminalProfileId)
                .put("cwd", result.task.cwd)
                .toString()
            is DaemonStartResult.Failed -> errorJson(result.code, result.message)
        }
    }

    private fun daemonList(): String {
        val supervisor = detachedSupervisor
            ?: return errorJson("DAEMON_UNAVAILABLE", "守护任务宿主不可用")
        val statuses = supervisor.list().filterNot { it.task.commandTask }
        val tasks = JSONArray()
        statuses.forEach { status ->
            tasks.put(
                JSONObject()
                    .put("task_id", status.task.id)
                    .put("pid", status.task.pid)
                    .put("running", status.running)
                    .put("liveness", status.liveness.wireName)
                    .apply { status.liveness.note?.let { put("liveness_note", it) } }
                    .put("command", status.task.command)
                    .put("cwd", status.task.cwd)
                    .put("identity", status.task.identity.wireName)
                    .put("environment", status.task.environment.wireName)
                    .put("terminal_profile_id", status.task.terminalProfileId)
                    .put("started_at", status.task.startedAt)
            )
        }
        return JSONObject()
            .put("ok", true)
            .put("tool", "terminal_daemon")
            .put("action", "list")
            .put("task_count", statuses.size)
            .put("running_count", statuses.count { it.running })
            .put("liveness_unconfirmed_count", statuses.count { !it.liveness.isObserved })
            .put("tasks", tasks)
            .toString()
    }

    private fun daemonLogs(taskId: String, offsetBytes: Int? = null): String {
        val supervisor = detachedSupervisor
            ?: return errorJson("DAEMON_UNAVAILABLE", "守护任务宿主不可用")
        if (taskId.isBlank()) return errorJson("INVALID_ARGUMENT", "task_id 不能为空")
        val result = supervisor.readLogs(taskId, offsetBytes = offsetBytes)
        if (!result.ok) {
            return errorJson(result.code.ifBlank { "LOGS_UNAVAILABLE" }, result.message)
        }
        return TerminalOutputPager.attachBytePage(
            JSONObject()
                .put("ok", true)
                .put("tool", "terminal_daemon")
                .put("action", "logs")
                .put("task_id", taskId)
                .put("log", result.text),
            key = "log",
            window = result.window,
            totalBytes = result.totalBytes,
        ).toString()
    }

    private fun daemonStop(taskId: String): String {
        val supervisor = detachedSupervisor
            ?: return errorJson("DAEMON_UNAVAILABLE", "守护任务宿主不可用")
        if (taskId.isBlank()) return errorJson("INVALID_ARGUMENT", "task_id 不能为空")
        val task = supervisor.findTask(taskId) ?: return errorJson("TASK_NOT_FOUND", "未找到守护任务：$taskId")
        if (task.identity == ExecutionIdentity.ROOT && !rootAvailable()) return errorJson("ROOT_REQUIRED", "Root 授权不可用")
        if (!supervisor.stop(taskId)) {
            return errorJson("DAEMON_STOP_FAILED", "守护任务停止失败，请重试")
        }
        return JSONObject()
            .put("ok", true)
            .put("tool", "terminal_daemon")
            .put("action", "stop")
            .put("task_id", taskId)
            .toString()
    }

    private fun closeTerminal(sessionId: String): String {
        if (sessionId.isBlank()) return errorJson("INVALID_ARGUMENT", "关闭会话需要 session_id")
        if (!closeSession(sessionId)) return errorJson("SESSION_NOT_FOUND", "未找到 terminal session：$sessionId")
        return JSONObject()
            .put("ok", true)
            .put("tool", "terminal")
            .put("action", "close")
            .put("session_id", sessionId)
            .put("closed_session", true)
            .toString()
    }

    override fun close() {
        closeAll()
    }

    /** 取消热路径只封闭新进程接纳；进程树终止和 reader/waiter 回收在后台完成。 */
    fun interruptAll() {
        beginClosing()
        if (cleanupStarted.compareAndSet(false, true)) {
            thread(name = "agent-terminal-cleanup", isDaemon = true) {
                closeAllInternal()
            }
        }
    }

    fun closeAll() {
        beginClosing()
        cleanupStarted.set(true)
        closeAllInternal()
    }

    private fun beginClosing() {
        processSupervisor.beginClosing()
        synchronized(sessions) {
            sessions.values.forEach { session -> session.closed = true }
        }
    }

    private fun closeAllInternal() {
        val sessionIds = synchronized(sessions) { sessions.keys.toList() }
        sessionIds.forEach(::closeSession)

        val remainingProcesses = processSupervisor.takeRemainingProcesses()
        remainingProcesses.forEach { process ->
            processSupervisor.terminateAndReap(process)
            processSupervisor.unregisterProcess(process)
        }
    }

    private fun closeSession(id: String): Boolean {
        val session = synchronized(sessions) { sessions.remove(id) } ?: return false
        session.closed = true
        runCatching { session.process.outputStream.close() }
        processSupervisor.terminateAndReap(session.process)
        runCatching { session.stdoutThread.join(500) }
        runCatching { session.stderrThread.join(500) }
        runCatching { session.waiterThread.join(500) }
        processSupervisor.unregisterProcess(session.process)
        return true
    }

    private fun execInSession(
        session: TerminalSession,
        command: String,
        timeoutMs: Int,
        mergeStderr: Boolean
    ): String {
        val trimmed = command.trim()
        if (trimmed.isBlank()) return errorJson("INVALID_ARGUMENT", "command 不能为空")
        val timeout = timeoutMs.coerceIn(1_000, MAX_TIMEOUT_SECONDS * 1000)
        val result = runSessionCommand(session, trimmed, timeout)
        val outcome = when {
            result.timedOut -> "timed_out"
            result.exitCode == 0 -> "succeeded"
            else -> "failed"
        }
        val logMessage =
            "Agent terminal action=exec outcome=$outcome session=true " +
                "identity=${session.identity.wireName} environment=${session.environment.wireName} " +
                "timeoutMs=$timeout commandChars=${trimmed.length} " +
                "exitCode=${result.exitCode}"
        if (result.exitCode == 0) {
            logger.info(logMessage)
        } else {
            logger.warn(logMessage)
        }
        if (result.cwd != null) session.cwd = result.cwd
        if (result.timedOut) {
            closeSession(session.id)
        }
        val rawStdout = if (mergeStderr && result.stderr.isNotBlank()) {
            result.stdout + "\n[stderr]\n" + result.stderr
        } else {
            result.stdout
        }
        // 超出留档上限被丢掉的那几路点名：分页只给得回留下的部分，读不回来的部分得让模型知道。
        val capped = buildSet {
            if (result.stdoutDroppedBytes) add("stdout")
            if (result.stderrDroppedBytes) add(if (mergeStderr) "stdout" else "stderr")
        }
        return TerminalOutputPager.attach(
            JSONObject()
                .put("ok", result.exitCode == 0)
                .put("tool", "terminal")
                .put("action", "exec")
                .put("session_id", session.id)
                .put("identity", session.identity.wireName)
                .put("environment", session.environment.wireName)
                .put("terminal_profile_id", session.terminalProfileId)
                .put("cwd", session.cwd)
                .put("runtime", session.runtime ?: JSONObject.NULL)
                .apply { session.runtimeNote?.let { put("runtime_note", it) } }
                .put("status", when { result.timedOut -> "timed_out"; session.closed -> "cancelled"; result.exitCode == 0 -> "exited"; else -> "failed" })
                .put("exit_code", result.exitCode)
                .put("timed_out", result.timedOut)
                .put("session_closed", result.timedOut || session.closed),
            streams = if (mergeStderr) {
                mapOf("stdout" to rawStdout)
            } else {
                mapOf("stdout" to rawStdout, "stderr" to result.stderr)
            },
            pageChars = MAX_OUTPUT_CHARS,
            capped = capped,
        ).toString()
    }

    private fun runSessionCommand(
        session: TerminalSession,
        command: String,
        timeoutMs: Int
    ): SessionCommandResult {
        synchronized(session.lock) {
            if (!terminalProfileIsActive(
                    session.terminalProfileId,
                    session.environment,
                    supportsConsole = false,
                    expectedOwnerId = session.profileOwnerId,
                    expectedGeneration = session.profileGeneration,
                    expectedActivationGeneration = session.profileActivationGeneration,
                )
            ) {
                closeSession(session.id)
                return SessionCommandResult(
                    exitCode = -1,
                    stdout = "",
                    stderr = "terminal profile 已不可用",
                    cwd = session.cwd,
                    timedOut = false,
                )
            }
            if (session.closed || !session.process.isAlive) {
                return SessionCommandResult(
                    exitCode = -1,
                    stdout = "",
                    stderr = "terminal session 已关闭",
                    cwd = session.cwd,
                    timedOut = false
                )
            }
            val marker = SessionStatusProtocol.newMarker()
            val stdoutStart = session.stdout.text().length
            val stderrStart = session.stderr.text().length
            // 单逻辑行：命令与状态 printf 同一行喂进 stdin，交互式命令读 stdin 吃不掉状态行。
            val commandBlock = SessionStatusProtocol.commandLine(marker, command) + "\n"
            runCatching {
                session.process.outputStream.write(commandBlock.toByteArray(Charsets.UTF_8))
                session.process.outputStream.flush()
            }.getOrElse {
                session.closed = true
                return SessionCommandResult(
                    exitCode = -1,
                    stdout = session.stdout.text().drop(stdoutStart).trimEnd(),
                    stderr = it.message ?: it.javaClass.simpleName,
                    cwd = session.cwd,
                    timedOut = false
                )
            }

            val deadline = System.currentTimeMillis() + timeoutMs.coerceIn(1_000, MAX_TIMEOUT_SECONDS * 1000)
            while (System.currentTimeMillis() < deadline) {
                val stdoutDelta = session.stdout.text().drop(stdoutStart)
                if (session.closed || !session.process.isAlive) {
                    return SessionCommandResult(
                        exitCode = -1,
                        stdout = stdoutDelta.trimEnd(),
                        stderr = session.stderr.text().drop(stderrStart).ifBlank { "terminal session 已关闭" }.trimEnd(),
                        cwd = session.cwd,
                        timedOut = false
                    )
                }
                // 页首被上限削掉时状态行只剩页尾窗口里有一份，两处都要找。
                val status = SessionStatusProtocol.findStatusLine(stdoutDelta, marker)
                    ?: SessionStatusProtocol.findStatusLine(session.stdout.tailText(), marker)
                if (status != null) {
                    val exitCode = status.exitCode
                    val cwd = status.cwd ?: session.cwd
                    val cleanedStdout = stdoutDelta
                        .lineSequence()
                        .filterNot { SessionStatusProtocol.isStatusLine(it, marker) }
                        .joinToString("\n")
                        .trimEnd()
                    val stderrDelta = session.stderr.text().drop(stderrStart).trimEnd()
                    val result = SessionCommandResult(
                        exitCode = exitCode,
                        stdout = cleanedStdout,
                        stderr = stderrDelta,
                        cwd = cwd,
                        timedOut = false,
                        // clear() 会把截断旗子一起清零，所以先按这一条命令的账取出来。
                        stdoutDroppedBytes = session.stdout.isTruncated(),
                        stderrDroppedBytes = session.stderr.isTruncated(),
                    )
                    session.stdout.clear()
                    session.stderr.clear()
                    return result
                }
                Thread.sleep(50)
            }

            session.closed = true
            processSupervisor.terminateProcessTree(session.process)
            return SessionCommandResult(
                exitCode = -2,
                stdout = session.stdout.text().drop(stdoutStart).trimEnd(),
                stderr = session.stderr.text().drop(stderrStart).ifBlank { "命令执行超时" }.trimEnd(),
                cwd = session.cwd,
                timedOut = true,
                stdoutDroppedBytes = session.stdout.isTruncated(),
                stderrDroppedBytes = session.stderr.isTruncated(),
            )
        }
    }

    private fun runCommand(
        command: String,
        cwd: String?,
        timeoutSeconds: Int,
        identity: ExecutionIdentity,
        environment: TerminalEnvironment,
        mergeStderr: Boolean,
        terminalProfileId: String?,
        terminalProfileBinding: TerminalProfileBinding? = null,
    ): String {
        val trimmed = command.trim()
        if (trimmed.isBlank()) return errorJson("INVALID_ARGUMENT", "command 不能为空")
        if (identity == ExecutionIdentity.ADB && terminalProfileId != null) {
            return errorJson("ADB_PROFILE_UNSUPPORTED", "adb identity 暂不支持 terminal profile")
        }
        val rootfsPath = rootfsPathFor(environment, terminalProfileId)
        environmentPreflight(identity, environment, rootfsPath)?.let { return it }
        val safeCwd = normalizeCwd(cwd, environment, identity)
        val timeout = timeoutSeconds.coerceIn(1, MAX_TIMEOUT_SECONDS)
        // 默认工作区由各身份自己创建：adb 建出来的目录属主是 shell，不能提前用 App 身份 mkdir。
        val setup = if (safeCwd == androidWorkspace() || safeCwd == TerminalRuntime.ADB_WORKSPACE_PATH) {
            "mkdir -p ${shellQuote(safeCwd)} && "
        } else ""
        val probeMarker = TerminalExecutionProbe.marker()
        val fullCommand = "${setup}cd ${shellQuote(safeCwd)} && export TERM=dumb NO_COLOR=1 && {\n${TerminalExecutionProbe.script(probeMarker, environment)}\n$trimmed\n}"
        val result = runText(
            identity = identity,
            command = fullCommand,
            timeoutSeconds = timeout.toLong(),
            environment = environment,
            rootfsPath = rootfsPath,
            terminalProfileId = terminalProfileId,
            terminalProfileBinding = terminalProfileBinding,
        )
        val outcome = when (result.exitCode) {
            0 -> "succeeded"
            -2 -> "timed_out"
            else -> "failed"
        }
        val logMessage =
            "Agent terminal action=exec outcome=$outcome identity=${identity.wireName} " +
                "environment=${environment.wireName} " +
                "timeoutSeconds=$timeout commandChars=${trimmed.length} exitCode=${result.exitCode}"
        if (result.exitCode == 0) {
            logger.info(logMessage)
        } else {
            logger.warn(logMessage)
        }
        val observation = TerminalExecutionProbe.extract(result.output, probeMarker, identity, environment)
        val rawStdout = if (mergeStderr && result.stderr.isNotBlank()) {
            observation.text + "\n[stderr]\n" + result.stderr
        } else {
            observation.text
        }
        return TerminalOutputPager.attach(
            JSONObject()
                .put("ok", result.exitCode == 0)
                .put("tool", "terminal")
                .put("action", "exec")
                .put("identity", identity.wireName)
                .put("environment", environment.wireName)
                .put("terminal_profile_id", terminalProfileId)
                .put("cwd", safeCwd)
                .put("runtime", observation.runtime ?: JSONObject.NULL)
                .apply { if (observation.incompleteProbe) put("runtime_note", TerminalExecutionProbe.INCOMPLETE_NOTE) }
                .put("status", when { processSupervisor.isClosing -> "cancelled"; result.exitCode == -2 -> "timed_out"; result.exitCode == 0 -> "exited"; else -> "failed" })
                .put("exit_code", result.exitCode)
                .put("timed_out", result.exitCode == -2),
            streams = if (mergeStderr) {
                mapOf("stdout" to rawStdout)
            } else {
                mapOf("stdout" to observation.text, "stderr" to result.stderr)
            },
            pageChars = MAX_OUTPUT_CHARS,
            // 抓取阶段被字节上限削掉的那一段确实没了，分页读不回来——这个区分不许丢。
            capped = buildSet {
                if (result.outputTruncated) add("stdout")
                if (result.stderrTruncated) add(if (mergeStderr) "stdout" else "stderr")
            },
        ).toString()
    }

    internal fun executeHostBackend(
        ownerId: String,
        generation: Long,
        declaration: EtapExecutionBackendDeclaration,
        request: EtapExecutionBackendRequest,
        cancellation: io.github.mangi.eta.plugin.EtapExecutionBackendCancellation =
            io.github.mangi.eta.plugin.EtapExecutionBackendCancellation(),
    ): EtapExecutionBackendResult {
        cancellation.checkActive()
        if (processSupervisor.isClosing) {
            return EtapExecutionBackendResult.Failure("BACKEND_CANCELLED", "文件操作已取消")
        }
        if (request.command != null) {
            return EtapExecutionBackendResult.Failure(
                "BACKEND_COMMAND_UNSUPPORTED",
                "宿主 execution backend 不接受包内命令执行",
            )
        }
        val operation = request.operation ?: return EtapExecutionBackendResult.Failure(
            "BACKEND_OPERATION_REQUIRED",
            "backend request has no file operation",
        )
        val relativePath = request.relativePath ?: return EtapExecutionBackendResult.Failure(
            "BACKEND_PATH_REQUIRED",
            "backend request has no workspace-relative path",
        )
        if (operation !in declaration.fileOperations) {
            return EtapExecutionBackendResult.Failure(
                "BACKEND_OPERATION_DENIED",
                "operation $operation is not declared",
            )
        }
        val tool = when (operation) {
            "stat" -> "stat_file"
            "read" -> "read_file"
            "write" -> "write_file"
            "edit" -> "edit_file"
            "list" -> "list_directory"
            "glob" -> "glob_files"
            "grep" -> "grep_files"
            else -> return EtapExecutionBackendResult.Failure(
                "BACKEND_OPERATION_DENIED",
                "unsupported file operation",
            )
        }
        val arguments = runCatching { JSONObject(request.payload ?: "{}") }.getOrElse {
            return EtapExecutionBackendResult.Failure("BACKEND_INVALID_PAYLOAD", "backend payload must be a JSON object")
        }
        val forbiddenContextFields = setOf("cwd", "identity", "terminal_profile_id", "rootfs", "root")
        if (forbiddenContextFields.any(arguments::has)) {
            return EtapExecutionBackendResult.Failure(
                "BACKEND_CONTEXT_OVERRIDE_DENIED",
                "backend payload cannot select execution identity, profile, or workspace root",
            )
        }
        arguments.apply {
            remove("backend_id")
            remove("backend_owner_id")
            put("environment", request.workspaceId)
            put("identity", defaultIdentity(normalizeEnvironment(request.workspaceId)).wireName)
            request.terminalProfileId?.let { put("terminal_profile_id", it) }
            put("path", relativePath)
            put("cwd", "")
        }
        return try {
            EtapExecutionBackendResult.Success(
                FileToolDispatcher.execute(
                    fileBackend(arguments, ensureCurrent = {
                        cancellation.checkActive()
                        if (processSupervisor.isClosing) throw InterruptedException("cancelled")
                        if (request.terminalProfileId != null && !terminalProfileIsActive(
                                request.terminalProfileId,
                                normalizeEnvironment(request.workspaceId),
                                supportsConsole = false,
                            )
                        ) throw FileToolException("TERMINAL_PROFILE_UNAVAILABLE", "所选终端环境已不可用")
                    }),
                    tool,
                    arguments,
                ),
            )
        } catch (failure: FileToolException) {
            EtapExecutionBackendResult.Failure(failure.code, failure.message ?: "文件操作失败")
        } catch (_: IllegalArgumentException) {
            EtapExecutionBackendResult.Failure("BACKEND_INVALID_ARGUMENT", "文件环境、路径或参数无效")
        } catch (failure: org.json.JSONException) {
            EtapExecutionBackendResult.Failure("BACKEND_INVALID_ARGUMENT", failure.message ?: "文件参数无效")
        } catch (_: InterruptedException) {
            EtapExecutionBackendResult.Failure("BACKEND_CANCELLED", "文件操作已取消")
        } catch (_: java.io.IOException) {
            EtapExecutionBackendResult.Failure("BACKEND_FILE_IO_ERROR", "文件环境不可访问")
        }
    }

    fun fileTool(
        name: String,
        args: JSONObject,
        ensureCurrent: () -> Unit = {},
        backendOwnerId: String? = null,
        backendGeneration: Long? = null,
    ): String = fileToolResult(name, args, ensureCurrent, backendOwnerId, backendGeneration).content

    fun fileToolResult(
        name: String,
        args: JSONObject,
        ensureCurrent: () -> Unit = {},
        backendOwnerId: String? = null,
        backendGeneration: Long? = null,
    ): AgentModelClient.ToolResult {
        fun failure(code: String, message: String) = AgentModelClient.ToolResult(errorJson(code, message))
        if (processSupervisor.isClosing) return failure("CANCELLED", "文件操作已取消")
        ensureCurrent()
        if (args.has("backend_id") && args.opt("backend_id") !is String ||
            args.has("backend_owner_id") && args.opt("backend_owner_id") !is String
        ) return failure("INVALID_ARGUMENT", "backend_id/backend_owner_id 必须是字符串")
        val backendId = args.optString("backend_id").takeIf { it.isNotBlank() }
        if (backendId == null && args.optString("backend_owner_id").isNotBlank()) {
            return failure("BACKEND_NOT_SELECTED", "backend_owner_id requires backend_id")
        }
        if (backendId != null) {
            val rawEnvironment = args.optString("environment", "android").ifBlank { "android" }
            val selectedEnvironment = try {
                normalizeEnvironment(rawEnvironment)
            } catch (failure: IllegalArgumentException) {
                return failure("INVALID_ARGUMENT", failure.message ?: "environment 无效")
            }
            val profileId = (args.opt("terminal_profile_id") as? String)?.takeIf(String::isNotBlank)
            if (args.has("terminal_profile_id") && profileId == null) {
                return failure("TERMINAL_PROFILE_UNAVAILABLE", "terminal_profile_id 必须是有效字符串")
            }
            if (selectedEnvironment.isLinux && profileId == null) {
                return failure("TERMINAL_PROFILE_REQUIRED", "backend 请求必须绑定活动 Linux profile")
            }
            if (profileId != null && !terminalProfileIsActive(profileId, selectedEnvironment, supportsConsole = false)) {
                return failure("TERMINAL_PROFILE_UNAVAILABLE", "所选 backend profile 当前不可用")
            }
            val operation = when (name) {
                "stat_file" -> "stat"
                "read_file" -> "read"
                "write_file" -> "write"
                "edit_file" -> "edit"
                "list_directory" -> "list"
                "glob_files" -> "glob"
                "grep_files" -> "grep"
                else -> return failure("BACKEND_OPERATION_DENIED", "unsupported file operation")
            }
            val path = args.optString("path").takeIf { it.isNotBlank() }
                ?: if (operation in setOf("glob", "grep")) "." else null
            val request = try {
                EtapExecutionBackendRequest(
                    workspaceId = selectedEnvironment.wireName,
                    terminalProfileId = profileId,
                    relativePath = path,
                    operation = operation,
                    payload = JSONObject(args.toString()).apply {
                        remove("backend_id")
                        remove("backend_owner_id")
                        remove("cwd")
                        remove("identity")
                        remove("terminal_profile_id")
                        remove("rootfs")
                        remove("root")
                    }.toString(),
                )
            } catch (failure: IllegalArgumentException) {
                return failure("INVALID_ARGUMENT", failure.message ?: "backend request 无效")
            }
            ensureCurrent()
            return when (val result = executionBackend(
                backendId,
                request,
                backendOwnerId ?: args.optString("backend_owner_id").takeIf { it.isNotBlank() },
                backendGeneration,
            )) {
                is EtapExecutionBackendResult.Success -> {
                    ensureCurrent()
                    AgentModelClient.ToolResult(result.value)
                }
                is EtapExecutionBackendResult.Failure -> failure(result.code, result.message)
            }
        }
        // Keep unsupported document references deterministic even when this host cannot resolve
        // an Android/Linux default cwd (for example, Windows unit-test hosts).
        if (args.optString("path").contains("://")) {
            return failure(
                "UNSUPPORTED_FILE_REFERENCE",
                "请使用已授权的文件系统路径；文档 URI 需先导入，导入路径对应副本",
            )
        }
        return try {
            val backend = fileBackend(args, ensureCurrent = ensureCurrent)
            val detailed = FileToolDispatcher.executeDetailed(backend, name, args).also { backend.checkActive() }
            AgentModelClient.ToolResult(
                content = detailed.content,
                command = detailed.activityPayload?.encodeForWire(),
            )
        } catch (failure: FileToolException) {
            failure(failure.code, failure.message ?: "文件操作失败")
        } catch (_: IllegalArgumentException) {
            failure("INVALID_ARGUMENT", "文件环境、路径或参数无效")
        } catch (failure: org.json.JSONException) {
            failure("INVALID_ARGUMENT", failure.message ?: "文件参数缺失或类型错误")
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            failure("CANCELLED", "文件操作已取消")
        } catch (_: java.io.IOException) {
            failure("FILE_IO_ERROR", "文件环境不可访问")
        }
    }

    /**
     * 按本次参数解析出文件后端：身份、环境、工作目录和一条时间预算都在这里定。
     *
     * 文档生成也要落字节并回读校验，所以这条接缝单独开出来：同一个后端意味着同一套访问边界检查，
     * 而不是两套各自实现的目录规则。
     */
    fun fileBackend(
        args: JSONObject,
        budgetSeconds: Int = FILE_TOOL_BUDGET_SECONDS,
        ensureCurrent: () -> Unit = {},
    ): FileToolBackend {
        val profileId = if (args.has("terminal_profile_id")) {
            (args.opt("terminal_profile_id") as? String)?.takeIf(String::isNotBlank)
                ?: throw FileToolException("INVALID_ARGUMENT", "terminal_profile_id 必须是非空字符串")
        } else null
        val selection = if (profileId == null) {
            TerminalProfileSelection(normalizeEnvironment(args.optString("environment", "android")), null)
        } else {
            try {
                terminalProfileSelection(profileId, args.optString("environment"))
            } catch (failure: IllegalArgumentException) {
                throw FileToolException("TERMINAL_PROFILE_UNAVAILABLE", failure.message.orEmpty())
            }
        }
        val environment = selection.environment
        val binding = selection.profile?.binding
        val rootfsPath = rootfsPathFor(environment, profileId)
        val identity = identityForTerminal(args.optString("identity"), environment, profileId)
        if (binding != null && identity == ExecutionIdentity.ADB) {
            throw FileToolException("ADB_PROFILE_UNSUPPORTED", "adb identity 暂不支持 terminal profile")
        }
        preflightFailure(identity, environment, rootfsPath)?.let { throw FileToolException(it.code, it.message) }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(budgetSeconds.coerceAtLeast(1).toLong())
        fun checkActive() {
            ensureCurrent()
            if (binding != null && !terminalProfileIsActive(
                    profileId, environment, supportsConsole = false,
                    expectedOwnerId = binding.ownerId,
                    expectedGeneration = binding.profileGeneration,
                    expectedActivationGeneration = binding.activationGeneration,
                )
            ) throw FileToolException("TERMINAL_PROFILE_UNAVAILABLE", "所选终端环境已不可用")
            if (processSupervisor.isClosing) throw FileToolException("CANCELLED", "文件操作已取消")
            if (identity == ExecutionIdentity.ROOT && !rootAvailable()) throw FileToolException("ROOT_REQUIRED", "Root 授权已不可用")
            if (identity == ExecutionIdentity.ADB && !AdbAccess.isEnabled) {
                throw FileToolException("ADB_REQUIRED", "adb 执行身份已不可用")
            }
            if (System.nanoTime() >= deadline) throw FileToolException("FILE_TIMEOUT", "文件操作达到时间预算，请缩小范围")
        }
        val cwd = normalizeCwd(args.optString("cwd").takeIf(String::isNotEmpty), environment, identity)
        return if (environment == TerminalEnvironment.ANDROID && identity == ExecutionIdentity.USER) {
            LocalFileToolBackend(
                workspace = File(cwd),
                home = File(executionContext.userWorkspacePath),
                isCancelled = { checkActive(); false },
            )
        } else {
            ShellFileToolBackend(
                environment = if (environment.isLinux) "linux" else "android",
                identity = identity,
                cwd = cwd,
                home = when {
                    environment.isLinux -> "/root"
                    identity == ExecutionIdentity.ADB -> TerminalRuntime.ADB_WORKSPACE_PATH
                    else -> USER_STORAGE
                },
                ensureActive = ::checkActive,
            ) { command, input, outputLimit ->
                checkActive()
                runProcess(
                    identity = identity,
                    command = command,
                    timeoutSeconds = ((deadline - System.nanoTime()) / 1_000_000_000L + 1).coerceIn(1, budgetSeconds.toLong()),
                    stdin = input,
                    environment = environment,
                    rootfsPath = rootfsPath,
                    terminalProfileId = profileId,
                    terminalProfileBinding = binding,
                    maxOutputBytes = outputLimit,
                ).also { checkActive() }
            }
        }
    }

    /** 省略身份沿用本次运行默认；写了但不认识就是参数错误，不猜。 */
    private fun identityOf(raw: String, environment: TerminalEnvironment): ExecutionIdentity =
        if (raw.isBlank()) defaultIdentity(environment) else ExecutionIdentity.require(raw)

    private fun identityForTerminal(
        raw: String,
        environment: TerminalEnvironment,
        terminalProfileId: String?,
    ): ExecutionIdentity {
        if (raw.isNotBlank()) return ExecutionIdentity.require(raw)
        if (terminalProfileId == null || !environment.isLinux) return defaultIdentity(environment)
        val profile = resolveTerminalProfile(terminalProfileId) ?: return defaultIdentity(environment)
        val backend = profile.profile.rootfsBackend?.let {
            if (it == io.github.mangi.eta.plugin.TerminalRootfsBackend.PROOT) LinuxExecutionBackend.PROOT else LinuxExecutionBackend.CHROOT
        } ?: rootfsPathFor(environment, terminalProfileId)?.let(LinuxEnvironmentPaths::backendOf)
            ?: return defaultIdentity(environment)
        return if (backend == LinuxExecutionBackend.PROOT) ExecutionIdentity.USER else ExecutionIdentity.ROOT
    }

    private fun normalizeIdentity(identity: String): ExecutionIdentity = ExecutionIdentity.require(identity)

    private fun requireTerminalProfile(profileId: String?, environment: String): String? {
        if (!profileId.isNullOrBlank()) return null
        val requestedEnvironment = try {
            normalizeEnvironment(environment)
        } catch (failure: IllegalArgumentException) {
            return errorJson("INVALID_ARGUMENT", failure.message ?: "environment 无效")
        }
        return if (requestedEnvironment.isLinux) {
            errorJson("TERMINAL_PROFILE_REQUIRED", "Linux 持久终端会话和后台任务必须指定当前活动的 terminal_profile_id")
        } else {
            null
        }
    }

    private fun terminalProfileSelection(
        profileId: String,
        environment: String,
    ): TerminalProfileSelection {
        if (profileId.isBlank()) {
            return TerminalProfileSelection(
                normalizeEnvironment(environment.ifBlank { TerminalEnvironment.ANDROID.wireName }),
                null,
            )
        }
        val profile = resolveTerminalProfile(profileId)
            ?.takeIf { it.profile.supportsBlockTerminal }
            ?: throw IllegalArgumentException("所选终端环境已不可用")
        if (profile.environment == TerminalEnvironment.CUSTOM_LINUX && profile.profile.rootfsBackend == null) {
            throw IllegalArgumentException("自定义 Linux 环境尚未配置执行后端")
        }
        val requestedEnvironment = environment.takeIf { it.isNotBlank() }
        if (requestedEnvironment != null) {
            val normalized = normalizeEnvironment(requestedEnvironment)
            require(
                if (requestedEnvironment.equals(SELECTED_LINUX_WIRE_NAME, ignoreCase = true)) {
                    profile.environment.isLinux
                } else {
                    normalized == profile.environment
                }
            ) { "terminal profile 与 environment 不匹配" }
        }
        return TerminalProfileSelection(profile.environment, profile)
    }

    private fun normalizeEnvironment(environment: String): TerminalEnvironment =
        when (environment.ifBlank { TerminalEnvironment.ANDROID.wireName }.lowercase()) {
            TerminalEnvironment.ANDROID.wireName -> TerminalEnvironment.ANDROID
            SELECTED_LINUX_WIRE_NAME -> executionContext.linuxEnvironment
            TerminalEnvironment.ALPINE.wireName -> TerminalEnvironment.ALPINE
            TerminalEnvironment.DEBIAN.wireName -> TerminalEnvironment.DEBIAN
            else -> throw IllegalArgumentException("environment 仅支持 android/linux/alpine/debian")
        }

    /**
     * 执行前的硬性判定：不满足就给出可操作的错误，绝不把 adb 或 root 的请求悄悄换成别的身份。
     *
     * Linux 环境只跑在本地进程里，adb 是宿主侧的另一台"机器"，两者不能混为一谈。
     */
    private fun environmentPreflight(
        identity: ExecutionIdentity,
        environment: TerminalEnvironment,
        rootfsPath: String? = rootfsPathFor(environment),
    ): String? = preflightFailure(identity, environment, rootfsPath)?.let { errorJson(it.code, it.message) }

    private fun preflightFailure(
        identity: ExecutionIdentity,
        environment: TerminalEnvironment,
        rootfsPath: String? = rootfsPathFor(environment),
    ): PreflightFailure? = when {
        identity == ExecutionIdentity.ADB && environment.isLinux ->
            PreflightFailure("ADB_ENVIRONMENT_UNSUPPORTED", "adb 执行身份只支持 environment=android")
        identity == ExecutionIdentity.ADB && !AdbAccess.isEnabled ->
            PreflightFailure(
                "ADB_REQUIRED",
                "adb 执行身份未开启，请先在增强能力页打开无线调试执行开关并完成配对",
            )
        environment.isLinux && identity != ExecutionIdentity.ROOT &&
            LinuxEnvironmentPaths.backendOf(rootfsPath) != LinuxExecutionBackend.PROOT ->
            PreflightFailure("LINUX_ENVIRONMENT_REQUIRES_ROOT", "Linux 工具环境仅支持 root identity")
        environment.isLinux && !LinuxEnvironmentPaths.rootfsReady(rootfsPath) ->
            PreflightFailure("LINUX_ENVIRONMENT_NOT_READY", "Linux 工具环境尚未安装，请先在设置中完成环境配置")
        identity == ExecutionIdentity.ROOT && !rootAvailable() -> PreflightFailure("ROOT_REQUIRED", "Root 授权不可用")
        environment.isLinux && LinuxEnvironmentPaths.backendOf(rootfsPath) == LinuxExecutionBackend.PROOT &&
            identity == ExecutionIdentity.ROOT ->
            PreflightFailure("INVALID_IDENTITY", "免 Root Linux 使用普通应用身份，请使用 identity=user")
        else -> null
    }

    private data class PreflightFailure(val code: String, val message: String)

    private fun defaultIdentity(environment: TerminalEnvironment): ExecutionIdentity {
        if (environment.isLinux) return executionContext.identityFor(environment)
        // Keep the controller's injected authorization seam authoritative. The default lambda
        // delegates to live RootAccess in production; tests and embedded hosts can supply their
        // own grant state without a stale global RootAccess snapshot changing the selected identity.
        return when {
            rootAvailable() -> ExecutionIdentity.ROOT
            AdbAccess.isEnabled -> ExecutionIdentity.ADB
            else -> ExecutionIdentity.USER
        }
    }

    private fun androidWorkspace(): String =
        executionContext.androidWorkspacePath

    private fun normalizeCwd(cwd: String?, environment: TerminalEnvironment, identity: ExecutionIdentity): String {
        val defaultCwd = when {
            environment.isLinux -> executionContext.linuxWorkspacePath
            identity == ExecutionIdentity.ADB -> TerminalRuntime.ADB_WORKSPACE_PATH
            else -> androidWorkspace()
        }
        val requested = cwd.orEmpty().ifEmpty { defaultCwd }
        require('\u0000' !in requested && requested.length <= 4096) { "工作目录无效或过长" }
        val environmentPath = when {
            requested == "~" || requested.startsWith("~/") || requested.startsWith("/") || File(requested).isAbsolute -> requested
            else -> "$defaultCwd/$requested"
        }
        return if (environment.isLinux) {
            val value = when { environmentPath == "~" -> "/root"; environmentPath.startsWith("~/") -> "/root/${environmentPath.removePrefix("~/")}"; else -> environmentPath }
            value
        } else if (identity == ExecutionIdentity.USER) {
            val value = when { environmentPath == "~" -> defaultCwd; environmentPath.startsWith("~/") -> "$defaultCwd/${environmentPath.removePrefix("~/")}"; else -> environmentPath }
            File(value).canonicalPath
        } else normalizePath(environmentPath, identity)
    }

    private fun normalizePath(path: String, identity: ExecutionIdentity): String {
        val raw = path
        require(raw.isNotEmpty() && '\u0000' !in raw) { "path 无效" }
        val effective = when {
            raw == "~" -> if (identity == ExecutionIdentity.ADB) TerminalRuntime.ADB_WORKSPACE_PATH else USER_STORAGE
            raw.startsWith("~/") -> (if (identity == ExecutionIdentity.ADB) TerminalRuntime.ADB_WORKSPACE_PATH else USER_STORAGE) + "/" + raw.removePrefix("~/")
            raw.startsWith("/") -> raw
            else -> "${TerminalRuntime.workspace(identity)}/$raw"
        }
        // Root 可见的链接未必对 App UID 可见，交给目标 Shell 按真实命名空间解析。
        return effective
    }

    private fun startSessionProcess(
        identity: ExecutionIdentity,
        environment: TerminalEnvironment,
        rootfsPath: String?,
        terminalProfileId: String?,
        terminalProfileBinding: TerminalProfileBinding? = null,
    ): Process? =
        processSupervisor.startShellProcess(
            identity = identity,
            command = null,
            mergeStderr = false,
            environment = environment,
            linuxRootfsPath = rootfsPath,
            linuxSharedMounts = sharedMountsFor(environment),
            terminalProfileId = terminalProfileId,
            terminalProfileBinding = terminalProfileBinding,
        )

    /** 共享挂载只在 Linux 会话建立时解析；Android 环境不涉及。 */
    private fun sharedMountsFor(environment: TerminalEnvironment): List<SharedFolderMount> =
        if (environment.isLinux) linuxSharedMountsProvider() else emptyList()

    private fun rootfsPathFor(environment: TerminalEnvironment, terminalProfileId: String? = null): String? {
        if (!environment.isLinux) return null
        if (terminalProfileId == null) return executionContext.linuxRootfsPath
        val profile = resolveTerminalProfile(terminalProfileId) ?: return null
        if (!profile.environment.isLinux || profile.environment != environment) return null
        return if (linuxRootfsPathProvider != null) {
            linuxRootfsPathProvider.invoke(environment, terminalProfileId)
        } else {
            val distribution = profile.profile.rootfsKey?.let { key ->
                LinuxDistribution.entries.firstOrNull { it.wireName == key }
            }
            executionContext.linuxRootfsPath.takeIf {
                profile.profile.rootfsBackend == null && distribution?.terminalEnvironment == executionContext.linuxEnvironment
            }
        }
    }

    private fun runText(
        identity: ExecutionIdentity,
        command: String,
        timeoutSeconds: Long,
        environment: TerminalEnvironment,
        rootfsPath: String? = rootfsPathFor(environment),
        terminalProfileId: String? = null,
        terminalProfileBinding: TerminalProfileBinding? = null,
    ): ShellTextResult {
        val result = runProcess(
            identity = identity,
            command = command,
            timeoutSeconds = timeoutSeconds,
            stdin = null,
            environment = environment,
            rootfsPath = rootfsPath,
            terminalProfileId = terminalProfileId,
            terminalProfileBinding = terminalProfileBinding,
            maxOutputBytes = MAX_COMMAND_OUTPUT_BYTES,
        )
        return ShellTextResult(
            exitCode = result.exitCode,
            output = result.output.decodeToString().trimEnd(),
            stderr = result.stderr.decodeToString().trimEnd(),
            outputTruncated = result.outputTruncated,
            stderrTruncated = result.stderrTruncated,
        )
    }

    private fun runProcess(
        identity: ExecutionIdentity,
        command: String,
        timeoutSeconds: Long,
        stdin: ByteArray?,
        environment: TerminalEnvironment,
        rootfsPath: String? = rootfsPathFor(environment),
        terminalProfileId: String? = null,
        terminalProfileBinding: TerminalProfileBinding? = null,
        maxOutputBytes: Int = Int.MAX_VALUE,
    ): OneShotShellResult =
        executors.executor(identity).run(
            CommandRequest(
                command = command,
                timeoutSeconds = timeoutSeconds,
                stdin = stdin,
                environment = environment,
                linuxRootfsPath = rootfsPath,
                linuxSharedMounts = sharedMountsFor(environment),
                maxOutputBytes = maxOutputBytes,
                terminalProfileId = terminalProfileId,
                terminalProfileBinding = terminalProfileBinding,
            ),
        )

    /** 没传偏移就照旧读文件结尾，传了才按绝对偏移走——加分页不许改掉原来的默认行为。 */
    private fun offsetBytesArg(args: JSONObject): Int? =
        if (args.has("offset_bytes")) args.optInt("offset_bytes").coerceAtLeast(0) else null

    private fun errorJson(code: String, message: String): String =
        JSONObject()
            .put("ok", false)
            .put("code", code)
            .put("message", message.take(300))
            .toString()

    private data class ShellTextResult(
        val exitCode: Int,
        val output: String,
        val stderr: String,
        val outputTruncated: Boolean = false,
        val stderrTruncated: Boolean = false,
    )
    private data class SessionCommandResult(
        val exitCode: Int,
        val stdout: String,
        val stderr: String,
        val cwd: String?,
        val timedOut: Boolean,
        /** 这条命令的输出超出留档上限、被丢掉了后续字节——分页续读读不回来，只能重跑并收窄。 */
        val stdoutDroppedBytes: Boolean = false,
        val stderrDroppedBytes: Boolean = false,
    )

    private class TerminalSession(
        val id: String,
        val identity: ExecutionIdentity,
        val environment: TerminalEnvironment,
        val terminalProfileId: String?,
        val profileOwnerId: String?,
        val profileActivationGeneration: Long?,
        val profileGeneration: Long?,
        val rootfsPath: String?,
        var cwd: String,
        val createdAt: Long,
        val process: Process,
        val stdout: ByteArrayOutputCollector,
        val stderr: ByteArrayOutputCollector
    ) {
        val lock = Any()

        var runtime: JSONObject? = null
        var runtimeNote: String? = null

        @Volatile
        var closed: Boolean = false

        lateinit var stdoutThread: Thread
        lateinit var stderrThread: Thread
        lateinit var waiterThread: Thread
    }

}
