package io.github.mangi.eta.ui.components.pane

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
import androidx.compose.ui.graphics.PointMode
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.unit.dp
import java.util.Random
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 鸿蒙 7“沉浸光感”星尘湮灭式删除：
 * 以极高密度、极细小的星空白 / 星空蓝尘粒，从卡片底部最先析出，
 * 随后自下而上扫过整张卡片直至四周，卡片在尘化前沿经过时被吞没；
 * 最后整片细尘向上浮起、轻微旋散并渐隐。无黑色、无红色，也不做放射炸点。
 * 所有删除入口共用同一个宿主。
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
        durationMillis: Int = 1200,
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
        if (anchors.size > 80) {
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
    count: Int = 3400,
    expansive: Boolean = false,
): List<ConversationDeleteParticle> {
    val random = Random(seed.toLong() * 31L + 7L)
    return List(count) {
        // 约三成粒子贴着四边和底边，其余铺满整卡：底部先起，随后四周与上半部依次析出。
        val edge = random.nextFloat() < 0.30f
        val sx: Float
        val sy: Float
        if (edge) {
            when (random.nextInt(8)) {
                // 底边权重最高，最先出现
                0, 1, 2 -> {
                    sx = random.nextFloat()
                    sy = 0.97f + random.nextFloat() * 0.03f
                }
                3 -> {
                    sx = random.nextFloat() * 0.05f
                    sy = random.nextFloat()
                }
                4 -> {
                    sx = 0.95f + random.nextFloat() * 0.05f
                    sy = random.nextFloat()
                }
                else -> {
                    sx = random.nextFloat()
                    sy = random.nextFloat() * 0.04f
                }
            }
        } else {
            sx = random.nextFloat()
            sy = random.nextFloat()
        }
        // 出现时间与高度成反比：底部 delay≈0，顶部 delay≈0.36，形成自下而上的粒子化前沿。
        val baseDelay = 0.012f + (1f - sy) * 0.335f
        val delay = (baseDelay + random.nextFloat() * 0.035f).coerceIn(0f, 0.40f)
        val sizeRoll = random.nextFloat()
        val sizeIndex = when {
            sizeRoll < 0.70f -> 0
            sizeRoll < 0.94f -> 1
            else -> 2
        }
        ConversationDeleteParticle(
            startX = sx,
            startY = sy,
            delay = delay,
            driftX = (random.nextFloat() - 0.46f) * (if (expansive) 1.35f else 0.90f),
            rise = 0.18f + random.nextFloat() * 0.92f,
            swirl = (random.nextFloat() - 0.5f) * 1.4f,
            sizeIndex = sizeIndex,
            // 星空白与浅蓝为主，少量深空蓝提亮；没有黑、灰、红、黄。
            colorIndex = when {
                random.nextFloat() < 0.30f -> 0
                random.nextFloat() < 0.34f -> 1
                random.nextFloat() < 0.22f -> 2
                random.nextFloat() < 0.10f -> 3
                else -> 4
            },
            twinkle = random.nextFloat() * (2f * PI.toFloat()),
            star = random.nextFloat() < 0.0045f,
        )
    }
}

internal fun deleteParticlePalette(primary: Color, onSurface: Color): List<Color> = listOf(
    // 星空蓝 + 星空白：纯白、月白、浅天蓝、星蓝、深空蓝。
    Color(0xFFFFFFFF),
    Color(0xFFE8F4FF),
    Color(0xFFB4DBFF),
    Color(0xFF6FB2FF),
    Color(0xFF3F88FF),
)

