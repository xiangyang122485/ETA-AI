package io.github.mangi.eta.agent.terminal

import io.github.mangi.eta.agent.adb.AdbSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * adb 命令结果的截断归属：被削掉的是哪一路，就只在那一路上立旗。
 *
 * 上一版把 stdout 和 stderr 摊成一个总旗子，普通退出那一支的 `stderrTruncated` 直接写死 `false`：
 * stderr 超过 `maxOutputBytes` 时削掉的字节确实没了，回执却把这一路说成完整，同时把 stdout 误报成残缺。
 * 上层 `capped` 按这两面旗点名被截的那一路（RootShellTerminalController.runCommand），旗子错等于说明错。
 */
class AdbResultStreamAttributionTest {
    @Test
    fun normalExitAttributesStderrLossToStderrOnly() {
        val result = result(exitCode = 0, stdoutTruncated = false, stderrTruncated = true).toOneShotShellResult()
        assertEquals(0, result.exitCode)
        assertTrue("stderr 被削掉时必须在 stderr 这一路立旗", result.stderrTruncated)
        assertFalse("stdout 没被削掉不许报成残缺", result.outputTruncated)
    }

    @Test
    fun normalExitAttributesStdoutLossToStdoutOnly() {
        val result = result(exitCode = 0, stdoutTruncated = true, stderrTruncated = false).toOneShotShellResult()
        assertTrue(result.outputTruncated)
        assertFalse("stderr 完整时不许报成残缺", result.stderrTruncated)
    }

    @Test
    fun channelFailureKeepsTheStreamsItActuallyLost() {
        // errorCode 非空那一支以前写死 stderrTruncated=false：通道断了、stderr 也被削过，两件事都得报。
        val result = AdbSession.ByteResult(
            exitCode = -1,
            stdout = ByteArray(0),
            stderr = "连接中断",
            timedOut = false,
            truncated = true,
            errorCode = "ADB_NO_EXIT_CODE",
            stdoutTruncated = false,
            stderrTruncated = true,
        ).toOneShotShellResult()
        assertEquals(-1, result.exitCode)
        assertTrue(result.stderrTruncated)
        assertFalse(result.outputTruncated)
    }

    @Test
    fun timeoutKeepsExitCodeMappingAndUntruncatedFlags() {
        val result = result(exitCode = -1, stdoutTruncated = false, stderrTruncated = false, timedOut = true)
            .toOneShotShellResult()
        assertEquals("超时沿用一次性命令的 -2 约定", -2, result.exitCode)
        assertFalse(result.outputTruncated)
        assertFalse(result.stderrTruncated)
    }

    /** 聚合旗子照旧等于「任一路被削」，其余读取方不受这次改动影响。 */
    @Test
    fun aggregateFlagStillCoversEitherStream() {
        val result = result(exitCode = 0, stdoutTruncated = false, stderrTruncated = true)
        assertTrue(result.truncated)
        assertTrue(result.toOneShotShellResult().stderrTruncated)
    }

    private fun result(
        exitCode: Int,
        stdoutTruncated: Boolean,
        stderrTruncated: Boolean,
        timedOut: Boolean = false,
    ): AdbSession.ByteResult = AdbSession.ByteResult(
        exitCode = exitCode,
        stdout = "out".repeat(4).toByteArray(),
        stderr = "err",
        timedOut = timedOut,
        truncated = stdoutTruncated || stderrTruncated,
        stdoutTruncated = stdoutTruncated,
        stderrTruncated = stderrTruncated,
    )
}
