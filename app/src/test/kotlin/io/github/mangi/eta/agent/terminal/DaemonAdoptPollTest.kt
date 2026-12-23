package io.github.mangi.eta.agent.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * App 进程重建后认领后台任务的观察者节拍。
 *
 * 11-03 查到的这一条：判活读数只有在 `exitCode==0 && output=="exited"` 时才结束看护，
 * 其余情况一律 `Thread.sleep(2000)` 进下一轮。通道断开、`eta_alive` 没进壳、探测命令超时这三种
 * 「这一轮没有结论」的情形都不产生 `exited`，于是观察者每 2 秒起一个壳进程，一直打到 App 进程自己死掉——
 * 手机在后台跑着任务时，光靠这条空转就每 2 秒唤醒一次进程创建。
 *
 * 修法不改判活语义（没结论时不许当成已退出，否则会把正在跑的任务讲成已结束），改的是无结论时的节拍与一次性说明。
 */
class DaemonAdoptPollTest {
    private val fast = 2_000L
    private val slow = 30_000L
    private val threshold = 5

    private fun poll(exitCode: Int, output: String, previous: Int) =
        nextAdoptPoll(exitCode, output, previous, fast, slow, threshold)

    @Test
    fun aConfirmedAliveReadingKeepsTheFastBeat() {
        val alive = poll(0, "alive", 3)

        assertFalse(alive.stopWatching)
        assertEquals("读到 alive 就是拿到了结论，不该继续累计无结论次数", 0, alive.unconfirmedReads)
        assertEquals(fast, alive.intervalMs)
        assertFalse(alive.explainBackoff)
    }

    @Test
    fun aConfirmedExitReadingEndsTheWatch() {
        val exited = poll(0, "exited", 0)

        assertTrue(exited.stopWatching)
        assertFalse("已经结束的任务不该再被打扰", exited.explainBackoff)
    }

    /**
     * 「探测没成功」不等于「进程已退出」。这里钉住两件事：没结论不许停看护（否则任务失去停止入口），
     * 也没结论不许照旧按 2 秒空转。
     */
    @Test
    fun anUnconfirmedReadingBacksOffInsteadOfPollingForever() {
        var previous = 0
        val beats = mutableListOf<AdoptPoll>()
        repeat(7) {
            val next = poll(0, "", previous)
            beats += next
            previous = next.unconfirmedReads
        }

        assertTrue("没有结论却结束了看护", beats.none { it.stopWatching })
        assertEquals(beats.map { it.unconfirmedReads }, listOf(1, 2, 3, 4, 5, 6, 7))
        assertEquals(listOf(fast, fast, fast, fast, slow, slow, slow), beats.map { it.intervalMs })
        assertEquals("降拍说明只许在跨过阈值那一次出现", listOf(4), beats.mapIndexedNotNull { i, b -> if (b.explainBackoff) i else null })
    }

    @Test
    fun aFailedProbePrintingExitedDoesNotEndTheWatch() {
        val shellDied = poll(127, "exited", 0)

        assertFalse("探测本身失败时打印的 exited 不算结论，据此停看护会让任务失去停止入口", shellDied.stopWatching)
        assertEquals(1, shellDied.unconfirmedReads)
        assertEquals(fast, shellDied.intervalMs)
    }

    @Test
    fun backoffFollowsTheReadingNotTheElapsedTime() {
        val recovered = poll(0, "alive", 9)
        assertEquals(0, recovered.unconfirmedReads)
        assertEquals(fast, recovered.intervalMs)

        val relapsed = poll(1, "", 0)
        assertEquals(1, relapsed.unconfirmedReads)
        assertEquals(fast, relapsed.intervalMs)
    }
}
