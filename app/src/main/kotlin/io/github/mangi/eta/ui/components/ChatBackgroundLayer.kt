package io.github.mangi.eta.ui.components

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.layout.ContentScale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 聊天页背景层：自定义图片 + 主题色蒙层。
 *
 * 蒙层不是装饰：助手消息没有气泡底色，纯图片背景会直接压在正文上，
 * 这里按主题明暗压到固定不透明度，保证正文对比度不随图片内容变化。
 */
@Composable
internal fun ChatBackgroundLayer(
    path: String?,
    modifier: Modifier = Modifier,
) {
    if (path.isNullOrBlank()) return
    var image by remember(path) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(path) {
        image = withContext(Dispatchers.IO) { ChatBackgroundImageCache.get(path) }
    }
    val loaded = image ?: return
    val background = MiuixTheme.colorScheme.background
    val scrimAlpha = if (background.luminance() < 0.5f) 0.74f else 0.66f
    Box(modifier.fillMaxSize()) {
        Image(
            painter = BitmapPainter(loaded),
            contentDescription = null,
            contentScale = ContentScale.Crop,
            alignment = Alignment.Center,
            modifier = Modifier.fillMaxSize(),
        )
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(background.copy(alpha = scrimAlpha)),
        )
    }
}

internal object ChatBackgroundImageCache {
    private var cachedPath: String? = null
    private var cachedImage: ImageBitmap? = null

    @Synchronized
    fun get(path: String): ImageBitmap? {
        cachedImage?.let { if (cachedPath == path) return it }
        val bitmap = runCatching { BitmapFactory.decodeFile(path) }.getOrNull() ?: return null
        return bitmap.asImageBitmap().also {
            cachedPath = path
            cachedImage = it
        }
    }
}
