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
import kotlin.math.sin
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 鸿蒙 7“沉浸光感”式删除星尘：
 *
 * 1. 颜色：以星白 / 珍珠白 / 冷银白为主（合计约八成），少量冰蓝与浅星蓝提亮；
 *    每颗白山尘外面带一圈很淡的冷银蓝柔光，因此在浅色界面上依然能看出“白色星尘”而非一片蓝。
 * 2. 起尘位置：从卡片底部边缘先起，自下而上扫过整张卡片；底部尘粒涌出后立刻向上飘走，
 *    上方还在继续粒子化，形成“边粒子化、边飘散”的连续尘浪，不会等整张卡片全部尘化后再一起散。
 * 3. 卡片本体同步从底部被逐层抹去（由宿主 clip 驱动），不是卡片先完整留着、最后一瞬间消失。
 * 4. 密度与性能：2.6 万~3.2 万颗亚像素级细尘，复用 FloatArray 缓冲 + 原生 Canvas drawPoints 批量绘制，
 *    星白高光芯 + 冷银蓝光晕双层叠加，每颗粒子独立亮度、大小、颜色、扰动相位。
 * 5. 每次删除绑定被删内容的真实屏幕位置，不使用固定屏幕矩形。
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
        durationMillis: Int = 1250,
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

internal fun generateConversationDeleteParticles(
    seed: Int,
    count: Int = 26000,
    expansive: Boolean = false,
): List<ConversationDeleteParticle> {
    val random = Random(seed.toLong() * 31L + 7L)
    return List(count) {
        // 约三成粒子贴着底边和四周边缘，其余铺满整张卡片形成厚实尘云。
        val edgeRoll = random.nextFloat()
        val sx: Float
        val sy: Float
        if (edgeRoll < 0.16f) {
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
            sizeRoll < 0.60f -> 0
            sizeRoll < 0.92f -> 1
            else -> 2
        }
        // 以白/银白为主，冰蓝和浅星蓝只作提亮：避免整片发蓝。
        val colorRoll = random.nextFloat()
        val colorIndex = when {
            colorRoll < 0.34f -> 0   // 星白
            colorRoll < 0.60f -> 1   // 珍珠白
            colorRoll < 0.76f -> 2   // 冷银蓝白
            colorRoll < 0.91f -> 3   // 冰蓝
            else -> 4                // 浅星蓝
        }
        ConversationDeleteParticle(
            startX = sx,
            startY = sy,
            delay = delay,
            driftX = (random.nextFloat() - 0.5f) * (if (expansive) 1.7f else 1.15f),
            rise = 0.28f + random.nextFloat() * 0.72f,
            swirl = (random.nextFloat() - 0.5f) * 2.0f,
            sizeIndex = sizeIndex,
            colorIndex = colorIndex,
            brightness = 0.80f + random.nextFloat() * 0.20f,
            twinkle = random.nextFloat() * (2f * PI.toFloat()),
            star = random.nextFloat() < 0.0012f,
        )
    }
}

internal fun deleteParticlePalette(primary: Color, onSurface: Color): List<Color> = listOf(
    // 星白 → 珍珠白 → 冷银蓝白 → 冰蓝 → 浅星蓝（蓝只占很小比例，不再使用高饱和深蓝）。
    Color(0xFFFFFFFF),
    Color(0xFFF5F8FF),
    Color(0xFFDDE8F7),
    Color(0xFFC2DAF6),
    Color(0xFF93B9E8),
)

// 星尘直径（dp）：亚像素级细尘为主，少数略大颗粒形成层次。
private val DustDiametersDp = floatArrayOf(0.46f, 0.78f, 1.20f)
private const val AlphaBuckets = 10
private const val SizeBucketCount = 3
private const val ColorBucketCount = 5
private const val BucketCount = ColorBucketCount * SizeBucketCount * AlphaBuckets

