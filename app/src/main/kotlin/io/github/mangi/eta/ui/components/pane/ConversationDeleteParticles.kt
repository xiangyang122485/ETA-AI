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
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.unit.dp
import java.util.Random
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 全局删除粒子：把要删除的卡片化作一片细碎光点飞散熄灭，类似鸿蒙通知中心的删除动效。
 * 所有删除入口共用同一个宿主，保证无论从侧栏、聊天页、批量选择还是确认弹窗删除都能看到。
 */
internal data class ConversationDeleteParticle(
    val startX: Float,
    val startY: Float,
    val angle: Float,
    val speed: Float,
    val radiusDp: Float,
    val delay: Float,
    val colorIndex: Int,
    val streak: Boolean,
    val twinkle: Float,
    val lift: Float,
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

    fun burst(
        bounds: Rect? = null,
        seed: Int = 0,
        expansive: Boolean = false,
        durationMillis: Int = 780,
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

    internal fun remove(id: Long) {
        bursts = bursts.filterNot { it.id == id }
    }
}

internal val LocalDeleteParticleController = staticCompositionLocalOf { DeleteParticleController() }

internal fun generateConversationDeleteParticles(
    seed: Int,
    count: Int = 260,
    directional: Boolean = true,
): List<ConversationDeleteParticle> {
    val random = Random(seed.toLong() * 31L + 7L)
    return List(count) {
        val x = random.nextFloat()
        val y = random.nextFloat()
        // 默认向左上方成片扫散，像细尘被风带走；整屏批量删除时才向四周均匀扬开。
        val angle = if (directional) {
            (PI.toFloat() * 0.94f) + 0.30f + (random.nextFloat() - 0.5f) * 2.05f
        } else {
            atan2(y - 0.5f, x - 0.5f) + (random.nextFloat() - 0.5f) * 1.8f
        }
        val delay = (if (directional) x * 0.24f else random.nextFloat() * 0.16f) +
            random.nextFloat() * 0.10f
        ConversationDeleteParticle(
            startX = x,
            startY = y,
            angle = angle,
            speed = 0.28f + random.nextFloat() * 0.72f,
            radiusDp = 0.42f + random.nextFloat() * 0.95f,
            delay = delay,
            // 主题主色 + 文字色为主，少量冷暖微光，整体保持低饱和的细尘感。
            colorIndex = when {
                random.nextFloat() < 0.34f -> 0
                random.nextFloat() < 0.34f -> 5
                random.nextFloat() < 0.16f -> 3
                random.nextFloat() < 0.08f -> 1
                random.nextFloat() < 0.05f -> 2
                else -> 4
            },
            streak = random.nextFloat() < 0.045f,
            twinkle = random.nextFloat() * (2f * PI.toFloat()),
            lift = 0.08f + random.nextFloat() * 0.30f,
        )
    }
}

internal fun deleteParticlePalette(primary: Color, onSurface: Color): List<Color> = listOf(
    primary.copy(alpha = 0.92f),
    Color(0xFF9CCBFF),
    Color(0xFFC7D8F2),
    Color.White,
    onSurface.copy(alpha = 0.72f),
    onSurface.copy(alpha = 0.46f),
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
            count = if (request.expansive) 420 else 280,
            directional = !request.expansive,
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
                    canvas.height * 0.18f,
                    canvas.width * 0.95f,
                    canvas.height * 0.82f,
                )
                request.bounds != null -> Rect(
                    request.bounds.left - origin.x,
                    request.bounds.top - origin.y,
                    request.bounds.right - origin.x,
                    request.bounds.bottom - origin.y,
                )
                else -> Rect(
                    canvas.width * 0.16f,
                    canvas.height * 0.34f,
                    canvas.width * 0.84f,
                    canvas.height * 0.64f,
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
    particles.forEach { particle ->
        val local = ((progress - particle.delay) / (1f - particle.delay)).coerceIn(0f, 1f)
        if (local <= 0f) return@forEach
        val ease = 1f - (1f - local).pow(2.6f)
        val travel = max(width, height) * 0.46f * particle.speed * ease
        val startX = bounds.left + particle.startX * bounds.width
        val startY = bounds.top + particle.startY * bounds.height
        val x = startX + cos(particle.angle) * travel
        val y = startY + sin(particle.angle) * travel * 0.55f - height * particle.lift * ease * 0.12f
        val fadeIn = (local / 0.08f).coerceIn(0f, 1f)
        val fadeOut = (1f - local).pow(1.15f)
        val sparkle = 0.68f + 0.32f * sin(local * 16f + particle.twinkle)
        val alpha = (fadeIn * fadeOut * sparkle).coerceIn(0f, 1f)
        if (alpha <= 0.01f) return@forEach
        val color = palette[particle.colorIndex % paletteSize].copy(alpha = alpha)
        val radius = particle.radiusDp * unit * (1f - 0.45f * local)
        val center = Offset(x, y)
        if (particle.streak) {
            val len = radius * 2.4f
            val dx = cos(particle.angle) * len
            val dy = sin(particle.angle) * len * 0.6f
            drawLine(
                color = color,
                start = Offset(x - dx, y - dy),
                end = Offset(x + dx, y + dy),
                strokeWidth = (radius * 0.95f).coerceAtLeast(0.9f),
                cap = StrokeCap.Round,
            )
        }
        drawCircle(color = color, radius = radius.coerceAtLeast(0.6f), center = center)
    }
}