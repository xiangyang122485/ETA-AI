package io.github.mangi.eta.ui.components.pane

import android.graphics.Paint
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.unit.dp
import java.util.Random
import kotlin.math.PI
import kotlin.math.sin
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 鸿蒙 7“沉浸光感”式的删除星尘：
 * 每 20000+ 颗亚像素级星尘自卡片底部先涌出，快速自下而上扫过整张卡片并沿四周铺开，
 * 卡片被密实尘云吞没后再整片向上浮起、轻微旋散、渐隐。
 * 视觉上借鉴 Three.js Points 粒子系统做法：
 * 每颗粒子独立位置/大小/亮度/色相，常驻缓冲数组 + 原生 Canvas 批量 drawPoints，
 * 以“星白高光芯 + 星空蓝光晕”双层叠加形成细密、通透、带层次的光感，
 * 纯蓝白配色，无黑红、无放射炸点。每次删除都绑定被删内容的真实屏幕位置。
 */
internal data class ConversationDeleteParticle(
    val startX: Float,
    val startY: Float,
    val delay: Float,
    val driftX: Float,
    val rise: Float,
    val swirl: Float,
    val sizeIndex: Int,
    val colorIndex: Int,
    val brightness: Float,
    val twinkle: Float,
    val star: Boolean,
)

internal data class DeleteBurstRequest(
    val id: Long,
    val bounds: Rect?,
    val seed: Int,
    val expansive: Boolean,
    val durationMillis: Int,
)

@Stable
internal class DeleteParticleController {
    internal var bursts by mutableStateOf<List<DeleteBurstRequest>>(emptyList())
        private set
    private var nextId = 0L
    private val anchors = LinkedHashMap<String, Rect>()

    fun burst(
        bounds: Rect? = null,
        seed: Int = 0,
        expansive: Boolean = false,
        durationMillis: Int = 1180,
    ) {
        nextId += 1
        bursts = bursts + DeleteBurstRequest(
            id = nextId,
            bounds = bounds,
            seed = if (seed != 0) seed else nextId.toInt(),
            expansive = expansive,
            durationMillis = durationMillis,
        )
    }

    fun registerAnchor(key: String, bounds: Rect) {
        if (bounds.width <= 0f || bounds.height <= 0f) return
        val previous = anchors[key]
        if (previous != null &&
            kotlin.math.abs(previous.left - bounds.left) < 1f &&
            kotlin.math.abs(previous.top - bounds.top) < 1f &&
            kotlin.math.abs(previous.right - bounds.right) < 1f &&
            kotlin.math.abs(previous.bottom - bounds.bottom) < 1f
        ) {
            return
        }
        anchors.remove(key)
        anchors[key] = bounds
        if (anchors.size > 160) {
            anchors.remove(anchors.keys.first())
        }
    }

    fun anchorFor(key: String): Rect? = anchors[key]

    internal fun remove(id: Long) {
        bursts = bursts.filterNot { it.id == id }
    }
}

internal val LocalDeleteParticleController = staticCompositionLocalOf { DeleteParticleController() }

internal fun generateConversationDeleteParticles(
    seed: Int,
    count: Int = 20000,
    expansive: Boolean = false,
): List<ConversationDeleteParticle> {
    val random = Random(seed.toLong() * 31L + 7L)
    return List(count) {
        // 约三成粒子贴着底边和四周边缘，其余铺满整张卡片形成厚实尘云。
        val edgeRoll = random.nextFloat()
        val sx: Float
        val sy: Float
        if (edgeRoll < 0.14f) {
            // 底边最先涌出
            sx = random.nextFloat()
            sy = 0.965f + random.nextFloat() * 0.035f
        } else if (edgeRoll < 0.30f) {
            when (random.nextInt(3)) {
                0 -> {
                    sx = random.nextFloat() * 0.04f
                    sy = random.nextFloat()
                }
                1 -> {
                    sx = 0.96f + random.nextFloat() * 0.04f
                    sy = random.nextFloat()
                }
                else -> {
                    sx = random.nextFloat()
                    sy = random.nextFloat() * 0.035f
                }
            }
        } else {
            sx = random.nextFloat()
            sy = random.nextFloat()
        }
        // 自下而上的粒子化前沿：底部立即出现，约 0.30 进度前扫到顶部。
        val baseDelay = 0.003f + (1f - sy) * 0.255f
        val delay = (baseDelay + random.nextFloat() * 0.022f).coerceIn(0f, 0.29f)
        val sizeRoll = random.nextFloat()
        val sizeIndex = when {
            sizeRoll < 0.58f -> 0
            sizeRoll < 0.91f -> 1
            else -> 2
        }
        val colorRoll = random.nextFloat()
        val colorIndex = when {
            colorRoll < 0.17f -> 0   // 星白
            colorRoll < 0.37f -> 1   // 冰白
            colorRoll < 0.61f -> 2   // 浅天蓝
            colorRoll < 0.84f -> 3   // 星蓝
            else -> 4                // 深空蓝
        }
        ConversationDeleteParticle(
            startX = sx,
            startY = sy,
            delay = delay,
            driftX = (random.nextFloat() - 0.48f) * (if (expansive) 1.45f else 0.95f),
            rise = 0.15f + random.nextFloat() * 0.95f,
            swirl = (random.nextFloat() - 0.5f) * 1.5f,
            sizeIndex = sizeIndex,
            colorIndex = colorIndex,
            brightness = 0.76f + random.nextFloat() * 0.24f,
            twinkle = random.nextFloat() * (2f * PI.toFloat()),
            star = random.nextFloat() < 0.0014f,
        )
    }
}

