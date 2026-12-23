package io.github.mangi.eta.agent.browser

import java.net.URI

/**
 * HLS 播放列表的纯文本解析：主清单选最高码率变体，媒体清单取分片、初始化段与 AES-128 密钥。
 *
 * 这里不发任何请求。看不懂的写法（单文件区间、SAMPLE-AES、非法 IV）一律显式失败：
 * 照猜拼出来的文件往往少几段或解不开，比直说做不到更糟。
 */
internal object HlsPlaylists {

    data class Key(val url: String, val iv: ByteArray?)

    data class Segment(
        val url: String,
        val durationSeconds: Double,
        val key: Key?,
        /** 媒体序列号；没带 IV 的 AES-128 分片用它推出 IV。 */
        val sequence: Long = 0L,
    )

    sealed class Parsed {
        data class Master(
            val variantUrl: String,
            val bandwidth: Long,
            /** 变体把音频放在独立的 `EXT-X-MEDIA` 轨道里；合并出来的文件可能没有声音。 */
            val separateAudio: Boolean,
            val audioOnly: Boolean = false,
        ) : Parsed()

        data class Media(
            val segments: List<Segment>,
            val initSegment: String?,
            val ended: Boolean,
            val targetDurationSeconds: Double,
            val mediaSequence: Long,
        ) : Parsed()
    }

    class Failure(val code: String, override val message: String) : Exception(message)

    fun parse(text: String, baseUrl: String): Parsed {
        val lines = text.lineSequence()
            .map { it.trim().removePrefix("\uFEFF") }
            .filter { it.isNotEmpty() }
            .toList()
        if (lines.isEmpty() || !lines.first().startsWith("#EXTM3U")) {
            throw Failure("MEDIA_UNSUPPORTED", "这个地址返回的不是 HLS 播放列表")
        }
        // 纯音频站点可能只有 EXT-X-MEDIA 挂出来的播放列表，没有 STREAM-INF。
        val master = lines.any { it.startsWith("#EXT-X-STREAM-INF:") } ||
            lines.any { it.startsWith("#EXT-X-MEDIA:") && it.contains("URI=") }
        return if (master) parseMaster(lines, baseUrl) else parseMedia(lines, baseUrl)
    }

    private fun parseMaster(lines: List<String>, baseUrl: String): Parsed.Master {
        val audioGroups = HashSet<String>()
        val audioUris = ArrayList<String>()
        var bestBandwidth = -1L
        var bestUrl = ""
        var bestSeparateAudio = false
        var pending: Map<String, String>? = null
        for (line in lines) {
            when {
                line.startsWith("#EXT-X-MEDIA:") -> {
                    val attrs = attributes(line.substringAfter(':'))
                    if (attrs["TYPE"].orEmpty().equals("AUDIO", ignoreCase = true)) {
                        attrs["GROUP-ID"]?.let { audioGroups.add(it) }
                        attrs["URI"]?.takeIf { it.isNotBlank() }?.let { audioUris.add(resolve(baseUrl, it)) }
                    }
                }
                line.startsWith("#EXT-X-STREAM-INF:") -> pending = attributes(line.substringAfter(':'))
                line.startsWith("#") -> Unit
                else -> {
                    val attrs = pending
                    pending = null
                    if (attrs == null) continue
                    val bandwidth = attrs["BANDWIDTH"]?.toLongOrNull()
                        ?: attrs["AVERAGE-BANDWIDTH"]?.toLongOrNull()
                        ?: 0L
                    if (bandwidth > bestBandwidth) {
                        bestBandwidth = bandwidth
                        bestUrl = resolve(baseUrl, line)
                        bestSeparateAudio = attrs["AUDIO"]?.let { audioGroups.contains(it) } ?: false
                    }
                }
            }
        }
        if (bestUrl.isNotEmpty()) {
            return Parsed.Master(bestUrl, bestBandwidth.coerceAtLeast(0L), bestSeparateAudio)
        }
        // 纯音频站点会把唯一的媒体播放列表挂在 EXT-X-MEDIA 上，没有 STREAM-INF。
        audioUris.firstOrNull()?.let { return Parsed.Master(it, 0L, false, audioOnly = true) }
        throw Failure("MEDIA_UNSUPPORTED", "这个播放列表里没有可用的清晰度")
    }

