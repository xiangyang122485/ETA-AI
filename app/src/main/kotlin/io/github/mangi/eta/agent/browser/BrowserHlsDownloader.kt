package io.github.mangi.eta.agent.browser

import android.content.Context
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * HLS 合并下载：取主清单、并行取分片、AES-128 解密，按顺序写进一个文件。
 *
 * 点播按全部分片算进度；直播没有结束标记时持续重取播放列表、接着录，
 * 直到列表出现结束标记、长时间没有新分片或被用户停下。取消保留已写部分，
 * 出错则删掉未完成的文件：留着只会被当成能播的视频。
 */
internal class BrowserHlsDownloader(private val context: Context) {

    fun download(
        manifestUrl: String,
        fileName: String?,
        userAgent: String,
        referer: String,
        control: DownloadControl,
    ): MediaDownloadResult {
        val http = MediaHttp(userAgent, referer, control)
        control.onPhase("读取播放列表", "")
        var playlistUrl = manifestUrl
        var parsed = fetchPlaylist(http, playlistUrl)
        var hops = 0
        var separateAudio = false
        while (parsed is HlsPlaylists.Parsed.Master) {
            if (++hops > MAX_MASTER_HOPS) {
                throw MediaDownloadFailure("MEDIA_UNSUPPORTED", "这个播放列表嵌套了太多层，当前不会继续展开")
            }
            separateAudio = separateAudio || parsed.separateAudio
            playlistUrl = parsed.variantUrl
            parsed = fetchPlaylist(http, playlistUrl)
        }
        val media = parsed as HlsPlaylists.Parsed.Media
        control.throwIfCancelled()

        val mime = if (media.initSegment != null) "video/mp4" else "video/mp2t"
        val requested = fileName?.takeIf { it.isNotBlank() }
            ?: BrowserDownloadNames.fromUrl(playlistUrl)
            ?: "video"
        // 扩展名跟着实际容器走：页面给的名字常写着 .mp4，合并出来的却是 TS。
        val sink = try {
            BrowserDownloadSink.open(context, BrowserDownloadNames.mediaFileName(requested, mime, "ts"), mime)
        } catch (failure: IOException) {
            throw MediaDownloadFailure("DOWNLOAD_FAILED", "无法创建下载文件：${failure.message.orEmpty().take(120)}")
        }
        val state = State(
            sink = sink,
            http = http,
            control = control,
            totalForProgress = if (media.ended) media.segments.size else 0,
        )
        try {
            control.onPhase(if (media.ended) "下载分片" else "录制直播", "共 ${media.segments.size} 段")
            writeInit(state, media.initSegment)
            writeSegments(state, media.segments)
            var live = false
            var warning = String()
            if (!media.ended) {
                live = true
                state.live = true
                warning = recordLive(state, playlistUrl, media)
            }
            sink.complete()
            if (separateAudio) warning += "这个流把音频放在单独轨道，合并出的文件可能没有声音。"
            return MediaDownloadResult(
                name = sink.displayName,
                relativePath = sink.relativePath,
                bytes = state.bytes,
                segments = state.written,
                totalSegments = if (live) state.written else media.segments.size,
                mimeType = mime,
                warning = warning,
                live = live,
                cancelled = false,
                contentUri = sink.contentUri,
            )
        } catch (cancelled: MediaDownloadCancelled) {
            if (state.written > 0) {
                runCatching { sink.complete() }
                return MediaDownloadResult(
                    name = sink.displayName,
                    relativePath = sink.relativePath,
                    bytes = state.bytes,
                    segments = state.written,
                    totalSegments = if (state.live) state.written else media.segments.size,
                    mimeType = mime,
                    warning = "已停止；文件只包含停止前已经下载的部分。",
                    live = state.live,
                    cancelled = true,
                    contentUri = sink.contentUri,
                )
            }
            runCatching { sink.discard() }
            throw cancelled
        } catch (throwable: Throwable) {
            runCatching { sink.discard() }
            throw when (throwable) {
                is MediaDownloadFailure -> throwable
                is IOException -> MediaDownloadFailure("DOWNLOAD_FAILED", "写入下载文件失败：${throwable.message.orEmpty().take(120)}")
                else -> throwable
            }
        }
    }

    private class State(
        val sink: BrowserDownloadSink,
        val http: MediaHttp,
        val control: DownloadControl,
        var totalForProgress: Int,
    ) {
        var bytes: Long = 0L
        var written: Int = 0
        var live: Boolean = false
        var initUrl: String? = null
        val keys = ConcurrentHashMap<String, ByteArray>()
    }

