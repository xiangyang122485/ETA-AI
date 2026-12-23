package io.github.mangi.eta.agent.media

import kotlin.math.roundToInt

/**
 * 运动媒体（视频、动图）取帧计划里只依赖数字与文件头的部分。
 *
 * 与 [MediaFrameExtractor] 分开：这里不碰任何 Android 解码器，因此每条规则都能在 JVM 单测里逐条判，
 * 而解码器的可用性只能在真机上验。抽了多少帧、取的是哪些时间点、还剩多少没给，都从这里出。
 */

/** 按文件头判定这份媒体该走哪条解码路。 */
internal enum class MediaFrameKind {
    Video,
    AnimatedImage,
    StaticImage,
    Unknown,
}

/** 一次取帧覆盖的时间窗，单位毫秒，两端都相对媒体起点。 */
internal data class MediaFrameWindow(val startMs: Long, val endMs: Long)

/** 交给解码器的目标帧尺寸；0x0 表示媒体本身没有可读的尺寸元数据。 */
internal data class FrameTargetSize(val width: Int, val height: Int)

internal object MediaFramePlan {
    const val DEFAULT_FRAME_COUNT = 6
    const val MIN_FRAME_COUNT = 1
    const val MAX_FRAME_COUNT = 12

    const val DEFAULT_LONG_EDGE = 1280
    const val MIN_LONG_EDGE = 320

    /** 一次工具结果里所有帧正文相加的上限；超出即从尾部停下并把位置报回去。 */
    const val MAX_TOTAL_FRAME_BYTES = 6 * 1024 * 1024

    /** 视频比图片大得多，落地预算单列；这条上限只约束"要不要把整份文件搬进缓存"。 */
    const val MAX_VIDEO_FILE_BYTES = 64L * 1024 * 1024

    /** 动图仍按图片预算走，够覆盖 base64 兜底通道能承受的量。 */
    const val MAX_ANIMATED_FILE_BYTES = MAX_AGENT_IMAGE_BYTES.toLong()

    /** 判定用不着读全文，头部这些字节足够分辨 GIF/PNG/WebP/MP4/MKV/AVI/Ogg。 */
    const val HEADER_BYTES = 64

    fun frameCount(requested: Int?, default: Int = DEFAULT_FRAME_COUNT): Int =
        (requested ?: default).coerceIn(MIN_FRAME_COUNT, MAX_FRAME_COUNT)

    fun longEdge(requested: Int?, default: Int = DEFAULT_LONG_EDGE): Int =
        (requested ?: default).coerceIn(MIN_LONG_EDGE, DEFAULT_LONG_EDGE)

    /**
     * 把请求的窗口折回媒体真实时长上。
     *
     * 时长读不到又没给窗口时返回 null：不猜一个长度出来抽帧，抽出来的帧会集中在猜错的位置上。
     * 给出的终点不晚于起点时同样返回 null——这是请求本身不成立，不能悄悄换成"取到媒体结尾"。
     */
    fun resolveWindow(
        durationMs: Long?,
        requestedStartMs: Long?,
        requestedEndMs: Long?,
    ): MediaFrameWindow? {
        val realDuration = durationMs?.takeIf { it > 0L }
        val start = (requestedStartMs ?: 0L).coerceAtLeast(0L)
        if (requestedEndMs != null && requestedEndMs <= start) return null
        val end = requestedEndMs ?: realDuration ?: return null
        val boundedEnd = realDuration?.let { minOf(end, it) } ?: end
        if (boundedEnd <= start) return null
        return MediaFrameWindow(startMs = start, endMs = boundedEnd)
    }

    /** 窗口内等距取点，落在每段的中点；同一批里时间点重复时只保留一个。 */
    fun timestamps(window: MediaFrameWindow, count: Int): List<Long> {
        if (count <= 0 || window.endMs <= window.startMs) return emptyList()
        val span = window.endMs - window.startMs
        if (span < count.toLong()) return listOf(window.startMs)
        return (0 until count)
            .map { index -> window.startMs + (2L * index + 1) * span / (2L * count) }
            .distinct()
            .filter { it in window.startMs until window.endMs }
    }

    /**
     * 目标帧尺寸：先按容器里的旋转角换算成观看方向，再缩到长边上限以内。
     *
     * 只缩不放：源视频比长边上限还小时放大只会让正文更大、信息更多不会变。
     */
    fun frameSize(
        codedWidth: Int,
        codedHeight: Int,
        rotationDegrees: Int?,
        longEdge: Int = DEFAULT_LONG_EDGE,
    ): FrameTargetSize {
        if (codedWidth <= 0 || codedHeight <= 0) return FrameTargetSize(0, 0)
        val rotation = normalizedRotation(rotationDegrees)
        val swapped = rotation == 90 || rotation == 270
        val displayWidth = if (swapped) codedHeight else codedWidth
        val displayHeight = if (swapped) codedWidth else codedHeight
        val edge = longEdge.coerceIn(MIN_LONG_EDGE, DEFAULT_LONG_EDGE)
        val scale = minOf(1.0, edge.toDouble() / maxOf(displayWidth, displayHeight))
        return FrameTargetSize(
            // 按比例折完再四舍五入：截断会把 1920x1080 折成 1280x719，一位之差是取整误差，不是画面信息。
            width = maxOf(1, (displayWidth * scale).roundToInt()),
            height = maxOf(1, (displayHeight * scale).roundToInt()),
        )
    }

    fun normalizedRotation(rotationDegrees: Int?): Int {
        val raw = rotationDegrees ?: 0
        return ((raw % 360) + 360) % 360
    }

