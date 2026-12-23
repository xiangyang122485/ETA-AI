package io.github.mangi.eta.agent.browser

import java.io.File
import java.io.RandomAccessFile

/** 一条轨的静态信息；`stsd` 原样保留，编解码器参数不重建。 */
internal class FragTrack(
    val id: Int,
    val timescale: Long,
    val handler: String,
    val stsd: ByteArray,
    val width: Int,
    val height: Int,
    val language: Int,
)

/** 样本在源文件中的位置与时间；`cto` 是组合偏移，单位同轨道 timescale。 */
internal class FragSample(
    val offset: Long,
    val size: Int,
    val dts: Long,
    val duration: Long,
    val cto: Int,
    val sync: Boolean,
)

/**
 * 最小 fMP4 解复用：读 moov 取轨信息，读 moof/traf/trun 取样本位置与解码时间。
 *
 * 只覆盖 DASH 分轨下载产出的形态（moov 在前、每段一个 moof+mdat）；遇到加密
 * 片段直接失败，由调用方改走分轨保存。
 */
internal class FragMp4Source(
    val tracks: List<FragTrack>,
    private val trackSamples: Map<Int, List<FragSample>>,
) {

    fun samples(trackId: Int): List<FragSample> = trackSamples[trackId].orEmpty()

    companion object {
        fun read(file: File): FragMp4Source {
            val tracks = ArrayList<FragTrack>()
            val samples = HashMap<Int, MutableList<FragSample>>()
            RandomAccessFile(file, "r").use { handle ->
                val length = handle.length()
                var position = 0L
                while (position + 8 <= length) {
                    handle.seek(position)
                    val size32 = handle.readInt().toLong() and 0xFFFFFFFFL
                    val typeBytes = ByteArray(4)
                    handle.readFully(typeBytes)
                    val type = String(typeBytes, Charsets.US_ASCII)
                    var size = size32
                    if (size32 == 1L) {
                        size = handle.readLong()
                    } else if (size32 == 0L) {
                        size = length - position
                    }
                    if (size < 8 || position + size > length) break
                    if ((type == "moov" || type == "moof") && size <= MAX_BOX) {
                        val body = ByteArray(size.toInt())
                        handle.seek(position)
                        handle.readFully(body)
                        if (type == "moov") parseMoov(body, tracks) else parseMoof(body, position, samples)
                    }
                    position += size
                }
            }
            if (tracks.isEmpty()) throw IllegalStateException("moov 缺失")
            return FragMp4Source(tracks, samples)
        }

        private fun parseMoov(bytes: ByteArray, out: MutableList<FragTrack>) {
            for (box in children(bytes, 8, bytes.size)) {
                if (box.type == "trak") parseTrak(bytes, box)?.let(out::add)
            }
        }

        private fun parseTrak(bytes: ByteArray, trak: MemBox): FragTrack? {
            var id = 0
            var timescale = 0L
            var handler = ""
            var stsd: ByteArray? = null
            var width = 0
            var height = 0
            var language = 0
            for (child in children(bytes, trak.start + 8, trak.end)) {
                when (child.type) {
                    "tkhd" -> {
                        val payload = child.start + 8
                        val version = bytes[payload].toInt() and 0xFF
                        id = u32(bytes, payload + if (version == 1) 20 else 12).toInt()
                        width = (u32(bytes, child.end - 8) ushr 16).toInt()
                        height = (u32(bytes, child.end - 4) ushr 16).toInt()
                    }
                    "mdia" -> for (media in children(bytes, child.start + 8, child.end)) {
                        when (media.type) {
                            "mdhd" -> {
                                val payload = media.start + 8
                                val version = bytes[payload].toInt() and 0xFF
                                if (version == 1) {
                                    timescale = u32(bytes, payload + 20)
                                    language = u16(bytes, payload + 28)
                                } else {
                                    timescale = u32(bytes, payload + 12)
                                    language = u16(bytes, payload + 20)
                                }
                            }
                            "hdlr" -> handler = String(bytes, media.start + 16, 4, Charsets.US_ASCII)
                            "minf" -> for (info in children(bytes, media.start + 8, media.end)) {
                                if (info.type != "stbl") continue
                                for (table in children(bytes, info.start + 8, info.end)) {
                                    if (table.type == "stsd") {
                                        stsd = bytes.copyOfRange(table.start, table.end)
                                    }
                                }
                            }
                        }
                    }
                }
            }
            if (id <= 0 || timescale <= 0 || stsd == null || handler.isEmpty()) return null
            return FragTrack(id, timescale, handler, stsd!!, width, height, language)
        }

        private fun parseMoof(
            bytes: ByteArray,
            moofStart: Long,
            out: MutableMap<Int, MutableList<FragSample>>,
        ) {
            for (box in children(bytes, 8, bytes.size)) {
                if (box.type == "traf") parseTraf(bytes, box, moofStart, out)
            }
        }

        private fun parseTraf(
            bytes: ByteArray,
            traf: MemBox,
            moofStart: Long,
            out: MutableMap<Int, MutableList<FragSample>>,
        ) {
            var trackId = 0
            var baseDataOffset = -1L
            var defaultDuration = 0L
            var defaultSize = 0
            var defaultFlags = 0L
            var decodeTime = 0L
            val truns = ArrayList<MemBox>()
            for (child in children(bytes, traf.start + 8, traf.end)) {
                when (child.type) {
                    "tfhd" -> {
                        val payload = child.start + 8
                        val flags = u32(bytes, payload) and 0xFFFFFF
                        trackId = u32(bytes, payload + 4).toInt()
                        var cursor = payload + 8
                        if (flags and 0x1 != 0L) {
                            baseDataOffset = u64(bytes, cursor)
                            cursor += 8
                        }
                        if (flags and 0x2 != 0L) cursor += 4
                        if (flags and 0x8 != 0L) {
                            defaultDuration = u32(bytes, cursor)
                            cursor += 4
                        }
                        if (flags and 0x10 != 0L) {
                            defaultSize = u32(bytes, cursor).toInt()
                            cursor += 4
                        }
                        if (flags and 0x20 != 0L) defaultFlags = u32(bytes, cursor)
                    }
                    "tfdt" -> {
                        val payload = child.start + 8
                        decodeTime = if ((bytes[payload].toInt() and 0xFF) == 1) {
                            u64(bytes, payload + 4)
                        } else {
                            u32(bytes, payload + 4)
                        }
                    }
                    "trun" -> truns += child
                    "senc", "saiz", "saio" -> throw IllegalStateException("加密片段")
                }
            }
            if (trackId <= 0) return
            val base = if (baseDataOffset >= 0) baseDataOffset else moofStart
            var dataCursor = base
            val list = out.getOrPut(trackId) { ArrayList() }
            for (trun in truns) {
                val payload = trun.start + 8
                val flags = u32(bytes, payload) and 0xFFFFFF
                val count = u32(bytes, payload + 4).toInt()
                var cursor = payload + 8
                var dataOffset: Long? = null
                if (flags and 0x1 != 0L) {
                    dataOffset = u32(bytes, cursor).toInt().toLong()
                    cursor += 4
                }
                var firstFlags: Long? = null
                if (flags and 0x4 != 0L) {
                    firstFlags = u32(bytes, cursor)
                    cursor += 4
                }
                if (dataOffset != null) dataCursor = base + dataOffset
                val perDuration = flags and 0x100 != 0L
                val perSize = flags and 0x200 != 0L
                val perFlags = flags and 0x400 != 0L
                val perCto = flags and 0x800 != 0L
                for (index in 0 until count) {
                    val duration = if (perDuration) {
                        val value = u32(bytes, cursor)
                        cursor += 4
                        value
                    } else {
                        defaultDuration
                    }
                    val size = if (perSize) {
                        val value = u32(bytes, cursor).toInt()
                        cursor += 4
                        value
                    } else {
                        defaultSize
                    }
                    val sampleFlags = when {
                        perFlags -> {
                            val value = u32(bytes, cursor)
                            cursor += 4
                            value
                        }
                        index == 0 && firstFlags != null -> firstFlags
                        else -> defaultFlags
                    }
                    val cto = if (perCto) {
                        val value = u32(bytes, cursor).toInt()
                        cursor += 4
                        value
                    } else {
                        0
                    }
                    if (size <= 0) throw IllegalStateException("样本大小为 0")
                    val sync = sampleFlags and SAMPLE_FLAG_NON_SYNC == 0L
                    list += FragSample(dataCursor, size, decodeTime, duration, cto, sync)
                    dataCursor += size
                    decodeTime += duration
                }
            }
        }

        private fun children(bytes: ByteArray, start: Int, end: Int): List<MemBox> {
            val out = ArrayList<MemBox>()
            var position = start
            while (position + 8 <= end) {
                var size = u32(bytes, position)
                val type = String(bytes, position + 4, 4, Charsets.US_ASCII)
                if (size == 1L) {
                    if (position + 16 > end) break
                    size = u64(bytes, position + 8)
                } else if (size == 0L) {
                    size = (end - position).toLong()
                }
                if (size < 8 || position + size > end) break
                out += MemBox(type, position, size.toInt())
                position += size.toInt()
            }
            return out
        }

        private fun u16(bytes: ByteArray, at: Int): Int =
            ((bytes[at].toInt() and 0xFF) shl 8) or (bytes[at + 1].toInt() and 0xFF)

        private fun u32(bytes: ByteArray, at: Int): Long =
            ((bytes[at].toLong() and 0xFF) shl 24) or
                ((bytes[at + 1].toLong() and 0xFF) shl 16) or
                ((bytes[at + 2].toLong() and 0xFF) shl 8) or
                (bytes[at + 3].toLong() and 0xFF)

        private fun u64(bytes: ByteArray, at: Int): Long =
            (u32(bytes, at) shl 32) or u32(bytes, at + 4)

        private const val MAX_BOX = 64L * 1024 * 1024
        private const val SAMPLE_FLAG_NON_SYNC = 0x10000L
    }

    private class MemBox(val type: String, val start: Int, val size: Int) {
        val end: Int get() = start + size
    }
}
