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

    /** QuickJS 解释器沙箱：脚本不能直接触达 Android API，只能经宿主桥。 */
    JS(false, "JS 脚本（QuickJS 沙箱）"),

    /** 独立进程，按 stdio/自定义协议通信；崩溃只结束子进程。 */
    PROCESS(false, "独立进程（MCP/自定义协议）"),

    /** 原生 dex 类加载，只读加载且仅限可信来源；不做动态 App 化。 */
    DEX(false, "原生 dex（只读加载，仅信任来源）"),

    /** WebView 界面插件：只负责界面，能力仍经宿主桥。 */
    WEB(false, "WebView 界面插件"),
}
