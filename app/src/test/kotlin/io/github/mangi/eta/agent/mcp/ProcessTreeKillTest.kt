package io.github.mangi.eta.agent.mcp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 收掉 stdio 子进程树时的击杀顺序。
 *
 * 这一层只在纯 JVM 上跑：父子关系由注入的 `ppidOf`/`allPids` 决定，真机上换成读 /proc。
 * 因此这几条钉住的是"叶子优先、不含根与无关进程"，不证明真机上信号确实送达——那一条只能上机验。
 */
class ProcessTreeKillTest {
    // sh(100) → proot(101) → guest sh(102) → java(103)；另有无关树 init(1) → 200 → 201。
    private val ppid = mapOf(
        100L to 6043L,
        101L to 100L,
        102L to 101L,
        103L to 102L,
        200L to 1L,
        201L to 200L,
    )
    private val pids = ppid.keys.toList()

    private fun order(root: Long): List<Long> =
        ProcessTreeKill.descendantKillOrder(root, { ppid[it] }, { pids })

    @Test
    fun killsDescendantsLeavesFirst() {
        assertEquals(listOf(103L, 102L, 101L), order(100L))
    }

    @Test
    fun excludesRootAndUnrelatedProcesses() {
        val order = order(100L)
        assertFalse(order.contains(100L))
        assertFalse(order.contains(6043L))
        assertFalse(order.contains(1L))
        assertFalse(order.contains(200L))
        assertFalse(order.contains(201L))
    }

    @Test
    fun emptyWhenNoChildren() {
        assertEquals(emptyList<Long>(), order(103L))
    }

    // 根进程的选择：启动时记下的 pid 优先（反射在部分机型上取不到），且必须仍是自己的直接子进程。
    private val selfPid = 6043L

    @Test
    fun prefersRecordedRootPid() {
        assertEquals(
            701L,
            childRootPid(recordedPid = 701L, reflectedPid = 999L, ppidOf = { if (it == 701L) selfPid else 1L }, selfPid = selfPid),
        )
    }

    @Test
    fun fallsBackToReflectedPid() {
        assertEquals(
            702L,
            childRootPid(recordedPid = null, reflectedPid = 702L, ppidOf = { if (it == 702L) selfPid else 1L }, selfPid = selfPid),
        )
    }

    @Test
    fun rejectsPidNotOwnedByUs() {
        assertNull(childRootPid(recordedPid = 703L, reflectedPid = null, ppidOf = { 1L }, selfPid = selfPid))
        assertNull(childRootPid(recordedPid = null, reflectedPid = null, ppidOf = { selfPid }, selfPid = selfPid))
    }
}