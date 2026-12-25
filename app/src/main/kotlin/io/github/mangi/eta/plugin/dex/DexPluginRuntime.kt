package io.github.mangi.eta.plugin.dex

import dalvik.system.DexClassLoader
import io.github.mangi.eta.plugin.PluginException
import java.io.File

/**
 * 在宿主进程内加载一个已通过 ETAP 校验的 DEX 插件。
 *
 * 仅接收可信来源：dex 文件在加载前会落盘为只读文件，满足 Android 14 对动态代码加载的要求；
 * 每个插件有独立数据目录，类加载器以宿主类加载器为父级，但不把宿主对象直接交给插件。
 */
internal class DexPluginRuntime(
    private val pluginId: String,
    private val className: String,
    private val dexBytes: ByteArray,
    private val pluginDataDir: File,
    private val logger: (String) -> Unit,
    private val parentClassLoader: ClassLoader = EtaDexPlugin::class.java.classLoader
        ?: DexPluginRuntime::class.java.classLoader
        ?: ClassLoader.getSystemClassLoader(),
) : AutoCloseable {
    private var delegate: EtaDexPlugin? = null
    private var loaded = false

    @Synchronized
    fun load() {
        if (loaded) return
        val root = pluginDataDir.canonicalFile
        if (!root.exists() && !root.mkdirs()) {
            throw PluginException("DEX_PLUGIN_STORAGE_UNAVAILABLE", "cannot create dex plugin directory for $pluginId")
        }
        val dexFile = File(root, "plugin.dex")
        val tempFile = File(root, "plugin.dex.tmp")
        try {
            tempFile.outputStream().use { output -> output.write(dexBytes) }
            if (dexFile.exists() && !dexFile.delete()) {
                throw PluginException("DEX_PLUGIN_STORAGE_UNAVAILABLE", "cannot replace staged dex for $pluginId")
            }
            if (!tempFile.renameTo(dexFile)) {
                throw PluginException("DEX_PLUGIN_STORAGE_UNAVAILABLE", "cannot stage dex for $pluginId")
            }
            dexFile.setReadOnly()
            val optimizedDir = File(root, "odex")
            if (!optimizedDir.exists() && !optimizedDir.mkdirs()) {
                throw PluginException("DEX_PLUGIN_STORAGE_UNAVAILABLE", "cannot create dex output directory for $pluginId")
            }
            val classLoader = DexClassLoader(
                dexFile.absolutePath,
                optimizedDir.absolutePath,
                null,
                parentClassLoader,
            )
            val type = try {
                classLoader.loadClass(className)
            } catch (failure: Throwable) {
                throw PluginException("DEX_PLUGIN_CLASS_NOT_FOUND", "cannot load dex class $className for $pluginId")
            }
            if (!EtaDexPlugin::class.java.isAssignableFrom(type)) {
                throw PluginException("DEX_PLUGIN_TYPE_INVALID", "$className does not implement EtaDexPlugin")
            }
            val instance = try {
                type.getDeclaredConstructor().apply { isAccessible = true }.newInstance() as EtaDexPlugin
            } catch (failure: Throwable) {
                throw PluginException("DEX_PLUGIN_CONSTRUCTOR_FAILED", "cannot instantiate $className for $pluginId")
            }
            val context = object : EtaDexPluginContext {
                override val pluginId: String = this@DexPluginRuntime.pluginId
                override val pluginDataDir: File = root
                override fun log(message: String) {
                    this@DexPluginRuntime.logger("[dex:$pluginId] $message")
                }
            }
            instance.onLoad(context)
            delegate = instance
            loaded = true
        } catch (failure: Throwable) {
            runCatching { tempFile.delete() }
            delegate = null
            loaded = false
            throw failure
        }
    }

    @Synchronized
    fun invoke(toolName: String, argumentsJson: String): String {
        val plugin = delegate
            ?: throw PluginException("DEX_PLUGIN_NOT_LOADED", "dex plugin $pluginId is not loaded")
        return try {
            plugin.invoke(toolName, argumentsJson)
        } catch (failure: Throwable) {
            throw PluginException(
                "DEX_PLUGIN_TOOL_FAILED",
                "dex plugin $pluginId tool $toolName failed: ${failure.message ?: failure.javaClass.simpleName}",
            )
        }
    }

    @Synchronized
    override fun close() {
        val plugin = delegate
        delegate = null
        loaded = false
        if (plugin != null) {
            runCatching { plugin.onUnload() }
        }
    }
}