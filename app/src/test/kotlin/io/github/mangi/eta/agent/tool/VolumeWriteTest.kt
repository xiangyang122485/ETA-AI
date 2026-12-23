package io.github.mangi.eta.agent.tool

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `set_volume` 的门与读回判据。
 *
 * 钉住的都是 2026-10-30 在他机上撞出来的形状：调用发得出去、不报错、档位不动（`VOLUME_WRITE_IGNORED`），
 * 以及"没读到档位"绝不能被写成"没改成"。回执原文照 `cmd audio get-stream-volume 3` 的实际输出抄，
 * 键名与格式一改就会红——这比读代码注释管用。
 */
class VolumeWriteTest {

    @Test
    fun readsTheRealCommandReceiptAndRefusesToGuess() {
        assertEquals(50, VolumeWrite.parseLevel("AudioManager.getStreamVolume(3) -> 50") ?: -1)
        assertEquals(150, VolumeWrite.parseLevel("AudioManager.getStreamVolume(3) -> 150\r\n") ?: -1)
        assertEquals(0, VolumeWrite.parseLevel("AudioManager.getStreamVolume(0) -> 0\n") ?: -1)
        assertNull(VolumeWrite.parseLevel("Permission denied"))
        assertNull(VolumeWrite.parseLevel("AudioManager.getStreamVolume(3) -> null"))
        assertNull(VolumeWrite.parseLevel(""))
    }

    @Test
    fun commandsCarryStreamAndLevelAsPlainIntegers() {
        assertEquals("cmd audio get-stream-volume 4", VolumeWrite.readCommand(4))
        assertEquals("cmd audio set-volume 4 75", VolumeWrite.writeCommand(4, 75))
    }

    @Test
    fun shellDoorReportsVerifiedWithTheDoorItUsed() {
        val result = report(before = 50, after = 49, expected = 49, channel = VolumeWrite.CHANNEL_SHELL)
        assertTrue(result.toString(), result.getBoolean("ok"))
        assertTrue(result.getBoolean("changed"))
        assertEquals(VolumeWrite.CHANNEL_SHELL, result.getString("write_channel"))
        assertEquals(49, result.getInt("level"))
        assertFalse("成功不该带 notice", result.has("notice"))
    }

    /** 本机实测那一族：命令没报错、读回还是原档位——这必须是一条看得懂的失败，不是"未确认"含糊过去。 */
    @Test
    fun acceptedButUnmovedWriteIsIgnoredAndTellsTheAgentNotToRetryBlindly() {
        val result = report(before = 50, after = 50, expected = 49, channel = VolumeWrite.CHANNEL_MANAGER)
        assertFalse(result.getBoolean("ok"))
        assertTrue(result.getBoolean("command_accepted"))
        assertEquals("VOLUME_WRITE_IGNORED", result.getString("code"))
        val notice = result.getString("notice")
        assertTrue(notice, "被系统丢弃" in notice)
        assertTrue(notice, "重试" in notice)
        assertTrue(result.getString("write_channel_note"), VolumeWrite.CHANNEL_MANAGER in result.getString("write_channel_note"))
    }

    /** 没读到 ≠ 没改成：这条是三档口径（同 `HotspotRead`、`set_alarm` 那一族）在音量上的落点。 */
    @Test
    fun unreadableLevelIsNotReportedAsNoChange() {
        val result = report(before = 50, after = null, expected = 49, channel = VolumeWrite.CHANNEL_SHELL)
        assertFalse(result.getBoolean("ok"))
        assertEquals("VOLUME_LEVEL_UNREADABLE", result.getString("code"))
        assertTrue("changed 该留空而不是 false", result.isNull("changed"))
        assertTrue("level 不许填一个猜出来的数", result.isNull("level"))
        assertTrue(result.getString("notice"), "不代表音量保持原值" in result.getString("notice"))
    }

    @Test
    fun rejectedCommandIsSeparateFromIgnoredWrite() {
        val result = report(before = 50, after = 50, expected = 49, commandAccepted = false)
        assertEquals("VOLUME_WRITE_REJECTED", result.getString("code"))
        assertFalse(result.getBoolean("command_accepted"))
    }

    /** 通道没通时命令根本没发出去：要报执行器的码，不许说成"系统不接受这次修改"。 */
    @Test
    fun channelDownIsNotSentRatherThanRejectedByTheSystem() {
        val result =
            report(
                before = 50, after = 50, expected = 49, commandAccepted = false,
                commandFailureCode = "ADB_KEY_NOT_PAIRED",
            )
        assertEquals("ADB_KEY_NOT_PAIRED", result.getString("code"))
        val notice = result.getString("notice")
        assertTrue(notice, "没有发到手机上" in notice)
        assertTrue(notice, "配对" in notice)
    }

    /** 系统音量命令没走通、退到 App 内接口：那条门为什么失败要留在结果里。 */
    @Test
    fun managerFallbackKeepsTheReasonTheShellDoorFailed() {
        val result =
            report(
                before = 50, after = 50, expected = 49, channel = VolumeWrite.CHANNEL_MANAGER,
                probeFailureCode = "ROOT_REQUIRED",
            )
        assertEquals("VOLUME_WRITE_IGNORED", result.getString("code"))
        assertEquals("ROOT_REQUIRED", result.getString("shell_channel_failure_code"))
        assertTrue(result.getString("notice"), "没能走通" in result.getString("notice"))
    }

    /** 真动了档但落在别处（万一某台机圆档）：说"未确认"，不许圆成成功也不许说成没动。 */
    @Test
    fun movedToAnotherLevelStaysUnconfirmed() {
        val result = report(before = 50, after = 40, expected = 45)
        assertEquals("STATE_CHANGE_UNCONFIRMED", result.getString("code"))
        assertTrue(result.getBoolean("changed"))
    }

    /** 目标就是当前档位：`ok=true changed=false`，不许因为"没变化"被误判成被丢弃。 */
    @Test
    fun alreadyAtTargetLevelIsVerifiedWithoutClaimingChange() {
        val result = report(before = 50, after = 50, expected = 50)
        assertTrue(result.toString(), result.getBoolean("ok"))
        assertFalse(result.getBoolean("changed"))
    }

    /** 单位口径要一直在：这些列是档位不是百分比，百分比只看 `percent`（#149 那一条）。 */
    @Test
    fun levelColumnsSayTheyAreIndexesNotPercent() {
        val result = report(before = 50, after = 49, expected = 49)
        val note = result.getString("level_unit_note")
        assertTrue(note, "不是百分比" in note)
        assertEquals(33, result.getInt("percent"))
        assertEquals(0, result.getInt("min_level"))
        assertEquals(150, result.getInt("max_level"))
        assertEquals("media", result.getString("stream"))
    }

    private fun report(
        before: Int?,
        after: Int?,
        expected: Int,
        channel: String = VolumeWrite.CHANNEL_SHELL,
        commandAccepted: Boolean = true,
        commandFailureCode: String? = null,
        probeFailureCode: String? = null,
    ): JSONObject =
        VolumeWrite.report(
            userId = 0,
            streamName = "media",
            percent = 33,
            min = 0,
            max = 150,
            before = before,
            after = after,
            expected = expected,
            channel = channel,
            commandAccepted = commandAccepted,
            commandFailureCode = commandFailureCode,
            probeFailureCode = probeFailureCode,
        )
}
