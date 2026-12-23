package io.github.mangi.eta.agent.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Movie
import android.graphics.Paint
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.SystemClock
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException

/** 取帧的输入：已经确定当前身份读得到的路径，或系统相册 content URI。 */
internal sealed interface FrameMediaSource {
    val reference: String

    data class FilePath(override val reference: String) : FrameMediaSource
    data class ContentUri(override val reference: String) : FrameMediaSource
}

/** 容器元数据。每一条都可能读不到，读不到就是 null，不替换成看起来合理的值。 */
internal data class MediaFrameMeta(
    val mimeType: String?,
    val durationMs: Long?,
    val codedWidth: Int?,
    val codedHeight: Int?,
    val rotationDegrees: Int?,
    val hasVideoTrack: Boolean?,
    val declaredFrameCount: Int?,
)

/** 一帧：时间点或帧序号（动图用序号），加上已经编码好的正文。 */
internal data class MediaFrameItem(
    val timeMs: Long?,
    val frameIndex: Int?,
    val image: AgentModelClient.ModelImage,
)

/**
 * 一次取帧的结果。
 *
 * `undecodablePoints` 与 `stoppedAtPoint` 是分开的两件事：前者是解码器对某个点确实没给帧，
 * 后者是还有点没试过（预算到顶或线程被打断）。把后者并进前者会让人以为文件里有坏帧。
 *
 * `positionsByTime` 决定这两列的单位：true 是相对媒体起点的毫秒，false 是容器内的帧序号。
 */
internal data class FrameExtraction(
    val meta: MediaFrameMeta,
    val frames: List<MediaFrameItem>,
    val undecodablePoints: List<Long>,
    val stoppedAtPoint: Long?,
    val stoppedByBudget: Boolean,
    val cancelled: Boolean,
    val elapsedMillis: Long,
    val positionsByTime: Boolean,
    val windowUsed: MediaFrameWindow? = null,
    val animatedRoute: AnimatedImageRoute? = null,
)

/**
 * 动图这次落在哪条解码路上。
 *
 * 系统给应用的动图接口只有"实时播放"这一种，能按位置取帧的只有 GIF 这一条老接口；
 * 其余容器（APNG、动态 WebP）只能取出首帧。把这三档分开报出去，模型才知道自己看到了多少。
 */
internal enum class AnimatedImageRoute {
    /** 按时间轴逐帧取样，位置以毫秒报。 */
    GifTimeline,

    /** 容器本身能逐帧，但整份文件超过进内存的上限，只取首帧。 */
    FirstFrameTooLarge,

    /** 该容器没有按位置取帧的接口，只取首帧。 */
    FirstFrameNoStepping,

    /** 单帧图片，本来就没有第二帧。 */
    StaticFrame,
}

internal class MediaFrameDecodeException(
    val code: String,
    message: String,
) : Exception(message)

/**
 * 用系统解码器取帧：视频走 [MediaMetadataRetriever]，动图按容器分两条路（GIF 逐帧、其余只首帧）。
 *
 * 这两条路都没有第三方依赖，也就不需要为这项能力新增任何申报权限；能不能读到文件由调用方的
 * 落地结果决定，本类只负责"已经能读"之后的解码与编码。
 */
internal object MediaFrameExtractor {

    /**
     * 只读容器元数据，不解任何帧。
     *
     * 工具层需要它来决定时间窗：时长读不到就不规划取帧点，而不是先解一帧再猜时长。
     */
    fun readVideoMeta(context: Context, source: FrameMediaSource): MediaFrameMeta {
        val retriever = MediaMetadataRetriever()
        try {
            openVideoDataSource(retriever, context, source)
            return readVideoMeta(retriever)
        } finally {
            runCatching { retriever.close() }
        }
    }

