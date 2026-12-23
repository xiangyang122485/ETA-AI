package io.github.mangi.eta.agent.display

/**
 * 映射屏上"用户点的那一下"换算成虚拟屏自己的像素。
 *
 * 界面里是一张按 `ContentScale.Fit` 铺进取景框的画面：取景框与画面比例不可能完全一致，
 * 上下（或左右）总会留出黑边，而系统要的是那块屏的真实像素坐标。少了这一步换算，
 * 用户点的是取景框的中心，代理屏上被点到的却是偏上的另一个控件。
 *
 * 落在黑边上的触点返回 null——**不许就近夹到画面边缘**：夹上去的那一下会点到画面角落里
 * 一个用户根本没想点的控件，而用户看不出区别，只会觉得代理屏自己乱动。
 */
internal object MirrorTouchMapping {

    /** 换算后的一个触点：单位是那块虚拟屏的真实像素。 */
    internal data class Point(val x: Float, val y: Float)

    /**
     * [frameWidth]/[frameHeight] 是**界面里这张位图**的尺寸（取帧时可能已经缩样），
     * [targetWidth]/[targetHeight] 是那块屏的真实尺寸——两者不一样时按比例换算回去，
     * 所以观看页缩到半屏也不会让触点算歪。
     *
     * [boxWidth]/[boxHeight] 是取景框在界面上的实际像素大小。
     */
    internal fun map(
        touchX: Float,
        touchY: Float,
        boxWidth: Float,
        boxHeight: Float,
        frameWidth: Int,
        frameHeight: Int,
        targetWidth: Int,
        targetHeight: Int,
    ): Point? {
        if (boxWidth <= 0f || boxHeight <= 0f || frameWidth <= 0 || frameHeight <= 0 ||
            targetWidth <= 0 || targetHeight <= 0
        ) {
            return null
        }
        val scale = minOf(boxWidth / frameWidth, boxHeight / frameHeight)
        val drawnWidth = frameWidth * scale
        val drawnHeight = frameHeight * scale
        val offsetX = (boxWidth - drawnWidth) / 2f
        val offsetY = (boxHeight - drawnHeight) / 2f
        val inFrameX = (touchX - offsetX) / scale
        val inFrameY = (touchY - offsetY) / scale
        if (inFrameX < 0f || inFrameY < 0f || inFrameX >= frameWidth.toFloat() || inFrameY >= frameHeight.toFloat()) {
            return null
        }
        return Point(
            x = inFrameX * targetWidth / frameWidth,
            y = inFrameY * targetHeight / frameHeight,
        )
    }
}
