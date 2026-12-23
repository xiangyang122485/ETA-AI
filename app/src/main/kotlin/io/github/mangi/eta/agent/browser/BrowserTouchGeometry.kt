package io.github.mangi.eta.agent.browser

/**
 * CSS 视口坐标到 WebView 本地像素的换算。
 *
 * `window.devicePixelRatio` 已经包含页面缩放与屏幕密度，所以 CSS 坐标乘它就是
 * WebView 内部使用的像素坐标，不再叠加 `getScale()` 之类的二次换算。
 */
internal object BrowserTouchGeometry {
    data class Point(val x: Float, val y: Float)

    fun toViewPixels(
        cssX: Double,
        cssY: Double,
        devicePixelRatio: Double,
        viewWidth: Int,
        viewHeight: Int,
    ): Point? {
        if (!cssX.isFinite() || !cssY.isFinite()) return null
        if (!devicePixelRatio.isFinite() || devicePixelRatio <= 0.0) return null
        if (viewWidth <= 0 || viewHeight <= 0) return null
        val x = cssX * devicePixelRatio
        val y = cssY * devicePixelRatio
        if (x < 0.0 || y < 0.0 || x >= viewWidth || y >= viewHeight) return null
        return Point(x.toFloat(), y.toFloat())
    }
}