// 细尘直径（dp）：0 极细、1 细、2 略大；整体保持“细、密、轻”。
private val DustDiametersDp = floatArrayOf(0.62f, 0.95f, 1.45f)
private const val AlphaBuckets = 8
private const val SizeBucketCount = 3
private const val ColorBucketCount = 5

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
    val particles = remember(request.id, request.seed) {
        generateConversationDeleteParticles(
            seed = request.seed,
            count = if (request.expansive) 4800 else 3400,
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
                    canvas.width * 0.06f,
                    canvas.height * 0.24f,
                    canvas.width * 0.94f,
                    canvas.height * 0.76f,
                )
                request.bounds != null -> Rect(
                    request.bounds.left - origin.x,
                    request.bounds.top - origin.y,
                    request.bounds.right - origin.x,
                    request.bounds.bottom - origin.y,
                )
                else -> Rect(
                    canvas.width * 0.08f,
                    canvas.height * 0.34f,
                    canvas.width * 0.92f,
                    canvas.height * 0.56f,
                )
            }
            drawConversationDeleteBurst(
                particles = particles,
                progress = progress.value,
                palette = palette,
                bounds = bounds,
                canvas = canvas,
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
) {
    if (progress <= 0f || particles.isEmpty() || palette.isEmpty()) return
    val canvasW = canvas.width
    val canvasH = canvas.height
    if (canvasW <= 0f || canvasH <= 0f || bounds.width <= 0f || bounds.height <= 0f) return
    val paletteSize = palette.size
    val bucketCount = ColorBucketCount * SizeBucketCount * AlphaBuckets
    val buckets = Array(bucketCount) { ArrayList<Offset>(96) }
    val stars = ArrayList<Offset>(32)

    particles.forEach { particle ->
        val emergeEnd = particle.delay + 0.095f
        if (progress <= particle.delay) return@forEach
        val emerge = smoothStep(particle.delay, emergeEnd, progress)
        if (emerge <= 0f) return@forEach
        // 前沿扫过后尘云短暂停留，再整体向上浮起、轻微横移并散开。
        val liftStart = (particle.delay + 0.13f + (1f - particle.startY) * 0.05f).coerceAtMost(0.50f)
        val lift = smoothStep(liftStart, 1f, progress)
        val startPxX = bounds.left + particle.startX * bounds.width
        val startPxY = bounds.top + particle.startY * bounds.height
        val inwardX = (0.5f - particle.startX) * bounds.width * 0.045f * emerge
        val hoverY = -bounds.height * (0.03f + 0.05f * particle.rise) * emerge
        val swirlX = sin(lift * 6.5f + particle.twinkle) * canvasW * 0.020f * lift * particle.swirl
        val x = startPxX + inwardX + particle.driftX * canvasW * 0.16f * lift + swirlX
        val y = startPxY + hoverY - particle.rise * canvasH * 0.30f * lift
        val fadeIn = (emerge * 1.15f).coerceIn(0f, 1f)
        val fadeOut = 1f - lift * lift * (3f - 2f * lift)
        val glint = 0.74f + 0.26f * sin(progress * 24f + particle.twinkle)
        val alpha = (fadeIn * fadeOut * glint).coerceIn(0f, 1f)
        if (alpha <= 0.035f) return@forEach
        val colorIndex = particle.colorIndex % paletteSize
        val alphaIndex = ((alpha * AlphaBuckets).toInt()).coerceIn(0, AlphaBuckets - 1)
        val index = ((colorIndex * SizeBucketCount + particle.sizeIndex) * AlphaBuckets) + alphaIndex
        buckets[index].add(Offset(x, y))
        if (particle.star && lift < 0.72f) {
            stars.add(Offset(x, y))
        }
    }

    val unit = 1f.dp.toPx()
    for (colorIndex in 0 until ColorBucketCount) {
        val baseColor = palette[colorIndex % paletteSize]
        for (sizeIndex in 0 until SizeBucketCount) {
            val diameter = DustDiametersDp[sizeIndex] * unit
            for (alphaIndex in 0 until AlphaBuckets) {
                val points = buckets[(colorIndex * SizeBucketCount + sizeIndex) * AlphaBuckets + alphaIndex]
                if (points.isEmpty()) continue
                val alpha = ((alphaIndex + 0.5f) / AlphaBuckets).coerceIn(0f, 1f)
                drawPoints(
                    points = points,
                    pointMode = PointMode.Points,
                    color = baseColor.copy(alpha = alpha),
                    strokeWidth = diameter,
                    cap = StrokeCap.Round,
                )
            }
        }
    }
    // 极少量星白微芒，仍然用极细十字线，避免任何“炸点”观感。
    stars.forEach { center ->
        val ray = 1.8f * unit
        val color = Color(0xFFFFFFFF).copy(alpha = 0.60f)
        drawLine(
            color = color,
            start = Offset(center.x - ray, center.y),
            end = Offset(center.x + ray, center.y),
            strokeWidth = 0.45f * unit,
            cap = StrokeCap.Round,
        )
        drawLine(
            color = color,
            start = Offset(center.x, center.y - ray),
            end = Offset(center.x, center.y + ray),
            strokeWidth = 0.45f * unit,
            cap = StrokeCap.Round,
        )
    }
}