    fun extractVideo(
        context: Context,
        source: FrameMediaSource,
        timestamps: List<Long>,
        longEdge: Int,
        budgetBytes: Int,
    ): FrameExtraction {
        if (timestamps.isEmpty()) {
            throw MediaFrameDecodeException("MEDIA_WINDOW_EMPTY", "取帧时间窗内没有任何时间点")
        }
        val startedAt = SystemClock.elapsedRealtime()
        val retriever = MediaMetadataRetriever()
        try {
            openVideoDataSource(retriever, context, source)
            val meta = readVideoMeta(retriever)
            if (meta.hasVideoTrack == false) {
                throw MediaFrameDecodeException(
                    "MEDIA_NO_VIDEO_TRACK",
                    "这份媒体里没有视频轨，只有音频或其他轨道；抽帧需要容器内含视频轨。",
                )
            }
            val target = videoFrameSize(meta, longEdge)
            val frames = mutableListOf<MediaFrameItem>()
            val undecodable = mutableListOf<Long>()
            var usedBytes = 0
            var stoppedAt: Long? = null
            var stoppedByBudget = false
            var cancelled = false
            for (timeMs in timestamps) {
                if (Thread.currentThread().isInterrupted) {
                    stoppedAt = timeMs
                    cancelled = true
                    break
                }
                val bitmap = runCatching {
                    // Java 平台方法只能按位置传：timeUs、取样方式、目标宽、目标高。
                    // 取最近帧而不是最近的关键帧：关键帧间隔大的视频里，按关键帧取样会让多个请求点
                    // 落到同一张画面上，白占一次结果的正文预算。
                    retriever.getScaledFrameAtTime(
                        timeMs * 1_000L,
                        MediaMetadataRetriever.OPTION_CLOSEST,
                        target.first,
                        target.second,
                    )
                }.getOrNull()
                if (bitmap == null) {
                    undecodable += timeMs
                    continue
                }
                val image = try {
                    runCatching { AgentModelImageEncoder.mediaFrame(bitmap, FRAME_IMAGE_SOURCE) }.getOrNull()
                } finally {
                    if (!bitmap.isRecycled) bitmap.recycle()
                }
                if (image == null) {
                    undecodable += timeMs
                    continue
                }
                if (!MediaFramePlan.frameFits(usedBytes, image.bytes, budgetBytes)) {
                    stoppedAt = timeMs
                    stoppedByBudget = true
                    break
                }
                usedBytes += image.bytes
                frames += MediaFrameItem(timeMs = timeMs, frameIndex = null, image = image)
            }
            return FrameExtraction(
                meta = meta,
                frames = frames,
                undecodablePoints = undecodable,
                stoppedAtPoint = stoppedAt,
                stoppedByBudget = stoppedByBudget,
                cancelled = cancelled,
                elapsedMillis = SystemClock.elapsedRealtime() - startedAt,
                positionsByTime = true,
            )
        } finally {
            // close() 才真正把 native 侧的 extractor 释放掉；留着会让整段文件句柄挂在进程上。
            runCatching { retriever.close() }
        }
    }

    fun extractAnimatedImage(
        context: Context,
        source: FrameMediaSource,
        maxFrames: Int,
        startMs: Long?,
        endMs: Long?,
        longEdge: Int,
        budgetBytes: Int,
    ): FrameExtraction {
        val startedAt = SystemClock.elapsedRealtime()
        return when (val probe = probeSteppableGif(context, source)) {
            is GifProbe.Playable -> gifTimeline(
                movie = probe.movie,
                maxFrames = maxFrames,
                startMs = startMs,
                endMs = endMs,
                longEdge = longEdge,
                budgetBytes = budgetBytes,
                startedAt = startedAt,
            )
            is GifProbe.Unusable -> singleFrame(
                context = context,
                source = source,
                route = probe.route,
                longEdge = longEdge,
                startedAt = startedAt,
            )
        }
    }

    /** 静态图片：本就没有第二帧，取出容器给的那一张。 */
    fun extractStaticFrame(
        context: Context,
        source: FrameMediaSource,
        longEdge: Int,
    ): FrameExtraction = singleFrame(
        context = context,
        source = source,
        route = AnimatedImageRoute.StaticFrame,
        longEdge = longEdge,
        startedAt = SystemClock.elapsedRealtime(),
    )

    @Suppress("DEPRECATION")
    private sealed interface GifProbe {
        data class Playable(val movie: Movie) : GifProbe
        data class Unusable(val route: AnimatedImageRoute) : GifProbe
    }

