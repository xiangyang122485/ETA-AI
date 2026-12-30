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
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.unit.dp
import java.util.Random
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 鸿蒙 7 星尘湮灭式删除：
 * 卡片从四周边缘开始碎成星空白 + 星空蓝的细密光粒，粒子先向卡片中心侵蚀把卡片吞没，
 * 再整片向上飘起、旋转、拉散并渐隐。全程不含黑/红/黄，不使用放射爆点，避免鞭炮感。
 * 所有删除入口共用同一个宿主。
 */
internal data class ConversationDeleteParticle(
    val startX: Float,
    val startY: Float,
    val inwardX: Float,
    val inwardY: Float,
    val driftX: Float,
    val lift: Float,
    val swirl: Float,
    val radiusDp: Float,
    val delay: Float,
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
        durationMillis: Int = 980,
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
    count: Int = 680,
    expansive: Boolean = false,
): List<ConversationDeleteParticle> {
    val random = Random(seed.toLong() * 31L + 7L)
    return List(count) {
        // 约七成粒子贴着四边生成，保证“从边缘开始粒子化”；其余填充边缘内侧形成厚度。
        val (sx, sy) = if (random.nextFloat() < 0.72f) {
            val side = random.nextInt(4)
            val along = random.nextFloat()
            val inset = (random.nextFloat() - 0.5f) * 0.06f
            when (side) {
                0 -> along to (0f + inset).coerceIn(0f, 0.08f)
                1 -> along to (1f + inset).coerceIn(0.92f, 1f)
                2 -> (0f + inset).coerceIn(0f, 0.08f) to along
                else -> (1f + inset).coerceIn(0.92f, 1f) to along
            }
        } else {
            val band = random.nextFloat() * 0.22f
            when (random.nextInt(4)) {
                0 -> random.nextFloat() to band
                1 -> random.nextFloat() to (1f - band)
                2 -> band to random.nextFloat()
                else -> (1f - band) to random.nextFloat()
            }
        }
        val centerDx = 0.5f - sx
        val centerDy = 0.5f - sy
        val centerLen = kotlin.math.sqrt(centerDx * centerDx + centerDy * centerDy).coerceAtLeast(0.01f)
        val inwardAmount = 0.18f + random.nextFloat() * 0.26f
        val star = random.nextFloat() < 0.11f
        ConversationDeleteParticle(
            startX = sx,
            startY = sy,
            inwardX = centerDx / centerLen * inwardAmount,
            inwardY = centerDy / centerLen * inwardAmount,
            driftX = (random.nextFloat() - 0.34f) * (if (expansive) 0.55f else 0.32f),
            lift = 0.22f + random.nextFloat() * 0.62f,
            swirl = (random.nextFloat() - 0.5f) * 0.52f + (random.nextFloat() - 0.5f) * 0.25f,
            radiusDp = if (star) {
                1.25f + random.nextFloat() * 1.15f
            } else {
                0.32f + random.nextFloat().pow(1.7f) * 1.05f
            },
            delay = random.nextFloat().pow(2f) * 0.10f,
            // 星空白/浅蓝为主，少量深空蓝提亮；没有黑色、红色或暖色。
            colorIndex = when {
                random.nextFloat() < 0.24f -> 0
                random.nextFloat() < 0.30f -> 1
                random.nextFloat() < 0.24f -> 2
                random.nextFloat() < 0.15f -> 3
                else -> 4
            },
            twinkle = random.nextFloat() * (2f * PI.toFloat()),
            star = star,
        )
    }
}

internal fun deleteParticlePalette(primary: Color, onSurface: Color): List<Color> = listOf(
    // 星空蓝 + 星空白：白、月白、浅天蓝、星蓝、深空蓝，不掺黑灰与红色。
    Color(0xFFFFFFFF),
    Color(0xFFE4F2FF),
    Color(0xFFA9D6FF),
    Color(0xFF63A9FF),
    Color(0xFF3E86FF),
)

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
            count = if (request.expansive) 860 else 620,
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
                    canvas.width * 0.08f,
                    canvas.height * 0.26f,
                    canvas.width * 0.92f,
                    canvas.height * 0.74f,
                )
                request.bounds != null -> Rect(
                    request.bounds.left - origin.x,
                    request.bounds.top - origin.y,
                    request.bounds.right - origin.x,
                    request.bounds.bottom - origin.y,
                )
                else -> Rect(
                    canvas.width * 0.10f,
                    canvas.height * 0.34f,
                    canvas.width * 0.90f,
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
    val width = canvas.width
    val height = canvas.height
    if (width <= 0f || height <= 0f || bounds.width <= 0f || bounds.height <= 0f) return
    val unit = 1f.dp.toPx()
    val paletteSize = palette.size

    // 侵蚀阶段：粒子从边缘向内覆盖卡片；约 45% 后整片星尘开始抬升飘走。
    val erosion = smoothStep(0.02f, 0.46f, progress)
    val lift = smoothStep(0.38f, 1f, progress)
    val drift = smoothStep(0.46f, 1f, progress)

    particles.forEach { particle ->
        val local = ((progress - particle.delay) / (1f - particle.delay)).coerceIn(0f, 1f)
        if (local <= 0f) return@forEach
        val startX = bounds.left + particle.startX * bounds.width
        val startY = bounds.top + particle.startY * bounds.height
        val inwardX = particle.inwardX * bounds.width * erosion
        val inwardY = particle.inwardY * bounds.height * erosion
        val wobble = sin(local * 9f + particle.twinkle) * bounds.width * 0.035f * drift
        val swirlY = cos(local * 7f + particle.twinkle) * bounds.height * 0.10f * drift
        val x = startX + inwardX + particle.driftX * width * 0.22f * drift + particle.swirl * width * 0.04f * drift + wobble
        val y = startY + inwardY - particle.lift * height * 0.30f * lift + swirlY
        val fadeIn = (local / 0.05f).coerceIn(0f, 1f)
        val fadeOut = (1f - lift * 0.96f).pow(1.25f)
        val glint = 0.70f + 0.30f * sin(local * 22f + particle.twinkle)
        val alpha = (fadeIn * fadeOut * glint).coerceIn(0f, 1f)
        if (alpha <= 0.01f) return@forEach
        val color = palette[particle.colorIndex % paletteSize].copy(alpha = alpha)
        val radius = particle.radiusDp * unit * (1f - 0.30f * lift)
        val center = Offset(x, y)
        drawCircle(color = color, radius = radius.coerceAtLeast(0.5f), center = center)
        if (particle.star) {
            // 星点十字微光，控制在少量粒子上，保持“星尘”质感而不是烟花炸点。
            val ray = radius * (2.2f + 1.4f * (1f - local))
            drawLine(
                color = color.copy(alpha = alpha * 0.45f),
                start = Offset(x - ray, y),
                end = Offset(x + ray, y),
                strokeWidth = (radius * 0.30f).coerceAtLeast(0.4f),
            )
            drawLine(
                color = color.copy(alpha = alpha * 0.45f),
                start = Offset(x, y - ray),
                end = Offset(x, y + ray),
                strokeWidth = (radius * 0.30f).coerceAtLeast(0.4f),
            )
        }
    }
}