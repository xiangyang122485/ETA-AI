package io.github.mangi.eta.kernel

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

/** 事件总线订阅句柄；关闭后不会再次收到事件。 */
interface EtaEventSubscription : AutoCloseable {
    val active: Boolean
    override fun close()
}

/** 事件总线保留的最近一条事件摘要；不复制事件对象，调用方必须只读取不可变字段。 */
data class EtaEventRecord(
    val sequence: Long,
    val event: Any,
    val delivered: Int,
    val timestampMillis: Long,
)

/**
 * 主内核事件总线。
 *
 * - 支持按优先级排序和按 owner 批量撤销；
 * - 同步派发，保证事件在调用线程内按顺序处理；
 * - 单个监听器失败不会中断其他监听器，错误交给宿主诊断回调；
 * - 可选保留最近事件的有界历史，并支持不重复写入历史的顺序重放。
 */
class EtaEventBus(
    historyLimit: Int = DEFAULT_HISTORY_LIMIT,
    private val onListenerFailure: (String, Throwable) -> Unit = { _, _ -> },
) {
    private class Subscription<E : Any>(
        val id: Long,
        val ownerId: String?,
        val priority: Int,
        val type: Class<E>,
        val listener: (E) -> Unit,
    ) : EtaEventSubscription {
        @Volatile
        override var active: Boolean = true
            private set

        override fun close() {
            active = false
        }
    }

    private val nextId = AtomicLong()
    private val nextSequence = AtomicLong()
    private val subscriptions = CopyOnWriteArrayList<Subscription<*>>()
    private val maxHistory = historyLimit.coerceAtLeast(0)
    private val historyLock = Any()
    private val history = ArrayDeque<EtaEventRecord>()

    fun <E : Any> subscribe(
        type: Class<E>,
        ownerId: String? = null,
        priority: Int = 0,
        listener: (E) -> Unit,
    ): EtaEventSubscription {
        val subscription = Subscription(nextId.incrementAndGet(), ownerId, priority, type, listener)
        subscriptions.add(subscription)
        return subscription
    }

    fun publish(event: Any): Int = dispatch(event, recordHistory = true)

    private fun dispatch(event: Any, recordHistory: Boolean): Int {
        val ordered = subscriptions.filter { it.active && it.type.isInstance(event) }
            .sortedWith(compareByDescending<Subscription<*>> { it.priority }.thenBy { it.id })
        var delivered = 0
        ordered.forEach { subscription ->
            if (!subscription.active) return@forEach
            try {
                @Suppress("UNCHECKED_CAST")
                (subscription as Subscription<Any>).listener(event)
                delivered++
            } catch (failure: Throwable) {
                onListenerFailure(subscription.ownerId ?: "anonymous", failure)
            }
        }
        if (recordHistory && maxHistory > 0) {
            synchronized(historyLock) {
                history.addLast(
                    EtaEventRecord(
                        sequence = nextSequence.incrementAndGet(),
                        event = event,
                        delivered = delivered,
                        timestampMillis = System.currentTimeMillis(),
                    ),
                )
                while (history.size > maxHistory) history.removeFirst()
            }
        }
        return delivered
    }

    /** 返回最近的事件记录（按发生顺序从旧到新）；可按事件类型过滤。 */
    fun recent(limit: Int = 32, type: Class<*>? = null): List<EtaEventRecord> {
        if (limit <= 0) return emptyList()
        return synchronized(historyLock) {
            history.asSequence()
                .filter { type == null || type.isInstance(it.event) }
                .toList()
                .takeLast(limit)
        }
    }

    /**
     * 按发生顺序重新派发最近事件，不写入历史，避免重放导致记录膨胀。
     * 返回本次成功投递的监听器调用次数；监听器失败仍按总线隔离规则处理。
     */
    fun replay(limit: Int = DEFAULT_HISTORY_LIMIT, type: Class<*>? = null): Int {
        val snapshot = recent(limit, type)
        return snapshot.sumOf { dispatch(it.event, recordHistory = false) }
    }

    fun clearHistory() {
        synchronized(historyLock) { history.clear() }
    }

    fun historySize(): Int = synchronized(historyLock) { history.size }

    fun removeOwner(ownerId: String): Int {
        var removed = 0
        subscriptions.forEach { subscription ->
            if (subscription.ownerId == ownerId && subscription.active) {
                subscription.close()
                removed++
            }
        }
        subscriptions.removeAll { !it.active }
        return removed
    }

    fun clear() {
        subscriptions.forEach { it.close() }
        subscriptions.clear()
    }

    fun activeCount(): Int = subscriptions.count { it.active }

    companion object {
        const val DEFAULT_HISTORY_LIMIT = 256
    }
}
