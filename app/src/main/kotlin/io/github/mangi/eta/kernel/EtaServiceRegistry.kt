package io.github.mangi.eta.kernel

/**
 * 类型化服务键。
 *
 * 服务键的身份由 [id] 和运行时 [type] 共同决定；[id] 只用于日志、诊断和依赖声明，
 * 不允许通过字符串绕过类型系统。
 */
class EtaServiceKey<T : Any>(
    val id: String,
    val type: Class<T>,
) {
    init {
        require(ID_PATTERN.matches(id)) { "invalid service key id: $id" }
    }

    override fun equals(other: Any?): Boolean =
        other is EtaServiceKey<*> && other.id == id && other.type == type

    override fun hashCode(): Int = 31 * id.hashCode() + type.hashCode()

    override fun toString(): String = "EtaServiceKey($id, ${type.name})"

    companion object {
        private val ID_PATTERN = Regex("^[a-z][a-z0-9._-]{1,79}$")
    }
}

inline fun <reified T : Any> etaServiceKey(id: String): EtaServiceKey<T> =
    EtaServiceKey(id, T::class.java)

/**
 * 宿主或插件向服务表注册的一个条目。
 *
 * [ownerId] 为空表示宿主服务；非空表示该服务由某个插件贡献，停用插件时按 owner 整体撤销。
 */
class EtaServiceEntry<T : Any> internal constructor(
    val ownerId: String?,
    val instance: T,
) {
    val isHost: Boolean get() = ownerId == null
}

class EtaServiceConflictException(message: String) : IllegalStateException(message)

/**
 * 带所有者隔离的运行时服务表，供插件宿主使用。
 *
 * 规则：
 * 1. 同一类型可以被同一个 owner 重复提供，后注册覆盖前者；
 * 2. 不同 owner 不允许抢占同一类型，避免插件停用后把宿主服务腾空；
 * 3. [removeOwner] 只移除该 owner 的条目，不影响宿主和其他插件。
 */
class EtaServiceRegistry {
    private val entries = LinkedHashMap<Class<*>, EtaServiceEntry<*>>()

    @Synchronized
    fun <T : Any> put(type: Class<T>, instance: T, ownerId: String? = null) {
        val existing = entries[type]
        if (existing != null && existing.ownerId != ownerId) {
            throw EtaServiceConflictException(
                "service ${type.name} is already provided by ${existing.ownerId ?: "host"}",
            )
        }
        entries[type] = EtaServiceEntry(ownerId, instance)
    }

    @Synchronized
    fun <T : Any> find(type: Class<T>): EtaServiceEntry<T>? {
        val entry = entries[type] ?: return null
        @Suppress("UNCHECKED_CAST")
        val instance = entry.instance as T
        return EtaServiceEntry(entry.ownerId, instance)
    }

    @Synchronized
    fun <T : Any> get(type: Class<T>): T? = find(type)?.instance

    @Synchronized
    fun removeOwner(ownerId: String): Boolean {
        val iterator = entries.entries.iterator()
        var removed = false
        while (iterator.hasNext()) {
            if (iterator.next().value.ownerId == ownerId) {
                iterator.remove()
                removed = true
            }
        }
        return removed
    }

    @Synchronized
    fun clear() = entries.clear()

    @Synchronized
    fun size(): Int = entries.size
}