package io.github.mangi.eta.plugin.dex

import java.io.File

/**
 * 可信原生 DEX 插件契约。
 *
 * DEX 插件与宿主运行在同一进程、共享宿主已经获得的 Android 权限，因此只允许安装可信来源；
 * 能力声明用于安装前告知用户，但不能像 QuickJS 沙箱那样强制隔离原生代码。
 * 当前只开放模型工具处理器，插件拿不到 Activity、View 或宿主 Context。
 */
interface EtaDexPlugin {
    /** 宿主启用插件时调用；抛异常会触发插件崩溃保护并自动停用。 */
    fun onLoad(context: EtaDexPluginContext)

    /** 处理清单里声明的工具调用；argumentsJson 是模型给出的 JSON 参数。 */
    fun invoke(toolName: String, argumentsJson: String): String

    /** 宿主停用或重载插件时调用，用于释放插件自己的资源。 */
    fun onUnload() {}
}

/** DEX 插件可见的受限上下文；不暴露 Android Context 或宿主服务。 */
interface EtaDexPluginContext {
    val pluginId: String
    val pluginDataDir: File
    fun log(message: String)
}