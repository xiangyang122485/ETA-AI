package io.github.mangi.eta.agent.tool

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 滚轮选择器（时间、日期、地区这类一格一格转的）的读值与算格算法，和怎么转无关。
 *
 * 移植自 Mika（Apache-2.0，Copyright 2026 wangzan101）的 `core/.../cap/phone/WheelMath.kt`：
 * https://github.com/wangzan101/Mika 提交 399b4b0。许可全文见
 * `app/src/main/assets/licenses/mika-WheelMath-Apache-2.0.txt`。
 *
 * 「前进」指滚轮上的值往后走（下面那一项转到中间）；实际是变大还是变小由读回来的值校正。
 */
internal object AgentWheelMath {
    private val ONLY_NUMBER = Regex("""^-?\d{1,6}$""")
    private val LEADING_NUMBER = Regex("""^\D{0,3}?(\d{1,6})(?!\d)""")
    private val DIGITS = Regex("""(?<!\d)\d{1,6}(?!\d)""")

    /** 一项的文字里把值和状态词（「已选中」「selected」……）、单位隔开的标点。 */
    private val SEPARATORS = Regex("""[,，、:：;；|/()（）\[\]【】<>《》·•]+""")

    /** 比较文字用：去空白、全角数字换半角、忽略大小写。 */
    fun normalize(value: String): String = buildString {
        for (c in value.trim()) when {
            c.isWhitespace() -> Unit
            c in '０'..'９' -> append('0' + (c - '０'))
            else -> append(c.lowercaseChar())
        }
    }

    /**
     * 显示文字里的整数："09" → 9，"9时"/"9 点" → 9，"2026年" → 2026，"第3周" → 3；
     * 无障碍名字常在值前后带状态词（"已选中，21"、"Selected, 21"），整段只有一个数时就是它。
     */
    fun number(value: String?): Int? {
        val text = value?.let(::normalize)?.ifEmpty { null } ?: return null
        if (ONLY_NUMBER.matches(text)) return text.toIntOrNull()
        DIGITS.findAll(text).toList().singleOrNull()?.let { return it.value.toIntOrNull() }
        return LEADING_NUMBER.find(text)?.groupValues?.get(1)?.toIntOrNull()
    }

    /** 按标点切开的几段（已 normalize）："已选中，21" → [已选中, 21]。 */
    fun segments(value: String): List<String> =
        normalize(value).split(SEPARATORS).filter { it.isNotEmpty() }

