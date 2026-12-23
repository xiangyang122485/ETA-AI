package io.github.mangi.eta.agent.scheduler

import android.app.KeyguardManager
import android.content.Context
import android.os.PowerManager
import io.github.mangi.eta.EtaApp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.device.RootAccess
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.runtime.AgentExecutionService
import io.github.mangi.eta.agent.runtime.archive.AgentExternalArchivePayload
import io.github.mangi.eta.agent.runtime.ipc.AgentEvent
import io.github.mangi.eta.agent.runtime.ipc.AgentRuntimeClient
import io.github.mangi.eta.agent.runtime.ipc.AgentRuntimeWire
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.AppStrings
import io.github.mangi.eta.core.safeLogType
import io.github.mangi.eta.data.model.ReasoningEffort
import io.github.mangi.eta.data.model.ScheduledTask
import io.github.mangi.eta.data.model.ScheduledTaskDeliveryMode
import io.github.mangi.eta.data.model.ScheduledTaskRun
import io.github.mangi.eta.data.model.ScheduledTaskRunStatus
import io.github.mangi.eta.data.model.ScheduledTaskSessionMode
import io.github.mangi.eta.data.model.ScheduledTaskTriggerKind
import io.github.mangi.eta.data.model.ScheduledTaskTriggerSource
import io.github.mangi.eta.data.repository.RuntimeConfigRepository
import io.github.mangi.eta.data.repository.ScheduledTaskRepository
import io.github.mangi.eta.plugin.EtaKernel
import io.github.mangi.eta.ui.MainActivity
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 定时任务单次执行依赖的 Runtime 边界。
 *
 * 生产默认每次调用新建 [AgentRuntimeClient]，保持既有 Binder 行为不变；
 * 确定性测试可注入阻塞/取消受控的实现，不需要进程级可变 hook。
 */
internal interface ScheduledTaskRuntime {
    fun run(
        request: AgentRuntimeWire.RunRequest,
        onEvent: (AgentEvent) -> Unit,
    ): AgentRuntimeWire.RunResult

    fun cancel(runId: String): Boolean
}

/** 生产实现：按现有语义每次调用新建客户端，不缓存跨 run 连接。 */
private class AgentRuntimeClientTaskRuntime(private val context: Context) : ScheduledTaskRuntime {
    override fun run(
        request: AgentRuntimeWire.RunRequest,
        onEvent: (AgentEvent) -> Unit,
    ): AgentRuntimeWire.RunResult = AgentRuntimeClient(context, AndroidAgentLogger).run(request, onEvent)

    override fun cancel(runId: String): Boolean =
        AgentRuntimeClient(context, AndroidAgentLogger).cancelRun(runId)
}

/**
 * 定时任务执行协调器。
 *
 * - 统一承接精确闹钟到期触发与 UI/工具触发的「立即试跑」；
 * - 严格复用 [AgentRuntimeClient] / [AgentRuntimeService]，共享工具、权限、MCP、虚拟屏、归档与取消链路；
 * - 负责单任务防重入、Android Doze 10 秒窗口内的 FGS 与有界 WakeLock 接管、锁屏 GUI 守门、
 *   单次硬超时守护、连续失败熔断与结果通知。
 */
internal object ScheduledTaskRunner {
    private const val NOTIFICATION_EVENT_COOLDOWN_MS = 5 * 60_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private data class ActiveExecution(
        val taskId: String,
        val runId: String,
        val job: Job,
        val runtime: ScheduledTaskRuntime,
        val pluginOwnerId: String? = null,
        val pluginActivationGeneration: Long? = null,
        val timedOut: AtomicBoolean = AtomicBoolean(false),
        val userCancelled: AtomicBoolean = AtomicBoolean(false),
        val cancellationRecorded: AtomicBoolean = AtomicBoolean(false),
    )

    private val activeByTaskId = ConcurrentHashMap<String, ActiveExecution>()
    private val _activeTaskIds = MutableStateFlow<Set<String>>(emptySet())
    val activeTaskIds: StateFlow<Set<String>> = _activeTaskIds.asStateFlow()

    fun isTaskRunning(taskId: String): Boolean = activeByTaskId.containsKey(taskId)

    private fun taskBindingActive(task: ScheduledTask): Boolean = when {
        task.pluginOwnerId == null && task.pluginActivationGeneration == null -> true
        task.pluginOwnerId != null && task.pluginActivationGeneration != null ->
            EtaKernel.isSchedulerTaskActive(task.pluginOwnerId, task.pluginActivationGeneration)
        else -> false
    }

    /** 取消某个正在运行的定时任务，并同步通知 AgentRuntimeService 停止模型流与工具资源。 */
    fun cancelRunningTask(context: Context, taskId: String): Boolean {
        val active = activeByTaskId[taskId] ?: return false
        active.userCancelled.set(true)
        scope.launch {
            runCatching { active.runtime.cancel(active.runId) }
            active.job.cancel()
        }
        return true
    }

