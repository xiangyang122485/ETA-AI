package io.github.mangi.eta.agent.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TerminalRootfsPathTest {
    @Test
    fun explicitProfileDoesNotFallBackWhenItsProviderHasNoPath() {
        val path = resolveTerminalRootfsPath(
            environment = TerminalEnvironment.CUSTOM_LINUX,
            profileId = "arch",
            provider = { _, _ -> null },
            legacyPath = "/legacy/rootfs",
        )

        assertNull(path)
    }

    @Test
    fun explicitProfileDoesNotFallBackWhenProviderIsMissing() {
        val path = resolveTerminalRootfsPath(
            environment = TerminalEnvironment.CUSTOM_LINUX,
            profileId = "arch",
            provider = null,
            legacyPath = "/legacy/rootfs",
        )

        assertNull(path)
    }

    @Test
    fun explicitProfileUsesItsProviderPath() {
        val path = resolveTerminalRootfsPath(
            environment = TerminalEnvironment.CUSTOM_LINUX,
            profileId = "arch",
            provider = { _, profileId -> "/profiles/$profileId/rootfs" },
            legacyPath = "/legacy/rootfs",
        )

        assertEquals("/profiles/arch/rootfs", path)
    }

    @Test
    fun missingProfileKeepsLegacyRootfsFallback() {
        val path = resolveTerminalRootfsPath(
            environment = TerminalEnvironment.DEBIAN,
            profileId = null,
            provider = { _, _ -> null },
            legacyPath = "/legacy/rootfs",
        )

        assertEquals("/legacy/rootfs", path)
    }
}
