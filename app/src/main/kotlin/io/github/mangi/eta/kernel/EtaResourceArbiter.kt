package io.github.mangi.eta.kernel

import java.util.concurrent.atomic.AtomicLong

/** 资源被占用时请求方的处置策略。 */
enum class EtaBusyDisposition { INTERRUPT, DEFER, DISCARD }

enum class EtaLeaseOutcome { ACQUIRED, DEFERRED, DISCARDED }

data class EtaResourceRequest(
    val ownerId: String,
    val resources: Set<String>,
    val priority: Int = 0,
    val busyDisposition: EtaBusyDisposition = EtaBusyDisposition.DEFER,
) {
    init {
        require(ownerId.isNotBlank()) { "lease owner must not be blank" }
        require(resources.isNotEmpty()) { "lease must request at least one resource" }
    }
}

class EtaResourceLease internal constructor(
    val leaseId: Long,
    val ownerId: String,
    val resources: Set<String>,
    internal val epoch: Long,
    private val onClose: (EtaResourceLease) -> Unit,
) : AutoCloseable {
    @Volatile
    var active: Boolean = true
        private set

    internal fun deactivate() {
        active = false
    }

    override fun close() {
        if (active) onClose(this)
    }
}

sealed interface EtaLeaseResult {
    data class Acquired(val lease: EtaResourceLease) : EtaLeaseResult
    data class Deferred(val busyResources: Set<String>) : EtaLeaseResult
    data class Discarded(val busyResources: Set<String>) : EtaLeaseResult
}

/**
 * L1 级独占资源仲裁器。
 *
 * - 每个资源同一时间最多一个持有者；
 * - 多资源请求按事务处理，要么全部拿到，要么一个都不拿；
 * - 高优先级请求可以按 INTERRUPT 策略原子抢占旧租约，旧租约的 epoch 立即失效；
 * - 旧租约之后关闭不会误释放新持有者的资源。
 */
class EtaResourceArbiter {
    private class Holder(
        val lease: EtaResourceLease,
        val priority: Int,
    )

    private val nextLeaseId = AtomicLong()
    private val nextEpoch = AtomicLong()
    private val holders = HashMap<String, Holder>()

    @Synchronized
    fun acquire(request: EtaResourceRequest): EtaLeaseResult {
        val busy = request.resources.filter { resource ->
            val holder = holders[resource]
            holder != null && holder.lease.ownerId != request.ownerId
        }.toSet()
        if (busy.isNotEmpty()) {
            val interruptible = busy.all { resource ->
                val holder = holders.getValue(resource)
                request.busyDisposition == EtaBusyDisposition.INTERRUPT && request.priority > holder.priority
            }
            when {
                interruptible -> busy.forEach { resource ->
                    holders.remove(resource)?.lease?.deactivate()
                }
                request.busyDisposition == EtaBusyDisposition.DISCARD -> return EtaLeaseResult.Discarded(busy)
                else -> return EtaLeaseResult.Deferred(busy)
            }
        }
        // 同一 owner 重新申请已持有资源时，替换旧租约，保证单写者语义。
        val ownedBusy = request.resources.filter { holders[it]?.lease?.ownerId == request.ownerId }
        ownedBusy.forEach { resource -> holders.remove(resource)?.lease?.deactivate() }
        val lease = EtaResourceLease(
            leaseId = nextLeaseId.incrementAndGet(),
            ownerId = request.ownerId,
            resources = request.resources.toSet(),
            epoch = nextEpoch.incrementAndGet(),
            onClose = { lease -> release(lease) },
        )
        request.resources.forEach { resource -> holders[resource] = Holder(lease, request.priority) }
        return EtaLeaseResult.Acquired(lease)
    }

    @Synchronized
    fun release(lease: EtaResourceLease) {
        if (!lease.active) return
        lease.resources.forEach { resource ->
            val holder = holders[resource]
            if (holder?.lease?.leaseId == lease.leaseId && holder.lease.epoch == lease.epoch) {
                holders.remove(resource)
            }
        }
        lease.deactivate()
    }

    @Synchronized
    fun releaseOwner(ownerId: String) {
        holders.entries.removeAll { (_, holder) ->
            if (holder.lease.ownerId == ownerId) {
                holder.lease.deactivate()
                true
            } else {
                false
            }
        }
    }

    @Synchronized
    fun holderOf(resource: String): String? = holders[resource]?.lease?.ownerId

    @Synchronized
    fun activeLeaseCount(): Int = holders.values.map { it.lease.leaseId }.toSet().size
}