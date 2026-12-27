package io.github.mangi.eta.plugin

import android.content.Context
import android.media.MediaPlayer
import android.util.Base64
import org.json.JSONObject
import java.io.File

/**
 * DSH Go `audio` 即时效果播放器。
 * 只播放插件经 `dshgo.media` 返回的受控音频字节（写入应用私有缓存后交给 MediaPlayer）。
 */
object DshGoMediaPlayer {
    private var player: MediaPlayer? = null

    @Synchronized
    fun stop() {
        runCatching { player?.stop() }
        runCatching { player?.release() }
        player = null
    }

    /** 返回 true 表示这是 audio 效果并已被处理。 */
    fun handleEffect(context: Context, ownerId: String, pluginId: String, effect: JSONObject): Boolean {
        if (effect.optString("type") != "audio") return false
        val op = effect.optString("op")
        if (op == "stop") {
            stop()
            return true
        }
        if (op != "play") return true
        val src = effect.optString("src")
        if (!src.startsWith("media:")) return true
        val mediaId = src.removePrefix("media:")
        val key = effect.optString("key").takeIf { it.isNotBlank() }
        val appContext = context.applicationContext
        Thread({
            runCatching {
                val result = DshGoNativeBridge.media(ownerId, pluginId, mediaId, key = key)
                val payload = result.optString("base64")
                if (payload.isBlank()) return@runCatching
                val bytes = Base64.decode(payload, Base64.DEFAULT)
                if (bytes.isEmpty() || bytes.size > 16 * 1024 * 1024) return@runCatching
                val file = File(appContext.cacheDir, "dshgo-media-play.bin")
                file.writeBytes(bytes)
                stop()
                val created = MediaPlayer()
                created.setDataSource(file.absolutePath)
                created.prepare()
                created.setOnCompletionListener {
                    stop()
                    runCatching { file.delete() }
                }
                created.setOnErrorListener { _, _, _ ->
                    stop()
                    runCatching { file.delete() }
                    true
                }
                synchronized(this) { player = created }
                created.start()
            }
        }, "eta-dshgo-media").start()
        return true
    }
}
