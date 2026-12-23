package io.github.mangi.eta.agent.voice.audio

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import io.github.mangi.eta.R
import io.github.mangi.eta.core.AppStrings
import java.io.Closeable
import kotlinx.coroutines.CancellationException

/** 只协调本进程的录音和播放；所有入口共用一个租约，资源仍由入口生命周期持有。 */
/**
 * [interruptOnScreenOff] 为 false 时锁屏不打断：聊天朗读需要在锁屏和后台继续，
 * 录音与助手浮窗仍随熄屏结束。
 */
internal class SpeechAudioLease(
    private val context: Context,
    private val interruptOnScreenOff: Boolean = true,
    private val interrupt: () -> Unit,
) : Closeable {
    private val manager = context.getSystemService(AudioManager::class.java)
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        // 与 SpeechPcmOutput 一致走媒体流；焦点属性应匹配实际播放属性。
        .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
        // 焦点回调的三个负值不是一回事：CAN_DUCK 只要求压低音量，按 `change < 0` 一刀切会让一条
        // 导航播报或提示音把整篇朗读永久掐掉（interrupt 走的是 stop，不会再起来）。
        .setOnAudioFocusChangeListener({ change ->
            if (speechFocusChangeInterrupts(change) && current === this) interrupt()
        }, Handler(Looper.getMainLooper()))
        .build()
    private var registered = false
    private var focused = false
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) { if (current === this@SpeechAudioLease) interrupt() }
    }

    fun acquire(playback: Boolean, beforeFocus: () -> Unit = {}) {
        current?.interrupt?.invoke()
        current = this
        try {
            context.registerReceiver(receiver, IntentFilter().apply {
                addAction(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
                if (interruptOnScreenOff) addAction(Intent.ACTION_SCREEN_OFF)
            }, Context.RECEIVER_NOT_EXPORTED)
            registered = true
            if (playback) requestPlaybackFocus(beforeFocus)
        } catch (error: RuntimeException) {
            close()
            throw error
        }
    }

    fun requestPlaybackFocus(beforeFocus: () -> Unit = {}) {
        if (current !== this) throw CancellationException("Speech owner replaced")
        beforeFocus()
        focused = manager.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        if (!focused) {
            throw SpeechFailure(
                SpeechErrorCode.AUDIO,
                AppStrings.get(R.string.voice_i18n_audio_focus_unavailable, "当前无法获得音频焦点，请稍后重试"),
            )
        }
    }

    override fun close() {
        if (registered) context.unregisterReceiver(receiver)
        registered = false
        if (focused) manager.abandonAudioFocusRequest(focus)
        focused = false
        if (current === this) current = null
    }

    private companion object { var current: SpeechAudioLease? = null }
}

/**
 * 焦点变化的哪几档该结束当前的录音/朗读。
 *
 * `AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK`（-3）的语义是「继续播，但让音量」——按 `change < 0`
 * 一刀切时，一条导航播报就能把整篇朗读永久掐掉（结束的是 stop，没有续播）。
 * `AUDIOFOCUS_LOSS`（-1）不再归还焦点、`AUDIOFOCUS_LOSS_TRANSIENT`（-2）本实现没有暂停后恢复的能力，
 * 这两档仍然结束播放。
 */
internal fun speechFocusChangeInterrupts(change: Int): Boolean =
    change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
