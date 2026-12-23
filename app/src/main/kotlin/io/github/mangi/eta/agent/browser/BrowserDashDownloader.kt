package io.github.mangi.eta.agent.browser

import android.content.Context
import io.github.mangi.eta.core.DiagnosticFileLog
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream

/**
 * DASH 合并下载：按清单选最高码率，取分片与初始化段，按顺序写进一个文件。
 *
 * 音视频分开的 mp4 流先落到缓存，再用 [Mp4Remux] 重封装成单个 mp4；
 * 重封装不成功时视频照常保存，音轨单独另存，并在结果里说明。直播清单按
 * minimumUpdatePeriod 轮询，只追加新分片，直到被用户停下或长时间没有更新。
 */
internal class BrowserDashDownloader(private val context: Context) {

    fun download(
        manifestUrl: String,
        fileName: String?,
        userAgent: String,
        referer: String,
        control: DownloadControl,
    ): MediaDownloadResult {
        val http = MediaHttp(userAgent, referer, control)
        control.onPhase("读取 DASH 清单", "")
        val parsed = fetchManifest(http, manifestUrl)
        control.throwIfCancelled()
        val video = parsed.video
        val audio = parsed.audio
        val merge = audio != null && isMp4(video.mimeType) && isMp4(audio.mimeType)
        DiagnosticFileLog.append(
            "DASH 清单：video=${video.segments.size} 段/${video.mimeType} " +
                "audio=${audio?.segments?.size ?: 0} 段/${audio?.mimeType ?: "-"} " +
                "merge=$merge dynamic=${parsed.dynamic}",
        )
        val mime = when {
            merge -> "video/mp4"
            video.mimeType.isNotBlank() -> video.mimeType
            else -> "video/mp4"
        }
        val requested = fileName?.takeIf { it.isNotBlank() }
            ?: BrowserDownloadNames.fromUrl(manifestUrl)
            ?: "video"
        val sink = try {
            BrowserDownloadSink.open(context, BrowserDownloadNames.mediaFileName(requested, mime, "mp4"), mime)
        } catch (failure: IOException) {
            throw MediaDownloadFailure("DOWNLOAD_FAILED", "无法创建下载文件：${failure.message.orEmpty().take(120)}")
        }
        return when {
            audio == null -> downloadSingle(sink, http, parsed, control)
            merge -> downloadMerged(sink, http, parsed, control)
            else -> downloadSplit(sink, http, parsed, control)
        }
    }

    private class Progress(var total: Int) {
        var done: Int = 0
        var bytes: Long = 0L
    }

    /** 单一轨道（含纯音频 DASH）：直接写进下载文件。 */
    private fun downloadSingle(
        sink: BrowserDownloadSink,
        http: MediaHttp,
        parsed: DashPlaylists.Parsed,
        control: DownloadControl,
    ): MediaDownloadResult {
        val track = parsed.video
        val progress = Progress(if (parsed.dynamic) 0 else track.segments.size)
        val seen = HashSet<String>()
        try {
            control.onPhase(phaseFor(parsed), "共 ${track.segments.size} 段")
            appendTrack(sink.output, http, track, control, progress, seen)
            val warning = if (parsed.dynamic) {
                parsed.warning + recordLive(http, parsed, control, progress) { refreshed ->
                    appendTrack(sink.output, http, refreshed.video, control, progress, seen)
                }
            } else {
                parsed.warning
            }
            sink.complete()
            return result(sink, progress, track.segments.size, warning, parsed.dynamic, cancelled = false)
        } catch (cancelled: MediaDownloadCancelled) {
            return partialOrDiscard(sink, progress, parsed.dynamic, cancelled)
        } catch (throwable: Throwable) {
            runCatching { sink.discard() }
            throw mapFailure(throwable)
        }
    }

