package io.github.mangi.eta.data.repository

import android.content.Context
import androidx.room.withTransaction
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.scheduler.ScheduledTaskAlarmScheduler
import io.github.mangi.eta.agent.scheduler.ScheduledTaskEvents
import io.github.mangi.eta.agent.scheduler.ScheduledTaskScheduleCalculator
import io.github.mangi.eta.core.AppStrings
import io.github.mangi.eta.data.db.EtaDatabase
import io.github.mangi.eta.data.db.ScheduledTaskDao
import io.github.mangi.eta.data.db.ScheduledTaskEntity
import io.github.mangi.eta.data.db.ScheduledTaskRunEntity
import io.github.mangi.eta.data.model.ScheduledTask
import io.github.mangi.eta.data.model.ScheduledTaskCapabilities
import io.github.mangi.eta.data.model.ScheduledTaskDeliveryMode
import io.github.mangi.eta.data.model.ScheduledTaskMisfirePolicy
import io.github.mangi.eta.data.model.ScheduledTaskQuietHours
import io.github.mangi.eta.data.model.ScheduledTaskRun
import io.github.mangi.eta.data.model.ScheduledTaskRunStatus
import io.github.mangi.eta.data.model.ScheduledTaskSchedule
import io.github.mangi.eta.data.model.ScheduledTaskSessionMode
import io.github.mangi.eta.data.model.ScheduledTaskTriggerKind
import io.github.mangi.eta.data.model.ScheduledTaskTriggerSource
import io.github.mangi.eta.data.model.requireValidScheduledTaskOwnership
import io.github.mangi.eta.plugin.PluginCapability
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

internal object ScheduledTaskRepository {
    private const val MAX_PLUGIN_TASKS = 32

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    @Volatile
    private var appContext: Context? = null

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    private fun dao(context: Context? = null): ScheduledTaskDao {
        val ctx = context?.applicationContext ?: appContext
            ?: error("ScheduledTaskRepository 未初始化")
        return EtaDatabase.get(ctx).scheduledTaskDao()
    }

    fun observeTasks(context: Context? = null): Flow<List<ScheduledTask>> =
        dao(context).observeTasks().map { list -> list.map { it.toDomain() } }

    fun observeTask(taskId: String, context: Context? = null): Flow<ScheduledTask?> =
        dao(context).observeTask(taskId).map { it?.toDomain() }

    fun observeRuns(taskId: String, limit: Int = 50, context: Context? = null): Flow<List<ScheduledTaskRun>> =
        dao(context).observeRuns(taskId, limit).map { list -> list.map { it.toDomain() } }

    suspend fun allTasks(context: Context? = null): List<ScheduledTask> =
        dao(context).allTasks().map { it.toDomain() }

    suspend fun getTask(taskId: String, context: Context? = null): ScheduledTask? =
        dao(context).getTask(taskId)?.toDomain()

    suspend fun nextEnabledTask(context: Context? = null): ScheduledTask? =
        dao(context).nextEnabledTask()?.toDomain()

    suspend fun dueTasks(nowMs: Long = System.currentTimeMillis(), context: Context? = null): List<ScheduledTask> =
        dao(context).dueTasks(nowMs).map { it.toDomain() }

    suspend fun listRuns(taskId: String, limit: Int = 50, context: Context? = null): List<ScheduledTaskRun> =
        dao(context).listRuns(taskId, limit).map { it.toDomain() }

    suspend fun getRun(runId: String, context: Context? = null): ScheduledTaskRun? =
        dao(context).getRun(runId)?.toDomain()

    /**
     * 新建或更新定时任务，并自动重算下一次触发时间与系统闹钟。
     *
     * 手动启用或修改排期时会清除旧的自动熔断原因和连续失败计数。
     */
    suspend fun saveTask(
        task: ScheduledTask,
        nowMs: Long = System.currentTimeMillis(),
        defaultZone: ZoneId = ZoneId.systemDefault(),
        rescheduleAlarm: Boolean = true,
        context: Context? = null,
    ): ScheduledTask = saveTaskInternal(task, null, nowMs, defaultZone, rescheduleAlarm, context) { true }