    /**
     * 能不能按位置取帧，只看这条老接口认不认这份容器、以及整份文件进不进得了内存。
     *
     * 逐帧取样要把动图整份交给解码器，所以动图另有一条比视频落地预算更小的上限；
     * 超上限不是错误，退回首帧并把原因报出去。
     */
    @Suppress("DEPRECATION")
    private fun probeSteppableGif(context: Context, source: FrameMediaSource): GifProbe {
        val limitBytes = MediaFramePlan.MAX_ANIMATED_FILE_BYTES
        val declaredSize = when (source) {
            is FrameMediaSource.FilePath -> runCatching { File(source.reference).length() }.getOrNull()
            is FrameMediaSource.ContentUri -> runCatching {
                context.contentResolver
                    .openAssetFileDescriptor(Uri.parse(source.reference), "r")
                    ?.use { descriptor -> descriptor.length }
            }.getOrNull()
        }
        if (declaredSize != null && declaredSize > limitBytes) {
            return GifProbe.Unusable(AnimatedImageRoute.FirstFrameTooLarge)
        }
        val loaded = loadBounded(context, source, limitBytes)
        if (loaded.tooLarge) return GifProbe.Unusable(AnimatedImageRoute.FirstFrameTooLarge)
        val bytes = loaded.bytes ?: return GifProbe.Unusable(AnimatedImageRoute.FirstFrameNoStepping)
        val movie = runCatching { Movie.decodeByteArray(bytes, 0, bytes.size) }.getOrNull()
        return if (movie != null && movie.duration() > 0) {
            GifProbe.Playable(movie)
        } else {
            GifProbe.Unusable(AnimatedImageRoute.FirstFrameNoStepping)
        }
    }

    private class LoadedBytes(val bytes: ByteArray?, val tooLarge: Boolean)

    private fun loadBounded(context: Context, source: FrameMediaSource, limitBytes: Long): LoadedBytes {
        val stream = try {
            when (source) {
                is FrameMediaSource.FilePath -> File(source.reference).inputStream()
                is FrameMediaSource.ContentUri -> context.contentResolver.openInputStream(source.uri())
            }
        } catch (failure: Exception) {
            return LoadedBytes(null, false)
        } ?: return LoadedBytes(null, false)
        return try {
            stream.use { input ->
                val chunk = ByteArray(64 * 1024)
                val collected = ByteArrayOutputStream()
                var total = 0L
                while (true) {
                    val read = input.read(chunk)
                    if (read < 0) break
                    total += read.toLong()
                    if (total > limitBytes) return LoadedBytes(null, true)
                    collected.write(chunk, 0, read)
                }
                LoadedBytes(collected.toByteArray(), false)
            }
        } catch (failure: IOException) {
            // 读到一半断了（相册提供方撤销授权、临时文件被回收）：逐帧取样做不成，退回首帧那条路。
            LoadedBytes(null, false)
        }
    }

