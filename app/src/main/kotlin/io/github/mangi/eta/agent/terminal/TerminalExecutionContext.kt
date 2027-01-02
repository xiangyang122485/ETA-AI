package io.github.mangi.eta.agent.terminal

import android.content.Context
import java.io.File
import org.json.JSONObject
import io.github.mangi.eta.data.repository.LinuxEnvironmentSettingsRepository
import io.github.mangi.eta.agent.terminal.linux.AlpineEnvironmentPaths
import io.github.mangi.eta.agent.terminal.linux.LinuxEnvironmentPaths
import io.github.mangi.eta.agent.terminal.linux.LinuxPackageProfiles
import io.github.mangi.eta.agent.terminal.linux.SharedFolderMount
import io.github.mangi.eta.agent.terminal.linux.SharedFolderMounts
import io.github.mangi.eta.agent.terminal.linux.linuxAndroidBuildReady
import io.github.mangi.eta.agent.terminal.linux.linuxApkAnalysisReady
import io.github.mangi.eta.agent.terminal.linux.linuxPackageProfileReady

/** 同一次运行固定目录和 Linux 环境；Android 默认身份根据已确认的授权选择。 */
internal data class TerminalExecutionContext(
    val linuxEnvironment: TerminalEnvironment,
    val linuxRootfsPath: String?,
    val userWorkspacePath: String = TerminalRuntime.userWorkspacePath,
    val sharedMounts: List<SharedFolderMount> = emptyList(),
    val projectAndroidCwd: String? = null,
    val projectLinuxCwd: String? = null,
    /** 所有文件访问权限；null 表示按当前系统授权实时判断，只在换算 PRoot 共享存储路径时读取。 */
    val publicStorageGranted: Boolean? = null,
) {
    init {
        require(linuxEnvironment.isLinux)
    }

    val androidWorkspacePath: String
        get() = userWorkspacePath

    val linuxBackend: LinuxExecutionBackend
        get() = LinuxEnvironmentPaths.backendOf(linuxRootfsPath)

    val linuxIdentity: ExecutionIdentity
        get() = if (linuxBackend == LinuxExecutionBackend.PROOT) ExecutionIdentity.USER else ExecutionIdentity.ROOT

    val linuxWorkspacePath: String
        get() = TerminalRuntime.LINUX_WORKSPACE_PATH

    /** Linux 中能否看到宿主共享存储：chroot 始终挂载，PRoot 仅在授予所有文件访问权限后挂载。 */
    val sharedStorageVisible: Boolean
        get() = linuxBackend == LinuxExecutionBackend.CHROOT || (publicStorageGranted ?: TerminalRuntime.publicStorageGranted)

    val effectiveLinuxCwd: String
        get() = projectLinuxCwd?.takeIf { it.isNotBlank() } ?: linuxWorkspacePath

    val linuxHostWorkspacePath: String
        get() = workspaceOf(linuxIdentity)

    /** 某个身份默认的 Android 工作区；项目目录存在时由 [androidCwdFor] 覆盖。 */
    fun androidWorkspaceFor(identity: ExecutionIdentity): String = workspaceOf(identity)

    fun androidCwdFor(identity: ExecutionIdentity): String =
        projectAndroidCwd?.takeIf { it.isNotBlank() } ?: androidWorkspaceFor(identity)

    val linuxReady: Boolean
        get() = LinuxEnvironmentPaths.rootfsReady(linuxRootfsPath)

    /**
     * 某个身份在这台机器上实际落到的工作区。
     *
     * user 用本次运行带进来的目录（[userWorkspacePath] 可能被调用方指定成别的），adb 与 root 各有常量目录。
     */
    private fun workspaceOf(identity: ExecutionIdentity): String =
        if (identity == ExecutionIdentity.USER) userWorkspacePath else TerminalRuntime.workspace(identity)

    val linuxCommonToolsReady: Boolean
        get() = AlpineEnvironmentPaths.commonToolsReady(linuxRootfsPath)

    val linuxInstalledProfiles: List<String>
        get() {
            if (!linuxReady || linuxRootfsPath.isNullOrBlank()) return emptyList()
            val rootfs = File(linuxRootfsPath)
            return buildList {
                LinuxPackageProfiles.ALL.forEach { profile ->
                    if (linuxPackageProfileReady(rootfs, profile)) add(profile.id)
                }
                if (linuxApkAnalysisReady(rootfs)) add(APK_ANALYSIS_PROFILE_ID)
                if (linuxEnvironment == TerminalEnvironment.DEBIAN && linuxAndroidBuildReady(rootfs)) {
                    add(ANDROID_BUILD_PROFILE_ID)
                }
            }
        }

    /**
     * 省略 identity 时用哪个身份。
     *
     * Android 侧跟着"本机最高可用权限"走：root 已授权就是 root，其次 adb，都没有才退回 App 自己的 UID。
     */
    fun identityFor(environment: TerminalEnvironment): ExecutionIdentity =
        if (environment.isLinux) linuxIdentity else TerminalRuntime.privilegedIdentity()

    fun description(): String = buildString {
        val androidIdentity = identityFor(TerminalEnvironment.ANDROID)
        append("Commands and file tools in this run share the default execution context: environment=android, identity=")
        append(androidIdentity.wireName)
        append(", workspace=")
        append(JSONObject.quote(workspaceOf(androidIdentity)))
        append(". ")
        when (androidIdentity) {
            ExecutionIdentity.ROOT ->
                append("root is the highest execution identity available on this device (su granted): system settings, logs, " +
                    "system records, /data/local/tmp and app private directories are all reachable; if su fails at runtime the command falls back to adb when it is enabled. ")
            ExecutionIdentity.ADB, ExecutionIdentity.USER ->
                append("adb is the highest execution identity available on this device (the wireless-debugging adbd, measured uid=2000 shell): writing system settings, reading logs, " +
                    "reading system records and accessing /data/local/tmp all require it; when adb is off the default falls back to user (Eta's own UID), " +
                    "and privileged operations then fail directly with a reason. identity=user explicitly selects the normal identity; ")
        }
        // 换身份等于换机器：user 的目录在应用私有存储里，adb/root 看不见，所以工作区必须跟着身份换，不能含糊过去。
        append("the workspace follows the identity: identity=user uses ")
        append(JSONObject.quote(userWorkspacePath))
        if (androidIdentity != ExecutionIdentity.USER) {
            append(", identity=")
            append(androidIdentity.wireName)
            append(" uses ")
            append(JSONObject.quote(workspaceOf(androidIdentity)))
        } else {
            // 即便当前默认是 user，adb 打开后它看到的是另一个目录；不写出来模型会以为切到 adb 还能看见应用私有工作区。
            append(", identity=adb uses ")
            append(JSONObject.quote(TerminalRuntime.workspace(ExecutionIdentity.ADB)))
        }
        append(".")
        append("\n")
        append("environment=linux uses the selected ")
        append(linuxEnvironment.wireName)
        append(", backend=")
        append(linuxBackend.wireName)
        append(", identity=")
        append(linuxIdentity.wireName)
        append(", ready=")
        append(linuxReady)
        append(", common_tools=")
        append(linuxCommonToolsReady)
        append(", profiles=")
        append(linuxInstalledProfiles.ifEmpty { listOf("none") }.joinToString("/"))
        append(". Linux workspace ")
        append(JSONObject.quote(linuxWorkspacePath))
        append(" maps host directory ")
        append(JSONObject.quote(linuxHostWorkspacePath))
        append(" (the same physical folder via bind mount, live-synced both ways); ")
        if (linuxHostWorkspacePath == androidWorkspacePath) {
            append("it is the same directory as the default Android workspace, so changes on either side apply directly.")
        } else {
            append("it is a different directory from the default Android workspace; the Android side reaches the same folder through ")
            append(JSONObject.quote(linuxHostWorkspacePath))
            append(".")
        }
        if (sharedMounts.isEmpty()) {
            append("No extra shared folders are configured (/workspace/mounts is mounted only after mounts are configured); ")
        } else {
            append("Configured extra shared folders (Linux mount point <-> Android source directory, the same physical folder underneath, live-synced both ways): ")
            append(
                sharedMounts.joinToString(", ") { mount ->
                    "${JSONObject.quote("${SharedFolderMounts.LINUX_MOUNTS_ROOT}/${mount.name}")} <-> ${JSONObject.quote(mount.sourcePath)}"
                },
            )
            append("; ")
        }
        if (linuxBackend == LinuxExecutionBackend.CHROOT) {
            append("Under chroot the host \"/storage/emulated/0\" (and the symlink \"/sdcard\") and \"/data/local/tmp\" are mounted at the same paths in Linux by default.")
        } else {
            append("Under PRoot, once all-files access is granted, the host \"/storage/emulated/0\" is also mounted at the same path in Linux by default.")
        }
        append("Linux paths resolve in the Linux environment.")
    }

    companion object {
        private const val APK_ANALYSIS_PROFILE_ID = "apk_analysis"
        private const val ANDROID_BUILD_PROFILE_ID = "android_build"

        fun capture(context: Context): TerminalExecutionContext {
            val appContext = context.applicationContext
            val environment = LinuxEnvironmentSettingsRepository.current(appContext).terminalEnvironment
            return TerminalExecutionContext(
                linuxEnvironment = environment,
                linuxRootfsPath = LinuxEnvironmentPaths.rootfsDir(
                    appContext,
                    checkNotNull(environment.linuxDistribution),
                ).absolutePath,
                sharedMounts = SharedFolderMounts.current(),
            )
        }
    }
}