    suspend fun pluginTasks(
        ownerId: String,
        context: Context? = null,
    ): List<ScheduledTask> = dao(context).tasksForPlugin(ownerId).map { it.toDomain() }

    suspend fun getPluginTask(
        taskId: String,
        ownerId: String,
        context: Context? = null,
    ): ScheduledTask? = dao(context).getPluginTask(taskId, ownerId)?.toDomain()

    suspend fun disablePluginTasks(
        ownerId: String,
        activationGeneration: Long,
        nowMs: Long = System.currentTimeMillis(),
        rescheduleAlarm: Boolean = true,
        context: Context? = null,
    ) {
        dao(context).disablePluginTasks(ownerId, activationGeneration, nowMs)
        if (rescheduleAlarm) resolveContext(context)?.let { ScheduledTaskAlarmScheduler.syncNextAlarm(it) }
    }

    suspend fun deletePluginTasks(
        ownerId: String,
        rescheduleAlarm: Boolean = true,
        context: Context? = null,
    ) {
        if (dao(context).deletePluginTasks(ownerId) > 0 && rescheduleAlarm) {
            resolveContext(context)?.let { ScheduledTaskAlarmScheduler.syncNextAlarm(it) }
        }
    }

    suspend fun deletePluginTask(
        taskId: String,
        ownerId: String,
        activationGeneration: Long,
        rescheduleAlarm: Boolean = true,
        context: Context? = null,
    ): Boolean {
        val database = EtaDatabase.get(resolveContext(context) ?: error("ScheduledTaskRepository 未初始化"))
        val d = database.scheduledTaskDao()
        val deleted = database.withTransaction {
            val task = d.getPluginTask(taskId, ownerId) ?: return@withTransaction false
            if (task.pluginActivationGeneration != activationGeneration) return@withTransaction false
            d.deletePluginTask(taskId, ownerId, activationGeneration) > 0
        }
        if (deleted && rescheduleAlarm) resolveContext(context)?.let { ScheduledTaskAlarmScheduler.syncNextAlarm(it) }
        return deleted
    }

    suspend fun savePluginTask(
        task: ScheduledTask,
        ownerId: String,
        activationGeneration: Long,
        grantedCapabilities: Set<String>,
        isCurrent: () -> Boolean,
        nowMs: Long = System.currentTimeMillis(),
        defaultZone: ZoneId = ZoneId.systemDefault(),
        rescheduleAlarm: Boolean = true,
        context: Context? = null,
    ): ScheduledTask {
        requireValidScheduledTaskOwnership(ownerId, activationGeneration)
        require(task.pluginOwnerId == null || task.pluginOwnerId == ownerId) {
            "Scheduled task ownership does not match the plugin"
        }
        check(isCurrent()) { "PLUGIN_DISABLED" }
        if (task.schedule.kind == ScheduledTaskTriggerKind.EVENT || task.schedule.eventKey.isNotBlank()) {
            // 宿主没有实现的事件类型保持原有拒绝码，不因为放开了 EVENT 而顺手放行。
            require(
                task.schedule.kind == ScheduledTaskTriggerKind.EVENT &&
                    task.schedule.eventKey in ScheduledTaskEvents.all,
            ) { "SCHEDULER_EVENT_TRIGGERS_UNAVAILABLE" }
            // 能力门：只有 SCHEDULER 的插件到此为止。事件触发要求 BACKGROUND_EVENTS 在宿主有效授予集合里
            // （该集合由 PluginHost 与清单能力取交集，声明与用户授权缺一不可），且绑定仍然有效
            // （owner 处于启用态且 activationGeneration 匹配）。任意一条不成立即拒绝。
            require(PluginCapability.BACKGROUND_EVENTS in grantedCapabilities && isCurrent()) {
                "SCHEDULER_EVENT_CAPABILITY_DENIED"
            }
        }
        require(taskCapabilitiesAllowed(task, grantedCapabilities)) {
            "SCHEDULER_TASK_CAPABILITY_DENIED"
        }
        return saveTaskInternal(
            task,
            ownerId to activationGeneration,
            nowMs,
            defaultZone,
            rescheduleAlarm,
            context,
            isCurrent,
        )
    }