    /** 系统闹钟触发入口：扫描全部到期任务并按漏跑/安静时段策略调度，再立刻同步下一次闹钟。 */
    suspend fun onAlarmFired(context: Context) {
        val appContext = context.applicationContext
        val nowMs = System.currentTimeMillis()
        val dueTasks = ScheduledTaskRepository.dueTasks(nowMs, appContext)
        for (task in dueTasks) {
            if (!taskBindingActive(task)) {
                val ownerId = task.pluginOwnerId
                val generation = task.pluginActivationGeneration
                if (ownerId != null && generation != null &&
                    EtaKernel.isSchedulerTaskLeaseCurrent(ownerId, generation) == false
                ) {
                    ScheduledTaskRepository.disablePluginTasks(
                        ownerId,
                        generation,
                        context = appContext,
                    )
                }
                continue
            }
            val scheduledFor = task.nextRunAt ?: nowMs
            val decision = ScheduledTaskScheduleCalculator.evaluateMisfire(
                task = task,
                scheduledForAt = scheduledFor,
                nowMs = nowMs,
            )
            when (decision) {
                is ScheduledTaskScheduleCalculator.MisfireDecision.Skip -> {
                    recordSkippedAndAdvance(
                        context = appContext,
                        task = task,
                        triggerSource = ScheduledTaskTriggerSource.SCHEDULE,
                        scheduledForAt = scheduledFor,
                        reason = decision.reason,
                    )
                }
                ScheduledTaskScheduleCalculator.MisfireDecision.RunNow -> {
                    launchExecution(
                        context = appContext,
                        task = task,
                        triggerSource = ScheduledTaskTriggerSource.SCHEDULE,
                        scheduledForAt = scheduledFor,
                        advanceSchedule = true,
                    )
                }
                ScheduledTaskScheduleCalculator.MisfireDecision.RunCatchUp -> {
                    launchExecution(
                        context = appContext,
                        task = task,
                        triggerSource = ScheduledTaskTriggerSource.MISFIRE_CATCHUP,
                        scheduledForAt = scheduledFor,
                        advanceSchedule = true,
                    )
                }
            }
        }
        ScheduledTaskAlarmScheduler.syncNextAlarm(appContext)
    }

    /** 立即试跑（不修改原计划排期，也不受安静时段限制）。 */
    suspend fun triggerManualRun(context: Context, taskId: String): ManualTriggerResult {
        val appContext = context.applicationContext
        val task = ScheduledTaskRepository.getTask(taskId, appContext)
            ?: return ManualTriggerResult.NotFound
        if (!taskBindingActive(task)) return ManualTriggerResult.NotFound
        if (isTaskRunning(taskId)) {
            return ManualTriggerResult.AlreadyRunning
        }
        val launched = launchExecution(
            context = appContext,
            task = task,
            triggerSource = ScheduledTaskTriggerSource.MANUAL,
            scheduledForAt = null,
            advanceSchedule = false,
        )
        return if (launched) ManualTriggerResult.Started else ManualTriggerResult.AlreadyRunning
    }

    internal suspend fun triggerPluginRun(
        context: Context,
        taskId: String,
        ownerId: String,
        generation: Long,
        isCurrent: () -> Boolean,
        runtime: ScheduledTaskRuntime? = null,
        isBindingActive: (() -> Boolean)? = null,
    ): ManualTriggerResult {
        if (!isCurrent()) return ManualTriggerResult.NotFound
        val task = ScheduledTaskRepository.getPluginTask(taskId, ownerId, context)
            ?.takeIf { it.pluginActivationGeneration == generation }
            ?: return ManualTriggerResult.NotFound
        val launched = launchExecution(
            context = context.applicationContext,
            task = task,
            triggerSource = ScheduledTaskTriggerSource.MANUAL,
            scheduledForAt = null,
            advanceSchedule = false,
            pluginOwnerId = ownerId,
            pluginActivationGeneration = generation,
            isPluginBindingCurrent = isCurrent,
            runtime = runtime,
            isBindingActive = isBindingActive,
        )
        return if (launched) ManualTriggerResult.Started else ManualTriggerResult.AlreadyRunning
    }

    internal fun cancelPluginExecution(context: Context, ownerId: String, generation: Long) {
        activeByTaskId.values.filter {
            it.pluginOwnerId == ownerId && it.pluginActivationGeneration == generation
        }.forEach { active ->
            active.userCancelled.set(true)
            scope.launch {
                runCatching { active.runtime.cancel(active.runId) }
                active.job.cancel()
            }
        }
    }

    internal fun revokePluginTasks(context: Context, ownerId: String, generation: Long) {
        activeByTaskId.values.filter {
            it.pluginOwnerId == ownerId && it.pluginActivationGeneration == generation
        }.forEach { active ->
            active.userCancelled.set(true)
            scope.launch {
                runCatching { active.runtime.cancel(active.runId) }
                active.job.cancel()
            }
        }
        scope.launch {
            runCatching {
                ScheduledTaskRepository.disablePluginTasks(ownerId, generation, context = context.applicationContext)
            }
        }
    }

