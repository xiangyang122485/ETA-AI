package io.github.mangi.eta.plugin

/**
 * 插件运行时。
 *
 * 每种运行时都是独立的一层：加载器、崩溃隔离方式和能力授予方式不同，
 * 不能因为「都是插件」就套同一个「在当前进程里随便执行」的假设。
 * [ready] 表示宿主已经具备该运行时的加载器；未就绪的运行时在启用时明确拒绝，而不是静默降级。
 */
enum class PluginRuntime(val ready: Boolean, val description: String) {
    /** 随宿主一起编译、同进程运行，只能来自可信来源。 */
    BUILTIN(true, "内置插件（随宿主编译）"),

    /** V8 隔离沙箱：唯一标准 JS 运行时，支持现代 ES、Intl 与可选 WebAssembly。 */
    V8(false, "JS 脚本（V8 沙箱）"),

    /** 独立进程，按 stdio/自定义协议通信；崩溃只结束子进程。 */
    PROCESS(false, "独立进程（MCP/自定义协议）"),

    /** WebView 界面插件：只负责界面，能力仍经宿主桥。 */
    WEB(false, "WebView 界面插件"),
}