    private suspend fun saveTaskInternal(
        task: ScheduledTask,
        pluginOwner: Pair<String, Long>?,
        nowMs: Long,
        defaultZone: ZoneId,
        rescheduleAlarm: Boolean,
        context: Context?,
        isCurrent: () -> Boolean,
    ): ScheduledTask {
        val appContext = resolveContext(context) ?: error("ScheduledTaskRepository 未初始化")
        val db = EtaDatabase.get(appContext)
        val taskDao = db.scheduledTaskDao()
        val normalizedId = task.id.ifBlank { UUID.randomUUID().toString() }
        val normalized = db.withTransaction {
            check(isCurrent()) { "PLUGIN_DISABLED" }
            val existing = taskDao.getTask(normalizedId)?.toDomain()
            if (pluginOwner == null) {
                require(
                    if (existing == null) {
                        task.pluginOwnerId == null && task.pluginActivationGeneration == null
                    } else {
                        task.pluginOwnerId == existing.pluginOwnerId &&
                            task.pluginActivationGeneration == existing.pluginActivationGeneration
                    },
                ) { "Scheduled task ownership cannot be changed through saveTask" }
                if (existing?.pluginOwnerId != null) {
                    require(!task.enabled || existing.enabled) {
                        "A plugin-owned task must be re-enabled by its current plugin activation"
                    }
                }
            } else {
                if (existing == null) {
                    require(task.pluginOwnerId == null || task.pluginOwnerId == pluginOwner.first) {
                        "Scheduled task belongs to a different plugin"
                    }
                    require(taskDao.countPluginTasks(pluginOwner.first) < MAX_PLUGIN_TASKS) {
                        "PLUGIN_TASK_LIMIT_EXCEEDED"
                    }
                } else {
                    require(existing.pluginOwnerId == pluginOwner.first) {
                        "Scheduled task belongs to a different plugin"
                    }
                }
            }
            val dedicatedKey = if (task.sessionMode == ScheduledTaskSessionMode.DEDICATED) {
                task.dedicatedConversationKey?.takeIf { it.isNotBlank() }
                    ?: existing?.dedicatedConversationKey?.takeIf { it.isNotBlank() }
                    ?: "task-$normalizedId"
            } else {
                task.dedicatedConversationKey
            }
            val nextRunAt = if (task.enabled) {
                ScheduledTaskScheduleCalculator.computeNextRunAt(
                    schedule = task.schedule,
                    afterMs = nowMs,
                    quietHours = task.quietHours,
                    defaultZone = defaultZone,
                )
            } else {
                null
            }
            val effectiveEnabled = if (task.schedule.kind == ScheduledTaskTriggerKind.ONCE && task.enabled && nextRunAt == null) {
                false
            } else {
                task.enabled
            }
            task.copy(
                id = normalizedId,
                name = task.name.trim(),
                prompt = task.prompt.trim(),
                enabled = effectiveEnabled,
                dedicatedConversationKey = dedicatedKey,
                timeoutSeconds = task.timeoutSeconds.coerceIn(
                    ScheduledTask.MIN_TIMEOUT_SECONDS,
                    ScheduledTask.MAX_TIMEOUT_SECONDS,
                ),
                misfireWindowMinutes = task.misfireWindowMinutes.coerceIn(5, 24 * 60),
                memo = task.memo.take(ScheduledTask.MAX_MEMO_CHARS),
                nextRunAt = if (effectiveEnabled) nextRunAt else null,
                consecutiveFailures = if (effectiveEnabled) 0 else task.consecutiveFailures,
                autoDisabledReason = if (effectiveEnabled) null else task.autoDisabledReason,
                createdAt = existing?.createdAt?.takeIf { it > 0L } ?: task.createdAt.takeIf { it > 0L } ?: nowMs,
                updatedAt = nowMs,
                pluginOwnerId = existing?.pluginOwnerId ?: pluginOwner?.first,
                pluginActivationGeneration = pluginOwner?.second ?: existing?.pluginActivationGeneration,
            ).also {
                requireValidScheduledTaskOwnership(it.pluginOwnerId, it.pluginActivationGeneration)
                taskDao.upsertTask(it.toEntity())
            }
        }
        if (!isCurrent() && pluginOwner != null) {
            taskDao.disablePluginTasks(pluginOwner.first, pluginOwner.second, System.currentTimeMillis())
            if (rescheduleAlarm) ScheduledTaskAlarmScheduler.syncNextAlarm(appContext)
            throw IllegalStateException("PLUGIN_DISABLED")
        }
        if (rescheduleAlarm) ScheduledTaskAlarmScheduler.syncNextAlarm(appContext)
        return normalized
    }

