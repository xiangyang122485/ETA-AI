package io.github.mangi.eta.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.SurfaceTexture
import android.os.SystemClock
import android.view.Surface
import io.github.mangi.eta.agent.device.DeviceBridgeClient
import io.github.mangi.eta.agent.device.RemoteH264Player
import io.github.mangi.eta.data.repository.DeviceSpaceRepository
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking

/**
 * 远程画面探针：在进程内按真实播放器那条路开 H.264 流、解析 Annex-B、开硬解，把每个阶段是否发生落进文件。
 * 用 BroadcastReceiver 而不是 Activity：不抢他的窗口焦点，跑完只留一份读数。
 *
 * adb shell am broadcast -a io.github.mangi.eta.dev.REMOTE_VIDEO_PROBE \
 *   -n io.github.mangi.eta.dev/io.github.mangi.eta.debug.RemoteVideoProbeReceiver
 * 读数：run-as io.github.mangi.eta.dev cat files/remote-video-probe.txt（令牌只记有无，不落盘）
 */
class RemoteVideoProbeReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        val variant = intent.getStringExtra(EXTRA_VARIANT)
        val repointHost = intent.getStringExtra(EXTRA_REPOINT_HOST)
        val repointPort = intent.getIntExtra(EXTRA_REPOINT_PORT, 8765)
        Thread {
            val lines = runCatching {
                when {
                    repointHost != null -> repoint(repointHost, repointPort)
                    variant != null -> variantProbe(context, variant)
                    else -> probe(context)
                }
            }
                .getOrElse {
                    listOf(
                        "probe_failed=${it.javaClass.simpleName}:${it.message}",
                        "stack=${it.stackTrace.take(8).joinToString("|")}",
                    )
                }
            runCatching { File(context.filesDir, OUT_FILE).writeText(lines.joinToString("\n") + "\n") }
            pending.finish()
        }.apply { isDaemon = true }.start()
    }

    private fun repoint(host: String, port: Int): List<String> {
        val out = mutableListOf("started_ms=${System.currentTimeMillis()}")
        val devices = runBlocking { DeviceSpaceRepository.devices() }
        val device = devices.firstOrNull() ?: return out + "result=no_device"
        val updated = runBlocking { DeviceSpaceRepository.updateAddress(device.id, host, port) }
            ?: return out + "result=bad_address"
        out += "device=${updated.name} -> ${updated.host}:${updated.port}"
        val reachable = runCatching { runBlocking { DeviceBridgeClient(updated, DeviceSpaceRepository.token(updated.id).orEmpty()).health() } }
            .getOrNull()
        out += "health=${if (reachable != null) "ok protocol=${reachable.protocol}" else "unreachable"}"
        return out + "result=repointed"
    }

    private fun variantProbe(context: Context, name: String): List<String> {
        val out = mutableListOf("started_ms=${System.currentTimeMillis()}", "variant=$name")
        val devices = runBlocking { DeviceSpaceRepository.devices() }
        val device = devices.firstOrNull() ?: return out + "result=no_device"
        when (name) {
            "latency" -> {
                out += RemoteLatencyProbe.run(context) { text ->
                    runCatching { File(context.filesDir, OUT_FILE).writeText(text + "\n") }
                }
                return out
            }
            "file" -> {
                out += RemoteH264Variants.runFile(context)
                return out
            }
            "file_cross" -> {
                out += RemoteH264Variants.runCross(context)
                return out
            }
            "file_cross_avcc" -> {
                out += RemoteH264Variants.runCross(context, avccPayload = true)
                return out
            }
            "file_cross_avcc_nokey" -> {
                out += RemoteH264Variants.runCross(context, avccPayload = true, markKey = false)
                return out
            }
            "file_mp4buf" -> {
                out += RemoteH264Variants.runMp4Buffered(context)
                return out
            }
            "file_mp4buf_89" -> {
                out += RemoteH264Variants.runMp4Buffered(context, dropLast = 1)
                return out
            }
            "file_mp4loop" -> {
                out += RemoteH264Variants.runCrossMp4Loop(context)
                return out
            }
            "file_cross_avcc_30fps" -> {
                out += RemoteH264Variants.runCross(context, avccPayload = true, ptsStepUs = 33_333L)
                return out
            }
            "file_ml" -> {
                out += RemoteH264Variants.runFileMl(context, "bare")
                return out
            }
            in FILE_ML_MODES -> {
                out += RemoteH264Variants.runFileMl(context, name.substringAfter("file_ml_"))
                return out
            }
            "file_nokey" -> {
                out += RemoteH264Variants.runFileNoKey(context)
                return out
            }
            "file_avcc" -> {
                out += RemoteH264Variants.runFileAvcc(context)
                return out
            }
            "file_mp4_player" -> {
                out += RemoteH264Variants.runMediaPlayer(context, File(context.filesDir, "selfcheck.mp4"), 5_000)
                return out
            }
            "file_mp4" -> {
                out += RemoteH264Variants.runMp4Extract(context, useSurface = false, durationMs = 5_000)
                return out
            }
            "file_mp4_surface" -> {
                out += RemoteH264Variants.runMp4Extract(context, useSurface = true, durationMs = 5_000)
                return out
            }
            "file_mediaplayer" -> {
                out += RemoteH264Variants.runMediaPlayer(context, File(context.filesDir, RemoteH264Variants.FILE_NAME), 5_000)
                return out
            }
            "file_soft" -> {
                out += RemoteH264Variants.runFileNamed(context, "c2.android.avc.decoder", useSurface = false)
                return out
            }
            "file_hw_surface" -> {
                out += RemoteH264Variants.runFileNamed(context, "c2.qti.avc.decoder", useSurface = true)
                return out
            }
            "file_soft_surface" -> {
                out += RemoteH264Variants.runFileNamed(context, "c2.android.avc.decoder", useSurface = true)
                return out
            }
        }
        val token = DeviceSpaceRepository.token(device.id).orEmpty()
        if (token.isBlank()) return out + "result=no_token"
        if (name == "ml" || name.startsWith("ml_")) {
            out += RemoteH264Variants.runLiveMl(DeviceBridgeClient(device, token), name.substringAfter("ml_", "").ifEmpty { "bare" })
            return out
        }
        out += RemoteH264Variants.run(DeviceBridgeClient(device, token), name)
        return out
    }

    private fun probe(context: Context): List<String> {
        val out = mutableListOf("started_ms=${System.currentTimeMillis()}")
        val devices = runBlocking { DeviceSpaceRepository.devices() }
        out += "devices=${devices.size}"
        val device = devices.firstOrNull() ?: return out + "result=no_device"
        val token = DeviceSpaceRepository.token(device.id).orEmpty()
        out += "device=${device.name} host=${device.host}:${device.port} ssh=${device.sshEnabled} token=${if (token.isBlank()) "missing" else "present"}"
        if (token.isBlank()) return out + "result=no_token"
        val client = DeviceBridgeClient(device, token)
        runCatching { runBlocking { client.remoteStatus() } }
            .onSuccess {
                out += "status=${it.width}x${it.height} origin=${it.originX},${it.originY} clients=${it.streamClients}"
            }
            .onFailure { out += "status_error=${it.message}" }

        val texture = SurfaceTexture(0)
        val surface = Surface(texture)
        out += "surface_valid=${surface.isValid}"
        val openedAt = AtomicLong(0)
        val frameAt = AtomicLong(0)
        val failure = AtomicReference<String?>(null)
        val startedAt = SystemClock.elapsedRealtime()
        val stages = java.util.Collections.synchronizedList(mutableListOf<String>())
        val player = RemoteH264Player(
            client = client,
            surface = surface,
            onOpened = { openedAt.compareAndSet(0, SystemClock.elapsedRealtime() - startedAt) },
            onFirstFrame = { frameAt.compareAndSet(0, SystemClock.elapsedRealtime() - startedAt) },
            onEnded = { failure.compareAndSet(null, it ?: "ended") },
            onStage = { stages += "${SystemClock.elapsedRealtime() - startedAt}ms $it" },
        )
        player.start()
        val deadline = startedAt + WAIT_MS
        while (SystemClock.elapsedRealtime() < deadline && frameAt.get() == 0L && failure.get() == null) {
            Thread.sleep(100)
        }
        out += "opened_ms=${openedAt.get()}"
        out += "first_frame_ms=${frameAt.get()}"
        out += "live=${player.isLive()}"
        out += "failure=${failure.get() ?: "none"}"
        out += "waited_ms=${SystemClock.elapsedRealtime() - startedAt}"
        out += stages.toList()

        player.stop()
        runCatching { surface.release() }
        runCatching { texture.release() }
        out += "result=${if (frameAt.get() > 0) "ok" else "no_frame"}"
        return out
    }

    private companion object {
        const val OUT_FILE = "remote-video-probe.txt"
        const val WAIT_MS = 8_000L
        const val EXTRA_VARIANT = "variant"
        const val EXTRA_REPOINT_HOST = "repoint_host"
        const val EXTRA_REPOINT_PORT = "repoint_port"
        val FILE_ML_MODES = listOf("file_ml_bare", "file_ml_sc", "file_ml_fmt", "file_ml_fmt_avcc")
    }
}