    /** 报给模型的值：名字带状态词时只留值那一段；切不出唯一一段带数字的就不猜，原样返回。 */
    fun clean(label: String?): String? {
        val text = label?.trim()?.ifEmpty { null } ?: return null
        val parts = text.split(SEPARATORS).map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.size < 2) return text
        return parts.filter { part -> part.any { it.isDigit() || it in '０'..'９' } }.singleOrNull() ?: text
    }

    /** 目标本身就是一个数（「9」「09」「２０２６」），而不是带数字的文字。 */
    fun numericTarget(target: String): Int? =
        normalize(target).takeIf(ONLY_NUMBER::matches)?.toIntOrNull()

    /**
     * 此刻显示的 [shown] 是不是要的 [target]：目标是纯数字时按数比（"09" 就是 "9"，"40分" 就是 "40"）；
     * 否则文字相同，或显示的（或按标点切开的某一段）以目标开头/结尾（「北京市」对「北京」）。
     */
    fun matches(shown: String?, target: String): Boolean {
        val text = shown?.let(::normalize)?.ifEmpty { null } ?: return false
        val wanted = normalize(target).ifEmpty { return false }
        numericTarget(target)?.let { return number(text) == it }
        fun affix(candidate: String) = candidate == wanted || candidate.startsWith(wanted) || candidate.endsWith(wanted)
        return affix(text) || segments(text).any(::affix)
    }

    /**
     * 从上到下看得到的几项估出循环长度：数字里出现一次「往下变小」（…58 59 00 01…），
     * 循环长度 = 断点前的最大值 − 断点后的最小值 + 1；看不出循环为 null。
     */
    fun modulus(visible: List<String>): Int? {
        val numbers = visible.map { number(it) ?: return null }
        if (numbers.size < 2) return null
        val drops = (1 until numbers.size).filter { numbers[it] < numbers[it - 1] }
        if (drops.size != 1) return null
        val drop = drops.single()
        return (numbers.subList(0, drop).max() - numbers.subList(drop, numbers.size).min() + 1)
            .takeIf { it >= 2 }
    }

    /** 从 [current] 到 [target] 要往数大的那边走几格（负数往小的那边）：循环长度已知时取近的一边。 */
    fun distance(current: Int, target: Int, modulus: Int?): Int {
        val delta = target - current
        if (modulus == null || modulus < 2) return delta
        val wrapped = ((delta % modulus) + modulus) % modulus
        return if (wrapped <= modulus / 2) wrapped else wrapped - modulus
    }

    /** 数从 [before] 变成 [after] 走了几格（循环长度已知时 59→0 是 +1 不是 −59）。 */
    fun moved(before: String?, after: String?, modulus: Int?): Int? {
        val from = number(before) ?: return null
        val to = number(after) ?: return null
        return distance(from, to, modulus)
    }

    /** 一格多高：相邻几项中心的间距取中位数；不到两项、间距太小为 null。 */
    fun itemHeight(centers: List<Int>): Int? {
        val sorted = centers.sorted()
        val gaps = (1 until sorted.size).map { sorted[it] - sorted[it - 1] }.filter { it > 2 }
        if (gaps.isEmpty()) return null
        return gaps.sorted()[gaps.size / 2]
    }

    /**
     * 选中的那一项：只有一项标着选中就是它；各项都带着自己的高度时，取自己的上下范围盖住中线 [centerY] 的那一项；
     * 否则按中心离中线最近的找，离得超过大半格为 -1。
     */
    fun selectedIndex(items: List<Item>, centerY: Int, itemHeight: Int?): Int {
        items.indices.filter { items[it].selected }.singleOrNull()?.let { return it }
        if (items.isNotEmpty() && items.all { it.height > 0 }) {
            return items.indices
                .filter { abs(items[it].centerY - centerY) * 2 <= items[it].height }
                .minByOrNull { abs(items[it].centerY - centerY) } ?: -1
        }
        return selected(items.map { it.centerY }, centerY, itemHeight)
    }

    /** 中线 [centerY] 上的那一项的下标：中心离中线最近的；离得超过大半格为 -1。 */
    fun selected(centers: List<Int>, centerY: Int, itemHeight: Int?): Int {
        val best = centers.indices.minByOrNull { abs(centers[it] - centerY) } ?: return -1
        if (itemHeight != null && abs(centers[best] - centerY) > itemHeight * 0.75) return -1
        return best
    }

    /**
     * 要往前转几格才到（负数往后）：目标就在看得到的几项里时按位置差算（下面的是前进）；
     * 目标和选中的都是数字时按数差算（看得出循环就走近的一边）；都不行为 null。
     */
    fun stepsTo(
        visible: List<String>,
        selectedIndex: Int,
        target: String,
        increasingForward: Boolean = true,
        knownModulus: Int? = null,
    ): Int? {
        if (selectedIndex !in visible.indices) return null
        visible.indexOfFirst { matches(it, target) }.takeIf { it >= 0 }?.let { return it - selectedIndex }
        val wanted = numericTarget(target) ?: return null
        val current = number(visible[selectedIndex]) ?: return null
        val delta = distance(current, wanted, modulus(visible) ?: knownModulus)
        return if (increasingForward) delta else -delta
    }

    /** 滚轮里看得到的一项：文字和中心（像素）；[selected] 无障碍标着选中；[height] 它自己有多高（不知道为 0）。 */
    data class Item(
        val text: String,
        val centerX: Int,
        val centerY: Int,
        val selected: Boolean = false,
        val height: Int = 0,
    )

    /**
     * 一个能竖着滚的容器看上去是不是滚轮，宁可漏认不错认：三到九项、每项都是短的值、互不相同，
     * 都在容器横向的正中（偏离不到宽度的 15%），从上到下等距排着（最大间距不到最小的 1.5 倍）。
     */
    fun looksLikeWheel(items: List<Item>, left: Int, right: Int): Boolean {
        if (items.size !in 3..9 || right <= left) return false
        val texts = items.map { normalize(it.text) }
        if (texts.any { it.isEmpty() || it.length > MAX_ITEM_CHARS }) return false
        if (texts.toSet().size != texts.size) return false
        val middle = (left + right) / 2.0
        if (items.any { abs(it.centerX - middle) > (right - left) * 0.15 }) return false
        val centers = items.map { it.centerY }
        if (centers.zipWithNext().any { (above, below) -> below <= above }) return false
        val gaps = centers.zipWithNext { above, below -> below - above }
        return gaps.max() < gaps.min() * 1.5
    }

    /** 拖了 [dragged] 像素实际转过 [moved] 格：一格实际多高；没转为 null。 */
    fun calibrated(dragged: Int, moved: Int): Int? =
        if (moved == 0) null else abs((dragged.toDouble() / moved).roundToInt()).takeIf { it > 2 }

    private const val MAX_ITEM_CHARS = 8
}

