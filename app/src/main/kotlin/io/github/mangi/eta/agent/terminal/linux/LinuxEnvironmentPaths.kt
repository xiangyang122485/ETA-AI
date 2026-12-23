package io.github.mangi.eta.agent.terminal.linux

import android.content.Context
import io.github.mangi.eta.data.repository.LinuxEnvironmentSettingsRepository
import java.io.File
import io.github.mangi.eta.agent.terminal.LinuxDistribution
import io.github.mangi.eta.agent.terminal.LinuxExecutionBackend
import io.github.mangi.eta.agent.terminal.TerminalPrivateStorage
import io.github.mangi.eta.agent.terminal.TerminalEnvironment
import io.github.mangi.eta.agent.terminal.resolveTerminalProfile
import io.github.mangi.eta.agent.terminal.rootfsBackendOrNull
import io.github.mangi.eta.plugin.EtaKernel
import io.github.mangi.eta.plugin.TerminalProfileBinding

/** 两个 Linux rootfs 共用的磁盘布局和就绪判定。 */
internal object LinuxEnvironmentPaths {
    const val READY_MARKER = ".eta-environment-ready"

    /** 与 Debian 默认 root PATH 一致并补上 /usr/games：cowsay 等工具由 dpkg 装在该目录。 */
    const val GUEST_PATH = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:/usr/games:/usr/local/games"

    fun environmentDir(context: Context, distribution: LinuxDistribution): File =
        environmentDir(context, distribution, LinuxEnvironmentSettingsRepository.backend(context, distribution))

    fun environmentDir(context: Context, distribution: LinuxDistribution, backend: LinuxExecutionBackend): File =
        if (backend == LinuxExecutionBackend.CHROOT) {
            File(context.filesDir, "terminal/${distribution.wireName}")
        } else {
            TerminalPrivateStorage.prootEnvironment(context.filesDir, distribution)
        }

    fun rootfsDir(context: Context, distribution: LinuxDistribution): File =
        File(environmentDir(context, distribution), "rootfs")

    fun rootfsDir(context: Context, distribution: LinuxDistribution, backend: LinuxExecutionBackend): File =
        File(environmentDir(context, distribution, backend), "rootfs")

    fun rootfsDir(context: Context, binding: TerminalProfileBinding): File? {
        val profile = binding.profile
        if (profile.rootfsBackend == null) {
            val distribution = LinuxDistribution.entries.firstOrNull { it.wireName == profile.rootfsKey }
                ?: return null
            if (binding.executionEnvironment.id != "linux") return null
            return rootfsDir(context, distribution)
        }
        val backend = binding.rootfsBackendOrNull() ?: return null
        return TerminalPrivateStorage.pluginRootfs(context.filesDir, binding.ownerId, profile.id, backend)
    }

    fun rootfsDir(context: Context, profileId: String): File? {
        val profile = resolveTerminalProfile(profileId) ?: return null
        return rootfsDir(context, profile.binding)
    }

    fun rootfsDir(context: Context, environment: TerminalEnvironment, profileId: String?): File? {
        if (profileId == null) {
            return environment.linuxDistribution?.let { rootfsDir(context, it) }
        }
        val profile = resolveTerminalProfile(profileId) ?: return null
        if (profile.environment != environment) return null
        return rootfsDir(context, profile.binding)
    }

    fun legacyRootfsDir(context: Context, distribution: LinuxDistribution): File =
        rootfsDir(context, distribution, LinuxExecutionBackend.CHROOT)

    fun backendOf(rootfsPath: String?): LinuxExecutionBackend =
        if (TerminalPrivateStorage.isProotPath(rootfsPath)) LinuxExecutionBackend.PROOT else LinuxExecutionBackend.CHROOT

    fun rootfsReady(context: Context, binding: TerminalProfileBinding): Boolean =
        rootfsDir(context, binding)?.let { rootfsReady(it.absolutePath) } == true

    fun rootfsReady(rootfsPath: String?): Boolean {
        if (rootfsPath.isNullOrBlank()) return false
        return File(rootfsPath, READY_MARKER).isFile
    }
}
