package io.github.mangi.eta.debug

import android.content.Context
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.view.Surface
import io.github.mangi.eta.agent.device.AnnexB
import io.github.mangi.eta.agent.device.DeviceBridgeClient
import java.io.File
import java.io.InputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 解码变体：同一段流分别按「整帧喂」「内联参数」「换输出面」各解一次，
 * 再加一条「文件里那 3 秒基线档 H.264」作为已知可解的对照。
 * 用来判断硬件解码器是嫌流本身、嫌喂法，还是压根不吐帧。
 */
internal object RemoteH264Variants {

    private val VARIANTS = linkedMapOf(
        "au_csd_surface" to Config(useCsd = true, lowLatency = false, useSurface = true),
        "au_csd_buffer" to Config(useCsd = true, lowLatency = false, useSurface = false),
        "au_inline_surface" to Config(useCsd = false, lowLatency = false, useSurface = true),
        "au_csd_lowlat_surface" to Config(useCsd = true, lowLatency = true, useSurface = true),
    )

    fun run(client: DeviceBridgeClient, name: String): String {
        val config = VARIANTS[name] ?: return "variant=$name err=unknown_variant"
        return runCatching {
            val tunnel = client.openH264()
            try {
                decode(tunnel.input, config, name, 6_000L)
            } finally {
                runCatching { tunnel.close() }
            }
        }.getOrElse { "variant=$name err=${it.javaClass.simpleName}:${it.message}" }
    }

    /** 文件对照：读 files/selfcheck.h264（PC 上 libopenh264 编的基线档 1080p），同样的拆帧与喂法。 */
    fun runFile(context: Context): String {
        val file = File(context.filesDir, FILE_NAME)
        if (!file.isFile) return "variant=file err=no_file size=0"
        return runCatching {
            file.inputStream().use { decode(it, Config(useCsd = true, lowLatency = false, useSurface = false), "file", 20_000L) } +
                " file_bytes=${file.length()}"
        }.getOrElse { "variant=file err=${it.javaClass.simpleName}:${it.message}" }
    }

    /** 点名软件解码器 / 点名带 Surface 的硬解，判断是「厂商硬解不吐帧」还是「整条解码通路都不行」。 */
    fun runFileNamed(context: Context, codecName: String?, useSurface: Boolean): String {
        val file = File(context.filesDir, FILE_NAME)
        if (!file.isFile) return "variant=named err=no_file"
        return runCatching {
            file.inputStream().use {
                decode(
                    it,
                    Config(useCsd = true, lowLatency = false, useSurface = useSurface, codecName = codecName),
                    "named:${codecName ?: "auto"}:surface=$useSurface",
                    20_000L,
                )
            }
        }.getOrElse { "variant=named err=${it.javaClass.simpleName}:${it.message}" }
    }

    private data class Config(
        val useCsd: Boolean,
        val lowLatency: Boolean,
        val useSurface: Boolean,
        val avcc: Boolean = false,
        val markKey: Boolean = true,
        val ptsStepUs: Long = 16_666L,
        val codecName: String? = null,
    )

