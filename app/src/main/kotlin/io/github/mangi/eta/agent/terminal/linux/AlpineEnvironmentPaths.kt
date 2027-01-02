package io.github.mangi.eta.agent.terminal.linux

import android.content.Context
import java.io.File
import io.github.mangi.eta.agent.terminal.LinuxDistribution

/** Eta 管理的 Linux 工具环境路径；内部历史包名不参与对外展示。 */
internal object AlpineEnvironmentPaths {
    const val READY_MARKER = LinuxEnvironmentPaths.READY_MARKER
    const val ANDROID_BUILD_MARKER = ".eta-android-build-ready"
    const val ANDROID_BUILD_REVISION = 1
    const val MAGPIE_MARKER = ".eta-magpie-ready"
    const val MAGPIE_REVISION = 1
    const val COMMON_TOOLS_MARKER = ".eta-common-tools-ready"
    const val APK_ANALYSIS_MARKER = ".eta-apk-analysis-ready"
    const val PYTHON_TOOLS_MARKER = ".eta-python-tools-ready"
    const val NODE_TOOLS_MARKER = ".eta-node-tools-ready"
    const val SSH_TOOLS_MARKER = ".eta-ssh-tools-ready"
    const val KIMI_TOOLS_MARKER = ".eta-kimi-tools-ready"
    const val TOOLCHAIN_TOOLS_MARKER = ".eta-toolchain-ready"
    const val WINDOWS_CROSS_MARKER = ".eta-windows-cross-ready"
    const val LINUX_X86_CROSS_MARKER = ".eta-linux-x86-cross-ready"
    const val UI_PREVIEW_MARKER = ".eta-ui-preview-ready"
    const val UI_GTK_MARKER = ".eta-ui-gtk-ready"
    const val UI_QT_MARKER = ".eta-ui-qt-ready"
    const val WEB_UI_MARKER = ".eta-web-ui-ready"
    const val TOOLSET_REVISION = 1
    // revision 2：APK 分析档补入 arm64 aapt2 与 android-37 平台资源，支持回编译。
    const val APK_ANALYSIS_REVISION = 2
    const val PYTHON_TOOLS_REVISION = 1
    // revision 2：Debian 规格补装 libatomic1，已就绪环境需重走安装补齐依赖。
    const val NODE_TOOLS_REVISION = 2
    const val SSH_TOOLS_REVISION = 1
    const val KIMI_TOOLS_REVISION = 1
    const val TOOLCHAIN_TOOLS_REVISION = 1
    const val WINDOWS_CROSS_REVISION = 1
    const val LINUX_X86_CROSS_REVISION = 1
    const val UI_PREVIEW_REVISION = 1
    const val UI_GTK_REVISION = 1
    const val UI_QT_REVISION = 1
    const val WEB_UI_REVISION = 1

    fun environmentDir(context: Context): File =
        LinuxEnvironmentPaths.environmentDir(context, LinuxDistribution.ALPINE)

    fun rootfsDir(context: Context): File =
        LinuxEnvironmentPaths.rootfsDir(context, LinuxDistribution.ALPINE)

    fun artifactDir(context: Context): File =
        File(context.cacheDir, "linux-installer/artifacts")

    fun profileStagingDir(context: Context, profile: String): File =
        File(context.cacheDir, "linux-installer/profiles/$profile.installing")

    fun rootfsReady(rootfsPath: String?): Boolean {
        return LinuxEnvironmentPaths.rootfsReady(rootfsPath)
    }

    fun commonToolsReady(rootfsPath: String?): Boolean {
        if (!rootfsReady(rootfsPath)) return false
        val marker = File(rootfsPath, COMMON_TOOLS_MARKER)
        if (!marker.isFile) return false
        return runCatching {
            marker.useLines { lines ->
                lines.any { line -> line.trim() == "toolset=$TOOLSET_REVISION" }
            }
        }.getOrDefault(false)
    }

}