    suspend fun setEnabled(
        taskId: String,
        enabled: Boolean,
        nowMs: Long = System.currentTimeMillis(),
        defaultZone: ZoneId = ZoneId.systemDefault(),
        rescheduleAlarm: Boolean = true,
        context: Context? = null,
    ): ScheduledTask? {
        val current = getTask(taskId, context) ?: return null
        val updated = current.copy(
            enabled = enabled,
            consecutiveFailures = if (enabled) 0 else current.consecutiveFailures,
            autoDisabledReason = if (enabled) null else current.autoDisabledReason,
        )
        return saveTask(
            task = updated,
            nowMs = nowMs,
            defaultZone = defaultZone,
            rescheduleAlarm = rescheduleAlarm,
            context = context,
        )
    }

    suspend fun updateMemo(
        taskId: String,
        memo: String,
        nowMs: Long = System.currentTimeMillis(),
        context: Context? = null,
    ): Boolean {
        val current = getTask(taskId, context) ?: return false
        val trimmed = memo.trim().take(ScheduledTask.MAX_MEMO_CHARS)
        dao(context).updateMemo(current.id, trimmed, nowMs)
        return true
    }

    suspend fun deleteTask(
        taskId: String,
        rescheduleAlarm: Boolean = true,
        context: Context? = null,
    ) {
        dao(context).deleteTask(taskId)
        if (rescheduleAlarm) {
            resolveContext(context)?.let { ScheduledTaskAlarmScheduler.syncNextAlarm(it) }
        }
    }

    suspend fun recordRunStarted(
        run: ScheduledTaskRun,
        advanceSchedule: Boolean = true,
        context: Context? = null,
        expectedPluginOwnerId: String? = null,
        expectedPluginActivationGeneration: Long? = null,
        isCurrentBinding: (() -> Boolean)? = null,
    ): Boolean {
        val d = dao(context)
        return EtaDatabase.get(resolveContext(context) ?: error("ScheduledTaskRepository 未初始化")).withTransaction {
            val current = d.getTask(run.taskId)?.toDomain() ?: return@withTransaction false
            if (expectedPluginOwnerId != null &&
                (current.pluginOwnerId != expectedPluginOwnerId ||
                    current.pluginActivationGeneration != expectedPluginActivationGeneration ||
                    isCurrentBinding?.invoke() == false)
            ) return@withTransaction false
            d.upsertRun(run.toEntity())
            // 认领即推进排期：执行期间主闹钟即使再次醒来，也不会把同一个运行中的任务当成新到期任务重复触发。
            val claimedNextRunAt = if (current.enabled && advanceSchedule) {
                ScheduledTaskScheduleCalculator.computeNextRunAt(
                    schedule = current.schedule,
                    afterMs = maxOf(run.startedAt, run.scheduledForAt ?: run.startedAt),
                    quietHours = current.quietHours,
                    defaultZone = ZoneId.systemDefault(),
                )
            } else {
                current.nextRunAt
            }
            d.upsertTask(
                current.copy(
                    lastRunAt = run.startedAt,
                    lastStatus = ScheduledTaskRunStatus.RUNNING,
                    nextRunAt = claimedNextRunAt,
                    updatedAt = run.startedAt,
                ).toEntity()
            )
            true
        }
    }

