package io.github.mangi.eta.plugin

/**
 * 插件生命周期。
 *
 * 宿主保证 enable 只调用一次且成功后才会调用 disable；
 * 回调抛出的任何异常都由宿主捕获并归因到本插件，不会让整个进程或其它插件陪葬。
 * 插件不得在构造函数里做注册或副作用——构造函数异常无法归因到已注册条目之后的行为。
 */
interface EtaPlugin {
    fun enable(context: PluginContext) {}

    fun disable(context: PluginContext) {}
}
