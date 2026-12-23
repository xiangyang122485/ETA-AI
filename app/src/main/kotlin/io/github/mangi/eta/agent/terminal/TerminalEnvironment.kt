package io.github.mangi.eta.agent.terminal

import io.github.mangi.eta.plugin.EtaKernel
import io.github.mangi.eta.plugin.ExecutionEnvironmentIds
import io.github.mangi.eta.plugin.TerminalProfileBinding
import io.github.mangi.eta.plugin.TerminalProfileContribution
import io.github.mangi.eta.plugin.TerminalProfileKind
import io.github.mangi.eta.plugin.TerminalRootfsBackend
import io.github.mangi.eta.plugin.TerminalWorkingDirectoryPolicy
import io.github.mangi.eta.agent.terminal.linux.LinuxEnvironmentPaths

internal const val SELECTED_LINUX_WIRE_NAME = "linux"

/** 内置发行版保留独立设置；插件提供的其它 rootfs 使用 CUSTOM_LINUX。 */
internal enum class LinuxDistribution(val wireName: String) {
    ALPINE("alpine"),
    DEBIAN("debian"),
}

internal enum class TerminalEnvironment(
    val wireName: String,
    val linuxDistribution: LinuxDistribution? = null,
) {
    ANDROID("android"),
    ALPINE("alpine", LinuxDistribution.ALPINE),
    DEBIAN("debian", LinuxDistribution.DEBIAN),
    CUSTOM_LINUX("custom_linux"),
}

internal val TerminalEnvironment.isLinux: Boolean
    get() = this != TerminalEnvironment.ANDROID

internal fun resolveTerminalRootfsPath(
    environment: TerminalEnvironment,
    profileId: String?,
    provider: ((TerminalEnvironment, String?) -> String?)?,
    legacyPath: String?,
): String? = if (profileId == null) {
    provider?.invoke(environment, null) ?: legacyPath
} else {
    provider?.invoke(environment, profileId)
}

internal val LinuxDistribution.terminalEnvironment: TerminalEnvironment
    get() = when (this) {
        LinuxDistribution.ALPINE -> TerminalEnvironment.ALPINE
        LinuxDistribution.DEBIAN -> TerminalEnvironment.DEBIAN
    }

internal data class TerminalEnvironmentOption(
    val profileId: String,
    val environment: TerminalEnvironment,
    val label: String,
    val available: Boolean,
)

internal data class ResolvedTerminalProfile(
    val binding: TerminalProfileBinding,
    val environment: TerminalEnvironment,
) {
    val profileId: String get() = binding.profile.id
    val executionEnvironmentId: String get() = binding.executionEnvironment.id
    val ownerId: String get() = binding.ownerId
    val profile: TerminalProfileContribution get() = binding.profile
}

internal data class TerminalProfileSelection(
    val environment: TerminalEnvironment,
    val profile: ResolvedTerminalProfile?,
) {
    val profileId: String? get() = profile?.profileId
}

internal fun TerminalProfileBinding.terminalEnvironmentOrNull(): TerminalEnvironment? {
    val profile = profile
    return when {
        profile.kind == TerminalProfileKind.ANDROID_NATIVE &&
            executionEnvironment.id == ExecutionEnvironmentIds.ANDROID &&
            profile.rootfsKey == null &&
            profile.workingDirectoryPolicy == TerminalWorkingDirectoryPolicy.ANDROID_IDENTITY_WORKSPACE -> TerminalEnvironment.ANDROID
        profile.kind == TerminalProfileKind.LINUX_ROOTFS &&
            profile.workingDirectoryPolicy == TerminalWorkingDirectoryPolicy.LINUX_WORKSPACE -> when {
                profile.rootfsBackend != null -> TerminalEnvironment.CUSTOM_LINUX
                executionEnvironment.id == ExecutionEnvironmentIds.LINUX && profile.rootfsKey == LinuxDistribution.ALPINE.wireName -> TerminalEnvironment.ALPINE
                executionEnvironment.id == ExecutionEnvironmentIds.LINUX && profile.rootfsKey == LinuxDistribution.DEBIAN.wireName -> TerminalEnvironment.DEBIAN
                else -> null
            }
        else -> null
    }
}

internal fun TerminalProfileContribution.terminalEnvironmentOrNull(): TerminalEnvironment? =
    EtaKernel.terminalProfileBinding(id)?.terminalEnvironmentOrNull()