    sealed interface ManualTriggerResult {
        data object Started : ManualTriggerResult
        data object AlreadyRunning : ManualTriggerResult
        data object NotFound : ManualTriggerResult
    }

    /**
     * 事件触发入口：充电、断电、电量低、开机、收到指定应用的通知。
     *
     * 事件任务没有排期点，每次命中都直接执行一次且不推进 `next_run_at`；任务保持启用。
     * 通知触发沿用旧行为做 5 分钟冷却，避免同一应用连续通知把任务刷爆。
     */
    suspend fun onEventFired(
        context: Context,
        eventKey: String,
        packageName: String? = null,
        title: String? = null,
        text: String? = null,
        eventRegistry: PluginBackgroundEventRegistry = PluginBackgroundEventBus.instance,
        isPluginBindingActive: ((String, Long) -> Boolean)? = null,
        runtime: ScheduledTaskRuntime? = null,
    ) {
        val appContext = context.applicationContext
        val nowMs = System.currentTimeMillis()
        fun isBindingActive(task: ScheduledTask): Boolean {
            val ownerId = task.pluginOwnerId
            val generation = task.pluginActivationGeneration
            return if (ownerId != null && generation != null) {
                isPluginBindingActive?.invoke(ownerId, generation) ?: taskBindingActive(task)
            } else {
                taskBindingActive(task)
            }
        }
        // 插件后台事件订阅：载荷只有事件键、来源包名与发生时间，通知标题/正文只留在下面
        // 宿主自己的任务匹配里。登记处为空时这一步直接返回，宿主行为与没有插件时完全一致；
        // 订阅侧的异常同样不允许冒到宿主任务路径。
        runCatching {
            eventRegistry.dispatch(
                eventKey = eventKey,
                sourcePackageName = packageName,
                occurredAtEpochMs = nowMs,
            )
        }.onFailure { failure ->
            AndroidAgentLogger.warn("Background event dispatch failed: type=${failure.safeLogType()}")
        }
        val isNotification = eventKey == ScheduledTaskEvents.NOTIFICATION_POSTED
        val allTasks = ScheduledTaskRepository.allTasks(appContext)
        allTasks.asSequence()
            .filter { it.enabled && it.schedule.kind == ScheduledTaskTriggerKind.EVENT }
            .filter { it.pluginOwnerId != null && !isBindingActive(it) }
            .mapNotNull { task -> task.pluginOwnerId?.let { it to task.pluginActivationGeneration } }
            .distinct()
            .forEach { (ownerId, generation) ->
                if (generation != null) {
                    ScheduledTaskRepository.disablePluginTasks(ownerId, generation, context = appContext)
                }
            }
        val matched = allTasks.filter { task ->
            if (!isBindingActive(task)) return@filter false
            if (!task.enabled || task.schedule.kind != ScheduledTaskTriggerKind.EVENT) return@filter false
            if (task.schedule.eventKey != eventKey) return@filter false
            if (isNotification) {
                if (packageName == null ||
                    !ScheduledTaskEvents.notificationMatches(task.schedule, packageName, title, text)
                ) {
                    return@filter false
                }
                val lastRunAt = task.lastRunAt
                if (lastRunAt != null && nowMs - lastRunAt < NOTIFICATION_EVENT_COOLDOWN_MS) {
                    return@filter false
                }
            }
            true
        }
        matched.forEach { task ->
            launchExecution(
                context = appContext,
                task = task,
                triggerSource = ScheduledTaskTriggerSource.EVENT,
                scheduledForAt = nowMs,
                advanceSchedule = false,
                isPluginBindingCurrent = if (task.pluginOwnerId != null && task.pluginActivationGeneration != null) {
                    { isPluginBindingActive?.invoke(task.pluginOwnerId, task.pluginActivationGeneration) ?: taskBindingActive(task) }
                } else null,
                runtime = runtime,
                isBindingActive = if (task.pluginOwnerId != null && task.pluginActivationGeneration != null) {
                    { isPluginBindingActive?.invoke(task.pluginOwnerId, task.pluginActivationGeneration) ?: taskBindingActive(task) }
                } else null,
            )
        }
    }

