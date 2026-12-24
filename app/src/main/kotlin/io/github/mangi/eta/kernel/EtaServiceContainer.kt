package io.github.mangi.eta.kernel

/**
 * 主内核的服务作用域。
 *
 * 一个容器只管理自己注册的服务；子作用域可以读取父作用域的服务，但父作用域看不到子作用域。
 * 关闭容器时会按创建顺序的逆序释放实现了 [AutoCloseable] 的服务，保证依赖方先于被依赖方释放。
 */
class EtaServiceContainer(
    val scopeId: String,
    private val parent: EtaServiceContainer? = null,
) : AutoCloseable {
    private class Definition<T : Any>(
        val key: EtaServiceKey<T>,
        val dependsOn: List<EtaServiceKey<*>>,
        val eager: Boolean,
        val factory: (EtaServiceContainer) -> T,
    )

    private val lock = Any()
    private val definitions = LinkedHashMap<EtaServiceKey<*>, Definition<*>>()
    private val resolved = HashMap<EtaServiceKey<*>, Any>()
    private val creationOrder = ArrayList<EtaServiceKey<*>>()
    private val resolving = ThreadLocal.withInitial { ArrayList<String>() }
    private var started = false
    private var closed = false

    fun <T : Any> bind(
        key: EtaServiceKey<T>,
        dependsOn: List<EtaServiceKey<*>> = emptyList(),
        eager: Boolean = false,
        factory: (EtaServiceContainer) -> T,
    ) {
        synchronized(lock) {
            check(!closed) { "service scope $scopeId is closed" }
            check(!started) { "service scope $scopeId has already started" }
            check(!definitions.containsKey(key)) { "service ${key.id} is already registered in $scopeId" }
            definitions[key] = Definition(key, dependsOn.toList(), eager, factory)
        }
    }

    fun <T : Any> provide(
        key: EtaServiceKey<T>,
        instance: T,
        eager: Boolean = false,
    ) {
        bind(key, eager = eager) { instance }
    }

    /**
     * 解析服务；首次访问时创建并缓存。循环依赖会在解析路径上直接报错。
     */
    fun <T : Any> get(key: EtaServiceKey<T>): T {
        synchronized(lock) {
            check(!closed) { "service scope $scopeId is closed" }
            @Suppress("UNCHECKED_CAST")
            val cached = resolved[key] as T?
            if (cached != null) return cached

            val definition = definitions[key]
            if (definition == null) {
                return parent?.get(key)
                    ?: throw IllegalStateException("service ${key.id} is not registered in $scopeId")
            }

            val path = resolving.get() ?: ArrayList<String>().also { resolving.set(it) }
            check(key.id !in path) {
                "cyclic service dependency: ${(path + key.id).joinToString(" -> ")}"
            }
            path.add(key.id)
            try {
                definition.dependsOn.forEach { dependency -> resolveDependency(dependency) }
                @Suppress("UNCHECKED_CAST")
                val created = (definition as Definition<T>).factory(this)
                resolved[key] = created
                creationOrder.add(key)
                return created
            } catch (failure: Throwable) {
                path.removeAt(path.lastIndex)
                throw failure
            } finally {
                if (path.isNotEmpty() && path.lastOrNull() == key.id) {
                    path.removeAt(path.lastIndex)
                }
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun resolveDependency(dependency: EtaServiceKey<*>) {
        get(dependency as EtaServiceKey<Any>)
    }

    fun <T : Any> find(key: EtaServiceKey<T>): T? = synchronized(lock) {
        if (closed) return null
        if (resolved.containsKey(key) || definitions.containsKey(key)) get(key) else parent?.find(key)
    }

    fun isRegistered(key: EtaServiceKey<*>): Boolean =
        synchronized(lock) { definitions.containsKey(key) || parent?.isRegistered(key) == true }

    /**
     * 按依赖顺序实例化所有 eager 服务。普通服务保持懒加载，不影响启动耗时。
     */
    fun start() {
        synchronized(lock) {
            check(!closed) { "service scope $scopeId is closed" }
            if (started) return
            started = true
            definitions.values.filter { it.eager }.forEach { definition -> get(definition.key) }
        }
    }

    fun child(childId: String): EtaServiceContainer = EtaServiceContainer(childId, this)

    override fun close() {
        val toClose = synchronized(lock) {
            if (closed) return
            closed = true
            val keys = creationOrder.asReversed().toList()
            creationOrder.clear()
            val instances = keys.mapNotNull { key -> resolved.remove(key)?.let { key to it } }
            resolved.clear()
            definitions.clear()
            instances
        }
        var firstFailure: Throwable? = null
        toClose.forEach { (key, instance) ->
            if (instance is AutoCloseable) {
                runCatching { instance.close() }.onFailure { failure ->
                    if (firstFailure == null) firstFailure = failure
                }
            }
        }
        firstFailure?.let { throw it }
    }
}