package io.github.mangi.eta.plugin

import io.github.mangi.eta.data.model.ScheduledTask
import org.json.JSONObject
import java.io.File

/** 一个可被多个插件追加条目的扩展点；宿主只按对象身份区分扩展点。 */
class ExtensionPoint<T : Any>(
    val id: String,
    val requiredCapabilities: Set<String> = emptySet(),
    /** Capability contract for untrusted external packages when it differs from built-in SPI. */
    val externalRequiredCapabilities: Set<String>? = null,
) {
    internal fun capabilitiesFor(external: Boolean): Set<String> =
        if (external) externalRequiredCapabilities ?: requiredCapabilities else requiredCapabilities

    override fun toString(): String = "ExtensionPoint($id)"
}

/**
 * 插件与宿主之间的全部接口。
 *
 * 插件拿不到 Application、Activity 或任意 View：所有能力都必须先由宿主在服务表里暴露，
 * 未授予的能力在插件侧根本不存在。这样同一个插件在沙箱运行时里也能按同一套接口工作。
 */
internal interface EtapScriptExecutionContext {
    fun executeExecutionEnvironmentScript(script: String, argumentsJson: String): String
    fun executeAgentObserverScript(script: String, argumentsJson: String): String
    fun executeBrowserSessionProviderScript(script: String, argumentsJson: String): String
    fun executeBackgroundEventScript(script: String, argumentsJson: String): String
}

interface PluginContext {
    val manifest: PluginManifest
    /** Runtime ownership identity; legacy registrations currently alias it to the manifest ID. */
    val ownerId: String get() = manifest.id
    /** Installed implementation identity; this remains stable across composition instances. */
    val implementationId: String get() = manifest.id
    val pluginId: String get() = ownerId
    val activationGeneration: Long

    val scheduler: PluginTaskScheduler
        get() = throw PluginException("CAPABILITY_NOT_DECLARED", "scheduler capability is unavailable")

    /**
     * 后台事件订阅面；需要清单声明并由用户授予 [PluginCapability.BACKGROUND_EVENTS]。
     *
     * 载荷只有事件键、来源包名与发生时间，通知正文永远留在宿主内部。
     */
    val backgroundEvents: PluginBackgroundEvents
        get() = throw PluginException("CAPABILITY_NOT_DECLARED", "background events capability is unavailable")

    /** 注册一个服务实现；禁用插件时宿主自动移除。同类型只保留最后注册者。 */
    fun <T : Any> provide(type: Class<T>, instance: T)

    /** 查询宿主已提供的服务；能力范围在启用前按清单校验。 */
    fun <T : Any> service(type: Class<T>): T?

    /** 向扩展点追加一个条目；禁用插件时宿主自动移除。 */
    fun <T : Any> contribute(point: ExtensionPoint<T>, value: T)

    fun config(): JSONObject

    fun saveConfig(config: JSONObject)

    fun terminalRootfsDirectory(profileId: String): File

    /** 宿主私有数据根目录；需要落盘原生载荷的运行时通过它申请隔离目录。 */
    fun hostFilesDir(): File? = null

    fun log(message: String)
}