    private fun decode(input: InputStream, config: Config, label: String, durationMs: Long, baseFormat: MediaFormat? = null): String {
        val texture = if (config.useSurface) SurfaceTexture(0) else null
        val surface = texture?.let { Surface(it) }
        var codec: MediaCodec? = null
        var codecName = "-"
        var frames = 0
        var aus = 0
        var queued = 0
        var bytesIn = 0L
        var formats = 0
        var formatText = "-"
        var error: String? = null
        val diagnostics = ArrayList<String>()
        val info = MediaCodec.BufferInfo()
        try {
            val chunk = ByteArray(64 * 1024)
            var carry = ByteArray(0)
            var sps: ByteArray? = null
            var pps: ByteArray? = null
            val au = ArrayList<ByteArray>()
            var auHasVcl = false
            var auHasKey = false
            var ptsUs = 0L
            val startedAt = SystemClock.elapsedRealtime()

            fun drain() {
                val active = codec ?: return
                while (true) {
                    val index = active.dequeueOutputBuffer(info, 10_000)
                    if (index == MediaCodec.INFO_TRY_AGAIN_LATER) return
                    if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        formats++
                        continue
                    }
                    if (index < 0) return
                    if (frames < 3) diagnostics += "out size=${info.size} flags=${info.flags} pts=${info.presentationTimeUs}"
                    active.releaseOutputBuffer(index, config.useSurface)
                    frames++
                }
            }

            fun flushAu() {
                if (au.isEmpty() || !auHasVcl) {
                    au.clear()
                    auHasVcl = false
                    auHasKey = false
                    return
                }
                aus++
                val active = codec ?: openCodec(config, sps, pps, surface)?.also {
                    codec = it
                    codecName = it.name
                    formatText = runCatching { it.inputFormat.toString() }.getOrElse { "-" }
                } ?: return
                val data = frameBytes(au, config.avcc)
                var attempts = 0
                while (attempts < 100) {
                    val index = active.dequeueInputBuffer(10_000)
                    if (index >= 0) {
                        val buffer = active.getInputBuffer(index)
                        if (buffer == null) {
                            diagnostics += "au$aus input_buffer_null index=$index cap=0 size=${data.size}"
                            break
                        }
                        val cap = buffer.capacity()
                        buffer.clear()
                        if (data.size <= cap) buffer.put(data)
                        val flags = if (auHasKey && config.markKey) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                        active.queueInputBuffer(index, 0, minOf(data.size, cap), ptsUs, flags)
                        ptsUs += config.ptsStepUs
                        queued++
                        if (diagnostics.size < 4) {
                            val head = data.take(8).joinToString(" ") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
                            diagnostics += "au$aus index=$index cap=$cap size=${data.size} key=$auHasKey head=[$head]"
                        }
                        break
                    }
                    drain()
                    attempts++
                }
                drain()
                au.clear()
                auHasVcl = false
                auHasKey = false
            }

            while (SystemClock.elapsedRealtime() - startedAt < durationMs) {
                val read = input.read(chunk)
                if (read < 0) break
                bytesIn += read
                carry = AnnexB.concat(carry, chunk, read)
                var consumed = 0
                var start = AnnexB.findStartCode(carry, 0)
                while (start != null) {
                    val next = AnnexB.findStartCode(carry, start.second + 1)
                    if (next == null) break
                    val type = carry[start.second].toInt() and 0x1f
                    val nal = carry.copyOfRange(start.first, next.first)
                    when (type) {
                        7 -> {
                            if (auHasVcl) flushAu()
                            sps = nal
                            if (!config.useCsd) au.add(nal)
                        }
                        8 -> {
                            if (auHasVcl) flushAu()
                            pps = nal
                            if (!config.useCsd) au.add(nal)
                        }
                        6 -> {
                            if (auHasVcl) flushAu()
                            au.add(nal)
                        }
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
                if (consumed > 0) carry = carry.copyOfRange(consumed, carry.size)
            }
            flushAu()
            drain()
            val beforeIdle = frames
            runCatching {
                val deadline = SystemClock.elapsedRealtime() + 3_000
                while (SystemClock.elapsedRealtime() < deadline) {
                    val out = codec?.dequeueOutputBuffer(info, 50_000) ?: break
                    if (out == MediaCodec.INFO_TRY_AGAIN_LATER) continue
                    if (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) { formats++; continue }
                    if (out < 0) break
                    codec?.releaseOutputBuffer(out, config.useSurface)
                    frames++
                }
            }
            diagnostics += "frames_during_feed=$beforeIdle frames_after_idle=${frames - beforeIdle}"
            runCatching {
                val active = codec
                if (active != null) {
                    val index = active.dequeueInputBuffer(20_000)
                    if (index >= 0) {
                        active.queueInputBuffer(index, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        diagnostics += "eos_queued=$index"
                    } else {
                        diagnostics += "eos_no_buffer=$index"
                    }
                    val deadline = SystemClock.elapsedRealtime() + 300
                    while (SystemClock.elapsedRealtime() < deadline) {
                        val out = active.dequeueOutputBuffer(info, 30_000)
                        if (out == MediaCodec.INFO_TRY_AGAIN_LATER) continue
                        if (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) { formats++; continue }
                        if (out < 0) break
                        active.releaseOutputBuffer(out, config.useSurface)
                        frames++
                    }
                }
            }
        } catch (broken: Throwable) {
            error = "${broken.javaClass.simpleName}:${broken.message}"
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { surface?.release() }
            runCatching { texture?.release() }
        }
        return "variant=$label codec=$codecName csd=${config.useCsd} lowlat=${config.lowLatency} " +
            "surface=${config.useSurface} frames=$frames aus=$aus queued=$queued formats=$formats bytes=$bytesIn " +
            "err=${error ?: "none"} fmt=$formatText diag=${diagnostics.joinToString(";")}"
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

    /** 独立对照：系统 MediaPlayer + SurfaceTexture 播同一个文件，数回调帧。 */
    fun runMediaPlayer(context: android.content.Context, file: File, durationMs: Long): String {
        val texture = android.graphics.SurfaceTexture(0)
        val surface = Surface(texture)
        val frames = java.util.concurrent.atomic.AtomicInteger(0)
        var err = "none"
        val mp = android.media.MediaPlayer()
        try {
            texture.setOnFrameAvailableListener { frames.incrementAndGet() }
            mp.setSurface(surface)
            mp.setDataSource(file.absolutePath)
            mp.prepare()
            mp.start()
            val deadline = SystemClock.elapsedRealtime() + durationMs
            while (SystemClock.elapsedRealtime() < deadline) Thread.sleep(50)
        } catch (broken: Throwable) {
            err = "${broken.javaClass.simpleName}:${broken.message}"
        } finally {
            runCatching { mp.stop() }
            runCatching { mp.release() }
            runCatching { surface.release() }
            runCatching { texture.release() }
        }
        return "variant=mediaplayer frames=$frames err=$err"
    }

    /** 标准流程对照：MediaExtractor 读 MP4 样本 + MediaCodec 解码。 */
    fun runMp4Extract(context: Context, useSurface: Boolean, durationMs: Long): String {
        val file = File(context.filesDir, "selfcheck.mp4")
        val texture = if (useSurface) android.graphics.SurfaceTexture(0) else null
        val surface = texture?.let { Surface(it) }
        var frames = 0
        var samples = 0
        var framesBeforeEos = -1
        var err = "none"
        val extractor = android.media.MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(file.absolutePath)
            var track = -1
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                if (f.getString(MediaFormat.KEY_MIME) == "video/avc") { track = i; break }
            }
            if (track < 0) return "variant=mp4 err=no_track"
            val format = extractor.getTrackFormat(track)
            extractor.selectTrack(track)
            val created = MediaCodec.createDecoderByType("video/avc")
            codec = created
            created.configure(format, surface, null, 0)
            created.start()
            val info = MediaCodec.BufferInfo()
            val deadline = SystemClock.elapsedRealtime() + durationMs
            var eos = false
            while (SystemClock.elapsedRealtime() < deadline && !eos) {
                val inIndex = created.dequeueInputBuffer(5_000)
                if (inIndex >= 0) {
                    val buffer = created.getInputBuffer(inIndex)
                    if (buffer != null) {
                        buffer.clear()
                        val size = extractor.readSampleData(buffer, 0)
                        if (size < 0) {
                            if (framesBeforeEos < 0) framesBeforeEos = frames
                            created.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        } else {
                            created.queueInputBuffer(inIndex, 0, size, extractor.sampleTime, 0)
                            samples++
                            extractor.advance()
                        }
                    }
                }
                var outIndex = created.dequeueOutputBuffer(info, 5_000)
                while (outIndex >= 0) {
                    created.releaseOutputBuffer(outIndex, useSurface)
                    frames++
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) eos = true
                    outIndex = created.dequeueOutputBuffer(info, 0)
                }
            }
        } catch (broken: Throwable) {
            err = "${broken.javaClass.simpleName}:${broken.message}"
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
            runCatching { surface?.release() }
            runCatching { texture?.release() }
        }
        return "variant=mp4 surface=$useSurface frames=$frames samples=$samples frames_before_eos=$framesBeforeEos err=$err fmt=${runCatching { codec?.inputFormat?.toString() }.getOrNull()}"
    }