/**
 * 按「往前/往后滚」转滚轮时的下一步：每批之后把读回的值交进来，它说再往哪边滚几下，或停。
 * 一下转过的不一定是一格，所以每批之后按读回的值重算。
 */
internal class AgentWheelSteps(
    private val target: String,
    private val cap: Int = 60,
    private val burst: Int = 3,
) {
    sealed interface Step {
        data object Done : Step

        /** 往 [forward] 那边滚 [count] 下。 */
        data class Act(val forward: Boolean, val count: Int) : Step

        /**
         * 停下：[reason] 为 at_end（到头了，目标不在这一边）、not_moving（滚了不动）、cap（滚了太多下）、
         * overshoot（一下不止一格，停不准）、unknown_value（读不出值）。
         */
        data class Stop(val reason: String) : Step
    }

    /** 到目前为止滚了几下。 */
    var actions: Int = 0
        private set

    private val numeric = AgentWheelMath.numericTarget(target)
    private var increasingForward = true
    private var calibrated = false
    private var modulus: Int? = null
    private var last: String? = null
    private var lastAct: Step.Act? = null
    private var reversals = 0
    private var scanForward = true
    private var scanReversed = false

    /** 刚才那批之后：此刻选中的值 [current] 和看得到的几项 [visible]（从上到下）。 */
    fun next(current: String?, visible: List<String> = emptyList()): Step {
        if (AgentWheelMath.matches(current, target)) return Step.Done
        if (current == null) return Step.Stop("unknown_value")
        AgentWheelMath.modulus(visible)?.let { modulus = it }
        val previous = lastAct
        val unchanged = previous != null && current == last
        if (actions >= cap) return Step.Stop("cap")
        if (numeric != null && AgentWheelMath.number(current) != null) {
            if (previous != null) {
                if (unchanged) return Step.Stop(if (modulus != null) "not_moving" else "at_end")
                val moved = AgentWheelMath.moved(last, current, modulus)
                if (!calibrated && moved != null && moved != 0) {
                    calibrated = true
                    if ((moved > 0) != previous.forward) increasingForward = false
                }
            }
            val delta = AgentWheelMath.distance(AgentWheelMath.number(current)!!, numeric, modulus)
                .let { if (increasingForward) it else -it }
            val forward = delta > 0
            val turned = previous != null && forward != previous.forward
            if (turned && ++reversals > 3) return Step.Stop("overshoot")
            val count = if (turned) 1 else minOf(abs(delta), burst)
            return act(forward, count.coerceAtMost(cap - actions), current)
        }
        val selected = visible.indexOfFirst { it == current }
        val at = visible.indexOfFirst { AgentWheelMath.matches(it, target) }
        if (selected >= 0 && at >= 0) {
            return act(at > selected, minOf(abs(at - selected), burst, cap - actions), current)
        }
        if (unchanged) {
            if (scanReversed) return Step.Stop("at_end")
            scanReversed = true
            scanForward = !scanForward
        }
        return act(scanForward, 1, current)
    }

    private fun act(forward: Boolean, count: Int, current: String?): Step {
        val step = Step.Act(forward, count.coerceAtLeast(1))
        last = current
        lastAct = step
        actions += step.count
        return step
    }
}