    private fun parseMedia(lines: List<String>, baseUrl: String): Parsed.Media {
        var duration: Double? = null
        var key: Key? = null
        var initSegment: String? = null
        var ended = false
        var targetDuration = 0.0
        var mediaSequence = 0L
        val segments = ArrayList<Segment>()
        for (line in lines) {
            when {
                line.startsWith("#EXTINF:") ->
                    duration = line.substringAfter(':').substringBefore(',').trim().toDoubleOrNull()
                line.startsWith("#EXT-X-TARGETDURATION:") ->
                    targetDuration = line.substringAfter(':').trim().toDoubleOrNull() ?: targetDuration
                line.startsWith("#EXT-X-MEDIA-SEQUENCE:") ->
                    mediaSequence = line.substringAfter(':').trim().toLongOrNull() ?: 0L
                line.startsWith("#EXT-X-ENDLIST") -> ended = true
                line.startsWith("#EXT-X-KEY:") -> key = parseKey(line.substringAfter(':'), baseUrl)
                line.startsWith("#EXT-X-MAP:") -> {
                    val attrs = attributes(line.substringAfter(':'))
                    if (attrs.containsKey("BYTERANGE")) {
                        throw Failure("MEDIA_UNSUPPORTED", "这个流的初始化段是同一个文件里的区间，当前不会按区间读取")
                    }
                    val uri = attrs["URI"].orEmpty()
                    if (uri.isBlank()) throw Failure("MEDIA_UNSUPPORTED", "播放列表没有给出初始化段地址")
                    if (initSegment == null) initSegment = resolve(baseUrl, uri)
                }
                line.startsWith("#EXT-X-BYTERANGE") ->
                    throw Failure("MEDIA_UNSUPPORTED", "这个流把所有分片放在同一个文件里，用区间定位；当前不会按区间读取")
                line.startsWith("#") -> Unit
                else -> {
                    if (duration == null) continue
                    segments.add(Segment(resolve(baseUrl, line), duration, key))
                    duration = null
                }
            }
        }
        if (segments.isEmpty()) throw Failure("MEDIA_UNSUPPORTED", "这个播放列表里没有分片")
        val sequenced = segments.mapIndexed { index, segment -> segment.copy(sequence = mediaSequence + index) }
        return Parsed.Media(sequenced, initSegment, ended, targetDuration, mediaSequence)
    }

    private fun parseKey(raw: String, baseUrl: String): Key? {
        val attrs = attributes(raw)
        val method = attrs["METHOD"].orEmpty().uppercase()
        if (method.isEmpty() || method == "NONE") return null
        if (method != "AES-128") {
            throw Failure("MEDIA_ENCRYPTED", "这个流用 $method 加密，当前只支持不加密或 AES-128 的 HLS")
        }
        val uri = attrs["URI"].orEmpty()
        if (uri.isBlank()) throw Failure("MEDIA_UNSUPPORTED", "播放列表没有给出解密密钥地址")
        return Key(resolve(baseUrl, uri), attrs["IV"]?.let { parseIv(it) })
    }

    private fun parseIv(raw: String): ByteArray {
        val text = raw.trim()
        val hex = if (text.startsWith("0x", ignoreCase = true)) text.substring(2) else text
        if (hex.isEmpty() || hex.length > 32 || hex.any { it.digitToIntOrNull(16) == null }) {
            throw Failure("MEDIA_UNSUPPORTED", "播放列表里的 AES IV 无法解析")
        }
        val padded = hex.padStart(32, '0')
        return ByteArray(16) { index -> padded.substring(index * 2, index * 2 + 2).toInt(16).toByte() }
    }

    /** 逗号分隔的 `KEY=value` / `KEY="value"`；引号内允许出现逗号。 */
    private fun attributes(raw: String): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        var index = 0
        while (index < raw.length) {
            val equals = raw.indexOf('=', index)
            if (equals < 0) break
            val name = raw.substring(index, equals).trim()
            var cursor = equals + 1
            val value: String
            if (cursor < raw.length && raw[cursor] == '"') {
                val close = raw.indexOf('"', cursor + 1)
                if (close < 0) {
                    value = raw.substring(cursor + 1)
                    cursor = raw.length
                } else {
                    value = raw.substring(cursor + 1, close)
                    cursor = close + 1
                }
            } else {
                var end = raw.indexOf(',', cursor)
                if (end < 0) end = raw.length
                value = raw.substring(cursor, end)
                cursor = end
            }
            if (name.isNotEmpty()) result[name] = value
            index = if (cursor < raw.length && raw[cursor] == ',') cursor + 1 else cursor
        }
        return result
    }

    private fun resolve(baseUrl: String, reference: String): String {
        val ref = reference.trim()
        if (ref.isEmpty()) throw Failure("MEDIA_UNSUPPORTED", "播放列表里有空地址")
        val resolved = runCatching { URI(baseUrl).resolve(URI(ref)).toString() }.getOrNull()
            ?: throw Failure("MEDIA_UNSUPPORTED", "播放列表里的地址无法解析")
        if (!resolved.startsWith("http://", ignoreCase = true) &&
            !resolved.startsWith("https://", ignoreCase = true)
        ) {
            throw Failure("MEDIA_UNSUPPORTED", "播放列表引用了非 http(s) 地址")
        }
        return resolved
    }
}