    private suspend fun launchExecution(
        context: Context,
        task: ScheduledTask,
        triggerSource: ScheduledTaskTriggerSource,
        scheduledForAt: Long?,
        advanceSchedule: Boolean,
        pluginOwnerId: String? = task.pluginOwnerId,
        pluginActivationGeneration: Long? = task.pluginActivationGeneration,
        isPluginBindingCurrent: (() -> Boolean)? = if (task.pluginOwnerId != null && task.pluginActivationGeneration != null) {
            { EtaKernel.isSchedulerTaskActive(task.pluginOwnerId, task.pluginActivationGeneration) }
        } else null,
        runtime: ScheduledTaskRuntime? = null,
        isBindingActive: (() -> Boolean)? = null,
    ): Boolean {
        if (pluginOwnerId != null && (pluginActivationGeneration == null || isPluginBindingCurrent?.invoke() != true)) {
            return false
        }
        val taskRuntime = runtime ?: AgentRuntimeClientTaskRuntime(context.applicationContext)
        val commitBindingActive: (() -> Boolean)? = if (pluginOwnerId != null && pluginActivationGeneration != null) {
            // Closing the caller lease does not necessarily revoke the Host generation.
            {
                (isBindingActive?.invoke() ?: EtaKernel.isSchedulerTaskActive(pluginOwnerId, pluginActivationGeneration)) &&
                    isPluginBindingCurrent?.invoke() == true
            }
        } else null
        val startedAt = System.currentTimeMillis()
        val runId = "sched-${UUID.randomUUID()}"

        // 若上次运行仍在进行，记为跳过并推进下次排期，防止重叠并发。
        if (activeByTaskId.containsKey(task.id)) {
            if (advanceSchedule) {
                recordSkippedAndAdvance(
                    context = context,
                    task = task,
                    triggerSource = triggerSource,
                    scheduledForAt = scheduledForAt,
                    reason = context.getString(R.string.scheduled_skip_overlap_running),
                )
            }
            return false
        }

        // 锁屏状态下保护物理主屏 GUI 任务：非手动触发、开启 GUI、无后台虚拟屏且锁屏时不硬闯。
        if (triggerSource != ScheduledTaskTriggerSource.MANUAL &&
            task.capabilities.guiTools &&
            shouldDeferLockedGuiTask(context)
        ) {
            val reason = context.getString(R.string.scheduled_skip_locked_gui_deferred)
            recordSkippedAndAdvance(
                context = context,
                task = task,
                triggerSource = triggerSource,
                scheduledForAt = scheduledForAt,
                reason = reason,
            )
            ScheduledTaskNotificationManager.notifyGuiReadyForUser(context, task, reason)
            return false
        }

        // 未开启「运行时显示进度通知」且设备具备免 FGS 后台网络豁免（电池无限制 / Root / 前台）时，
        // 跳过 AgentExecutionService，仅持有有界 WakeLock 与绑定服务，实现运行时 0 通知静默执行。
        val leaseId = "scheduled:$runId"
        val executionJobHolder = arrayOfNulls<ActiveExecution>(1)
        val allowBoundFallback = RootAccess.isGranted
        val needForegroundLease = task.showRunningNotification || !canRunSilentlyWithoutForegroundService(context)
        if (needForegroundLease) {
            val fgsAcquired = AgentExecutionService.acquire(
                context = context,
                id = leaseId,
                allowBoundFallback = allowBoundFallback,
            ) {
                cancelRunningTask(context, task.id)
            }
            if (!fgsAcquired && !allowBoundFallback) {
                recordSkippedAndAdvance(
                    context = context,
                    task = task,
                    triggerSource = triggerSource,
                    scheduledForAt = scheduledForAt,
                    reason = context.getString(R.string.scheduled_skip_fgs_denied),
                )
                return false
            }
        }

        val timeoutMs = task.timeoutSeconds.coerceIn(
            ScheduledTask.MIN_TIMEOUT_SECONDS,
            ScheduledTask.MAX_TIMEOUT_SECONDS,
        ) * 1000L
        val wakeLock = acquireBoundedWakeLock(context, timeoutMs + 30_000L)
        val cleanupDone = AtomicBoolean(false)
        val cleanup = {
            if (cleanupDone.compareAndSet(false, true)) {
                val active = executionJobHolder[0]
                if (active != null) activeByTaskId.remove(task.id, active)
                publishActiveTasks()
                if (needForegroundLease) AgentExecutionService.release(leaseId)
                releaseWakeLockSafely(wakeLock)
            }
        }

        val job = scope.launch(start = CoroutineStart.LAZY) {
            val execution = executionJobHolder[0]
            try {
                if (pluginOwnerId != null && isPluginBindingCurrent?.invoke() != true) {
                    execution?.userCancelled?.set(true)
                    throw CancellationException("plugin scheduler binding was revoked")
                }
                executeInternal(
                    context = context,
                    task = task,
                    runId = runId,
                    triggerSource = triggerSource,
                    scheduledForAt = scheduledForAt,
                    startedAt = startedAt,
                    advanceSchedule = advanceSchedule,
                    timeoutMs = timeoutMs,
                    execution = execution,
                    runtime = taskRuntime,
                    bindingActive = commitBindingActive,
                )
            } catch (cancelled: CancellationException) {
                if (task.pluginOwnerId != null &&
                    (executionJobHolder[0]?.userCancelled?.get() == true || isPluginBindingCurrent?.invoke() != true)
                ) {
                    withContext(NonCancellable) {
                        runCatching {
                            persistPluginCancellation(
                                context,
                                task,
                                runId,
                                triggerSource,
                                scheduledForAt,
                                startedAt,
                                task.dedicatedConversationKey ?: runId,
                                "",
                                executionJobHolder[0]?.cancellationRecorded,
                            )
                        }
                    }
                }
                throw cancelled
            } catch (failure: Throwable) {
                val active = executionJobHolder[0]
                if (task.pluginOwnerId != null &&
                    (active?.userCancelled?.get() == true || isPluginBindingCurrent?.invoke() != true)
                ) {
                    withContext(NonCancellable) {
                        runCatching {
                            persistPluginCancellation(
                                context,
                                task,
                                runId,
                                triggerSource,
                                scheduledForAt,
                                startedAt,
                                task.dedicatedConversationKey ?: runId,
                                "",
                                active?.cancellationRecorded,
                            )
                        }
                    }
                    return@launch
                }
                AndroidAgentLogger.warn("Scheduled task execution crashed: type=${failure.safeLogType()}")
                val finishedAt = System.currentTimeMillis()
                val reason = failure.message?.takeIf { it.isNotBlank() } ?: failure.javaClass.simpleName
                val failedRun = ScheduledTaskRun(
                    id = runId,
                    taskId = task.id,
                    triggerSource = triggerSource,
                    scheduledForAt = scheduledForAt,
                    startedAt = startedAt,
                    finishedAt = finishedAt,
                    status = ScheduledTaskRunStatus.FAILED,
                    summary = reason.take(300),
                    notified = false,
                )
                val commit = ScheduledTaskRepository.recordRunFinished(
                    run = failedRun,
                    advanceSchedule = advanceSchedule,
                    nowMs = finishedAt,
                    context = context,
                    expectedPluginOwnerId = task.pluginOwnerId,
                    expectedPluginActivationGeneration = task.pluginActivationGeneration,
                    isCurrentBinding = commitBindingActive,
                )
                if (commit != null) {
                    ScheduledTaskNotificationManager.notifyFailureOrAutoDisabled(
                        context = context,
                        task = commit.task,
                        reason = commit.task.autoDisabledReason ?: reason,
                        autoDisabled = commit.autoDisabledNow,
                    )
                }
            } finally {
                ScheduledTaskRunReportRegistry.clear(runId)
                cleanup()
            }
        }
        val active = ActiveExecution(
            taskId = task.id,
            runId = runId,
            job = job,
            runtime = taskRuntime,
            pluginOwnerId = pluginOwnerId,
            pluginActivationGeneration = pluginActivationGeneration,
        )
        executionJobHolder[0] = active
        job.invokeOnCompletion { cause ->
            // 只有确实被用户/宿主停止，或插件绑定已失效的执行才补记 CANCELLED。
            // 并发重复触发被拒时 job 在启动前就被取消（本次没有 STARTED/RUNNING 记录），
            // 不能借此写入终态去覆盖同时正在运行那一次的 task 状态。
            if (cause != null && task.pluginOwnerId != null &&
                (active.userCancelled.get() || isPluginBindingCurrent?.invoke() != true)
            ) {
                active.userCancelled.set(true)
                scope.launch {
                    withContext(NonCancellable) {
                        runCatching {
                            persistPluginCancellation(
                                context,
                                task,
                                runId,
                                triggerSource,
                                scheduledForAt,
                                startedAt,
                                task.dedicatedConversationKey ?: runId,
                                "",
                                active.cancellationRecorded,
                            )
                        }
                    }
                }
            }
            if (cause != null) cleanup()
        }
        val previous = activeByTaskId.putIfAbsent(task.id, active)
        if (previous != null) {
            job.cancel()
            cleanup()
            return false
        }
        publishActiveTasks()
        if (!job.start()) {
            cleanup()
            return false
        }
        return true
    }

