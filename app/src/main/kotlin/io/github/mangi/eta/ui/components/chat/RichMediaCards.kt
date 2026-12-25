package io.github.mangi.eta.ui.components.chat

import android.media.MediaPlayer
import android.media.PlaybackParams
import android.net.Uri
import android.widget.VideoView
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BrokenImage
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Fullscreen
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.zIndex
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.media.RemoteMediaCache
import io.github.mangi.eta.ui.components.LocalChatImagePreviewer
import kotlinx.coroutines.delay
import java.io.File
import kotlin.math.abs
import org.json.JSONArray
import org.json.JSONObject
import top.yukonga.miuix.kmp.basic.CircularProgressIndicator
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.squircle.squircleBorder
import top.yukonga.miuix.kmp.squircle.squircleSurface
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.glass.VolumeOff
import top.yukonga.miuix.kmp.icon.glass.VolumeUp
import top.yukonga.miuix.kmp.theme.MiuixTheme

// ── 协议解析 ────────────────────────────────────────────────────────────

internal data class RichGalleryItem(
    val url: String,
    val fallbackUrl: String?,
    val referer: String?,
    val title: String?,
    val author: String?,
    val meta: String?,
    val caption: String?,
)

internal data class RichGallerySpec(
    val title: String?,
    val subtitle: String?,
    val badge: String?,
    val layout: String,
    val items: List<RichGalleryItem>,
)

internal data class RichVideoSpec(
    val url: String,
    val title: String?,
    val subtitle: String?,
    val poster: String?,
    val durationSeconds: Int?,
)

private fun JSONObject.firstNonBlank(vararg keys: String): String? {
    for (key in keys) {
        val value = optString(key).trim()
        if (value.isNotEmpty()) return value
    }
    return null
}

internal fun parseEtaGallery(raw: String): RichGallerySpec? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null
    val root = runCatching {
        if (trimmed.startsWith("[")) JSONArray(trimmed) else JSONObject(trimmed)
    }.getOrNull() ?: return null
    val obj = root as? JSONObject
    val array = when (root) {
        is JSONArray -> root
        is JSONObject -> root.optJSONArray("items") ?: root.optJSONArray("images") ?: root.optJSONArray("results")
        else -> null
    } ?: return null
    val items = mutableListOf<RichGalleryItem>()
    for (i in 0 until array.length()) {
        val node = array.opt(i)
        val item = when (node) {
            is String -> node.trim().takeIf(RemoteMediaCache::isAllowedMediaSource)?.let {
                RichGalleryItem(it, null, null, null, null, null, null)
            }
            is JSONObject -> {
                val url = node.firstNonBlank("url", "image", "src", "image_url").orEmpty()
                if (url.isNotEmpty() && RemoteMediaCache.isAllowedMediaSource(url)) {
                    val fallback = node.firstNonBlank("fallback_url", "fallbackUrl", "thumb", "thumbnail")
                        ?.takeIf(RemoteMediaCache::isAllowedMediaSource)
                    val referer = node.firstNonBlank("referer", "referrer")
                    RichGalleryItem(
                        url = url,
                        fallbackUrl = fallback?.takeIf { it != url },
                        referer = referer,
                        title = node.firstNonBlank("title", "name"),
                        author = node.firstNonBlank("author", "artist", "creator"),
                        meta = node.firstNonBlank("meta", "info"),
                        caption = node.firstNonBlank("caption", "description", "desc"),
                    )
                } else {
                    null
                }
            }
            else -> null
        }
        if (item != null) items += item
    }
    if (items.isEmpty()) return null
    val layoutRaw = obj?.optString("layout")?.trim()?.lowercase().orEmpty()
    val layout = when {
        items.size == 1 -> "single"
        layoutRaw in setOf("stack", "fan", "stacked", "carousel") -> "stack"
        else -> "grid"
    }
    return RichGallerySpec(
        title = obj?.firstNonBlank("title", "name"),
        subtitle = obj?.firstNonBlank("subtitle", "description", "desc"),
        badge = obj?.firstNonBlank("badge", "tag", "label"),
        layout = layout,
        items = items,
    )
}

