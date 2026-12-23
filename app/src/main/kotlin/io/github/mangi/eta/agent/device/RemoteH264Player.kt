package io.github.mangi.eta.agent.device

import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import java.io.InputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Decodes the bridge's Annex-B H.264 stream straight onto a Surface.
 *
 * Follows the recipe Moonlight V+ uses on Android 11+: asynchronous callbacks,
 * SPS/PPS submitted as a CODEC_CONFIG buffer instead of MediaFormat CSD, one
 * access unit per input buffer, SYNC_FRAME on IDR, monotonic timestamps and the
 * size/frame-rate/allow-drop format keys.
 */
internal class RemoteH264Player(
    private val client: DeviceBridgeClient,
    private val surface: Surface,
    private val onOpened: () -> Unit = {},
    private val onFirstFrame: () -> Unit,
    private val onEnded: (String?) -> Unit,
    private val onStage: (String) -> Unit = {},
) {
    private val stopped = AtomicBoolean(false)
    private var tunnel: H264Tunnel? = null
    private var thread: Thread? = null
    @Volatile
    private var codec: MediaCodec? = null
    @Volatile
    private var codecThread: HandlerThread? = null
    @Volatile
    private var liveSeen = false
    private val firstFrameSent = AtomicBoolean(false)
    private val frameCounter = java.util.concurrent.atomic.AtomicInteger(0)

    fun isLive(): Boolean = liveSeen

    fun start() {
        if (thread != null) return
        thread = Thread({ runPlayback() }, "eta-h264-player").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        stopped.set(true)
        tunnel?.close()
        thread?.interrupt()
        thread = null
        releaseCodec()
    }

    private fun releaseCodec() {
        val active = codec
        codec = null
        inputQueue = null
        runCatching { active?.stop() }
        runCatching { active?.release() }
        runCatching { codecThread?.quitSafely() }
        codecThread = null
    }

    private fun runPlayback() {
        var attempts = 0
        var failure: String? = null
        while (!stopped.get()) {
            try {
                val opened = client.openH264()
                tunnel = opened
                attempts = 0
                Log.i(TAG, "stream open encoder=${opened.encoder} ${opened.width}x${opened.height}")
                onStage("open encoder=${opened.encoder} ${opened.width}x${opened.height}")
                onOpened()
                readLoop(opened)
                if (stopped.get()) return
                // Clean EOF: the bridge restarted or dropped the client. Treat it like a
                // failure so the caller can reconnect instead of waiting forever.
                failure = "连接被电脑关闭"
                Log.w(TAG, "stream ended by server after live=$liveSeen")
                onStage("ended by server live=$liveSeen")
            } catch (broken: Throwable) {
                if (stopped.get()) return
                failure = broken.message ?: broken.javaClass.simpleName
                Log.w(TAG, "stream error: $failure")
                onStage("stream error: $failure")
            } finally {
                releaseCodec()
                tunnel = null
            }
            if (stopped.get()) return
            attempts++
            if (attempts >= MAX_RETRIES) {
                Log.w(TAG, "giving up after $attempts attempts: $failure")
                onEnded(failure)
                return
            }
            Thread.sleep(RETRY_DELAY_MS)
        }
    }

    /** Collects NALs into access units, opens the decoder on the first VCL AU and feeds it. */
    private fun readLoop(tunnel: H264Tunnel) {
        val input = tunnel.input
        val chunk = ByteArray(64 * 1024)
        var carry = ByteArray(0)
        var sps: ByteArray? = null
        var pps: ByteArray? = null
        val au = ArrayList<ByteArray>()
        var auHasVcl = false
        var auHasKey = false
        var lastPts = -1L
        var openedAt = 0L
        var bytesIn = 0L
        var nals = 0
        var fed = 0
        var firstNalLogged = false
        var stageAt = SystemClock.elapsedRealtime()

        fun flushAu() {
            if (au.isEmpty() || !auHasVcl) {
                au.clear()
                auHasVcl = false
                auHasKey = false
                return
            }
            val s = sps
            val p = pps
            if (s == null || p == null) {
                au.clear()
                auHasVcl = false
                auHasKey = false
                return
            }
            if (codec == null) {
                openedAt = SystemClock.elapsedRealtime()
                openCodec(tunnel)
            }
            val active = codec ?: throw IllegalStateException("解码器无法启动")
            val data = concatNals(au)
            val key = auHasKey
            val pts = maxOf((SystemClock.elapsedRealtime() - openedAt) * 1000, lastPts + 1)
            lastPts = pts
            queue(active, data, pts, if (key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
            fed++
            au.clear()
            auHasVcl = false
            auHasKey = false
        }

        while (!stopped.get()) {
            val read = input.read(chunk)
            if (read < 0) break
            bytesIn += read
            if (SystemClock.elapsedRealtime() - stageAt >= 1_000) {
                stageAt = SystemClock.elapsedRealtime()
                onStage("read bytes=$bytesIn nals=$nals fed=$fed frames=${frameCounter.get()} codec=${codec != null}")
            }
            carry = AnnexB.concat(carry, chunk, read)
            var consumed = 0
            var start = AnnexB.findStartCode(carry, 0)
            while (start != null) {
                val next = AnnexB.findStartCode(carry, start.second + 1)
                if (next == null) break
                val type = carry[start.second].toInt() and 0x1f
                val nal = carry.copyOfRange(start.first, next.first)
                nals++
                if (!firstNalLogged) {
                    firstNalLogged = true
                    Log.i(TAG, "first NAL type=$type after ${bytesIn}B")
                    onStage("first NAL type=$type after ${bytesIn}B")
                }
                when (type) {
                    9 -> if (auHasVcl) flushAu()
                    7 -> { if (auHasVcl) flushAu(); sps = nal; au.add(nal) }
                    8 -> { if (auHasVcl) flushAu(); pps = nal; au.add(nal) }
                    6 -> { if (auHasVcl) flushAu(); au.add(nal) }
                    1, 5 -> {
                        if (auHasVcl && firstMbInSlice(nal) == 0) flushAu()
                        au.add(nal)
                        auHasVcl = true
                        if (type == 5) auHasKey = true
                    }
                }
                consumed = next.first
                start = AnnexB.findStartCode(carry, next.first)
            }
            // NALs that ended exactly at the buffer edge leave `consumed` at their start;
            // the remainder is re-scanned once more bytes arrive.
            if (consumed > 0) carry = carry.copyOfRange(consumed, carry.size)
        }
        flushAu()
    }

    private fun openCodec(tunnel: H264Tunnel) {
        val width = tunnel.width ?: 1920
        val height = tunnel.height ?: 1080
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 2 * 1024 * 1024)
        format.setInteger(MediaFormat.KEY_FRAME_RATE, 60)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            format.setInteger(MediaFormat.KEY_ALLOW_FRAME_DROP, 1)
        }
        format.setInteger(MediaFormat.KEY_MAX_WIDTH, width)
        format.setInteger(MediaFormat.KEY_MAX_HEIGHT, height)
        format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
        val decoderName = runCatching {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
                .firstOrNull { info ->
                    info.isEncoder.not() && info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, true) }
                }?.name
        }.getOrNull().orEmpty()
        // Moonlight's ranking: Qualcomm decoders take the max operating rate, everything
        // else gets realtime priority. Both push DVFS so frames leave on time.
        if (decoderName.contains("qti", true) || decoderName.contains("qualcomm", true)) {
            format.setInteger(MediaFormat.KEY_OPERATING_RATE, Short.MAX_VALUE.toInt())
        } else {
            format.setInteger(MediaFormat.KEY_PRIORITY, 0)
        }
        try {
            val thread = HandlerThread("eta-h264-codec", Process.THREAD_PRIORITY_DISPLAY).apply { start() }
            codecThread = thread
            val available = ArrayBlockingQueue<Int>(8)
            val created = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            created.setCallback(object : MediaCodec.Callback() {
                override fun onInputBufferAvailable(c: MediaCodec, index: Int) {
                    available.offer(index)
                }

                override fun onOutputBufferAvailable(c: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
                    // stop()/换解码器后，handler 里还排着上一轮的输出回调，此时 release 会抛
                    // "releaseOutputBuffer() is valid only at Executing states"；它发生在
                    // eta-h264-codec 线程上，不接住就是整进程崩溃。
                    if (stopped.get() || c !== codec) {
                        runCatching { c.releaseOutputBuffer(index, false) }
                        return
                    }
                    // Timestamp form lets SurfaceFlinger drop a late frame instead of
                    // presenting a queue of stale ones.
                    if (runCatching { c.releaseOutputBuffer(index, System.nanoTime()) }.isFailure) return
                    frameCounter.incrementAndGet()
                    if (firstFrameSent.compareAndSet(false, true)) {
                        liveSeen = true
                        Log.i(TAG, "first decoded frame")
                        onStage("first decoded frame")
                        onFirstFrame()
                    }
                }

                override fun onOutputFormatChanged(c: MediaCodec, f: MediaFormat) {
                    Log.i(TAG, "output format $f")
                }

                override fun onError(c: MediaCodec, e: MediaCodec.CodecException) {
                    Log.w(TAG, "codec error ${e.errorCode} ${e.diagnosticInfo}")
                    onStage("codec error ${e.errorCode}")
                    runCatching { c.stop() }
                }
            }, Handler(thread.looper))
            this.inputQueue = available
            created.configure(format, surface, null, 0)
            created.start()
            codec = created
            Log.i(TAG, "decoder started for ${width}x$height surfaceValid=${surface.isValid}")
            onStage("decoder started ${width}x$height surfaceValid=${surface.isValid}")
        } catch (broken: Throwable) {
            Log.w(TAG, "decoder failed", broken)
            onStage("decoder failed: ${broken.message}")
            releaseCodec()
            throw IllegalStateException(broken.message ?: "解码器无法启动", broken)
        }
    }

    @Volatile
    private var inputQueue: ArrayBlockingQueue<Int>? = null

    private fun queue(codec: MediaCodec, data: ByteArray, ptsUs: Long, flags: Int) {
        val queue = inputQueue ?: throw IllegalStateException("输入队列不存在")
        var starved = 0
        while (!stopped.get()) {
            val index = queue.poll(2_000, TimeUnit.MILLISECONDS)
            if (index == null) {
                starved++
                if (starved >= 3) {
                    onStage("input buffer stalled key=${flags != 0}")
                    throw IllegalStateException("解码器输入缓冲耗尽")
                }
                continue
            }
            val buffer = codec.getInputBuffer(index)
            if (buffer == null) {
                onStage("input buffer null index=$index")
                continue
            }
            buffer.clear()
            buffer.put(data)
            codec.queueInputBuffer(index, 0, data.size, ptsUs, flags)
            return
        }
        throw IllegalStateException("已停止")
    }

    private fun concatNals(nals: List<ByteArray>): ByteArray {
        val data = ByteArray(nals.sumOf { it.size })
        var offset = 0
        for (nal in nals) {
            nal.copyInto(data, offset)
            offset += nal.size
        }
        return data
    }

    /** slice 头第一个字段 first_mb_in_slice 的 Exp-Golomb 值；0 表示新的一帧开始。 */
    private fun firstMbInSlice(nal: ByteArray): Int {
        val headerAt = if (nal.size >= 4 && nal[0] == 0.toByte() && nal[1] == 0.toByte() && nal[2] == 1.toByte()) 3 else 4
        var bitPos = (headerAt + 1) * 8
        fun bit(): Int {
            if (bitPos / 8 >= nal.size) return -1
            val value = (nal[bitPos / 8].toInt() shr (7 - bitPos % 8)) and 1
            bitPos++
            return value
        }
        var zeros = 0
        while (true) {
            when (bit()) {
                0 -> zeros++
                1 -> break
                else -> return -1
            }
            if (zeros > 31) return -1
        }
        var value = 0
        repeat(zeros) {
            val b = bit()
            if (b < 0) return -1
            value = (value shl 1) or b
        }
        return (1 shl zeros) - 1 + value
    }

    private companion object {
        const val TAG = "EtaRemote"
        const val MAX_RETRIES = 5
        const val RETRY_DELAY_MS = 1500L
    }
}
