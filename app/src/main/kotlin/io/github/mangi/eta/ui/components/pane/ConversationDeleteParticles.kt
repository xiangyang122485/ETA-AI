package io.github.mangi.eta.ui.components.pane

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.unit.dp
import java.util.Random
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin

/**
 * 鸿蒙通知中心式删除粒子：卡片被划掉时炸成一团细碎光点向外飞散并熄灭。
 * 远离 UI 线程之外的重计算，粒子只在划出时按需生成一次。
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

internal fun generateConversationDeleteParticles(seed: Int, count: Int = 128): List<ConversationDeleteParticle> {
    val random = Random(seed.toLong() * 31L + 7L)
    return List(count) {
        val x = random.nextFloat()
        val y = random.nextFloat()
        // 从卡片中部向外放射，同时带一点随机扰动，避免整齐的烟花感。
        val baseAngle = atan2(y - 0.5f, x - 0.5f)
        val angle = baseAngle + (random.nextFloat() - 0.5f) * 1.35f
        val delay = random.nextFloat().pow(1.7f) * 0.34f
        ConversationDeleteParticle(
            startX = x,
            startY = y,
            angle = angle,
            speed = 0.42f + random.nextFloat() * 1.15f,
            radiusDp = 0.7f + random.nextFloat() * 2.1f,
            delay = delay,
            colorIndex = random.nextInt(6),
            streak = random.nextFloat() < 0.22f,
            twinkle = random.nextFloat() * (2f * PI.toFloat()),
            lift = 0.10f + random.nextFloat() * 0.32f,
        )
    }
}

internal fun previewDeleteParticlePalette(primary: Color, onSurface: Color): List<Color> = listOf(
    primary,
    Color(0xFF6FD8FF),
    Color(0xFFFFC65A),
    Color(0xFFB39DFF),
    Color(0xFFFF8BB5),
    onSurface.copy(alpha = 0.85f),
)

internal fun DrawScope.drawConversationDeleteParticles(
    particles: List<ConversationDeleteParticle>,
    progress: Float,
    palette: List<Color>,
    horizontalOffsetPx: Float = 0f,
) {
    if (progress <= 0f || particles.isEmpty() || palette.isEmpty()) return
    val width = size.width
    val height = size.height
    if (width <= 0f || height <= 0f) return
    val unit = 1f.dp.toPx()

    // 划出瞬间的一层柔光，让粒子爆发有起点。
    if (progress < 0.28f) {
        val flash = 1f - progress / 0.28f
        drawCircle(
            color = palette.first().copy(alpha = 0.14f * flash),
            radius = width * (0.20f + 0.16f * progress),
            center = Offset(width * 0.5f + horizontalOffsetPx, height * 0.5f),
        )
    }

    val glowIndex = palette.lastIndex
    particles.forEach { particle ->
        val local = ((progress - particle.delay) / (1f - particle.delay)).coerceIn(0f, 1f)
        if (local <= 0f) return@forEach
        val ease = 1f - (1f - local).pow(2.3f)
        val distance = width * 0.82f * particle.speed * ease
        val x = particle.startX * width + horizontalOffsetPx + cos(particle.angle) * distance
        val y = particle.startY * height +
            sin(particle.angle) * distance * 0.58f -
            height * particle.lift * ease
        val fade = (1f - local).pow(1.55f)
        val sparkle = 0.72f + 0.28f * sin(local * 19f + particle.twinkle)
        val alpha = (fade * sparkle).coerceIn(0f, 1f)
        if (alpha <= 0.01f) return@forEach
        val color = palette[particle.colorIndex % glowIndex.coerceAtLeast(1)].copy(alpha = alpha)
        val radius = particle.radiusDp * unit * (1f - 0.55f * local)
        val center = Offset(x, y)
        if (particle.streak) {
            val len = radius * 3.6f
            val dx = cos(particle.angle) * len
            val dy = sin(particle.angle) * len * 0.72f
            drawLine(
                color = color,
                start = Offset(x - dx, y - dy),
                end = Offset(x + dx, y + dy),
                strokeWidth = (radius * 0.9f).coerceAtLeast(0.8f),
                cap = StrokeCap.Round,
            )
        }
        drawCircle(color = color, radius = radius.coerceAtLeast(0.55f), center = center)
    }
}

@Composable
internal fun ConversationDeleteParticleOverlay(
    particles: List<ConversationDeleteParticle>,
    progress: Float,
    palette: List<Color>,
    horizontalOffsetPx: Float,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier.fillMaxSize()) {
        drawConversationDeleteParticles(
            particles = particles,
            progress = progress,
            palette = palette,
            horizontalOffsetPx = horizontalOffsetPx,
        )
    }
}