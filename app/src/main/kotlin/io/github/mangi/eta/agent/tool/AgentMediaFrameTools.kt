package io.github.mangi.eta.agent.tool

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import io.github.mangi.eta.agent.device.BoundedRootCommandExecutor
import io.github.mangi.eta.agent.device.RootAccess
import io.github.mangi.eta.agent.media.AnimatedImageRoute
import io.github.mangi.eta.agent.media.FrameExtraction
import io.github.mangi.eta.agent.media.FrameMediaSource
import io.github.mangi.eta.agent.media.MAX_AGENT_IMAGE_BYTES
import io.github.mangi.eta.agent.media.MediaFrameDecodeException
import io.github.mangi.eta.agent.media.MediaFrameExtractor
import io.github.mangi.eta.agent.media.MediaFrameKind
import io.github.mangi.eta.agent.media.MediaFramePlan
import io.github.mangi.eta.agent.media.MediaFrameWindow
import io.github.mangi.eta.agent.media.MediaSourceKind
import io.github.mangi.eta.agent.media.MediaSourceStager
import io.github.mangi.eta.agent.media.StageFailure
import io.github.mangi.eta.agent.media.StageOutcome
import io.github.mangi.eta.agent.media.StagedMedia
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.core.AgentLogger
import io.github.mangi.eta.core.AndroidAgentLogger
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/**
 * 把一段视频或一张动图按时间点摊成若干帧，作为视觉输入交给当前模型回合。
 *
 * 与 `read_image` 共用同一套落地路由；不同之处是这里优先原位读，不把整段视频复制进缓存。
 */
