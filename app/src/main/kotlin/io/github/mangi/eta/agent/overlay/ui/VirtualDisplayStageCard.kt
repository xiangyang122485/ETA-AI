package io.github.mangi.eta.agent.overlay.ui

import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.SurfaceTexture
import android.os.SystemClock
import android.view.TextureView
import android.view.View
import android.view.ViewOutlineProvider
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.util.lerp
import androidx.compose.ui.viewinterop.AndroidView
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.display.AdbDisplayState
import io.github.mangi.eta.agent.display.MirrorStreamState
import io.github.mangi.eta.agent.display.MirrorSurfaceSession
import io.github.mangi.eta.agent.display.VirtualDisplayIdentity
import io.github.mangi.eta.agent.display.VirtualScreenCapture
import io.github.mangi.eta.agent.display.VirtualScreenCoordinator
import io.github.mangi.eta.agent.virtualdisplay.VirtualDisplaySnapshot
import io.github.mangi.eta.agent.virtualdisplay.VirtualTouchEffect
import kotlin.math.hypot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue

/**
 * 镶嵌在收起态顶部胶囊右侧的 18×32.dp 实时微缩取景器（Micro-Lens）。
 *
 * 平时安静展示虚拟屏缩略画面；当虚拟屏内发生点击或滑动时，外圈泛起柔和的呼吸微光。
 */
@Composable
internal fun VirtualDisplayMicroLens(
    snapshot: VirtualDisplaySnapshot,
    accent: Color,
    modifier: Modifier = Modifier,
) {
    val pulse = remember { Animatable(0f) }
    LaunchedEffect(snapshot.touchEffect?.sequence) {
        if (snapshot.touchEffect != null) {
            pulse.snapTo(1f)
            pulse.animateTo(0f, tween(durationMillis = 420, easing = FastOutSlowInEasing))
        }
    }

    val idleBorder = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.14f)
    val activeBorder = accent.copy(alpha = 0.78f)
    val lensShape = RoundedCornerShape(6.dp)

    Box(
        modifier = modifier
            .size(width = 18.dp, height = 32.dp)
            .graphicsLayer {
                val scale = 1f + 0.06f * pulse.value
                scaleX = scale
                scaleY = scale
            }
            .clip(lensShape)
            .background(MiuixTheme.colorScheme.surfaceContainerHigh)
            .drawWithContent {
                drawContent()
                val strokePx = 0.85.dp.toPx()
                val inset = strokePx / 2f
                val corner = CornerRadius(6.dp.toPx() - inset, 6.dp.toPx() - inset)
                drawRoundRect(
                    color = androidx.compose.ui.graphics.lerp(idleBorder, activeBorder, pulse.value),
                    topLeft = Offset(inset, inset),
                    size = Size(size.width - strokePx, size.height - strokePx),
                    cornerRadius = corner,
                    style = Stroke(width = strokePx),
                )
            },
        contentAlignment = Alignment.Center,
    ) {
        val frame = snapshot.frame
        if (frame != null) {
            Image(
                bitmap = frame,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Box(
                modifier = Modifier
                    .size(4.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(accent.copy(alpha = 0.55f)),
            )
        }
        val effect = snapshot.touchEffect
        if (effect != null) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val p = pulse.value
                if (p <= 0.02f) return@Canvas
                val (nx, ny) = when (effect) {
                    is VirtualTouchEffect.Tap -> effect.normalizedX to effect.normalizedY
                    is VirtualTouchEffect.Swipe -> effect.endX to effect.endY
                }
                val center = Offset(nx * size.width, ny * size.height)
                drawCircle(
                    color = accent.copy(alpha = 0.85f * p),
                    radius = 2.2.dp.toPx(),
                    center = center,
                )
            }
        }
    }
}

