package io.github.mangi.eta.agent.voice.tts

import android.content.Context
import io.github.mangi.eta.agent.voice.ReadAloudPlaybackService
import io.github.mangi.eta.data.model.SpeechBroadcastType
import io.github.mangi.eta.data.repository.SpeechSettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * App 级播报：不依附任何页面，通知动作、磁贴、剪贴板/屏幕朗读都走这里。
 * 播放仍由 [SpeechPlaybackController] 承担，出声期间由 [ReadAloudPlaybackService] 保活。
 */
internal object BroadcastSpeechPlayer {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @Volatile
    private var controller: SpeechPlaybackController? = null

    private fun controller(context: Context): SpeechPlaybackController {
        controller?.let { return it }
        synchronized(this) {
            controller?.let { return it }
            val appContext = context.applicationContext
            lateinit var created: SpeechPlaybackController
            created = SpeechPlaybackController(
                context = appContext,
                scope = scope,
                beforePlayback = { ReadAloudPlaybackService.start(appContext) { created.stop() } },
                afterPlayback = { ReadAloudPlaybackService.stop(appContext) },
                interruptOnScreenOff = false,
            )
            controller = created
            return created
        }
    }

    fun speak(context: Context, messageId: String, text: String, type: SpeechBroadcastType) {
        if (text.isBlank()) return
        val player = controller(context)
        ReadAloudPlaybackService.stopActivePlayback()
        scope.launch {
            val settings = SpeechSettingsRepository.settings().applyBroadcastOverrides(type)
            player.speak(messageId, settings.broadcastBody(type, text), settings)
        }
    }

    /** 播放状态；控制器尚未创建时为 null。 */
    val state: StateFlow<SpeechPlaybackState>?
        get() = controller?.state

    fun isSpeaking(messageId: String): Boolean = controller?.state?.value?.messageId == messageId

    fun stop() {
        controller?.stop()
    }
}
