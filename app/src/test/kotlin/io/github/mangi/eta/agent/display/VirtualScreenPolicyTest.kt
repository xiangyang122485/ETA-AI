package io.github.mangi.eta.agent.display

import io.github.mangi.eta.data.model.VirtualScreenSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 续期、对齐与档位的判据。这几条判错的后果都是静默的：多续一次等于白敲 adb，
 * 少续一次等于屏在代理干活干到一半时自己消失；该关不关则是一块没人用的屏一直占着他的手机。
 */
class VirtualScreenPolicyTest {

    private fun state(
        deadlineEpochMs: Long,
        updatedOffsetMs: Long = 0,
        holding: Boolean = true,
        displayId: Int = 69,
        pid: Int = 8921,
    ): AdbDisplayState = AdbDisplayState(
        state = if (holding) "holding" else "expired",
        pid = pid,
        displayId = displayId,
        name = "eta-vd-main",
        width = 1080,
        height = 2400,
        densityDpi = 480,
        trusted = 1,
        deadlineEpochMs = deadlineEpochMs,
        updatedEpochMs = System.currentTimeMillis() - updatedOffsetMs,
        flagsApplied = 83009,
        flagsSkipped = "",
        error = "",
    )

    @Test
    fun renewsOnlyOnceTheWindowIsNearlyUsedUp() {
        val now = System.currentTimeMillis()
        val twentyMinutes = VirtualScreenSettings(enabled = true, idleTimeoutMinutes = 20)
        // 窗口 1200s：还剩满 900s（四分之三）不续，掉到四分之三以下才续。
        assertFalse(VirtualScreenPolicy.needsRenew(state(now + 1_200_000), twentyMinutes, now))
        assertFalse(VirtualScreenPolicy.needsRenew(state(now + 900_000), twentyMinutes, now))
        assertTrue(VirtualScreenPolicy.needsRenew(state(now + 899_000), twentyMinutes, now))
        assertTrue(VirtualScreenPolicy.needsRenew(state(now + 1_000), twentyMinutes, now))
    }

    @Test
    fun discardModeStillGetsAnInRunWindow() {
        val now = System.currentTimeMillis()
        val discard = VirtualScreenSettings(enabled = true, idleTimeoutMinutes = 0)
        // 「用完即弃」不能拿 0 去续期：那等于一边用一边把屏抽掉。运行中的窗口取下限 90 秒。
        assertEquals(
            VirtualScreenPolicy.IN_RUN_MINIMUM_HOLD_SECONDS,
            VirtualScreenPolicy.effectiveHoldSeconds(discard),
        )
        val windowMs = VirtualScreenPolicy.effectiveHoldSeconds(discard) * 1000L
        assertFalse(VirtualScreenPolicy.needsRenew(state(now + windowMs), discard, now))
        assertTrue(VirtualScreenPolicy.needsRenew(state(now + windowMs / 2), discard, now))
        // 比它长的档位不受下限影响：用户的 20 分钟不该被夹成 90 秒。
        assertEquals(
            1_200,
            VirtualScreenPolicy.effectiveHoldSeconds(VirtualScreenSettings(idleTimeoutMinutes = 20)),
        )
    }

    @Test
    fun discardIsJudgedFromTheUserSettingNotTheInRunFloor() {
        assertTrue(VirtualScreenPolicy.isDiscardAfterRun(VirtualScreenSettings(idleTimeoutMinutes = 0)))
        assertFalse(
            "运行中的 90 秒下限不算「用完即弃」：那是为了不打断这次运行",
            VirtualScreenPolicy.isDiscardAfterRun(VirtualScreenSettings(idleTimeoutMinutes = 10)),
        )
    }

    @Test
    fun useOfTheScreenIsEvidenceEnoughToRenew() {
        val now = System.currentTimeMillis()
        val settings = VirtualScreenSettings(enabled = true, idleTimeoutMinutes = 20)
        assertFalse(VirtualScreenPolicy.needsRenew(null, settings, now))
        assertFalse(VirtualScreenPolicy.needsRenew(state(now + 1_000, holding = false), settings, now))
        assertTrue(
            "账本快照的心跳旧了不能挡住续期：调用方刚刚在这块屏上取到树，屏活着有直接证据。" +
                "实测 d75 就是被这条心跳判成\"死了\"而没人续期，在代理干活干到一半时到期消失",
            VirtualScreenPolicy.needsRenew(
                state(now + 1_000, updatedOffsetMs = AdbDisplayState.ALIVE_WINDOW_MS + 1),
                settings,
                now,
            ),
        )
    }

    @Test
    fun renewPushesTheWindowOnTheSameScreen() {
        val now = System.currentTimeMillis()
        val extended = state(now + 1_000)
        val deadline = now + 300_000
        val same = VirtualScreenPolicy.applyRenewedDeadline(extended, extended, deadline)
        assertEquals(
            "同一块屏：续期成功要把窗口推满，否则这 2 秒里每次动作都再发一条命令",
            deadline,
            same?.deadlineEpochMs,
        )
        assertEquals("推的只许是时间，屏号与持有者不能变", 69, same?.displayId)
        assertEquals(8921, same?.pid)
    }

    @Test
    fun renewKeepsAShutteredScreenOutOfTheLedger() {
        val now = System.currentTimeMillis()
        assertNull(
            "屏已经关掉了：续期回执不许把它写回账本，那会让看门狗以为屏还在而不重建",
            VirtualScreenPolicy.applyRenewedDeadline(null, state(now + 1_000), now + 300_000),
        )
    }

