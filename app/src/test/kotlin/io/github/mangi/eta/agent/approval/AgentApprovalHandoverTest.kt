package io.github.mangi.eta.agent.approval

import io.github.mangi.eta.agent.model.AgentMainScreenReturnToolCatalog
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 一趟交接共用一张卡这件事。
 *
 * 3.3.4 允许同时跑好几趟运行（上限 8），它们可能都停在同一趟交接上等用户点「继续」。一人一张会让他
 * 看到几张一模一样的卡、点一次只解一架；这里钉的就是"一张卡、答复广播、晚到的重放、按 runId 摘不掉"。
 * 卡本身按交接代号存，见 AgentApprovalCenter.awaitHandoverResume。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AgentApprovalHandoverTest {
    @Test
    fun oneEpisodeOpensOneCardAndOneAnswerReleasesEveryWaiter() {
        val episode = 101L
        val first = waitOnHandover("handover-a", episode)
        val second = waitOnHandover("handover-b", episode)
        val card = awaitCard(episode)
        // 两条运行都停在上面，主屏上也只该有一张卡。
        assertEquals(
            "同一趟交接只许一张卡",
            1,
            AgentApprovalCenter.pending.value.count { it.toolName == AgentMainScreenReturnToolCatalog.NAME },
        )

        AgentApprovalCenter.answer(card.id, true)

        assertEquals(AgentApprovalOutcome.ALLOW, first.await())
        assertEquals(AgentApprovalOutcome.ALLOW, second.await())
        // 两个等待者都走了，这张卡不该留在屏上。
        assertTrue(
            AgentApprovalCenter.pending.value.none { it.id == card.id },
        )
    }

    @Test
    fun aLateRunReplaysTheAnswerInsteadOfOpeningACardNobodyCanAnswer() {
        val episode = 202L
        val first = waitOnHandover("handover-c", episode)
        val card = awaitCard(episode)
        AgentApprovalCenter.answer(card.id, false)
        assertEquals(AgentApprovalOutcome.DENY, first.await())

        // 晚到的那一趟读到的可能还是"交接开着"：它必须重放同一个答复，
        // 而不是按同一个代号再开一张谁都不会答的卡、白停到十分钟超时。
        val cardsBefore = AgentApprovalCenter.pending.value.size
        val late = waitOnHandover("handover-d", episode)
        assertEquals(AgentApprovalOutcome.DENY, late.await(TimeUnit.SECONDS.toMillis(10)))
        assertEquals("重放答复不许开新卡", cardsBefore, AgentApprovalCenter.pending.value.size)
    }

    @Test
    fun oneRunEndingDoesNotTakeTheSharedCardAwayFromTheOthers() {
        val episode = 303L
        val first = waitOnHandover("handover-e", episode)
        val second = waitOnHandover("handover-f", episode)
        val card = awaitCard(episode)

        // 一趟运行结束了（比如先被取消），卡片属于整趟交接，不属于那一条运行：摘掉它，
        // 另一条就要等到超时都等不到答复。
        AgentApprovalCenter.clearRun("handover-e")
        assertTrue(
            "按 runId 不许摘掉共用的交接卡",
            AgentApprovalCenter.pending.value.any { it.id == card.id },
        )
        assertFalse(AgentApprovalCenter.pending.value.any { it.runId == "handover-e" && it.id != card.id })

        AgentApprovalCenter.answer(card.id, true)
        assertEquals(AgentApprovalOutcome.ALLOW, first.await())
        assertEquals(AgentApprovalOutcome.ALLOW, second.await())
    }

    /**
     * 起一条线程停在交接上，返回它拿到的答复。线程已经起好，答复在 [await] 里等。
     */
    private fun waitOnHandover(runId: String, episode: Long): WaitingHandover {
        val outcomes = ConcurrentLinkedQueue<AgentApprovalOutcome>()
        val thread = Thread {
            outcomes.add(
                AgentApprovalCenter.awaitHandoverResume(runId, episode, "测试交接", { false }),
            )
        }
        thread.start()
        return WaitingHandover(thread, outcomes, runId)
    }

    private class WaitingHandover(
        private val thread: Thread,
        private val outcomes: ConcurrentLinkedQueue<AgentApprovalOutcome>,
        private val runId: String,
    ) {
        /** 等这一趟真的把答复取回来；取不到就是它还停在卡上，那正是要报失败的信号。 */
        fun await(millis: Long = TimeUnit.SECONDS.toMillis(20)): AgentApprovalOutcome {
            thread.join(millis)
            assertTrue("$runId 没能从交接里拿到答复（线程还停在等待里）", !thread.isAlive)
            return outcomes.poll() ?: error("$runId 结束了但没有答复")
        }
    }

    /** 等到那张交接卡真的出现在队列里——`pending` 是唯一能从外面看见这张卡的口子。 */
    private fun awaitCard(episode: Long): AgentApprovalRequest {
        val deadline = System.currentTimeMillis() + 5_000L
        while (System.currentTimeMillis() < deadline) {
            AgentApprovalCenter.pending.value
                .firstOrNull { it.toolName == AgentMainScreenReturnToolCatalog.NAME }
                ?.let { return it }
            Thread.sleep(20L)
        }
        error("episode=$episode 的交接卡没有出现在待答复队列里")
    }
}