internal class AgentMediaFrameTools(
    private val context: Context,
    root: BoundedRootCommandExecutor,
    private val rootAvailable: () -> Boolean = { RootAccess.isGranted },
    private val logger: AgentLogger = AndroidAgentLogger,
) {
    private val stager = MediaSourceStager(context, root, rootAvailable, logger)

    fun readFrames(args: JSONObject): AgentModelClient.ToolResult {
        val source = args.getString("path").removePrefix("file://")
        val sourceKind = when {
            source.startsWith("content://") -> MediaSourceKind.ContentUri
            source.startsWith("/") && !source.contains('\u0000') -> MediaSourceKind.File
            else -> return sensitive(
                error(
                    "MEDIA_PATH_DENIED",
                    "媒体路径必须是绝对路径、file URI 或已授权的 content URI",
                ),
            )
        }
        val startedAt = SystemClock.elapsedRealtime()
        val outcome = stager.stage(
            source = source,
            kind = sourceKind,
            temporaryPrefix = TEMPORARY_PREFIX,
            temporarySuffix = ".media",
            allowInPlace = true,
            maxCopyBytes = MAX_BASE64_FILE_BYTES,
            channelMaxBytes = MediaFramePlan.MAX_VIDEO_FILE_BYTES,
        )
        val result = when (outcome) {
            is StageOutcome.Failed -> sensitive(stageFailure(outcome.reason))
            is StageOutcome.Ready -> {
                val staged = outcome.staged
                try {
                    extractFrames(
                        staged = staged,
                        source = source,
                        maxFrames = args.intValue("max_frames"),
                        startMs = args.longValue("start_ms"),
                        endMs = args.longValue("end_ms"),
                    )
                } finally {
                    staged.temporaryFile?.delete()
                }
            }
        }
        logger.info(
            "Agent read_media_frames outcome=${if (result.content.startsWith("{\"ok\":true")) "ok" else "failed"} " +
                "frames=${result.images.size} ms=${SystemClock.elapsedRealtime() - startedAt}",
        )
        return result
    }

    private fun extractFrames(
        staged: StagedMedia,
        source: String,
        maxFrames: Int?,
        startMs: Long?,
        endMs: Long?,
    ): AgentModelClient.ToolResult {
        val mediaSource = when {
            staged.file != null -> FrameMediaSource.FilePath(staged.file.absolutePath)
            staged.uri != null -> FrameMediaSource.ContentUri(staged.uri.toString())
            else -> return sensitive(error("MEDIA_UNAVAILABLE", "媒体读取失败"))
        }
        val frameCount = MediaFramePlan.frameCount(maxFrames)
        val header = runCatching { readHeader(mediaSource) }.getOrNull()
        val kind = MediaFramePlan.kindOf(header ?: ByteArray(0))
        if (kind == MediaFrameKind.Unknown) {
            return sensitive(
                error(
                    "MEDIA_UNSUPPORTED",
                    "文件头不属于已知的视频或动图格式（已读取 ${header?.size ?: 0} 字节头部，未匹配任何已知解码路径）。",
                ),
            )
        }
        return try {
            if (kind == MediaFrameKind.Video) {
                videoResult(mediaSource, source, frameCount, startMs, endMs)
            } else {
                imageResult(mediaSource, source, frameCount, kind, header, startMs, endMs)
            }
        } catch (failure: MediaFrameDecodeException) {
            sensitive(error(failure.code, failure.message.orEmpty()))
        }
    }

    private fun videoResult(
        mediaSource: FrameMediaSource,
        source: String,
        frameCount: Int,
        startMs: Long?,
        endMs: Long?,
    ): AgentModelClient.ToolResult {
        val plannedMeta = MediaFrameExtractor.readVideoMeta(context, mediaSource)
        val durationMs = plannedMeta.durationMs
        val window = MediaFramePlan.resolveWindow(durationMs, startMs, endMs)
            ?: return sensitive(
                if (durationMs == null) {
                    error(
                        "MEDIA_DURATION_UNKNOWN",
                        "容器没有可读出的时长元数据，因此不猜时间点。" +
                            "要抽帧请给出 start_ms 与 end_ms（相对媒体起点，单位毫秒）。",
                    )
                } else {
                    // 时长明明读得出、窗口却折不出区间，真实原因是给的时间窗落在时长之外；
                    // 把它报成"读不出时长"会让模型再去猜一次时长。
                    error(
                        "MEDIA_WINDOW_OUT_OF_RANGE",
                        "给定的时间窗在媒体时长之外：容器时长 $durationMs 毫秒（${MediaFramePlan.clock(durationMs)}），" +
                            "起点 ${startMs ?: 0L} 毫秒，终点 ${endMs ?: durationMs} 毫秒。请按容器时长给出区间。",
                    )
                },
            )
        val timestamps = MediaFramePlan.timestamps(window, frameCount)
        if (timestamps.isEmpty()) {
            return sensitive(error("MEDIA_WINDOW_EMPTY", "给定时间窗内取不出任何时间点"))
        }
        val extraction = MediaFrameExtractor.extractVideo(
            context = context,
            source = mediaSource,
            timestamps = timestamps,
            longEdge = MediaFramePlan.DEFAULT_LONG_EDGE,
            budgetBytes = MediaFramePlan.MAX_TOTAL_FRAME_BYTES,
        )
        return framesResult(
            source = source,
            report = FrameReport(
                kindLabel = "video",
                window = window,
                requestedFrameCount = timestamps.size,
                declaredMime = plannedMeta.mimeType,
            ),
            extraction = extraction,
        )
    }

    private fun imageResult(
        mediaSource: FrameMediaSource,
        source: String,
        frameCount: Int,
        kind: MediaFrameKind,
        header: ByteArray?,
        startMs: Long?,
        endMs: Long?,
    ): AgentModelClient.ToolResult {
        val extraction = if (kind == MediaFrameKind.AnimatedImage) {
            MediaFrameExtractor.extractAnimatedImage(
                context = context,
                source = mediaSource,
                maxFrames = frameCount,
                startMs = startMs,
                endMs = endMs,
                longEdge = MediaFramePlan.DEFAULT_LONG_EDGE,
                budgetBytes = MediaFramePlan.MAX_TOTAL_FRAME_BYTES,
            )
        } else {
            MediaFrameExtractor.extractStaticFrame(
                context = context,
                source = mediaSource,
                longEdge = MediaFramePlan.DEFAULT_LONG_EDGE,
            )
        }
        return framesResult(
            source = source,
            report = FrameReport(
                kindLabel = if (kind == MediaFrameKind.AnimatedImage) "animated_image" else "static_image",
                window = null,
                requestedFrameCount = frameCount,
                // 动图容器的 MIME 由文件头判定，解码器不报格式。
                declaredMime = animatedMimeType(kind, header),
            ),
            extraction = extraction,
        )
    }

    private data class FrameReport(
        val kindLabel: String,
        val window: MediaFrameWindow?,
        val requestedFrameCount: Int,
        val declaredMime: String?,
    )

    private fun framesResult(
        source: String,
        report: FrameReport,
        extraction: FrameExtraction,
    ): AgentModelClient.ToolResult {
        val meta = extraction.meta
        val shape = resultShape(report.kindLabel, extraction.positionsByTime)
        val window = report.window ?: extraction.windowUsed
        val payload = JSONObject()
            .put("ok", true)
            .put("tool", "read_media_frames")
            .put("path", source)
            .put("result_shape", shape)
            .put("media_kind", report.kindLabel)
        if (!report.declaredMime.isNullOrBlank()) payload.put("mime_type", report.declaredMime)
        meta.durationMs?.let { duration ->
            payload
                .put("duration_ms", duration)
                .put("duration", MediaFramePlan.clock(duration))
        } ?: payload.put("duration_note", durationNote(report.kindLabel))
        meta.codedWidth?.let { width -> payload.put("coded_width_px", width) }
        meta.codedHeight?.let { height -> payload.put("coded_height_px", height) }
        meta.rotationDegrees?.let { rotation ->
            payload.put("rotation_degrees", MediaFramePlan.normalizedRotation(rotation))
        }
        meta.declaredFrameCount?.let { count -> payload.put("declared_frame_count", count) }
        meta.hasVideoTrack?.let { payload.put("has_video_track", it) }
        window?.let { used ->
            payload
                .put("window_start_ms", used.startMs)
                .put("window_end_ms", used.endMs)
        }
        payload.put("requested_frame_count", report.requestedFrameCount)
        payload.put("sample_rule", sampleRule(shape))
        routeNote(extraction.animatedRoute)?.let { note -> payload.put("frame_note", note) }
        val frames = JSONArray()
        extraction.frames.forEachIndexed { position, frame ->
            val entry = JSONObject()
                .put("frame_number", position + 1)
                .put("width_px", frame.image.width)
                .put("height_px", frame.image.height)
                .put("bytes", frame.image.bytes)
            frame.timeMs?.let { time ->
                entry
                    .put("frame_time_ms", time)
                    .put("frame_time", MediaFramePlan.clock(time))
            }
            frame.frameIndex?.let { index -> entry.put("frame_index", index) }
            frames.put(entry)
        }
        payload.put("frames", frames)
        payload.put("frame_count", extraction.frames.size)
        payload.put("frame_bytes_total", extraction.frames.sumOf { frame -> frame.image.bytes.toLong() })
        if (extraction.undecodablePoints.isNotEmpty()) {
            val timePoints = extraction.positionsByTime
            payload
                .put("frames_undecodable", extraction.undecodablePoints.size)
                .put(
                    if (timePoints) "undecodable_times_ms" else "undecodable_frame_indices",
                    JSONArray(extraction.undecodablePoints),
                )
                .put(
                    "undecodable_note",
                    if (timePoints) {
                        "这些时间点上解码器没有给出帧；解码失败不等于媒体里没有画面。"
                    } else {
                        "这些帧序号上解码器没有给出帧；解码失败不等于动图里没有这一帧。"
                    },
                )
        }
        extraction.stoppedAtPoint?.let { point ->
            // 停在半途只发生在按时间点取样的路上：只给首帧的那次没有"剩下的点"，因此也就不发续读位置。
            payload
                .put("has_more", true)
                .put("next_start_ms", point)
                .put(
                    "stopped_reason",
                    if (extraction.stoppedByBudget) "frame_bytes_limit" else "cancelled",
                )
                .put(
                    "stop_note",
                    if (extraction.stoppedByBudget) {
                        "帧正文合计达到单次上限，其后的点这次没有送出；从 next_start_ms 继续可以再取。"
                    } else {
                        "本次取帧被中断，剩下的点没有送出。"
                    },
                )
        }
        return sensitive(
            content = payload.put("image_attached", true).toString(),
            images = extraction.frames.map { frame -> frame.image },
        )
    }

    /** 位置记的是时间点还是帧序号，决定了结果形状与取样说明；这一档由解码层实际走的路决定，不由请求参数推断。 */
    private fun resultShape(kindLabel: String, positionsByTime: Boolean): String = when {
        kindLabel == "video" -> "video_frames"
        positionsByTime -> "animation_frames"
        else -> "single_frame"
    }

    /**
     * 时长读不到时的说明。
     *
     * 只按容器分档：能按时间点取样的动图必然带得出时长（取不到时长就不会走这条路），
     * 因此这里不需要再按取样方式分一次。
     */
    private fun durationNote(kindLabel: String): String = when (kindLabel) {
        "video" -> "容器没有给出可读的时长元数据。"
        "static_image" -> "单帧图片没有时长概念。"
        else -> "本次只给出首帧，动图容器也没有给出总时长。"
    }

    private fun sampleRule(shape: String): String = when (shape) {
        "video_frames" -> "时间窗内等距取点；frame_time_ms 是请求点，实际帧由解码器就近给出"
        "animation_frames" -> "按动图时长等距取点；frame_time_ms 是请求点，实际帧由解码器按该时间点给出"
        else -> "本次只给首帧；frame_index 为 0，其余帧这次没有送出，也没有可续读的位置"
    }

    private fun routeNote(route: AnimatedImageRoute?): String? = when (route) {
        AnimatedImageRoute.FirstFrameTooLarge ->
            "动图整份超过逐帧取样的读取上限 ${mibLabel(MediaFramePlan.MAX_ANIMATED_FILE_BYTES)}，本次只给出首帧。"
        AnimatedImageRoute.FirstFrameNoStepping ->
            "本次未能按位置取帧：容器不属于可逐帧取样的类型，或整份文件未能解码；本次只给出首帧。"
        AnimatedImageRoute.StaticFrame ->
            "这是一张静态图片，容器里只有这一帧。"
        else -> null
    }

    private fun readHeader(mediaSource: FrameMediaSource): ByteArray? {
        val input = when (mediaSource) {
            is FrameMediaSource.FilePath ->
                runCatching { File(mediaSource.reference).inputStream() }.getOrNull()
            is FrameMediaSource.ContentUri ->
                runCatching {
                    context.contentResolver.openInputStream(Uri.parse(mediaSource.reference))
                }.getOrNull()
        } ?: return null
        return input.use { stream ->
            val buffer = ByteArray(MediaFramePlan.HEADER_BYTES)
            var filled = 0
            while (filled < buffer.size) {
                val read = stream.read(buffer, filled, buffer.size - filled)
                if (read < 0) break
                filled += read
            }
            if (filled == 0) null else buffer.copyOf(filled)
        }
    }

    private fun animatedMimeType(kind: MediaFrameKind, header: ByteArray?): String? {
        val bytes = header ?: return null
        return when {
            bytes.startsWithText("GIF8") -> "image/gif"
            bytes.startsWithText("RIFF") && bytes.startsWithText("WEBP", 8) -> "image/webp"
            bytes.startsWithText("\u0089PNG") && bytes.indexOfMarker("acTL") >= 0 -> "image/apng"
            bytes.startsWithText("\u0089PNG") -> "image/png"
            kind == MediaFrameKind.AnimatedImage -> null
            else -> null
        }
    }

    private fun stageFailure(reason: StageFailure): String {
        logger.info("Agent read_media_frames stage=channel outcome=failed reason=${reason.name}")
        return when (reason) {
            StageFailure.TemporaryFileFailed ->
                error("MEDIA_TEMPORARY_FILE_FAILED", "无法创建媒体临时文件")
            StageFailure.NoReadableRoute ->
                error(
                    "MEDIA_ACCESS_DENIED",
                    "Eta 与特权执行通道都读不到这份媒体：请先通过文件选择器导入，或授予所有文件访问权限。",
                )
            StageFailure.SourceMissing ->
                error("MEDIA_SOURCE_UNAVAILABLE", "媒体源文件不存在或当前不可读")
            StageFailure.TooLarge ->
                error(
                    "MEDIA_TOO_LARGE",
                    "媒体超过单次落地预算：带回上限 ${mibLabel(MAX_BASE64_FILE_BYTES)}，" +
                        "特权通道 cp 上限 ${mibLabel(MediaFramePlan.MAX_VIDEO_FILE_BYTES)}。",
                )
            StageFailure.StageFailed ->
                error("MEDIA_STAGE_FAILED", "特权执行通道无法将媒体复制到 Eta 临时缓存")
            StageFailure.Unreadable ->
                error(
                    "MEDIA_STAGE_UNREADABLE",
                    "特权通道已把媒体复制进临时缓存，但当前挂载下 Eta 读不到那份副本；" +
                        "逐块带回只适用于不超过带回上限的文件。",
                )
        }
    }

    private fun mibLabel(bytes: Long): String = "${bytes / 1024 / 1024} MiB"

    private fun ByteArray.startsWithText(value: String, offset: Int = 0): Boolean {
        if (offset < 0 || offset + value.length > size) return false
        return value.indices.all { index -> this[offset + index] == value[index].code.toByte() }
    }

    private fun ByteArray.indexOfMarker(marker: String): Int {
        if (size < marker.length) return -1
        for (start in 0..size - marker.length) {
            if (startsWithText(marker, start)) return start
        }
        return -1
    }

    /**
     * 键没给与给的是 0 必须分开：`optInt`/`optLong` 两者都给 0。
     *
     * `max_frames` 与 `end_ms` 的 0 都是范围外的请求值，按目录说的收拢到范围内，
     * 不能当成"没给"再换成默认档。
     */
    private fun JSONObject.intValue(key: String): Int? =
        if (has(key)) optInt(key) else null

    private fun JSONObject.longValue(key: String): Long? =
        if (has(key)) optLong(key) else null

    private fun error(code: String, message: String): String =
        JSONObject().put("ok", false).put("code", code).put("message", message).toString()

    private fun sensitive(
        content: String,
        images: List<AgentModelClient.ModelImage> = emptyList(),
    ) = AgentModelClient.ToolResult(content = content, images = images, sensitive = true)

    private companion object {
        const val TEMPORARY_PREFIX = "eta-read-media-"

        // 逐块 base64 带回只在这条线以内可行：再大的文件会把一次工具调用拖成几十趟往返。
        val MAX_BASE64_FILE_BYTES = MAX_AGENT_IMAGE_BYTES.toLong()
    }
}