    /**
     * 提交单次执行结果，更新任务状态、推进下一次触发时间，并在连续失败达阈值时自动熔断暂停。
     *
     * 返回更新后的任务快照（含是否触发了自动熔断）。
     */
    suspend fun recordRunFinished(
        run: ScheduledTaskRun,
        advanceSchedule: Boolean,
        nowMs: Long = System.currentTimeMillis(),
        defaultZone: ZoneId = ZoneId.systemDefault(),
        rescheduleAlarm: Boolean = true,
        context: Context? = null,
        expectedPluginOwnerId: String? = null,
        expectedPluginActivationGeneration: Long? = null,
        isCurrentBinding: (() -> Boolean)? = null,
    ): FinishedRunCommit? {
        val d = dao(context)
        val commit = EtaDatabase.get(resolveContext(context) ?: error("ScheduledTaskRepository 未初始化")).withTransaction {
            val current = d.getTask(run.taskId)?.toDomain()
            if (current == null) {
                if (run.status == ScheduledTaskRunStatus.CANCELLED) d.upsertRun(run.toEntity())
                return@withTransaction null
            }
            if (expectedPluginOwnerId != null &&
                (current.pluginOwnerId != expectedPluginOwnerId ||
                    current.pluginActivationGeneration != expectedPluginActivationGeneration ||
                    isCurrentBinding?.invoke() == false)
            ) {
                if (run.status == ScheduledTaskRunStatus.CANCELLED) {
                    d.upsertRun(run.toEntity())
                    d.trimRuns(run.taskId, keepCount = 100)
                }
                return@withTransaction null
            }
            d.upsertRun(run.toEntity())
            d.trimRuns(run.taskId, keepCount = 100)

            val nextFailures = when {
            run.status.isSuccess -> 0
            run.status.countsAsFailure -> current.consecutiveFailures + 1
            else -> current.consecutiveFailures
        }
        val autoDisabled = run.status.countsAsFailure &&
            current.enabled &&
            nextFailures >= ScheduledTask.MAX_CONSECUTIVE_FAILURES
        val autoDisableReason = if (autoDisabled) {
            AppStrings.quantity(
                R.plurals.scheduled_auto_disabled_consecutive_failures,
                nextFailures,
                "连续失败 %1\$d 次，已自动暂停以避免反复耗电与重试",
                "连续失败 %1\$d 次，已自动暂停以避免反复耗电与重试",
                nextFailures,
            )
        } else if (run.status.isSuccess) {
            null
        } else {
            current.autoDisabledReason
        }

        val isOneShotFinished = advanceSchedule &&
            current.schedule.kind == ScheduledTaskTriggerKind.ONCE &&
            run.status != ScheduledTaskRunStatus.RUNNING
        val nextEnabled = when {
            autoDisabled -> false
            isOneShotFinished -> false
            else -> current.enabled
        }
        // 排期已在 recordRunStarted 认领时推进；这里只收敛终态、熔断与一次性任务开关，避免重复推进或回退。
        val nextRunAt = when {
            !nextEnabled -> null
            else -> current.nextRunAt
        }
        val updatedTask = current.copy(
            enabled = nextEnabled,
            nextRunAt = nextRunAt,
            lastRunAt = run.finishedAt ?: nowMs,
            lastStatus = run.status,
            lastSummary = run.summary.take(300),
            consecutiveFailures = nextFailures,
            autoDisabledReason = autoDisableReason,
            updatedAt = nowMs,
        )
        d.upsertTask(updatedTask.toEntity())
        FinishedRunCommit(task = updatedTask, autoDisabledNow = autoDisabled)
        }
        if (rescheduleAlarm) resolveContext(context)?.let { ScheduledTaskAlarmScheduler.syncNextAlarm(it) }
        return commit
    }

