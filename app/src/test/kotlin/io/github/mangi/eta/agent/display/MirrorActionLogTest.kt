package io.github.mangi.eta.agent.display

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 观看页「操作记录」的两条规矩。
 *
 * 一是**记什么**：最新在最前、只留 [MirrorActionLog.MAX_ENTRIES] 条，并且每行都带着"落在哪一块屏"。
 * 二是**不许记什么**：落点判不准就一条都不写。屏号会被复用，所以只比号不够——
 * 上一世那几条记录要是能出现在新屏的列表里，这一页就在编故事。
 */
class MirrorActionLogTest {

    private fun ledger(
        displayId: Int = 69,
        pid: Int = 8921,
        state: String = "holding",
        updatedOffsetMs: Long = 0,
    ): AdbDisplayState {
        val now = System.currentTimeMillis()
        return requireNotNull(
            AdbDisplayState.parse(
                JSONObject()
                    .put("version", AdbDisplayHost.PROTOCOL_VERSION)
                    .put("state", state)
                    .put("pid", pid)
                    .put("uid", 2000)
                    .put("name", "eta-vd-main")
                    .put("width", 1080)
                    .put("height", 2400)
                    .put("density_dpi", 480)
                    .put("display_id", displayId)
                    .put("trusted", 1)
                    .put("flags_applied", 83009)
                    .put("deadline_epoch_ms", now + 120_000)
                    .put("updated_epoch_ms", now - updatedOffsetMs)
                    .toString(),
            ),
        )
    }

    @Test
    fun aKnownHolderAndMatchingDisplayMakeATarget() {
        val now = System.currentTimeMillis()
        assertEquals(
            MirrorScreenTarget(displayId = 69, holderPid = 8921),
            MirrorScreenTargets.of(69, ledger(), now),
        )
    }

    @Test
    fun noLedgerAndNoScreenRecordNothing() {
        val now = System.currentTimeMillis()
        assertNull(MirrorScreenTargets.of(69, null, now))
        // 主屏（0 号）不是这块虚拟屏，代理在主屏上动的东西不许进这一页。
        assertNull(MirrorScreenTargets.of(0, ledger(), now))
        assertNull(MirrorScreenTargets.of(null, ledger(), now))
    }

    @Test
    fun aLandedDisplayThatIsNotTheOneWeHoldRecordsNothing() {
        // 正在降载到主屏、或者那块屏根本不是本功能建的：号对不上就是不认识，宁可不记。
        assertNull(
            MirrorScreenTargets.of(
                landedDisplayId = 70,
                ledger = ledger(displayId = 69),
                nowEpochMs = System.currentTimeMillis(),
            ),
        )
    }

    @Test
    fun aStoppedHolderRecordsNothing() {
        assertNull(
            MirrorScreenTargets.of(
                landedDisplayId = 69,
                ledger = ledger(state = "stopped"),
                nowEpochMs = System.currentTimeMillis(),
            ),
        )
    }

    @Test
    fun aHolderPastItsHeartbeatWindowStopsNewRows() {
        val dead = ledger(updatedOffsetMs = AdbDisplayState.ALIVE_WINDOW_MS + 1)
        assertNull(MirrorScreenTargets.of(69, dead, System.currentTimeMillis()))
    }

    @Test
    fun newestRowComesFirstAndFailuresStayListed() {
        val target = MirrorScreenTarget(displayId = 101, holderPid = 4001)
        MirrorActionLog.record(MirrorActionActor.AI, "tap", ok = true, target = target)
        MirrorActionLog.record(MirrorActionActor.MANUAL, "swipe", ok = false, target = target)
        val rows = MirrorActionLog.entriesFor(target)
        assertEquals(2, rows.size)
        assertEquals(MirrorActionActor.MANUAL, rows.first().actor)
        assertEquals("swipe", rows.first().action)
        assertEquals(false, rows.first().ok)
        assertEquals("tap", rows.last().action)
    }

    @Test
    fun theListKeepsTheNewestHundredAndDropsTheOldest() {
        val target = MirrorScreenTarget(displayId = 102, holderPid = 4002)
        repeat(MirrorActionLog.MAX_ENTRIES + 5) { index ->
            MirrorActionLog.record(MirrorActionActor.AI, "tap_$index", ok = true, target = target)
        }
        val rows = MirrorActionLog.entriesFor(target)
        assertEquals(MirrorActionLog.MAX_ENTRIES, rows.size)
        assertEquals("tap_${MirrorActionLog.MAX_ENTRIES + 4}", rows.first().action)
        assertEquals("tap_5", rows.last().action)
    }

    @Test
    fun aReusedDisplayIdWithANewHolderDoesNotShowTheOldRows() {
        val previous = MirrorScreenTarget(displayId = 103, holderPid = 5001)
        val current = MirrorScreenTarget(displayId = 103, holderPid = 5002)
        MirrorActionLog.record(MirrorActionActor.AI, "tap", ok = true, target = previous)
        assertEquals(1, MirrorActionLog.entriesFor(previous).size)
        assertEquals(emptyList<MirrorActionEntry>(), MirrorActionLog.entriesFor(current))
    }

    @Test
    fun anUnresolvableTargetWritesNoRowAtAll() {
        MirrorActionLog.record(MirrorActionActor.AI, "tap", ok = true, target = null)
        assertEquals(emptyList<MirrorActionEntry>(), MirrorActionLog.entriesFor(MirrorScreenTarget(104, 6001)))
    }
}
