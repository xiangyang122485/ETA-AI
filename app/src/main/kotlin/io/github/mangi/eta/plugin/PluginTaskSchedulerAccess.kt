package io.github.mangi.eta.plugin

import android.content.Context
import io.github.mangi.eta.agent.scheduler.ScheduledTaskRunner
import io.github.mangi.eta.agent.scheduler.ScheduledTaskRuntime
import io.github.mangi.eta.data.model.ScheduledTask
import io.github.mangi.eta.data.repository.ScheduledTaskRepository
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 插件定时任务能力句柄。
 *
 * [runtime] 与 [isBindingActive] 是实例级执行 seam：生产构造不传，[ScheduledTaskRunner]
 * 回落到真实 [io.github.mangi.eta.agent.runtime.ipc.AgentRuntimeClient] 与内核 owner/generation
 * 判定；确定性测试可注入同一真实 Host 的活性判定与受控 runtime，无需静态全局 hook。
 */
internal class PluginTaskSchedulerAccess(
    private val context: Context,
    ownerId: String,
    activationGenerationValue: Long,
    private val grantedCapabilities: () -> Set<String>,
    private val isCurrent: () -> Boolean,
    private val runtime: ScheduledTaskRuntime? = null,
    private val isBindingActive: (() -> Boolean)? = null,
) : PluginTaskSchedulerLease {
    override val ownerId: String = ownerId
    override val activationGeneration: Long = activationGenerationValue
    private val closed = AtomicBoolean(false)
    private val executionCancelled = AtomicBoolean(false)
    private val persistentRevoked = AtomicBoolean(false)

    override suspend fun listTasks(): List<ScheduledTask> {
        checkActive()
        val tasks = ScheduledTaskRepository.pluginTasks(ownerId, context)
        checkActive()
        return tasks
    }

    override suspend fun saveTask(task: ScheduledTask): ScheduledTask {
        checkActive()
        val saved = ScheduledTaskRepository.savePluginTask(
            task = task,
            ownerId = ownerId,
            activationGeneration = activationGeneration,
            grantedCapabilities = grantedCapabilities(),
            isCurrent = { !closed.get() },
            context = context,
        )
        if (!isActive()) {
            ScheduledTaskRepository.disablePluginTasks(ownerId, activationGeneration, context = context)
            throw revoked()
        }
        return saved
    }

    override suspend fun deleteTask(taskId: String): Boolean {
        checkActive()
        val deleted = ScheduledTaskRepository.deletePluginTask(
            taskId,
            ownerId,
            activationGeneration = activationGeneration,
            context = context,
        )
        checkActive()
        return deleted
    }

    override suspend fun triggerTask(taskId: String): PluginTaskScheduler.TriggerResult {
        checkActive()
        if (ScheduledTaskRepository.getPluginTask(taskId, ownerId, context)
                ?.takeIf { it.pluginActivationGeneration == activationGeneration } == null
        ) {
            return PluginTaskScheduler.TriggerResult.NOT_FOUND
        }
        checkActive()
        return when (
            ScheduledTaskRunner.triggerPluginRun(
                context = context,
                taskId = taskId,
                ownerId = ownerId,
                generation = activationGeneration,
                isCurrent = ::isActive,
                runtime = runtime,
                isBindingActive = isBindingActive,
            )
        ) {
            ScheduledTaskRunner.ManualTriggerResult.Started -> PluginTaskScheduler.TriggerResult.STARTED
            ScheduledTaskRunner.ManualTriggerResult.AlreadyRunning -> PluginTaskScheduler.TriggerResult.ALREADY_RUNNING
            ScheduledTaskRunner.ManualTriggerResult.NotFound -> PluginTaskScheduler.TriggerResult.NOT_FOUND
        }
    }

    override fun close() {
        closed.set(true)
        if (executionCancelled.compareAndSet(false, true)) {
            ScheduledTaskRunner.cancelPluginExecution(context, ownerId, activationGeneration)
        }
    }

    override fun revokePersistentTasks() {
        closed.set(true)
        if (persistentRevoked.compareAndSet(false, true)) {
            executionCancelled.set(true)
            ScheduledTaskRunner.revokePluginTasks(context, ownerId, activationGeneration)
        }
    }

    private fun checkActive() {
        if (!isActive()) throw revoked()
    }

    private fun isActive(): Boolean = !closed.get() && isCurrent()

    private fun revoked() = PluginException("PLUGIN_DISABLED", "scheduled task access was revoked")
}
