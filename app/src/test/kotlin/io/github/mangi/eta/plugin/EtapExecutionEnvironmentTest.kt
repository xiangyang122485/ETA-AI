package io.github.mangi.eta.plugin

import io.github.mangi.eta.plugin.PluginCapability.EXECUTION_ENVIRONMENT
import io.github.mangi.eta.plugin.PluginCapability.TERMINAL
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EtapExecutionEnvironmentTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private fun archive(): File {
        val file = temporaryFolder.newFile("execution-environment.etap")
        val payload = JSONObject()
            .put("manifest", JSONObject()
                .put("id", "test.execution")
                .put("name", "Execution environment")
                .put("version", "1.0.0")
                .put("runtime", "JS")
                .put("defaultEnabled", false)
                .put("maxCrashes", 1)
                .put("capabilities", JSONArray().put(EXECUTION_ENVIRONMENT).put(TERMINAL).put(PluginCapability.STORAGE)))
            .put("executionEnvironments", JSONArray().put(JSONObject()
                .put("id", "linux.test")
                .put("label", "Linux test")
                .put("aliases", JSONArray().put("linux.alias"))
                .put("script", "hooks/shell.js")
                .put("terminalProfiles", JSONArray().put(JSONObject()
                    .put("id", "linux.test.profile")
                    .put("label", "Linux test profile")
                    .put("rootfsKey", "custom")
                    .put("supportsBlockTerminal", true)
                    .put("supportsConsole", true)))))
        ZipOutputStream(file.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(payload.toString().toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("hooks/"))
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("hooks/shell.js"))
            zip.write("JSON.stringify(args)".toByteArray(Charsets.UTF_8))
            zip.closeEntry()
        }
        return file
    }

    @Test
    fun `external execution environment contributes host payload and disappears on revoke`() {
        var scriptArguments = ""
        var scriptCancelled: () -> Boolean = { false }
        val host = PluginHost(
            store = MemoryPluginStateStore(),
            grantedCapabilities = setOf(EXECUTION_ENVIRONMENT, TERMINAL, PluginCapability.STORAGE),
            requireExplicitCapabilityGrants = true,
            pluginFilesDir = temporaryFolder.root,
            isolatedScriptExecutor = { _, _, script, args, isCancelled ->
                assertEquals("JSON.stringify(args)", script)
                scriptArguments = args
                scriptCancelled = isCancelled
                "host-generated-shell-payload"
            },
        )
        val loaded = EtapPackageLoader.load(archive())
        host.registerInstalledPackage(loaded)
        host.startAll()
        host.grantCapabilities(loaded.manifest.id, setOf(EXECUTION_ENVIRONMENT, TERMINAL, PluginCapability.STORAGE))
        host.enable(loaded.manifest.id, manual = true)

        assertEquals("host-generated-shell-payload", host.executionShellPayload(
            "linux.alias",
            ExecutionShellRequest("linux.alias", "USER", "uname -a", null, emptyList(), false, "xterm"),
        ))
        assertTrue(scriptArguments.contains("\"command\":\"uname -a\""))
        assertTrue(scriptArguments.contains("\"identity\":\"USER\""))
        val binding = host.terminalProfileBindings().single()
        assertEquals("linux.test.profile", binding.profile.id)
        assertEquals(TerminalProfileKind.LINUX_ROOTFS, binding.profile.kind)
        assertEquals(TerminalRootfsBackend.PROOT, binding.profile.rootfsBackend)
        assertEquals(TerminalWorkingDirectoryPolicy.LINUX_WORKSPACE, binding.profile.workingDirectoryPolicy)
        assertEquals(listOf(binding.profile.id), host.runtimeProfileBindings(loaded.manifest.id).map { it.profile.id })
        host.withTerminalProfilePayload(
            binding,
            ExecutionShellRequest("linux.alias", "USER", "uname -a", "/rootfs", emptyList(), false, "xterm"),
        ) { payload -> assertEquals("host-generated-shell-payload", payload) }
        assertTrue(scriptArguments.contains("\"terminalProfileId\":\"linux.test.profile\""))
        assertTrue(scriptArguments.contains("\"rootfsPath\":\"/rootfs\""))

        host.revokeCapabilities(loaded.manifest.id, setOf(TERMINAL))
        assertFalse(host.isEnabled(loaded.manifest.id))
        assertTrue(scriptCancelled())
        assertEquals(null, host.executionEnvironment("linux.test"))
        host.stopAll()
    }
}
