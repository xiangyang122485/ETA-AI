package io.github.mangi.eta.plugin

import org.junit.Assert.assertEquals
import org.junit.Test

class PluginRuntimeRequirementsTest {
    private val host = PluginRuntimeAvailability("python", "3.12.1", "python")

    @Test
    fun evaluatesHostAndBundledSourcesSeparately() {
        val requirements = listOf(
            PluginRuntimeRequirement("python", ">=3.11", source = "host"),
            PluginRuntimeRequirement("node", source = "bundled", bundlePath = "runtime/node"),
        )
        val result = PluginRuntimeRequirements.evaluate(
            requirements,
            PluginRuntimeResolutionContext(
                platform = "android",
                architecture = "arm64-v8a",
                available = listOf(host),
                bundled = listOf(PluginRuntimeAvailability("node", "20.1.0", "node")),
            ),
        )
        assertEquals(listOf(PluginRuntimeRequirementState.SATISFIED, PluginRuntimeRequirementState.SATISFIED), result.map { it.state })
    }

    @Test
    fun etaRuntimeUsesGuestPlatformInsteadOfAndroidHostPlatform() {
        val requirements = listOf(
            PluginRuntimeRequirement("node", ">=24", source = "eta_runtime", platform = "linux", architecture = "aarch64"),
            PluginRuntimeRequirement("node", source = "eta_runtime", platform = "android"),
        )
        val results = PluginRuntimeRequirements.evaluate(
            requirements,
            PluginRuntimeResolutionContext(
                platform = "android",
                architecture = "arm64-v8a",
                available = emptyList(),
                etaRuntimes = listOf(PluginRuntimeAvailability("node", "24.22.2", "node", "linux", "aarch64")),
            ),
        )
        assertEquals(
            listOf(PluginRuntimeRequirementState.SATISFIED, PluginRuntimeRequirementState.PLATFORM_MISMATCH),
            results.map { it.state },
        )
    }

    @Test
    fun etaRuntimeRequirementUsesOnlyItsDeclaredTerminalProfile() {
        val requirement = PluginRuntimeRequirement(
            "node",
            ">=24",
            source = "eta_runtime",
            terminalProfileId = "ubuntu-arm64",
        )
        val context = PluginRuntimeResolutionContext(
            "android",
            "arm64-v8a",
            emptyList(),
            etaRuntimes = listOf(PluginRuntimeAvailability("node", "24.22.2", "node", "linux", "aarch64")),
            etaRuntimesByProfile = mapOf("ubuntu-arm64" to emptyList()),
        )
        assertEquals(
            PluginRuntimeRequirementState.MISSING,
            PluginRuntimeRequirements.evaluate(listOf(requirement), context).single().state,
        )
    }

    @Test
    fun selectsRequestedCommandWithinRuntimeFamily() {
        val results = PluginRuntimeRequirements.evaluate(
            listOf(
                PluginRuntimeRequirement("java", ">=21", executable = "java", source = "eta_runtime"),
                PluginRuntimeRequirement("java", executable = "missing", source = "eta_runtime"),
            ),
            PluginRuntimeResolutionContext(
                "android", "arm64-v8a", emptyList(),
                etaRuntimes = listOf(
                    PluginRuntimeAvailability("java", "21.0.13+9", "javac", "linux", "aarch64"),
                    PluginRuntimeAvailability("java", "21.0.13+9", "java", "linux", "aarch64"),
                ),
            ),
        )
        assertEquals(
            listOf(PluginRuntimeRequirementState.SATISFIED, PluginRuntimeRequirementState.MISSING),
            results.map { it.state },
        )
        assertEquals("java", results.first().available?.executable)
    }

    @Test
    fun rejectsPrereleaseAndOverflowingNumericVersionsWithoutThrowing() {
        val results = listOf("24.0.0-rc.1", "999999999999999999999.0.0", "24.0.0.1").map { version ->
            PluginRuntimeRequirements.evaluate(
                listOf(PluginRuntimeRequirement("node", ">=24", source = "eta_runtime")),
                PluginRuntimeResolutionContext(
                    "android", "arm64-v8a", emptyList(),
                    etaRuntimes = listOf(PluginRuntimeAvailability("node", version, "node", "linux", "aarch64")),
                ),
            ).single().state
        }
        assertEquals(List(3) { PluginRuntimeRequirementState.VERSION_MISMATCH }, results)
    }

    @Test
    fun distinguishesMissingVersionPlatformRemoteAndBundleStates() {
        val requirements = listOf(
            PluginRuntimeRequirement("java", source = "host"),
            PluginRuntimeRequirement("python", ">=3.13", source = "host"),
            PluginRuntimeRequirement("node", source = "bundled", bundlePath = "runtime/node", platform = "linux"),
            PluginRuntimeRequirement("mcp-service", source = "remote"),
            PluginRuntimeRequirement("broken", source = "bundled"),
        )
        val result = PluginRuntimeRequirements.evaluate(
            requirements,
            PluginRuntimeResolutionContext(
                platform = "android",
                architecture = "arm64-v8a",
                available = listOf(host),
                bundled = listOf(
                    PluginRuntimeAvailability("node", "20.1.0", "node", platform = "android"),
                ),
                remoteAvailable = emptySet(),
            ),
        )
        assertEquals(
            listOf(
                PluginRuntimeRequirementState.MISSING,
                PluginRuntimeRequirementState.VERSION_MISMATCH,
                PluginRuntimeRequirementState.PLATFORM_MISMATCH,
                PluginRuntimeRequirementState.REMOTE_UNAVAILABLE,
                PluginRuntimeRequirementState.BUNDLE_INVALID,
            ),
            result.map { it.state },
        )
    }
}
