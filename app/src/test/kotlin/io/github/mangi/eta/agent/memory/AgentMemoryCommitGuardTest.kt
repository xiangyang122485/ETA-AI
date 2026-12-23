package io.github.mangi.eta.agent.memory

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #159 的两条装机红线都在判"这句话算不算声称已记录"：
 * 模型答"Got it - I've noted your preferences."时服务商回了 tools=0，
 * 判定漏掉就等于把空承诺原样交给用户；判定过宽又会把"我没记"这种诚实回答再拖一轮。
 */
class AgentMemoryCommitGuardTest {
    @Test
    fun claimsObservedOnTheDeviceCountAsCommitments() {
        listOf(
            "Got it - I've noted your preferences.",
            "Got it. I'll keep replies short and note your left-handedness.",
            "已记下你的偏好。",
            "我把这条记进核心记忆了。",
            "Noted — I'll remember that for next time.",
        ).forEach { reply ->
            assertTrue("应当判为声称已记录：$reply", AgentMemoryCommitGuard.claimsCommit(reply))
        }
    }

    @Test
    fun honestDenialsAndPlainAnswersAreNotCommitments() {
        listOf(
            "",
            "现在 24 度，多云。",
            "这条信息我没有记录。",
            "我不会记下这个的。",
            "你的通话记录里有三通未接来电。",
            "I didn't save anything from this turn.",
            "This is not recorded in memory.",
        ).forEach { reply ->
            assertFalse("不应触发补正：$reply", AgentMemoryCommitGuard.claimsCommit(reply))
        }
    }

    @Test
    fun readsDoNotRedeemACommitment() {
        assertFalse("memory_recall 是读，不能算兑现", AgentMemoryCommitGuard.writeToolNames.contains("memory_recall"))
        assertTrue(AgentMemoryCommitGuard.writeToolNames.containsAll(setOf("memory_write", "memory_remember")))
    }

    @Test
    fun nudgeNamesBothLayersAndBothWriteTools() {
        val nudge = AgentMemoryCommitGuard.nudgeMessage()
        assertTrue(nudge.contains("系统核对"))
        assertTrue(nudge.contains("memory_write"))
        assertTrue(nudge.contains("memory_remember"))
        assertTrue("要同时点名两层，否则模型又会把细节塞进每轮注入的核心层：" + nudge, nudge.contains("MEMORY.md"))
        assertTrue(nudge.contains("记忆档案"))
        assertTrue("要给一条退路，不许逼它硬写：" + nudge, nudge.contains("本次未记录"))
    }
}
