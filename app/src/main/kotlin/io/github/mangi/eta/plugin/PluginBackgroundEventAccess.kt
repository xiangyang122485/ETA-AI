package io.github.mangi.eta.plugin

import io.github.mangi.eta.agent.scheduler.PluginBackgroundEventBus
import io.github.mangi.eta.agent.scheduler.PluginBackgroundEventRegistry
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 插件后台事件能力句柄。
 *
 * 与 [PluginTaskSchedulerAccess] 同一套租约语义：能力判定、owner + generation 绑定与撤销
 * 都由宿主提供，实例只负责在每次调用前后复核绑定，并在撤销时把订阅整批摘掉。
 */
internal class PluginBackgroundEventAccess(
    ownerId: String,
    activationGenerationValue: Long,
    private val grantedCapabilities: () -> Set<String>,
    private val isCurrent: () -> Boolean,
    private val registry: PluginBackgroundEventRegistry = PluginBackgroundEventBus.instance,
) : PluginBackgroundEventLease {
    override val ownerId: String = ownerId
    override val activationGeneration: Long = activationGenerationValue

    private val leaseLock = Any()
    private val closed = AtomicBoolean(false)
    private var subscriptionsRevoked = false // Guarded by leaseLock.

    override fun subscribe(
        eventKey: String,
        sourcePackageName: String?,
        listener: PluginBackgroundEventListener,
    ): String {
        checkActive()
        requireCapability()
        checkActive()
        // Host revocation takes the lease lock; do not call back into Host while holding it.
        val subscriptionId = synchronized(leaseLock) {
            if (closed.get()) throw revoked()
            registry.register(ownerId, activationGeneration, eventKey, sourcePackageName, listener)
        }
        if (!isActive()) {
            registry.unsubscribe(ownerId, activationGeneration, subscriptionId)
            throw revoked()
        }
        return subscriptionId
    }

    override fun unsubscribe(subscriptionId: String): Boolean {
        checkActive()
        val removed = registry.unsubscribe(ownerId, activationGeneration, subscriptionId)
        checkActive()
        return removed
    }

    override fun activeSubscriptions(): List<String> {
        checkActive()
        val ids = registry.subscriptionIds(ownerId, activationGeneration)
        checkActive()
        return ids
    }

    override fun close() {
        closeAndRevoke()
    }

    override fun revokePersistentSubscriptions() {
        closeAndRevoke()
    }

    private fun closeAndRevoke() {
        val shouldRevoke = synchronized(leaseLock) {
            closed.set(true)
            if (subscriptionsRevoked) false else {
                subscriptionsRevoked = true
                true
            }
        }
        if (shouldRevoke) registry.revokeOwner(ownerId, activationGeneration)
    }

    private fun checkActive() {
        if (!isActive()) throw revoked()
    }

    private fun isActive(): Boolean = !closed.get() && isCurrent()

    private fun requireCapability() {
        if (PluginCapability.BACKGROUND_EVENTS !in grantedCapabilities()) {
            throw PluginException(
                "BACKGROUND_EVENT_CAPABILITY_DENIED",
                "plugin $ownerId is not granted ${PluginCapability.BACKGROUND_EVENTS}",
            )
        }
    }

    private fun revoked() = PluginException("PLUGIN_DISABLED", "background event access was revoked")
}
