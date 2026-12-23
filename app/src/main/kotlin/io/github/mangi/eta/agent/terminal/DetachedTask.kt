package io.github.mangi.eta.agent.terminal

import org.json.JSONObject

/** 一条守护任务记录。pid + token 用于跨 App 重启后的认领，以及停止前防止 PID 复用误杀。 */
internal data class DetachedTask(
    val id: String,
    val pid: Long,
    val token: String,
    val command: String,
    val cwd: String,
    val identity: ExecutionIdentity,
    val environment: TerminalEnvironment,
    val logPath: String,
    val startedAt: Long,
    val backend: LinuxExecutionBackend = LinuxExecutionBackend.CHROOT,
    val hostWorkspace: String? = null,
    val commandTask: Boolean = false,
    val description: String = "",
    val timeoutMs: Long = 0,
    val completedAt: Long? = null,
    val exitCode: Int? = null,
    val endReason: String? = null,
    val completionNotified: Boolean = false,
    val isolatedGroup: Boolean? = null,
    val terminalProfileId: String? = null,
    val terminalProfileOwnerId: String? = null,
    val terminalProfileGeneration: Long? = null,
)

internal data class DetachedTaskStatus(
    val task: DetachedTask,
    val running: Boolean,
    val liveness: LivenessOutcome = LivenessOutcome.NOT_PROBED,
)

/**
 * 存活判定的来源。
 *
 * `running` 一列在探测没跑成时沿用「视为仍在运行」的保守值，所以它本身说不清是观测结果还是默认值；
 * [wireName] 与 [note] 一起给出去，读的人才能区分「确认在跑」和「这次没能探测」。
 */
internal enum class LivenessOutcome(val wireName: String, val note: String?) {
    CONFIRMED_RUNNING("confirmed_running", null),
    CONFIRMED_EXITED("confirmed_exited", null),
    NOT_ADOPTED("not_adopted", "进程存活已确认，但 Eta 未能接管它的生命周期，停止动作可能不生效"),
    ROOT_UNAVAILABLE("not_probed", "Root 授权不可用，该身份下的进程存活未探测"),
    PROBE_FAILED("not_probed", "存活探测命令未返回结果，进程存活未确认"),
    PROFILE_UNAVAILABLE("not_probed", "所选环境插件当前不可用，任务存活未探测"),
    NOT_PROBED("not_probed", "本次未探测进程存活，running 一列取自上次记录"),
    ;

    /** 这一列是不是观测结果：`not_probed` 那几档不是，默认值不能当成实况。 */
    val isObserved: Boolean get() = wireName != "not_probed"
}

/**
 * [alive] 为 null 表示这条任务本次没被探测到结果：Root 身份整组跳过探测，或该身份的探测命令没成功。
 */
internal fun livenessOutcome(
    alive: Boolean?,
    identity: ExecutionIdentity,
    rootAvailable: Boolean,
    probeFailed: Boolean,
): LivenessOutcome = when {
    alive == true -> LivenessOutcome.CONFIRMED_RUNNING
    alive == false -> LivenessOutcome.CONFIRMED_EXITED
    identity == ExecutionIdentity.ROOT && !rootAvailable -> LivenessOutcome.ROOT_UNAVAILABLE
    probeFailed -> LivenessOutcome.PROBE_FAILED
    else -> LivenessOutcome.NOT_PROBED
}

/** 认领后台任务时一次判活读数换算出的下一步。 */
internal data class AdoptPoll(
    val stopWatching: Boolean,
    val unconfirmedReads: Int,
    val intervalMs: Long,
    /** 只在跨过降拍阈值那一次为真：让日志说清降拍原因，而不是每慢拍重复一遍。 */
    val explainBackoff: Boolean,
)

/**
 * App 进程重建后，认领普通后台任务的观察者每轮起一个壳进程问一次「还在不在」。
 *
 * 读数既不是 `alive` 也不是 `exited`（通道断开、`eta_alive` 没进壳、命令超时）时这一轮没有结论。
 * 原来无结论直接进下一轮，等于每 [fastMs] 毫秒起一个壳进程，一直打到 App 进程自己死掉；
 * 这里把无结论时的节拍降到 [slowMs]，但不提前放手——释放租约会留下没人看护的任务，
 * 下次认领会再起一个观察者。
 */
internal fun nextAdoptPoll(
    exitCode: Int,
    output: String,
    previousUnconfirmedReads: Int,
    fastMs: Long,
    slowMs: Long,
    backoffAfterReads: Int,
): AdoptPoll {
    val confirmed = exitCode == 0
    if (confirmed && output == "exited") {
        return AdoptPoll(stopWatching = true, unconfirmedReads = 0, intervalMs = fastMs, explainBackoff = false)
    }
    val unconfirmed = if (confirmed && output == "alive") 0 else previousUnconfirmedReads + 1
    return AdoptPoll(
        stopWatching = false,
        unconfirmedReads = unconfirmed,
        intervalMs = if (unconfirmed >= backoffAfterReads) slowMs else fastMs,
        explainBackoff = unconfirmed == backoffAfterReads,
    )
}

internal sealed interface DaemonStartResult {
    data class Started(val task: DetachedTask) : DaemonStartResult
    data class Failed(val code: String, val message: String) : DaemonStartResult
}

