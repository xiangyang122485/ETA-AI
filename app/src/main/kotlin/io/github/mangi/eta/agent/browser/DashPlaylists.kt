package io.github.mangi.eta.agent.browser

import java.io.StringReader
import java.net.URI
import io.github.mangi.eta.core.DeviceLocalTime
import java.time.Duration
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element
import org.xml.sax.InputSource

/**
 * DASH 清单（MPD）解析：选出最高码率的视频与音频表示，把分片地址展开成一张表。
 *
 * 这里不发任何请求。覆盖 SegmentTemplate（$Number$、$Time$、SegmentTimeline）、
 * SegmentList 与单文件的 SegmentBase；带 ContentProtection 的流直接判为 DRM 加密，
 * 不生成任何“下回来也放不了”的地址表。多 Period 只取第一段，并附带说明。
 */
internal object DashPlaylists {

    class Failure(val code: String, override val message: String) : Exception(message)

    data class Segment(val url: String, val durationSeconds: Double)

    data class Track(
        val kind: String,
        val mimeType: String,
        val codecs: String,
        val bandwidth: Long,
        val initUrl: String?,
        val segments: List<Segment>,
        val timescale: Long,
        val segmentDurationTicks: Long?,
        /** 整份文件（SegmentBase / 仅 BaseURL）：按流式下载，不按分片计数。 */
        val wholeFile: Boolean = false,
    )

    data class Parsed(
        val video: Track,
        val audio: Track?,
        val dynamic: Boolean,
        val durationSeconds: Double,
        val minimumUpdateSeconds: Double?,
        val warning: String,
        val manifestUrl: String = "",
    )

    fun parse(text: String, baseUrl: String): Parsed {
        val mpd = try {
            val factory = DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = false
                isExpandEntityReferences = false
                runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            }
            factory.newDocumentBuilder().parse(InputSource(StringReader(text))).documentElement
        } catch (failure: Exception) {
            throw Failure("MEDIA_UNSUPPORTED", "这个地址返回的不是可解析的 DASH 清单")
        } ?: throw Failure("MEDIA_UNSUPPORTED", "这个地址返回的不是可解析的 DASH 清单")
        if (!mpd.tagName.equals("MPD", ignoreCase = true)) {
            throw Failure("MEDIA_UNSUPPORTED", "这个地址返回的不是 DASH 清单")
        }

        val dynamic = mpd.getAttribute("type").equals("dynamic", ignoreCase = true)
        val durationSeconds = parseDuration(mpd.getAttribute("mediaPresentationDuration")) ?: 0.0
        val minimumUpdateSeconds = parseDuration(mpd.getAttribute("minimumUpdatePeriod"))
        val availabilityStart = parseInstant(mpd.getAttribute("availabilityStartTime"))
        val windowSeconds = parseDuration(mpd.getAttribute("timeShiftBufferDepth")) ?: DYNAMIC_WINDOW_SECONDS
        val mpdBase = resolve(baseUrl, childText(mpd, "BaseURL"))

        val periods = children(mpd, "Period")
        if (periods.isEmpty()) throw Failure("MEDIA_UNSUPPORTED", "DASH 清单里没有 Period")
        val period = periods.first()
        val periodBase = resolve(mpdBase, childText(period, "BaseURL"))
        val periodStart = parseDuration(period.getAttribute("start")) ?: 0.0
        val periodDuration = parseDuration(period.getAttribute("duration")) ?: durationSeconds
        val warning = if (periods.size > 1) "清单包含 ${periods.size} 个 Period，当前只合并第一段。" else ""

