package io.github.mangi.eta.agent.scheduler

import io.github.mangi.eta.plugin.EtaKernel
import io.github.mangi.eta.plugin.PluginBackgroundEvent
import io.github.mangi.eta.plugin.PluginBackgroundEventListener
import io.github.mangi.eta.plugin.PluginCrashGuard
import io.github.mangi.eta.plugin.PluginException
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * 后台事件订阅登记处。宿主侧唯一持有插件监听器的地方。
 *
 * 三条硬规则：
 * 1. 载荷只有 [PluginBackgroundEvent] 的三个字段；通知标题/正文只留在宿主做任务匹配，
 *    从不进入本登记处的派发路径。
 * 2. 派发前与回调前各校验一次 owner/generation 绑定；回调前锁内身份检查是准入线性化点，撤销后不再准入。
 * 3. 数量与频率都有硬上限，插件无法用订阅把宿主刷爆。
 *
 * 锁纪律：本类内部锁只保护内存表，任何宿主回调（绑定判定、崩溃归因）和插件 listener 都在锁外调用，
 * 避免与持有 Host 监视器的撤销路径互锁。
 */
internal interface PluginBackgroundEventRegistry {
    fun register(
        ownerId: String,
        activationGeneration: Long,
        eventKey: String,
        sourcePackageName: String?,
        listener: PluginBackgroundEventListener,
    ): String

    fun unsubscribe(ownerId: String, activationGeneration: Long, subscriptionId: String): Boolean

    fun revokeOwner(ownerId: String, activationGeneration: Long): Int

    fun subscriptionIds(ownerId: String, activationGeneration: Long): List<String>

    fun dispatch(eventKey: String, sourcePackageName: String?, occurredAtEpochMs: Long)
}

