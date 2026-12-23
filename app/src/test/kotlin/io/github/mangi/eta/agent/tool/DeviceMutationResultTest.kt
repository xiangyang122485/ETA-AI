package io.github.mangi.eta.agent.tool

import io.github.mangi.eta.agent.device.BoundedRootCommandExecutor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import io.github.mangi.eta.agent.tool.device.DeviceMutationResult

/**
 * 失败归因的公共口径：命令没发出去 ≠ 发出去没生效。
 *
 * 2026-10-31 在他机上撞到的那一条：手机把 Eta 的 adb 密钥忘了（ADB_KEY_NOT_PAIRED），
 * 勿扰工具却只回 STATE_CHANGE_UNCONFIRMED，模型据此说"系统接口没接受更改"——机制是错的。
 */
class DeviceMutationResultTest {

    @Test
    fun failureCodePrefersExecutorCodeThenTimeoutThenGeneric() {
        assertNull(DeviceMutationResult.failureCodeOf(ok()))
        assertEquals(
            "ADB_KEY_NOT_PAIRED",
            DeviceMutationResult.failureCodeOf(BoundedRootCommandExecutor.Result.failed("ADB_KEY_NOT_PAIRED")),
        )
        assertEquals(
            "ROOT_COMMAND_TIMEOUT",
            DeviceMutationResult.failureCodeOf(
                BoundedRootCommandExecutor.Result(exitCode = -2, stdout = "", stderr = "", timedOut = true, truncated = false),
            ),
        )
        assertEquals(
            "ROOT_COMMAND_FAILED",
            DeviceMutationResult.failureCodeOf(
                BoundedRootCommandExecutor.Result(
                    exitCode = 1, stdout = "", stderr = "Invalid filter: 0", timedOut = false, truncated = false,
                ),
            ),
        )
    }

    @Test
    fun notSentNoticeNamesTheCauseAndTheNextStep() {
        val pairing = DeviceMutationResult.notSentNotice("ADB_KEY_NOT_PAIRED")
        assertTrue(pairing!!, "没有发到手机上" in pairing)
        assertTrue(pairing, "配对" in pairing)
        assertTrue(pairing, "重复调用不会成功" in pairing)
        assertTrue(DeviceMutationResult.notSentNotice("ROOT_REQUIRED")!!.contains("特权执行身份"))
        assertNull(DeviceMutationResult.notSentNotice("STATE_CHANGE_UNCONFIRMED"))
        assertNull(DeviceMutationResult.notSentNotice("VOLUME_WRITE_IGNORED"))
    }

    @Test
    fun observedCarriesTheExecutorCodeAndTheNotSentNotice() {
        val result = DeviceMutationResult.observed(
            "set_do_not_disturb", 0, "device", 1, 1, 2, false,
            failureCode = "ADB_KEY_NOT_PAIRED",
        )
        assertEquals("ADB_KEY_NOT_PAIRED", result.getString("code"))
        assertEquals("failed", result.getString("status"))
        assertTrue(result.getString("notice"), "没有发到手机上" in result.getString("notice"))
    }

    @Test
    fun observedDoesNotInventAChannelNoticeForARealSystemRefusal() {
        val result = DeviceMutationResult.observed(
            "set_volume", 0, "device", 50, 50, 49, false, failureCode = "VOLUME_WRITE_REJECTED",
        )
        assertFalse(result.has("notice"))
    }

    private fun ok() = BoundedRootCommandExecutor.Result(0, "", "", false, false)
}