/**
 * 画廊装裱式虚拟屏视窗（Gallery Matte Stage）。
 *
 * 采用外框 28.dp + 10.dp 留白衬底 + 内画框 18.dp 的同心圆角装裱设计，
 * 支持用户手指直接在画布上点按/滑动接管，以及一键全屏投射至物理主屏。
 */
@Composable
internal fun VirtualDisplayStageSection(
    snapshot: VirtualDisplaySnapshot,
    accent: Color,
    isPaused: Boolean,
    onTakeOver: () -> Unit,
    onResumeAuto: () -> Unit,
    onFullscreen: () -> Unit,
    onTapCanvas: (Float, Float, Boolean) -> Unit,
    onSwipeCanvas: (Float, Float, Float, Float, Int) -> Unit,
    modifier: Modifier = Modifier,
    adbDisplay: AdbDisplayState? = null,
    capsuleMirror: Boolean = false,
) {
    val frameShape = RoundedCornerShape(StageCanvasCorner)
    val borderColor = if (snapshot.userControlling || isPaused) {
        accent.copy(alpha = 0.42f)
    } else {
        MiuixTheme.colorScheme.onSurface.copy(alpha = 0.08f)
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = StageMattePadding, vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        // ── 画廊留白内衬画布（Concentric 18.dp Corner） ────────────────────
        Box(
            modifier = Modifier
                .height(StageCanvasHeight)
                .aspectRatio(snapshot.aspectRatio, matchHeightConstraintsFirst = true)
                .clip(frameShape)
                .background(MiuixTheme.colorScheme.surfaceContainerHigh)
                .border(width = 0.75.dp, color = borderColor, shape = frameShape)
                .pointerInput(snapshot.displayId, snapshot.userControlling, isPaused) {
                    val touchSlopPx = viewConfiguration.touchSlop
                    val longPressTimeoutMs = viewConfiguration.longPressTimeoutMillis
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        down.consume()
                        val startPos = down.position
                        val downAt = SystemClock.uptimeMillis()
                        var lastPos = startPos
                        var dragged = false

                        do {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: event.changes.firstOrNull()
                            if (change != null) {
                                lastPos = change.position
                                if (hypot(lastPos.x - startPos.x, lastPos.y - startPos.y) > touchSlopPx) {
                                    dragged = true
                                }
                                change.consume()
                            }
                        } while (event.changes.any { it.pressed })

                        val w = size.width.toFloat().coerceAtLeast(1f)
                        val h = size.height.toFloat().coerceAtLeast(1f)
                        if (!snapshot.userControlling && !isPaused) {
                            onTakeOver()
                        }
                        val elapsed = (SystemClock.uptimeMillis() - downAt).toInt()
                        if (dragged) {
                            onSwipeCanvas(
                                (startPos.x / w).coerceIn(0f, 1f),
                                (startPos.y / h).coerceIn(0f, 1f),
                                (lastPos.x / w).coerceIn(0f, 1f),
                                (lastPos.y / h).coerceIn(0f, 1f),
                                elapsed.coerceIn(180, 900),
                            )
                        } else {
                            onTapCanvas(
                                (lastPos.x / w).coerceIn(0f, 1f),
                                (lastPos.y / h).coerceIn(0f, 1f),
                                elapsed >= longPressTimeoutMs,
                            )
                        }
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            val frame = snapshot.frame
            if (frame != null) {
                Image(
                    bitmap = frame,
                    contentDescription = snapshot.appName.ifBlank {
                        stringResource(R.string.overlay_virtual_canvas_auto)
                    },
                    contentScale = ContentScale.FillBounds,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Text(
                    text = snapshot.appName.ifBlank {
                        stringResource(R.string.overlay_virtual_canvas_auto)
                    },
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.6f),
                    fontSize = 12.sp,
                )
            }

            // 胶囊小窗模式：画面由设备侧直接合成到这块面上。推流没到 LIVE 之前几乎全透明，
            // 底下那张截帧继续兜底；涟漪画在它之后，所以仍然出现在画布最上层。
            if (capsuleMirror) {
                CanvasMirrorLayer(
                    display = adbDisplay,
                    enabled = true,
                    modifier = Modifier.fillMaxSize(),
                )
            }

            VirtualTouchEffectOverlay(
                effect = snapshot.touchEffect,
                accent = accent,
            )
        }

        Spacer(Modifier.height(10.dp))

        // ── 极简画廊信息与接管栏 ───────────────────────────────────────────
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val modeLabel = stringResource(
                if (snapshot.userControlling || isPaused) {
                    R.string.overlay_virtual_canvas_takeover
                } else {
                    R.string.overlay_virtual_canvas_auto
                },
            )
            val footerTitle = if (snapshot.appName.isNotBlank()) {
                "${snapshot.appName} · $modeLabel"
            } else {
                modeLabel
            }
            Text(
                text = footerTitle,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(8.dp))
            StagePillButton(
                label = stringResource(
                    if (snapshot.userControlling || isPaused) {
                        R.string.overlay_virtual_continue
                    } else {
                        R.string.overlay_virtual_takeover
                    },
                ),
                highlighted = snapshot.userControlling || isPaused,
                accent = accent,
                onClick = {
                    if (snapshot.userControlling || isPaused) onResumeAuto() else onTakeOver()
                },
            )
            Spacer(Modifier.width(6.dp))
            StagePillButton(
                label = stringResource(R.string.overlay_virtual_fullscreen),
                highlighted = false,
                accent = accent,
                onClick = onFullscreen,
            )
        }
    }
}

