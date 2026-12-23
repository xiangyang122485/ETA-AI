package io.github.mangi.eta.agent.display

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 观看页节拍让路的判据。
 *
 * 这一张表管的是"代理那一张截图还拿不拿得到"：撞上限不立刻慢下来，就是拿观看节奏压着系统那道
 * 全局门；加速也不能一帧好就冲回去——2026-10-26 18:54 真机第一次跑这一页，旧规则在 150↔300 之间
 * 来回抖，每一轮抖动稳定地扔掉一帧（`throttled=5 taken=5 span_ms=2383`）。
 */
class MirrorFramePaceTest {

    @Test
    fun throttledFramesDoubleUntilTheyHitTheCeiling() {
        assertEquals(300L, MirrorFramePace.next(150L, throttled = true, cleanStreak = 0))
        assertEquals(600L, MirrorFramePace.next(300L, throttled = true, cleanStreak = 3))
        assertEquals(1_200L, MirrorFramePace.next(600L, throttled = true, cleanStreak = 9))
        // 到顶之后继续撞上限也不许再往上走：那一头是"这一页基本不动了"。
        assertEquals(1_200L, MirrorFramePace.next(1_200L, throttled = true, cleanStreak = 0))
    }

    @Test
    fun cleanFramesDoNotSpeedAnythingUpUntilTheStreakIsEarned() {
        // 连着不到 RECOVER_STREAK 帧：这一档先站稳，别急着回快。
        assertEquals(600L, MirrorFramePace.next(600L, throttled = false, cleanStreak = 7))
        // 凑够了才允许往下走一步，一步只有 50ms。
        assertEquals(550L, MirrorFramePace.next(600L, throttled = false, cleanStreak = 8))
        // 再凑够也只挪一步：不许一次跳回下界去重试那个已经撞过上限的节奏。
        assertEquals(500L, MirrorFramePace.next(550L, throttled = false, cleanStreak = 8))
    }

    @Test
    fun earnedStreaksStopAtTheFloorAndNeverGoFasterThanIt() {
        assertEquals(200L, MirrorFramePace.next(250L, throttled = false, cleanStreak = 40))
        assertEquals(150L, MirrorFramePace.next(200L, throttled = false, cleanStreak = 40))
        // 已经在下界：连着拿到再多帧也不许比手感下界更快，那只是在系统那道门外排队。
        assertEquals(150L, MirrorFramePace.next(150L, throttled = false, cleanStreak = 40))
        assertEquals(150L, MirrorFramePace.next(80L, throttled = false, cleanStreak = 40))
    }

    @Test
    fun oneThrottleRestartsTheCountAndKeepsTheBackoff() {
        var pace = MirrorFramePace.BASE_INTERVAL_MS
        var streak = 0
        repeat(4) { pace = MirrorFramePace.next(pace, throttled = true, cleanStreak = streak); streak = 0 }
        assertEquals(1_200L, pace)
        // 成功一帧就把计数从 0 数起：这一段里节拍纹丝不动。
        repeat(MirrorFramePace.RECOVER_STREAK - 1) {
            assertEquals(1_200L, pace)
            pace = MirrorFramePace.next(pace, throttled = false, cleanStreak = ++streak)
        }
        assertEquals(1_200L, pace)
        pace = MirrorFramePace.next(pace, throttled = false, cleanStreak = ++streak)
        assertEquals(1_150L, pace)
        // 紧接着又撞上限：回到 2_300→封顶 1_200，而不是弹回下界去重试同一个节奏。
        assertEquals(1_200L, MirrorFramePace.next(pace, throttled = true, cleanStreak = 0))
    }
}
