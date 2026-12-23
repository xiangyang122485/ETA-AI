package io.github.mangi.eta.agent.display

import io.github.mangi.eta.agent.display.MirrorTouchMapping.map
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 映射屏的触点换算。
 *
 * 判据取自"用户看得见的那张图"：他点图的正中，虚拟屏被点到的就得是那块屏的正中；
 * 他点在黑边上，就该什么都没有——夹到边缘是更糟的结果，因为那一会点中画面角落里的控件，
 * 而用户看不出自己点过。
 */
class MirrorTouchMappingTest {

    private val full = 1_080
    private val tall = 2_400

    @Test
    fun `the centre of the picture is the centre of the display`() {
        val point = map(
            touchX = 500f, touchY = 1000f,
            boxWidth = 1000f, boxHeight = 2000f,
            frameWidth = full, frameHeight = tall,
            targetWidth = full, targetHeight = tall,
        )
        assertEquals(540f, point?.x!!, 0.5f)
        assertEquals(1200f, point.y, 0.5f)
    }

    @Test
    fun `a downsampled picture still maps to real display pixels`() {
        // 取帧缩到半尺寸（540×1200），屏本身还是 1080×2400：触点要按同样的比例放大回去。
        val point = map(
            touchX = 500f, touchY = 1000f,
            boxWidth = 1000f, boxHeight = 2000f,
            frameWidth = 540, frameHeight = 1200,
            targetWidth = full, targetHeight = tall,
        )
        assertEquals(540f, point?.x!!, 0.5f)
        assertEquals(1200f, point.y, 0.5f)
    }

    @Test
    fun `the letterbox band above the picture maps to nothing`() {
        // 取景框比画面宽得多：画面按高度撑满，左右各留一条黑边。
        val boxWidth = 2000f
        val boxHeight = 2000f
        val scale = boxHeight / tall            // 0.8333：按高度算
        val drawnWidth = full * scale           // 900
        val offsetX = (boxWidth - drawnWidth) / 2f
        assertNull(
            map(
                touchX = offsetX - 10f, touchY = 1000f,
                boxWidth = boxWidth, boxHeight = boxHeight,
                frameWidth = full, frameHeight = tall,
                targetWidth = full, targetHeight = tall,
            ),
        )
        // 紧贴画面左缘之内一个像素，就落在屏的 0 列附近。
        val inside = map(
            touchX = offsetX + 1f, touchY = 1000f,
            boxWidth = boxWidth, boxHeight = boxHeight,
            frameWidth = full, frameHeight = tall,
            targetWidth = full, targetHeight = tall,
        )
        assertEquals(1f / scale, inside?.x!!, 0.5f)
        assertEquals(1200f, inside.y, 0.5f)
    }

    @Test
    fun `a touch below the picture maps to nothing`() {
        // 取景框比画面更高：上下留黑边，点在下面那条边上不算数。
        val boxWidth = 1080f
        val boxHeight = 3000f
        val scale = boxWidth / full            // 1.0：按宽度算
        val offsetY = (boxHeight - tall * scale) / 2f
        assertNull(
            map(
                touchX = 540f, touchY = offsetY + tall + 1f,
                boxWidth = boxWidth, boxHeight = boxHeight,
                frameWidth = full, frameHeight = tall,
                targetWidth = full, targetHeight = tall,
            ),
        )
    }

    @Test
    fun `the far edge belongs to the last pixel, not to the next display`() {
        // 这个取景框左右各留 50px 黑边：能算进画面的最右一列在 950 之内。
        val last = map(
            touchX = 949f, touchY = 1999f,
            boxWidth = 1000f, boxHeight = 2000f,
            frameWidth = full, frameHeight = tall,
            targetWidth = full, targetHeight = tall,
        )
        assertEquals(1079f, last?.x!!, 1f)
        assertEquals(2399f, last.y, 1f)
        assertNull(
            map(
                touchX = 999f, touchY = 1000f,
                boxWidth = 1000f, boxHeight = 2000f,
                frameWidth = full, frameHeight = tall,
                targetWidth = full, targetHeight = tall,
            ),
        )
    }

    @Test
    fun `an unusable geometry maps to nothing instead of guessing`() {
        assertNull(map(10f, 10f, 0f, 2000f, full, tall, full, tall))
        assertNull(map(10f, 10f, 1000f, 0f, full, tall, full, tall))
        assertNull(map(10f, 10f, 1000f, 2000f, 0, tall, full, tall))
        assertNull(map(10f, 10f, 1000f, 2000f, full, tall, full, 0))
    }

    @Test
    fun `a swipe maps both ends`() {
        val from = map(500f, 1500f, 1000f, 2000f, full, tall, full, tall)
        val to = map(500f, 700f, 1000f, 2000f, full, tall, full, tall)
        // 向上滑：画面里从下往上，屏上也是从下往上。
        assertEquals(true, (to?.y ?: 0f) < (from?.y ?: 0f))
        assertEquals(1800f, from?.y!!, 1f)
        assertEquals(840f, to?.y!!, 1f)
    }
}