internal fun deleteParticlePalette(primary: Color, onSurface: Color): List<Color> = listOf(
    // 星空白 + 星空蓝：纯白、冰白、浅天蓝、星蓝、深空蓝。
    Color(0xFFFFFFFF),
    Color(0xFFE1F1FF),
    Color(0xFF8FC8FF),
    Color(0xFF3F8EFF),
    Color(0xFF1F5EFF),
)

// 星尘直径（dp）：亚像素级细尘为主，少数略大颗粒形成层次。
private val DustDiametersDp = floatArrayOf(0.46f, 0.78f, 1.22f)
private const val AlphaBuckets = 10
private const val SizeBucketCount = 3
private const val ColorBucketCount = 5
private const val BucketCount = ColorBucketCount * SizeBucketCount * AlphaBuckets

/** 复用的粒子点缓冲：避免每帧为 2 万+ 粒子分配 Offset 对象，保证动画流畅。 */
internal class DeleteDustBuffers {
    val coords: Array<FloatArray> = Array(BucketCount) { FloatArray(128) }
    val counts: IntArray = IntArray(BucketCount)

    fun reset() {
        counts.fill(0)
    }

    fun add(index: Int, x: Float, y: Float) {
        var array = coords[index]
        val count = counts[index]
        val needed = (count + 1) * 2
        if (needed > array.size) {
            array = array.copyOf(array.size * 2)
            coords[index] = array
        }
        array[count * 2] = x
        array[count * 2 + 1] = y
        counts[index] = count + 1
    }
}

@Composable
internal fun DeleteParticleHost(
    controller: DeleteParticleController,
    modifier: Modifier = Modifier,
) {
    val bursts = controller.bursts
    if (bursts.isEmpty()) return
    val colors = MiuixTheme.colorScheme
    val palette = remember(colors.primary, colors.onSurface) {
        deleteParticlePalette(colors.primary, colors.onSurface)
    }
    Box(modifier = modifier.fillMaxSize()) {
        bursts.forEach { request ->
            key(request.id) {
                DeleteBurstLayer(
                    request = request,
                    controller = controller,
                    palette = palette,
                )
            }
        }
    }
}

@Composable
private fun DeleteBurstLayer(
    request: DeleteBurstRequest,
    controller: DeleteParticleController,
    palette: List<Color>,
) {
    val progress = remember { Animatable(0f) }
    var hostOrigin by remember { mutableStateOf(Offset.Zero) }
    val dustBuffers = remember { DeleteDustBuffers() }
    val dustPaint = remember {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }
    }
    val particles = remember(request.id, request.seed) {
        generateConversationDeleteParticles(
            seed = request.seed,
            count = if (request.expansive) 26000 else 20000,
            expansive = request.expansive,
        )
    }
    LaunchedEffect(request.id) {
        progress.animateTo(
            targetValue = 1f,
            animationSpec = tween(durationMillis = request.durationMillis, easing = LinearEasing),
        )
        controller.remove(request.id)
    }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .onGloballyPositioned { coordinates ->
                hostOrigin = coordinates.positionInWindow()
            },
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val canvas = Size(size.width, size.height)
            val origin = hostOrigin
            val bounds = when {
                request.expansive -> Rect(
                    canvas.width * 0.05f,
                    canvas.height * 0.22f,
                    canvas.width * 0.95f,
                    canvas.height * 0.80f,
                )
                request.bounds != null -> Rect(
                    request.bounds.left - origin.x,
                    request.bounds.top - origin.y,
                    request.bounds.right - origin.x,
                    request.bounds.bottom - origin.y,
                )
                else -> Rect(
                    canvas.width * 0.03f,
                    canvas.height * 0.10f,
                    canvas.width * 0.97f,
                    canvas.height * 0.66f,
                )
            }
            drawConversationDeleteBurst(
                particles = particles,
                progress = progress.value,
                palette = palette,
                bounds = bounds,
                canvas = canvas,
                buffers = dustBuffers,
                paint = dustPaint,
            )
        }
    }
}

