package io.github.mangi.eta.debug

import android.content.Context
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.SystemClock
import io.github.mangi.eta.agent.device.DeviceBridgeClient
import io.github.mangi.eta.data.repository.DeviceSpaceRepository
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.json.JSONObject

/**
 * 端到端延迟探针：电脑全屏画一条按系统时钟扫过屏幕的白条，手机后台解码后读白条位置，
 * 反推这一帧是哪一刻拍下的，再与它被解出来的时刻相减。时间基准用桥 /health 的毫秒
 * 时间戳对齐（往返最短的一次采样），所以不用手抄两边的钟。
 *
 * 解码器在本进程里直接吃 Annex-B、读 YUV 输出平面；真播放器的 Surface 渲染路径
 * 在部分厂商解码器上不给 CPU 访问 ImageReader 平面（nativeCreatePlanes 直接中止进程），
 * 探针因此不走 Surface——测到的是「采集→解码出图」，比屏幕合成少不到一帧。
 */
internal object RemoteLatencyProbe {

    private const val CYCLE_MS = 2000L
    private const val RUN_MS = 15_000L
    private const val MAX_SAMPLE_MS = 1500L

    fun run(context: Context, progress: ((String) -> Unit)? = null): List<String> {
        val out = mutableListOf("probe=latency")
        fun stage(line: String) {
            out += line
            progress?.invoke(out.joinToString("\n"))
        }

        val devices = runBlocking { DeviceSpaceRepository.devices() }
        val device = devices.firstOrNull() ?: return out + "result=no_device"
        val token = DeviceSpaceRepository.token(device.id).orEmpty()
        if (token.isBlank()) return out + "result=no_token"

        val offset = clockOffsetMs(device.baseUrl) ?: return out + "result=no_clock"
        stage("clock_offset_ms=$offset")

        val client = DeviceBridgeClient(device, token)
        val tunnel = client.openH264()
        stage("opened encoder=${tunnel.encoder} ${tunnel.width}x${tunnel.height}")

        val decoder = MediaCodec.createDecoderByType("video/avc")
        val format = MediaFormat.createVideoFormat("video/avc", tunnel.width ?: 1920, tunnel.height ?: 1080)
        runCatching { format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1) }
        decoder.configure(format, null, null, 0)
        decoder.start()
        stage("decoder started")

        val samples = java.util.Collections.synchronizedList(mutableListOf<Long>())
        var frames = 0
        var barMisses = 0
        var decodeErrors = 0
        val aq = LinkedBlockingQueue<ByteArray>()
        val stopped = java.util.concurrent.atomic.AtomicBoolean(false)

        val reader = Thread({ readAccessUnits(tunnel.input, aq, stopped) }, "eta-latency-reader").apply {
            isDaemon = true
            start()
        }

        val startedAt = SystemClock.elapsedRealtime()
        val info = MediaCodec.BufferInfo()
        try {
            while (SystemClock.elapsedRealtime() - startedAt < RUN_MS) {
                val au = aq.poll(200, TimeUnit.MILLISECONDS)
                if (au != null) {
                    val inIndex = decoder.dequeueInputBuffer(10_000)
                    if (inIndex >= 0) {
                        val fed = runCatching {
                            val inBuf = decoder.getInputBuffer(inIndex)!!
                            inBuf.clear()
                            inBuf.put(au)
                            decoder.queueInputBuffer(inIndex, 0, au.size, 0, 0)
                        }.isSuccess
                        if (!fed) decodeErrors++
                    }
                }
                while (true) {
                    val outIndex = decoder.dequeueOutputBuffer(info, 0)
                    if (outIndex < 0) break
                    val image = runCatching { decoder.getOutputImage(outIndex) }.getOrNull()
                    if (image != null) {
                        frames++
                        val barX = runCatching { brightestColumn(image) }.getOrDefault(-1)
                        if (barX >= 0) {
                            val now = SystemClock.elapsedRealtime() + offset
                            var delta = (now % CYCLE_MS) - barX.toLong() * CYCLE_MS / image.width
                            if (delta < 0) delta += CYCLE_MS
                            if (delta < MAX_SAMPLE_MS) samples.add(delta)
                        } else {
                            barMisses++
                        }
                        runCatching { image.close() }
                    }
                    decoder.releaseOutputBuffer(outIndex, false)
                }
            }
        } catch (t: Throwable) {
            stage("loop_error=${t.javaClass.simpleName}:${t.message}")
        } finally {
            stopped.set(true)
            runCatching { decoder.stop() }
            runCatching { decoder.release() }
            runCatching { tunnel.close() }
        }

