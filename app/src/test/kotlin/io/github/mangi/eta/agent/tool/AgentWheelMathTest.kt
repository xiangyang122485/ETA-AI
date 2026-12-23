package io.github.mangi.eta.agent.tool

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentWheelMathTest {

    @Test
    fun numberReadsLabelsWithStatusWordsAndUnits() {
        assertEquals(9, AgentWheelMath.number("09"))
        assertEquals(9, AgentWheelMath.number("9 时"))
        assertEquals(2026, AgentWheelMath.number("2026年"))
        assertEquals(21, AgentWheelMath.number("已选中，21"))
        assertEquals(21, AgentWheelMath.number("Selected, 21"))
        assertNull(AgentWheelMath.number("北京"))
    }

    @Test
    fun cleanKeepsOnlyTheValuePart() {
        assertEquals("21", AgentWheelMath.clean("已选中，21"))
        assertEquals("21", AgentWheelMath.clean("21 (selected)"))
        assertEquals("北京市", AgentWheelMath.clean("北京市"))
        assertNull(AgentWheelMath.clean("  "))
    }

    @Test
    fun matchesComparesNumbersNumericallyAndTextByAffix() {
        assertTrue(AgentWheelMath.matches("09", "9"))
        assertTrue(AgentWheelMath.matches("已选中，21", "21"))
        assertTrue(AgentWheelMath.matches("40分", "40"))
        assertTrue(AgentWheelMath.matches("北京市", "北京"))
        assertTrue(AgentWheelMath.matches("Selected, 21", "21"))
        assertFalse(AgentWheelMath.matches("20", "21"))
        assertFalse(AgentWheelMath.matches("上海市", "北京"))
        assertFalse(AgentWheelMath.matches(null, "21"))
    }

    @Test
    fun modulusFindsCycleFromOneDrop() {
        assertEquals(60, AgentWheelMath.modulus(listOf("58", "59", "00", "01", "02")))
        assertEquals(12, AgentWheelMath.modulus(listOf("10", "11", "12", "01", "02")))
        assertNull(AgentWheelMath.modulus(listOf("1", "2", "3")))
        assertNull(AgentWheelMath.modulus(listOf("北京", "上海")))
    }

    @Test
    fun distanceTakesTheShorterWayAroundTheCycle() {
        assertEquals(1, AgentWheelMath.distance(59, 0, 60))
        assertEquals(-1, AgentWheelMath.distance(0, 59, 60))
        assertEquals(5, AgentWheelMath.distance(10, 15, 60))
        assertEquals(-5, AgentWheelMath.distance(15, 10, 60))
        assertEquals(7, AgentWheelMath.distance(3, 10, null))
    }

    @Test
    fun movedHandlesWrapAround() {
        assertEquals(1, AgentWheelMath.moved("59", "00", 60))
        assertEquals(-1, AgentWheelMath.moved("00", "59", 60))
        assertNull(AgentWheelMath.moved("上午", "下午", null))
    }

    @Test
    fun itemHeightUsesMedianGapAndIgnoresTinyGaps() {
        assertEquals(40, AgentWheelMath.itemHeight(listOf(100, 140, 180, 220)))
        assertEquals(40, AgentWheelMath.itemHeight(listOf(100, 101, 140, 180)))
        assertNull(AgentWheelMath.itemHeight(listOf(100)))
    }

    @Test
    fun selectedIndexPrefersTheFlaggedItemThenTheCenter() {
        val flagged = listOf(
            AgentWheelMath.Item("08", 100, 100),
            AgentWheelMath.Item("09", 100, 140, selected = true),
            AgentWheelMath.Item("10", 100, 180),
        )
        assertEquals(1, AgentWheelMath.selectedIndex(flagged, 100, 40))

        val plain = listOf(
            AgentWheelMath.Item("08", 100, 100),
            AgentWheelMath.Item("09", 100, 140),
            AgentWheelMath.Item("10", 100, 180),
        )
        assertEquals(1, AgentWheelMath.selectedIndex(plain, 152, 40))
        assertEquals(-1, AgentWheelMath.selectedIndex(plain, 400, 40))
    }

    @Test
    fun looksLikeWheelAcceptsCenteredEvenColumnsOnly() {
        fun column(texts: List<String>) = texts.mapIndexed { index, text ->
            AgentWheelMath.Item(text, 200, 100 + index * 40)
        }
        assertTrue(AgentWheelMath.looksLikeWheel(column(listOf("08", "09", "10")), 120, 280))
        // 靠左排的短标签不是滚轮
        assertFalse(
            AgentWheelMath.looksLikeWheel(column(listOf("08", "09", "10")).map { it.copy(centerX = 130) }, 120, 280),
        )
        // 重复值不认
        assertFalse(AgentWheelMath.looksLikeWheel(column(listOf("08", "08", "10")), 120, 280))
        // 间距不齐不认
        assertFalse(
            AgentWheelMath.looksLikeWheel(
                listOf(
                    AgentWheelMath.Item("08", 200, 100),
                    AgentWheelMath.Item("09", 200, 140),
                    AgentWheelMath.Item("10", 200, 220),
                ),
                120,
                280,
            ),
        )
    }

    @Test
    fun stepsDriveANumericCycleToTheTarget() {
        val values = (0 until 60).map { it.toString().padStart(2, '0') }
        var index = 10
        val steps = AgentWheelSteps("05", cap = 40, burst = 3)
        var actions = 0
        var result = "not_started"
        repeat(50) {
            val visible = window(values, index)
            when (val step = steps.next(visible[2], visible)) {
                AgentWheelSteps.Step.Done -> {
                    result = "done"
                    return@repeat
                }
                is AgentWheelSteps.Step.Stop -> {
                    result = step.reason
                    return@repeat
                }
                is AgentWheelSteps.Step.Act -> {
                    actions += step.count
                    index = (index + if (step.forward) step.count else -step.count + values.size) % values.size
                }
            }
        }
        assertEquals("done", result)
        assertEquals(5, index)
        assertTrue(actions > 0)
    }

    @Test
    fun stepsStopWhenTheValueDoesNotMove() {
        val values = listOf("10", "11", "12", "13", "14")
        val steps = AgentWheelSteps("30", cap = 20, burst = 2)
        var result: String? = null
        repeat(20) {
            when (val step = steps.next(values[2], values)) {
                AgentWheelSteps.Step.Done -> result = "done"
                is AgentWheelSteps.Step.Stop -> {
                    result = step.reason
                    return@repeat
                }
                is AgentWheelSteps.Step.Act -> Unit
            }
        }
        // 数字目标跳不出眼前这几项、值又不动：无循环时按到头停，有循环时按没反应停。
        assertTrue(result == "at_end" || result == "not_moving")
    }

    @Test
    fun dragsReachTheTargetByItemHeight() {
        val values = (1..20).map { it.toString() }
        var index = 2
        val drags = AgentWheelDrags("17", rowHeight = 40)
        var result = "not_started"
        repeat(20) {
            val step = drags.next(values, index, values.indices.map { 100 + it * 40 })
            when (step) {
                AgentWheelDrags.Step.Done -> {
                    result = "done"
                    return@repeat
                }
                is AgentWheelDrags.Step.Stop -> {
                    result = step.reason
                    return@repeat
                }
                is AgentWheelDrags.Step.Drag -> {
                    index = (index + step.steps).coerceIn(values.indices)
                }
            }
        }
        assertEquals("done", result)
        assertEquals(16, index)
    }

    private fun window(values: List<String>, center: Int): List<String> =
        (-2..2).map { offset -> values[(center + offset + values.size) % values.size] }
}