/** 复用的粒子点缓冲：避免每帧为 2 万+ 粒子分配 Offset 对象，保证动画流畅。 */
internal class DeleteDustBuffers {
    val coords: Array<FloatArray> = Array(BucketCount) { FloatArray(128) }
    val counts: IntArray = IntArray(BucketCount)
    val haloAlpha: FloatArray = FloatArray(BucketCount)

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
            count = if (request.expansive) 32000 else 26000,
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
    // 光晕颜色：冷银蓝 / 灰蓝。白色尘粒靠这圈低透明柔光在浅色背景上显形，同时保持整体银白观感。
    val haloArgb = intArrayOf(
        android.graphics.Color.rgb(126, 151, 188),
        android.graphics.Color.rgb(118, 145, 184),
        android.graphics.Color.rgb(108, 138, 180),
        android.graphics.Color.rgb(98, 132, 180),
        android.graphics.Color.rgb(88, 126, 180),
    )
    val stars = ArrayList<Offset>(32)

    for (particle in particles) {
        if (progress <= particle.delay) continue
        val emerge = smoothStep(particle.delay, particle.delay + 0.045f, progress)
        if (emerge <= 0f) continue
        // 关键：粒子一析出就立刻开始上升飘散，而不是等整张卡片全部尘化后再统一散开。
        val liftStart = (particle.delay + 0.012f + (1f - particle.startY) * 0.018f).coerceAtLeast(0f)
        val liftLinear = ((progress - liftStart) / (1f - liftStart).coerceAtLeast(0.01f)).coerceIn(0f, 1f)
        val lift = liftLinear * liftLinear * (3f - 2f * liftLinear)
        val startPxX = bounds.left + particle.startX * bounds.width
        val startPxY = bounds.top + particle.startY * bounds.height
        // 刚析出时轻微向卡片内部聚拢、上浮，形成“尘化”而非静止噪点。
        val inwardX = (0.5f - particle.startX) * bounds.width * 0.05f * emerge
        val hoverY = -bounds.height * (0.03f + 0.07f * particle.rise) * emerge
        // 上升时沿卡片中心线向两侧舒展，再叠加轻微横向风与涡旋，形成自然尘浪而非矩形色块。
        val spreadX = (particle.startX - 0.5f) * bounds.width * 0.72f * lift
        val windX = canvasW * 0.035f * lift
        val swirlX = sin(lift * 4.6f + particle.twinkle) * canvasW * 0.028f * lift * particle.swirl
        val x = startPxX + inwardX + spreadX + windX + particle.driftX * canvasW * 0.10f * lift + swirlX
        val y = startPxY + hoverY - particle.rise * canvasH * 0.26f * lift
        // 飘得越高越淡，底部新涌出的粒子保持明亮，整体呈现“边生边散”的流动感。
        val fadeOut = 1f - smoothStep(0.22f, 1f, lift)
        val alpha = emerge * fadeOut * particle.brightness
        if (alpha <= 0.035f) continue
        val colorIndex = particle.colorIndex % paletteSize
        val alphaIndex = (alpha * AlphaBuckets).toInt().coerceIn(0, AlphaBuckets - 1)
        val index = ((colorIndex * SizeBucketCount + particle.sizeIndex) * AlphaBuckets) + alphaIndex
        localBuffers.add(index, x, y)
        if (particle.star && lift < 0.55f) {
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
        // 第一遍：冷银蓝柔光晕（把白色星尘托出来）；第二遍：星白 / 冰蓝锐利高光芯。
        for (pass in 0..1) {
            for (colorIndex in 0 until ColorBucketCount) {
                val coreColor = paletteArgb[colorIndex]
                val glowColor = haloArgb[colorIndex]
                for (sizeIndex in 0 until SizeBucketCount) {
                    val diameter = DustDiametersDp[sizeIndex] * unit
                    nativePaint.strokeWidth = if (pass == 0) diameter * 3.2f else diameter
                    for (alphaIndex in 0 until AlphaBuckets) {
                        val index = (colorIndex * SizeBucketCount + sizeIndex) * AlphaBuckets + alphaIndex
                        val count = localBuffers.counts[index]
                        if (count <= 0) continue
                        val baseAlpha = (alphaIndex + 0.5f) / AlphaBuckets
                        val rgb = if (pass == 0) glowColor else coreColor
                        val alpha = if (pass == 0) baseAlpha * 0.30f else baseAlpha
                        nativePaint.color = (rgb and 0x00FFFFFF) or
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
        val color = Color(0xFFFFFFFF).copy(alpha = 0.68f * (1f - progress).coerceIn(0f, 1f))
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