/**
 * 画布里的媒体推流层：与聊天页三点预览同源，把设备侧虚拟屏的输出直接合成到这块画布上。
 *
 * 只有在「胶囊小窗」模式才挂面——观看页这时一帧都不显示，两块面不会互相抢。屏里没有 App 时
 * 系统会把整块主屏合成过来（画布正长在主屏上），所以先问清楚有没有内容再挂；判不出来时维持原状，
 * 不擅自把推流关掉。推流未到 LIVE 前这一层几乎全透明，底下那张截帧兜底继续可见。
 */
@Composable
private fun CanvasMirrorLayer(
    display: AdbDisplayState?,
    enabled: Boolean,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val session = remember { MirrorSurfaceSession() }
    val stream by VirtualScreenCoordinator.mirrorStreamState.collectAsState()
    val live = stream == MirrorStreamState.LIVE
    var texture by remember { mutableStateOf<SurfaceTexture?>(null) }
    var contentPresent by remember { mutableStateOf<Boolean?>(null) }

    // 账本保鲜与推流状态回读：画布开着的时候由它替观看页跑这一圈，设备侧掉回 sink 也能在 2 秒内看见。
    LaunchedEffect(enabled, display?.displayId, display?.pid) {
        if (!enabled) {
            contentPresent = null
            session.detach()
            return@LaunchedEffect
        }
        var observedIdentity: VirtualDisplayIdentity? = null
        while (true) {
            VirtualScreenCoordinator.refreshForViewer()
            val target = VirtualScreenCoordinator.displayState.value
            val identity = VirtualScreenCoordinator.identityFor(target)
            if (identity != observedIdentity) {
                observedIdentity = identity
                contentPresent = null
                session.detach()
            }
            val state = withContext(Dispatchers.IO) {
                VirtualScreenCapture.contentState(context, target?.displayId, identity)
            }
            when (state) {
                is VirtualScreenCapture.ContentState.Present -> {
                    if (state.identity == identity) contentPresent = true
                }
                is VirtualScreenCapture.ContentState.Absent -> {
                    if (state.identity != null && state.identity == identity) contentPresent = false
                }
                VirtualScreenCapture.ContentState.Unknown -> {
                    contentPresent = null
                    session.detach()
                }
            }
            delay(500L)
        }
    }

    DisposableEffect(enabled) {
        onDispose { session.detach() }
    }

    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            TextureView(ctx).apply {
                // 手势归外面那个取景框（按屏号换算后派发），这一层只负责显示。
                isClickable = false
                isFocusable = false
                val cornerRadius = 20f * resources.displayMetrics.density
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: Outline) {
                        outline.setRoundRect(0, 0, view.width, view.height, cornerRadius)
                    }
                }
                clipToOutline = true
                surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                    override fun onSurfaceTextureAvailable(
                        surfaceTexture: SurfaceTexture,
                        width: Int,
                        height: Int,
                    ) {
                        texture = surfaceTexture
                    }

                    override fun onSurfaceTextureSizeChanged(
                        surfaceTexture: SurfaceTexture,
                        width: Int,
                        height: Int,
                    ) = Unit

                    override fun onSurfaceTextureUpdated(surfaceTexture: SurfaceTexture) {
                        // 与观看页同一条判活：只有真收到帧才算 LIVE。
                        VirtualScreenCoordinator.noteMirrorFrame(session.token)
                    }

                    override fun onSurfaceTextureDestroyed(surfaceTexture: SurfaceTexture): Boolean {
                        texture = null
                        session.detach()
                        return true
                    }
                }
            }
        },
        update = { view -> view.alpha = if (live) 1f else STREAM_IDLE_ALPHA },
    )

    LaunchedEffect(
        enabled,
        texture,
        display?.displayId,
        display?.pid,
        display?.width,
        display?.height,
        contentPresent,
    ) {
        val surfaceTexture = texture
        val target = display
        if (!enabled || surfaceTexture == null || target == null) return@LaunchedEffect
        val identity = VirtualScreenCoordinator.identityFor(target) ?: return@LaunchedEffect
        val attachable = target.isHolding && target.isAlive() && !target.parked && target.displayId > 0 &&
            target.width > 0 && target.height > 0
        if (!attachable || contentPresent != true) {
            session.detach()
            return@LaunchedEffect
        }
        // 同一块面、同一身份、同一尺寸重复走到这里是常事，attach 自己会跳过。
        session.attach(surfaceTexture, target.width, target.height, identity)
    }
}