    @Test
    fun renewDoesNotOverwriteANewGenerationOfDisplay() {
        val now = System.currentTimeMillis()
        val extended = state(now + 1_000)
        val recreated = state(now + 200_000, displayId = 71)
        assertEquals(
            "期间重建了一块新屏（屏号换了）：拿旧快照整份写回会把新屏号盖掉，" +
                "之后动作会发到一块不存在或已被复用的屏上",
            recreated,
            VirtualScreenPolicy.applyRenewedDeadline(recreated, extended, now + 300_000),
        )
        val newHolder = state(now + 200_000, pid = 9100)
        assertEquals(
            "同一块屏号换了持有者也一样不许盖：pid 是判活的对象，盖错了 kill -0 认的是别人的进程",
            newHolder,
            VirtualScreenPolicy.applyRenewedDeadline(newHolder, extended, now + 300_000),
        )
    }

    @Test
    fun renewFollowsAWindowShorterThanTheLedger() {
        val now = System.currentTimeMillis()
        assertEquals(
            "账本窗口比这次续的更长也要跟着改短：设备侧 `hold N` 是重置成 now+N，" +
                "留着旧的大窗口就是屏真到期了我们还以为有富余（d75 那一类）",
            now + 300_000,
            VirtualScreenPolicy.applyRenewedDeadline(
                ledger = state(now + 500_000),
                extended = state(now + 1_000),
                deadlineEpochMs = now + 300_000,
            )?.deadlineEpochMs,
        )
    }

    @Test
    fun alignsTheLedgerWithTheDeviceAtBoot() {
        val alive = state(System.currentTimeMillis() + 600_000)
        assertEquals(AdbDisplayReconcile.CLOSE, VirtualScreenPolicy.reconcile(alive, enabled = false))
        assertEquals(AdbDisplayReconcile.ADOPT, VirtualScreenPolicy.reconcile(alive, enabled = true))
        assertEquals("屏早没了就别敲 adb", AdbDisplayReconcile.NONE, VirtualScreenPolicy.reconcile(null, false))
        assertEquals(AdbDisplayReconcile.NONE, VirtualScreenPolicy.reconcile(state(0L, holding = false), true))
        assertEquals(AdbDisplayReconcile.NONE, VirtualScreenPolicy.reconcile(state(600_000, holding = false), false))
        val staleHeartbeat = state(600_000, updatedOffsetMs = AdbDisplayState.ALIVE_WINDOW_MS + 1)
        assertEquals(
            "开关被关掉时账本快照旧不算理由：宁可多发一条 stop，也不把用户明确不许留的屏留下",
            AdbDisplayReconcile.CLOSE,
            VirtualScreenPolicy.reconcile(staleHeartbeat, false),
        )
        assertEquals(
            "心跳断了又不许建屏：这里只做对齐，重建是 ensure 的活",
            AdbDisplayReconcile.NONE,
            VirtualScreenPolicy.reconcile(staleHeartbeat, true),
        )
    }

    @Test
    fun refusesToGuessGeometryFromIncompleteReadings() {
        assertEquals(AdbDisplayGeometry(1080, 2400, 480), VirtualScreenPolicy.geometryOrNull(1080 to 2400, 480))
        assertNull(VirtualScreenPolicy.geometryOrNull(null, 480))
        assertNull("读不到密度就不能建：尺寸对但 dpi 错，代理按 dp 算的坐标会整体缩放", VirtualScreenPolicy.geometryOrNull(1080 to 2400, null))
        assertNull(VirtualScreenPolicy.geometryOrNull(1080 to 2400, 0))
    }

    @Test
    fun resolutionScalesShrinkPixelsAndDensityTogether() {
        assertEquals(AdbDisplayGeometry(1080, 2400, 480), VirtualScreenPolicy.geometryOrNull(1080 to 2400, 480, 100))
        assertEquals(AdbDisplayGeometry(810, 1800, 360), VirtualScreenPolicy.geometryOrNull(1080 to 2400, 480, 75))
        assertEquals(AdbDisplayGeometry(540, 1200, 240), VirtualScreenPolicy.geometryOrNull(1080 to 2400, 480, 50))
        for (percent in intArrayOf(100, 75, 50)) {
            val geometry = VirtualScreenPolicy.geometryOrNull(1080 to 2400, 480, percent)
            // dp 尺寸三档一致 = 屏里 App 的排版和主屏一样。只缩像素不缩密度就是给用户和代理两套坐标口径。
            assertEquals(360f, geometry!!.width * 160f / geometry.densityDpi, 1f)
        }
        assertEquals(
            "认不准的档位（旧备份、手改）按最清晰那一档建屏，不猜一个中间值",
            AdbDisplayGeometry(1080, 2400, 480),
            VirtualScreenPolicy.geometryOrNull(1080 to 2400, 480, 33),
        )
    }

    @Test
    fun idleMinutesMapStraightOntoDeviceHoldSeconds() {
        assertEquals(600, VirtualScreenSettings(idleTimeoutMinutes = 10).holdSeconds)
        assertEquals(1200, VirtualScreenSettings(idleTimeoutMinutes = 20).holdSeconds)
        assertEquals(3600, VirtualScreenSettings(idleTimeoutMinutes = 60).holdSeconds)
        assertEquals("「用完即弃」必须是 0，不能被夹成一个有限时长", 0, VirtualScreenSettings(idleTimeoutMinutes = 0).holdSeconds)
        assertEquals(
            "滑条以外的数字（手改备份文件、旧版本残留）退回默认档，而默认档是「用完即弃」——认不准时选对用户手机最不伤的那一档",
            0,
            VirtualScreenSettings(idleTimeoutMinutes = 7).holdSeconds,
        )
    }
}
