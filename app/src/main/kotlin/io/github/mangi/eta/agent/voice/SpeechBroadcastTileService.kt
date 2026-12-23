package io.github.mangi.eta.agent.voice

import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.voice.tts.BroadcastSpeechPlayer
import io.github.mangi.eta.data.model.SpeechSettings
import io.github.mangi.eta.data.model.broadcastMaster
import io.github.mangi.eta.data.model.migrateLegacyBroadcasts
import io.github.mangi.eta.data.model.withBroadcastMaster
import io.github.mangi.eta.data.repository.SpeechSettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** 快捷设置磁贴：只切换播报总开关；关闭时顺手停掉正在进行的朗读。 */
class SpeechBroadcastTileService : TileService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onStartListening() {
        scope.launch { render(SpeechSettingsRepository.settings()) }
    }

    override fun onClick() {
        scope.launch {
            val current = SpeechSettingsRepository.settings()
            val next = current.migrateLegacyBroadcasts().withBroadcastMaster(!current.broadcastMaster)
            SpeechSettingsRepository.save(next)
            if (!next.broadcastMaster) BroadcastSpeechPlayer.stop()
            render(next)
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun render(settings: SpeechSettings) {
        val tile = qsTile ?: return
        val enabled = settings.broadcastMaster
        tile.state = if (enabled) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = getString(R.string.speech_broadcast_tile_label)
        tile.subtitle = getString(
            if (enabled) R.string.speech_broadcast_tile_on else R.string.speech_broadcast_tile_off,
        )
        tile.updateTile()
    }
}
