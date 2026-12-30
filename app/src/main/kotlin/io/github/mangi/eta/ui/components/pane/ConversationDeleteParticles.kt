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
import androidx.compose.runtime.MutableState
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
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import java.util.Random
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 鸿蒙 7“沉浸光感”式删除星尘（经本地浏览器原型逐帧验证）：
 * 银白 / 极浅冰蓝细尘 + 极淡中性炭灰星云暗底，反向上升漩涡。
 *
 * 性能版（r204）改动：
 *  · 正弦三角函数表（2048 项）替换每颗每帧 4 次 sin/cos；
 *  · 粒子模板只生成一次（后台预热），删除时零生成、零 GC；
 *  · 极坐标在后台线程一次性预算，避免首帧卡顿；
 *  · 计数排序后单块 FloatArray 批量 drawPoints，无每桶扩容/复制；
 *  · 最小号星尘跳过柔光晕层（约 68% 粒子），减少三分之一以上 overdraw；
 *  · 星芒改为原生 canvas.drawLine，无 Offset/Color 分配；
 *  · 被删行/消息的裁剪进度改为按 key 独立 State，不再因全局进度表变化
 *    让整个侧栏/聊天列表每帧批量重绘。
 */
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
    private val dissolveStates = HashMap<String, MutableState<Float>>()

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

    /** 每个被删条目独立持有自己的裁剪进度 State，只有它自己订阅、重绘。 */
    fun dissolveState(key: String): MutableState<Float> =
        dissolveStates.getOrPut(key) { mutableStateOf(0f) }

    fun releaseDissolveState(key: String, state: MutableState<Float>) {
        if (dissolveStates[key] === state) dissolveStates.remove(key)
    }

    fun dissolveFor(key: String): Float = dissolveStates[key]?.value ?: 0f

    internal fun setDissolve(key: String?, value: Float) {
        if (key == null) return
        dissolveStates.getOrPut(key) { mutableStateOf(0f) }.value = value.coerceIn(0f, 1f)
    }

    internal fun clearDissolve(key: String?) {
        if (key != null) dissolveStates[key]?.value = 0f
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
private const val StarAlphaBuckets = 8
private const val MistColorCount = 2
private const val MistSizeCount = 2
private const val MistAlphaBuckets = 6
private const val StarBucketCount = StarColorCount * StarSizeCount * StarAlphaBuckets
private const val MistBucketCount = MistColorCount * MistSizeCount * MistAlphaBuckets
private const val MaxStars = 24000
private const val MaxMist = 3600
private const val MaxSparkles = 128

// ---------- 三角函数表：把每颗每帧的 4 次 sin/cos 换成整数索引查表 ----------
private const val SinTableSize = 2048
private const val SinTableMask = SinTableSize - 1
private const val QuarterTurn = SinTableSize / 4
private val SinTable = FloatArray(SinTableSize) { i ->
    sin(i.toDouble() / SinTableSize * 2.0 * PI).toFloat()
}

/** turns = 角度 / 2π，可为负；整数截断误差 < 1/2048 圈，对单颗星尘不可见。 */
private inline fun sinTurns(turns: Float): Float =
    SinTable[(turns * SinTableSize).toInt() and SinTableMask]

private inline fun cosTurns(turns: Float): Float =
    SinTable[((turns * SinTableSize).toInt() + QuarterTurn) and SinTableMask]

private const val InvTwoPi = 1f / (2f * PI.toFloat())
private const val WobbleXTurns = 7.2f * InvTwoPi
private const val WobbleYTurns = 5.4f * InvTwoPi

private const val StarKindMaskColor = 1 shl 4
private const val StarKindSizeMask = 0x0F

private val MistBaseArgb = intArrayOf(
    android.graphics.Color.rgb(42, 47, 58),
    android.graphics.Color.rgb(72, 76, 86),
)
private val StarBaseArgb = intArrayOf(
    android.graphics.Color.WHITE,
    android.graphics.Color.rgb(224, 240, 255),
)
private val StarCoreBucketArgb = IntArray(StarBucketCount) { index ->
    val color = index / (StarSizeCount * StarAlphaBuckets)
    val ai = index % StarAlphaBuckets
    withAlpha(StarBaseArgb[color], (ai + 0.5f) / StarAlphaBuckets)
}
private val StarHaloBucketArgb = IntArray(StarBucketCount) { index ->
    val ai = index % StarAlphaBuckets
    withAlpha(android.graphics.Color.WHITE, ((ai + 0.5f) / StarAlphaBuckets) * 0.30f)
}
private val MistBucketArgb = IntArray(MistBucketCount) { index ->
    val color = index / (MistSizeCount * MistAlphaBuckets)
    val ai = index % MistAlphaBuckets
    withAlpha(MistBaseArgb[color], (ai + 0.5f) / MistAlphaBuckets)
}

/** 粒子模板：全局只生成一次（后台预热），每次删除直接复用原始数组，零对象、零 GC。 */
internal class DeleteDustTemplate private constructor() {
    val starStartX = FloatArray(MaxStars)
    val starStartY = FloatArray(MaxStars)
    val starDelay = FloatArray(MaxStars)
    val starLife = FloatArray(MaxStars)
    val starSpinTurns = FloatArray(MaxStars)
    val starGrow = FloatArray(MaxStars)
    val starPhaseTurns = FloatArray(MaxStars)
    val starJitter = FloatArray(MaxStars)
    val starBrightness = FloatArray(MaxStars)
    val starKind = IntArray(MaxStars) // low 4 bits: sizeIndex, bit 4: colorIndex

    val mistStartX = FloatArray(MaxMist)
    val mistStartY = FloatArray(MaxMist)
    val mistDelay = FloatArray(MaxMist)
    val mistLife = FloatArray(MaxMist)
    val mistSpinTurns = FloatArray(MaxMist)
    val mistGrow = FloatArray(MaxMist)
    val mistPhaseTurns = FloatArray(MaxMist)
    val mistJitter = FloatArray(MaxMist)
    val mistBrightness = FloatArray(MaxMist)
    val mistKind = IntArray(MaxMist) // low 4 bits: sizeIndex, bit 4: colorIndex

    init {
        val random = Random(778899L)
        fun edgePlacement(): FloatArray {
            val edgeRoll = random.nextFloat()
            return if (edgeRoll < 0.18f) {
                floatArrayOf(random.nextFloat(), 0.94f + random.nextFloat() * 0.06f)
            } else if (edgeRoll < 0.32f) {
                when (random.nextInt(3)) {
                    0 -> floatArrayOf(random.nextFloat() * 0.03f, random.nextFloat())
                    1 -> floatArrayOf(0.97f + random.nextFloat() * 0.03f, random.nextFloat())
                    else -> floatArrayOf(random.nextFloat(), random.nextFloat() * 0.03f)
                }
            } else {
                floatArrayOf(random.nextFloat(), random.nextFloat())
            }
        }

        fun fillCommon(
            index: Int, sx: Float, sy: Float,
            startX: FloatArray, startY: FloatArray, delay: FloatArray, life: FloatArray,
            spinTurns: FloatArray, grow: FloatArray, phaseTurns: FloatArray, jitter: FloatArray,
        ) {
            val baseDelay = 0.004f + (1f - sy) * 0.40f
            val d = (baseDelay + random.nextFloat() * 0.02f).coerceIn(0f, 0.43f)
            startX[index] = sx
            startY[index] = sy
            delay[index] = d
            life[index] = (0.52f + random.nextFloat() * 0.22f).coerceAtMost(1f - d - 0.015f)
            val lane = sin(sx * 7.0f + (random.nextFloat() - 0.5f) * 0.6f)
            spinTurns[index] = -(1.05f + lane * 0.52f) * InvTwoPi
            grow[index] = 0.16f + random.nextFloat() * 0.28f
            phaseTurns[index] = random.nextFloat()
            jitter[index] = (random.nextFloat() - 0.5f) * 1.4f
        }

        for (i in 0 until MaxStars) {
            val pos = edgePlacement()
            fillCommon(i, pos[0], pos[1], starStartX, starStartY, starDelay, starLife,
                starSpinTurns, starGrow, starPhaseTurns, starJitter)
            val sizeRoll = random.nextFloat()
            val sizeIndex = when {
                sizeRoll < 0.68f -> 0
                sizeRoll < 0.94f -> 1
                sizeRoll < 0.997f -> 2
                else -> 3
            }
            val colorIndex = if (random.nextFloat() < 0.92f) 0 else 1
            starKind[i] = sizeIndex or (colorIndex shl 4)
            starBrightness[i] = 0.94f + random.nextFloat() * 0.06f
        }
        for (i in 0 until MaxMist) {
            val pos = edgePlacement()
            fillCommon(i, pos[0], pos[1], mistStartX, mistStartY, mistDelay, mistLife,
                mistSpinTurns, mistGrow, mistPhaseTurns, mistJitter)
            val sizeIndex = if (random.nextFloat() < 0.55f) 0 else 1
            val colorIndex = if (random.nextFloat() < 0.45f) 0 else 1
            mistKind[i] = sizeIndex or (colorIndex shl 4)
            mistBrightness[i] = 0.050f + random.nextFloat() * 0.075f
        }
    }

    companion object {
        val shared: DeleteDustTemplate by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { DeleteDustTemplate() }
    }
}

/** 预分配缓冲：临时坐标 + 计数排序 + 单块扁平坐标，整段动画零分配。 */
internal class DeleteDustBuffers {
    val starTmpX = FloatArray(MaxStars)
    val starTmpY = FloatArray(MaxStars)
    val starBucketOf = ByteArray(MaxStars)
    val starFlat = FloatArray(MaxStars * 2)
    val starCounts = IntArray(StarBucketCount)
    val starOffsets = IntArray(StarBucketCount)
    val starCursor = IntArray(StarBucketCount)

    val mistTmpX = FloatArray(MaxMist)
    val mistTmpY = FloatArray(MaxMist)
    val mistBucketOf = ByteArray(MaxMist)
    val mistFlat = FloatArray(MaxMist * 2)
    val mistCounts = IntArray(MistBucketCount)
    val mistOffsets = IntArray(MistBucketCount)
    val mistCursor = IntArray(MistBucketCount)

    val sparkleIndices = IntArray(MaxSparkles)
    var sparkleCount = 0

    fun reset() {
        starCounts.fill(0, 0, StarBucketCount)
        mistCounts.fill(0, 0, MistBucketCount)
        sparkleCount = 0
    }
}

/** 每颗粒子相对漩涡中心的初始极坐标只算一次（后台线程预算）。 */
internal class DeleteDustGeometry {
    var starR0 = FloatArray(0); private set
    var starThetaTurns = FloatArray(0); private set
    var mistR0 = FloatArray(0); private set
    var mistThetaTurns = FloatArray(0); private set
    private var lastBounds: Rect? = null
    private var lastVortexX = Float.NaN
    private var lastVortexY = Float.NaN
    private var lastStarCount = -1
    private var lastMistCount = -1

    fun prepare(
        template: DeleteDustTemplate,
        starCount: Int,
        mistCount: Int,
        bounds: Rect,
        vortexX: Float,
        vortexY: Float,
    ) {
        if (lastBounds == bounds && lastVortexX == vortexX && lastVortexY == vortexY &&
            lastStarCount == starCount && lastMistCount == mistCount && starR0.size >= starCount
        ) {
            return
        }
        if (starR0.size < starCount) {
            starR0 = FloatArray(starCount)
            starThetaTurns = FloatArray(starCount)
        }
        if (mistR0.size < mistCount) {
            mistR0 = FloatArray(mistCount)
            mistThetaTurns = FloatArray(mistCount)
        }
        val w = bounds.width
        val h = bounds.height
        for (i in 0 until starCount) {
            val dx = bounds.left + template.starStartX[i] * w - vortexX
            val dy = bounds.top + template.starStartY[i] * h - vortexY
            starR0[i] = hypot(dx, dy)
            starThetaTurns[i] = atan2(dy, dx) * InvTwoPi
        }
        for (i in 0 until mistCount) {
            val dx = bounds.left + template.mistStartX[i] * w - vortexX
            val dy = bounds.top + template.mistStartY[i] * h - vortexY
            mistR0[i] = hypot(dx, dy)
            mistThetaTurns[i] = atan2(dy, dx) * InvTwoPi
        }
        lastBounds = bounds
        lastVortexX = vortexX
        lastVortexY = vortexY
        lastStarCount = starCount
        lastMistCount = mistCount
    }
}

@Composable
internal fun DeleteParticleHost(
    controller: DeleteParticleController,
    modifier: Modifier = Modifier,
) {
    // 后台预热模板，避免第一次删除时才生成 2.7 万颗粒子造成掉帧。
    LaunchedEffect(Unit) {
        withContext(Dispatchers.Default) { DeleteDustTemplate.shared }
    }
    val bursts = controller.bursts
    if (bursts.isEmpty()) return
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
    var hostSize by remember { mutableStateOf(IntSize.Zero) }
    val dustBuffers = remember { DeleteDustBuffers() }
    val dustGeometry = remember { DeleteDustGeometry() }
    val dustPaint = remember {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }
    }
    val density = LocalDensity.current.density
    val starCount = if (request.expansive) MaxStars else 20000
    val mistCount = if (request.expansive) MaxMist else 3000
    val template = remember { DeleteDustTemplate.shared }

    val bounds = remember(request.id, request.bounds, hostOrigin, hostSize) {
        if (hostSize.width <= 0 || hostSize.height <= 0) {
            null
        } else {
            when {
                request.expansive -> Rect(
                    hostSize.width * 0.05f,
                    hostSize.height * 0.22f,
                    hostSize.width * 0.95f,
                    hostSize.height * 0.80f,
                )
                request.bounds != null -> Rect(
                    request.bounds.left - hostOrigin.x,
                    request.bounds.top - hostOrigin.y,
                    request.bounds.right - hostOrigin.x,
                    request.bounds.bottom - hostOrigin.y,
                )
                else -> Rect(
                    hostSize.width * 0.03f,
                    hostSize.height * 0.10f,
                    hostSize.width * 0.97f,
                    hostSize.height * 0.66f,
                )
            }
        }
    }
    var geometryReady by remember { mutableStateOf(false) }
    LaunchedEffect(request.id, bounds) {
        val b = bounds ?: return@LaunchedEffect
        geometryReady = false
        withContext(Dispatchers.Default) {
            val vortexX = b.left + b.width * 0.5f
            val vortexY = b.top - b.height * 0.25f - 13f * density
            dustGeometry.prepare(template, starCount, mistCount, b, vortexX, vortexY)
        }
        geometryReady = true
    }

    LaunchedEffect(request.id) {
        try {
            progress.animateTo(
                targetValue = 1f,
                animationSpec = tween(durationMillis = request.durationMillis, easing = LinearEasing),
            ) { controller.setDissolve(request.anchorKey, value) }
        } finally {
            // 保留 dissolve=1（内容保持不可见），等条目真正从列表移除时由 DisposableEffect 释放，
            // 避免“动画结束→删除数据”之间裁剪归零导致内容闪现一帧。
            controller.remove(request.id)
        }
    }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .onGloballyPositioned { coordinates ->
                hostOrigin = coordinates.positionInWindow()
                val nextSize = coordinates.size
                if (nextSize != hostSize) hostSize = nextSize
            },
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val b = bounds ?: return@Canvas
            if (!geometryReady) return@Canvas
            drawConversationDeleteBurst(
                template = template,
                starCount = starCount,
                mistCount = mistCount,
                progress = progress.value,
                bounds = b,
                buffers = dustBuffers,
                geometry = dustGeometry,
                paint = dustPaint,
                unit = 1f.dp.toPx(),
            )
        }
    }
}

