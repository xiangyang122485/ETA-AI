package io.github.mangi.eta.ui.screens.tools

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 旧帧什么时候可以放手。
 *
 * 回收早了会让 Compose 画到一张已回收的位图——那是直接崩溃，不是掉一帧；回收晚了这页会攒下一排
 * 整屏图。两个条件（被足够多新帧取代 + 闲够时间）各挡一头，所以两头都要有反例。
 */
class VirtualScreenViewerRecycleTest {

    private val settle = RECYCLE_SETTLE_MS
    private val keep = RECYCLE_AFTER_NEWER_FRAMES

    @Test
    fun `nothing goes while the queue is shorter than the keep window`() {
        val retired = listOf(0L, 1_000L, 2_000L, 3_000L)
        // 只留队首后面不足 3 张：还没到"绝不可能还在被画"的下界，一张都不许多。
        assertEquals(0, settledRecycleCount(retired.take(keep), 10_000L))
    }

    @Test
    fun `time alone does not release a frame that is still the newest`() {
        // 页面卡了很久没取帧：队首闲了 10 秒，但它后面没有 3 张新帧，可能还在渲染队列里。
        assertEquals(0, settledRecycleCount(listOf(0L, 1L, 2L), 10_000L))
    }

    @Test
    fun `enough newer frames alone does not release a frame that is still fresh`() {
        val retired = List(keep + 1) { it.toLong() }
        assertEquals(0, settledRecycleCount(retired, retired[0] + settle - 1))
    }

    @Test
    fun `both conditions met releases from the head`() {
        val retired = List(keep + 1) { (it * 1_000).toLong() }
        assertEquals(1, settledRecycleCount(retired, retired[0] + settle))
    }

    @Test
    fun `a stalled queue releases everything it has earned`() {
        val retired = List(keep + 4) { (it * 1_000).toLong() }
        // 队首早就闲够，队尾那张刚被取代：能放的只有前面闲够的那几张。
        assertEquals(retired.size - keep, settledRecycleCount(retired, retired.last() + settle))
    }

    @Test
    fun `an empty or single-frame queue never releases the frame on screen`() {
        assertEquals(0, settledRecycleCount(emptyList(), 10_000L))
        assertEquals(0, settledRecycleCount(listOf(0L), 10_000L))
    }
}