    /** 预算判定：已发送正文相加后再加这一帧是否还在上限内。首帧无论如何都留，否则一条正文都发不出去。 */
    fun frameFits(
        usedBytes: Int,
        frameBytes: Int,
        budgetBytes: Int = MAX_TOTAL_FRAME_BYTES,
    ): Boolean {
        if (usedBytes <= 0) return true
        return usedBytes.toLong() + frameBytes.toLong() <= budgetBytes.toLong()
    }

    /** 头部字节 → 解码路。只看格式的固有魔数，不看扩展名：扩展名与真实内容经常不一致。 */
    fun kindOf(header: ByteArray): MediaFrameKind {
        if (header.size < 4) return MediaFrameKind.Unknown
        if (header.startsWithAscii("GIF8")) return MediaFrameKind.AnimatedImage
        if (header.isPng()) {
            // APNG 的 acTL 块按规范紧跟 IHDR；找不到就当普通 PNG。
            return if (header.indexOfAscii("acTL") >= 0) {
                MediaFrameKind.AnimatedImage
            } else {
                MediaFrameKind.StaticImage
            }
        }
        if (header.isJpeg()) return MediaFrameKind.StaticImage
        if (header.isRiff()) {
            return when {
                header.startsWithAscii("WEBP", offset = 8) -> {
                    val animated = header.startsWithAscii("VP8X", offset = 12) &&
                        header.size > 20 &&
                        header[20].toInt() and 0x02 != 0
                    if (animated) MediaFrameKind.AnimatedImage else MediaFrameKind.StaticImage
                }
                header.startsWithAscii("AVI ", offset = 8) -> MediaFrameKind.Video
                else -> MediaFrameKind.Unknown
            }
        }
        if (header.startsWithAscii("OggS")) return MediaFrameKind.Video
        if (header.startsWithAscii("FLV")) return MediaFrameKind.Video
        if (header.size >= 4 && header[0] == 0x1A.toByte() && header[1] == 0x45.toByte() &&
            header[2] == 0xDF.toByte() && header[3] == 0xA3.toByte()
        ) {
            return MediaFrameKind.Video
        }
        if (header.size >= 8 && header[0] == 0x30.toByte() && header[1] == 0x26.toByte() &&
            header[2] == 0xB2.toByte() && header[3] == 0x75.toByte()
        ) {
            return MediaFrameKind.Video
        }
        if (header.size >= 4 && header[0] == 0x00.toByte() && header[1] == 0x00.toByte() &&
            header[2] == 0x01.toByte() && header[3] in setOf(0xBA.toByte(), 0xB3.toByte())
        ) {
            return MediaFrameKind.Video
        }
        if (header.startsWithAscii("ftyp", offset = 4)) {
            val brand = header.asciiAt(8, 4)
            if (brand in IMAGE_BRANDS) {
                return MediaFrameKind.StaticImage
            }
            if (brand in VIDEO_BRANDS || brand.startsWith("mp4") || brand.startsWith("iso")) {
                return MediaFrameKind.Video
            }
            return MediaFrameKind.Unknown
        }
        return MediaFrameKind.Unknown
    }

    /** mm:ss.s／h:mm:ss.s 两种写法；精确值仍以同一条记录里的 `_ms` 列为准。 */
    fun clock(timeMs: Long): String {
        val safe = timeMs.coerceAtLeast(0L)
        val hours = safe / 3_600_000L
        val minutes = (safe / 60_000L) % 60L
        val seconds = (safe / 1_000L) % 60L
        val tenths = (safe % 1_000L) / 100L
        return if (hours > 0L) {
            "$hours:${minutes.toString().padStart(2, '0')}:${seconds.toString().padStart(2, '0')}.$tenths"
        } else {
            "${minutes.toString().padStart(2, '0')}:${seconds.toString().padStart(2, '0')}.$tenths"
        }
    }

    private val IMAGE_BRANDS = setOf("heic", "heix", "hevc", "hevx", "mif1", "msf1", "avif", "avis", "viqd")
    private val VIDEO_BRANDS = setOf("qt  ", "isom", "iso2", "iso4", "iso5", "iso6", "mp41", "mp42", "mp71", "avc1", "avc2", "avc3", "dash", "mmp4", "M4V ", "3gp4", "3gp5", "3g2a", "F4V ")

    private fun ByteArray.startsWithAscii(value: String, offset: Int = 0): Boolean {
        if (offset < 0 || size < offset + value.length) return false
        return value.indices.all { index ->
            this[offset + index] == value[index].code.toByte()
        }
    }

    private fun ByteArray.indexOfAscii(value: String): Int {
        if (value.isEmpty() || size < value.length) return -1
        for (start in 0..size - value.length) {
            if (startsWithAscii(value, offset = start)) return start
        }
        return -1
    }

    private fun ByteArray.asciiAt(offset: Int, length: Int): String {
        if (offset < 0 || offset + length > size) return ""
        return String(this, offset, length, Charsets.US_ASCII)
    }

    private fun ByteArray.isPng(): Boolean =
        size >= 8 &&
            this[0] == 0x89.toByte() && this[1] == 0x50.toByte() &&
            this[2] == 0x4E.toByte() && this[3] == 0x47.toByte()

    private fun ByteArray.isJpeg(): Boolean =
        size >= 2 && this[0] == 0xFF.toByte() && this[1] == 0xD8.toByte()

    private fun ByteArray.isRiff(): Boolean = startsWithAscii("RIFF")
}