    /** 音视频分开但同为 mp4：两条轨先落缓存，重封装后整份写进下载文件。 */
    private fun downloadMerged(
        sink: BrowserDownloadSink,
        http: MediaHttp,
        parsed: DashPlaylists.Parsed,
        control: DownloadControl,
    ): MediaDownloadResult {
        val video = parsed.video
        val audio = parsed.audio ?: throw MediaDownloadFailure("MEDIA_UNSUPPORTED", "这个 DASH 清单没有音频轨道")
        val directory = File(context.cacheDir, "eta-dash-${System.nanoTime()}").apply { mkdirs() }
        val videoFile = File(directory, "video.mp4")
        val audioFile = File(directory, "audio.m4a")
        val mergedFile = File(directory, "merged.mp4")
        val progress = Progress(if (parsed.dynamic) 0 else video.segments.size + audio.segments.size)
        val seenVideo = HashSet<String>()
        val seenAudio = HashSet<String>()
        var warning = parsed.warning
        try {
            control.onPhase(phaseFor(parsed), "视频 ${video.segments.size} 段 · 音频 ${audio.segments.size} 段")
            BufferedOutputStream(FileOutputStream(videoFile)).use { out ->
                appendTrack(out, http, video, control, progress, seenVideo)
            }
            BufferedOutputStream(FileOutputStream(audioFile)).use { out ->
                appendTrack(out, http, audio, control, progress, seenAudio)
            }
            if (parsed.dynamic) {
                warning += recordLive(http, parsed, control, progress) { refreshed ->
                    BufferedOutputStream(FileOutputStream(videoFile, true)).use { out ->
                        appendTrack(out, http, refreshed.video, control, progress, seenVideo)
                    }
                    refreshed.audio?.let { audioTrack ->
                        BufferedOutputStream(FileOutputStream(audioFile, true)).use { out ->
                            appendTrack(out, http, audioTrack, control, progress, seenAudio)
                        }
                    }
                }
            }
            return finishMerged(sink, parsed, progress, videoFile, audioFile, mergedFile, warning, cancelled = false)
        } catch (cancelled: MediaDownloadCancelled) {
            if (progress.done == 0) {
                runCatching { sink.discard() }
                throw cancelled
            }
            return finishMerged(sink, parsed, progress, videoFile, audioFile, mergedFile, warning, cancelled = true)
        } catch (throwable: Throwable) {
            runCatching { sink.discard() }
            throw mapFailure(throwable)
        } finally {
            runCatching { directory.deleteRecursively() }
        }
    }

    /** 容器不是 mp4（例如 webm）：视频照常写进下载文件，音频单独另存。 */
    private fun downloadSplit(
        sink: BrowserDownloadSink,
        http: MediaHttp,
        parsed: DashPlaylists.Parsed,
        control: DownloadControl,
    ): MediaDownloadResult {
        val video = parsed.video
        val audio = parsed.audio ?: throw MediaDownloadFailure("MEDIA_UNSUPPORTED", "这个 DASH 清单没有音频轨道")
        val directory = File(context.cacheDir, "eta-dash-${System.nanoTime()}").apply { mkdirs() }
        val audioFile = File(directory, "audio.track")
        val progress = Progress(if (parsed.dynamic) 0 else video.segments.size + audio.segments.size)
        val seenVideo = HashSet<String>()
        val seenAudio = HashSet<String>()
        var warning = parsed.warning
        try {
            control.onPhase(phaseFor(parsed), "视频 ${video.segments.size} 段 · 音频 ${audio.segments.size} 段")
            appendTrack(sink.output, http, video, control, progress, seenVideo)
            BufferedOutputStream(FileOutputStream(audioFile)).use { out ->
                appendTrack(out, http, audio, control, progress, seenAudio)
            }
            if (parsed.dynamic) {
                warning += recordLive(http, parsed, control, progress) { refreshed ->
                    appendTrack(sink.output, http, refreshed.video, control, progress, seenVideo)
                    refreshed.audio?.let { audioTrack ->
                        BufferedOutputStream(FileOutputStream(audioFile, true)).use { out ->
                            appendTrack(out, http, audioTrack, control, progress, seenAudio)
                        }
                    }
                }
            }
            sink.complete()
            val saved = saveExtraAudio(audioFile, sink.displayName, audio.mimeType)
            val extraName = saved?.first.orEmpty()
            val extraPath = saved?.second.orEmpty()
            warning += if (saved != null) {
                "音频与视频的容器不同，音轨单独保存为 $extraName。"
            } else {
                "音频与视频的容器不同，音轨单独保存失败。"
            }
            return result(sink, progress, video.segments.size + audio.segments.size, warning, parsed.dynamic, false)
                .copy(extraName = extraName, extraPath = extraPath)
        } catch (cancelled: MediaDownloadCancelled) {
            val partial = partialOrDiscard(sink, progress, parsed.dynamic, cancelled)
            val saved = saveExtraAudio(audioFile, sink.displayName, audio.mimeType)
            return partial.copy(
                extraName = saved?.first.orEmpty(),
                extraPath = saved?.second.orEmpty(),
                warning = partial.warning + if (saved != null) "音轨另存为 ${saved.first}。" else "",
            )
        } catch (throwable: Throwable) {
            runCatching { sink.discard() }
            throw mapFailure(throwable)
        } finally {
            runCatching { directory.deleteRecursively() }
        }
    }