/**
 * 拖动着转滚轮（应用自己画的、不能无障碍滚的）时的下一步：每次拖完把读回的这一列交进来，它说再拖几格、怎么拖，或停。
 */
internal class AgentWheelDrags(
    private val target: String,
    rowHeight: Int,
    private val maxMoves: Int = 6,
    private val maxStill: Int = 3,
) {
    sealed interface Step {
        data object Done : Step

        /** 拖过 [steps] 格（正数手指往上 = 前进），距离再乘 [boost]；[slow] 慢拖不甩。 */
        data class Drag(val steps: Int, val boost: Double, val slow: Boolean) : Step

        /** 停下：[reason] 为 at_end、not_moving、not_reached（转了几轮没到）、unknown_value。 */
        data class Stop(val reason: String) : Step
    }

    /** 一格多高（像素）：先按看得到的几项估，转动后按实际转过的格数校准。 */
    var itemHeight: Int = rowHeight.coerceAtLeast(1)
        private set

    private val numeric = AgentWheelMath.numericTarget(target)
    private var started = false
    private var increasingForward = true
    private var directionKnown = false
    private var modulus: Int? = null
    private var last: String? = null
    private var lastDrag: Step.Drag? = null
    private var lastScanning = false
    private var scanForward = true
    private var scanReversed = false
    private var moves = 0
    private var still = 0

    /**
     * 刚才那次拖动之后：这一列从上到下的几项 [items]、选中项下标 [selected]、各自中心纵坐标 [centers]，
     * 和手指实际走过的像素 [dragged]（往上为正；第一次调时还没拖过，给 0）。
     */
    fun next(items: List<String>, selected: Int, centers: List<Int> = emptyList(), dragged: Int = 0): Step {
        val current = items.getOrNull(selected)
        if (AgentWheelMath.matches(current, target)) return Step.Done
        if (items.isEmpty()) return Step.Stop("unknown_value")
        if (!started) {
            started = true
            AgentWheelMath.itemHeight(centers)?.let { itemHeight = it }
        }
        AgentWheelMath.modulus(items)?.let { modulus = it }
        val previous = lastDrag
        if (previous != null) {
            if (current != last) {
                still = 0
                moves++
                val moved = AgentWheelMath.moved(last, current, modulus)
                if (moved != null && moved != 0) {
                    if (!directionKnown && numeric != null) {
                        directionKnown = true
                        if ((moved > 0) != (dragged > 0)) increasingForward = false
                    }
                    AgentWheelMath.calibrated(dragged, moved)?.let { itemHeight = it }
                }
            } else if (atEnd(items, selected, forward = previous.steps > 0)) {
                if (!lastScanning || scanReversed) return Step.Stop("at_end")
                scanReversed = true
                scanForward = !scanForward
            } else {
                still++
            }
        }
        if (still >= maxStill) return Step.Stop("not_moving")
        if (moves >= maxMoves) return Step.Stop("not_reached")
        val planned = AgentWheelMath.stepsTo(items, selected, target, increasingForward, modulus)
        if (planned == 0) return Step.Stop("not_reached")
        lastScanning = planned == null
        val steps = planned ?: ((items.size - 1).coerceAtLeast(1) * if (scanForward) 1 else -1)
        last = current
        val boost = if (abs(steps) <= 1) 1.0 + BOOST * still else 1.0
        return Step.Drag(steps, boost, slow = still % 2 == 0).also { lastDrag = it }
    }

    /** 看不出循环、往要去的那边已经没有项了。 */
    private fun atEnd(items: List<String>, selected: Int, forward: Boolean): Boolean {
        if (modulus != null || items.size < 2 || selected !in items.indices) return false
        return if (forward) selected == items.lastIndex else selected == 0
    }

    private companion object {
        const val BOOST = 0.6
    }
}
