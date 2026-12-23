package io.github.mangi.eta.agent.browser

import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.io.RandomAccessFile

internal class TrackInput(
    val file: File,
    val track: FragTrack,
    val samples: List<FragSample>,
)

/**
 * 写一个普通（非分片）mp4：ftyp + mdat + moov。
 *
 * 两条轨各一个 chunk，样本按解码顺序写入，B 帧重排用 ctts 表达。`stsd` 直接
 * 拷贝源轨，编解码器参数（avcC 等）不重建。
 */
internal object Mp4FileWriter {

    fun write(output: File, video: TrackInput, audio: TrackInput) {
        val videoDurations = durationsOf(video.samples)
        val audioDurations = durationsOf(audio.samples)
        val videoEnd = endTime(video.samples, videoDurations)
        val audioEnd = endTime(audio.samples, audioDurations)
        val videoStart = video.samples.first().dts * MOVIE_TIMESCALE / video.track.timescale
        val audioStart = audio.samples.first().dts * MOVIE_TIMESCALE / audio.track.timescale
        val baseStart = minOf(videoStart, audioStart)
        val videoDelay = videoStart - baseStart
        val audioDelay = audioStart - baseStart
        val videoMs = videoEnd * MOVIE_TIMESCALE / video.track.timescale
        val audioMs = audioEnd * MOVIE_TIMESCALE / audio.track.timescale
        val movieMs = maxOf(videoDelay + videoMs, audioDelay + audioMs)

        val videoBytes = totalBytes(video.samples)
        val audioBytes = totalBytes(audio.samples)
        val mdatPayload = videoBytes + audioBytes
        val headerSize = if (mdatPayload + 8 > 0xFFFFFFFFL) 16 else 8
        val videoChunk = FTYP.size.toLong() + headerSize
        val audioChunk = videoChunk + videoBytes

        BufferedOutputStream(FileOutputStream(output), 1 shl 20).use { stream ->
            stream.write(FTYP)
            stream.write(mdatHeader(mdatPayload + headerSize, headerSize))
            copySamples(video, stream)
            copySamples(audio, stream)
            stream.write(
                container(
                    "moov",
                    mvhdBox(movieMs),
                    trak(video, videoDurations, videoChunk, 1, videoEnd, videoDelay, videoMs),
                    trak(audio, audioDurations, audioChunk, 2, audioEnd, audioDelay, audioMs),
                ),
            )
        }
    }

    private fun trak(
        input: TrackInput,
        durations: LongArray,
        chunkOffset: Long,
        trackId: Int,
        endTs: Long,
        delayMs: Long,
        mediaMs: Long,
    ): ByteArray {
        val samples = input.samples
        val handler = input.track.handler
        val stbl = container(
            "stbl",
            input.track.stsd,
            sttsBox(durations),
            stscBox(samples.size),
            stszBox(samples),
            stcoBox(chunkOffset),
            *listOfNotNull(cttsBox(samples), stssBox(samples)).toTypedArray(),
        )
        val minf = if (handler == HANDLER_VIDEO) {
            container("minf", vmhdBox(), dinfBox(), stbl)
        } else {
            container("minf", smhdBox(), dinfBox(), stbl)
        }
        val mdia = container(
            "mdia",
            mdhdBox(input.track.timescale, endTs, input.track.language),
            hdlrBox(handler),
            minf,
        )
        val edits = if (delayMs > 0) {
            container("edts", elstBox(delayMs, mediaMs))
        } else {
            null
        }
        val width = if (handler == HANDLER_VIDEO) input.track.width else 0
        val height = if (handler == HANDLER_VIDEO) input.track.height else 0
        return container(
            "trak",
            tkhdBox(trackId, delayMs + mediaMs, width, height, handler),
            *listOfNotNull(edits, mdia).toTypedArray(),
        )
    }

    private fun copySamples(input: TrackInput, stream: OutputStream) {
        RandomAccessFile(input.file, "r").use { handle ->
            var buffer = ByteArray(COPY_CHUNK)
            for (sample in input.samples) {
                if (sample.size > buffer.size) buffer = ByteArray(sample.size)
                handle.seek(sample.offset)
                handle.readFully(buffer, 0, sample.size)
                stream.write(buffer, 0, sample.size)
            }
        }
    }

