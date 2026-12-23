package io.github.mangi.eta.data.repository

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import java.io.File
import java.io.FileOutputStream
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 聊天背景图：把用户挑的图片复制进应用私有目录，之后只读本地文件。
 *
 * 不持有相册 URI 的持久授权：照片选择器给的是临时读权限，进程重启后可能失效，
 * 复制落盘才是稳定来源；同时按长边上限缩放，避免每次进聊天页都解码原图。
 */
object ChatBackgroundRepository {
    private const val DIR_NAME = "appearance"
    private const val FILE_PREFIX = "chat-background-"
    private const val MAX_DIMENSION = 1600
    private const val JPEG_QUALITY = 88

    suspend fun importImage(context: Context, uri: Uri): String? = withContext(Dispatchers.IO) {
        runCatching {
            val decoderSource = ImageDecoder.createSource(context.contentResolver, uri)
            val decoded = ImageDecoder.decodeBitmap(decoderSource) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val (width, height) = targetSize(info.size.width, info.size.height, MAX_DIMENSION)
                if (width != info.size.width || height != info.size.height) {
                    decoder.setTargetSize(width, height)
                }
            }
            val dir = File(context.filesDir, DIR_NAME).apply { mkdirs() }
            val target = File(dir, "$FILE_PREFIX${System.currentTimeMillis()}.jpg")
            FileOutputStream(target).use { output ->
                decoded.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, output)
            }
            decoded.recycle()
            dir.listFiles()?.forEach { file -> if (file != target) file.delete() }
            target.absolutePath
        }.getOrNull()
    }

    fun clear(context: Context) {
        runCatching { File(context.filesDir, DIR_NAME).listFiles()?.forEach(File::delete) }
    }

    internal fun targetSize(width: Int, height: Int, maxDimension: Int): Pair<Int, Int> {
        if (width <= 0 || height <= 0) return 1 to 1
        val longest = maxOf(width, height)
        if (longest <= maxDimension) return width to height
        val ratio = maxDimension.toFloat() / longest
        return (width * ratio).roundToInt().coerceAtLeast(1) to
            (height * ratio).roundToInt().coerceAtLeast(1)
    }
}
