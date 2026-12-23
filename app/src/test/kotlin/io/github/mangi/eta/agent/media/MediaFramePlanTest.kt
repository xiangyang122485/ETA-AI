package io.github.mangi.eta.agent.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 取帧计划的每条数字规则都在 JVM 里判，不碰解码器。
 *
 * 重点是三类"不许猜"的边界：时长读不到、请求窗口落在时长之外、预算到顶后还剩哪些点没送出。
 */
class MediaFramePlanTest {
    @Test
    fun frameCountAndLongEdgeClampInsteadOfRejecting() {
        assertEquals(MediaFramePlan.DEFAULT_FRAME_COUNT, MediaFramePlan.frameCount(null))
        assertEquals(1, MediaFramePlan.frameCount(1))
        assertEquals(1, MediaFramePlan.frameCount(-5))
        assertEquals(MediaFramePlan.MAX_FRAME_COUNT, MediaFramePlan.frameCount(999))
        assertEquals(MediaFramePlan.DEFAULT_LONG_EDGE, MediaFramePlan.longEdge(null))
        assertEquals(MediaFramePlan.MIN_LONG_EDGE, MediaFramePlan.longEdge(1))
        assertEquals(MediaFramePlan.DEFAULT_LONG_EDGE, MediaFramePlan.longEdge(8_000))
    }

    @Test
    fun windowUsesRealDurationAndClampsRequestedEnd() {
        assertEquals(
            MediaFrameWindow(0L, 10_000L),
            MediaFramePlan.resolveWindow(durationMs = 10_000L, requestedStartMs = null, requestedEndMs = null),
        )
        assertEquals(
            MediaFrameWindow(2_000L, 10_000L),
            MediaFramePlan.resolveWindow(10_000L, 2_000L, 30_000L),
        )
        assertEquals(
            MediaFrameWindow(0L, 3_000L),
            MediaFramePlan.resolveWindow(10_000L, null, 3_000L),
        )
    }

    /** 时长读不到与窗口不成立是两件事，都返回 null 由调用方分档报错，不许折成一个"能抽帧"的区间。 */
    @Test
    fun windowRefusesToInventDurationOrAcceptDegenerateRange() {
        assertNull(MediaFramePlan.resolveWindow(null, null, null))
        assertNull(MediaFramePlan.resolveWindow(0L, null, null))
        assertNull(MediaFramePlan.resolveWindow(-1L, null, null))
        // 起点已经在时长之外：折不出区间。
        assertNull(MediaFramePlan.resolveWindow(10_000L, 12_000L, null))
        // 终点不晚于起点：这是请求本身不成立，不许悄悄换成"取到媒体结尾"。
        assertNull(MediaFramePlan.resolveWindow(10_000L, 5_000L, 5_000L))
        assertNull(MediaFramePlan.resolveWindow(10_000L, 5_000L, 4_000L))
        // 没有时长元数据但给了完整窗口：按窗口走，不猜时长。
        assertEquals(
            MediaFrameWindow(1_000L, 5_000L),
            MediaFramePlan.resolveWindow(null, 1_000L, 5_000L),
        )
    }

    @Test
    fun timestampsSitAtSegmentMiddlesInsideTheWindow() {
        val window = MediaFrameWindow(0L, 12_000L)
        val points = MediaFramePlan.timestamps(window, 6)
        assertEquals(listOf(1_000L, 3_000L, 5_000L, 7_000L, 9_000L, 11_000L), points)
        assertTrue(points.all { it in window.startMs until window.endMs })
        assertEquals(points.sorted(), points)
        assertEquals(points.size, points.distinct().size)
    }

    @Test
    fun timestampsNeverFallOutsideAndNeverRepeatAWindowShorterThanTheCount() {
        assertTrue(MediaFramePlan.timestamps(MediaFrameWindow(0L, 0L), 6).isEmpty())
        assertTrue(MediaFramePlan.timestamps(MediaFrameWindow(5_000L, 1_000L), 6).isEmpty())
        assertEquals(listOf(1_000L), MediaFramePlan.timestamps(MediaFrameWindow(1_000L, 1_003L), 6))
        val offset = MediaFramePlan.timestamps(MediaFrameWindow(30_000L, 40_000L), 4)
        assertEquals(4, offset.size)
        assertTrue(offset.all { it in 30_000L until 40_000L })
        assertTrue(MediaFramePlan.timestamps(MediaFrameWindow(0L, 60_000L), 0).isEmpty())
    }