    private fun durationsOf(samples: List<FragSample>): LongArray {
        val out = LongArray(samples.size)
        var fallback = 0L
        for (index in samples.indices) {
            var duration = samples[index].duration
            if (duration <= 0 && index + 1 < samples.size) {
                duration = samples[index + 1].dts - samples[index].dts
            }
            if (duration <= 0) duration = fallback
            if (duration <= 0) duration = 1
            fallback = duration
            out[index] = duration
        }
        return out
    }

    private fun endTime(samples: List<FragSample>, durations: LongArray): Long {
        if (samples.isEmpty()) return 0
        val first = samples.first().dts
        var end = 0L
        for (index in samples.indices) {
            val time = samples[index].dts - first + durations[index]
            if (time > end) end = time
        }
        return end
    }

    private fun totalBytes(samples: List<FragSample>): Long {
        var total = 0L
        for (sample in samples) total += sample.size
        return total
    }

    private fun mdatHeader(totalSize: Long, headerSize: Int): ByteArray = if (headerSize == 8) {
        Bytes().u32(totalSize).ascii("mdat").toByteArray()
    } else {
        Bytes().u32(1).ascii("mdat").u64(totalSize).toByteArray()
    }

    private val FTYP: ByteArray by lazy {
        box(
            "ftyp",
            Bytes()
                .ascii("isom").u32(512)
                .ascii("isom").ascii("iso2").ascii("avc1").ascii("mp41")
                .toByteArray(),
        )
    }

    private val MATRIX: ByteArray by lazy {
        Bytes()
            .u32(0x00010000).u32(0).u32(0)
            .u32(0).u32(0x00010000).u32(0)
            .u32(0).u32(0).u32(0x40000000)
            .toByteArray()
    }

    private fun mvhdBox(movieMs: Long): ByteArray = fullBox(
        "mvhd", 0, 0,
        Bytes()
            .u32(0).u32(0).u32(MOVIE_TIMESCALE).u32(movieMs)
            .u32(0x00010000).u16(0x0100).u16(0)
            .zeros(8).bytes(MATRIX).zeros(24).u32(3)
            .toByteArray(),
    )

    private fun tkhdBox(trackId: Int, movieMs: Long, width: Int, height: Int, handler: String): ByteArray =
        fullBox(
            "tkhd", 0, 3,
            Bytes()
                .u32(0).u32(0).u32(trackId.toLong()).u32(0).u32(movieMs)
                .zeros(8).u16(0).u16(0)
                .u16(if (handler == HANDLER_AUDIO) 0x0100 else 0).u16(0)
                .bytes(MATRIX)
                .u32(width.toLong() shl 16).u32(height.toLong() shl 16)
                .toByteArray(),
        )

    private fun mdhdBox(timescale: Long, duration: Long, language: Int): ByteArray =
        fullBox(
            "mdhd", 0, 0,
            Bytes()
                .u32(0).u32(0).u32(timescale).u32(duration)
                .u16(if (language == 0) DEFAULT_LANGUAGE else language).u16(0)
                .toByteArray(),
        )

    private fun hdlrBox(handler: String): ByteArray {        val name = if (handler == HANDLER_VIDEO) "VideoHandler\u0000" else "SoundHandler\u0000"
        return fullBox("hdlr", 0, 0, Bytes().u32(0).ascii(handler).zeros(12).ascii(name).toByteArray())
    }

    private fun elstBox(delayMs: Long, mediaMs: Long): ByteArray =
        fullBox(
            "elst", 0, 0,
            Bytes()
                .u32(2)
                .u32(delayMs).i32(-1).u16(1).u16(0)
                .u32(mediaMs).u32(0).u16(1).u16(0)
                .toByteArray(),
        )

    private fun vmhdBox(): ByteArray =
        fullBox("vmhd", 0, 1, Bytes().u16(0).u16(0).u16(0).u16(0).toByteArray())

    private fun smhdBox(): ByteArray =
        fullBox("smhd", 0, 0, Bytes().u16(0).u16(0).toByteArray())

    private fun dinfBox(): ByteArray = box(
        "dinf",
        fullBox(
            "dref", 0, 0,
            Bytes().u32(1).bytes(fullBox("url ", 0, 1, ByteArray(0))).toByteArray(),
        ),
    )

    private fun sttsBox(durations: LongArray): ByteArray {
        val counts = ArrayList<Long>()
        val deltas = ArrayList<Long>()
        for (duration in durations) {
            if (deltas.isNotEmpty() && deltas.last() == duration) {
                counts[counts.size - 1] = counts.last() + 1
            } else {
                counts += 1
                deltas += duration
            }
        }
        val body = Bytes().u32(counts.size.toLong())
        for (index in counts.indices) body.u32(counts[index]).u32(deltas[index])
        return fullBox("stts", 0, 0, body.toByteArray())
    }