    private fun finishMerged(
        sink: BrowserDownloadSink,
        parsed: DashPlaylists.Parsed,
        progress: Progress,
        videoFile: File,
        audioFile: File,
        mergedFile: File,
        warning: String,
        cancelled: Boolean,
    ): MediaDownloadResult {
        var note = warning
        var extraName = String()
        var extraPath = String()
        val merged = runCatching {
            videoFile.length() > 0 && audioFile.length() > 0 && Mp4Remux.merge(videoFile, audioFile, mergedFile)
        }.getOrDefault(false)
        DiagnosticFileLog.append(
            "DASH 合并结果=$merged video=${videoFile.length()} audio=${audioFile.length()} " +
                "merged=${mergedFile.length()} cancelled=$cancelled",
            level = if (merged) "I" else "W",
        )
        val copied = runCatching {
            copyInto(sink, if (merged) mergedFile else videoFile)
            sink.complete()
            true
        }.getOrDefault(false)
        if (!copied) {
            runCatching { sink.discard() }
            throw MediaDownloadFailure("DOWNLOAD_FAILED", "写入下载文件失败，文件没有保存")
        }
        if (!merged) {
            val saved = saveExtraAudio(audioFile, sink.displayName, "audio/mp4")
            extraName = saved?.first.orEmpty()
            extraPath = saved?.second.orEmpty()
            note += if (saved != null) {
                "音轨无法与视频合并，已单独保存为 $extraName。"
            } else {
                "音轨无法与视频合并，且单独保存失败。"
            }
        }
        if (cancelled) note += "已停止；文件只包含停止前已经下载的部分。"
        return result(sink, progress, progress.total, note, parsed.dynamic, cancelled)
            .copy(extraName = extraName, extraPath = extraPath)
    }

    /** 直播续录：按清单的更新周期重取，只追加没写过的分片。 */
    private fun recordLive(
        http: MediaHttp,
        first: DashPlaylists.Parsed,
        control: DownloadControl,
        progress: Progress,
        append: (DashPlaylists.Parsed) -> Unit,
    ): String {
        var misses = 0
        var idle = 0
        val pollMs = ((first.minimumUpdateSeconds ?: 2.0) * 1000).toLong().coerceIn(1_000L, 6_000L)
        val manifestUrl = first.manifestUrl
        while (true) {
            control.throwIfCancelled()
            if (!DownloadSpace.hasRoom(context)) return "剩余空间不足，录制已经停止。"
            control.sleepCancellable(pollMs)
            val refreshed = try {
                fetchManifest(http, manifestUrl)
            } catch (failure: MediaDownloadFailure) {
                if (++misses >= MAX_LIVE_MISSES) {
                    return "直播更新连续 ${MAX_LIVE_MISSES} 次失败，录制已经停止。"
                }
                continue
            }
            misses = 0
            val before = progress.done
            append(refreshed)
            if (progress.done == before) {
                if (++idle >= MAX_IDLE_RELOADS) return "直播长时间没有新分片，录制已经停止。"
            } else {
                idle = 0
            }
        }
    }

    /** 初始化段与分片按顺序写进 [output]；已经写过的地址不会重复取。 */
    private fun appendTrack(
        output: OutputStream,
        http: MediaHttp,
        track: DashPlaylists.Track,
        control: DownloadControl,
        progress: Progress,
        seen: MutableSet<String>,
    ) {
        if (track.wholeFile) {
            val url = track.segments.firstOrNull()?.url ?: return
            if (!seen.add(url)) return
            http.streamTo(url) { buffer, read ->
                output.write(buffer, 0, read)
                progress.bytes += read
                control.onProgress(progress.done, progress.total, progress.bytes)
            }
            progress.done++
            control.onProgress(progress.done, progress.total, progress.bytes)
            return
        }
        val init = track.initUrl
        if (init != null && !seen.contains(init)) {
            val bytes = http.fetchBytes(init, MAX_INIT_BYTES)
            output.write(bytes)
            seen.add(init)
            progress.bytes += bytes.size
            control.onProgress(progress.done, progress.total, progress.bytes)
        }
        val pending = track.segments.filter { !seen.contains(it.url) }
        if (pending.isEmpty()) return
        SegmentPipeline.run(
            count = pending.size,
            control = control,
            fetch = { index -> http.fetchBytes(pending[index].url, MAX_SEGMENT_BYTES) },
            write = { index, data ->
                output.write(data)
                progress.bytes += data.size
                progress.done++
                seen.add(pending[index].url)
                control.onProgress(progress.done, progress.total, progress.bytes)
                if (progress.done % FREE_SPACE_CHECK_EVERY == 0 && !DownloadSpace.hasRoom(context)) {
                    throw MediaDownloadFailure("NOT_ENOUGH_SPACE", "剩余空间不足，文件没有保存")
                }
            },
        )
    }

