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
import kotlin.math.sqrt
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 鸿蒙 7 通知中心同款「光感粒子环型消散」：
 * 卡片先淡出，随后沿卡片轮廓化成一圈密集的银白沙尘，一边绕中心旋转一边向外扩成光环，
 * 最后被风吹散。不是从中心炸开的烟花/鞭炮，而是贴着卡片边缘的环状尘化。
 * 所有删除入口共用同一个宿主，保证侧栏、聊天页、确认弹窗、批量删除都能看到。
 */
internal data class ConversationDeleteParticle(
    val angle: Float,
    val radial: Float,
    val endRadial: Float,
    val swirl: Float,
    val jitterX: Float,
    val jitterY: Float,
    val radiusDp: Float,
    val delay: Float,
    val colorIndex: Int,
    val twinkle: Float,
    val drift: Float,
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
        durationMillis: Int = 920,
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
    count: Int = 620,
    expansive: Boolean = false,
): List<ConversationDeleteParticle> {
    val random = Random(seed.toLong() * 31L + 7L)
    return List(count) {
        val angle = random.nextFloat() * (2f * PI.toFloat())
        // 七成粒子贴着卡片轮廓排成环，三成从内部补充，保证既有清晰环形又有沙尘厚度。
        val ringParticle = random.nextFloat() < 0.72f
        val radial = if (ringParticle) {
            0.86f + random.nextFloat() * 0.18f
        } else {
            0.18f + sqrt(random.nextFloat()) * 0.68f
        }
        val expansion = 0.34f + random.nextFloat() * 0.72f
        val endRadial = radial + if (expansive) expansion * 1.55f else expansion
        ConversationDeleteParticle(
            angle = angle,
            radial = radial,
            endRadial = endRadial,
            // 同向绕中心旋转，形成被风卷起的光环；角度越大旋得越明显。
            swirl = (0.55f + random.nextFloat() * 1.35f) * (if (random.nextFloat() < 0.08f) -1f else 1f),
            jitterX = (random.nextFloat() - 0.5f) * 0.10f,
            jitterY = (random.nextFloat() - 0.5f) * 0.45f,
            radiusDp = 0.36f + random.nextFloat().pow(1.8f) * 1.25f,
            delay = random.nextFloat().pow(1.5f) * 0.22f,
            colorIndex = when {
                random.nextFloat() < 0.30f -> 0
                random.nextFloat() < 0.34f -> 1
                random.nextFloat() < 0.22f -> 2
                random.nextFloat() < 0.08f -> 3
                else -> 4
            },
            twinkle = random.nextFloat() * (2f * PI.toFloat()),
            drift = (random.nextFloat() - 0.5f) * 0.10f,
        )
    }
}

internal fun deleteParticlePalette(primary: Color, onSurface: Color): List<Color> = listOf(
    // 以银白、冷蓝和浅灰为主，只有一点主题色，模拟光感沙尘而不是彩纸烟花。
    Color(0xFFF4F7FF),
    Color(0xFFD5E6FF),
    Color(0xFF9EC8FF),
    primary.copy(alpha = 0.78f),
    onSurface.copy(alpha = 0.55f),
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
            count = if (request.expansive) 900 else 620,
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
                    canvas.height * 0.36f,
                    canvas.width * 0.90f,
                    canvas.height * 0.54f,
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
    val halfW = max(bounds.width * 0.5f, 12f.dp.toPx())
    val halfH = max(bounds.height * 0.5f, 10f.dp.toPx())
    val center = bounds.center
    val paletteSize = palette.size

    particles.forEach { particle ->
        val local = ((progress - particle.delay) / (1f - particle.delay)).coerceIn(0f, 1f)
        if (local <= 0f) return@forEach
        // 先快后慢地外扩，同时绕中心旋转，构成环形消散。
        val ease = 1f - (1f - local).pow(2.15f)
        val radial = particle.radial + (particle.endRadial - particle.radial) * ease
        val angle = particle.angle + particle.swirl * ease
        val x = center.x +
            cos(angle) * halfW * radial +
            particle.jitterX * bounds.width * ease +
            particle.drift * width * ease
        val y = center.y +
            sin(angle) * halfH * radial * (1f + 0.35f * ease) -
            height * 0.05f * particle.drift.coerceAtLeast(0f) * ease
        val fadeIn = (local / 0.055f).coerceIn(0f, 1f)
        val fadeOut = (1f - local).pow(1.18f)
        val glint = 0.62f + 0.38f * sin(local * 18f + particle.twinkle)
        val alpha = (fadeIn * fadeOut * glint).coerceIn(0f, 1f)
        if (alpha <= 0.01f) return@forEach
        val color = palette[particle.colorIndex % paletteSize].copy(alpha = alpha)
        val radius = particle.radiusDp * unit * (1f - 0.35f * local)
        drawCircle(
            color = color,
            radius = radius.coerceAtLeast(0.55f),
            center = Offset(x, y),
        )
    }
}