    private fun stscBox(sampleCount: Int): ByteArray =
        fullBox("stsc", 0, 0, Bytes().u32(1).u32(1).u32(sampleCount.toLong()).u32(1).toByteArray())

    private fun stszBox(samples: List<FragSample>): ByteArray {
        val body = Bytes().u32(0).u32(samples.size.toLong())
        for (sample in samples) body.u32(sample.size.toLong())
        return fullBox("stsz", 0, 0, body.toByteArray())
    }

    private fun stcoBox(chunkOffset: Long): ByteArray =
        fullBox("stco", 0, 0, Bytes().u32(1).u32(chunkOffset).toByteArray())

    private fun cttsBox(samples: List<FragSample>): ByteArray? {
        if (samples.all { it.cto == 0 }) return null
        val negative = samples.any { it.cto < 0 }
        val counts = ArrayList<Long>()
        val offsets = ArrayList<Int>()
        for (sample in samples) {
            if (offsets.isNotEmpty() && offsets.last() == sample.cto) {
                counts[counts.size - 1] = counts.last() + 1
            } else {
                counts += 1
                offsets += sample.cto
            }
        }
        val body = Bytes().u32(counts.size.toLong())
        for (index in counts.indices) body.u32(counts[index]).i32(offsets[index])
        return fullBox("ctts", if (negative) 1 else 0, 0, body.toByteArray())
    }

    private fun stssBox(samples: List<FragSample>): ByteArray? {
        val sync = ArrayList<Int>()
        for (index in samples.indices) {
            if (samples[index].sync) sync += index + 1
        }
        if (sync.isEmpty() || sync.size == samples.size) return null
        val body = Bytes().u32(sync.size.toLong())
        for (index in sync) body.u32(index.toLong())
        return fullBox("stss", 0, 0, body.toByteArray())
    }

    private fun box(type: String, payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(payload.size + 8)
        out.write(Bytes().u32((payload.size + 8).toLong()).ascii(type).toByteArray())
        out.write(payload)
        return out.toByteArray()
    }

    private fun fullBox(type: String, version: Int, flags: Int, payload: ByteArray): ByteArray {
        val body = Bytes()
            .bytes(
                byteArrayOf(
                    version.toByte(),
                    (flags ushr 16).toByte(),
                    (flags ushr 8).toByte(),
                    flags.toByte(),
                ),
            )
            .bytes(payload)
            .toByteArray()
        return box(type, body)
    }

    private fun container(type: String, vararg children: ByteArray): ByteArray {
        var payloadSize = 0
        for (child in children) payloadSize += child.size
        val out = ByteArrayOutputStream(payloadSize + 8)
        out.write(Bytes().u32((payloadSize + 8).toLong()).ascii(type).toByteArray())
        for (child in children) out.write(child)
        return out.toByteArray()
    }

    private class Bytes {
        private val stream = ByteArrayOutputStream()

        fun u16(value: Int): Bytes = apply {
            stream.write((value ushr 8) and 0xFF)
            stream.write(value and 0xFF)
        }

        fun u32(value: Long): Bytes = apply {
            u16(((value ushr 16) and 0xFFFF).toInt())
            u16((value and 0xFFFF).toInt())
        }

        fun i32(value: Int): Bytes = u32(value.toLong() and 0xFFFFFFFFL)

        fun u64(value: Long): Bytes = apply {
            u32((value ushr 32) and 0xFFFFFFFFL)
            u32(value and 0xFFFFFFFFL)
        }

        fun ascii(value: String): Bytes = apply {
            stream.write(value.toByteArray(Charsets.US_ASCII))
        }

        fun bytes(value: ByteArray): Bytes = apply { stream.write(value) }

        fun zeros(count: Int): Bytes = apply { repeat(count) { stream.write(0) } }

        fun toByteArray(): ByteArray = stream.toByteArray()
    }

    private const val HANDLER_VIDEO = "vide"
    private const val HANDLER_AUDIO = "soun"
    private const val MOVIE_TIMESCALE = 1000L
    private const val DEFAULT_LANGUAGE = 0x55C4
    private const val COPY_CHUNK = 256 * 1024
}