    /** avcc=true 时按 MP4 样本格式改写：去掉起始码、每个 NAL 前加 4 字节大端长度。 */
    private fun frameBytes(nals: List<ByteArray>, avcc: Boolean): ByteArray {
        if (!avcc) {
            val data = ByteArray(nals.sumOf { it.size })
            var offset = 0
            for (nal in nals) {
                nal.copyInto(data, offset)
                offset += nal.size
            }
            return data
        }
        val pieces = nals.map { nal ->
            val skip = when {
                nal.size >= 4 && nal[0] == 0.toByte() && nal[1] == 0.toByte() &&
                    nal[2] == 0.toByte() && nal[3] == 1.toByte() -> 4
                nal.size >= 3 && nal[0] == 0.toByte() && nal[1] == 0.toByte() && nal[2] == 1.toByte() -> 3
                else -> 0
            }
            val payload = nal.copyOfRange(skip, nal.size)
            val piece = ByteArray(4 + payload.size)
            piece[0] = (payload.size ushr 24).toByte()
            piece[1] = (payload.size ushr 16).toByte()
            piece[2] = (payload.size ushr 8).toByte()
            piece[3] = payload.size.toByte()
            payload.copyInto(piece, 4)
            piece
        }
        val data = ByteArray(pieces.sumOf { it.size })
        var offset = 0
        for (piece in pieces) {
            piece.copyInto(data, offset)
            offset += piece.size
        }
        return data
    }

