package io.github.mangi.eta.agent.terminal

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.mangi.eta.plugin.EtaPlugin
import io.github.mangi.eta.plugin.ExecutionEnvironmentContribution
import io.github.mangi.eta.plugin.ExecutionShellRequest
import io.github.mangi.eta.plugin.ExtensionPoints
import io.github.mangi.eta.plugin.MemoryPluginStateStore
import io.github.mangi.eta.plugin.PluginCapability
import io.github.mangi.eta.plugin.PluginException
import io.github.mangi.eta.plugin.PluginHost
import io.github.mangi.eta.plugin.PluginManifest
import io.github.mangi.eta.plugin.PluginRuntime
import io.github.mangi.eta.plugin.TerminalProfileContribution
import io.github.mangi.eta.plugin.TerminalProfileKind
import io.github.mangi.eta.plugin.TerminalRootfsBackend
import io.github.mangi.eta.plugin.TerminalWorkingDirectoryPolicy
import io.github.mangi.eta.agent.terminal.linux.LinuxEnvironmentPaths
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TerminalProfileDeviceContractTest {
    @Test
    fun selectedLinuxProfileMatchesItsRootfsBackendAndStaleBindingIsRejectedAfterDisable() {
        val ownerId = "androidtest.terminal.profile"
        val profileId = "androidtest.terminal.profile.proot"
        val profile = TerminalProfileContribution(
            id = profileId,
            label = profileId,
            executionEnvironmentId = "androidtest.linux",
            kind = TerminalProfileKind.LINUX_ROOTFS,
            rootfsBackend = TerminalRootfsBackend.PROOT,
            workingDirectoryPolicy = TerminalWorkingDirectoryPolicy.LINUX_WORKSPACE,
        )
        val request = ExecutionShellRequest(
            environmentId = "androidtest.linux",
            identity = "user",
            command = "id",
            rootfsPath = null,
            sharedMounts = emptyList(),
            interactivePty = false,
            termType = "dumb",
            terminalProfileId = profileId,
        )
        val host = PluginHost(MemoryPluginStateStore(), PluginCapability.all)
        host.register(
            PluginManifest(
                id = ownerId,
                name = ownerId,
                version = "1.0.0",
                runtime = PluginRuntime.BUILTIN,
                defaultEnabled = true,
                capabilities = setOf(PluginCapability.EXECUTION_ENVIRONMENT, PluginCapability.TERMINAL),
            ),
            object : EtaPlugin {
                override fun enable(context: io.github.mangi.eta.plugin.PluginContext) {
                    context.contribute(
                        ExtensionPoints.EXECUTION_ENVIRONMENTS,
                        ExecutionEnvironmentContribution(
                            id = "androidtest.linux",
                            label = "Device test Linux profile",
                            shellPayload = { selected -> "${selected.terminalProfileId}:${selected.environmentId}" },
                            terminalProfiles = listOf(profile),
                        ),
                    )
                }
            },
        )
        host.startAll()

        val binding = host.terminalProfileBindings().single()
        val selected = terminalEnvironmentOptions(
            profiles = listOf(binding),
            linuxEnvironment = TerminalEnvironment.CUSTOM_LINUX,
            selectedEnvironment = TerminalEnvironment.CUSTOM_LINUX,
            selectedProfileId = profileId,
            supportsConsole = false,
        ).single { it.profileId == profileId }
        assertTrue(selected.available)
        assertEquals(profileId, selected.profileId)

        val rootfsPath = LinuxEnvironmentPaths.rootfsDir(
            InstrumentationRegistry.getInstrumentation().targetContext,
            binding,
        )!!.absolutePath
        assertTrue(ResolvedTerminalProfile(binding, TerminalEnvironment.CUSTOM_LINUX).matchesRootfsBackend(rootfsPath))
        assertFalse(ResolvedTerminalProfile(binding, TerminalEnvironment.CUSTOM_LINUX)
            .matchesRootfsBackend("/data/user/0/test/files/terminal-user/chroot/rootfs"))

        val deliveredPayload = host.withTerminalProfilePayload(binding, request) { it }
        assertEquals("$profileId:androidtest.linux", deliveredPayload)
        host.disable(ownerId)
        var launched = false
        val failure = runCatching {
            host.withTerminalProfilePayload(binding, request) {
                launched = true
                it
            }
        }.exceptionOrNull()
        assertTrue(failure is PluginException)
        assertEquals("TERMINAL_PROFILE_UNAVAILABLE", (failure as PluginException).code)
        assertFalse(launched)
    }
}