    @Test
    fun frameSizeAppliesRotationBeforeScalingAndNeverUpscales() {
        assertEquals(FrameTargetSize(1_280, 720), MediaFramePlan.frameSize(1_920, 1_080, null))
        // 竖拍视频：存储是 1920x1080 加 90 度旋转，观看方向是 1080x1920，长边按观看方向折。
        val portrait = MediaFramePlan.frameSize(1_920, 1_080, 90)
        assertEquals(720, portrait.width)
        assertEquals(1_280, portrait.height)
        assertEquals(portrait, MediaFramePlan.frameSize(1_920, 1_080, 270))
        // 只缩不放：源比上限小就原样交回去。
        assertEquals(FrameTargetSize(640, 360), MediaFramePlan.frameSize(640, 360, 0))
        // 负角度与超过一圈的角度先折回 0..359。
        assertEquals(portrait, MediaFramePlan.frameSize(1_920, 1_080, -270))
        assertEquals(90, MediaFramePlan.normalizedRotation(-270))
        assertEquals(0, MediaFramePlan.normalizedRotation(360))
        assertEquals(0, MediaFramePlan.normalizedRotation(null))
        // 尺寸元数据读不到就是 0x0，由解码层自己决定上限，这里不编一个尺寸。
        assertEquals(FrameTargetSize(0, 0), MediaFramePlan.frameSize(0, 1_080, null))
    }

    @Test
    fun frameSizeKeepsAspectRatioWithinTheLongEdge() {
        val frame = MediaFramePlan.frameSize(3_840, 2_160, null)
        assertEquals(MediaFramePlan.DEFAULT_LONG_EDGE, maxOf(frame.width, frame.height))
        assertEquals(1_280, frame.width)
        assertEquals(720, frame.height)
    }

    @Test
    fun budgetAlwaysKeepsTheFirstFrameAndStopsOnTheNextOverflow() {
        assertTrue(MediaFramePlan.frameFits(usedBytes = 0, frameBytes = MediaFramePlan.MAX_TOTAL_FRAME_BYTES * 2))
        assertTrue(MediaFramePlan.frameFits(1_000, MediaFramePlan.MAX_TOTAL_FRAME_BYTES - 1_000))
        assertFalse(MediaFramePlan.frameFits(1_000, MediaFramePlan.MAX_TOTAL_FRAME_BYTES - 999))
        assertTrue(MediaFramePlan.frameFits(1_000, 500, budgetBytes = 2_000))
        assertFalse(MediaFramePlan.frameFits(1_600, 500, budgetBytes = 2_000))
    }