    private suspend fun executeInternal(
        context: Context,
        task: ScheduledTask,
        runId: String,
        triggerSource: ScheduledTaskTriggerSource,
        scheduledForAt: Long?,
        startedAt: Long,
        advanceSchedule: Boolean,
        timeoutMs: Long,
        execution: ActiveExecution?,
        runtime: ScheduledTaskRuntime,
        bindingActive: (() -> Boolean)?,
    ) {
        val archiveKey = when (task.sessionMode) {
            ScheduledTaskSessionMode.DEDICATED ->
                task.dedicatedConversationKey?.takeIf { it.isNotBlank() } ?: "task-${task.id}"
            ScheduledTaskSessionMode.ISOLATED -> runId
        }
        val baseModelConfig = resolveTaskModelConfig(task)
        if (baseModelConfig == null) {
            val finishedAt = System.currentTimeMillis()
            val message = context.getString(R.string.scheduled_error_no_model_configured)
            val failedRun = ScheduledTaskRun(
                id = runId,
                taskId = task.id,
                triggerSource = triggerSource,
                scheduledForAt = scheduledForAt,
                startedAt = startedAt,
                finishedAt = finishedAt,
                status = ScheduledTaskRunStatus.FAILED,
                summary = message,
                notified = false,
            )
            val commit = ScheduledTaskRepository.recordRunFinished(
                run = failedRun,
                advanceSchedule = advanceSchedule,
                nowMs = finishedAt,
                context = context,
                expectedPluginOwnerId = task.pluginOwnerId,
                expectedPluginActivationGeneration = task.pluginActivationGeneration,
                isCurrentBinding = bindingActive,
            )
            if (commit != null) {
                ScheduledTaskNotificationManager.notifyFailureOrAutoDisabled(
                    context = context,
                    task = commit.task,
                    reason = commit.task.autoDisabledReason ?: message,
                    autoDisabled = commit.autoDisabledNow,
                )
            }
            return
        }

        val modelLabel = listOf(baseModelConfig.providerName, baseModelConfig.modelDisplayName.ifBlank { baseModelConfig.model })
            .filter { it.isNotBlank() }
            .joinToString(" / ")

        val runStarted = ScheduledTaskRepository.recordRunStarted(
            run = ScheduledTaskRun(
                id = runId,
                taskId = task.id,
                triggerSource = triggerSource,
                scheduledForAt = scheduledForAt,
                startedAt = startedAt,
                status = ScheduledTaskRunStatus.RUNNING,
                archiveConversationKey = archiveKey,
                modelLabel = modelLabel,
            ),
            context = context,
            expectedPluginOwnerId = task.pluginOwnerId,
            expectedPluginActivationGeneration = task.pluginActivationGeneration,
            isCurrentBinding = bindingActive,
        )
        if (!runStarted) {
            if (task.pluginOwnerId != null) {
                persistPluginCancellation(context, task, runId, triggerSource, scheduledForAt, startedAt, archiveKey, modelLabel)
            }
            return
        }

        val runContext = ScheduledTaskRunContext(
            taskId = task.id,
            taskName = task.name,
            runId = runId,
            triggerSource = triggerSource,
            deliveryMode = task.deliveryMode,
            showRunningNotification = task.showRunningNotification,
            sessionMode = task.sessionMode,
            capabilities = task.capabilities,
            memo = task.memo,
            scheduledForAt = scheduledForAt,
            startedAt = startedAt,
            roleId = task.roleId,
        )
        val archivePayload = AgentExternalArchivePayload(
            userText = task.prompt,
            conversationKey = archiveKey,
            title = task.name.ifBlank { context.getString(R.string.route_scheduled_tasks) },
            thinkingEnabled = baseModelConfig.thinkingEnabled,
            reasoningEffort = baseModelConfig.effectiveReasoningEffort,
            adapterPayload = runContext.toAdapterPayload(),
        )
        val request = AgentRuntimeWire.RunRequest(
            runId = runId,
            prompt = task.prompt,
            images = emptyList(),
            config = baseModelConfig,
            handoff = AgentRuntimeWire.EntryHandoff(
                id = runId,
                source = AgentRuntimeWire.SCHEDULED_TASK_HANDOFF_SOURCE,
                payload = archivePayload.toJson(),
                dismissEntrySurfaceOnForegroundOperation = false,
            ),
            modelSessionId = archiveKey,
        )

        // 硬超时看门狗：超出单次任务墙钟预算时主动取消 Runtime run，防止无限耗电或死循环。
        val watchdog = scope.launch {
            delay(timeoutMs)
            execution?.timedOut?.set(true)
            runCatching { runtime.cancel(runId) }
        }
        val runResult = try {
            runtime.run(request) { _ -> }
        } finally {
            watchdog.cancel()
        }
        if (task.pluginOwnerId != null && execution?.userCancelled?.get() == true) {
            persistPluginCancellation(context, task, runId, triggerSource, scheduledForAt, startedAt, archiveKey, modelLabel)
            return
        }

        val finishedAt = System.currentTimeMillis()
        val reported = ScheduledTaskRunReportRegistry.consume(runId)
        val timedOut = execution?.timedOut?.get() == true
        val userCancelled = execution?.userCancelled?.get() == true

        val (status, summary, shouldNotifySuccess) = when {
            timedOut -> Triple(
                ScheduledTaskRunStatus.TIMEOUT,
                context.getString(R.string.scheduled_run_timeout_summary, task.timeoutSeconds),
                false,
            )
            userCancelled -> Triple(
                ScheduledTaskRunStatus.CANCELLED,
                context.getString(R.string.scheduled_run_cancelled_summary),
                false,
            )
            !runResult.ok -> Triple(
                ScheduledTaskRunStatus.FAILED,
                runResult.error?.takeIf { it.isNotBlank() }
                    ?: context.getString(R.string.scheduled_status_failed),
                false,
            )
            task.deliveryMode == ScheduledTaskDeliveryMode.ON_CHANGE &&
                reported?.outcome == ScheduledTaskReportedOutcome.Outcome.NO_CHANGE -> Triple(
                ScheduledTaskRunStatus.NO_CHANGE,
                reported.summary.ifBlank { context.getString(R.string.scheduled_run_no_change_summary) },
                false,
            )
            task.deliveryMode == ScheduledTaskDeliveryMode.SILENT -> Triple(
                ScheduledTaskRunStatus.NO_CHANGE,
                reported?.summary?.takeIf { it.isNotBlank() } ?: summarizeOutput(runResult.content),
                false,
            )
            else -> Triple(
                ScheduledTaskRunStatus.DELIVERED,
                reported?.summary?.takeIf { it.isNotBlank() } ?: summarizeOutput(runResult.content),
                true,
            )
        }

        val pluginGeneration = task.pluginActivationGeneration
        val finalStatus = if (task.pluginOwnerId != null &&
            (pluginGeneration == null ||
                bindingActive?.invoke() != true ||
                ScheduledTaskRepository.getPluginTask(task.id, task.pluginOwnerId, context)?.pluginActivationGeneration != pluginGeneration)
        ) ScheduledTaskRunStatus.CANCELLED else status
        val finalSummary = if (finalStatus == ScheduledTaskRunStatus.CANCELLED && status != finalStatus) {
            context.getString(R.string.scheduled_run_cancelled_summary)
        } else summary
        val finalRun = ScheduledTaskRun(
            id = runId,
            taskId = task.id,
            triggerSource = triggerSource,
            scheduledForAt = scheduledForAt,
            startedAt = startedAt,
            finishedAt = finishedAt,
            status = finalStatus,
            summary = finalSummary.take(300),
            notified = false,
            archiveConversationKey = archiveKey,
            modelLabel = modelLabel,
        )
        val notified = when {
            finalStatus != status -> false
            shouldNotifySuccess -> ScheduledTaskNotificationManager.notifyResult(
                context = context,
                task = task,
                run = finalRun,
                summaryText = summary,
            )
            status.countsAsFailure -> false // 失败通知在提交熔断判定后统一发送，避免连发两条。
            else -> false
        }

        val committedRun = finalRun.copy(notified = notified)
        val commit = ScheduledTaskRepository.recordRunFinished(
            run = committedRun,
            advanceSchedule = advanceSchedule,
            nowMs = finishedAt,
            context = context,
            expectedPluginOwnerId = task.pluginOwnerId,
            expectedPluginActivationGeneration = task.pluginActivationGeneration,
            isCurrentBinding = bindingActive,
        )
        if (commit != null && status.countsAsFailure) {
            ScheduledTaskNotificationManager.notifyFailureOrAutoDisabled(
                context = context,
                task = commit.task,
                reason = commit.task.autoDisabledReason ?: summary,
                autoDisabled = commit.autoDisabledNow,
            )
        }
    }