    /** 裸文件按 MP4 样本格式喂（长度前缀），验证起始码就是零帧的原因。 */
    fun runFileAvcc(context: Context): String {
        val file = File(context.filesDir, FILE_NAME)
        if (!file.isFile) return "variant=avcc err=no_file"
        return runCatching {
            file.inputStream().use {
                decode(it, Config(useCsd = true, lowLatency = false, useSurface = false, avcc = true), "avcc", 20_000L)
            } + " file_bytes=${file.length()}"
        }.getOrElse { "variant=avcc err=${it.javaClass.simpleName}:${it.message}" }
    }

    /** 不打关键帧标志的对照。 */
    fun runFileNoKey(context: Context): String {
        val file = File(context.filesDir, FILE_NAME)
        if (!file.isFile) return "variant=nokey err=no_file"
        return runCatching {
            file.inputStream().use {
                decode(it, Config(useCsd = true, lowLatency = false, useSurface = false, markKey = false), "nokey", 20_000L)
            }
        }.getOrElse { "variant=nokey err=${it.javaClass.simpleName}:${it.message}" }
    }

    /** 交叉实验：用 MP4 轨道的 MediaFormat + 裸流帧解码；可改标志与时间戳步进。 */
    fun runCross(
        context: Context,
        avccPayload: Boolean = false,
        markKey: Boolean = true,
        ptsStepUs: Long = 16_666L,
    ): String {
        val raw = File(context.filesDir, FILE_NAME)
        val mp4 = File(context.filesDir, "selfcheck.mp4")
        if (!raw.isFile || !mp4.isFile) return "variant=cross err=no_file"
        val extractor = android.media.MediaExtractor()
        var trackFormat: MediaFormat? = null
        try {
            extractor.setDataSource(mp4.absolutePath)
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                if (f.getString(MediaFormat.KEY_MIME) == "video/avc") { trackFormat = f; break }
            }
        } catch (broken: Throwable) {
            return "variant=cross err=extract:${broken.message}"
        } finally {
            runCatching { extractor.release() }
        }
        val fmt = trackFormat ?: return "variant=cross err=no_track"
        return runCatching {
            raw.inputStream().use {
                val label = buildString {
                    append(if (avccPayload) "cross_avcc" else "cross")
                    append(":key=$markKey:step=$ptsStepUs")
                }
                decode(
                    it,
                    Config(useCsd = false, lowLatency = false, useSurface = false, avcc = avccPayload, markKey = markKey, ptsStepUs = ptsStepUs),
                    label,
                    20_000L,
                    baseFormat = fmt,
                )
            }
        }.getOrElse { "variant=cross err=${it.javaClass.simpleName}:${it.message}" }
    }

    /**
     * Moonlight V+ 配方对照：异步回调 + 参数集走 CODEC_CONFIG 帧 + 整 AU 入队 + 单调时间戳 +
     * KEY_MAX_INPUT_SIZE/KEY_FRAME_RATE/KEY_ALLOW_FRAME_DROP 格式键。
     * csdMode：bare=参数集去起始码；sc=保留起始码；fmt=参数集塞回 MediaFormat 的 csd-0/csd-1。
     */
    fun runFileMl(context: Context, csdMode: String): String {
        val file = File(context.filesDir, FILE_NAME)
        if (!file.isFile) return "variant=ml:$csdMode err=no_file"
        return runCatching {
            file.inputStream().use { decodeMl(it, "ml:$csdMode", 20_000L, csdMode) } + " file_bytes=${file.length()}"
        }.getOrElse { "variant=ml:$csdMode err=${it.javaClass.simpleName}:${it.message}" }
    }

    fun runLiveMl(client: DeviceBridgeClient, csdMode: String): String {
        return runCatching {
            val tunnel = client.openH264()
            try {
                decodeMl(tunnel.input, "ml_live:$csdMode", 8_000L, csdMode)
            } finally {
                runCatching { tunnel.close() }
            }
        }.getOrElse { "variant=ml_live:$csdMode err=${it.javaClass.simpleName}:${it.message}" }
    }

    private fun decodeMl(input: InputStream, label: String, durationMs: Long, csdMode: String): String {
        val texture = SurfaceTexture(0)
        val surface = Surface(texture)
        val frames = AtomicInteger(0)
        val formatChanges = AtomicInteger(0)
        val firstFrameMs = AtomicInteger(0)
        val errors = java.util.Collections.synchronizedList(ArrayList<String>())
        val startedAt = SystemClock.elapsedRealtime()
        val codecThread = HandlerThread("probe-codec", Process.THREAD_PRIORITY_DISPLAY)
        codecThread.start()
        val available = ArrayBlockingQueue<Int>(8)
        val diagnostics = ArrayList<String>()
        var codecName = "-"
        var codec: MediaCodec? = null
        var csdSent = false
        var aus = 0
        var queued = 0
        var bytesIn = 0L
        var lastPts = -1L
        var error: String? = null
        try {
            val created = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            codec = created
            codecName = created.name
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, 1920, 1080)
            format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 2 * 1024 * 1024)
            format.setInteger(MediaFormat.KEY_FRAME_RATE, 60)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                format.setInteger(MediaFormat.KEY_ALLOW_FRAME_DROP, 1)
            }
            format.setInteger(MediaFormat.KEY_MAX_WIDTH, 1920)
            format.setInteger(MediaFormat.KEY_MAX_HEIGHT, 1080)
            created.setCallback(object : MediaCodec.Callback() {
                override fun onInputBufferAvailable(c: MediaCodec, index: Int) {
                    available.offer(index)
                }

                override fun onOutputBufferAvailable(c: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
                    c.releaseOutputBuffer(index, true)
                    val count = frames.incrementAndGet()
                    if (count == 1) firstFrameMs.set((SystemClock.elapsedRealtime() - startedAt).toInt())
                }

                override fun onOutputFormatChanged(c: MediaCodec, f: MediaFormat) {
                    formatChanges.incrementAndGet()
                }

                override fun onError(c: MediaCodec, e: MediaCodec.CodecException) {
                    errors += "${e.errorCode}:${e.diagnosticInfo}"
                }
            }, Handler(codecThread.looper))
            if (csdMode != "fmt" && csdMode != "fmt_avcc") {
                created.configure(format, surface, null, 0)
                created.start()
            }

            fun nextInput(timeoutMs: Long): Int? = available.poll(timeoutMs, TimeUnit.MILLISECONDS)

            fun queueBuffer(index: Int, data: ByteArray?, ptsUs: Long, flags: Int): Boolean {
                val buffer = created.getInputBuffer(index) ?: return false
                buffer.clear()
                data?.let { buffer.put(it) }
                created.queueInputBuffer(index, 0, data?.size ?: 0, ptsUs, flags)
                return true
            }

            var configured = csdMode != "fmt" && csdMode != "fmt_avcc"
            fun configureWithCsd(sps: ByteArray, pps: ByteArray) {
                val withCsd = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, 1920, 1080)
                withCsd.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 2 * 1024 * 1024)
                withCsd.setInteger(MediaFormat.KEY_FRAME_RATE, 60)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    withCsd.setInteger(MediaFormat.KEY_ALLOW_FRAME_DROP, 1)
                }
                withCsd.setInteger(MediaFormat.KEY_MAX_WIDTH, 1920)
                withCsd.setInteger(MediaFormat.KEY_MAX_HEIGHT, 1080)
                withCsd.setByteBuffer("csd-0", java.nio.ByteBuffer.wrap(avccNal(sps)))
                withCsd.setByteBuffer("csd-1", java.nio.ByteBuffer.wrap(avccNal(pps)))
                created.configure(withCsd, surface, null, 0)
                created.start()
                configured = true
                csdSent = true
                diagnostics += "configured_with_fmt_csd"
            }

            fun queueCsd(sps: ByteArray, pps: ByteArray) {
                val s = if (csdMode == "sc") sps else AnnexB.withoutStartCode(sps)
                val p = if (csdMode == "sc") pps else AnnexB.withoutStartCode(pps)
                val data = ByteArray(s.size + p.size)
                s.copyInto(data, 0)
                p.copyInto(data, s.size)
                val index = nextInput(2_000) ?: return
                if (queueBuffer(index, data, 0, MediaCodec.BUFFER_FLAG_CODEC_CONFIG)) {
                    csdSent = true
                    diagnostics += "csd_frame=${data.size}B"
                }
            }

            val chunk = ByteArray(64 * 1024)
            var carry = ByteArray(0)
            var sps: ByteArray? = null
            var pps: ByteArray? = null
            val au = ArrayList<ByteArray>()
            var auHasVcl = false
            var auHasKey = false

            fun flushAu() {
                if (au.isEmpty() || !auHasVcl) {
                    au.clear()
                    auHasVcl = false
                    auHasKey = false
                    return
                }
                val s = sps
                val p = pps
                if (!configured && s != null && p != null) configureWithCsd(s, p)
                if (!configured) {
                    au.clear()
                    auHasVcl = false
                    auHasKey = false
                    return
                }
                if (!csdSent && s != null && p != null) queueCsd(s, p)
                aus++
                val data = frameBytes(au, avcc = csdMode == "fmt_avcc")
                val pts = maxOf((SystemClock.elapsedRealtime() - startedAt) * 1000, lastPts + 1)
                lastPts = pts
                val flags = if (auHasKey) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                var starved = 0
                while (true) {
                    val index = nextInput(1_000)
                    if (index == null) {
                        starved++
                        if (starved >= 3) {
                            diagnostics += "au$aus starved size=${data.size}"
                            break
                        }
                        continue
                    }
                    if (queueBuffer(index, data, pts, flags)) queued++
                    break
                }
                au.clear()
                auHasVcl = false
                auHasKey = false
            }

            while (SystemClock.elapsedRealtime() - startedAt < durationMs) {
                val read = input.read(chunk)
                if (read < 0) break
                bytesIn += read
                carry = AnnexB.concat(carry, chunk, read)
                var consumed = 0
                var start = AnnexB.findStartCode(carry, 0)
                while (start != null) {
                    val next = AnnexB.findStartCode(carry, start.second + 1)
                    if (next == null) break
                    val type = carry[start.second].toInt() and 0x1f
                    val nal = carry.copyOfRange(start.first, next.first)
                    when (type) {
                        7 -> { flushAu(); sps = nal }
                        8 -> { flushAu(); pps = nal }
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
                if (consumed > 0) carry = carry.copyOfRange(consumed, carry.size)
            }
            flushAu()
            val beforeIdle = frames.get()
            val idleDeadline = SystemClock.elapsedRealtime() + 2_000
            while (SystemClock.elapsedRealtime() < idleDeadline) Thread.sleep(50)
            diagnostics += "frames_during_feed=$beforeIdle frames_after_idle=${frames.get() - beforeIdle}"
        } catch (broken: Throwable) {
            error = "${broken.javaClass.simpleName}:${broken.message}"
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { surface.release() }
            runCatching { texture.release() }
            codecThread.quitSafely()
        }
        return "variant=$label codec=$codecName frames=${frames.get()} first_frame_ms=${firstFrameMs.get()} " +
            "aus=$aus queued=$queued formats=${formatChanges.get()} bytes=$bytesIn csd_sent=$csdSent " +
            "err=${error ?: "none"} codec_err=${errors.joinToString("|").ifEmpty { "none" }} " +
            "diag=${diagnostics.joinToString(";")}"
    }

    /**
     * 逐字复刻 MediaExtractor 那条能出 91 帧的循环：每轮先取输入缓冲（5 ms），
     * 再取输出缓冲（5 ms，随后 0 超时排干）。数据仍取自裸流 AU（AVCC 打包、SPS 内联）、
     * 格式表取自 MP4 轨道。
     */
    fun runCrossMp4Loop(context: Context): String {
        val raw = File(context.filesDir, FILE_NAME)
        val mp4 = File(context.filesDir, "selfcheck.mp4")
        if (!raw.isFile || !mp4.isFile) return "variant=mp4loop err=no_file"
        val extractor = android.media.MediaExtractor()
        var fmt: MediaFormat? = null
        try {
            extractor.setDataSource(mp4.absolutePath)
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                if (f.getString(MediaFormat.KEY_MIME) == "video/avc") { fmt = f; break }
            }
        } catch (broken: Throwable) {
            return "variant=mp4loop err=extract:${broken.message}"
        } finally {
            runCatching { extractor.release() }
        }
        val format = fmt ?: return "variant=mp4loop err=no_track"

        // 同步读一份提取器样本用于逐字节比对。
        val refSamples = ArrayList<ByteArray>()
        runCatching {
            val ex2 = android.media.MediaExtractor()
            ex2.setDataSource(mp4.absolutePath)
            for (i in 0 until ex2.trackCount) {
                if (ex2.getTrackFormat(i).getString(MediaFormat.KEY_MIME) == "video/avc") { ex2.selectTrack(i); break }
            }
            val scratch = java.nio.ByteBuffer.allocateDirect(4 * 1024 * 1024)
            while (true) {
                scratch.clear()
                val n = ex2.readSampleData(scratch, 0)
                if (n < 0) break
                val data = ByteArray(n)
                scratch.position(0)
                scratch.get(data)
                refSamples.add(data)
                ex2.advance()
            }
            ex2.release()
        }

        val bytes = raw.readBytes()
        val aus = ArrayList<ByteArray>()
        var sps: ByteArray? = null
        var pps: ByteArray? = null
        val au = ArrayList<ByteArray>()
        var hasVcl = false
        fun flush() {
            if (!hasVcl) { au.clear(); return }
            aus.add(frameBytes(au, avcc = true))
            au.clear(); hasVcl = false
        }
        var start = AnnexB.findStartCode(bytes, 0)
        while (start != null) {
            val next = AnnexB.findStartCode(bytes, start.second + 1)
            if (next == null) break
            val type = bytes[start.second].toInt() and 0x1f
            val nal = bytes.copyOfRange(start.first, next.first)
            when (type) {
                7 -> { if (hasVcl) flush(); sps = nal; au.add(nal) }
                8 -> { if (hasVcl) flush(); pps = nal; au.add(nal) }
                6 -> { if (hasVcl) flush(); au.add(nal) }
                1, 5 -> {
                    if (hasVcl && firstMbInSlice(nal) == 0) flush()
                    au.add(nal); hasVcl = true
                }
            }
            start = AnnexB.findStartCode(bytes, next.first)
        }
        flush()

        val cmp = buildString {
            append("ref=${refSamples.size} aus=${aus.size} ")
            var firstDiff = -1
            for (i in 0 until minOf(aus.size, refSamples.size)) {
                if (!aus[i].contentEquals(refSamples[i])) { firstDiff = i; break }
            }
            append("first_diff=$firstDiff ")
            if (firstDiff >= 0) {
                val a = aus[firstDiff]
                val r = refSamples[firstDiff]
                fun head(b: ByteArray) = b.take(12).joinToString(" ") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
                append("aus_size=${a.size} ref_size=${r.size} aus_head=[${head(a)}] ref_head=[${head(r)}] ")
            }
        }

        var codec: MediaCodec? = null
        var frames = 0
        var samples = 0
        var framesBeforeEos = -1
        var pts = 0L
        var err = "none"
        val info = MediaCodec.BufferInfo()
        try {
            val created = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            codec = created
            created.configure(format, null, null, 0)
            created.start()
            val deadline = SystemClock.elapsedRealtime() + 20_000
            var index = 0
            var eos = false
            while (SystemClock.elapsedRealtime() < deadline && !eos) {
                val inIndex = created.dequeueInputBuffer(5_000)
                if (inIndex >= 0) {
                    val buffer = created.getInputBuffer(inIndex)
                    if (buffer != null) {
                        buffer.clear()
                        if (index < aus.size) {
                            val data = aus[index++]
                            buffer.put(data)
                            created.queueInputBuffer(inIndex, 0, data.size, pts, 0)
                            pts += 33_333L
                            samples++
                        } else {
                            if (framesBeforeEos < 0) framesBeforeEos = frames
                            created.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        }
                    }
                }
                var outIndex = created.dequeueOutputBuffer(info, 5_000)
                while (outIndex >= 0) {
                    created.releaseOutputBuffer(outIndex, false)
                    frames++
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) eos = true
                    outIndex = created.dequeueOutputBuffer(info, 0)
                }
            }
        } catch (broken: Throwable) {
            err = "${broken.javaClass.simpleName}:${broken.message}"
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
        }
        return "variant=mp4loop frames=$frames samples=$samples frames_before_eos=$framesBeforeEos err=$err $cmp"
    }

    /** 把 MP4 全部样本先读进内存、关掉 extractor，再按同样的循环喂，验证「提取器会话是否开着」是否是关键。 */
    fun runMp4Buffered(context: Context, dropLast: Int = 0): String {
        val mp4 = File(context.filesDir, "selfcheck.mp4")
        if (!mp4.isFile) return "variant=mp4buf err=no_file"
        val extractor = android.media.MediaExtractor()
        var format: MediaFormat? = null
        val samples = ArrayList<ByteArray>()
        val times = ArrayList<Long>()
        try {
            extractor.setDataSource(mp4.absolutePath)
            var track = -1
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                if (f.getString(MediaFormat.KEY_MIME) == "video/avc") { format = f; track = i; break }
            }
            if (track < 0) return "variant=mp4buf err=no_track"
            extractor.selectTrack(track)
            val scratch = java.nio.ByteBuffer.allocateDirect(4 * 1024 * 1024)
            while (true) {
                scratch.clear()
                val size = extractor.readSampleData(scratch, 0)
                if (size < 0) break
                val data = ByteArray(size)
                scratch.position(0)
                scratch.get(data)
                samples.add(data)
                times.add(extractor.sampleTime)
                extractor.advance()
            }
        } catch (broken: Throwable) {
            return "variant=mp4buf err=read:${broken.message}"
        } finally {
            runCatching { extractor.release() }
        }
        val fmt = format ?: return "variant=mp4buf err=no_format"
        if (dropLast > 0) {
            repeat(minOf(dropLast, samples.size)) { samples.removeAt(samples.size - 1); times.removeAt(times.size - 1) }
        }
        var codec: MediaCodec? = null
        var frames = 0
        var framesBeforeEos = -1
        var err = "none"
        val info = MediaCodec.BufferInfo()
        try {
            val created = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            codec = created
            created.configure(fmt, null, null, 0)
            created.start()
            val deadline = SystemClock.elapsedRealtime() + 15_000
            var index = 0
            var eos = false
            while (SystemClock.elapsedRealtime() < deadline && !eos) {
                val inIndex = created.dequeueInputBuffer(5_000)
                if (inIndex >= 0) {
                    val buffer = created.getInputBuffer(inIndex)
                    if (buffer != null) {
                        buffer.clear()
                        if (index < samples.size) {
                            buffer.put(samples[index])
                            created.queueInputBuffer(inIndex, 0, samples[index].size, times[index], 0)
                            index++
                        } else {
                            if (framesBeforeEos < 0) framesBeforeEos = frames
                            created.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        }
                    }
                }
                var outIndex = created.dequeueOutputBuffer(info, 5_000)
                while (outIndex >= 0) {
                    created.releaseOutputBuffer(outIndex, false)
                    frames++
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) eos = true
                    outIndex = created.dequeueOutputBuffer(info, 0)
                }
            }
        } catch (broken: Throwable) {
            err = "${broken.javaClass.simpleName}:${broken.message}"
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
        }
        return "variant=mp4buf drop=$dropLast samples=${samples.size} frames=$frames frames_before_eos=$framesBeforeEos err=$err"
    }

    /** AVCC 形式参数集：4 字节大端长度 + NAL（MediaFormat csd-0/csd-1 的常见约定）。 */
    private fun avccNal(nal: ByteArray): ByteArray {
        val payload = AnnexB.withoutStartCode(nal)
        val out = ByteArray(4 + payload.size)
        out[0] = (payload.size ushr 24).toByte()
        out[1] = (payload.size ushr 16).toByte()
        out[2] = (payload.size ushr 8).toByte()
        out[3] = payload.size.toByte()
        payload.copyInto(out, 4)
        return out
    }

    private fun openCodec(
        config: Config,
        sps: ByteArray?,
        pps: ByteArray?,
        surface: Surface?,
        baseFormat: MediaFormat? = null,
    ): MediaCodec? {
        if (baseFormat == null && config.useCsd && (sps == null || pps == null)) return null
        val format = baseFormat
            ?: MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, 1920, 1080)
        if (baseFormat == null && config.useCsd && sps != null && pps != null) {
            format.setByteBuffer("csd-0", java.nio.ByteBuffer.wrap(AnnexB.withoutStartCode(sps)))
            format.setByteBuffer("csd-1", java.nio.ByteBuffer.wrap(AnnexB.withoutStartCode(pps)))
        }
        if (config.lowLatency) format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
        val created = config.codecName?.let { MediaCodec.createByCodecName(it) }
            ?: MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        created.configure(format, surface, null, 0)
        created.start()
        return created
    }

    const val FILE_NAME = "selfcheck.h264"
}
