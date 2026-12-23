package io.github.mangi.eta.agent.evolution

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.overlay.promoteLiveUpdate
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.safeLogType
import io.github.mangi.eta.ui.MainActivity

/**
 * 技能建议的悬浮通知。
 *
 * 建议在后台生成，用户可能不在会话页；通知用高优先级渠道，点开进入建议页，
 * 通知上只提供「忽略」——采纳要看清完整方案并在新会话里确认，不适合一步点掉。
 */
internal object AgentEvolutionNotification {

    const val ACTION_DISMISS = "io.github.mangi.eta.action.DISMISS_EVOLUTION_SUGGESTION"
    const val EXTRA_SUGGESTION_ID = "evolution_suggestion_id"

    /** 渠道重要性建好后不可改，悬浮样式必须用新的渠道 id。 */
    private const val CHANNEL = "eta_evolution_suggestion_v2"
    private const val NOTIFICATION_ID = 1110
    private const val REQUEST_CODE_OPEN = 30
    private const val REQUEST_CODE_DISMISS = 31
    private const val MAX_LINE_CHARS = 160

    fun ensureChannel(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL,
                context.getString(R.string.evolution_notification_channel),
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = context.getString(R.string.evolution_notification_channel_description)
                setShowBadge(true)
            },
        )
    }

    fun publish(context: Context, suggestion: EvolutionSkillSuggestion) {
        val manager = context.getSystemService(NotificationManager::class.java)
        runCatching {
            manager.notify(NOTIFICATION_ID, build(context, suggestion))
        }.onFailure {
            AndroidAgentLogger.warn("Evolution suggestion notification failed: type=${it.safeLogType()}")
        }
    }

    fun cancel(context: Context) {
        context.getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID)
    }

    private fun build(context: Context, suggestion: EvolutionSkillSuggestion): Notification {
        val open = PendingIntent.getActivity(
            context, REQUEST_CODE_OPEN,
            Intent(context, MainActivity::class.java)
                .setAction(MainActivity.ACTION_OPEN_EVOLUTION)
                .putExtra(EXTRA_SUGGESTION_ID, suggestion.id),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val title = context.getString(R.string.evolution_notification_suggestion_title)
        val body = context.getString(
            R.string.evolution_notification_suggestion_body,
            suggestion.name.bounded(),
            suggestion.summary.bounded(),
        )
        val builder = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(body)
            .setCategory(Notification.CATEGORY_RECOMMENDATION)
            .setAutoCancel(true)
            .setContentIntent(open)
            .addAction(
                Notification.Action.Builder(
                    null,
                    context.getString(R.string.evolution_notification_dismiss),
                    dismiss(context, suggestion.id),
                ).build(),
            )
        // 建议等你决定：上岛，最多停留十分钟；方案本身留在建议页。
        builder.promoteLiveUpdate(
            context.getString(R.string.evolution_notification_chip),
            bigText = body,
            dwellMs = 10 * 60_000L,
        )
        return builder.build()
    }

    private fun dismiss(context: Context, suggestionId: String): PendingIntent =
        PendingIntent.getBroadcast(
            context, REQUEST_CODE_DISMISS,
            Intent(context, EvolutionSuggestionActionReceiver::class.java)
                .setAction(ACTION_DISMISS)
                // 每一条建议用自己的 data 绑定，旧按钮只作用于旧的那一条。
                .setData(Uri.fromParts("eta-evolution-suggestion", suggestionId, null))
                .putExtra(EXTRA_SUGGESTION_ID, suggestionId),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    private fun String.bounded(): String =
        if (length <= MAX_LINE_CHARS) this else take(MAX_LINE_CHARS) + "…"
}

/** 通知上「忽略」的落点：把这条建议标成已忽略，并按规则进入 30 天抑制期。 */
internal class EvolutionSuggestionActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != AgentEvolutionNotification.ACTION_DISMISS) return
        val id = intent.getStringExtra(AgentEvolutionNotification.EXTRA_SUGGESTION_ID)
            ?.trim().orEmpty()
        if (id.isEmpty()) return
        val appContext = context.applicationContext
        runCatching {
            EvolutionRuntime.createSuggestionStore(appContext).dismiss(id)
            AgentEvolutionNotification.cancel(appContext)
            AndroidAgentLogger.info("Evolution suggestion dismissed from notification")
        }.onFailure {
            AndroidAgentLogger.warn("Evolution suggestion dismiss failed: type=${it.safeLogType()}")
        }
    }
}
