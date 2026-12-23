package io.github.mangi.eta.plugin

import io.github.mangi.eta.data.model.ScheduledTask

interface PluginTaskScheduler : AutoCloseable {
    suspend fun listTasks(): List<ScheduledTask>

    suspend fun saveTask(task: ScheduledTask): ScheduledTask

    suspend fun deleteTask(taskId: String): Boolean

    suspend fun triggerTask(taskId: String): TriggerResult

    override fun close()

    enum class TriggerResult {
        STARTED,
        ALREADY_RUNNING,
        NOT_FOUND,
    }
}

internal interface PluginTaskSchedulerLease : PluginTaskScheduler {
    val ownerId: String
    val activationGeneration: Long

    fun revokePersistentTasks()
}