        var video: Track? = null
        var audio: Track? = null
        for (adaptation in children(period, "AdaptationSet")) {
            val representations = children(adaptation, "Representation")
            if (representations.isEmpty()) continue
            val best = representations.maxByOrNull { it.getAttribute("bandwidth").toLongOrNull() ?: 0L }!!
            val mimeType = best.getAttribute("mimeType").ifBlank { adaptation.getAttribute("mimeType") }
            val contentType = adaptation.getAttribute("contentType").lowercase()
            val kind = when {
                contentType == "video" || mimeType.startsWith("video/") -> "video"
                contentType == "audio" || mimeType.startsWith("audio/") -> "audio"
                else -> continue
            }
            if (children(adaptation, "ContentProtection").isNotEmpty() ||
                children(best, "ContentProtection").isNotEmpty()
            ) {
                throw Failure("MEDIA_ENCRYPTED", "这个 DASH 流用了 DRM 加密（Widevine 等），本机没有解密授权，无法合并下载")
            }
            val track = buildTrack(
                kind = kind,
                mimeType = mimeType,
                codecs = best.getAttribute("codecs").ifBlank { adaptation.getAttribute("codecs") },
                representation = best,
                adaptation = adaptation,
                periodBase = periodBase,
                periodStart = periodStart,
                periodDuration = periodDuration,
                dynamic = dynamic,
                availabilityStart = availabilityStart,
                windowSeconds = windowSeconds,
            )
            if (kind == "video") {
                if (video == null || track.bandwidth > video.bandwidth) video = track
            } else {
                if (audio == null || track.bandwidth > audio.bandwidth) audio = track
            }
        }
        val bestVideo = video
        if (bestVideo == null) {
            // 纯音频的 DASH 站点没有视频表示：把音频当主轨交付。
            val bestAudio = audio ?: throw Failure("MEDIA_UNSUPPORTED", "这个 DASH 清单里没有可用的音视频轨道")
            return Parsed(bestAudio, null, dynamic, periodDuration, minimumUpdateSeconds, warning)
        }
        return Parsed(bestVideo, audio, dynamic, periodDuration, minimumUpdateSeconds, warning)
    }

    private fun buildTrack(
        kind: String,
        mimeType: String,
        codecs: String,
        representation: Element,
        adaptation: Element,
        periodBase: String,
        periodStart: Double,
        periodDuration: Double,
        dynamic: Boolean,
        availabilityStart: Long?,
        windowSeconds: Double,
    ): Track {
        val base = resolve(resolve(periodBase, childText(adaptation, "BaseURL")), childText(representation, "BaseURL"))
        val representationId = representation.getAttribute("id")
        val bandwidth = representation.getAttribute("bandwidth").toLongOrNull() ?: 0L
        val template = firstChild(representation, "SegmentTemplate") ?: firstChild(adaptation, "SegmentTemplate")
        if (template != null) {
            return templateTrack(
                kind, mimeType, codecs, bandwidth, base, representationId, template,
                periodStart, periodDuration, dynamic, availabilityStart, windowSeconds,
            )
        }
        val list = firstChild(representation, "SegmentList") ?: firstChild(adaptation, "SegmentList")
        if (list != null) {
            return segmentListTrack(kind, mimeType, codecs, bandwidth, base, list)
        }
        // SegmentBase 与仅给 BaseURL 的写法都指向一个完整文件：整份取回即可。
        val ownBase = childText(representation, "BaseURL").ifBlank { childText(adaptation, "BaseURL") }
        if (ownBase.isBlank()) {
            throw Failure("MEDIA_UNSUPPORTED", "这个 DASH 表示没有给出媒体地址")
        }
        val single = resolve(resolve(periodBase, childText(adaptation, "BaseURL")), ownBase)
        return Track(
            kind = kind,
            mimeType = mimeType,
            codecs = codecs,
            bandwidth = bandwidth,
            initUrl = null,
            segments = listOf(Segment(single, periodDuration)),
            timescale = 1L,
            segmentDurationTicks = null,
            wholeFile = true,
        )
    }

    private fun templateTrack(
        kind: String,
        mimeType: String,
        codecs: String,
        bandwidth: Long,
        base: String,
        representationId: String,
        template: Element,
        periodStart: Double,
        periodDuration: Double,
        dynamic: Boolean,
        availabilityStart: Long?,
        windowSeconds: Double,
    ): Track {
        val timescale = template.getAttribute("timescale").toLongOrNull()?.takeIf { it > 0 } ?: 1L
        val durationTicks = template.getAttribute("duration").toLongOrNull()
        val startNumber = template.getAttribute("startNumber").toLongOrNull() ?: 1L
        val media = template.getAttribute("media")
        if (media.isBlank()) throw Failure("MEDIA_UNSUPPORTED", "这个 DASH 表示没有给出分片地址模板")
        val init = template.getAttribute("initialization").takeIf { it.isNotBlank() }?.let { pattern ->
            resolve(base, expand(pattern, representationId, bandwidth, null, null))
        }
        val timeline = firstChild(template, "SegmentTimeline")

        val segments = ArrayList<Segment>()
        when {
            timeline != null -> {
                var cursorTime = 0L
                var number = startNumber
                val entries = children(timeline, "S")
                entries.forEachIndexed { index, entry ->
                    val durationTicksValue = entry.getAttribute("d").toLongOrNull() ?: return@forEachIndexed
                    if (durationTicksValue <= 0L) return@forEachIndexed
                    val time = entry.getAttribute("t").toLongOrNull() ?: cursorTime
                    var repeat = entry.getAttribute("r").toLongOrNull() ?: 0L
                    val nextTime = entries.getOrNull(index + 1)?.getAttribute("t")?.toLongOrNull()
                    if (repeat < 0) {
                        repeat = when {
                            nextTime != null -> ((nextTime - time) / durationTicksValue - 1).coerceAtLeast(0L)
                            periodDuration > 0 -> (((periodDuration * timescale).toLong() - time) / durationTicksValue - 1)
                                .coerceAtLeast(0L)
                            else -> 0L
                        }
                    }
                    for (offset in 0..repeat) {
                        val segmentTime = time + offset * durationTicksValue
                        segments.add(
                            Segment(
                                url = resolve(base, expand(media, representationId, bandwidth, number, segmentTime)),
                                durationSeconds = durationTicksValue / timescale.toDouble(),
                            ),
                        )
                        number++
                    }
                    cursorTime = time + (repeat + 1) * durationTicksValue
                }
            }
            durationTicks != null && durationTicks > 0 -> {
                val segmentSeconds = durationTicks / timescale.toDouble()
                val (first, last) = if (dynamic) {
                    val start = availabilityStart
                        ?: throw Failure("MEDIA_UNSUPPORTED", "直播 DASH 缺少 availabilityStartTime，无法推算分片编号")
                    val elapsed = (System.currentTimeMillis() - start) / 1000.0 - periodStart
                    val lastNumber = startNumber + runCatching { kotlin.math.floor(elapsed / segmentSeconds).toLong() }.getOrDefault(0L) - 1
                    val windowCount = runCatching { kotlin.math.ceil(windowSeconds / segmentSeconds).toLong() }
                        .getOrDefault(1L)
                        .coerceAtLeast(1L)
                    (lastNumber - windowCount + 1).coerceAtLeast(startNumber) to lastNumber
                } else {
                    if (periodDuration <= 0) {
                        throw Failure("MEDIA_UNSUPPORTED", "这个 DASH 清单没有给出总时长")
                    }
                    val count = runCatching { kotlin.math.ceil(periodDuration / segmentSeconds).toLong() }.getOrDefault(0L)
                    if (count <= 0) throw Failure("MEDIA_UNSUPPORTED", "这个 DASH 清单算不出分片数量")
                    startNumber to startNumber + count - 1
                }
                val baseTime = (periodStart * timescale).toLong()
                for (number in first..last) {
                    val index = number - startNumber
                    segments.add(
                        Segment(
                            url = resolve(base, expand(media, representationId, bandwidth, number, baseTime + index * durationTicks)),
                            durationSeconds = segmentSeconds,
                        ),
                    )
                }
            }
            else -> throw Failure("MEDIA_UNSUPPORTED", "这个 DASH 表示既没有分片时长也没有时间轴")
        }
        if (segments.isEmpty()) throw Failure("MEDIA_UNSUPPORTED", "这个 DASH 表示没有分片")
        return Track(kind, mimeType, codecs, bandwidth, init, segments, timescale, durationTicks)
    }

    private fun segmentListTrack(
        kind: String,
        mimeType: String,
        codecs: String,
        bandwidth: Long,
        base: String,
        list: Element,
    ): Track {
        val timescale = list.getAttribute("timescale").toLongOrNull()?.takeIf { it > 0 } ?: 1L
        val durationTicks = list.getAttribute("duration").toLongOrNull()
        val init = firstChild(list, "Initialization")?.getAttribute("sourceURL")
            ?.takeIf { it.isNotBlank() }
            ?.let { resolve(base, it) }
        val segments = children(list, "SegmentURL").mapNotNull { entry ->
            val media = entry.getAttribute("media")
            if (media.isBlank()) return@mapNotNull null
            Segment(resolve(base, media), durationTicks?.div(timescale.toDouble()) ?: 0.0)
        }
        if (segments.isEmpty()) throw Failure("MEDIA_UNSUPPORTED", "这个 DASH 表示没有分片")
        return Track(kind, mimeType, codecs, bandwidth, init, segments, timescale, durationTicks)
    }

    /** 展开 `$RepresentationID$`、`$Bandwidth$`、`$Number%05d$`、`$Time$` 与 `$$`。 */
    private fun expand(pattern: String, representationId: String, bandwidth: Long, number: Long?, time: Long?): String {
        val replaced = PLACEHOLDER.replace(pattern) { match ->
            val width = match.groupValues[3].toIntOrNull() ?: 0
            when (match.groupValues[1]) {
                "RepresentationID" -> representationId
                "Bandwidth" -> bandwidth.toString()
                "Number" -> number?.let { format(it, width) } ?: match.value
                "Time" -> time?.let { format(it, width) } ?: match.value
                else -> match.value
            }
        }
        return replaced.replace("$$", "$")
    }

    private fun format(value: Long, width: Int): String =
        if (width > 0) value.toString().padStart(width, '0') else value.toString()

    private fun parseDuration(raw: String): Double? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        return runCatching { Duration.parse(text).toMillis() / 1000.0 }.getOrNull()
    }

    private fun parseInstant(raw: String): Long? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        return DeviceLocalTime.parse(text)?.toEpochMilli()
    }

    private fun children(node: Element, name: String): List<Element> {
        val result = ArrayList<Element>()
        val nodes = node.childNodes
        for (index in 0 until nodes.length) {
            val child = nodes.item(index)
            if (child is Element && child.tagName == name) result.add(child)
        }
        return result
    }

    private fun firstChild(node: Element, name: String): Element? {
        val nodes = node.childNodes
        for (index in 0 until nodes.length) {
            val child = nodes.item(index)
            if (child is Element && child.tagName == name) return child
        }
        return null
    }

    private fun childText(node: Element, name: String): String =
        firstChild(node, name)?.textContent?.trim().orEmpty()

    private fun resolve(baseUrl: String, reference: String): String {
        val ref = reference.trim()
        if (ref.isEmpty()) return baseUrl
        val resolved = runCatching { URI(baseUrl).resolve(URI(ref)).toString() }.getOrNull()
            ?: throw Failure("MEDIA_UNSUPPORTED", "DASH 清单里的地址无法解析")
        if (!resolved.startsWith("http://", ignoreCase = true) &&
            !resolved.startsWith("https://", ignoreCase = true)
        ) {
            throw Failure("MEDIA_UNSUPPORTED", "DASH 清单引用了非 http(s) 地址")
        }
        return resolved
    }

    private val PLACEHOLDER = Regex("""\$([A-Za-z]+)(%0(\d+)d)?\$""")

    /** 直播清单没写 timeShiftBufferDepth 时，只取最近这一段窗口。 */
    private const val DYNAMIC_WINDOW_SECONDS = 30.0
}
