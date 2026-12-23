package io.github.mangi.eta.agent.browser

import io.github.mangi.eta.core.DiagnosticFileLog
import java.io.File

/**
 * 把 DASH 分开的视频轨与音频轨合并成一个普通 mp4。
 *
 * 解封装和封装都由本模块完成：平台旧的 `MediaExtractor` 对部分 fMP4 初始化段
 * 会读出 0 轨，`MediaMuxer` 又不接受 B 帧重排后的 PTS（按到达顺序当 DTS 会得到
 * pts<dts）。只重封装不重编码，样本与编解码器参数原样搬运。
 */
internal object Mp4Remux {

    fun merge(video: File, audio: File, output: File): Boolean {
        return try {
            val videoSource = FragMp4Source.read(video)
            val audioSource = FragMp4Source.read(audio)
            val videoTrack = videoSource.tracks.firstOrNull { it.handler == HANDLER_VIDEO }
            val audioTrack = audioSource.tracks.firstOrNull { it.handler == HANDLER_AUDIO }
            if (videoTrack == null || audioTrack == null) {
                DiagnosticFileLog.append(
                    "Mp4Remux 未找到轨道 video=${videoTrack != null} audio=${audioTrack != null} " +
                        "video=${videoSource.tracks.map { it.handler }} " +
                        "audio=${audioSource.tracks.map { it.handler }}",
                    level = "W",
                )
                return false
            }
            val videoSamples = videoSource.samples(videoTrack.id)
            val audioSamples = audioSource.samples(audioTrack.id)
            if (videoSamples.isEmpty() || audioSamples.isEmpty()) {
                DiagnosticFileLog.append(
                    "Mp4Remux 样本为空 video=${videoSamples.size} audio=${audioSamples.size}",
                    level = "W",
                )
                return false
            }
            Mp4FileWriter.write(
                output,
                TrackInput(video, videoTrack, videoSamples),
                TrackInput(audio, audioTrack, audioSamples),
            )
            DiagnosticFileLog.append(
                "Mp4Remux 重封装 video=${videoSamples.size}/${videoTrack.timescale} " +
                    "audio=${audioSamples.size}/${audioTrack.timescale} out=${output.length()}",
            )
            true
        } catch (failure: Throwable) {
            // 解析或写出失败时不让异常离开：调用方据此改走分轨保存。
            DiagnosticFileLog.append(
                "Mp4Remux 合并失败 video=${video.length()} audio=${audio.length()}",
                failure,
                level = "W",
            )
            runCatching { output.delete() }
            false
        }
    }

    private const val HANDLER_VIDEO = "vide"
    private const val HANDLER_AUDIO = "soun"
}