    /** 进程重启或系统时间/时区变化时，清理上次进程残留的 running 状态并重算所有已启用任务的下次触发点。 */
    suspend fun reconcileAfterRestartOrClockChange(
        nowMs: Long = System.currentTimeMillis(),
        defaultZone: ZoneId = ZoneId.systemDefault(),
        recomputeAllSchedules: Boolean = false,
        rescheduleAlarm: Boolean = true,
        context: Context? = null,
    ) {
        val d = dao(context)
        val interruptedSummary = AppStrings.get(
            R.string.scheduled_run_interrupted_process_exit,
            "执行期间应用进程退出，任务已中断",
        )
        val dangling = d.runningRuns()
        dangling.forEach { entity ->
            d.upsertRun(
                entity.copy(
                    status = ScheduledTaskRunStatus.FAILED.wireValue,
                    finishedAt = nowMs,
                    summary = entity.summary.ifBlank { interruptedSummary },
                )
            )
        }
        val tasks = d.allTasks().map { it.toDomain() }
        tasks.forEach { task ->
            val wasRunning = task.lastStatus == ScheduledTaskRunStatus.RUNNING
            var updated = if (wasRunning) {
                task.copy(
                    lastStatus = ScheduledTaskRunStatus.FAILED,
                    lastSummary = task.lastSummary.ifBlank { interruptedSummary },
                    updatedAt = nowMs,
                )
            } else {
                task
            }
            if (updated.enabled) {
                val shouldRecompute = recomputeAllSchedules || updated.nextRunAt == null
                if (shouldRecompute) {
                    val recomputed = ScheduledTaskScheduleCalculator.computeNextRunAt(
                        schedule = updated.schedule,
                        afterMs = nowMs,
                        quietHours = updated.quietHours,
                        defaultZone = defaultZone,
                    )
                    updated = if (recomputed == null && updated.schedule.kind == ScheduledTaskTriggerKind.ONCE) {
                        updated.copy(enabled = false, nextRunAt = null, updatedAt = nowMs)
                    } else {
                        updated.copy(nextRunAt = recomputed, updatedAt = nowMs)
                    }
                }
            }
            if (updated != task) {
                d.upsertTask(updated.toEntity())
            }
        }
        if (rescheduleAlarm) {
            resolveContext(context)?.let { ScheduledTaskAlarmScheduler.syncNextAlarm(it) }
        }
    }

    data class FinishedRunCommit(
        val task: ScheduledTask,
        val autoDisabledNow: Boolean,
    )

    private fun taskCapabilitiesAllowed(task: ScheduledTask, grants: Set<String>): Boolean =
        (!task.capabilities.browserTools || PluginCapability.AGENT_TOOLS in grants) &&
            (!(task.capabilities.deviceReadTools || task.capabilities.deviceActionTools) || PluginCapability.DEVICE in grants) &&
            (!task.capabilities.deviceActionTools || PluginCapability.UI_AUTOMATION in grants) &&
            (!task.capabilities.terminalTools || PluginCapability.TERMINAL in grants) &&
            (!task.capabilities.mcpTools || PluginCapability.MCP in grants) &&
            (!task.capabilities.guiTools || PluginCapability.UI_AUTOMATION in grants)

    private fun resolveContext(context: Context?): Context? =
        context?.applicationContext ?: appContext