internal fun resolveTerminalProfile(profileId: String): ResolvedTerminalProfile? {
    val binding = EtaKernel.terminalProfileBinding(profileId) ?: return null
    val environment = binding.terminalEnvironmentOrNull() ?: return null
    return ResolvedTerminalProfile(binding, environment)
}

internal fun terminalProfileIsActive(
    profileId: String?,
    environment: TerminalEnvironment,
    supportsConsole: Boolean,
    expectedOwnerId: String? = null,
    expectedGeneration: Long? = null,
    expectedActivationGeneration: Long? = null,
): Boolean {
    if (profileId == null) return true
    val resolved = resolveTerminalProfile(profileId) ?: return false
    return resolved.environment == environment &&
        (expectedOwnerId == null || resolved.ownerId == expectedOwnerId) &&
        (expectedGeneration == null || resolved.binding.profileGeneration == expectedGeneration) &&
        (expectedActivationGeneration == null || resolved.binding.activationGeneration == expectedActivationGeneration) &&
        (if (supportsConsole) resolved.profile.supportsConsole else resolved.profile.supportsBlockTerminal)
}

internal fun terminalProfileIdFor(
    environment: TerminalEnvironment,
    supportsConsole: Boolean = false,
): String = EtaKernel.terminalProfileBindings().firstNotNullOfOrNull { binding ->
    binding.profile.id.takeIf {
        binding.terminalEnvironmentOrNull() == environment &&
            (if (supportsConsole) binding.profile.supportsConsole else binding.profile.supportsBlockTerminal)
    }
} ?: environment.wireName

internal fun terminalEnvironmentOptions(
    profiles: List<TerminalProfileBinding>,
    linuxEnvironment: TerminalEnvironment,
    selectedEnvironment: TerminalEnvironment,
    selectedProfileId: String,
    supportsConsole: Boolean,
    profileAvailable: (TerminalProfileBinding) -> Boolean = { true },
): List<TerminalEnvironmentOption> {
    val available = profiles.mapNotNull { binding ->
        val profile = binding.profile
        if (supportsConsole && !profile.supportsConsole) return@mapNotNull null
        if (!supportsConsole && !profile.supportsBlockTerminal) return@mapNotNull null
        val environment = binding.terminalEnvironmentOrNull() ?: return@mapNotNull null
        TerminalEnvironmentOption(
            profileId = profile.id,
            environment = environment,
            label = profile.label,
            available = profileAvailable(binding),
        )
    }
    val availableIds = available.filter { it.available }.mapTo(mutableSetOf()) { it.profileId }
    return buildList {
        addAll(available)
        listOf(TerminalEnvironment.ANDROID, linuxEnvironment, selectedEnvironment)
            .distinct()
            .filterNot { environment -> available.any { it.environment == environment } }
            .forEach { environment ->
                add(
                    TerminalEnvironmentOption(
                        environment.wireName,
                        environment,
                        environmentLabel(environment),
                        available = environment == TerminalEnvironment.ANDROID &&
                            profiles.none { it.terminalEnvironmentOrNull() == environment },
                    ),
                )
            }
        if (selectedProfileId !in availableIds && none { it.profileId == selectedProfileId }) {
            add(TerminalEnvironmentOption(selectedProfileId, selectedEnvironment, selectedProfileId, false))
        }
    }
}

internal fun ResolvedTerminalProfile.matchesRootfsBackend(rootfsPath: String?): Boolean {
    val expectedBackend = binding.rootfsBackendOrNull() ?: return true
    return rootfsPath != null && expectedBackend == LinuxEnvironmentPaths.backendOf(rootfsPath)
}

internal fun TerminalProfileBinding.rootfsBackendOrNull(): LinuxExecutionBackend? = when {
    profile.kind != TerminalProfileKind.LINUX_ROOTFS -> null
    profile.rootfsBackend == TerminalRootfsBackend.CHROOT -> LinuxExecutionBackend.CHROOT
    profile.rootfsBackend == TerminalRootfsBackend.PROOT -> LinuxExecutionBackend.PROOT
    else -> null
}

private fun environmentLabel(environment: TerminalEnvironment): String = when (environment) {
    TerminalEnvironment.ANDROID -> "Android"
    TerminalEnvironment.ALPINE -> "Alpine"
    TerminalEnvironment.DEBIAN -> "Debian"
    TerminalEnvironment.CUSTOM_LINUX -> "Linux"
}
