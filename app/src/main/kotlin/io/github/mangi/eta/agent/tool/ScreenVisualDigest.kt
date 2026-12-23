package io.github.mangi.eta.agent.tool

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import io.github.mangi.eta.agent.model.provider.AgentModelClient

/**
 * 纯图形界面的变化判定：节点树没有文字时（Canvas、WebView、视频、地图），
 * 树逐节点相同也可能什么都没动，或者反过来画面已经翻了页而树信息没变。
 *
 * 做法是把画面缩到 384px 以内、转成 8x8 灰度差分布指纹（dHash），两次指纹的汉明距离
 * 不超过阈值即视为同一画面。只比指纹，不下发图片；状态栏时钟等小面积变化不会把整屏判成变化。
 */
internal object ScreenVisualDigest {
    const val MAX_EDGE = 384

    /** 64 位指纹里允许变化的位数：覆盖时钟、信号、轻微动画。 */
    const val SAME_DISTANCE = 8

    private const val GRID_WIDTH = 9
    private const val GRID_HEIGHT = 8

    enum class Verdict { SAME, CHANGED, UNKNOWN }

    data class Comparison(val verdict: Verdict, val digest: String)

    fun compute(image: AgentModelClient.ModelImage): String? {
        val bitmap = decode(image) ?: return null
        return try {
            compute(bitmap)
        } finally {
            bitmap.recycle()
        }
    }

    fun compute(bitmap: Bitmap): String {
        val small = Bitmap.createScaledBitmap(bitmap, GRID_WIDTH, GRID_HEIGHT, true)
        val pixels = IntArray(GRID_WIDTH * GRID_HEIGHT)
        small.getPixels(pixels, 0, GRID_WIDTH, 0, 0, GRID_WIDTH, GRID_HEIGHT)
        if (small !== bitmap) small.recycle()
        var bits = 0L
        var allWhite = true
        var allBlack = true
        for (row in 0 until GRID_HEIGHT) {
            var previous = luminance(pixels[row * GRID_WIDTH])
            if (previous > 16) allBlack = false
            if (previous < 239) allWhite = false
            for (column in 1 until GRID_WIDTH) {
                val current = luminance(pixels[row * GRID_WIDTH + column])
                if (current > 16) allBlack = false
                if (current < 239) allWhite = false
                bits = bits shl 1
                if (current > previous) bits = bits or 1L
                previous = current
            }
        }
        // 纯黑或纯白的指纹没有任何判别力（截图失败、全屏遮挡），不能拿来判"没变"。
        if (allWhite || allBlack) return EMPTY_SCREEN_DIGEST
        return java.lang.Long.toHexString(bits)
    }

    fun compare(previous: String?, current: String): Verdict = when {
        previous == null -> Verdict.UNKNOWN
        previous == EMPTY_SCREEN_DIGEST || current == EMPTY_SCREEN_DIGEST -> Verdict.UNKNOWN
        distance(previous, current) <= SAME_DISTANCE -> Verdict.SAME
        else -> Verdict.CHANGED
    }

    /** 返回 -1 表示格式非法；调用方必须按"不知道"处理，不能当 0 距离。 */
    fun distance(first: String, second: String): Int {
        val a = first.toLongOrNull(16) ?: return -1
        val b = second.toLongOrNull(16) ?: return -1
        return java.lang.Long.bitCount(a xor b)
    }

    private fun luminance(pixel: Int): Int {
        val r = (pixel shr 16) and 0xFF
        val g = (pixel shr 8) and 0xFF
        val b = pixel and 0xFF
        return (r * 299 + g * 587 + b * 114) / 1000
    }

    private fun decode(image: AgentModelClient.ModelImage): Bitmap? {
        val reference = image.reference
        val marker = reference.indexOf("base64,", ignoreCase = true)
        if (marker < 0) return null
        val raw = runCatching {
            Base64.decode(reference.substring(marker + "base64,".length), Base64.DEFAULT)
        }.getOrNull() ?: return null
        if (raw.isEmpty()) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(raw, 0, raw.size, bounds)
        val edge = maxOf(bounds.outWidth, bounds.outHeight)
        val sample = if (edge > MAX_EDGE) {
            Integer.highestOneBit(edge / MAX_EDGE).coerceAtLeast(1)
        } else {
            1
        }
        return runCatching {
            BitmapFactory.decodeByteArray(raw, 0, raw.size, BitmapFactory.Options().apply { inSampleSize = sample })
        }.getOrNull()
    }

    private const val EMPTY_SCREEN_DIGEST = "empty"
}