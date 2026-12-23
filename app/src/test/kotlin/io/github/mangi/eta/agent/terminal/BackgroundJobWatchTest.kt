package io.github.mangi.eta.agent.terminal

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 看护节拍只回答一个问题：这一轮巡检读到了实况没有。
 *
 * 读到实况时任务状态随时可能变化，按秒看护才能及时发完成通知；一条都没读到时（该身份整组没被探测、
 * 或探测命令没有返回），任务状态无从知道有没有变化，按同一个秒级节拍重发同一条探测只是把同一次失败
 * 摊成每秒一次。11-03 查后台命令超时这一条时量到：超时停止没成功的任务会带着保守默认的 running=true
 * 让这个循环每秒空转一次，且一直转下去。
 */
class BackgroundJobWatchTest {
    @Test
    fun aRoundThatReadsLivenessWatchesEverySecond() {
        assertEquals(1_000L, watchDelayMs(listOf(status(LivenessOutcome.CONFIRMED_RUNNING, running = true))))
    }

    @Test
    fun aRoundThatReadsNothingWaitsBeforeRetryingTheProbe() {
        listOf(LivenessOutcome.ROOT_UNAVAILABLE, LivenessOutcome.PROBE_FAILED, LivenessOutcome.NOT_PROBED)
            .forEach { outcome ->
                assertEquals(
                    "${outcome.wireName} 这一轮没读到实况，不该按秒重发同一条探测",
                    30_000L,
                    watchDelayMs(listOf(status(outcome, running = true))),
                )
            }
    }

    /** 只要还有一条任务读得到实况，整轮就得按秒转——慢下来的代价是另外那条任务的通知迟到。 */
    @Test
    fun oneObservableTaskKeepsTheWholeRoundFast() {
        val statuses = listOf(
            status(LivenessOutcome.ROOT_UNAVAILABLE, running = true),
            status(LivenessOutcome.CONFIRMED_RUNNING, running = true),
        )
        assertEquals(1_000L, watchDelayMs(statuses))
    }

    /** 确认退出的那条已经不是「在跑」，不能凭它把节拍说成快。 */
    @Test
    fun anExitedTaskAloneDoesNotAskForTheFastWatch() {
        assertEquals(30_000L, watchDelayMs(listOf(status(LivenessOutcome.CONFIRMED_EXITED, running = false))))
    }

    private fun status(liveness: LivenessOutcome, running: Boolean) = DetachedTaskStatus(
        DetachedTask(
            id = "job-1", pid = 4242L, token = "token", command = "sleep 30", cwd = "/tmp",
            identity = ExecutionIdentity.ROOT, environment = TerminalEnvironment.ANDROID,
            logPath = "job-1.log", startedAt = 0L, commandTask = true, timeoutMs = 5_000L,
        ),
        running,
        liveness,
    )
}