    private fun ScheduledTaskEntity.toDomain(): ScheduledTask {
        val kind = ScheduledTaskTriggerKind.fromWireValue(triggerKind)
        val parsedSchedule = runCatching {
            json.decodeFromString<ScheduledTaskSchedule>(scheduleJson)
        }.getOrElse { ScheduledTaskSchedule(kind = kind) }.copy(kind = kind)
        val parsedQuietHours = runCatching {
            json.decodeFromString<ScheduledTaskQuietHours>(quietHoursJson)
        }.getOrElse { ScheduledTaskQuietHours() }
        val parsedCaps = runCatching {
            json.decodeFromString<ScheduledTaskCapabilities>(capabilitiesJson)
        }.getOrElse { ScheduledTaskCapabilities() }
        return ScheduledTask(
            id = id,
            name = name,
            prompt = prompt,
            enabled = enabled,
            schedule = parsedSchedule,
            misfirePolicy = ScheduledTaskMisfirePolicy.fromWireValue(misfirePolicy),
            misfireWindowMinutes = misfireWindowMinutes,
            quietHours = parsedQuietHours,
            deliveryMode = ScheduledTaskDeliveryMode.fromWireValue(deliveryMode),
            showRunningNotification = showRunningNotification,
            sessionMode = ScheduledTaskSessionMode.fromWireValue(sessionMode),
            dedicatedConversationKey = dedicatedConversationKey,
            modelId = modelId,
            reasoningEffort = reasoningEffort,
            roleId = roleId,
            capabilities = parsedCaps,
            timeoutSeconds = timeoutSeconds,
            memo = memo,
            memoUpdatedAt = memoUpdatedAt,
            nextRunAt = nextRunAt,
            lastRunAt = lastRunAt,
            lastStatus = lastStatus?.let(ScheduledTaskRunStatus::fromWireValue),
            lastSummary = lastSummary,
            consecutiveFailures = consecutiveFailures,
            autoDisabledReason = autoDisabledReason,
            createdAt = createdAt,
            updatedAt = updatedAt,
            pluginOwnerId = pluginOwnerId,
            pluginActivationGeneration = pluginActivationGeneration,
        )
    }

    private fun ScheduledTask.toEntity(): ScheduledTaskEntity =
        ScheduledTaskEntity(
            id = id,
            name = name,
            prompt = prompt,
            enabled = enabled,
            triggerKind = schedule.kind.wireValue,
            scheduleJson = json.encodeToString(schedule),
            misfirePolicy = misfirePolicy.wireValue,
            misfireWindowMinutes = misfireWindowMinutes,
            quietHoursJson = json.encodeToString(quietHours),
            deliveryMode = deliveryMode.wireValue,
            showRunningNotification = showRunningNotification,
            sessionMode = sessionMode.wireValue,
            dedicatedConversationKey = dedicatedConversationKey,
            modelId = modelId,
            reasoningEffort = reasoningEffort,
            roleId = roleId,
            capabilitiesJson = json.encodeToString(capabilities),
            timeoutSeconds = timeoutSeconds,
            memo = memo,
            memoUpdatedAt = memoUpdatedAt,
            nextRunAt = nextRunAt,
            lastRunAt = lastRunAt,
            lastStatus = lastStatus?.wireValue,
            lastSummary = lastSummary,
            consecutiveFailures = consecutiveFailures,
            autoDisabledReason = autoDisabledReason,
            createdAt = createdAt,
            updatedAt = updatedAt,
            pluginOwnerId = pluginOwnerId,
            pluginActivationGeneration = pluginActivationGeneration,
        )

    private fun ScheduledTaskRunEntity.toDomain(): ScheduledTaskRun =
        ScheduledTaskRun(
            id = id,
            taskId = taskId,
            triggerSource = ScheduledTaskTriggerSource.fromWireValue(triggerSource),
            scheduledForAt = scheduledForAt,
            startedAt = startedAt,
            finishedAt = finishedAt,
            status = ScheduledTaskRunStatus.fromWireValue(status),
            summary = summary,
            notified = notified,
            archiveConversationKey = archiveConversationKey,
            modelLabel = modelLabel,
        )

    private fun ScheduledTaskRun.toEntity(): ScheduledTaskRunEntity =
        ScheduledTaskRunEntity(
            id = id,
            taskId = taskId,
            triggerSource = triggerSource.wireValue,
            scheduledForAt = scheduledForAt,
            startedAt = startedAt,
            finishedAt = finishedAt,
            status = status.wireValue,
            summary = summary,
            notified = notified,
            archiveConversationKey = archiveConversationKey,
            modelLabel = modelLabel,
        )
}
