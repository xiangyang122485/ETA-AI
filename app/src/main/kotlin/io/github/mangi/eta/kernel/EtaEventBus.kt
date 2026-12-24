package io.github.mangi.eta.kernel

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

/** 事件总线订阅句柄；关闭后不会再次收到事件。 */
interface EtaEventSubscription : AutoCloseable {
    val active: Boolean
    override fun close()
}

/**
 * 主内核事件总线。
 *
 * - 支持按优先级排序和按 owner 批量撤销；
 * - 同步派发，保证事件在调用线程内按顺序处理；
 * - 单个监听器失败不会中断其他监听器，错误交给宿主诊断回调。
 */
class EtaEventBus(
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
    private val subscriptions = CopyOnWriteArrayList<Subscription<*>>()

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

    fun publish(event: Any): Int {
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
        return delivered
    }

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
}