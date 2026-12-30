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
import androidx.compose.runtime.mutableStateMapOf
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
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 鸿蒙 7“沉浸光感”式删除星尘（本地浏览器原型严格验证后的版本，见 particle-lab/lab8.html）：
 *
 * 视觉构成：不是“彩色粒子团”，而是【一缕银白星尘漩涡】——
 *  · 大量纯白 / 极浅冰蓝的亚像素星尘（约 2 万颗）是主角，边缘锐利、亮度高；
 *  · 星尘下方垫一层很淡的中性炭灰“星云暗底”，让白色在浅色界面上也能被肉眼看见，
 *    不做成蓝色，也不逐颗描蓝边。
 * 运动逻辑：卡片从底部开始被一道波浪形尘化前沿自下而上吞没；粒子刚在前沿析出，
 *  就立即被卷进一个位于卡片上方的旋涡，沿弯曲弧线成绺、成片地甩出去，
 *  所以任何时刻画面都是“下半截正在碎成星尘、上半截还看得见，碎出来的星尘已经飘走”，
 *  绝不会先把整张卡片铺满再一起散。
 * 性能：约 2.3 万颗（批量约 2.8 万），每帧只做一次三角函数与线性变换，
 *  坐标写入复用 FloatArray，用原生 Canvas.drawPoints 分 3 遍批量提交，无对象分配、无明显 GC。
 * 坐标：每次删除都绑定被删控件在窗口中的真实位置（会话行 / 消息卡片）。
 */
internal data class ConversationDeleteParticle(
    val startX: Float,
    val startY: Float,
    val delay: Float,
    val life: Float,
    val spin: Float,
    val grow: Float,
    val phase: Float,
    val jitter: Float,
    val mist: Boolean,
    val sizeIndex: Int,
    val colorIndex: Int,
    val brightness: Float,
)

