package io.github.mangi.eta.agent.runtime

import android.content.Context
import android.os.PowerManager
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.safeLogType

/**
 * 运行期间不许系统自己把屏幕睡过去。
 *
 * 这块屏一灭，代理屏会被框架一起打灭，观察与动作双双退回用户主屏（2026-10-27 实测）。用户主动
 * 按电源键是另一回事——那要停手，由工具层的 `DISPLAY_OFF` 闸负责；这里只防"没人碰手机、到点自己灭"
 * 这一种。两道合起来才成立：保住不该灭的，拦住该停的。
 *
 * 两条硬约束：① 只在屏幕已经亮着时申请，绝不把黑着的屏点亮；② 随运行结束立刻释放，绝不留到下一轮
 * （屏幕常亮的代价是一整轮运行期间面板不熄，长跑时用户看得见这个代价）。
 */
internal class AgentScreenAwakeLease(context: Context) {

    private val power = context.getSystemService(PowerManager::class.java)

    @Volatile
    private var lock: PowerManager.WakeLock? = null

    /**
     * [screenOffMode] = true 时只拿 CPU 锁（PARTIAL_WAKE_LOCK），不强制点亮屏幕：
     * 物理背光由 Root 息屏助手熄灭并保持逻辑唤醒，屏幕可以一直黑着而任务继续执行。
     */
    fun acquire(screenOffMode: Boolean = false): Boolean {
        if (lock != null) return true
        val manager = power ?: return false
        var acquired: PowerManager.WakeLock? = null
        return runCatching {
            if (!screenOffMode && !manager.isInteractive) return false
            @Suppress("DEPRECATION")
            val created = manager.newWakeLock(
                if (screenOffMode) PowerManager.PARTIAL_WAKE_LOCK else PowerManager.SCREEN_BRIGHT_WAKE_LOCK,
                if (screenOffMode) "eta:run-cpu" else "eta:run-screen",
            )
            acquired = created
            created.setReferenceCounted(false)
            created.acquire()
            lock = created
            true
        }.getOrElse { throwable ->
            runCatching { acquired?.let { if (it.isHeld) it.release() } }
            AndroidAgentLogger.warn("Agent screen awake lease failed: ${throwable.safeLogType()}")
            false
        }
    }

    fun release() {
        val held = lock ?: return
        lock = null
        runCatching { if (held.isHeld) held.release() }
    }
}