private fun smoothStep(edge0: Float, edge1: Float, value: Float): Float {
    if (edge1 <= edge0) return if (value >= edge1) 1f else 0f
    val t = ((value - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
}

internal fun DrawScope.drawConversationDeleteBurst(
    particles: List<ConversationDeleteParticle>,
    progress: Float,
    palette: List<Color>,
    bounds: Rect,
    canvas: Size = Size(size.width, size.height),
    buffers: DeleteDustBuffers? = null,
    paint: Paint? = null,
) {
    if (progress <= 0f || particles.isEmpty() || palette.isEmpty()) return
    val canvasW = canvas.width
    val canvasH = canvas.height
    if (canvasW <= 0f || canvasH <= 0f || bounds.width <= 0f || bounds.height <= 0f) return
    val localBuffers = buffers ?: DeleteDustBuffers()
    localBuffers.reset()
    val paletteSize = palette.size
    val paletteArgb = IntArray(ColorBucketCount) { index ->
        val color = palette[index % paletteSize]
        android.graphics.Color.rgb(
            (color.red * 255f + 0.5f).toInt().coerceIn(0, 255),
            (color.green * 255f + 0.5f).toInt().coerceIn(0, 255),
            (color.blue * 255f + 0.5f).toInt().coerceIn(0, 255),
        )
    }
    val stars = ArrayList<Offset>(32)

    // 快速自下而上铺满：约 0.30 进度铺到卡顶，0.46 后开始整体飘起与渐隐。
    val lift = smoothStep(0.46f, 1f, progress)
    val fadeOut = 1f - smoothStep(0.54f, 1f, progress)
    val liftAngle = lift * 5.6f

    for (particle in particles) {
        if (progress <= particle.delay) continue
        val emerge = smoothStep(particle.delay, particle.delay + 0.05f, progress)
        if (emerge <= 0f) continue
        val startPxX = bounds.left + particle.startX * bounds.width
        val startPxY = bounds.top + particle.startY * bounds.height
        // 刚析出时轻微向卡片内部聚拢、上浮，形成“尘化”而非静止噪点。
        val inwardX = (0.5f - particle.startX) * bounds.width * 0.035f * emerge
        val hoverY = -bounds.height * (0.025f + 0.055f * particle.rise) * emerge
        // 随后整片星尘向上飘走，横向轻微散开并带一点涡旋。
        val swirlX = sin(liftAngle + particle.twinkle) * canvasW * 0.017f * lift * particle.swirl
        val x = startPxX + inwardX + particle.driftX * canvasW * 0.13f * lift + swirlX
        val y = startPxY + hoverY - particle.rise * canvasH * 0.22f * lift
        val alpha = emerge * fadeOut * particle.brightness
        if (alpha <= 0.04f) continue
        val colorIndex = particle.colorIndex % paletteSize
        val alphaIndex = (alpha * AlphaBuckets).toInt().coerceIn(0, AlphaBuckets - 1)
        val index = ((colorIndex * SizeBucketCount + particle.sizeIndex) * AlphaBuckets) + alphaIndex
        localBuffers.add(index, x, y)
        if (particle.star && lift < 0.5f) {
            stars.add(Offset(x, y))
        }
    }

    val unit = 1f.dp.toPx()
    val nativePaint = paint ?: Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    drawIntoCanvas { composeCanvas ->
        val nativeCanvas = composeCanvas.nativeCanvas
        // 第一遍：低透明宽光晕，给细尘一层星云般的蓝白辉光；第二遍：锐利高光芯。
        for (pass in 0..1) {
            for (colorIndex in 0 until ColorBucketCount) {
                val baseColor = paletteArgb[colorIndex]
                for (sizeIndex in 0 until SizeBucketCount) {
                    val diameter = DustDiametersDp[sizeIndex] * unit
                    nativePaint.strokeWidth = if (pass == 0) diameter * 3.0f else diameter
                    for (alphaIndex in 0 until AlphaBuckets) {
                        val index = (colorIndex * SizeBucketCount + sizeIndex) * AlphaBuckets + alphaIndex
                        val count = localBuffers.counts[index]
                        if (count <= 0) continue
                        val baseAlpha = (alphaIndex + 0.5f) / AlphaBuckets
                        val alpha = if (pass == 0) baseAlpha * 0.20f else baseAlpha
                        nativePaint.color = (paletteArgb[colorIndex] and 0x00FFFFFF) or
                            (((alpha.coerceIn(0f, 1f) * 255f + 0.5f).toInt().coerceIn(0, 255)) shl 24)
                        nativeCanvas.drawPoints(localBuffers.coords[index], 0, count * 2, nativePaint)
                    }
                }
            }
        }
    }
    // 极少量星白微芒，用极短细十字线提亮，不做粗大闪光或放射光丝。
    stars.forEach { center ->
        val ray = 1.35f * unit
        val color = Color(0xFFFFFFFF).copy(alpha = 0.68f * fadeOut)
        drawLine(
            color = color,
            start = Offset(center.x - ray, center.y),
            end = Offset(center.x + ray, center.y),
            strokeWidth = 0.34f * unit,
            cap = StrokeCap.Round,
        )
        drawLine(
            color = color,
            start = Offset(center.x, center.y - ray),
            end = Offset(center.x, center.y + ray),
            strokeWidth = 0.34f * unit,
            cap = StrokeCap.Round,
        )
    }
}