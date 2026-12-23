package io.github.mangi.eta.agent.display

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 保活秒数怎么收成合法档。两条都不能含糊：0 必须照实是"用完即弃"（deadline 落在当下），
 * 偷偷把它夹成 12 小时上限就是对用户说了假话；反过来负数是传参写错，
 * 要是当成 0 就等于用一次调用把屏永久焊在别人的手机上。
 */
class AdbDisplayHostHoldTest {

    private val now = 1_780_000_000_000L

    @Test
    fun zeroMeansExpireNowNotForever() {
        assertEquals(0, AdbDisplayHost.normalizeHoldSeconds(0))
        assertEquals("0 档的 deadline 就是当下，持有者下一轮检查收屏", now, AdbDisplayHost.deadlineFor(0, now))
    }

    @Test
    fun garbageHoldFallsBackToDefaultInsteadOfForever() {
        assertEquals(AdbDisplayHost.DEFAULT_HOLD_SECONDS, AdbDisplayHost.normalizeHoldSeconds(-5))
        assertEquals(
            now + AdbDisplayHost.DEFAULT_HOLD_SECONDS * 1000L,
            AdbDisplayHost.deadlineFor(-5, now),
        )
    }

    @Test
    fun overlongHoldIsCappedAtTwelveHours() {
        assertEquals(AdbDisplayHost.MAX_HOLD_SECONDS, AdbDisplayHost.normalizeHoldSeconds(24 * 3600))
        assertEquals(
            now + AdbDisplayHost.MAX_HOLD_SECONDS * 1000L,
            AdbDisplayHost.deadlineFor(24 * 3600, now),
        )
    }

    @Test
    fun finiteHoldBecomesADeadline() {
        assertEquals(now + 600_000L, AdbDisplayHost.deadlineFor(600, now))
        assertEquals(1200, AdbDisplayHost.normalizeHoldSeconds(AdbDisplayHost.DEFAULT_HOLD_SECONDS))
    }
}
