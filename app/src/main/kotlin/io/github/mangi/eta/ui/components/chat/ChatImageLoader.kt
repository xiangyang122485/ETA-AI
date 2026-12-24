package io.github.mangi.eta.ui.components.chat

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import android.util.LruCache
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import io.github.mangi.eta.agent.media.RemoteMediaCache
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val chatImageBitmapCache = object : LruCache<String, ImageBitmap>(64 * 1024 * 1024) {
    override fun sizeOf(key: String, value: ImageBitmap): Int =
        (value.width * value.height * 4).coerceAtLeast(1)
}

/** 聊天气泡与查看器的显示上限；再大的图在手机屏上也没有额外信息量。 */
private const val MAX_DECODE_DIMENSION = 2_048

internal sealed interface ChatImageLoadState {
    data object Loading : ChatImageLoadState
    data class Ready(val bitmap: ImageBitmap) : ChatImageLoadState
    data object Failed : ChatImageLoadState
}

@Composable
internal fun rememberDataUrlBitmap(dataUrl: String): ImageBitmap? =
    rememberChatImageBitmap(source = dataUrl, maxDimensionPx = 1600)

/**
 * 统一聊天图片解码器：
 * - `data:image/...;base64,...` 同步命中/写入 LRU 缓存，保持现有用户预览图零首帧闪烁；
 * - 本地原图文件与远程 http(s) 图片在 IO 线程按 [maxDimensionPx] 采样解码，避免主线程卡顿与 OOM。
 * - 远程图片可通过 [referer] 携带图源要求的防盗链头，并复用 [RemoteMediaCache] 的磁盘缓存。
 */
@Composable
internal fun rememberChatImageBitmap(
    source: String,
    maxDimensionPx: Int = 1600,
    referer: String? = null,
    retryKey: Int = 0,
): ImageBitmap? =
    (rememberChatImageLoadState(source, referer, maxDimensionPx, retryKey) as? ChatImageLoadState.Ready)?.bitmap

@Composable
internal fun rememberChatImageLoadState(
    source: String,
    referer: String? = null,
    maxDimensionPx: Int = 1600,
    retryKey: Int = 0,
): ChatImageLoadState {
    val context = LocalContext.current.applicationContext
    val cacheKey = remember(source, maxDimensionPx) { "$maxDimensionPx|$source" }
    val initial = remember(cacheKey) {
        chatImageBitmapCache.get(cacheKey)?.let { ChatImageLoadState.Ready(it) }
            ?: if (source.startsWith("data:", ignoreCase = true)) {
                decodeDataUrlBitmap(source)?.let { bitmap ->
                    chatImageBitmapCache.put(cacheKey, bitmap)
                    ChatImageLoadState.Ready(bitmap)
                } ?: ChatImageLoadState.Failed
            } else {
                ChatImageLoadState.Loading
            }
    }
    var state by remember(cacheKey, retryKey) { mutableStateOf(initial) }
    LaunchedEffect(cacheKey, retryKey) {
        if (state is ChatImageLoadState.Ready || source.isBlank()) return@LaunchedEffect
        if (source.startsWith("data:", ignoreCase = true)) {
            state = if (initial is ChatImageLoadState.Ready) initial else ChatImageLoadState.Failed
            return@LaunchedEffect
        }
        state = ChatImageLoadState.Loading
        val decoded = withContext(Dispatchers.IO) {
            loadDecodedChatBitmap(context, source.trim(), referer, maxDimensionPx)
        }
        if (decoded != null) {
            chatImageBitmapCache.put(cacheKey, decoded)
            state = ChatImageLoadState.Ready(decoded)
        } else {
            state = ChatImageLoadState.Failed
        }
    }
    return state
}

internal fun decodeDataUrlBitmap(dataUrl: String): ImageBitmap? {
    val base64 = dataUrl.substringAfter("base64,", "")
    if (base64.isBlank()) return null
    return runCatching {
        val bytes = Base64.decode(base64, Base64.NO_WRAP)
        decodeChatImageBytes(bytes, MAX_DECODE_DIMENSION)
    }.getOrNull()
}

internal fun decodeChatImageBytes(bytes: ByteArray, maxDimensionPx: Int): ImageBitmap? {
    if (bytes.isEmpty()) return null
    return runCatching {
        // 先量尺寸再按 inSampleSize 采样：原图直接解码再缩，峰值内存是采样后的十几倍。
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val w = bounds.outWidth
        val h = bounds.outHeight
        if (w <= 0 || h <= 0) return null
        var sample = 1
        val limit = maxDimensionPx.coerceAtLeast(256)
        while ((w / sample) > limit || (h / sample) > limit) {
            sample *= 2
        }
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)?.asImageBitmap()
    }.getOrNull()
}

internal fun decodeLocalFileBitmap(source: String, maxDimensionPx: Int): ImageBitmap? {
    val file = File(source.removePrefix("file://").trim())
    if (!file.isFile) return null
    return runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        val w = bounds.outWidth
        val h = bounds.outHeight
        if (w <= 0 || h <= 0) return null
        var sample = 1
        val limit = maxDimensionPx.coerceAtLeast(256)
        while ((w / sample) > limit || (h / sample) > limit) {
            sample *= 2
        }
        BitmapFactory.decodeFile(
            file.absolutePath,
            BitmapFactory.Options().apply { inSampleSize = sample },
        )?.asImageBitmap()
    }.getOrNull()
}

private fun loadDecodedChatBitmap(
    context: Context,
    source: String,
    referer: String?,
    maxDimensionPx: Int,
): ImageBitmap? {
    if (source.startsWith("http://", ignoreCase = true) || source.startsWith("https://", ignoreCase = true)) {
        val bytes = RemoteMediaCache.fetchImageBytes(context, source, referer) ?: return null
        return decodeChatImageBytes(bytes, maxDimensionPx)
    }
    if (source.startsWith("content://", ignoreCase = true)) {
        return runCatching {
            val uri = Uri.parse(source)
            val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return null
            decodeChatImageBytes(bytes, maxDimensionPx)
        }.getOrNull()
    }
    return decodeLocalFileBitmap(source, maxDimensionPx)
}