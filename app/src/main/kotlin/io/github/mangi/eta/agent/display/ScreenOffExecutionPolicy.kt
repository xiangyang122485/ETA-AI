package io.github.mangi.eta.agent.display

/**
 * Root 息屏执行的准入判据。
 *
 * 息屏执行会关闭物理屏幕背光、同时让系统保持逻辑唤醒，只有 root 身份能可靠地做到；
 * ADB 模式和普通 User 模式（软件执行身份）一律不开放，避免把「开关开着但实际跑不动」做成假功能。
 */
internal object ScreenOffExecutionPolicy {

    fun rootModeAvailable(rootGranted: Boolean): Boolean = rootGranted

    fun shouldEnable(allowSetting: Boolean, rootGranted: Boolean): Boolean =
        allowSetting && rootGranted

    /**
     * 息屏后是否放行屏幕类工具。必须同时满足：用户开了开关、当前是 Root 身份、
     * 且负责保持逻辑唤醒 / 熄灭背光的 root 助手已经真正就绪。
     */
    fun allowsScreenTools(
        rootGranted: Boolean,
        allowSetting: Boolean,
        helperActive: Boolean,
    ): Boolean = shouldEnable(allowSetting, rootGranted) && helperActive
}