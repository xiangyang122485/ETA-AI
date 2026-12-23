package io.github.mangi.eta.agent.display

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 观看页那颗状态胶囊的判态。
 *
 * 这一页刚改过一次让用户误判的样子：掉一帧就把画面换成提示（18:54 真机第一次跑，2–3Hz 的闪烁），
 * 所以胶囊必须**跟着屏走、不跟着单帧走**。这几条断言钉的就是这条界线：
 * 画面停在旧帧上时它仍然说"就绪"，而持有者真死了时它不许说"就绪"。
 */
class MirrorViewerStatusTest {

    // 断言里的"现在"和心跳时刻都从这一个固定值算。原来两边各读一次秒表，边界那条只剩 1ms 余量，
    // 测试进程一卡就从"连接中"翻成"持有者失联"（2026-10-26 22:10 就是这么红了一次）。
    private val epoch = 1_700_000_000_000L

    private fun status(
        state: String = "holding",
        updatedOffsetMs: Long = 0,
    ): AdbDisplayState {
        return requireNotNull(
            AdbDisplayState.parse(
                JSONObject()
                    .put("version", AdbDisplayHost.PROTOCOL_VERSION)
                    .put("state", state)
                    .put("pid", 8921)
                    .put("uid", 2000)
                    .put("name", "eta-vd-main")
                    .put("width", 1080)
                    .put("height", 2400)
                    .put("density_dpi", 480)
                    .put("display_id", 69)
                    .put("trusted", 1)
                    .put("flags_applied", 83009)
                    .put("deadline_epoch_ms", epoch + 120_000)
                    .put("updated_epoch_ms", epoch - updatedOffsetMs)
                    .toString(),
            ),
        )
    }

    @Test
    fun noLedgerMeansWaitingForATask() {
        assertEquals(
            MirrorViewerStatus.NO_DISPLAY,
            MirrorViewerStatusOf.of(state = null, nowEpochMs = epoch, hasFrame = false),
        )
    }

    @Test
    fun aLedgerThatSaysAnythingElseIsTreatedAsNoScreen() {
        assertEquals(
            MirrorViewerStatus.STOPPED,
            MirrorViewerStatusOf.of(status(state = "stopped"), epoch, hasFrame = true),
        )
    }

    @Test
    fun aHolderWhoseHeartbeatExpiredOutranksAPictureOnScreen() {
        // 心跳窗口 8 秒之外：画面还贴着旧帧，但那块屏随时会消失，这时候说"就绪"就是骗人。
        val stale = status(updatedOffsetMs = AdbDisplayState.ALIVE_WINDOW_MS + 1)
        assertEquals(
            MirrorViewerStatus.LOST_HOLDER,
            MirrorViewerStatusOf.of(stale, epoch, hasFrame = true),
        )
    }

    @Test
    fun aLiveHolderWithNoPictureYetIsStillConnecting() {
        val alive = status(updatedOffsetMs = AdbDisplayState.ALIVE_WINDOW_MS - 1)
        assertEquals(
            MirrorViewerStatus.CONNECTING,
            MirrorViewerStatusOf.of(alive, epoch, hasFrame = false),
        )
    }

    @Test
    fun aDroppedFrameDoesNotMoveTheCapsule() {
        // 掉帧时页面故意留着上一张（hasFrame 仍为 true），胶囊不许跟着闪。
        val alive = status()
        assertEquals(
            MirrorViewerStatus.READY,
            MirrorViewerStatusOf.of(alive, epoch, hasFrame = true),
        )
    }

    @Test
    fun anEmptyScreenIsNotConnecting() {
        // 屏在、持有者活着，但屏里最后一个 App 刚走：这一档必须说"空闲"。2026-10-27 12:39
        // 就是这一档被漏掉，页面拿系统合成进这块屏的整块主屏当了画面，一层套一层。
        val alive = status()
        assertEquals(
            MirrorViewerStatus.EMPTY,
            MirrorViewerStatusOf.of(alive, epoch, hasFrame = false, empty = true),
        )
    }

    @Test
    fun aLostHolderOutranksAnEmptyScreen() {
        // 屏里空着、人也失联了：先说他失联——屏随时会消失，说"空闲"等于把这件事瞒下来。
        val stale = status(updatedOffsetMs = AdbDisplayState.ALIVE_WINDOW_MS + 1)
        assertEquals(
            MirrorViewerStatus.LOST_HOLDER,
            MirrorViewerStatusOf.of(stale, epoch, hasFrame = false, empty = true),
        )
    }
}