private inline fun smoothStep(edge0: Float, edge1: Float, value: Float): Float {
    if (edge1 <= edge0) return if (value >= edge1) 1f else 0f
    val t = ((value - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
}

internal fun DrawScope.drawConversationDeleteBurst(
    template: DeleteDustTemplate,
    starCount: Int,
    mistCount: Int,
    progress: Float,
    bounds: Rect,
    buffers: DeleteDustBuffers,
    geometry: DeleteDustGeometry,
    paint: Paint,
    unit: Float = 1f.dp.toPx(),
) {
    if (progress <= 0f || bounds.width <= 0f || bounds.height <= 0f) return
    buffers.reset()

    // 漩涡中心：卡片正上方约 1/4 卡高处；反向涡旋 + 持续上浮，避免右侧粉尘下坠。
    val vortexX = bounds.left + bounds.width * 0.5f
    val vortexY = bounds.top - bounds.height * 0.25f - 13f * unit

    val risePerAge = 206.7f * unit
    val fallPerAge2 = 30.0f * unit
    val radiusGrow = 8.6f * unit
    val wobbleX = 8.0f * unit
    val wobbleY = 5.3f * unit
    val jitterX = 7.3f * unit
    val jitterY = 3.3f * unit

    val starTmpX = buffers.starTmpX
    val starTmpY = buffers.starTmpY
    val starBucketOf = buffers.starBucketOf
    val starCounts = buffers.starCounts
    var starWritten = 0
    for (i in 0 until starCount) {
        val delay = template.starDelay[i]
        if (progress <= delay) continue
        val age = (progress - delay) / template.starLife[i]
        if (age >= 1f) continue
        val emerge = smoothStep(0f, 0.07f, age)
        if (emerge <= 0f) continue
        val spinTurns = template.starSpinTurns[i]
        val angleTurns = geometry.starThetaTurns[i] + spinTurns * age
        val radius = geometry.starR0[i] * (0.90f + template.starGrow[i] * age * 0.9f) + radiusGrow * age
        val phaseTurns = template.starPhaseTurns[i]
        val jitter = template.starJitter[i]
        val wob = sinTurns(age * WobbleXTurns + phaseTurns) * wobbleX * age + jitter * jitterX * age
        val wob2 = cosTurns(age * WobbleYTurns + phaseTurns) * wobbleY * age + jitter * jitterY * age
        val x = vortexX + cosTurns(angleTurns) * radius + wob
        val y = vortexY + sinTurns(angleTurns) * radius - risePerAge * age - fallPerAge2 * age * age + wob2
        val fade = 1f - smoothStep(0.55f, 1f, age)
        val alpha = template.starBrightness[i] * emerge * fade
        if (alpha <= 0.015f) continue
        val kind = template.starKind[i]
        val sizeIndex = kind and StarKindSizeMask
        val colorIndex = (kind and StarKindMaskColor) ushr 4
        val ai = (alpha * StarAlphaBuckets).toInt().coerceIn(0, StarAlphaBuckets - 1)
        val bucket = (colorIndex * StarSizeCount + sizeIndex) * StarAlphaBuckets + ai
        starTmpX[starWritten] = x
        starTmpY[starWritten] = y
        starBucketOf[starWritten] = bucket.toByte()
        starCounts[bucket] += 1
        if (sizeIndex == 3 && age < 0.45f && buffers.sparkleCount < MaxSparkles) {
            buffers.sparkleIndices[buffers.sparkleCount++] = starWritten
        }
        starWritten += 1
    }

    val mistTmpX = buffers.mistTmpX
    val mistTmpY = buffers.mistTmpY
    val mistBucketOf = buffers.mistBucketOf
    val mistCounts = buffers.mistCounts
    var mistWritten = 0
    for (i in 0 until mistCount) {
        val delay = template.mistDelay[i]
        if (progress <= delay) continue
        val age = (progress - delay) / template.mistLife[i]
        if (age >= 1f) continue
        val emerge = smoothStep(0f, 0.07f, age)
        if (emerge <= 0f) continue
        val angleTurns = geometry.mistThetaTurns[i] + template.mistSpinTurns[i] * age
        val radius = geometry.mistR0[i] * (0.90f + template.mistGrow[i] * age * 0.9f) + radiusGrow * age
        val phaseTurns = template.mistPhaseTurns[i]
        val jitter = template.mistJitter[i]
        val wob = sinTurns(age * WobbleXTurns + phaseTurns) * wobbleX * age + jitter * jitterX * age
        val wob2 = cosTurns(age * WobbleYTurns + phaseTurns) * wobbleY * age + jitter * jitterY * age
        val x = vortexX + cosTurns(angleTurns) * radius + wob
        val y = vortexY + sinTurns(angleTurns) * radius - risePerAge * age - fallPerAge2 * age * age + wob2
        val fade = 1f - smoothStep(0.55f, 1f, age)
        val alpha = template.mistBrightness[i] * emerge * fade
        if (alpha <= 0.015f) continue
        val kind = template.mistKind[i]
        val sizeIndex = kind and StarKindSizeMask
        val colorIndex = (kind and StarKindMaskColor) ushr 4
        val ai = (alpha * MistAlphaBuckets).toInt().coerceIn(0, MistAlphaBuckets - 1)
        val bucket = (colorIndex * MistSizeCount + sizeIndex) * MistAlphaBuckets + ai
        mistTmpX[mistWritten] = x
        mistTmpY[mistWritten] = y
        mistBucketOf[mistWritten] = bucket.toByte()
        mistCounts[bucket] += 1
        mistWritten += 1
    }

    // 计数排序：按桶把坐标压进单块扁平数组，drawPoints 直接按切片提交。
    val starOffsets = buffers.starOffsets
    val starCursor = buffers.starCursor
    var running = 0
    for (b in 0 until StarBucketCount) {
        starOffsets[b] = running
        starCursor[b] = running
        running += starCounts[b]
    }
    val starFlat = buffers.starFlat
    for (j in 0 until starWritten) {
        val b = starBucketOf[j].toInt() and 0xFF
        val pos = starCursor[b]
        starCursor[b] = pos + 1
        starFlat[pos * 2] = starTmpX[j]
        starFlat[pos * 2 + 1] = starTmpY[j]
    }
    val mistOffsets = buffers.mistOffsets
    val mistCursor = buffers.mistCursor
    running = 0
    for (b in 0 until MistBucketCount) {
        mistOffsets[b] = running
        mistCursor[b] = running
        running += mistCounts[b]
    }
    val mistFlat = buffers.mistFlat
    for (j in 0 until mistWritten) {
        val b = mistBucketOf[j].toInt() and 0xFF
        val pos = mistCursor[b]
        mistCursor[b] = pos + 1
        mistFlat[pos * 2] = mistTmpX[j]
        mistFlat[pos * 2 + 1] = mistTmpY[j]
    }

    drawIntoCanvas { composeCanvas ->
        val nativeCanvas = composeCanvas.nativeCanvas
        // 1) 星云暗底：大而淡的中性炭灰圆点，叠出柔和暗底让白色星尘显形。
        for (colorIndex in 0 until MistColorCount) {
            for (sizeIndex in 0 until MistSizeCount) {
                val base = (colorIndex * MistSizeCount + sizeIndex) * MistAlphaBuckets
                paint.strokeWidth = MistDiametersDp[sizeIndex] * unit
                for (ai in 0 until MistAlphaBuckets) {
                    val b = base + ai
                    val count = mistCounts[b]
                    if (count <= 0) continue
                    paint.color = MistBucketArgb[b]
                    nativeCanvas.drawPoints(mistFlat, mistOffsets[b] * 2, count * 2, paint)
                }
            }
        }
        // 2) 星尘柔光晕：只给中/大号星尘，小号星尘光晕肉眼不可见，直接跳过省 overdraw。
        for (colorIndex in 0 until StarColorCount) {
            for (sizeIndex in 1 until StarSizeCount) {
                val base = (colorIndex * StarSizeCount + sizeIndex) * StarAlphaBuckets
                paint.strokeWidth = StarDiametersDp[sizeIndex] * unit * 1.9f
                for (ai in 0 until StarAlphaBuckets) {
                    val b = base + ai
                    val count = starCounts[b]
                    if (count <= 0) continue
                    paint.color = StarHaloBucketArgb[b]
                    nativeCanvas.drawPoints(starFlat, starOffsets[b] * 2, count * 2, paint)
                }
            }
        }
        // 3) 星尘高光芯：锐利、高亮，白 / 极浅冰蓝。
        for (colorIndex in 0 until StarColorCount) {
            for (sizeIndex in 0 until StarSizeCount) {
                val base = (colorIndex * StarSizeCount + sizeIndex) * StarAlphaBuckets
                paint.strokeWidth = StarDiametersDp[sizeIndex] * unit
                for (ai in 0 until StarAlphaBuckets) {
                    val b = base + ai
                    val count = starCounts[b]
                    if (count <= 0) continue
                    paint.color = StarCoreBucketArgb[b]
                    nativeCanvas.drawPoints(starFlat, starOffsets[b] * 2, count * 2, paint)
                }
            }
        }
        // 极少量星芒，用极细短十字线点一下，不做放射炸点。
        val sparkleAlpha = (0.78f * (1f - progress).coerceIn(0f, 1f))
        if (sparkleAlpha > 0.02f && buffers.sparkleCount > 0) {
            val ray = 2.2f * unit
            paint.strokeWidth = 0.34f * unit
            paint.color = withAlpha(android.graphics.Color.WHITE, sparkleAlpha)
            val sparkles = buffers.sparkleIndices
            for (s in 0 until buffers.sparkleCount) {
                val idx = sparkles[s]
                val x = starTmpX[idx]
                val y = starTmpY[idx]
                nativeCanvas.drawLine(x - ray, y, x + ray, y, paint)
                nativeCanvas.drawLine(x, y - ray, x, y + ray, paint)
            }
        }
    }
}

private inline fun withAlpha(rgb: Int, alpha: Float): Int {
    val a = (alpha.coerceIn(0f, 1f) * 255f + 0.5f).toInt().coerceIn(0, 255)
    return (rgb and 0x00FFFFFF) or (a shl 24)
}