internal fun parseEtaVideo(raw: String): RichVideoSpec? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null
    val obj = runCatching { JSONObject(trimmed) }.getOrNull() ?: return null
    val url = obj.firstNonBlank("url", "video_url", "videoUrl", "src") ?: return null
    if (!RemoteMediaCache.isAllowedMediaSource(url)) return null
    val poster = obj.firstNonBlank("poster", "cover", "thumbnail", "thumb")
        ?.takeIf(RemoteMediaCache::isAllowedMediaSource)
    val duration = when {
        obj.has("duration") -> obj.optInt("duration", 0).takeIf { it > 0 }
            ?: obj.optString("duration").trim().toIntOrNull()?.takeIf { it > 0 }
        else -> null
    }
    return RichVideoSpec(
        url = url,
        title = obj.firstNonBlank("title", "name"),
        subtitle = obj.firstNonBlank("subtitle", "description", "desc"),
        poster = poster,
        durationSeconds = duration,
    )
}

// ── 独立 Markdown 图片卡片 ──────────────────────────────────────────────

@Composable
internal fun RichMarkdownImageCard(
    source: String,
    alt: String,
    modifier: Modifier = Modifier,
) {
    val previewer = LocalChatImagePreviewer.current
    var retryKey by remember(source) { mutableIntStateOf(0) }
    val state = rememberChatImageLoadState(source, maxDimensionPx = 1600, retryKey = retryKey)
    var bounds by remember(source) { mutableStateOf(Rect.Zero) }
    val ratio = when (state) {
        is ChatImageLoadState.Ready -> {
            val bmp = state.bitmap
            (bmp.width.toFloat() / bmp.height.coerceAtLeast(1)).coerceIn(0.58f, 2.1f)
        }
        else -> 4f / 3f
    }
    val shape = RoundedCornerShape(16.dp)
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Box(
            modifier = Modifier
                .widthIn(max = 280.dp)
                .fillMaxWidth(0.86f)
                .aspectRatio(ratio)
                .onGloballyPositioned { coords -> if (coords.isAttached) bounds = coords.boundsInWindow() }
                .clip(shape)
                .background(MiuixTheme.colorScheme.surfaceContainerHigh)
                .then(
                    if (state is ChatImageLoadState.Ready && previewer != null) {
                        Modifier.clickable {
                            previewer.open(
                                images = listOf(source),
                                initialIndex = 0,
                                groupKey = "md-image-$source-${alt.hashCode()}",
                                sourceBoundsProvider = { bounds },
                                sourceCornerRadius = 16.dp,
                                captions = listOf(alt.takeIf { it.isNotBlank() }),
                            )
                        }
                    } else if (state is ChatImageLoadState.Failed) {
                        Modifier.clickable { retryKey += 1 }
                    } else {
                        Modifier
                    },
                ),
            contentAlignment = Alignment.Center,
        ) {
            when (state) {
                is ChatImageLoadState.Ready -> Image(
                    bitmap = state.bitmap,
                    contentDescription = stringResource(R.string.rich_media_image_description),
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.matchParentSize(),
                )
                is ChatImageLoadState.Loading -> Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CircularProgressIndicator(size = 22.dp)
                    Text(
                        text = stringResource(R.string.rich_media_image_loading),
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
                is ChatImageLoadState.Failed -> Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.padding(18.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.BrokenImage,
                        contentDescription = null,
                        tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        modifier = Modifier.size(26.dp),
                    )
                    Text(
                        text = stringResource(R.string.rich_media_image_failed),
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                    Text(
                        text = stringResource(R.string.rich_media_tap_retry),
                        style = MiuixTheme.textStyles.footnote2,
                        color = MiuixTheme.colorScheme.primary,
                    )
                }
            }
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .squircleBorder(0.6.dp, MiuixTheme.colorScheme.outline.copy(alpha = 0.4f), 16.dp),
            )
        }
        if (alt.isNotBlank()) {
            Text(
                text = alt,
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = 2.dp),
            )
        }
    }
}