@Composable
private fun StagePillButton(
    label: String,
    highlighted: Boolean,
    accent: Color,
    onClick: () -> Unit,
) {
    val bg = if (highlighted) {
        accent.copy(alpha = 0.16f)
    } else {
        MiuixTheme.colorScheme.surfaceContainerHigh
    }
    val textColor = if (highlighted) {
        accent
    } else {
        MiuixTheme.colorScheme.onSurface
    }
    Box(
        modifier = Modifier
            .height(27.dp)
            .clip(RoundedCornerShape(13.5.dp))
            .background(bg)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick,
            )
            .padding(horizontal = 11.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = textColor,
            fontSize = 11.5.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
        )
    }
}

/**
 * 画布内生微距触控光效：与物理屏共享同一套克制极简光学语言，进度仅在 Canvas 绘制阶段读取（零帧重组）。
 */
@Composable
private fun VirtualTouchEffectOverlay(
    effect: VirtualTouchEffect?,
    accent: Color,
) {
    if (effect == null) return
    val progress = remember(effect.sequence) { Animatable(0f) }
    val wakePath = remember(effect.sequence) { Path() }
    val corePath = remember(effect.sequence) { Path() }
    LaunchedEffect(effect.sequence) {
        val duration = when (effect) {
            is VirtualTouchEffect.Tap -> if (effect.longPress) {
                GestureMotionSpec.clampLongPressHoldMs(effect.durationMs) + GestureMotionSpec.LONG_PRESS_RELEASE_MS
            } else {
                GestureMotionSpec.TAP_TOTAL_MS
            }
            is VirtualTouchEffect.Swipe -> {
                GestureMotionSpec.clampSwipeMoveMs(effect.durationMs) + GestureMotionSpec.SWIPE_RELEASE_MS
            }
        }
        progress.snapTo(0f)
        progress.animateTo(
            targetValue = 1f,
            animationSpec = tween(
                durationMillis = duration,
                easing = LinearEasing,
            ),
        )
    }

    Canvas(modifier = Modifier.fillMaxSize()) {
        val p = progress.value
        if (p >= 0.999f) return@Canvas
        when (effect) {
            is VirtualTouchEffect.Tap -> {
                val center = Offset(effect.normalizedX * size.width, effect.normalizedY * size.height)
                if (effect.longPress) {
                    drawMinimalLongPressCue(
                        center = center,
                        progress = p,
                        holdDurationMs = GestureMotionSpec.clampLongPressHoldMs(effect.durationMs),
                        accent = accent,
                        scale = VIRTUAL_TOUCH_SCALE,
                    )
                } else {
                    drawMinimalTapCue(
                        center = center,
                        progress = p,
                        accent = accent,
                        scale = VIRTUAL_TOUCH_SCALE,
                    )
                }
            }

            is VirtualTouchEffect.Swipe -> drawMinimalSwipeCue(
                start = Offset(effect.startX * size.width, effect.startY * size.height),
                end = Offset(effect.endX * size.width, effect.endY * size.height),
                progress = p,
                moveDurationMs = GestureMotionSpec.clampSwipeMoveMs(effect.durationMs),
                isScrollAction = effect.isScrollAction,
                accent = accent,
                scale = VIRTUAL_TOUCH_SCALE,
                wakePath = wakePath,
                corePath = corePath,
            )
        }
    }
}