internal data class DeleteBurstRequest(
    val id: Long,
    val bounds: Rect?,
    val anchorKey: String?,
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
    private val dissolveProgress = mutableStateMapOf<String, Float>()

    fun burst(
        bounds: Rect? = null,
        anchorKey: String? = null,
        seed: Int = 0,
        expansive: Boolean = false,
        durationMillis: Int = 1400,
    ) {
        nextId += 1
        bursts = bursts + DeleteBurstRequest(
            id = nextId,
            bounds = bounds,
            anchorKey = anchorKey,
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

    /** 0..1：被删元素从底部开始被尘化抹去的进度，供行/消息裁剪自身内容。 */
    fun dissolveFor(key: String): Float = dissolveProgress[key] ?: 0f

    internal fun setDissolve(key: String?, value: Float) {
        if (key == null) return
        if (value >= 1f) dissolveProgress.remove(key) else dissolveProgress[key] = value
    }

    internal fun clearDissolve(key: String?) {
        if (key != null) dissolveProgress.remove(key)
    }

    internal fun remove(id: Long) {
        bursts = bursts.filterNot { it.id == id }
    }
}

internal val LocalDeleteParticleController = staticCompositionLocalOf { DeleteParticleController() }

// 星尘直径（dp）：约 1.6~3.0px@3x，极细；极少数 4.6px 星芒。
private val StarDiametersDp = floatArrayOf(0.57f, 0.77f, 1.00f, 1.55f)
// 星云暗底团的直径（dp）：大而淡，只负责在浅色背景上托出白色星尘。
private val MistDiametersDp = floatArrayOf(4.2f, 7.2f)
private const val StarColorCount = 2
private const val StarSizeCount = 4
private const val StarAlphaBuckets = 12
private const val MistColorCount = 2
private const val MistSizeCount = 2
private const val MistAlphaBuckets = 8
private const val StarBucketCount = StarColorCount * StarSizeCount * StarAlphaBuckets
private const val MistBucketCount = MistColorCount * MistSizeCount * MistAlphaBuckets

internal fun generateConversationDeleteParticles(
    seed: Int,
    count: Int = 20000,
    mistCount: Int = 3000,
    expansive: Boolean = false,
): List<ConversationDeleteParticle> {
    val random = Random(seed.toLong() * 31L + 7L)
    fun nextPlacement(): Pair<Float, Float> {
        // 约三成贴着底边和四周边缘，底部权重最高；其余铺满整卡。
        val edgeRoll = random.nextFloat()
        return if (edgeRoll < 0.18f) {
            random.nextFloat() to (0.94f + random.nextFloat() * 0.06f)
        } else if (edgeRoll < 0.32f) {
            when (random.nextInt(3)) {
                0 -> random.nextFloat() * 0.03f to random.nextFloat()
                1 -> 0.97f + random.nextFloat() * 0.03f to random.nextFloat()
                else -> random.nextFloat() to random.nextFloat() * 0.03f
            }
        } else {
            random.nextFloat() to random.nextFloat()
        }
    }

    val total = count + mistCount
    return List(total) { index ->
        val mist = index >= count
        val (sx, sy) = nextPlacement()
        // 尘化前沿：底部立即起，约 0.43 进度扫到顶部。
        val baseDelay = 0.004f + (1f - sy) * 0.40f
        val delay = (baseDelay + random.nextFloat() * 0.02f).coerceIn(0f, 0.43f)
        // 生命周期保证在动画结束前完全淡出。
        val life = (0.52f + random.nextFloat() * 0.22f).coerceAtMost(1f - delay - 0.015f)
        // 漩涡旋转速度按列成绺变化，让粒子沿弯曲弧线成股甩出。
        val lane = sin(sx * 7.0f + (random.nextFloat() - 0.5f) * 0.6f)
        val spin = -(1.05f + lane * 0.52f)
        val grow = 0.16f + random.nextFloat() * 0.28f
        if (mist) {
            ConversationDeleteParticle(
                startX = sx,
                startY = sy,
                delay = delay,
                life = life,
                spin = spin,
                grow = grow,
                phase = random.nextFloat() * (2f * PI.toFloat()),
                jitter = (random.nextFloat() - 0.5f) * 1.4f,
                mist = true,
                sizeIndex = if (random.nextFloat() < 0.55f) 0 else 1,
                colorIndex = if (random.nextFloat() < 0.45f) 0 else 1,
                brightness = 0.050f + random.nextFloat() * 0.075f,
            )
        } else {
            val sizeRoll = random.nextFloat()
            val sizeIndex = when {
                sizeRoll < 0.68f -> 0
                sizeRoll < 0.94f -> 1
                sizeRoll < 0.997f -> 2
                else -> 3
            }
            ConversationDeleteParticle(
                startX = sx,
                startY = sy,
                delay = delay,
                life = life,
                spin = spin,
                grow = grow,
                phase = random.nextFloat() * (2f * PI.toFloat()),
                jitter = (random.nextFloat() - 0.5f) * 1.4f,
                mist = false,
                sizeIndex = sizeIndex,
                // 约九成纯白星尘，少量极浅冰蓝星尘提亮，整体保持银白而不是蓝色。
                colorIndex = if (random.nextFloat() < 0.92f) 0 else 1,
                brightness = 0.94f + random.nextFloat() * 0.06f,
            )
        }
    }
}

/** 复用的点缓冲：星尘与星云暗底分开，避免每帧分配 Offset 对象。 */
internal class DeleteDustBuffers {
    val starCoords: Array<FloatArray> = Array(StarBucketCount) { FloatArray(128) }
    val starCounts: IntArray = IntArray(StarBucketCount)
    val mistCoords: Array<FloatArray> = Array(MistBucketCount) { FloatArray(64) }
    val mistCounts: IntArray = IntArray(MistBucketCount)

    fun reset() {
        starCounts.fill(0)
        mistCounts.fill(0)
    }

    fun addStar(index: Int, x: Float, y: Float) = add(starCoords, starCounts, index, x, y)

    fun addMist(index: Int, x: Float, y: Float) = add(mistCoords, mistCounts, index, x, y)

    private fun add(coords: Array<FloatArray>, counts: IntArray, index: Int, x: Float, y: Float) {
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

/** 每颗粒子相对漩涡中心的初始极坐标只算一次，之后每帧只做旋转与缩放。 */
internal class DeleteDustGeometry {
    private var source: Any? = null
    private var left = 0f
    private var top = 0f
    private var width = 0f
    private var height = 0f
    private var centerX = 0f
    private var centerY = 0f
    private var capacity = 0
    var r0: FloatArray = FloatArray(0)
        private set
    var theta0: FloatArray = FloatArray(0)
        private set

    fun prepare(particles: List<ConversationDeleteParticle>, bounds: Rect, vortexX: Float, vortexY: Float) {
        if (source === particles && left == bounds.left && top == bounds.top &&
            width == bounds.width && height == bounds.height &&
            centerX == vortexX && centerY == vortexY
        ) {
            return
        }
        source = particles
        left = bounds.left
        top = bounds.top
        width = bounds.width
        height = bounds.height
        centerX = vortexX
        centerY = vortexY
        val n = particles.size
        if (capacity < n) {
            capacity = n
            r0 = FloatArray(n)
            theta0 = FloatArray(n)
        }
        for (i in 0 until n) {
            val p = particles[i]
            val dx = bounds.left + p.startX * bounds.width - vortexX
            val dy = bounds.top + p.startY * bounds.height - vortexY
            r0[i] = hypot(dx, dy)
            theta0[i] = atan2(dy, dx)
        }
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
    Box(modifier = modifier.fillMaxSize()) {
        bursts.forEach { request ->
            key(request.id) {
                DeleteBurstLayer(
                    request = request,
                    controller = controller,
                )
            }
        }
    }
}

@Composable
private fun DeleteBurstLayer(
    request: DeleteBurstRequest,
    controller: DeleteParticleController,
) {
    val progress = remember { Animatable(0f) }
    var hostOrigin by remember { mutableStateOf(Offset.Zero) }
    val dustBuffers = remember { DeleteDustBuffers() }
    val dustGeometry = remember { DeleteDustGeometry() }
    val dustPaint = remember {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }
    }
    val particles = remember(request.id, request.seed) {
        generateConversationDeleteParticles(
            seed = request.seed,
            count = if (request.expansive) 24000 else 20000,
            mistCount = if (request.expansive) 3600 else 3000,
            expansive = request.expansive,
        )
    }
    LaunchedEffect(request.id) {
        try {
            progress.animateTo(
                targetValue = 1f,
                animationSpec = tween(durationMillis = request.durationMillis, easing = LinearEasing),
            ) { controller.setDissolve(request.anchorKey, value) }
        } finally {
            controller.clearDissolve(request.anchorKey)
            controller.remove(request.id)
        }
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
                bounds = bounds,
                canvas = canvas,
                buffers = dustBuffers,
                geometry = dustGeometry,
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
    bounds: Rect,
    canvas: Size = Size(size.width, size.height),
    buffers: DeleteDustBuffers? = null,
    geometry: DeleteDustGeometry? = null,
    paint: Paint? = null,
) {
    if (progress <= 0f || particles.isEmpty()) return
    val canvasW = canvas.width
    val canvasH = canvas.height
    if (canvasW <= 0f || canvasH <= 0f || bounds.width <= 0f || bounds.height <= 0f) return
    val buffersLocal = buffers ?: DeleteDustBuffers()
    val geometryLocal = geometry ?: DeleteDustGeometry()
    buffersLocal.reset()
    val unit = 1f.dp.toPx()

    // 漩涡中心：卡片正上方约 1/4 卡高处；反向涡旋 + 持续上浮，避免右侧粉尘下坠。
    val vortexX = bounds.left + bounds.width * 0.5f
    val vortexY = bounds.top - bounds.height * 0.25f - 13f * unit
    geometryLocal.prepare(particles, bounds, vortexX, vortexY)

    val risePerAge = 206.7f * unit
    val fallPerAge2 = 30.0f * unit
    val radiusGrow = 8.6f * unit
    val wobbleX = 8.0f * unit
    val wobbleY = 5.3f * unit
    val jitterX = 7.3f * unit
    val jitterY = 3.3f * unit
    val sparkles = ArrayList<Offset>(64)

    for (i in particles.indices) {
        val p = particles[i]
        if (progress <= p.delay) continue
        val age = ((progress - p.delay) / p.life).coerceIn(0f, 1f)
        if (age >= 1f) continue
        val emerge = smoothStep(0f, 0.07f, age)
        if (emerge <= 0f) continue
        val angle = geometryLocal.theta0[i] + p.spin * age
        val radius = geometryLocal.r0[i] * (0.90f + p.grow * age * 0.9f) + radiusGrow * age
        val wob = sin(age * 7.2f + p.phase) * wobbleX * age + p.jitter * jitterX * age
        val wob2 = cos(age * 5.4f + p.phase) * wobbleY * age + p.jitter * jitterY * age
        val x = vortexX + cos(angle) * radius + wob
        val y = vortexY + sin(angle) * radius - risePerAge * age - fallPerAge2 * age * age + wob2
        val fade = 1f - smoothStep(0.55f, 1f, age)
        val alpha = p.brightness * emerge * fade
        if (alpha <= 0.015f) continue
        if (p.mist) {
            val ai = (alpha * MistAlphaBuckets).toInt().coerceIn(0, MistAlphaBuckets - 1)
            val index = ((p.colorIndex * MistSizeCount + p.sizeIndex) * MistAlphaBuckets) + ai
            buffersLocal.addMist(index, x, y)
        } else {
            val ai = (alpha * StarAlphaBuckets).toInt().coerceIn(0, StarAlphaBuckets - 1)
            val index = ((p.colorIndex * StarSizeCount + p.sizeIndex) * StarAlphaBuckets) + ai
            buffersLocal.addStar(index, x, y)
            if (p.sizeIndex == 3 && age < 0.45f) {
                sparkles.add(Offset(x, y))
            }
        }
    }

    val nativePaint = paint ?: Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    val mistArgb = intArrayOf(
        android.graphics.Color.rgb(42, 47, 58),
        android.graphics.Color.rgb(72, 76, 86),
    )
    val starArgb = intArrayOf(
        android.graphics.Color.rgb(255, 255, 255),
        android.graphics.Color.rgb(224, 240, 255),
    )
    drawIntoCanvas { composeCanvas ->
        val nativeCanvas = composeCanvas.nativeCanvas
        // 1) 星云暗底：大而淡的中性炭灰圆点，叠出柔和暗底让白色星尘显形。
        for (colorIndex in 0 until MistColorCount) {
            for (sizeIndex in 0 until MistSizeCount) {
                nativePaint.strokeWidth = MistDiametersDp[sizeIndex] * unit
                for (alphaIndex in 0 until MistAlphaBuckets) {
                    val index = (colorIndex * MistSizeCount + sizeIndex) * MistAlphaBuckets + alphaIndex
                    val count = buffersLocal.mistCounts[index]
                    if (count <= 0) continue
                    val alpha = ((alphaIndex + 0.5f) / MistAlphaBuckets).coerceIn(0f, 1f)
                    nativePaint.color = withAlpha(mistArgb[colorIndex], alpha)
                    nativeCanvas.drawPoints(buffersLocal.mistCoords[index], 0, count * 2, nativePaint)
                }
            }
        }
        // 2) 星尘柔光晕：纯白、较宽、很淡，只给亮尘一层细腻辉光。
        for (colorIndex in 0 until StarColorCount) {
            for (sizeIndex in 0 until StarSizeCount) {
                val diameter = StarDiametersDp[sizeIndex] * unit
                nativePaint.strokeWidth = diameter * 1.9f
                for (alphaIndex in 0 until StarAlphaBuckets) {
                    val index = (colorIndex * StarSizeCount + sizeIndex) * StarAlphaBuckets + alphaIndex
                    val count = buffersLocal.starCounts[index]
                    if (count <= 0) continue
                    val baseAlpha = (alphaIndex + 0.5f) / StarAlphaBuckets
                    nativePaint.color = withAlpha(0xFFFFFFFF.toInt(), baseAlpha * 0.30f)
                    nativeCanvas.drawPoints(buffersLocal.starCoords[index], 0, count * 2, nativePaint)
                }
            }
        }
        // 3) 星尘高光芯：锐利、高亮，白 / 极浅冰蓝。
        for (colorIndex in 0 until StarColorCount) {
            val rgb = starArgb[colorIndex]
            for (sizeIndex in 0 until StarSizeCount) {
                nativePaint.strokeWidth = StarDiametersDp[sizeIndex] * unit
                for (alphaIndex in 0 until StarAlphaBuckets) {
                    val index = (colorIndex * StarSizeCount + sizeIndex) * StarAlphaBuckets + alphaIndex
                    val count = buffersLocal.starCounts[index]
                    if (count <= 0) continue
                    val baseAlpha = (alphaIndex + 0.5f) / StarAlphaBuckets
                    nativePaint.color = withAlpha(rgb, baseAlpha)
                    nativeCanvas.drawPoints(buffersLocal.starCoords[index], 0, count * 2, nativePaint)
                }
            }
        }
    }
    // 极少量星芒，用极细短十字线点一下，不做放射炸点。
    sparkles.forEach { center ->
        val ray = 2.2f * unit
        val color = Color(0xFFFFFFFF).copy(alpha = 0.78f * (1f - progress).coerceIn(0f, 1f))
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

private inline fun withAlpha(rgb: Int, alpha: Float): Int {
    val a = (alpha.coerceIn(0f, 1f) * 255f + 0.5f).toInt().coerceIn(0, 255)
    return (rgb and 0x00FFFFFF) or (a shl 24)
}