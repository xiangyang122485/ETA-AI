package io.github.mangi.eta.agent.voice

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.voice.tts.BroadcastSpeechPlayer
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.safeLogType
import io.github.mangi.eta.data.model.SpeechBroadcastType
import io.github.mangi.eta.data.model.broadcastActive
import io.github.mangi.eta.data.repository.SpeechSettingsRepository
import io.github.mangi.eta.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

/**
 * 聊天朗读的前台播放服务：只在实际出声期间存在，让 App 退到后台或锁屏后朗读不被系统冻结。
 * 播放本身仍由聊天页的控制器持有；通知上的“停止”经 [onStopRequested] 交回控制器。
 * 带 [ACTION_SPEAK_TEXT] 启动时先播报通知等外部来源的文本，播完或失败即自行停止。
 */
internal class ReadAloudPlaybackService : Service() {
    private var speakScope: CoroutineScope? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            onStopRequested?.invoke()
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            startForeground(NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } catch (failure: RuntimeException) {
            // 前台资格被拒时朗读仍在前台继续，只是退到后台可能被系统暂停。
            AndroidAgentLogger.warn("Read-aloud foreground failed: type=${failure.safeLogType()}")
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_SPEAK_TEXT) {
            speakText(intent.getStringExtra(EXTRA_TEXT).orEmpty(), intent.getStringExtra(EXTRA_TYPE))
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        speakScope?.cancel()
        speakScope = null
        super.onDestroy()
    }

    private fun speakText(text: String, typeName: String?) {
        if (text.isBlank()) {
            stopSelf()
            return
        }
        val type = SpeechBroadcastType.entries.firstOrNull { it.name == typeName }
            ?: SpeechBroadcastType.NOTIFICATION
        val messageId = "broadcast:${type.name}"
        // 同一时间只留一路朗读；聊天页正在读时先让它停下。
        stopActivePlayback()
        BroadcastSpeechPlayer.speak(this, messageId, text, type)
        // 播放结束或失败都要收起通知；从没见过 loading 就直接结束的，视为根本没开播。
        speakScope?.cancel()
        speakScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).also { scope ->
            scope.launch {
                var started = false
                BroadcastSpeechPlayer.state?.collect { state ->
                    if (state.messageId != null || state.loading) {
                        started = true
                    } else if (started) {
                        stopSelf()
                    }
                }
            }
        }
    }


    private fun notification(): Notification {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.read_aloud_channel), NotificationManager.IMPORTANCE_LOW),
        )
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this, 0,
            Intent(this, ReadAloudPlaybackService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(0xFF4285F4.toInt())
            .setContentTitle(getString(R.string.read_aloud_notification_title))
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_TRANSPORT)
            .addAction(Notification.Action.Builder(null, getString(R.string.speech_read_stop), stop).build())
            .build()
    }

    companion object {
        private const val ACTION_STOP = "io.github.mangi.eta.action.STOP_READ_ALOUD"
        private const val ACTION_SPEAK_TEXT = "io.github.mangi.eta.action.SPEAK_TEXT"
        private const val EXTRA_TEXT = "io.github.mangi.eta.extra.SPEAK_TEXT"
        private const val EXTRA_TYPE = "io.github.mangi.eta.extra.SPEAK_TYPE"
        private const val CHANNEL = "eta_read_aloud"
        private const val NOTIFICATION_ID = 4204

        /** 当前朗读的停止入口；同一时间只有一个朗读，后开始的会替换前一个。 */
        @Volatile private var onStopRequested: (() -> Unit)? = null

        /** 在用户点击朗读后的出声时刻调用，此时 App 仍在前台，可以启动前台服务。 */
        fun start(context: Context, onStop: () -> Unit) {
            onStopRequested = onStop
            try {
                context.startForegroundService(Intent(context, ReadAloudPlaybackService::class.java))
            } catch (failure: RuntimeException) {
                AndroidAgentLogger.warn("Read-aloud service start rejected: type=${failure.safeLogType()}")
            }
        }

        fun stop(context: Context) {
            onStopRequested = null
            context.stopService(Intent(context, ReadAloudPlaybackService::class.java))
        }

        /** 已经在读的另一路朗读（聊天页等）；没有或无来源时为空操作。 */
        fun stopActivePlayback() {
            val previous = onStopRequested ?: return
            onStopRequested = null
            previous()
        }

        /** 通知等外部入口的「朗读」动作；点击属于用户操作，允许直接起前台服务。 */
        fun speakText(context: Context, text: String, type: SpeechBroadcastType) {
            val intent = Intent(context, ReadAloudPlaybackService::class.java)
                .setAction(ACTION_SPEAK_TEXT)
                .putExtra(EXTRA_TEXT, text)
                .putExtra(EXTRA_TYPE, type.name)
            try {
                context.startForegroundService(intent)
            } catch (failure: RuntimeException) {
                AndroidAgentLogger.warn("Read-aloud speak start rejected: type=${failure.safeLogType()}")
            }
        }

        /** 通知上的「朗读」按钮；该类型没启用时返回 null，调用方直接跳过。 */
        fun readAction(
            context: Context,
            requestCode: Int,
            text: String,
        ): Notification.Action? {
            if (text.isBlank()) return null
            val settings = SpeechSettingsRepository.settingsSnapshot() ?: return null
            if (!settings.broadcastActive(SpeechBroadcastType.NOTIFICATION)) return null
            val intent = Intent(context, ReadAloudPlaybackService::class.java)
                .setAction(ACTION_SPEAK_TEXT)
                .putExtra(EXTRA_TEXT, text)
                .putExtra(EXTRA_TYPE, SpeechBroadcastType.NOTIFICATION.name)
            val pending = PendingIntent.getForegroundService(
                context,
                requestCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            return Notification.Action.Builder(
                null,
                context.getString(R.string.speech_broadcast_action_read),
                pending,
            ).build()
        }
    }
}
