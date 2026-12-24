package io.github.mangi.eta.kernel

/**
 * 插件激活策略，对应 FreeForm Harness 描述符里的 α。
 *
 * - EAGER：宿主启动时立即激活；
 * - LAZY：首次被调用或打开页面时激活；
 * - EVENT：只监听声明的事件前缀，收到匹配事件后再激活。
 */
enum class EtaActivationPolicy { EAGER, LAZY, EVENT }

/**
 * ETAP v2 插件声明面（对照 FFH 的 9 元组描述符）：
 * R 必需服务、O 可选服务、P 提供服务、Ho 拥有 Hook、Hb 观察 Hook、Hw 包裹 Hook、
 * E 可发射事件前缀、C 配置类型、α 激活策略。
 *
 * 旧版插件没有 descriptor 时保持 null，行为与原来一致；声明了 descriptor 的插件在安装和装配时
 * 会先做静态兼容检查，不必等代码执行后才发现冲突。
 */
data class EtaPluginDescriptor(
    val requiredServices: Set<String> = emptySet(),
    val optionalServices: Set<String> = emptySet(),
    val providedServices: Set<String> = emptySet(),
    val ownedHooks: Set<String> = emptySet(),
    val observedHooks: Set<String> = emptySet(),
    val wrappedHooks: Set<String> = emptySet(),
    val emittedEvents: Set<String> = emptySet(),
    val configType: String? = null,
    val activation: EtaActivationPolicy = EtaActivationPolicy.LAZY,
    val activationEventPrefixes: Set<String> = emptySet(),
) {
    init {
        validateSelf()
    }

    private fun validateSelf() {
        require(requiredServices.intersect(optionalServices).isEmpty()) {
            "required and optional services must be disjoint: ${requiredServices.intersect(optionalServices)}"
        }
        require(ownedHooks.intersect(observedHooks).isEmpty() &&
            ownedHooks.intersect(wrappedHooks).isEmpty() &&
            observedHooks.intersect(wrappedHooks).isEmpty()) {
            "a hook may not be owned, observed and wrapped by the same plugin"
        }
        (requiredServices + optionalServices + providedServices).forEach(::requireServiceId)
        (ownedHooks + observedHooks + wrappedHooks).forEach(::requireHookId)
        emittedEvents.forEach(::requireEventPrefix)
        activationEventPrefixes.forEach(::requireEventPrefix)
        configType?.let { require(CONFIG_TYPE_PATTERN.matches(it)) { "invalid config type: $it" } }
        when (activation) {
            EtaActivationPolicy.EVENT -> require(activationEventPrefixes.isNotEmpty()) {
                "EVENT activation requires at least one event prefix"
            }
            else -> require(activationEventPrefixes.isEmpty()) {
                "${activation.name} activation must not declare event prefixes"
            }
        }
    }

    companion object {
        private val SERVICE_ID_PATTERN = Regex("^[a-z][a-z0-9._-]{1,79}$")
        private val HOOK_ID_PATTERN = Regex("^[a-z][a-z0-9._-]{1,95}$")
        private val EVENT_PREFIX_PATTERN = Regex("^[a-z][a-z0-9._-]{0,63}$")
        private val CONFIG_TYPE_PATTERN = Regex("^[A-Za-z0-9._-]{1,120}$")

        private fun requireServiceId(value: String) {
            require(SERVICE_ID_PATTERN.matches(value)) { "invalid service id: $value" }
        }

        private fun requireHookId(value: String) {
            require(HOOK_ID_PATTERN.matches(value)) { "invalid hook id: $value" }
        }

        private fun requireEventPrefix(value: String) {
            require(EVENT_PREFIX_PATTERN.matches(value)) { "invalid event prefix: $value" }
        }
    }
}

class EtaDescriptorValidationException(
    val code: String,
    message: String,
) : IllegalStateException(message)

/** 一组待装配插件的描述符静态检查器。 */
object EtaPluginAssemblyValidator {
    /**
     * 检查服务提供者唯一性、Hook 所有权、事件触发前缀和必需服务覆盖。
     *
     * @param descriptors 插件 id 到描述符的映射，只包含本次参与装配的插件；
     * @param hostProvidedServices 宿主自身提供的服务键；
     * @param hostEmittedEventPrefixes 宿主可发射的事件前缀（插件可监听宿主事件）。
     */
    fun validate(
        descriptors: Map<String, EtaPluginDescriptor>,
        hostProvidedServices: Set<String> = emptySet(),
        hostEmittedEventPrefixes: Set<String> = emptySet(),
    ) {
        val serviceProviders = HashMap<String, String>()
        hostProvidedServices.forEach { serviceProviders[it] = "<host>" }
        val hookOwners = HashMap<String, String>()
        val emittedPrefixes = hostEmittedEventPrefixes.toMutableSet()

        descriptors.forEach { (pluginId, descriptor) ->
            descriptor.providedServices.forEach { service ->
                val previous = serviceProviders.put(service, pluginId)
                if (previous != null) {
                    throw EtaDescriptorValidationException(
                        "SERVICE_PROVIDER_DUPLICATE",
                        "service $service is provided by both $previous and $pluginId",
                    )
                }
            }
            descriptor.ownedHooks.forEach { hook ->
                val previous = hookOwners.put(hook, pluginId)
                if (previous != null) {
                    throw EtaDescriptorValidationException(
                        "HOOK_OWNER_DUPLICATE",
                        "hook $hook is owned by both $previous and $pluginId",
                    )
                }
            }
            emittedPrefixes += descriptor.emittedEvents
        }

        descriptors.forEach { (pluginId, descriptor) ->
            val providedServices = serviceProviders.keys
            val missing = descriptor.requiredServices - providedServices
            if (missing.isNotEmpty()) {
                throw EtaDescriptorValidationException(
                    "REQUIRED_SERVICE_MISSING",
                    "plugin $pluginId requires unavailable services: ${missing.sorted().joinToString()}",
                )
            }
            val observedOrWrapped = descriptor.observedHooks + descriptor.wrappedHooks
            val unownedHooks = observedOrWrapped.filter { it !in hookOwners.keys }
            if (unownedHooks.isNotEmpty()) {
                throw EtaDescriptorValidationException(
                    "HOOK_OWNER_MISSING",
                    "plugin $pluginId observes or wraps hooks without an owner: ${unownedHooks.sorted().joinToString()}",
                )
            }
            if (descriptor.activation == EtaActivationPolicy.EVENT) {
                val unknownPrefixes = descriptor.activationEventPrefixes.filter { prefix ->
                    emittedPrefixes.none { emitted -> emitted == prefix || emitted.startsWith("$prefix.") || prefix.startsWith("$emitted.") }
                }
                if (unknownPrefixes.isNotEmpty()) {
                    throw EtaDescriptorValidationException(
                        "EVENT_PREFIX_UNKNOWN",
                        "plugin $pluginId activates on undeclared prefixes: ${unknownPrefixes.sorted().joinToString()}",
                    )
                }
            }
        }
    }
}