    @Suppress("DEPRECATION")
    private fun gifTimeline(
        movie: Movie,
        maxFrames: Int,
        startMs: Long?,
        endMs: Long?,
        longEdge: Int,
        budgetBytes: Int,
        startedAt: Long,
    ): FrameExtraction {
        val width = movie.width()
        val height = movie.height()
        if (width <= 0 || height <= 0) {
            throw MediaFrameDecodeException("MEDIA_UNSUPPORTED", "动图没有可读出的画面尺寸")
        }
        val durationMs = movie.duration().toLong().takeIf { it > 0L }
        val window = MediaFramePlan.resolveWindow(durationMs, startMs, endMs)
            ?: throw MediaFrameDecodeException(
                "MEDIA_WINDOW_OUT_OF_RANGE",
                "给定的时间窗在动图时长之外：容器时长 ${durationMs ?: 0L} 毫秒（${MediaFramePlan.clock(durationMs ?: 0L)}），" +
                    "起点 ${startMs ?: 0L} 毫秒，终点 ${endMs ?: (durationMs ?: 0L)} 毫秒。请按容器时长给出区间。",
            )
        val times = MediaFramePlan.timestamps(window, maxFrames)
        if (times.isEmpty()) {
            throw MediaFrameDecodeException("MEDIA_WINDOW_EMPTY", "给定时间窗内取不出任何时间点")
        }
        val meta = MediaFrameMeta(
            mimeType = null,
            durationMs = durationMs,
            codedWidth = width,
            codedHeight = height,
            rotationDegrees = null,
            hasVideoTrack = null,
            declaredFrameCount = null,
        )
        val target = MediaFramePlan.frameSize(width, height, null, longEdge)
        val bitmap = Bitmap.createBitmap(target.width, target.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        // 这条接口按容器自身尺寸作画，缩放交给画布的初始变换。
        canvas.scale(target.width.toFloat() / width, target.height.toFloat() / height)
        val paint = Paint().apply { isFilterBitmap = true }
        val frames = mutableListOf<MediaFrameItem>()
        val undecodable = mutableListOf<Long>()
        var usedBytes = 0
        var stoppedAt: Long? = null
        var stoppedByBudget = false
        var cancelled = false
        try {
            for (timeMs in times) {
                if (Thread.currentThread().isInterrupted) {
                    stoppedAt = timeMs
                    cancelled = true
                    break
                }
                // setTime 返回的是"这个点落在时长以内"；作画失败或没落在任何帧上时，
                // 画布里只剩上一帧或纯透明，把这样的画面编码出去就等于把空白报成真帧。
                val positioned = runCatching { movie.setTime(timeMs.toInt()) }.getOrDefault(false)
                bitmap.eraseColor(Color.TRANSPARENT)
                val drawn = positioned &&
                    runCatching { movie.draw(canvas, 0f, 0f, paint) }.isSuccess
                if (!drawn) {
                    undecodable += timeMs
                    continue
                }
                val image = runCatching {
                    AgentModelImageEncoder.mediaFrame(bitmap, FRAME_IMAGE_SOURCE)
                }.getOrNull()
                if (image == null) {
                    undecodable += timeMs
                    continue
                }
                if (!MediaFramePlan.frameFits(usedBytes, image.bytes, budgetBytes)) {
                    stoppedAt = timeMs
                    stoppedByBudget = true
                    break
                }
                usedBytes += image.bytes
                frames += MediaFrameItem(timeMs = timeMs, frameIndex = null, image = image)
            }
        } finally {
            if (!bitmap.isRecycled) bitmap.recycle()
        }
        return FrameExtraction(
            meta = meta,
            frames = frames,
            undecodablePoints = undecodable,
            stoppedAtPoint = stoppedAt,
            stoppedByBudget = stoppedByBudget,
            cancelled = cancelled,
            elapsedMillis = SystemClock.elapsedRealtime() - startedAt,
            positionsByTime = true,
            windowUsed = window,
            animatedRoute = AnimatedImageRoute.GifTimeline,
        )
    }

    private fun singleFrame(
        context: Context,
        source: FrameMediaSource,
        route: AnimatedImageRoute,
        longEdge: Int,
        startedAt: Long,
    ): FrameExtraction {
        val drawable = decodeDrawable(context, source)
        val width = drawable.intrinsicWidth
        val height = drawable.intrinsicHeight
        if (width <= 0 || height <= 0) {
            throw MediaFrameDecodeException("MEDIA_UNSUPPORTED", "媒体没有可读出的画面尺寸")
        }
        val target = MediaFramePlan.frameSize(width, height, null, longEdge)
        val bitmap = Bitmap.createBitmap(target.width, target.height, Bitmap.Config.ARGB_8888)
        val image = try {
            drawable.setBounds(0, 0, target.width, target.height)
            // 作画没成功就不编码：位图是新建的空画布，报出去是一张全透明画面，不是首帧。
            val drawn = runCatching { drawable.draw(Canvas(bitmap)) }.isSuccess
            if (drawn) {
                runCatching { AgentModelImageEncoder.mediaFrame(bitmap, FRAME_IMAGE_SOURCE) }.getOrNull()
            } else {
                null
            }
        } finally {
            if (!bitmap.isRecycled) bitmap.recycle()
        }
        val meta = MediaFrameMeta(
            mimeType = null,
            durationMs = null,
            codedWidth = width,
            codedHeight = height,
            rotationDegrees = null,
            hasVideoTrack = null,
            declaredFrameCount = null,
        )
        return FrameExtraction(
            meta = meta,
            frames = listOfNotNull(image?.let { frame -> MediaFrameItem(timeMs = null, frameIndex = 0, image = frame) }),
            undecodablePoints = if (image == null) listOf(0L) else emptyList(),
            stoppedAtPoint = null,
            stoppedByBudget = false,
            cancelled = false,
            elapsedMillis = SystemClock.elapsedRealtime() - startedAt,
            positionsByTime = false,
            animatedRoute = route,
        )
    }

    private fun openVideoDataSource(
        retriever: MediaMetadataRetriever,
        context: Context,
        source: FrameMediaSource,
    ) {
        try {
            when (source) {
                is FrameMediaSource.FilePath -> retriever.setDataSource(source.reference)
                is FrameMediaSource.ContentUri -> retriever.setDataSource(context, source.uri())
            }
        } catch (security: SecurityException) {
            throw MediaFrameDecodeException(
                "MEDIA_ACCESS_DENIED",
                "当前身份无权打开这份媒体文件：${security.message.orEmpty()}",
            )
        } catch (io: IOException) {
            throw MediaFrameDecodeException(
                "MEDIA_UNREADABLE",
                "媒体文件打不开或已不可读：${io.message.orEmpty()}",
            )
        } catch (illegal: IllegalArgumentException) {
            throw MediaFrameDecodeException(
                "MEDIA_UNSUPPORTED",
                "系统解码器不接受这份文件：${illegal.message.orEmpty()}",
            )
        } catch (runtime: RuntimeException) {
            // 部分 ROM 的 extractors 在格式不符时直接抛 RuntimeException/NPE。
            throw MediaFrameDecodeException(
                "MEDIA_UNSUPPORTED",
                "系统解码器在打开这份文件时失败：${runtime.message ?: runtime.javaClass.simpleName}",
            )
        }
    }

    private fun readVideoMeta(retriever: MediaMetadataRetriever): MediaFrameMeta {
        fun text(key: Int): String? = runCatching { retriever.extractMetadata(key) }.getOrNull()
        return MediaFrameMeta(
            mimeType = text(MediaMetadataRetriever.METADATA_KEY_MIMETYPE),
            durationMs = text(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()?.takeIf { it > 0L },
            codedWidth = text(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull()?.takeIf { it > 0 },
            codedHeight = text(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull()?.takeIf { it > 0 },
            rotationDegrees = text(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull(),
            hasVideoTrack = text(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO)?.let { it.equals("yes", ignoreCase = true) },
            declaredFrameCount = text(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)?.toIntOrNull()?.takeIf { it > 0 },
        )
    }

    /** 尺寸元数据读不到时，退成长边上限的正方形给解码器当上限；实际正文尺寸以返回的位图为准。 */
    private fun videoFrameSize(meta: MediaFrameMeta, longEdge: Int): Pair<Int, Int> {
        val sized = MediaFramePlan.frameSize(
            codedWidth = meta.codedWidth ?: 0,
            codedHeight = meta.codedHeight ?: 0,
            rotationDegrees = meta.rotationDegrees,
            longEdge = longEdge,
        )
        if (sized.width > 0 && sized.height > 0) return sized.width to sized.height
        val edge = MediaFramePlan.longEdge(longEdge)
        return edge to edge
    }

    private fun decodeDrawable(
        context: Context,
        source: FrameMediaSource,
    ): android.graphics.drawable.Drawable {
        val decoderSource = try {
            when (source) {
                is FrameMediaSource.FilePath -> ImageDecoder.createSource(File(source.reference))
                is FrameMediaSource.ContentUri ->
                    ImageDecoder.createSource(context.contentResolver, source.uri())
            }
        } catch (security: SecurityException) {
            throw MediaFrameDecodeException("MEDIA_ACCESS_DENIED", "当前身份无权打开这份动图：${security.message.orEmpty()}")
        } catch (io: IOException) {
            throw MediaFrameDecodeException("MEDIA_UNSUPPORTED", "动图解码失败：${io.message.orEmpty()}")
        } catch (illegal: IllegalArgumentException) {
            throw MediaFrameDecodeException("MEDIA_UNSUPPORTED", "动图解码失败：${illegal.message.orEmpty()}")
        }
        return try {
            ImageDecoder.decodeDrawable(decoderSource)
        } catch (io: IOException) {
            throw MediaFrameDecodeException("MEDIA_UNSUPPORTED", "动图解码失败：${io.message.orEmpty()}")
        } catch (illegal: IllegalArgumentException) {
            throw MediaFrameDecodeException("MEDIA_UNSUPPORTED", "动图解码失败：${illegal.message.orEmpty()}")
        }
    }

    private fun FrameMediaSource.ContentUri.uri(): Uri = Uri.parse(reference)

    private const val FRAME_IMAGE_SOURCE = "tool_read_media_frames"
}