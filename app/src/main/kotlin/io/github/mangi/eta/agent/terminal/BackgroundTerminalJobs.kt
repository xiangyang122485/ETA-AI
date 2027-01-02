package io.github.mangi.eta.agent.terminal

import io.github.mangi.eta.core.AgentLogger
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import org.json.JSONArray
import org.json.JSONObject
import io.github.mangi.eta.plugin.TerminalProfileBinding

private const val WATCH_QUICK_MS = 1_000L
private const val WATCH_IDLE_MS = 30_000L

/**
 * 下一轮巡检等多久。
 *
 * 读到实况的那一轮，状态随时可能变化，按秒巡检才能及时发完成通知。这一轮一条实况都没读到（该身份整组
 * 没被探测、或探测命令没有返回）时，我们无从知道状态有没有变化，按同一个秒级节拍重发同一条探测只是把
 * 同一次失败摊成每秒一次。
 */
internal fun watchDelayMs(
    statuses: List<DetachedTaskStatus>,
    quickMs: Long = WATCH_QUICK_MS,
    idleMs: Long = WATCH_IDLE_MS,
): Long = if (statuses.any { it.running && it.liveness.isObserved }) quickMs else idleMs

/** App 持有后台命令；Agent run 只提交和查询，结束回复不会释放任务。 */
internal class BackgroundTerminalJobs(
    private val supervisor: DetachedTaskSupervisor,
    private val logger: AgentLogger,
    private val acquireLease: (() -> Unit) -> Boolean = { true },
    private val releaseLease: () -> Unit = {},
    private val onCompleted: (DetachedTask) -> Unit = {},
    private val completionNotificationsEnabled: () -> Boolean = { true },
) : AutoCloseable {
    private val executor = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "eta-background-commands").apply { isDaemon = true }
    }
    private val waitLock = ReentrantLock()
    private val changed = waitLock.newCondition()
    private var monitor: ScheduledFuture<*>? = null
    private var leased = false
    private var closed = false
    private var nextWatchMs = WATCH_QUICK_MS

    @Synchronized
    fun start(
        launcher: DetachedTaskSupervisor,
        command: String,
        cwd: String,
        identity: ExecutionIdentity,
        environment: TerminalEnvironment,
        description: String,
        timeoutMs: Long,
        conversationId: String? = null,
    ): String {
        if (closed) return failure("BACKGROUND_CLOSED", "后台命令宿主已关闭")
        if (!lease()) return failure("BACKGROUND_START_NOT_ALLOWED", "系统未允许启动后台执行，请返回 Eta 后重试")
        val normalizedConversationId = conversationId?.takeIf { it.isNotBlank() }
        return when (val result = launcher.start(command, cwd, identity, environment,
            commandTask = true, description = description, timeoutMs = timeoutMs.coerceAtLeast(0),
            conversationId = normalizedConversationId)) {
            is DaemonStartResult.Failed -> {
                if (monitor == null) release()
                failure(result.code, result.message)
            }
            is DaemonStartResult.Started -> {
                monitor()
                taskJson(result.task)
                    .put("action", "start")
                    .put("auto_notify", normalizedConversationId != null)
                    .also { json ->
                        if (normalizedConversationId != null) {
                            json.put(
                                "hint",
                                "Running in the background. You can end your turn now; you will be notified automatically when it finishes.",
                            )
                        }
                    }
                    .toString()
            }
        }
    }

    fun list(activeOnly: Boolean): String {
        refresh()
        val statuses = supervisor.list().filter { it.task.commandTask && (!activeOnly || it.task.completedAt == null) }
        return base("list").put("tasks", JSONArray(statuses.map { taskJson(it.task, it.liveness) })).toString()
    }

    fun read(id: String, maxBytes: Int = DEFAULT_LOG_READ_BYTES): String {
        refresh()
        // 按记录写状态等于把「上次探到的」当成「现在还在跑」；重新巡检一次，进程没了就能落到 interrupted。
        val status = supervisor.list().firstOrNull { it.task.id == id && it.task.commandTask }
            ?: return failure("JOB_NOT_FOUND", "未找到后台命令，请用 terminal_job 的 list 查看任务")
        val task = status.task
        val logs = supervisor.readLogs(id, maxBytes, offsetBytes)
        val result = taskJson(task, status.liveness).put("action", "read")
        if (!logs.ok) return result.put("ok", false).put("code", logs.code).put("message", logs.message).toString()
        // 后台命令的正文写在设备上的日志文件里，翻页就按字节续读，不许把窗口外的那段说成不存在。
        return TerminalOutputPager.attachBytePage(
            result.put("output", logs.text),
            key = "output",
            window = logs.window,
            totalBytes = logs.totalBytes,
        ).toString()
    }

    fun stop(id: String): String {
        val task = supervisor.findTask(id)?.takeIf { it.commandTask }
            ?: return failure("JOB_NOT_FOUND", "未找到后台命令")
        if (!supervisor.stopCommand(task.id)) return failure("JOB_STOP_FAILED", "无法停止后台命令，请检查当前身份授权")
        refresh()
        // 停止脚本已确认进程不在。
        return taskJson(supervisor.findTask(id) ?: task, LivenessOutcome.CONFIRMED_EXITED).put("action", "stop").toString()
    }

    fun waitFor(id: String, timeoutMs: Long, isCancelled: () -> Boolean): String {
        resume()
        if (supervisor.findTask(id)?.commandTask != true) return failure("JOB_NOT_FOUND", "未找到后台命令")
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceIn(0, MAX_WAIT_MS))
        waitLock.withLock {
            while (true) {
                val task = supervisor.findTask(id)
                    ?: return failure("JOB_NOT_FOUND", "后台命令已清理")
                if (task.completedAt != null) break
                if (!task.terminalProfileActive()) {
                    return failure("TERMINAL_PROFILE_UNAVAILABLE", "任务所选环境插件当前不可用")
                }
                if (isCancelled()) return failure("CANCELLED", "已取消等待；后台命令仍保留，可单独停止")
                val remaining = deadline - System.nanoTime()
                if (remaining <= 0) break
                changed.awaitNanos(minOf(remaining, TimeUnit.MILLISECONDS.toNanos(200)))
            }
        }
        val task = supervisor.findTask(id) ?: return failure("JOB_NOT_FOUND", "后台命令已清理")
        val result = taskJson(task).put("action", "wait").put("wait_timed_out", task.completedAt == null)
        val logs = supervisor.readLogs(id, DEFAULT_LOG_READ_BYTES)
        if (logs.ok) {
            result.put("output", logs.text).put("output_truncated", logs.truncated)
        }
        return result.toString()
    }

    /** 重新打开 App 后从同一份任务记录恢复观察，不重新执行命令。 */
    @Synchronized
    fun resume() {
        if (closed) return
        refresh()
        if (supervisor.list().any {
                it.task.commandTask && it.task.completedAt == null && it.liveness != LivenessOutcome.PROFILE_UNAVAILABLE
            } && lease()
        ) monitor()
    }

    @Synchronized
    private fun refresh() {
        if (closed) return
        try {
            var tasks = supervisor.list().filter {
                it.task.commandTask && (it.task.completedAt != null || it.liveness != LivenessOutcome.PROFILE_UNAVAILABLE)
            }
            val now = System.currentTimeMillis()
            val expired = tasks.filter { it.running && it.task.timeoutMs > 0 && now - it.task.startedAt >= it.task.timeoutMs }
            // 停止没成功（例如该身份的授权已不可用）时记录一个字都没变，再扫一遍只是把同一份状态读两次。
            var stoppedOne = false
            expired.forEach { if (supervisor.stopCommand(it.task.id, "timed_out")) stoppedOne = true }
            if (stoppedOne) tasks = supervisor.list().filter {
                it.task.commandTask && (it.task.completedAt != null || it.liveness != LivenessOutcome.PROFILE_UNAVAILABLE)
            }
            tasks.filter { it.task.completedAt != null && !it.task.completionNotified }.forEach { status ->
                try {
                    onCompleted(status.task)
                    supervisor.markCompletionNotified(status.task.id)
                } catch (failure: Exception) {
                    logger.warn("Background command notification failed: type=${failure.javaClass.simpleName}")
                }
            }
            waitLock.withLock { changed.signalAll() }
            nextWatchMs = watchDelayMs(tasks)
            if (tasks.none { it.running }) {
                monitor?.cancel(false)
                monitor = null
                release()
            }
        } catch (failure: Exception) {
            logger.warn("Background command refresh failed: type=${failure.javaClass.simpleName}")
        }
    }

    private fun monitor() {
        if (monitor == null && !closed) monitor = executor.schedule(::tick, WATCH_QUICK_MS, TimeUnit.MILLISECONDS)
    }

    /** 看护循环自己续期：节拍按上一轮能不能探测到实况来定，而不是无论结果都固定一秒。 */
    @Synchronized
    private fun tick() {
        refresh()
        if (!closed && monitor != null) monitor = executor.schedule(::tick, nextWatchMs, TimeUnit.MILLISECONDS)
    }

    private fun lease(): Boolean {
        if (!leased) leased = acquireLease { stopAll() }
        return leased
    }

    private fun release() {
        if (leased) {
            leased = false
            releaseLease()
        }
    }

    @Synchronized
    fun stopAll() {
        supervisor.list().filter { it.task.commandTask && it.running }
            .forEach { supervisor.stopCommand(it.task.id) }
        refresh()
    }

    @Synchronized
    override fun close() {
        stopAll()
        closed = true
        monitor?.cancel(false)
        monitor = null
        executor.shutdownNow()
        release()
        waitLock.withLock { changed.signalAll() }
    }

    private fun taskJson(task: DetachedTask, liveness: LivenessOutcome): JSONObject = base("status")
        .put("job_id", task.id).put("description", task.description)
        .put("environment", task.environment.wireName).put("terminal_profile_id", task.terminalProfileId)
        .put("identity", task.identity.wireName).put("cwd", task.cwd)
        .put("status", task.commandStatus).put("running", task.completedAt == null)
        .put("liveness", liveness.wireName)
        .apply { liveness.note?.let { put("liveness_note", it) } }
        .put("started_at", task.startedAt).put("completed_at", task.completedAt ?: JSONObject.NULL)
        .put("exit_code", task.exitCode ?: JSONObject.NULL).put("end_reason", task.endReason ?: JSONObject.NULL)
        .put("output_path", supervisor.hostDaemonPath(task, task.logPath)).put("output_environment", "android")
        .put("timeout_ms", task.timeoutMs)
        .put("completion_notifications_enabled", completionNotificationsEnabled())

    private fun base(action: String) = JSONObject().put("ok", true).put("tool", "terminal_job").put("action", action)
    private fun failure(code: String, message: String) = JSONObject().put("ok", false).put("tool", "terminal_job")
        .put("code", code).put("message", message).toString()

    companion object {
        const val DEFAULT_LOG_READ_BYTES = 32_000
        const val MAX_WAIT_MS = 300_000L
    }
}