internal data class DaemonLogsResult(
    val ok: Boolean,
    val text: String = "",
    val code: String = "",
    val message: String = "",
    val window: TerminalOutputPager.FileWindow = TerminalOutputPager.FileWindow(0L, false, null),
    val totalBytes: Long = 0L,
)

internal fun DetachedTask.toRecordJson(): JSONObject = JSONObject()
    .put("id", id)
    .put("pid", pid)
    .put("token", token)
    .put("command", command)
    .put("cwd", cwd)
    .put("identity", identity.wireName)
    .put("environment", environment.wireName)
    .put("log_path", logPath)
    .put("started_at", startedAt)
    .put("backend", backend.wireName)
    .put("host_workspace", hostWorkspace ?: JSONObject.NULL)
    .put("command_task", commandTask)
    .put("description", description)
    .put("timeout_ms", timeoutMs)
    .put("completed_at", completedAt ?: JSONObject.NULL)
    .put("exit_code", exitCode ?: JSONObject.NULL)
    .put("end_reason", endReason ?: JSONObject.NULL)
    .put("completion_notified", completionNotified)
    .put("isolated_group", isolatedGroup ?: JSONObject.NULL)
    .put("terminal_profile_id", terminalProfileId ?: JSONObject.NULL)
    .put("terminal_profile_owner_id", terminalProfileOwnerId ?: JSONObject.NULL)
    .put("terminal_profile_generation", terminalProfileGeneration ?: JSONObject.NULL)

private fun JSONObject.terminalEnvironment(): TerminalEnvironment {
    if (!has("environment")) return TerminalEnvironment.ANDROID
    val environmentId = optString("environment")
    return TerminalEnvironment.entries.firstOrNull { it.wireName == environmentId }
        ?: throw IllegalArgumentException("Unsupported terminal environment: $environmentId")
}

internal fun JSONObject.toDetachedTask(): DetachedTask {
    val terminalProfileId = optString("terminal_profile_id")
        .takeIf { it.isNotBlank() && it != "null" }
    val legacyEnvironment = terminalEnvironment()
    val resolvedProfile = terminalProfileId?.let(::resolveTerminalProfile)
    if (resolvedProfile != null && resolvedProfile.environment != legacyEnvironment) {
        throw IllegalArgumentException("Terminal profile does not match its legacy environment")
    }
    val environment = legacyEnvironment
    return DetachedTask(
        id = getString("id"),
        pid = getLong("pid"),
        token = getString("token"),
        command = getString("command"),
        cwd = getString("cwd"),
        identity = ExecutionIdentity.require(getString("identity")),
        environment = environment,
        logPath = getString("log_path"),
        startedAt = getLong("started_at"),
        backend = if (!has("backend")) LinuxExecutionBackend.CHROOT else
            LinuxExecutionBackend.entries.firstOrNull { it.wireName == optString("backend") }
                ?: throw IllegalArgumentException("Unsupported terminal backend: ${optString("backend")}"),
        hostWorkspace = optString("host_workspace").takeIf { it.isNotBlank() && it != "null" },
        commandTask = optBoolean("command_task", false),
        description = optString("description"),
        timeoutMs = optLong("timeout_ms", 0),
        completedAt = if (isNull("completed_at")) null else getLong("completed_at"),
        exitCode = if (isNull("exit_code")) null else getInt("exit_code"),
        endReason = if (isNull("end_reason")) null else getString("end_reason"),
        completionNotified = optBoolean("completion_notified", false),
        isolatedGroup = if (isNull("isolated_group")) null else getBoolean("isolated_group"),
        terminalProfileId = terminalProfileId,
        terminalProfileOwnerId = optString("terminal_profile_owner_id").takeIf { it.isNotBlank() && it != "null" },
        terminalProfileGeneration = if (isNull("terminal_profile_generation")) null else getLong("terminal_profile_generation"),
    )
}

internal fun DetachedTask.matchesTerminalProfile(
    profile: ResolvedTerminalProfile,
    supportsConsole: Boolean = false,
): Boolean {
    if (terminalProfileId != profile.profileId || environment != profile.environment) return false
    if (terminalProfileOwnerId == null || terminalProfileOwnerId != profile.ownerId) return false
    if (terminalProfileGeneration == null || terminalProfileGeneration != profile.binding.profileGeneration) return false
    if (supportsConsole && !profile.profile.supportsConsole) return false
    if (!supportsConsole && !profile.profile.supportsBlockTerminal) return false
    val profileBackend = profile.binding.rootfsBackendOrNull() ?: return true
    return backend == profileBackend
}

internal fun DetachedTask.terminalProfileActive(supportsConsole: Boolean = false): Boolean {
    if (environment.isLinux && when (backend) {
            LinuxExecutionBackend.CHROOT -> identity != ExecutionIdentity.ROOT
            LinuxExecutionBackend.PROOT -> identity != ExecutionIdentity.USER
        }
    ) return false
    if (terminalProfileId == null) return true
    if (terminalProfileOwnerId == null || terminalProfileGeneration == null) return false
    val profile = resolveTerminalProfile(terminalProfileId) ?: return false
    if (profile.ownerId != terminalProfileOwnerId) return false
    if (profile.binding.profileGeneration != terminalProfileGeneration) return false
    return matchesTerminalProfile(profile, supportsConsole)
}

internal val DetachedTask.commandStatus: String get() = when {
    completedAt == null -> "running"
    endReason != null -> endReason
    exitCode == 0 -> "completed"
    else -> "failed"
}