    private suspend fun persistPluginCancellation(
        context: Context,
        task: ScheduledTask,
        runId: String,
        triggerSource: ScheduledTaskTriggerSource,
        scheduledForAt: Long?,
        startedAt: Long,
        archiveKey: String,
        modelLabel: String,
        cancellationRecorded: AtomicBoolean? = null,
    ) {
        if (cancellationRecorded != null && !cancellationRecorded.compareAndSet(false, true)) return
        val finishedAt = System.currentTimeMillis()
        ScheduledTaskRepository.recordRunFinished(
            run = ScheduledTaskRun(
                id = runId,
                taskId = task.id,
                triggerSource = triggerSource,
                scheduledForAt = scheduledForAt,
                startedAt = startedAt,
                finishedAt = finishedAt,
                status = ScheduledTaskRunStatus.CANCELLED,
                summary = context.getString(R.string.scheduled_run_cancelled_summary),
                notified = false,
                archiveConversationKey = archiveKey,
                modelLabel = modelLabel,
            ),
            advanceSchedule = false,
            nowMs = finishedAt,
            context = context,
            expectedPluginOwnerId = task.pluginOwnerId,
            expectedPluginActivationGeneration = task.pluginActivationGeneration,
            isCurrentBinding = { false },
        )
    }

    private suspend fun recordSkippedAndAdvance(
        context: Context,
        task: ScheduledTask,
        triggerSource: ScheduledTaskTriggerSource,
        scheduledForAt: Long?,
        reason: String,
    ) {
        val nowMs = System.currentTimeMillis()
        val skippedRun = ScheduledTaskRun(
            id = "sched-skip-${UUID.randomUUID()}",
            taskId = task.id,
            triggerSource = triggerSource,
            scheduledForAt = scheduledForAt,
            startedAt = nowMs,
            finishedAt = nowMs,
            status = ScheduledTaskRunStatus.SKIPPED,
            summary = reason,
            notified = false,
        )
        val pluginOwnerId = task.pluginOwnerId
        val pluginGeneration = task.pluginActivationGeneration
        ScheduledTaskRepository.recordRunFinished(
            run = skippedRun,
            advanceSchedule = true,
            nowMs = nowMs,
            context = context,
            expectedPluginOwnerId = pluginOwnerId,
            expectedPluginActivationGeneration = pluginGeneration,
            isCurrentBinding = if (pluginOwnerId != null && pluginGeneration != null) {
                { EtaKernel.isSchedulerTaskActive(pluginOwnerId, pluginGeneration) }
            } else null,
        )
    }

