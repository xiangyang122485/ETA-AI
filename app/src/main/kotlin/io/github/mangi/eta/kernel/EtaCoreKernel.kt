package io.github.mangi.eta.kernel

/**
 * 主内核的根服务作用域与事件总线。
 *
 * 目前先承接稳定的内核原语；后续模型、工具、Skills、设置等宿主服务会逐步注册到这里，
 * 动态插件通过受控 RPC 读取，不再各自持有静态入口。
 */
object EtaCoreKernel {
    val services: EtaServiceContainer = EtaServiceContainer("eta-core")
    val events: EtaEventBus = EtaEventBus()

    /** Agent 运行期中间件链；按 owner 注册、撤销，宿主运行时只读调用。 */
    val middleware: EtaMiddlewareChain = EtaMiddlewareChain()

    /** 可选辅内核注册表；主内核默认不依赖任何辅内核。 */
    val sidecars: EtaSidecarRegistry = EtaSidecarRegistry()
}