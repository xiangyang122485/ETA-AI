package io.github.mangi.eta.agent.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 自检失败只有原文能分辨「命令没起来」与「命令自己退出非零」；
 * 日志行必须同时留下长度与原文，且压成一行，否则下次只能看到一个字符数。
 */
class RuntimeFailureDetailLogTest {
    @Test
    fun selfCheckFailureKeepsTheOutputTailOnOneLine() {
        val tail = "exitCode=3\n/opt/eta/runtimes/python/.3.14.10.installing/bin/python3: not found"
        val line = RuntimeFailureDetail(
            family = "python",
            version = "3.14.10",
            step = "verify",
            cause = "self_check_failed",
            outputTail = tail,
        ).line()

        assertTrue(line, line.contains("family=python version=3.14.10 step=verify"))
        assertTrue(line, line.contains("cause=self_check_failed"))
        assertTrue(line, line.contains("outputChars=${tail.length}"))
        assertTrue(line, line.contains("outputTail=" + tail.replace('\n', ' ')))
        assertEquals(1, line.lines().size)
    }

    @Test
    fun blankTailAddsNoField() {
        val line = RuntimeFailureDetail(
            family = "node",
            version = "24.22.2",
            step = "extract",
            cause = "extract_failed",
        ).line()

        assertTrue(line, line.contains("outputChars=0"))
        assertTrue(line, !line.contains("outputTail="))
    }
}
