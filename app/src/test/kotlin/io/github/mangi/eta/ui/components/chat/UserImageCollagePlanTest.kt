package io.github.mangi.eta.ui.components.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class UserImageCollagePlanTest {
    @Test
    fun pairKeepsBothImagesVisible() {
        val plan = planUserImageCollage(2)
        assertEquals(UserImageCollageStyle.Pair, plan.style)
        assertEquals(2, plan.visibleCount)
        assertEquals(0, plan.hiddenCount)
    }

    @Test
    fun triptychUsesLargeLeadAndTwoStackedCells() {
        val plan = planUserImageCollage(3)
        assertEquals(UserImageCollageStyle.Triptych, plan.style)
        assertEquals(3, plan.visibleCount)
        assertEquals(2, plan.columns)
        assertEquals(2, plan.rows)
        assertEquals(0, plan.hiddenCount)
    }

    @Test
    fun fourImagesFillTwoByTwoGrid() {
        val plan = planUserImageCollage(4)
        assertEquals(UserImageCollageStyle.Grid, plan.style)
        assertEquals(4, plan.visibleCount)
        assertEquals(0, plan.hiddenCount)
    }

    @Test
    fun extraImagesCollapseIntoBadgeCount() {
        assertEquals(1, planUserImageCollage(5).hiddenCount)
        assertEquals(6, planUserImageCollage(10).hiddenCount)
        assertEquals(4, planUserImageCollage(10).visibleCount)
    }

    @Test
    fun singleOrEmptyIsNotACollage() {
        assertThrows(IllegalArgumentException::class.java) { planUserImageCollage(1) }
        assertThrows(IllegalArgumentException::class.java) { planUserImageCollage(0) }
    }
}
