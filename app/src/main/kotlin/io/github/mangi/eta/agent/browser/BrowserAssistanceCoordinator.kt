package io.github.mangi.eta.agent.browser

import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 一趟正在由用户本人完成的私密操作（登录、密码、验证码等）。 */
internal data class BrowserAssistance(
    val id: String,
    val runId: String,
    val sessionKey: String,
    val detail: String,
)

/**
 * 用户协助期间的全局封锁。
 *
 * 用户接手页面后，代理必须真的停下来：不是"少读一点"，而是在所有工具入口上拒绝执行，
 * 直到用户点「我已完成协助」。只挡浏览器工具不够——同一部手机上的屏幕、剪贴板、文件工具
 * 也可能碰到同一份凭据。
 */
internal object BrowserAssistanceCoordinator {
    private val _active = MutableStateFlow<BrowserAssistance?>(null)
    val active = _active.asStateFlow()

    /** id → 是否完成（false 表示用户中止）。 */
    private val outcomes = ConcurrentHashMap<String, Boolean>()

    val isActive: Boolean get() = _active.value != null

    fun begin(assistance: BrowserAssistance): Boolean = synchronized(this) {
        if (_active.value != null) return false
        _active.value = assistance
        true
    }

    fun finish(id: String, completed: Boolean): Boolean = synchronized(this) {
        val current = _active.value ?: return false
        if (current.id != id) return false
        outcomes[id] = completed
        _active.value = null
        true
    }

    fun outcome(id: String): Boolean? = outcomes[id]

    fun forget(id: String) {
        outcomes.remove(id)
    }

    /** 等待方退出（取消或超时）时收尾；用户已经点过完成的，结果留给等待方先读走。 */
    fun cancel(id: String) {
        synchronized(this) {
            if (_active.value?.id == id) _active.value = null
        }
    }
}
