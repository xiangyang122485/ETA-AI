package io.github.mangi.eta.agent.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 守护任务的存活判定有三种结果：探测确认在跑、探测确认已退出、这一轮根本没探测成。
 *
 * 11-03 查到的这一条：巡检按身份分组跑，`identity=root` 且 Root 授权不可用时整组跳过，探测命令返回非零时
 * 整组结果丢弃；两种情况下 `running` 都取「保守视为仍在运行」的默认值，而 `terminal_daemon list` 与
 * `terminal_job read/list/wait` 都只把这列发给模型，没有说它是默认值。手机重启或进程被系统回收后，
 * root 守护任务会长期报成运行中，模型据此不去重启它、`wait` 每轮都等满上限。
 *
 * 默认值不改（把不确定当成死亡会误停正在跑的任务），改的是它必须带着来源一起出去。
 */
class DaemonLivenessOutcomeTest {
    @Test
    fun rootTasksWithoutAProbeAreNamedAsUnprobed() {
        val outcome = livenessOutcome(alive = null, identity = ExecutionIdentity.ROOT, rootAvailable = false, probeFailed = false)

        assertEquals("not_probed", outcome.wireName)
        assertTrue("Root 授权不可用导致整组没探测，却不说明原因", outcome.note != null)
        assertTrue(!outcome.isObserved)
    }

    @Test
    fun aProbeThatReturnedNothingIsNamedAsFailed() {
        val failed = livenessOutcome(alive = null, identity = ExecutionIdentity.USER, rootAvailable = false, probeFailed = true)
        val absent = livenessOutcome(alive = null, identity = ExecutionIdentity.USER, rootAvailable = false, probeFailed = false)

        assertEquals("not_probed", failed.wireName)
        assertTrue("探测命令没返回结果要写成探测失败，而不是笼统的未探测", failed.note!!.contains("未返回结果"))
        assertTrue(absent.note!!.contains("未探测"))
        assertTrue(!failed.isObserved && !absent.isObserved)
    }

    @Test
    fun confirmedReadingsAreReportedAsObservations() {
        val running = livenessOutcome(alive = true, identity = ExecutionIdentity.ROOT, rootAvailable = false, probeFailed = true)
        val exited = livenessOutcome(alive = false, identity = ExecutionIdentity.ROOT, rootAvailable = false, probeFailed = true)

        assertEquals(LivenessOutcome.CONFIRMED_RUNNING, running)
        assertEquals(LivenessOutcome.CONFIRMED_EXITED, exited)
        assertTrue("确认过的读数不该带解释", running.note == null && exited.note == null)
        assertTrue(running.isObserved && exited.isObserved)
    }

    /**
     * 三态之间不许塌回两态：凡是没拿到实况的档位（`not_probed`、`not_adopted`）都必须自带原因，
     * 拿到实况的两档不许带解释——否则 `running` 一列重新变得读不出来源。
     */
    @Test
    fun everyOutcomeWithoutAnObservationCarriesItsReason() {
        val unobserved = LivenessOutcome.entries.filter { !it.isObserved }
        assertTrue("只剩两态了，这条守卫等于没跑", unobserved.size >= 3)
        LivenessOutcome.entries.forEach { outcome ->
            if (outcome.wireName.startsWith("confirmed")) {
                assertTrue("${outcome.name} 是观测结果，不该带解释", outcome.note == null)
            } else {
                assertTrue("${outcome.name} 说不出自己为什么不是实况，模型就会把默认值当成观测", !outcome.note.isNullOrBlank())
                assertTrue("${outcome.name} 的列名不该长得像确认值", !outcome.wireName.startsWith("confirmed"))
            }
        }
    }
}
