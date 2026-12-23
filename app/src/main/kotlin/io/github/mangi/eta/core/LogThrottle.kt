package io.github.mangi.eta.core

import android.os.SystemClock
import java.util.concurrent.ConcurrentHashMap

/** 进程内日志节流器；使用单调时钟，不受系统时间调整影响。 */
internal class LogThrottle(
    private val uptimeMillis: () -> Long = SystemClock::uptimeMillis
) {
    private val lastAcceptedAt = ConcurrentHashMap<String, Long>()

    fun shouldLog(key: String, windowMs: Long): Boolean {
        require(key.isNotBlank()) { "日志节流 key 不能为空" }
        require(windowMs >= 0L) { "日志节流窗口不能为负数" }

        val now = uptimeMillis()
        var accepted = false
        lastAcceptedAt.compute(key) { _, previous ->
            if (previous == null || now < previous || now - previous >= windowMs) {
                accepted = true
                now
            } else {
                previous
            }
        }
        pruneIfNeeded()
        return accepted
    }

    /** key 可能来自用户输入或会话 id；超过上限时按最近一次接受时间淘汰最旧的。 */
    private fun pruneIfNeeded() {
        val overflow = lastAcceptedAt.size - MAX_KEYS
        if (overflow <= 0) return
        lastAcceptedAt.entries
            .sortedBy { it.value }
            .take(overflow)
            .forEach { lastAcceptedAt.remove(it.key, it.value) }
    }

    private companion object {
        const val MAX_KEYS = 512
    }
}
