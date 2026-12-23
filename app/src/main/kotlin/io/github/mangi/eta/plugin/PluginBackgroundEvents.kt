package io.github.mangi.eta.plugin

/**
 * 插件可见的后台事件载荷。
 *
 * 载荷被刻意压到三个字段：事件键、来源包名（仅通知事件有值）与发生时间。
 * 通知标题、正文、subText、通知 extras、完整 `StatusBarNotification` 以及通知历史
 * 一律留在宿主内部，只用于宿主自己的任务匹配，绝不进入插件侧。
 * 这个类型没有其它构造入口，插件拿不到比这三个字段更多的数据。
 */
data class PluginBackgroundEvent(
    val eventKey: String,
    val sourcePackageName: String?,
    val occurredAtEpochMs: Long,
)

fun interface PluginBackgroundEventListener {
    fun onBackgroundEvent(event: PluginBackgroundEvent)
}

/**
 * 后台事件订阅面。
 *
 * 订阅只存在于内存，生命周期与插件本次激活的 lease 完全一致：停用、安全模式、
 * 崩溃与卸载都会走宿主既有的租约撤销路径把订阅整批摘掉；进程重启后内存里本来就没有
 * 旧订阅，因此不存在需要清理的持久孤儿监听。
 */
interface PluginBackgroundEvents : AutoCloseable {
    /**
     * 订阅一个宿主已实现的事件键，返回订阅 id。
     *
     * 通知事件必须给出 [sourcePackageName]：宿主不允许"订阅所有应用的通知"，
     * 这与宿主自身通知触发任务要求指定包名的口径一致。
     */
    fun subscribe(
        eventKey: String,
        sourcePackageName: String? = null,
        listener: PluginBackgroundEventListener,
    ): String

    /** 撤销本插件自己的订阅；跨 owner 的订阅 id 撤销一律返回 false。 */
    fun unsubscribe(subscriptionId: String): Boolean

    /** 当前 lease 下仍然生效的订阅 id；只含 id，不含任何事件内容。 */
    fun activeSubscriptions(): List<String>

    override fun close()
}

/** 宿主撤销路径统一处理的事件租约。 */
internal interface PluginBackgroundEventLease : PluginBackgroundEvents {
    val ownerId: String
    val activationGeneration: Long

    /** 撤销该 owner/generation 的全部订阅；幂等。 */
    fun revokePersistentSubscriptions()
}
