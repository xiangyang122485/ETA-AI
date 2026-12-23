package io.github.mangi.eta.agent.browser

import java.io.ByteArrayOutputStream
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FragMp4RemuxTest {

    @Test
    fun parsesSampleTimesAndSyncFlags() {
        val source = FragMp4Source.read(writeTemp(videoFile()))

        assertEquals(1, source.tracks.size)
        val track = source.tracks.single()
        assertEquals(1, track.id)
        assertEquals("vide", track.handler)
        assertEquals(90000L, track.timescale)
        assertEquals(640, track.width)
        assertEquals(360, track.height)

        val samples = source.samples(1)
        assertEquals(3, samples.size)
        assertEquals(listOf(0L, 3000L, 6000L), samples.map { it.dts })
        assertEquals(listOf(3000L, 3000L, 3000L), samples.map { it.duration })
        assertEquals(listOf(0, 6000, 3000), samples.map { it.cto })
        assertEquals(listOf(true, false, false), samples.map { it.sync })
        assertEquals(listOf(10, 20, 30), samples.map { it.size })
        assertEquals(samples.first().offset + 30, samples.last().offset)
    }

    @Test
    fun mergesBothTracksIntoPlayableLayout() {
        val video = writeTemp(videoFile())
        val audio = writeTemp(audioFile())
        val output = File(video.parentFile, "merged.mp4")

        assertTrue(Mp4Remux.merge(video, audio, output))

        val bytes = output.readBytes()
        assertEquals("ftyp", String(bytes, 4, 4, Charsets.US_ASCII))
        assertTrue(count(bytes, "moov") == 1)
        assertTrue(count(bytes, "mdat") == 1)
        assertEquals(2, count(bytes, "trak"))
        assertEquals(1, count(bytes, "ctts"))
        assertEquals(1, count(bytes, "elst"))

        val parsed = FragMp4Source.read(output)
        assertEquals(listOf("vide", "soun"), parsed.tracks.map { it.handler })
        assertEquals(listOf(90000L, 48000L), parsed.tracks.map { it.timescale })
    }

    @Test
    fun trackDurationIgnoresCompositionOverhang() {
        val video = writeTemp(videoFile())
        val audio = writeTemp(audioFile())
        val output = File(video.parentFile, "merged.mp4")

        assertTrue(Mp4Remux.merge(video, audio, output))

        assertEquals(listOf(9000L, 3072L), mediaDurations(output.readBytes()))
    }

    @Test
    fun missingMoovFails() {
        val broken = writeTemp(byteArrayOf(0, 0, 0, 8, 0x66, 0x74, 0x79, 0x70))
        val output = File(broken.parentFile, "merged.mp4")
        val audio = writeTemp(audioFile())
        assertFalse(Mp4Remux.merge(broken, audio, output))
        assertFalse(output.exists())
    }

    @Test
    fun encryptedFragmentIsRejected() {
        val init = moov(
            trak(trackId = 1, timescale = 90000, handler = "vide", width = 640, height = 360, stsd = stsd("avc1")),
        )
        val mfhd = fullBox("mfhd", 0, 0, bytes { u32(1) })
        val tfhd = fullBox("tfhd", 0, 0x020000, bytes { u32(1) })
        val tfdt = fullBox("tfdt", 0, 0, bytes { u32(0) })
        val senc = fullBox("senc", 0, 0x2, bytes { u32(1) })
        val trun = buildTrun(
            sizes = intArrayOf(10),
            durations = longArrayOf(3000),
            ctos = intArrayOf(0),
            sync = booleanArrayOf(true),
            dataOffset = 0,
        )
        val file = writeTemp(init + box("moof", mfhd + box("traf", tfhd + tfdt + senc + trun)) + box("mdat", ByteArray(10)))

        val failure = runCatching { FragMp4Source.read(file) }.exceptionOrNull()

        assertTrue(failure is IllegalStateException)
        assertEquals("加密片段", failure?.message)
    }

    private fun count(bytes: ByteArray, name: String): Int {
        var total = 0
        var index = 4
        while (index + 4 <= bytes.size) {
            if (String(bytes, index, 4, Charsets.US_ASCII) == name) total++
            index++
        }
        return total
    }

    private fun mediaDurations(bytes: ByteArray): List<Long> {
        val out = ArrayList<Long>()
        var index = 4
        while (index + 4 <= bytes.size) {
            if (String(bytes, index, 4, Charsets.US_ASCII) == "mdhd") {
                val start = index - 4
                out += ((bytes[start + 24].toLong() and 0xFF) shl 24) or
                    ((bytes[start + 25].toLong() and 0xFF) shl 16) or
                    ((bytes[start + 26].toLong() and 0xFF) shl 8) or
                    (bytes[start + 27].toLong() and 0xFF)
            }
            index++
        }
        return out
    }

    private fun writeTemp(data: ByteArray): File {
        val dir = File(System.getProperty("java.io.tmpdir"), "eta-remux-${System.nanoTime()}")
        dir.mkdirs()
        val file = File(dir, "track.bin")
        file.writeBytes(data)
        return file
    }

    private fun videoFile(): ByteArray {
        val init = moov(
            trak(trackId = 1, timescale = 90000, handler = "vide", width = 640, height = 360, stsd = stsd("avc1")),
        )
        val fragment = fragment(
            trackId = 1,
            decodeTime = 0,
            sizes = intArrayOf(10, 20, 30),
            durations = longArrayOf(3000, 3000, 3000),
            ctos = intArrayOf(0, 6000, 3000),
            sync = booleanArrayOf(true, false, false),
        )
        return init + fragment
    }

    private fun audioFile(): ByteArray {
        val init = moov(
            trak(trackId = 2, timescale = 48000, handler = "soun", width = 0, height = 0, stsd = stsd("mp4a")),
        )
        val fragment = fragment(
            trackId = 2,
            decodeTime = 960,
            sizes = intArrayOf(5, 6, 7),
            durations = longArrayOf(1024, 1024, 1024),
            ctos = intArrayOf(0, 0, 0),
            sync = booleanArrayOf(true, true, true),
        )
        return init + fragment
    }

    private fun moov(trak: ByteArray): ByteArray = box("moov", mvhd() + trak)

    private fun mvhd(): ByteArray = fullBox("mvhd", 0, 0, ByteArray(96))

    private fun trak(
        trackId: Int,
        timescale: Long,
        handler: String,
        width: Int,
        height: Int,
        stsd: ByteArray,
    ): ByteArray {
        val tkhd = fullBox("tkhd", 0, 3, bytes {
            u32(0); u32(0); u32(trackId.toLong()); u32(0); u32(9000)
            u32(0); u32(0); u32(0); u32(0)
            u32(0); u32(0); u32(0)
            u32(0); u32(0); u32(0x40000000)
            u32(width.toLong() shl 16); u32(height.toLong() shl 16)
        })
        val mdhd = fullBox("mdhd", 0, 0, bytes {
            u32(0); u32(0); u32(timescale); u32(9000); u32(0x55C40000)
        })
        val hdlr = fullBox("hdlr", 0, 0, bytes { u32(0); ascii(handler); u32(0); u32(0); u32(0) })
        val stbl = box("stbl", stsd)
        val minf = box("minf", stbl)
        return box("trak", tkhd + box("mdia", mdhd + hdlr + minf))
    }

    private fun stsd(entry: String): ByteArray =
        fullBox("stsd", 0, 0, bytes { u32(1); u32(16); ascii(entry) })

    private fun fragment(
        trackId: Int,
        decodeTime: Long,
        sizes: IntArray,
        durations: LongArray,
        ctos: IntArray,
        sync: BooleanArray,
    ): ByteArray {
        val mfhd = fullBox("mfhd", 0, 0, bytes { u32(1) })
        val tfhd = fullBox("tfhd", 0, 0x020000, bytes { u32(trackId.toLong()) })
        val tfdt = fullBox("tfdt", 0, 0, bytes { u32(decodeTime) })
        // trun 的长度与 data_offset 取值无关，先按 0 布局一次算出 moof 总长再回填
        val probe = buildTrun(sizes, durations, ctos, sync, 0)
        val moofSize = box("moof", mfhd + box("traf", tfhd + tfdt + probe)).size
        val trun = buildTrun(sizes, durations, ctos, sync, moofSize + 8)
        val moof = box("moof", mfhd + box("traf", tfhd + tfdt + trun))
        val payload = ByteArrayOutputStream()
        for (size in sizes) repeat(size) { payload.write(0x5A) }
        return moof + box("mdat", payload.toByteArray())
    }

    private fun buildTrun(
        sizes: IntArray,
        durations: LongArray,
        ctos: IntArray,
        sync: BooleanArray,
        dataOffset: Int = 0,
    ): ByteArray {
        val body = bytes {
            u32(sizes.size.toLong())
            i32(dataOffset)
            for (index in sizes.indices) {
                u32(durations[index]); u32(sizes[index].toLong())
                u32(if (sync[index]) 0x02000000L else 0x01010000L)
                i32(ctos[index])
            }
        }
        return fullBox("trun", 1, 0x1 or 0x100 or 0x200 or 0x400 or 0x800, body)
    }

    private fun box(type: String, payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(payload.size + 8)
        writeU32(out, payload.size + 8)
        out.write(type.toByteArray(Charsets.US_ASCII))
        out.write(payload)
        return out.toByteArray()
    }

    private fun fullBox(type: String, version: Int, flags: Int, payload: ByteArray): ByteArray =
        box(
            type,
            byteArrayOf(version.toByte(), (flags ushr 16).toByte(), (flags ushr 8).toByte(), flags.toByte()) + payload,
        )

    private fun writeU32(out: ByteArrayOutputStream, value: Int) {
        out.write((value ushr 24) and 0xFF)
        out.write((value ushr 16) and 0xFF)
        out.write((value ushr 8) and 0xFF)
        out.write(value and 0xFF)
    }

    private fun bytes(block: Writer.() -> Unit): ByteArray {
        val writer = Writer()
        writer.block()
        return writer.toByteArray()
    }

    private class Writer {
        private val out = ByteArrayOutputStream()

        fun u32(value: Long) {
            out.write(((value ushr 24) and 0xFF).toInt())
            out.write(((value ushr 16) and 0xFF).toInt())
            out.write(((value ushr 8) and 0xFF).toInt())
            out.write((value and 0xFF).toInt())
        }

        fun i32(value: Int) = u32(value.toLong() and 0xFFFFFFFFL)

        fun ascii(value: String) {
            out.write(value.toByteArray(Charsets.US_ASCII))
        }

        fun toByteArray(): ByteArray = out.toByteArray()
    }
}
