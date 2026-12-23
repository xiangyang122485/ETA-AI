package io.github.mangi.eta.agent.display

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 认领与闲置判定只看设备侧那份 status 文件，两处判错都会静默改变"代理在哪块屏上干活"：
 * 版本不认识却照建屏，等于协议改了而 App 没改，用户看到两块同名屏；
 * 心跳窗口算错，等于把已经死掉的持有者当成活的认领，之后每条命令都石沉大海。
 */
class AdbDisplayStateTest {

    private fun holding(
        updatedOffsetMs: Long = 0,
        version: Int = AdbDisplayHost.PROTOCOL_VERSION,
        state: String = "holding",
        displayId: Int = 69,
    ): String =
        JSONObject()
            .put("version", version)
            .put("state", state)
            .put("pid", 8921)
            .put("uid", 2000)
            .put("name", "eta-vd-main")
            .put("width", 1080)
            .put("height", 2400)
            .put("density_dpi", 480)
            .put("display_id", displayId)
            .put("trusted", 1)
            .put("flags_applied", 83009)
            .put("deadline_epoch_ms", System.currentTimeMillis() + 120_000)
            .put("updated_epoch_ms", System.currentTimeMillis() - updatedOffsetMs)
            .toString()

    @Test
    fun parsesHoldingStatusFromDevice() {
        val parsed = AdbDisplayState.parse(holding())!!
        assertEquals("holding", parsed.state)
        assertEquals(69, parsed.displayId)
        assertEquals(1, parsed.trusted)
        assertEquals(83009, parsed.flagsApplied)
        assertTrue(parsed.isHolding)
    }

    @Test
    fun rejectsOtherProtocolVersionsInsteadOfAdoptingThem() {
        assertNull(AdbDisplayState.parse(holding(version = AdbDisplayHost.PROTOCOL_VERSION + 1)))
        assertNull(AdbDisplayState.parse("not json"))
        assertNull(AdbDisplayState.parse(""))
    }

    @Test
    fun treatsStaleHeartbeatAsDeadHolder() {
        val fresh = AdbDisplayState.parse(holding())!!
        val stale = AdbDisplayState.parse(holding(updatedOffsetMs = AdbDisplayState.ALIVE_WINDOW_MS + 1_000))!!
        assertTrue(fresh.isAlive())
        assertFalse(stale.isAlive())
        assertTrue("屏号有了但状态不是 holding 就不能认领", !AdbDisplayState.parse(holding(state = "stopped"))!!.isAlive())
    }

    @Test
    fun readsTheIdleWindowWithoutInventingAnEndlessOne() {
        fun status(state: String, deadlineOffsetMs: Long): AdbDisplayState =
            AdbDisplayState.parse(
                JSONObject()
                    .put("version", AdbDisplayHost.PROTOCOL_VERSION)
                    .put("state", state)
                    .put("display_id", 71)
                    .put("deadline_epoch_ms", System.currentTimeMillis() + deadlineOffsetMs)
                    .put("updated_epoch_ms", System.currentTimeMillis())
                    .toString(),
            )!!

        val soon = status("holding", 1_000)
        assertTrue("窗口只剩 1 秒也还是一块活屏：认领判据不许掺进\"还剩多久\"", soon.isAlive())
        assertTrue(soon.remainingMillis() in 1L..1_000L)

        val overdue = status("holding", -5_000)
        assertEquals(
            "「用完即弃」到点后持有者要下一轮检查才写终态，这半秒里剩余时间报 0，不能报负数",
            0L,
            overdue.remainingMillis(),
        )
        assertEquals("已经收尾的屏（deadline 写 0）剩余时间同样是 0", 0L, status("expired", 0).remainingMillis())
    }

    @Test
    fun keepsUnknownTrustAsUnknownInsteadOfOptimistic() {
        val unknown = AdbDisplayState.parse(
            JSONObject().apply {
                put("version", AdbDisplayHost.PROTOCOL_VERSION)
                put("state", "holding")
                put("display_id", 70)
            }.toString(),
        )!!
        assertEquals(-1, unknown.trusted)
        assertEquals(0, unknown.pid)
    }

