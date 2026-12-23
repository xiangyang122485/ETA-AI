package io.github.mangi.eta.agent.terminal

import io.github.mangi.eta.plugin.ExecutionEnvironmentContribution
import io.github.mangi.eta.plugin.ExecutionEnvironmentIds
import io.github.mangi.eta.plugin.MemoryPluginStateStore
import io.github.mangi.eta.plugin.TerminalProfileBinding
import io.github.mangi.eta.plugin.TerminalProfileContribution
import io.github.mangi.eta.plugin.TerminalProfileKind
import io.github.mangi.eta.plugin.TerminalRootfsBackend
import io.github.mangi.eta.plugin.TerminalWorkingDirectoryPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalProfileExecutionContractTest {
    @Test
    fun explicitProfileNeverFallsBackToLegacyRootfs() {
        var requestedProfileId: String? = null
        val legacyPath = "/data/legacy/rootfs"

        val missingProviderPath = resolveTerminalRootfsPath(
            TerminalEnvironment.CUSTOM_LINUX,
            "custom.profile",
            { _, profileId -> requestedProfileId = profileId; null },
            legacyPath,
        )
        assertNull(missingProviderPath)
        assertEquals("custom.profile", requestedProfileId)

        val missingProvider = resolveTerminalRootfsPath(
            TerminalEnvironment.CUSTOM_LINUX,
            "custom.profile",
            null,
            legacyPath,
        )
        assertNull(missingProvider)
        assertEquals(
            legacyPath,
            resolveTerminalRootfsPath(TerminalEnvironment.CUSTOM_LINUX, null, null, legacyPath),
        )
    }

    @Test
    fun backendPreflightMatchesTheSelectedRootfsBackend() {
        val prootProfile = resolvedProfile(TerminalRootfsBackend.PROOT)
        val chrootProfile = resolvedProfile(TerminalRootfsBackend.CHROOT)
        val prootPath = "/data/terminal-user/proot/plugin/custom.profile/rootfs"
        val chrootPath = "/data/terminal/plugin/custom.profile/rootfs"

        assertTrue(prootProfile.matchesRootfsBackend(prootPath))
        assertFalse(prootProfile.matchesRootfsBackend(chrootPath))
        assertTrue(chrootProfile.matchesRootfsBackend(chrootPath))
        assertFalse(chrootProfile.matchesRootfsBackend(prootPath))

    }

    @Test
    fun revokeInvalidatesCapturedOwnerAndProfileGenerations() {
        val store = MemoryPluginStateStore()
        val ownerId = "plugin.owner"
        store.beginActivation(ownerId, resumePersistedProfileLease = false)
        store.completeActivation(ownerId)
        val captured = binding(
            ownerId = ownerId,
            activationGeneration = store.activationGeneration(ownerId),
            profileGeneration = store.profileGeneration(ownerId),
        )

        store.revokeActivation(ownerId, disablePreference = true)
        val revoked = binding(
            ownerId = ownerId,
            activationGeneration = store.activationGeneration(ownerId),
            profileGeneration = store.profileGeneration(ownerId),
        )

        assertNotEquals(captured.ownerId, "plugin.other")
        assertNotEquals(captured.activationGeneration, revoked.activationGeneration)
        assertNotEquals(captured.profileGeneration, revoked.profileGeneration)
        assertFalse(captured.activationGeneration == revoked.activationGeneration &&
            captured.profileGeneration == revoked.profileGeneration &&
            captured.ownerId == revoked.ownerId)
        assertTrue(revoked.activationGeneration > captured.activationGeneration)
        assertTrue(revoked.profileGeneration > captured.profileGeneration)
    }

    private fun resolvedProfile(backend: TerminalRootfsBackend): ResolvedTerminalProfile {
        val profile = binding(backend = backend)
        return ResolvedTerminalProfile(profile, TerminalEnvironment.CUSTOM_LINUX)
    }

    private fun binding(
        backend: TerminalRootfsBackend = TerminalRootfsBackend.PROOT,
        ownerId: String = "plugin.custom",
        activationGeneration: Long = 1L,
        profileGeneration: Long = 1L,
    ): TerminalProfileBinding {
        val profile = TerminalProfileContribution(
            id = "custom.profile",
            label = "Custom Linux",
            executionEnvironmentId = "environment.custom",
            kind = TerminalProfileKind.LINUX_ROOTFS,
            rootfsKey = "custom.profile",
            rootfsBackend = backend,
            workingDirectoryPolicy = TerminalWorkingDirectoryPolicy.LINUX_WORKSPACE,
        )
        val environment = ExecutionEnvironmentContribution(
            id = profile.executionEnvironmentId,
            label = profile.label,
            shellPayload = { "" },
            terminalProfiles = listOf(profile),
        )
        return TerminalProfileBinding(
            ownerId = ownerId,
            executionEnvironment = environment,
            profile = profile,
            activationGeneration = activationGeneration,
            profileGeneration = profileGeneration,
        )
    }
}
