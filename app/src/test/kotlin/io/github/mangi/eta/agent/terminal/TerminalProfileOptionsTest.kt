package io.github.mangi.eta.agent.terminal

import io.github.mangi.eta.plugin.ExecutionEnvironmentContribution
import io.github.mangi.eta.plugin.ExecutionEnvironmentIds
import io.github.mangi.eta.plugin.TerminalProfileBinding
import io.github.mangi.eta.plugin.TerminalProfileContribution
import io.github.mangi.eta.plugin.TerminalProfileKind
import io.github.mangi.eta.plugin.TerminalRootfsBackend
import io.github.mangi.eta.plugin.TerminalWorkingDirectoryPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalProfileOptionsTest {
    @Test
    fun activeProfilesSupplyOptionsForTheCurrentLinuxSelection() {
        val options = terminalEnvironmentOptions(
            profiles = listOf(androidProfile(), linuxProfile("alpine"), linuxProfile("debian")),
            linuxEnvironment = TerminalEnvironment.ALPINE,
            selectedEnvironment = TerminalEnvironment.ALPINE,
            selectedProfileId = "alpine",
            supportsConsole = false,
        )

        assertEquals(
            listOf(TerminalEnvironment.ANDROID, TerminalEnvironment.ALPINE, TerminalEnvironment.DEBIAN),
            options.map { it.environment },
        )
        assertTrue(options.all { it.available })
    }

    @Test
    fun disabledSelectedProfileRemainsVisibleButUnavailable() {
        val options = terminalEnvironmentOptions(
            profiles = listOf(androidProfile()),
            linuxEnvironment = TerminalEnvironment.DEBIAN,
            selectedEnvironment = TerminalEnvironment.DEBIAN,
            selectedProfileId = "debian",
            supportsConsole = true,
        )

        assertEquals(
            listOf(TerminalEnvironment.ANDROID, TerminalEnvironment.DEBIAN),
            options.map { it.environment },
        )
        assertTrue(options.first().available)
        assertFalse(options.last().available)
        assertEquals("Debian", options.last().label)
    }

    @Test
    fun builtInAndroidDefaultIsAvailableOnlyWhenNoAndroidProviderExists() {
        val withoutAndroidProvider = terminalEnvironmentOptions(
            profiles = listOf(linuxProfile("alpine")),
            linuxEnvironment = TerminalEnvironment.ALPINE,
            selectedEnvironment = TerminalEnvironment.ANDROID,
            selectedProfileId = TerminalEnvironment.ANDROID.wireName,
            supportsConsole = false,
        )
        assertTrue(withoutAndroidProvider.single { it.profileId == "android" }.available)

        val unsupportedAndroidProvider = terminalEnvironmentOptions(
            profiles = listOf(binding(androidProfile().profile.copy(supportsBlockTerminal = false)), linuxProfile("alpine")),
            linuxEnvironment = TerminalEnvironment.ALPINE,
            selectedEnvironment = TerminalEnvironment.ANDROID,
            selectedProfileId = TerminalEnvironment.ANDROID.wireName,
            supportsConsole = false,
        )
        assertFalse(unsupportedAndroidProvider.single { it.profileId == "android" }.available)
    }

    @Test
    fun profilesWithTheSameRuntimeSemanticsKeepTheirStableIds() {
        val original = linuxProfile("alpine", supportsConsole = true).profile
        val profiles = listOf(
            androidProfile(),
            binding(original.copy(id = "alpine-console", label = "Alpine Console")),
            binding(original.copy(id = "alpine-custom", label = "Custom Alpine")),
        )

        val options = terminalEnvironmentOptions(
            profiles = profiles,
            linuxEnvironment = TerminalEnvironment.ALPINE,
            selectedEnvironment = TerminalEnvironment.ALPINE,
            selectedProfileId = "alpine-custom",
            supportsConsole = true,
        )

        assertEquals(listOf("android", "alpine-console", "alpine-custom"), options.map { it.profileId })
        assertEquals("alpine-custom", options.last().profileId)
        assertTrue(options.all { it.available })
    }

    @Test
    fun customLinuxProfilesAreNotMappedToBuiltInDistributions() {
        val options = terminalEnvironmentOptions(
            profiles = listOf(androidProfile(), customLinuxProfile("arch", TerminalRootfsBackend.PROOT)),
            linuxEnvironment = TerminalEnvironment.DEBIAN,
            selectedEnvironment = TerminalEnvironment.CUSTOM_LINUX,
            selectedProfileId = "arch",
            supportsConsole = false,
        )

        assertEquals(
            listOf(TerminalEnvironment.ANDROID, TerminalEnvironment.CUSTOM_LINUX, TerminalEnvironment.DEBIAN),
            options.map { it.environment },
        )
        val custom = options.first { it.profileId == "arch" }
        assertEquals(TerminalEnvironment.CUSTOM_LINUX, custom.environment)
        assertTrue(custom.available)
    }

    @Test
    fun unreadyCustomLinuxProfileRemainsVisibleButUnavailable() {
        val options = terminalEnvironmentOptions(
            profiles = listOf(androidProfile(), customLinuxProfile("arch", TerminalRootfsBackend.CHROOT)),
            linuxEnvironment = TerminalEnvironment.DEBIAN,
            selectedEnvironment = TerminalEnvironment.CUSTOM_LINUX,
            selectedProfileId = "arch",
            supportsConsole = true,
            profileAvailable = { it.profile.id != "arch" },
        )

        val custom = options.single { it.profileId == "arch" }
        assertEquals(TerminalEnvironment.CUSTOM_LINUX, custom.environment)
        assertFalse(custom.available)
    }

    @Test
    fun unknownRuntimeSemanticsAreNotMappedToAndroid() {
        val options = terminalEnvironmentOptions(
            profiles = listOf(
                binding(androidProfile().profile.copy(id = "custom", executionEnvironmentId = "custom", label = "Custom")),
                androidProfile(),
            ),
            linuxEnvironment = TerminalEnvironment.ALPINE,
            selectedEnvironment = TerminalEnvironment.ANDROID,
            selectedProfileId = "android",
            supportsConsole = false,
        )

        assertEquals(listOf(TerminalEnvironment.ANDROID, TerminalEnvironment.ALPINE), options.map { it.environment })
        assertEquals(1, options.count { it.environment == TerminalEnvironment.ANDROID })
    }

    @Test
    fun profilesUnsupportedByTheTerminalModeAreUnavailable() {
        val options = terminalEnvironmentOptions(
            profiles = listOf(
                binding(androidProfile().profile.copy(supportsConsole = false)),
                linuxProfile("alpine", supportsConsole = true),
            ),
            linuxEnvironment = TerminalEnvironment.ALPINE,
            selectedEnvironment = TerminalEnvironment.ALPINE,
            selectedProfileId = "alpine",
            supportsConsole = true,
        )

        assertFalse(options.first { it.environment == TerminalEnvironment.ANDROID }.available)
        assertTrue(options.first { it.profileId == "alpine" }.available)
    }

    private fun androidProfile() = binding(
        TerminalProfileContribution(
            id = "android",
            label = "Android native",
            executionEnvironmentId = ExecutionEnvironmentIds.ANDROID,
            kind = TerminalProfileKind.ANDROID_NATIVE,
            workingDirectoryPolicy = TerminalWorkingDirectoryPolicy.ANDROID_IDENTITY_WORKSPACE,
        ),
    )

    private fun linuxProfile(distribution: String, supportsConsole: Boolean = false) = binding(
        TerminalProfileContribution(
            id = distribution,
            label = distribution.replaceFirstChar(Char::uppercase),
            executionEnvironmentId = ExecutionEnvironmentIds.LINUX,
            kind = TerminalProfileKind.LINUX_ROOTFS,
            rootfsKey = distribution,
            workingDirectoryPolicy = TerminalWorkingDirectoryPolicy.LINUX_WORKSPACE,
            supportsConsole = supportsConsole,
        ),
    )

    private fun customLinuxProfile(profileId: String, backend: TerminalRootfsBackend) = binding(
        TerminalProfileContribution(
            id = profileId,
            label = profileId.replaceFirstChar(Char::uppercase),
            executionEnvironmentId = "environment.$profileId",
            kind = TerminalProfileKind.LINUX_ROOTFS,
            rootfsKey = profileId,
            rootfsBackend = backend,
            workingDirectoryPolicy = TerminalWorkingDirectoryPolicy.LINUX_WORKSPACE,
        ),
    )

    private fun binding(profile: TerminalProfileContribution): TerminalProfileBinding {
        val environment = ExecutionEnvironmentContribution(
            id = profile.executionEnvironmentId,
            label = profile.label,
            shellPayload = { "" },
            terminalProfiles = listOf(profile),
        )
        return TerminalProfileBinding("plugin.${profile.id}", environment, profile)
    }
}