    @Test
    fun carriesTheMeasuredAudioVerdictWithoutSilentlyInventingSilence() {
        val leaky = AdbDisplayState.parse(
            holding().let { JSONObject(it) }
                .put("audio", "leaky")
                .put("audio_muted", "com.kuaishou.nebula+com.bbkmusic.club")
                .put("audio_detail", "leak:com.kuaishou.nebula")
                .toString(),
        )!!
        assertEquals("leaky", leaky.audio)
        assertEquals("com.kuaishou.nebula+com.bbkmusic.club", leaky.audioMuted)
        assertEquals("leak:com.kuaishou.nebula", leaky.audioDetail)

        // 给代理的那句话必须自己承认没按住，不能只丢一个错误码让它猜。
        val observation = leaky.audioObservation()!!
        assertEquals("leaky", observation.getString("status"))
        assertTrue(observation.getString("meaning").contains("仍在发声"))

        // 老持有者或还没开静音的持有者不会写这三个键：缺键必须是"不知道"，
        // 缺一个键就被读成 silent，等于对着代理谎报"屏里已经没声音了"。
        val unmentioned = AdbDisplayState.parse(holding())!!
        assertEquals("", unmentioned.audio)
        assertEquals("", unmentioned.audioMuted)
        assertEquals("", unmentioned.audioDetail)
        assertNull("持有者没写结论就不许凭空造出一个观测块", unmentioned.audioObservation())
        assertNull(
            "已经收尾的屏更不该继续报静音",
            AdbDisplayState.parse(JSONObject(holding()).put("audio", "silent").put("state", "expired").toString())!!
                .audioObservation(),
        )
    }

    @Test
    fun readsWhichCommandWasAppliedAndWhetherReleaseActuallyHappened() {
        val applied = AdbDisplayState.parse(JSONObject(holding()).put("applied", "park").toString())!!
        assertEquals(
            "回执认的是「这条命令被消费过」：只比时间戳会把上一轮留下的 park_error 当成本次结论",
            "park",
            applied.applied,
        )
        assertEquals("", AdbDisplayState.parse(holding())!!.applied)

        // 持有者写下终态却报告 release 被拒：屏还在设备上而它已经没有活着的持有者，
        // 这种时候"已关闭"三个字一句都不能说。
        val stuck = AdbDisplayState.parse(
            JSONObject(holding())
                .put("state", "stopped")
                .put("release_failed", "NoSuchMethodException:releaseVirtualDisplay")
                .toString(),
        )!!
        assertEquals("NoSuchMethodException:releaseVirtualDisplay", stuck.releaseFailed)
        assertEquals("没写过这个键就是关成功了，别凭空造出一个失败来", "", AdbDisplayState.parse(holding(state = "stopped"))!!.releaseFailed)
    }

    @Test
    fun readsWhereTheOutputSurfaceIsWithoutInventingOne() {
        val streaming = AdbDisplayState.parse(JSONObject(holding()).put("surface", "stream").toString())!!
        assertEquals(AdbDisplayState.SURFACE_STREAM, streaming.surface)
        assertEquals("", streaming.surfaceError)

        val failed = AdbDisplayState.parse(
            JSONObject(holding())
                .put("surface", "failed")
                .put("surface_error", "fetch java.lang.IllegalStateException: 拿不到面")
                .toString(),
        )!!
        assertEquals(AdbDisplayState.SURFACE_FAILED, failed.surface)
        assertTrue("换了面没成要把设备侧原话带回来，页面才知道该不该重试", failed.surfaceError.contains("拿不到面"))

        // 旧持有者/PC 探针不写这两个键：空就是"不认识"，调用方不许把空当成 sink 或 stream 里的任何一个。
        val silent = AdbDisplayState.parse(holding())!!
        assertEquals("", silent.surface)
        assertEquals("", silent.surfaceError)
    }

    @Test
    fun parsesTheRealStatusLinesRecordedOffADevice() {
        // 2026-10-25 实测屏 119 上 vivo 自带音乐的两条原文（持有者写的，不是这里造的）。
        // 键名一旦对不上，工具结果就只是"没有这个字段"——静默失效，所以拿真实字节流钉住。
        val holding = AdbDisplayState.parse(
            """
            {"version":1,"state":"holding","pid":21317,"uid":2000,"name":"eta-vd-audiotest","width":1080,
            "height":2400,"density_dpi":480,"updated_epoch_ms":1792917460520,"display_id":119,"trusted":1,
            "flags_applied":83009,"flags_skipped":"","deadline_epoch_ms":1792917608462,
            "audio":"silent","audio_muted":"com.android.bbkmusic","audio_detail":""}
            """.replace("\n", "").replace(" ", ""),
        )!!
        assertEquals("silent", holding.audio)
        assertEquals("com.android.bbkmusic", holding.audioMuted)
        assertEquals(119, holding.audioObservation()!!.getInt("display_id"))

        val exited = AdbDisplayState.parse(
            """
            {"version":1,"state":"stopped","pid":21317,"uid":2000,"name":"eta-vd-audiotest","width":1080,
            "height":2400,"density_dpi":480,"updated_epoch_ms":1792917519496,"display_id":119,"trusted":1,
            "flags_applied":83009,"flags_skipped":"","deadline_epoch_ms":0,"sink":"sunk=2573","audio_at_exit":"silent"}
            """.replace("\n", "").replace(" ", ""),
        )!!
        assertEquals("终态只有 audio_at_exit，不能把它当当前结论报给代理", "", exited.audio)
        assertNull(exited.audioObservation())
    }
}