    private fun partialOrDiscard(
        sink: BrowserDownloadSink,
        progress: Progress,
        live: Boolean,
        cancelled: MediaDownloadCancelled,
    ): MediaDownloadResult {
        if (progress.done == 0) {
            runCatching { sink.discard() }
            throw cancelled
        }
        runCatching { sink.complete() }
        return result(
            sink = sink,
            progress = progress,
            totalSegments = progress.total,
            warning = "已停止；文件只包含停止前已经下载的部分。",
            live = live,
            cancelled = true,
        )
    }

    private fun result(
        sink: BrowserDownloadSink,
        progress: Progress,
        totalSegments: Int,
        warning: String,
        live: Boolean,
        cancelled: Boolean,
    ): MediaDownloadResult = MediaDownloadResult(
        name = sink.displayName,
        relativePath = sink.relativePath,
        bytes = progress.bytes,
        segments = progress.done,
        totalSegments = if (live || cancelled) progress.done else totalSegments,
        mimeType = sink.mimeType,
        warning = warning,
        live = live,
        cancelled = cancelled,
        contentUri = sink.contentUri,
    )

    private fun copyInto(sink: BrowserDownloadSink, file: File) {
        file.inputStream().use { input ->
            val buffer = ByteArray(256 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                sink.output.write(buffer, 0, read)
            }
        }
    }

    private fun saveExtraAudio(file: File, videoName: String, mimeType: String): Pair<String, String>? {
        if (file.length() <= 0) return null
        return runCatching {
            val stem = videoName.substringBeforeLast('.').ifBlank { videoName }
            val name = BrowserDownloadNames.mediaFileName("$stem.audio", mimeType, "m4a")
            val audioSink = BrowserDownloadSink.open(context, name, mimeType)
            try {
                copyInto(audioSink, file)
                audioSink.complete()
            } catch (throwable: Throwable) {
                runCatching { audioSink.discard() }
                throw throwable
            }
            audioSink.displayName to audioSink.relativePath
        }.getOrNull()
    }

    private fun fetchManifest(http: MediaHttp, url: String): DashPlaylists.Parsed {
        val text = http.fetchText(url, MAX_MANIFEST_BYTES)
        return try {
            DashPlaylists.parse(text, url).copy(manifestUrl = url)
        } catch (failure: DashPlaylists.Failure) {
            throw MediaDownloadFailure(failure.code, failure.message)
        }
    }

    private fun phaseFor(parsed: DashPlaylists.Parsed): String =
        if (parsed.dynamic) "录制直播" else "下载分片"

    private fun isMp4(mimeType: String): Boolean =
        mimeType.contains("mp4", ignoreCase = true) || mimeType.contains("m4s", ignoreCase = true)

    private fun mapFailure(throwable: Throwable): Throwable = when (throwable) {
        is MediaDownloadFailure -> throwable
        is MediaDownloadCancelled -> throwable
        is IOException -> MediaDownloadFailure("DOWNLOAD_FAILED", "写入下载文件失败：${throwable.message.orEmpty().take(120)}")
        else -> throwable
    }

    private companion object {
        private const val MAX_MANIFEST_BYTES = 8L * 1024 * 1024
        // 单段上限只防异常流把内存打爆，不是给正常视频设的门槛。
        private const val MAX_SEGMENT_BYTES = 128L * 1024 * 1024
        private const val MAX_INIT_BYTES = 128L * 1024 * 1024
        private const val FREE_SPACE_CHECK_EVERY = 32
        private const val MAX_LIVE_MISSES = 6
        private const val MAX_IDLE_RELOADS = 90
    }
}