    private suspend fun resolveTaskModelConfig(task: ScheduledTask): AgentModelClient.ModelConfig? {
        val base = RuntimeConfigRepository.runtimeConfigFor(task.modelId) ?: return null
        return applyTaskPolicyToModelConfig(
            base = base,
            task = task,
            globalThinkingEnabled = Prefs.isEnabled(Prefs.Keys.AGENT_THINKING_ENABLED),
            globalBrowserTools = Prefs.isEnabled(Prefs.Keys.AGENT_BROWSER_TOOLS),
            globalTerminalTools = Prefs.isEnabled(Prefs.Keys.AGENT_TERMINAL_TOOLS),
            globalDeviceDirectTools = Prefs.isEnabled(Prefs.Keys.AGENT_DEVICE_DIRECT_TOOLS),
            globalDeviceSensitiveReadTools = Prefs.isEnabled(Prefs.Keys.AGENT_DEVICE_SENSITIVE_READ_TOOLS),
            globalDeviceSensitiveActionTools = Prefs.isEnabled(Prefs.Keys.AGENT_DEVICE_SENSITIVE_ACTION_TOOLS),
            globalSubagentTools = Prefs.isEnabled(Prefs.Keys.AGENT_SUBAGENT_ENABLED),
        )
    }

    /**
     * 将单任务配置与全局用户开关取交集。
     *
     * `RuntimeConfigRepository.buildRuntimeConfig()` 不填充本地工具开关（使用 ModelConfig 构造默认值），
     * 因此这里必须显式以全局开关为基线再按任务能力裁剪，不能直接读取 `base` 的默认布尔值。
     */
    internal fun applyTaskPolicyToModelConfig(
        base: AgentModelClient.ModelConfig,
        task: ScheduledTask,
        globalThinkingEnabled: Boolean,
        globalBrowserTools: Boolean,
        globalTerminalTools: Boolean,
        globalDeviceDirectTools: Boolean,
        globalDeviceSensitiveReadTools: Boolean,
        globalDeviceSensitiveActionTools: Boolean,
        globalSubagentTools: Boolean,
    ): AgentModelClient.ModelConfig {
        val explicitEffort = task.resolvedReasoningEffort
        val capabilities = base.reasoningCapabilities
        val effort = when {
            explicitEffort != null -> when {
                capabilities != null -> capabilities.normalize(explicitEffort)
                explicitEffort == ReasoningEffort.OFF -> ReasoningEffort.OFF
                else -> base.effectiveReasoningEffort
            }
            !globalThinkingEnabled -> capabilities?.normalize(ReasoningEffort.OFF) ?: ReasoningEffort.OFF
            else -> base.effectiveReasoningEffort
        }
        return base.copy(
            thinkingEnabled = effort.enablesReasoning,
            reasoningEffort = effort,
            browserTools = globalBrowserTools && task.capabilities.browserTools,
            terminalTools = globalTerminalTools && task.capabilities.terminalTools,
            deviceDirectTools = globalDeviceDirectTools &&
                (task.capabilities.deviceReadTools || task.capabilities.deviceActionTools),
            deviceSensitiveReadTools = globalDeviceSensitiveReadTools && task.capabilities.deviceReadTools,
            deviceSensitiveActionTools = globalDeviceSensitiveActionTools && task.capabilities.deviceActionTools,
            subagentTools = globalSubagentTools,
        )
    }