        val sorted = samples.toList().sorted()
        stage("frames=$frames bar_misses=$barMisses decode_errors=$decodeErrors samples=${sorted.size}")
        if (sorted.isNotEmpty()) {
            stage(
                "latency_ms min=${sorted.first()} p10=${sorted[sorted.size / 10]} " +
                    "p50=${sorted[sorted.size / 2]} p90=${sorted[sorted.size * 9 / 10]} max=${sorted.last()}",
            )
        }
        stage("result=${if (sorted.isNotEmpty()) "ok" else "no_samples"}")
        return out
    }

    /** 桥的新流每帧以 AUD(9) 开头：积攒到下一个 AUD 就把上一段整 AU 交出去。 */
    private fun readAccessUnits(
        input: java.io.InputStream,
        aq: LinkedBlockingQueue<ByteArray>,
        stopped: java.util.concurrent.atomic.AtomicBoolean,
    ) {
        val pending = ByteArrayOutputStream(256 * 1024)
        val chunk = ByteArray(64 * 1024)
        var auStart = -1
        try {
            while (!stopped.get()) {
                val n = input.read(chunk)
                if (n < 0) return
                pending.write(chunk, 0, n)
                val data = pending.toByteArray()
                var keptFrom = -1
                var i = 0
                while (i <= data.size - 4) {
                    if (data[i].toInt() == 0 && data[i + 1].toInt() == 0 && data[i + 2].toInt() == 1 &&
                        (data[i + 3].toInt() and 0x1f) == 9
                    ) {
                        if (auStart < 0) {
                            auStart = i
                        } else if (i > auStart) {
                            aq.put(data.copyOfRange(auStart, i))
                            auStart = i
                        }
                        keptFrom = i
                        i += 4
                    } else {
                        i++
                    }
                }
                if (keptFrom > 0) {
                    pending.reset()
                    pending.write(data, keptFrom, data.size - keptFrom)
                    auStart = 0
                } else if (keptFrom < 0 && data.size > 1024 * 1024) {
                    // 没有 AUD 的流：防积压，避免探针把内存吃光。
                    pending.reset()
                    auStart = -1
                }
            }
        } catch (_: Throwable) {
        }
    }

    /** 亮列 = 全高白条；鼠标指针只在个别行发白，按命中行数就能分出来。 */
    private fun brightestColumn(image: android.media.Image): Int {
        val plane = image.planes[0]
        val buffer = plane.buffer
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        val width = image.width
        val height = image.height
        val rows = 64
        val step = (height / rows).coerceAtLeast(1)
        val cols = width / 2
        val counts = IntArray(cols)
        val limit = buffer.limit()
        for (r in 0 until rows) {
            val y = (r * step).coerceAtMost(height - 1)
            val rowStart = y * rowStride
            var x = 0
            var c = 0
            while (x < width && c < cols) {
                val at = rowStart + x * pixelStride
                if (at < limit) {
                    val value = buffer.get(at).toInt() and 0xff
                    if (value > 200) counts[c]++
                }
                x += 2
                c++
            }
        }
        var best = -1
        var bestCount = 0
        for (i in counts.indices) {
            if (counts[i] > bestCount) { bestCount = counts[i]; best = i }
        }
        return if (best >= 0 && bestCount >= rows * 3 / 4) best * 2 else -1
    }

    private fun clockOffsetMs(baseUrl: String): Long? {
        var best: Long? = null
        var bestRtt = Long.MAX_VALUE
        repeat(6) {
            val t0 = SystemClock.elapsedRealtime()
            val now = fetchNow(baseUrl.trimEnd('/') + "/health")
            val t1 = SystemClock.elapsedRealtime()
            if (now != null && t1 - t0 < bestRtt) {
                bestRtt = t1 - t0
                best = now - (t0 + t1) / 2
            }
        }
        return best
    }

    private fun fetchNow(url: String): Long? = runCatching {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = 2000
        connection.readTimeout = 2000
        try {
            val body = connection.inputStream.bufferedReader().use { it.readText() }
            JSONObject(body).optLong("now", 0L).takeIf { it > 0 }
        } finally {
            connection.disconnect()
        }
    }.getOrNull()
}