/**
 * 破壁移交全屏放大过渡层（Seamless Materialize Overlay）。
 *
 * 当虚拟屏画面移交物理主屏时，画面从居中画廊视窗比例以弹簧曲线平滑放大贴合至物理全屏，
 * 圆角同步过渡到手机真实屏幕圆角，消除切屏闪烁与割裂感。
 */
@Composable
internal fun VirtualDisplayMaterializeOverlay(
    snapshot: VirtualDisplaySnapshot,
    corners: ScreenCornerRadii,
) {
    val frame = snapshot.frame ?: return
    var started by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { started = true }

    val expandProgress by animateFloatAsState(
        targetValue = if (started) 1f else 0f,
        animationSpec = tween(
            durationMillis = 280,
            easing = CubicBezierEasing(0.2f, 0f, 0f, 1f),
        ),
        label = "vd_materialize_expand",
    )
    val density = LocalDensity.current
    val screenCornerDp = with(density) { corners.radius.toDp() }
    val currentCorner = lerp(StageCanvasCorner, screenCornerDp, expandProgress)
    val scale = lerp(0.68f, 1f, expandProgress)
    val fadeAlpha = if (expandProgress < 0.82f) {
        1f
    } else {
        (1f - (expandProgress - 0.82f) / 0.18f).coerceIn(0f, 1f)
    }

    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center,
    ) {
        Image(
            bitmap = frame,
            contentDescription = null,
            contentScale = ContentScale.FillBounds,
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                    alpha = fadeAlpha
                }
                .clip(RoundedCornerShape(currentCorner)),
        )
    }
}

private const val VIRTUAL_TOUCH_SCALE = 0.64f
private val StageMattePadding = 10.dp
private val StageCanvasCorner = 18.dp
internal val StageCanvasHeight = 336.dp
internal val StageCapsuleWidth = 296.dp
internal val MicroLensCapsuleWidth = 264.dp
internal val DefaultCapsuleWidth = 248.dp

/**
 * 推流还没到 LIVE 时那一层的不透明度。
 *
 * 不写 0：TextureView 的取帧发生在绘制里，整层被跳过就永远等不到第一帧，而第一帧正是 LIVE 的条件。
 * 2% 在画布上看不出来，也不影响下面那张截帧兜底。
 */
private const val STREAM_IDLE_ALPHA = 0.02f