// ── eta-gallery 图集 ────────────────────────────────────────────────────

@Composable
internal fun EtaGalleryCodeBlock(raw: String, modifier: Modifier = Modifier) {
    val spec = remember(raw) { parseEtaGallery(raw) } ?: return
    val previewer = LocalChatImagePreviewer.current
    val itemBounds = remember(spec) { HashMap<Int, Rect>() }
    val urls = spec.items.map { it.url }
    val referers = spec.items.map { it.referer }
    val captions = spec.items.map { item ->
        listOfNotNull(item.title, item.author?.let { "@$it" }, item.caption).joinToString(" · ").takeIf { it.isNotBlank() }
    }
    val groupKey = remember(spec) { "gallery-${spec.hashCode()}" }
    fun openViewer(index: Int, cornerRadius: androidx.compose.ui.unit.Dp = 12.dp) {
        previewer?.open(
            images = urls,
            initialIndex = index,
            groupKey = groupKey,
            sourceBoundsProvider = { itemBounds[it] },
            sourceCornerRadius = cornerRadius,
            referers = referers,
            captions = captions,
        )
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .squircleSurface(color = MiuixTheme.colorScheme.surfaceContainer, cornerRadius = 16.dp)
            .squircleBorder(0.6.dp, MiuixTheme.colorScheme.outline.copy(alpha = 0.35f), 16.dp)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (spec.title != null || spec.subtitle != null || spec.badge != null) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (spec.badge != null) {
                    Text(
                        text = spec.badge,
                        style = MiuixTheme.textStyles.footnote2.copy(fontWeight = FontWeight.SemiBold),
                        color = MiuixTheme.colorScheme.primary,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(MiuixTheme.colorScheme.primary.copy(alpha = 0.12f))
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                }
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    if (spec.title != null) {
                        Text(
                            text = spec.title,
                            style = MiuixTheme.textStyles.body1.copy(fontWeight = FontWeight.SemiBold),
                            color = MiuixTheme.colorScheme.onSurface,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (spec.subtitle != null) {
                        Text(
                            text = spec.subtitle,
                            style = MiuixTheme.textStyles.footnote1,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Text(
                    text = stringResource(R.string.rich_media_gallery_count, spec.items.size),
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
        }

        when (spec.layout) {
            "single" -> {
                val item = spec.items.first()
                GalleryGridCell(
                    item = item,
                    index = 0,
                    aspectRatio = 4f / 3f,
                    showMeta = true,
                    modifier = Modifier.fillMaxWidth(),
                    onBounds = { itemBounds[0] = it },
                    onClick = { openViewer(0, 14.dp) },
                )
            }
            "stack" -> {
                val visible = spec.items.take(5)
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(232.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    val center = (visible.size - 1) / 2f
                    visible.forEachIndexed { index, item ->
                        val delta = index - center
                        var cardBounds by remember(item.url) { mutableStateOf(Rect.Zero) }
                        Box(
                            modifier = Modifier
                                .width(132.dp)
                                .height(188.dp)
                                .zIndex(10f - abs(delta))
                                .graphicsLayer {
                                    translationX = delta * 34.dp.toPx()
                                    translationY = abs(delta) * 7.dp.toPx()
                                    rotationZ = delta * 3.4f
                                    val scale = 1f - abs(delta) * 0.035f
                                    scaleX = scale
                                    scaleY = scale
                                }
                                .onGloballyPositioned { coords ->
                                    if (coords.isAttached) {
                                        cardBounds = coords.boundsInWindow()
                                        itemBounds[index] = cardBounds
                                    }
                                }
                                .clip(RoundedCornerShape(14.dp))
                                .background(MiuixTheme.colorScheme.surfaceContainerHigh)
                                .clickable {
                                    if (previewer == null) return@clickable
                                    openViewer(index, 14.dp)
                                },
                        ) {
                            GalleryCellContent(item = item, showMeta = false)
                            if (index == visible.lastIndex && spec.items.size > visible.size) {
                                Text(
                                    text = "+${spec.items.size - visible.size}",
                                    style = MiuixTheme.textStyles.footnote1.copy(fontWeight = FontWeight.SemiBold),
                                    color = Color.White,
                                    modifier = Modifier
                                        .align(Alignment.TopEnd)
                                        .padding(8.dp)
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(Color.Black.copy(alpha = 0.55f))
                                        .padding(horizontal = 7.dp, vertical = 3.dp),
                                )
                            }
                        }
                    }
                }
                Text(
                    text = stringResource(R.string.rich_media_gallery_stack_hint),
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.padding(start = 2.dp),
                )
            }
            else -> {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    spec.items.chunked(2).forEachIndexed { rowIndex, row ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            row.forEachIndexed { columnIndex, item ->
                                val index = rowIndex * 2 + columnIndex
                                GalleryGridCell(
                                    item = item,
                                    index = index,
                                    aspectRatio = if (row.size == 1) 16f / 10f else 1f,
                                    showMeta = true,
                                    modifier = Modifier.weight(1f),
                                    onBounds = { itemBounds[index] = it },
                                    onClick = { openViewer(index) },
                                )
                            }
                            if (row.size == 1) Spacer(Modifier.weight(1f))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun GalleryGridCell(
    item: RichGalleryItem,
    index: Int,
    aspectRatio: Float,
    showMeta: Boolean,
    modifier: Modifier = Modifier,
    onBounds: (Rect) -> Unit,
    onClick: () -> Unit,
) {
    var useFallback by remember(item.url) { mutableStateOf(false) }
    var retryKey by remember(item.url) { mutableIntStateOf(0) }
    val activeUrl: String = if (useFallback && item.fallbackUrl != null) item.fallbackUrl ?: item.url else item.url
    val state = rememberChatImageLoadState(activeUrl, item.referer, maxDimensionPx = 1400, retryKey = retryKey)
    LaunchedEffect(state) {
        if (state is ChatImageLoadState.Failed && !useFallback && item.fallbackUrl != null) {
            useFallback = true
        }
    }
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(aspectRatio)
                .onGloballyPositioned { coords -> if (coords.isAttached) onBounds(coords.boundsInWindow()) }
                .clip(RoundedCornerShape(12.dp))
                .background(MiuixTheme.colorScheme.surfaceContainerHigh)
                .clickable {
                    if (state is ChatImageLoadState.Failed && item.fallbackUrl == null) retryKey += 1
                    else onClick()
                },
            contentAlignment = Alignment.Center,
        ) {
            GalleryCellContent(item = item, showMeta = false, stateOverride = state, activeUrl = activeUrl)
            if (showMeta) {
                val overlay = listOfNotNull(item.title, item.author?.let { "@$it" }, item.meta)
                    .joinToString(" · ")
                    .takeIf { it.isNotBlank() }
                if (overlay != null) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomStart)
                            .fillMaxWidth()
                            .background(
                                Brush.verticalGradient(
                                    listOf(Color.Transparent, Color.Black.copy(alpha = 0.62f)),
                                ),
                            )
                            .padding(horizontal = 8.dp, vertical = 7.dp),
                    ) {
                        Text(
                            text = overlay,
                            style = MiuixTheme.textStyles.footnote2,
                            color = Color.White,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
        if (showMeta && !item.caption.isNullOrBlank()) {
            Text(
                text = item.caption!!,
                style = MiuixTheme.textStyles.footnote2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 2.dp),
            )
        }
    }
}

@Composable
private fun BoxScope.GalleryCellContent(
    item: RichGalleryItem,
    showMeta: Boolean,
    stateOverride: ChatImageLoadState? = null,
    activeUrl: String? = null,
) {
    val source = activeUrl ?: item.url
    val state = stateOverride ?: rememberChatImageLoadState(source, item.referer, maxDimensionPx = 1400)
    when (state) {
        is ChatImageLoadState.Ready -> Image(
            bitmap = state.bitmap,
            contentDescription = item.title ?: stringResource(R.string.rich_media_image_description),
            contentScale = ContentScale.Crop,
            modifier = Modifier.matchParentSize(),
        )
        is ChatImageLoadState.Loading -> CircularProgressIndicator(size = 20.dp)
        is ChatImageLoadState.Failed -> Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp),
            modifier = Modifier.padding(8.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.BrokenImage,
                contentDescription = null,
                tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                modifier = Modifier.size(22.dp),
            )
            Text(
                text = stringResource(R.string.rich_media_image_failed),
                style = MiuixTheme.textStyles.footnote2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                maxLines = 1,
            )
        }
    }
    if (showMeta && item.title != null) {
        Text(
            text = item.title,
            style = MiuixTheme.textStyles.footnote1,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            maxLines = 1,
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(6.dp),
        )
    }
}

// ── eta-video 视频卡片 ──────────────────────────────────────────────────

@Composable
internal fun EtaVideoCodeBlock(raw: String, modifier: Modifier = Modifier) {
    val spec = remember(raw) { parseEtaVideo(raw) } ?: return
    RichVideoCard(
        source = spec.url,
        title = spec.title,
        subtitle = spec.subtitle,
        poster = spec.poster,
        durationSeconds = spec.durationSeconds,
        modifier = modifier,
    )
}

@Composable
internal fun RichVideoCard(
    source: String,
    title: String?,
    subtitle: String?,
    poster: String?,
    durationSeconds: Int?,
    modifier: Modifier = Modifier,
    autoPlayInline: Boolean = false,
) {
    var inlinePlaying by remember(source) { mutableStateOf(autoPlayInline) }
    var fullscreen by remember(source) { mutableStateOf(false) }
    val posterState = rememberChatImageLoadState(
        source = poster ?: "",
        maxDimensionPx = 1280,
    )
    val durationLabel = durationSeconds?.takeIf { it > 0 }?.let { formatVideoDuration(it) }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .squircleSurface(color = MiuixTheme.colorScheme.surfaceContainer, cornerRadius = 16.dp)
            .squircleBorder(0.6.dp, MiuixTheme.colorScheme.outline.copy(alpha = 0.35f), 16.dp)
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (title != null || subtitle != null) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp), modifier = Modifier.padding(horizontal = 2.dp)) {
                if (title != null) {
                    Text(
                        text = title,
                        style = MiuixTheme.textStyles.body1.copy(fontWeight = FontWeight.SemiBold),
                        color = MiuixTheme.colorScheme.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (subtitle != null) {
                    Text(
                        text = subtitle,
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(16f / 9f)
                .clip(RoundedCornerShape(12.dp))
                .background(Color.Black),
            contentAlignment = Alignment.Center,
        ) {
            if (inlinePlaying) {
                RichVideoPlayer(
                    source = source,
                    autoPlay = true,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                when (posterState) {
                    is ChatImageLoadState.Ready -> Image(
                        bitmap = posterState.bitmap,
                        contentDescription = title ?: stringResource(R.string.rich_media_video_description),
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.matchParentSize(),
                    )
                    else -> Box(
                        modifier = Modifier
                            .matchParentSize()
                            .background(
                                Brush.linearGradient(
                                    listOf(Color(0xFF2A2F3A), Color(0xFF0E1117)),
                                ),
                            ),
                    )
                }
                Box(
                    modifier = Modifier
                        .matchParentSize()
                        .background(
                            Brush.verticalGradient(
                                listOf(Color.Black.copy(alpha = 0.12f), Color.Black.copy(alpha = 0.42f)),
                            ),
                        ),
                )
                Box(
                    modifier = Modifier
                        .size(56.dp)
                        .clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.48f))
                        .clickable { inlinePlaying = true }
                        .semantics { contentDescription = "play" },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.PlayArrow,
                        contentDescription = stringResource(R.string.rich_media_video_play),
                        tint = Color.White,
                        modifier = Modifier.size(34.dp),
                    )
                }
                if (durationLabel != null) {
                    Text(
                        text = durationLabel,
                        style = MiuixTheme.textStyles.footnote2.copy(fontWeight = FontWeight.Medium),
                        color = Color.White,
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(8.dp)
                            .clip(RoundedCornerShape(6.dp))
                            .background(Color.Black.copy(alpha = 0.58f))
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                }
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (!inlinePlaying) {
                VideoActionPill(
                    icon = Icons.Rounded.PlayArrow,
                    label = stringResource(R.string.rich_media_video_play_inline),
                    onClick = { inlinePlaying = true },
                )
            }
            VideoActionPill(
                icon = Icons.Rounded.Fullscreen,
                label = stringResource(R.string.rich_media_video_fullscreen),
                onClick = { fullscreen = true },
            )
        }
    }
    if (fullscreen) {
        FullscreenVideoDialog(
            source = source,
            title = title,
            subtitle = subtitle,
            onDismiss = { fullscreen = false },
        )
    }
}

@Composable
private fun VideoActionPill(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .background(MiuixTheme.colorScheme.surfaceContainerHigh)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            modifier = Modifier.size(16.dp),
        )
        Text(
            text = label,
            style = MiuixTheme.textStyles.footnote1,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
    }
}

@Composable
internal fun FullscreenVideoDialog(
    source: String,
    title: String?,
    subtitle: String?,
    onDismiss: () -> Unit,
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .navigationBarsPadding(),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(38.dp)
                            .clip(CircleShape)
                            .clickable(onClick = onDismiss),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = stringResource(R.string.action_close),
                            tint = Color.White,
                            modifier = Modifier.size(22.dp),
                        )
                    }
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                        if (title != null) {
                            Text(
                                text = title,
                                style = MiuixTheme.textStyles.body1.copy(fontWeight = FontWeight.SemiBold),
                                color = Color.White,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (subtitle != null) {
                            Text(
                                text = subtitle,
                                style = MiuixTheme.textStyles.footnote2,
                                color = Color.White.copy(alpha = 0.7f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    contentAlignment = Alignment.Center,
                ) {
                    RichVideoPlayer(
                        source = source,
                        autoPlay = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .aspectRatio(16f / 9f),
                    )
                }
                Text(
                    text = stringResource(R.string.rich_media_video_fullscreen_hint),
                    style = MiuixTheme.textStyles.footnote2,
                    color = Color.White.copy(alpha = 0.55f),
                    modifier = Modifier
                        .align(Alignment.CenterHorizontally)
                        .padding(bottom = 14.dp),
                )
            }
        }
    }
}

@Composable
internal fun RichVideoPlayer(
    source: String,
    autoPlay: Boolean,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    var failed by remember(source) { mutableStateOf(false) }
    var videoView by remember(source) { mutableStateOf<VideoView?>(null) }
    var player by remember(source) { mutableStateOf<MediaPlayer?>(null) }
    var prepared by remember(source) { mutableStateOf(false) }
    var playing by remember(source) { mutableStateOf(autoPlay) }
    var completed by remember(source) { mutableStateOf(false) }
    var durationMs by remember(source) { mutableIntStateOf(0) }
    var positionMs by remember(source) { mutableIntStateOf(0) }
    var muted by remember(source) { mutableStateOf(false) }
    var controlsVisible by remember(source) { mutableStateOf(true) }
    var controlsEpoch by remember(source) { mutableIntStateOf(0) }
    var playbackSpeed by remember(source) { mutableStateOf(1f) }
    val autoPlayState = rememberUpdatedState(autoPlay)
    val mutedState = rememberUpdatedState(muted)

    fun touchControls() {
        controlsVisible = true
        controlsEpoch += 1
    }

    fun togglePlayback() {
        val view = videoView ?: return
        if (failed || !prepared) return
        if (view.isPlaying) {
            view.pause()
            playing = false
            touchControls()
        } else {
            if (completed || (durationMs > 0 && positionMs >= durationMs - 150)) {
                view.seekTo(0)
                positionMs = 0
                completed = false
            }
            view.start()
            playing = true
            touchControls()
        }
    }

    fun cyclePlaybackSpeed() {
        val mp = player ?: return
        val view = videoView ?: return
        if (failed || !prepared) return
        val next = nextVideoPlaybackSpeed(playbackSpeed)
        val wasPlaying = runCatching { view.isPlaying }.getOrDefault(false)
        val applied = runCatching {
            mp.setPlaybackParams(PlaybackParams().setSpeed(next).setPitch(1f))
        }.isSuccess
        if (!applied) return
        playbackSpeed = next
        // MediaPlayer 在暂停态设置倍速可能自行开始播放，这里恢复原状态再显示控制条。
        if (!wasPlaying) runCatching { view.pause() }
        touchControls()
    }

    LaunchedEffect(muted, player) {
        val level = if (muted) 0f else 1f
        runCatching { player?.setVolume(level, level) }
    }
    LaunchedEffect(videoView, source, prepared) {
        val view = videoView ?: return@LaunchedEffect
        if (!prepared) return@LaunchedEffect
        while (true) {
            if (view.tag == source) {
                val duration = runCatching { view.duration }.getOrDefault(durationMs)
                if (duration > 0 && duration != durationMs) durationMs = duration
                if (!completed && view.isPlaying) {
                    positionMs = runCatching { view.currentPosition }.getOrDefault(positionMs).coerceAtLeast(0)
                }
            }
            delay(250L)
        }
    }
    LaunchedEffect(controlsVisible, controlsEpoch, playing, prepared, completed) {
        if (controlsVisible && playing && prepared && !completed) {
            delay(3_000L)
            controlsVisible = false
        }
    }

    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        AndroidView(
            factory = { ctx ->
                VideoView(ctx).apply {
                    tag = source
                    setVideoURI(resolveVideoUri(source))
                    setOnPreparedListener { mp ->
                        player = mp
                        prepared = true
                        completed = false
                        durationMs = mp.duration.coerceAtLeast(0)
                        val level = if (mutedState.value) 0f else 1f
                        mp.setVolume(level, level)
                        if (autoPlayState.value) {
                            start()
                            playing = true
                        } else {
                            playing = false
                        }
                    }
                    setOnErrorListener { _, _, _ ->
                        failed = true
                        prepared = false
                        playing = false
                        true
                    }
                    setOnCompletionListener {
                        playing = false
                        completed = true
                        positionMs = durationMs.coerceAtLeast(0)
                        controlsVisible = true
                    }
                    requestFocus()
                }
            },
            update = { view ->
                if (videoView !== view) videoView = view
                if (view.tag != source) {
                    view.tag = source
                    failed = false
                    prepared = false
                    completed = false
                    positionMs = 0
                    durationMs = 0
                    view.setVideoURI(resolveVideoUri(source))
                }
            },
            onRelease = { view -> runCatching { view.stopPlayback() } },
            modifier = Modifier.fillMaxSize(),
        )
        if (failed) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.padding(16.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.BrokenImage,
                    contentDescription = null,
                    tint = Color.White.copy(alpha = 0.75f),
                    modifier = Modifier.size(26.dp),
                )
                Text(
                    text = stringResource(R.string.rich_media_video_failed),
                    style = MiuixTheme.textStyles.footnote1,
                    color = Color.White.copy(alpha = 0.8f),
                )
            }
        } else if (!prepared) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.42f)),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator(size = 22.dp)
            }
        } else {
            // 覆盖整块画面的点击层用于显隐控制条；控制按钮位于其上方并优先消费点击。
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                    ) {
                        if (controlsVisible) controlsVisible = false else touchControls()
                    },
            )
            if (controlsVisible) {
                Box(
                    modifier = Modifier
                        .matchParentSize()
                        .background(
                            Brush.verticalGradient(
                                listOf(
                                    Color.Black.copy(alpha = 0.18f),
                                    Color.Transparent,
                                    Color.Black.copy(alpha = 0.66f),
                                ),
                            ),
                        ),
                )
                Box(
                    modifier = Modifier
                        .size(52.dp)
                        .clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.45f))
                        .clickable { togglePlayback() },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = if (playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                        contentDescription = stringResource(
                            if (playing) R.string.rich_media_video_pause else R.string.rich_media_video_play,
                        ),
                        tint = Color.White,
                        modifier = Modifier.size(30.dp),
                    )
                }
                Row(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(32.dp)
                            .clip(CircleShape)
                            .clickable { togglePlayback() },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = if (playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                            contentDescription = stringResource(
                                if (playing) R.string.rich_media_video_pause else R.string.rich_media_video_play,
                            ),
                            tint = Color.White,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                    Text(
                        text = formatPlaybackTime(positionMs, durationMs),
                        style = MiuixTheme.textStyles.footnote2,
                        color = Color.White,
                        maxLines = 1,
                    )
                    val progress = if (durationMs > 0) {
                        (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
                    } else {
                        0f
                    }
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(28.dp)
                            .pointerInput(videoView, prepared, durationMs) {
                                awaitEachGesture {
                                    fun seekAt(x: Float) {
                                        val view = videoView ?: return
                                        if (!prepared || durationMs <= 0) return
                                        val fraction = seekFractionAt(x, size.width)
                                        val target = seekTargetMs(fraction, durationMs)
                                        positionMs = target
                                        completed = false
                                        view.seekTo(target)
                                    }
                                    val down = awaitFirstDown(requireUnconsumed = false)
                                    seekAt(down.position.x)
                                    down.consume()
                                    var active = true
                                    while (active) {
                                        val event = awaitPointerEvent()
                                        val change = event.changes.firstOrNull { it.id == down.id }
                                        if (change != null && change.pressed) {
                                            seekAt(change.position.x)
                                            change.consume()
                                        } else {
                                            active = false
                                        }
                                    }
                                }
                            },
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(3.dp)
                                .clip(RoundedCornerShape(1.5.dp))
                                .background(Color.White.copy(alpha = 0.32f)),
                        )
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(progress)
                                .height(3.dp)
                                .clip(RoundedCornerShape(1.5.dp))
                                .background(Color.White),
                        )
                    }
                    Box(
                        modifier = Modifier
                            .height(32.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { cyclePlaybackSpeed() }
                            .padding(horizontal = 6.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = formatVideoPlaybackSpeed(playbackSpeed),
                            style = MiuixTheme.textStyles.footnote2.copy(fontWeight = FontWeight.Medium),
                            color = Color.White,
                            maxLines = 1,
                        )
                    }
                    Box(
                        modifier = Modifier
                            .size(32.dp)
                            .clip(CircleShape)
                            .clickable {
                                muted = !muted
                                touchControls()
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = if (muted) MiuixIcons.Glass.VolumeOff else MiuixIcons.Glass.VolumeUp,
                            contentDescription = stringResource(
                                if (muted) R.string.rich_media_video_unmute else R.string.rich_media_video_mute,
                            ),
                            tint = Color.White,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }
        }
    }
}

private fun resolveVideoUri(source: String): Uri {
    val trimmed = source.trim()
    return when {
        trimmed.startsWith("http://", true) ||
            trimmed.startsWith("https://", true) ||
            trimmed.startsWith("content://", true) ||
            trimmed.startsWith("file://", true) -> Uri.parse(trimmed)
        else -> Uri.fromFile(File(trimmed))
    }
}

internal fun formatVideoDuration(seconds: Int): String {
    val safe = seconds.coerceAtLeast(0)
    val minutes = safe / 60
    val remain = safe % 60
    return "%d:%02d".format(minutes, remain)
}