    @Test
    fun kindsComeFromTheFileHeaderNotTheExtension() {
        assertEquals(MediaFrameKind.AnimatedImage, MediaFramePlan.kindOf(gifHeader()))
        assertEquals(MediaFrameKind.StaticImage, MediaFramePlan.kindOf(pngHeader(animated = false)))
        assertEquals(MediaFrameKind.AnimatedImage, MediaFramePlan.kindOf(pngHeader(animated = true)))
        assertEquals(MediaFrameKind.StaticImage, MediaFramePlan.kindOf(jpegHeader()))
        assertEquals(MediaFrameKind.AnimatedImage, MediaFramePlan.kindOf(webpHeader(animated = true)))
        assertEquals(MediaFrameKind.StaticImage, MediaFramePlan.kindOf(webpHeader(animated = false)))
        assertEquals(MediaFrameKind.Video, MediaFramePlan.kindOf(riffHeader("AVI ")))
        assertEquals(MediaFrameKind.Video, MediaFramePlan.kindOf(asciiHeader("OggS")))
        assertEquals(MediaFrameKind.Video, MediaFramePlan.kindOf(asciiHeader("FLV")))
        assertEquals(MediaFrameKind.Video, MediaFramePlan.kindOf(byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte())))
        assertEquals(
            MediaFrameKind.Video,
            MediaFramePlan.kindOf(
                byteArrayOf(0x30, 0x26, 0xB2.toByte(), 0x75, 0x8E.toByte(), 0x87.toByte(), 0xCF.toByte(), 0x11),
            ),
        )
        assertEquals(MediaFrameKind.Video, MediaFramePlan.kindOf(byteArrayOf(0x00, 0x00, 0x01, 0xBA.toByte())))
        assertEquals(MediaFrameKind.Video, MediaFramePlan.kindOf(byteArrayOf(0x00, 0x00, 0x01, 0xB3.toByte())))
        assertEquals(MediaFrameKind.Video, MediaFramePlan.kindOf(mp4Header("mp42")))
        assertEquals(MediaFrameKind.Video, MediaFramePlan.kindOf(mp4Header("isom")))
        assertEquals(MediaFrameKind.Video, MediaFramePlan.kindOf(mp4Header("avc1")))
        assertEquals(MediaFrameKind.StaticImage, MediaFramePlan.kindOf(mp4Header("heic")))
        assertEquals(MediaFrameKind.StaticImage, MediaFramePlan.kindOf(mp4Header("avif")))
    }

    /** 认不出来的头部必须落到 Unknown，由工具层报"未匹配任何已知格式"并附上实际读到的字节数。 */
    @Test
    fun unrecognizedHeadersFallToUnknown() {
        assertEquals(MediaFrameKind.Unknown, MediaFramePlan.kindOf(ByteArray(0)))
        assertEquals(MediaFrameKind.Unknown, MediaFramePlan.kindOf(byteArrayOf(0x00, 0x00)))
        assertEquals(MediaFrameKind.Unknown, MediaFramePlan.kindOf(asciiHeader("%PDF")))
        assertEquals(MediaFrameKind.Unknown, MediaFramePlan.kindOf(mp4Header("XXXX")))
        assertEquals(MediaFrameKind.Unknown, MediaFramePlan.kindOf(riffHeader("WAVE")))
        // 只有 RIFF/WEBP 而没有 VP8X 的有损 WebP：头部读不到动画标志就按静态图走。
        assertEquals(MediaFrameKind.StaticImage, MediaFramePlan.kindOf(asciiHeader("RIFF????WEBPVP8 ")))
    }

    @Test
    fun clockLabelsTenthsAndSwitchesToHoursAboveOneHour() {
        assertEquals("00:00.0", MediaFramePlan.clock(0L))
        assertEquals("00:01.5", MediaFramePlan.clock(1_500L))
        assertEquals("01:23.4", MediaFramePlan.clock(83_400L))
        assertEquals("09:59.9", MediaFramePlan.clock(599_900L))
        assertEquals("1:00:00.0", MediaFramePlan.clock(3_600_000L))
        assertEquals("2:05:03.2", MediaFramePlan.clock(7_503_200L))
        assertEquals("00:00.0", MediaFramePlan.clock(-1L))
    }

    private fun asciiHeader(text: String): ByteArray =
        text.toByteArray(Charsets.US_ASCII).copyOf(MediaFramePlan.HEADER_BYTES)

    private fun gifHeader(): ByteArray = buildHeader("GIF89a")

    private fun pngHeader(animated: Boolean): ByteArray {
        val bytes = ByteArray(MediaFramePlan.HEADER_BYTES)
        byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47).copyInto(bytes)
        "IHDR".copyAsciiInto(bytes, 12)
        if (animated) "acTL".copyAsciiInto(bytes, 25)
        return bytes
    }

    private fun jpegHeader(): ByteArray =
        byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())
            .copyOf(MediaFramePlan.HEADER_BYTES)

    private fun webpHeader(animated: Boolean): ByteArray {
        val bytes = riffHeader("WEBP")
        "VP8X".copyAsciiInto(bytes, 12)
        if (animated) bytes[20] = 0x02
        return bytes
    }

    private fun riffHeader(fourCC: String): ByteArray =
        buildHeader("RIFF????", fourCC)

    private fun mp4Header(brand: String): ByteArray =
        buildHeader("????", "ftyp", brand)

    /** `?` 是占位的任意字节；这些函数只造魔数，不造合法的容器。 */
    private fun buildHeader(vararg segments: String): ByteArray {
        val bytes = ByteArray(MediaFramePlan.HEADER_BYTES)
        var offset = 0
        segments.forEach { segment ->
            segment.forEachIndexed { index, char ->
                if (offset + index < bytes.size && char != '?') {
                    bytes[offset + index] = char.code.toByte()
                }
            }
            offset += segment.length
        }
        return bytes
    }

    private fun String.copyAsciiInto(target: ByteArray, offset: Int) {
        toByteArray(Charsets.US_ASCII).copyInto(target, offset)
    }
}
