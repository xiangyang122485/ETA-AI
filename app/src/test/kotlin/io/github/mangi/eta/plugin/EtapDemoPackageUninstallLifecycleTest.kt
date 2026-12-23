package io.github.mangi.eta.plugin

import android.content.Context
import android.content.ContextWrapper
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.runtime.AgentRuntimeRunExecutor
import java.io.ByteArrayInputStream
import java.io.File
import java.util.UUID
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class EtapDemoPackageUninstallLifecycleTest {
    @get:Rule
    val temporaryFolder = org.junit.rules.TemporaryFolder()

    @Test
    fun `uninstalling real package invalidates its contributions and clears persistent plugin state`() {
        EtaKernel.shutdown()
        val filesRoot = temporaryFolder.newFolder("kernel-etap-uninstall-files")
        val app = RuntimeEnvironment.getApplication()
        val preferencesPrefix = "plugin-demo-uninstall-${UUID.randomUUID()}"
        val context = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = filesRoot
            override fun getSharedPreferences(name: String, mode: Int) =
                app.getSharedPreferences("$preferencesPrefix-$name", mode)
        }

        try {
            assertTrue(EtaKernel.install(context) != null)
            val manifest = EtaKernel.installEtapPackage(ByteArrayInputStream(samplePackage().readBytes()))
            val id = manifest.id
            val packageDirectory = File(filesRoot, "plugins/etap")
            val installedFile = File(packageDirectory, "$id.etap")
            val pinFile = File(packageDirectory, "$id.etap.sha256")
            val store = SharedPreferencesPluginStateStore(context)
            val host = requireNotNull(EtaKernel.pluginHost())

            host.grantCapabilities(id, manifest.capabilities)
            host.enable(id, manual = true)
            store.setConfig(id, "{\"persisted\":true}")
            store.setCrashCount(id, 3)

            val generation = requireNotNull(host.activationGeneration(id))
            val toolBinding = EtaKernel.agentToolBindings(host).single { it.ownerId == id }
            val skill = EtaKernel.skillEntries(host).single { it.id == "eta.demo.style-guide" }
            assertTrue(EtaKernel.uiPages(host).any { it.id == "eta.demo.kit.reading-card" })
            assertTrue(EtaKernel.features(host).any { it.id == "eta.demo.reading-card" })
            assertTrue(EtaKernel.pluginSkill(skill, "before uninstall", source = host) != null)
            assertTrue(host.isActive(id, toolBinding.activationGeneration))

            assertTrue(EtaKernel.uninstallEtapPackage(id))

            assertFalse(installedFile.exists())
            assertFalse(pinFile.exists())
            assertFalse(host.status().any { it.id == id })
            assertTrue(EtaKernel.agentToolBindings(host).none { it.ownerId == id })
            assertTrue(EtaKernel.skillEntries(host).none { it.id == skill.id })
            assertNull(EtaKernel.pluginSkill(skill, "after uninstall", source = host))
            assertTrue(EtaKernel.uiPages(host).isEmpty())
            assertTrue(EtaKernel.features(host).isEmpty())
            assertFalse(host.isActive(id, generation))

            val oldCall = AgentModelClient.ToolCall(
                "uninstalled-demo-call",
                toolBinding.modelName,
                "{\"text\":\"Eta plugins are explicit.\"}",
            )
            val execution = EtaKernel.executeAgentTool(oldCall, toolBinding, source = host)
            assertNull(execution)
            val rejected = AgentRuntimeRunExecutor.commitPluginToolResult(oldCall.name, toolBinding, execution, host)
            assertEquals("PLUGIN_TOOL_UNAVAILABLE", JSONObject(rejected.content).optString("code"))

            assertTrue(store.grantedCapabilities(id).isEmpty())
            assertNull(store.config(id))
            assertEquals(0, store.crashCount(id))
            assertFalse(store.isEnabled(id, default = manifest.defaultEnabled))
            assertFalse(store.activationResumable(id))
            assertTrue(requireNotNull(store.activationGeneration(id)) > generation)

            EtaKernel.shutdown()
            assertTrue(EtaKernel.install(context) != null)
            assertFalse(requireNotNull(EtaKernel.pluginHost()).status().any { it.id == id })
        } finally {
            EtaKernel.shutdown()
        }
    }

    private fun samplePackage(): File {
        var candidate = File(requireNotNull(System.getProperty("user.dir"))).canonicalFile
        repeat(8) {
            val packageFile = File(candidate, "samples/plugins/eta-demo-kit.etap")
            if (packageFile.isFile) return packageFile
            candidate = candidate.parentFile
                ?: throw AssertionError("Repository root containing samples/plugins/eta-demo-kit.etap was not found")
        }
        throw AssertionError("Repository root containing samples/plugins/eta-demo-kit.etap was not found")
    }
}
