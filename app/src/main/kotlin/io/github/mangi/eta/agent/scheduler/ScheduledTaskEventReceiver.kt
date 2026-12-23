package io.github.mangi.eta.agent.scheduler

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.safeLogType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** 系统事件触发的定时任务：充电、断电、电量低。 */
internal class ScheduledTaskEventReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val eventKey = when (intent?.action) {
            Intent.ACTION_POWER_CONNECTED -> ScheduledTaskEvents.POWER_CONNECTED
            Intent.ACTION_POWER_DISCONNECTED -> ScheduledTaskEvents.POWER_DISCONNECTED
            Intent.ACTION_BATTERY_LOW -> ScheduledTaskEvents.BATTERY_LOW
            else -> return
        }
        val appContext = context.applicationContext
        val pending = goAsync()
        receiverScope.launch {
            try {
                ScheduledTaskRunner.onEventFired(appContext, eventKey)
            } catch (failure: Throwable) {
                AndroidAgentLogger.warn("Scheduled event dispatch failed: type=${failure.safeLogType()}")
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        private val receiverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