    /** 直播续录：按目标时长的一半轮询播放列表，只追加没写过的新分片。 */
    private fun recordLive(
        state: State,
        playlistUrl: String,
        first: HlsPlaylists.Parsed.Media,
    ): String {
        var nextSequence = first.mediaSequence + first.segments.size
        var misses = 0
        var idleReloads = 0
        val pollMs = ((first.targetDurationSeconds.takeIf { it > 0 } ?: 6.0) * 500).toLong().coerceIn(1_000L, 5_000L)
        while (true) {
            state.control.throwIfCancelled()
            // 直播已经写下的部分有价值：空间不足只停止录制，不删文件。
            if (!DownloadSpace.hasRoom(context)) return "剩余空间不足，录制已经停止。"
            state.control.sleepCancellable(pollMs)
            val refreshed = try {
                fetchPlaylist(state.http, playlistUrl)
            } catch (failure: MediaDownloadFailure) {
                if (++misses >= MAX_LIVE_MISSES) {
                    return "直播更新连续 ${MAX_LIVE_MISSES} 次失败，录制已经停止。"
                }
                continue
            }
            if (refreshed !is HlsPlaylists.Parsed.Media) continue
            misses = 0
            writeInit(state, refreshed.initSegment)
            val fresh = refreshed.segments.filter { it.sequence >= nextSequence }
            if (fresh.isEmpty()) {
                if (++idleReloads >= MAX_IDLE_RELOADS) {
                    return "直播长时间没有新分片，录制已经停止。"
                }
            } else {
                idleReloads = 0
                writeSegments(state, fresh)
                nextSequence = refreshed.mediaSequence + refreshed.segments.size
            }
            if (refreshed.ended) return String()
        }
    }

    private fun writeInit(state: State, initSegment: String?) {
        if (initSegment == null) return
        if (initSegment == state.initUrl) return
        val bytes = state.http.fetchBytes(initSegment, MAX_INIT_BYTES)
        state.sink.output.write(bytes)
        state.bytes += bytes.size
        state.initUrl = initSegment
    }

    /** 取片与解密并行，按分片顺序写盘；序列号用于没带 IV 的 AES-128 分片。 */
    private fun writeSegments(state: State, segments: List<HlsPlaylists.Segment>) {
        if (segments.isEmpty()) return
        val sequenceOfFirst = segments.first().sequence
        SegmentPipeline.run(
            count = segments.size,
            control = state.control,
            fetch = { index -> fetchSegment(state, segments[index]) },
            write = { _, data ->
                state.sink.output.write(data)
                state.bytes += data.size
                state.written++
                state.control.onProgress(state.written, state.totalForProgress, state.bytes)
                if (state.written % FREE_SPACE_CHECK_EVERY == 0 && !DownloadSpace.hasRoom(context)) {
                    throw MediaDownloadFailure("NOT_ENOUGH_SPACE", "剩余空间不足，文件没有保存")
                }
            },
        )
    }

    private fun fetchSegment(state: State, segment: HlsPlaylists.Segment): ByteArray {
        state.control.throwIfCancelled()
        val raw = state.http.fetchBytes(segment.url, MAX_SEGMENT_BYTES)
        val key = segment.key ?: return raw
        val secret = state.keys[key.url] ?: run {
            val fetched = state.http.fetchBytes(key.url, MAX_KEY_BYTES)
            if (fetched.size != 16) {
                throw MediaDownloadFailure("MEDIA_ENCRYPTED", "解密密钥长度不是 16 字节，文件没有保存")
            }
            state.keys.putIfAbsent(key.url, fetched) ?: fetched
        }
        return HlsAes128.decrypt(raw, secret, key.iv ?: HlsAes128.sequenceIv(segment.sequence))
            ?: throw MediaDownloadFailure("DOWNLOAD_FAILED", "加密分片无法解密，文件没有保存")
    }

    private fun fetchPlaylist(http: MediaHttp, url: String): HlsPlaylists.Parsed {
        val text = http.fetchText(url, MAX_PLAYLIST_BYTES)
        return try {
            HlsPlaylists.parse(text, url)
        } catch (failure: HlsPlaylists.Failure) {
            throw MediaDownloadFailure(failure.code, failure.message)
        }
    }

    private companion object {
        private const val MAX_MASTER_HOPS = 3
        private const val MAX_PLAYLIST_BYTES = 2L * 1024 * 1024
        // 单段上限只防异常流把内存打爆，不是给正常视频设的门槛：4 片窗口 × 128 MB 已是极端值。
        private const val MAX_SEGMENT_BYTES = 128L * 1024 * 1024
        private const val MAX_INIT_BYTES = 128L * 1024 * 1024
        private const val MAX_KEY_BYTES = 4096L
        private const val FREE_SPACE_CHECK_EVERY = 32
        private const val MAX_LIVE_MISSES = 6
        private const val MAX_IDLE_RELOADS = 90
    }
}