internal class PluginBackgroundEventBus(
    private val bindingGate: (String, Long) -> Boolean,
    private val failureHandler: (String, Long, Throwable) -> Unit,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) : PluginBackgroundEventRegistry {

    private class Subscription(
        val id: String,
        val ownerId: String,
        val activationGeneration: Long,
        val eventKey: String,
        val sourcePackageName: String?,
        val listener: PluginBackgroundEventListener,
        val minIntervalMs: Long,
        var lastDeliveredAtMs: Long? = null,
    )

    private class OwnerBudget(var windowStartedAtMs: Long, var delivered: Int)

    private val lock = Any()
    private val subscriptions = LinkedHashMap<String, Subscription>()
    private val budgets = HashMap<String, OwnerBudget>()
    private val subscriptionCount = AtomicInteger(0)

    override fun register(
        ownerId: String,
        activationGeneration: Long,
        eventKey: String,
        sourcePackageName: String?,
        listener: PluginBackgroundEventListener,
    ): String {
        val key = eventKey.trim()
        if (key !in ScheduledTaskEvents.all) {
            throw PluginException("BACKGROUND_EVENT_UNSUPPORTED", "event $key is not implemented by the host")
        }
        val packageFilter = sourcePackageName?.trim()?.takeIf { it.isNotEmpty() }
        if (key == ScheduledTaskEvents.NOTIFICATION_POSTED) {
            if (packageFilter == null || !PACKAGE_NAME_PATTERN.matches(packageFilter)) {
                throw PluginException(
                    "BACKGROUND_EVENT_PACKAGE_REQUIRED",
                    "notification subscriptions must name exactly one source package",
                )
            }
        } else if (packageFilter != null) {
            throw PluginException(
                "BACKGROUND_EVENT_PACKAGE_NOT_APPLICABLE",
                "event $key has no package source",
            )
        }
        val id = "bg-event-${UUID.randomUUID()}"
        val subscription = Subscription(
            id = id,
            ownerId = ownerId,
            activationGeneration = activationGeneration,
            eventKey = key,
            sourcePackageName = packageFilter,
            listener = listener,
            minIntervalMs = if (key == ScheduledTaskEvents.NOTIFICATION_POSTED) {
                NOTIFICATION_MIN_INTERVAL_MS
            } else {
                DEFAULT_MIN_INTERVAL_MS
            },
        )
        synchronized(lock) {
            val owned = subscriptions.values.filter {
                it.ownerId == ownerId && it.activationGeneration == activationGeneration
            }
            if (owned.size >= MAX_SUBSCRIPTIONS_PER_OWNER) {
                throw PluginException(
                    "BACKGROUND_EVENT_SUBSCRIPTION_LIMIT_EXCEEDED",
                    "plugin $ownerId already holds ${owned.size} background event subscriptions",
                )
            }
            if (owned.count { it.eventKey == key } >= MAX_SUBSCRIPTIONS_PER_EVENT_KEY) {
                throw PluginException(
                    "BACKGROUND_EVENT_SUBSCRIPTION_LIMIT_EXCEEDED",
                    "plugin $ownerId already holds ${MAX_SUBSCRIPTIONS_PER_EVENT_KEY} subscriptions for $key",
                )
            }
            if (owned.any { it.eventKey == key && it.sourcePackageName == packageFilter }) {
                throw PluginException(
                    "BACKGROUND_EVENT_DUPLICATE",
                    "plugin $ownerId already subscribes to $key from ${packageFilter ?: "the host"}",
                )
            }
            subscriptions[id] = subscription
            subscriptionCount.set(subscriptions.size)
        }
        return id
    }

    override fun unsubscribe(ownerId: String, activationGeneration: Long, subscriptionId: String): Boolean =
        synchronized(lock) {
            val current = subscriptions[subscriptionId] ?: return@synchronized false
            if (current.ownerId != ownerId || current.activationGeneration != activationGeneration) {
                return@synchronized false
            }
            subscriptions.remove(subscriptionId)
            subscriptionCount.set(subscriptions.size)
            dropBudgetIfIdleLocked(ownerId)
            true
        }

    override fun revokeOwner(ownerId: String, activationGeneration: Long): Int = synchronized(lock) {
        val ids = subscriptions.values
            .filter { it.ownerId == ownerId && it.activationGeneration == activationGeneration }
            .map { it.id }
        ids.forEach { subscriptions.remove(it) }
        subscriptionCount.set(subscriptions.size)
        dropBudgetIfIdleLocked(ownerId)
        ids.size
    }

    override fun subscriptionIds(ownerId: String, activationGeneration: Long): List<String> =
        synchronized(lock) {
            subscriptions.values
                .filter { it.ownerId == ownerId && it.activationGeneration == activationGeneration }
                .map { it.id }
        }

    /** 没有任何订阅时直接返回，宿主路径与没有插件时完全一致。 */
    override fun dispatch(eventKey: String, sourcePackageName: String?, occurredAtEpochMs: Long) {
        if (subscriptionCount.get() == 0) return
        val candidates = synchronized(lock) {
            subscriptions.values.filter { matches(it, eventKey, sourcePackageName) }
        }
        if (candidates.isEmpty()) return

        // 绑定判定会进 Host，必须在锁外做。
        val active = candidates.filter { bindingGate(it.ownerId, it.activationGeneration) }
        val stale = candidates.filter { it !in active }
        if (stale.isNotEmpty()) {
            synchronized(lock) {
                stale.forEach { subscriptions.remove(it.id) }
                subscriptionCount.set(subscriptions.size)
                stale.map { it.ownerId }.distinct().forEach(::dropBudgetIfIdleLocked)
            }
        }
        if (active.isEmpty()) return

        val due = synchronized(lock) {
            val selected = mutableListOf<Subscription>()
            for (subscription in active) {
                if (subscriptions[subscription.id] !== subscription) continue
                val last = subscription.lastDeliveredAtMs
                if (last != null && occurredAtEpochMs - last < subscription.minIntervalMs) continue
                if (!consumeBudgetLocked(subscription.ownerId, occurredAtEpochMs)) continue
                subscription.lastDeliveredAtMs = occurredAtEpochMs
                selected += subscription
            }
            selected
        }
        if (due.isEmpty()) return

        val event = PluginBackgroundEvent(
            eventKey = eventKey,
            sourcePackageName = sourcePackageName,
            occurredAtEpochMs = occurredAtEpochMs,
        )
        due.forEach { subscription ->
            scope.launch { deliver(subscription, event) }
        }
    }

    private fun deliver(subscription: Subscription, event: PluginBackgroundEvent) {
        // 排队期间插件可能已被停用或撤销；回调前再次校验，失效订阅当场摘除。
        if (!bindingGate(subscription.ownerId, subscription.activationGeneration)) {
            synchronized(lock) {
                subscriptions.remove(subscription.id)
                subscriptionCount.set(subscriptions.size)
                dropBudgetIfIdleLocked(subscription.ownerId)
            }
            return
        }
        if (!admitCallback(subscription)) return
        try {
            PluginCrashGuard.run(subscription.ownerId) { subscription.listener.onBackgroundEvent(event) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            // 单个插件回调失败只归因到该插件，既不打断同批其它订阅，也不影响宿主自己的任务派发。
            runCatching { failureHandler(subscription.ownerId, subscription.activationGeneration, failure) }
        }
    }

    private fun admitCallback(subscription: Subscription): Boolean = synchronized(lock) {
        subscriptions[subscription.id] === subscription
    }

    private fun matches(subscription: Subscription, eventKey: String, sourcePackageName: String?): Boolean {
        if (subscription.eventKey != eventKey) return false
        val filter = subscription.sourcePackageName ?: return true
        return filter == sourcePackageName
    }

    private fun consumeBudgetLocked(ownerId: String, nowMs: Long): Boolean {
        val budget = budgets.getOrPut(ownerId) { OwnerBudget(nowMs, 0) }
        if (nowMs - budget.windowStartedAtMs >= OWNER_BUDGET_WINDOW_MS) {
            budget.windowStartedAtMs = nowMs
            budget.delivered = 0
        }
        if (budget.delivered >= MAX_CALLBACKS_PER_OWNER_WINDOW) return false
        budget.delivered += 1
        return true
    }

    private fun dropBudgetIfIdleLocked(ownerId: String) {
        if (subscriptions.values.none { it.ownerId == ownerId }) budgets.remove(ownerId)
    }

    companion object {
        /**
         * 单个插件的订阅总数上限。
         *
         * 宿主已把插件任务上限设为 32；订阅每次命中都要唤醒插件代码，比任务更便宜也更容易被滥用，
         * 因此收紧到 6：覆盖当前全部 5 个事件键各订阅一次，再留 1 条给额外的通知来源，
         * 再多只可能是放大攻击面而不是真实用例。
         */
        const val MAX_SUBSCRIPTIONS_PER_OWNER = 6

        /**
         * 同一插件对同一事件键的订阅上限。
         *
         * 非通知事件没有来源包名，重复订阅会被去重规则挡成 1 条，所以这条上限实际约束的是
         * "同时盯几个应用的通知"：最多 4 个包名。
         */
        const val MAX_SUBSCRIPTIONS_PER_EVENT_KEY = 4

        /**
         * 通知事件的最小回调间隔：5 分钟。
         *
         * 与宿主通知触发任务既有的冷却（ScheduledTaskRunner.NOTIFICATION_EVENT_COOLDOWN_MS）一致，
         * 保证插件回调不比宿主自身任务触发更密。
         */
        const val NOTIFICATION_MIN_INTERVAL_MS = 5 * 60_000L

        /**
         * 其余事件的最小回调间隔：1 分钟。
         *
         * 充电线松动会让 power_connected / power_disconnected 在几秒内反复触发，
         * 1 分钟冷却把这类抖动挡在插件回调之外。
         */
        const val DEFAULT_MIN_INTERVAL_MS = 60_000L

        /** 单个插件的回调预算窗口：5 分钟。 */
        const val OWNER_BUDGET_WINDOW_MS = 5 * 60_000L

        /**
         * 单个插件在一个窗口内的回调上限：20 次。
         *
         * 6 条订阅在 1 分钟冷却下最坏可到每 5 分钟 30 次；20 次把单个插件的回调压到
         * 平均每分钟 4 次以内，宿主侧不受可感知的抖动影响，同时正常插件（通知订阅 5 分钟冷却）不会触顶。
         */
        const val MAX_CALLBACKS_PER_OWNER_WINDOW = 20

        private val PACKAGE_NAME_PATTERN = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+$")

        /** 生产单例：绑定判定与崩溃归因都落到真实内核。 */
        val instance: PluginBackgroundEventBus = PluginBackgroundEventBus(
            bindingGate = { ownerId, generation -> EtaKernel.isBackgroundEventBindingActive(ownerId, generation) },
            failureHandler = { ownerId, generation, failure -> EtaKernel.recordPluginFailure(ownerId, generation, failure) },
        )
    }
}
