package io.github.mangi.eta.agent.display

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 关屏前安置 App 的那一条判据（验收要求：进程不许自毁，也不许跳到主屏）。
 *
 * 这里钉死的是"什么时候可以拒绝收屏"。判错的两种代价都不轻：该拒绝时照关，等于当着他的面把
 * 屏里的 App 甩到主屏并抢走焦点；不该拒绝时顶回去，那块屏就多挂在别人手机上一段时间。
 */
class AdbTaskHandoffTest {

    private val failed = AdbTaskHandoff.Sink.Failed("task=123 沉底事务被拒：SecurityException")
    private val moved = AdbTaskHandoff.Sink.Moved(listOf(123))

    @Test
    fun refusesOnlyAnExplicitCloseItCouldNotMove() {
        assertEquals(
            "用户/界面主动要求关闭却搬不动：宁可不关屏，也不能把 App 甩到主屏",
            AdbTaskHandoff.Action.REFUSE,
            AdbTaskHandoff.releaseAction(AdbTaskHandoff.ReleaseReason.COMMAND_STOP, failed),
        )
        listOf(
            AdbTaskHandoff.ReleaseReason.DEADLINE_EXPIRED,
            AdbTaskHandoff.ReleaseReason.OWNER_GONE,
        ).forEach { reason ->
            assertEquals(
                "$reason 没有第二个选项：屏必须有活着的持有者，持有者一退出屏就归零",
                AdbTaskHandoff.Action.RELEASE,
                AdbTaskHandoff.releaseAction(reason, failed),
            )
        }
    }

    @Test
    fun alwaysClosesWhenTheDisplayWasEmptyOrEverythingMoved() {
        listOf(
            AdbTaskHandoff.ReleaseReason.COMMAND_STOP,
            AdbTaskHandoff.ReleaseReason.DEADLINE_EXPIRED,
            AdbTaskHandoff.ReleaseReason.OWNER_GONE,
        ).forEach { reason ->
            assertEquals(AdbTaskHandoff.Action.RELEASE, AdbTaskHandoff.releaseAction(reason, AdbTaskHandoff.Sink.NothingToMove))
            assertEquals(AdbTaskHandoff.Action.RELEASE, AdbTaskHandoff.releaseAction(reason, moved))
        }
    }

    @Test
    fun aStagingRootThatWontDeleteIsCleanupNotARefusal() {
        val withLeftover = AdbTaskHandoff.Sink.Moved(listOf(123), "deleteRootTask SecurityException")
        assertEquals(
            "任务已经落到底了，删不掉中转根只是没打扫干净：顶回去会把关屏拖成五分钟，" +
                "而界面只能说「屏里的 App 搬不出去」——那句在这种时刻是假话",
            AdbTaskHandoff.Action.RELEASE,
            AdbTaskHandoff.releaseAction(AdbTaskHandoff.ReleaseReason.COMMAND_STOP, withLeftover),
        )
    }

    @Test
    fun topOfRefusesToGuessWhenNothingDiscriminates() {
        AdbTaskHandoff.Root(3, "a.b.c", 8, visible = null, lastActiveEpochMs = 0L).let { blind ->
            assertNull(
                "visible 与 lastActiveTime 都读不到时，比较结果退化成清单顺序，而清单顺序在这台机上不随搬运变化：" +
                    "按它搬就是把用户的另一个 App 甩到他主屏上",
                AdbTaskHandoff.topOf(listOf(blind, blind.copy(taskId = 4, packageName = "d.e.f"))),
            )
        }
        val roots = listOf(
            AdbTaskHandoff.Root(5, "a.b.c", 8, visible = false, lastActiveEpochMs = 1L),
            AdbTaskHandoff.Root(6, "d.e.f", 8, visible = true, lastActiveEpochMs = 0L),
        )
        assertEquals(
            "摆在最上面那一个才配搬出去",
            6,
            AdbTaskHandoff.topOf(roots)?.taskId,
        )
        assertNull("屏里连一个包名都没有，就不是'选错'而是'没得选'", AdbTaskHandoff.topOf(emptyList()))
    }

    @Test
    fun refusalIsATimeBoxedReplyNotAnEndlessHold() {
        assertTrue(
            "顶回去之后屏还得靠 deadline 自己收：给的是「看得见提示再决定」的窗口，不是把屏焊死",
            AdbTaskHandoff.REFUSE_HOLD_MS in 1L..10L * 60L * 1_000L,
        )
    }

    @Test
    fun parsesTheRefusalMarkerSoTheUiDoesNotKillTheHolder() {
        fun status(sinkRefused: Int?, error: String): String =
            JSONObject()
                .put("version", AdbDisplayHost.PROTOCOL_VERSION)
                .put("state", "holding")
                .put("pid", 4321)
                .put("display_id", 88)
                .put("deadline_epoch_ms", System.currentTimeMillis() + 60_000)
                .put("updated_epoch_ms", System.currentTimeMillis())
                .put("error", error)
                .apply { sinkRefused?.let { put("sink_refused", it) } }
                .toString()

        val refused = AdbDisplayState.parse(status(1, "task=123 沉底事务被拒：SecurityException"))!!
        assertTrue(refused.sinkRefused)
        assertTrue("拒绝收屏必须带上设备侧给的原因，界面要照实说", refused.error.contains("沉底事务被拒"))
        assertTrue("顶回去时屏还在被持有者守着：认领判据不能被它骗过去", refused.isAlive())
        assertFalse("老版本协议没这个字段就等于没拒绝过", AdbDisplayState.parse(status(null, ""))!!.sinkRefused)
    }
}
