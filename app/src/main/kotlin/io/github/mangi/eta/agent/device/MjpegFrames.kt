package io.github.mangi.eta.agent.device

import java.io.IOException
import okio.BufferedSource

/** multipart/x-mixed-replace 帧读取：按 Content-Length 取整帧，不做缓冲拼接。 */
internal object MjpegFrames {
    class Frame(val bytes: ByteArray, val headers: Map<String, String>)

    private const val MAX_FRAME_BYTES = 8L * 1024 * 1024

    fun readFrame(
        source: BufferedSource,
        boundary: String,
        maxBytes: Long = MAX_FRAME_BYTES,
    ): Frame? {
        if (boundary.isBlank()) throw IOException("MJPEG 边界为空")
        var line = source.readUtf8Line() ?: return null
        while (!line.startsWith("--$boundary")) {
            line = source.readUtf8Line() ?: return null
        }
        val headers = LinkedHashMap<String, String>()
        while (true) {
            val headerLine = source.readUtf8Line() ?: return null
            if (headerLine.isEmpty()) break
            val colon = headerLine.indexOf(':')
            if (colon > 0) {
                headers[headerLine.substring(0, colon).trim().lowercase()] =
                    headerLine.substring(colon + 1).trim()
            }
        }
        val length = headers["content-length"]?.toLongOrNull()
            ?: throw IOException("MJPEG 帧缺少 Content-Length")
        if (length <= 0 || length > maxBytes) throw IOException("MJPEG 帧大小异常：$length")
        val bytes = source.readByteArray(length)
        source.readUtf8Line()
        return Frame(bytes, headers)
    }
}
