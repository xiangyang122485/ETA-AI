package io.github.mangi.eta.agent.subagent

import java.util.concurrent.atomic.AtomicBoolean

/**
 * 全局屏幕操作租约：同一时刻只允许一个 GUI Subagent 操作屏幕。
 *
 * 主 Agent 自己的 GUI 工具是逐条串行执行的；并发只出现在同一轮里的多个 subagent 派发上
 * （AgentLoop 把连续 subagent 调用并行执行）。GUI 工具共享同一份屏幕观察状态，
 * 两个 GUI Subagent 并行会互相覆盖 observation_id 与坐标基线，因此直接拒绝第二个。
 */
internal object SubagentGuiLease {
    private val held = AtomicBoolean(false)

    fun acquire(): Boolean = held.compareAndSet(false, true)

    fun release() {
        held.set(false)
    }
}
