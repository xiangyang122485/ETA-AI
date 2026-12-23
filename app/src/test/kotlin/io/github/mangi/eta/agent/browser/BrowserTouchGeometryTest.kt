package io.github.mangi.eta.agent.browser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BrowserTouchGeometryTest {
    @Test
    fun `css 坐标按像素比换算成视图像素`() {
        val point = BrowserTouchGeometry.toViewPixels(
            cssX = 100.0,
            cssY = 200.0,
            devicePixelRatio = 3.0,
            viewWidth = 1080,
            viewHeight = 2400,
        )

        assertEquals(300f, point?.x)
        assertEquals(600f, point?.y)
    }

    @Test
    fun `小数像素比同样换算`() {
        val point = BrowserTouchGeometry.toViewPixels(
            cssX = 10.0,
            cssY = 20.0,
            devicePixelRatio = 2.625,
            viewWidth = 1080,
            viewHeight = 2400,
        )

        assertEquals(26.25f, point?.x)
        assertEquals(52.5f, point?.y)
    }

    @Test
    fun `超出视图的点被拒绝`() {
        assertNull(
            "x 换算后正好等于视图宽度，落在右边界外",
            BrowserTouchGeometry.toViewPixels(360.0, 100.0, 3.0, 1080, 2400),
        )
        assertNull(BrowserTouchGeometry.toViewPixels(100.0, 800.0, 3.0, 1080, 2400))
    }

    @Test
    fun `负坐标被拒绝`() {
        assertNull(BrowserTouchGeometry.toViewPixels(-1.0, 100.0, 3.0, 1080, 2400))
        assertNull(BrowserTouchGeometry.toViewPixels(100.0, -0.5, 3.0, 1080, 2400))
    }

    @Test
    fun `像素比不可用时拒绝换算`() {
        assertNull(BrowserTouchGeometry.toViewPixels(10.0, 10.0, 0.0, 1080, 2400))
        assertNull(BrowserTouchGeometry.toViewPixels(10.0, 10.0, Double.NaN, 1080, 2400))
        assertNull(BrowserTouchGeometry.toViewPixels(10.0, 10.0, Double.POSITIVE_INFINITY, 1080, 2400))
    }

    @Test
    fun `视图尺寸未知时拒绝换算`() {
        assertNull(BrowserTouchGeometry.toViewPixels(10.0, 10.0, 3.0, 0, 2400))
        assertNull(BrowserTouchGeometry.toViewPixels(10.0, 10.0, 3.0, 1080, 0))
    }

    @Test
    fun `坐标不是有限数时拒绝换算`() {
        assertNull(BrowserTouchGeometry.toViewPixels(Double.NaN, 10.0, 3.0, 1080, 2400))
        assertNull(BrowserTouchGeometry.toViewPixels(10.0, Double.NEGATIVE_INFINITY, 3.0, 1080, 2400))
    }
}