    /** 仅当设备处于锁屏状态，且不满足后台受信任虚拟屏条件时，避免后台强闯物理主屏。 */
    private fun shouldDeferLockedGuiTask(context: Context): Boolean {
        val keyguard = context.getSystemService(KeyguardManager::class.java)
        val isLocked = keyguard?.isKeyguardLocked == true
        if (!isLocked) return false
        val virtualDisplayPossible = Prefs.isEnabled(Prefs.Keys.AGENT_VIRTUAL_DISPLAY_ENABLED) &&
            (RootAccess.isGranted || EtaApp.serviceInstance != null)
        return !virtualDisplayPossible
    }

    private fun summarizeOutput(raw: String): String {
        val normalized = raw
            .replace(Regex("```[\\s\\S]*?```"), " ")
            .replace(Regex("[#>*`]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        return normalized.take(220).ifBlank {
            AppStrings.get(R.string.scheduled_run_completed_summary, "已完成执行")
        }
    }

    /**
     * 判断当前设备是否允许静默定时任务跳过前台执行服务：
     * 处于前台、已授权 Root，或已加入电池优化白名单（Doze 不在 10 秒后切断后台网络）时安全放行。
     */
    internal fun canRunSilentlyWithoutForegroundService(context: Context): Boolean =
        MainActivity.isInForeground ||
            RootAccess.isGranted ||
            ScheduledTaskHealthChecker.inspect(context).ignoringBatteryOptimizations

    private fun acquireBoundedWakeLock(context: Context, timeoutMs: Long): PowerManager.WakeLock? =
        runCatching {
            val pm = context.getSystemService(PowerManager::class.java) ?: return null
            pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Eta:ScheduledTaskRun").apply {
                setReferenceCounted(false)
                acquire(timeoutMs)
            }
        }.getOrNull()

    private fun releaseWakeLockSafely(wakeLock: PowerManager.WakeLock?) {
        if (wakeLock == null) return
        runCatching {
            if (wakeLock.isHeld) wakeLock.release()
        }
    }

    private fun publishActiveTasks() {
        _activeTaskIds.value = activeByTaskId.keys.toSet()
    }
}
