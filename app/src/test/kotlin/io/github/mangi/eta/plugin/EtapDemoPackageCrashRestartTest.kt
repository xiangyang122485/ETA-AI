package io.github.mangi.eta.plugin

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.runtime.AgentRuntimeRunExecutor
import java.io.File
import java.util.UUID
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class EtapDemoPackageCrashRestartTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `real demo package stays disabled after threshold crash and kernel restart`() {
        val app = RuntimeEnvironment.getApplication()
        val filesRoot = temporaryFolder.newFolder()
        val prefsPrefix = "etap-crash-restart-${UUID.randomUUID()}"
        val context = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = filesRoot
            override fun getSharedPreferences(name: String, mode: Int) =
                app.getSharedPreferences("$prefsPrefix-$name", mode)
        }
        val composition = PluginCompositionSpec(base = emptyList())
        val previousCrashHandler = Thread.getDefaultUncaughtExceptionHandler()
        try {
            EtaKernel.shutdown()
            requireNotNull(EtaKernel.install(context, builtinComposition = composition))
            val manifest = samplePackage().inputStream().use(EtaKernel::installEtapPackage)
            val id = manifest.id
            assertEquals(1, manifest.maxCrashes)
            val firstHost = requireNotNull(EtaKernel.pluginHost())
            firstHost.grantCapabilities(id, manifest.capabilities)
            firstHost.enable(id, manual = true)

            val oldBinding = EtaKernel.agentToolBindings().single()
            val oldGeneration = oldBinding.activationGeneration
            val oldSkill = EtaKernel.skillEntries().single()
            val page = EtaKernel.uiPages().single()
            val feature = EtaKernel.features().single()
            assertTrue(firstHost.isActive(id, oldGeneration))

            firstHost.recordCrash(id, oldGeneration, IllegalStateException("simulated ETAP runtime failure"))
            val crashed = firstHost.status().single { it.id == id }
            assertEquals(PluginHost.PluginState.CRASHED, crashed.state)
            assertEquals(manifest.maxCrashes, crashed.crashCount)

            EtaKernel.shutdown()
            val report = requireNotNull(EtaKernel.install(context, builtinComposition = composition))
            val restartedHost = requireNotNull(EtaKernel.pluginHost())
            assertNotSame(firstHost, restartedHost)
            assertEquals("DISABLED", report.skipped[id])
            assertEquals(manifest.maxCrashes, restartedHost.status().single { it.id == id }.crashCount)
            assertEquals(manifest.capabilities, restartedHost.explicitlyGrantedCapabilities(id))
            assertFalse(restartedHost.isEnabled(id))

            val restartedStore = SharedPreferencesPluginStateStore(context)
            assertFalse("crash disable must override even a true default", restartedStore.isEnabled(id, default = true))
            assertFalse(restartedStore.activationResumable(id))
            assertTrue(restartedStore.activationGeneration(id) > oldGeneration)
            assertFalse(restartedHost.isActive(id, oldGeneration))
            assertNull(EtaKernel.executeAgentTool(AgentModelClient.ToolCall("stale", oldBinding.modelName, "{}"), oldBinding))
            val lateResult = AgentModelClient.ToolResult("""{"ok":true}""")
            val committed = AgentRuntimeRunExecutor.commitPluginToolResult(oldBinding.modelName, oldBinding, lateResult)
            assertEquals("PLUGIN_TOOL_UNAVAILABLE", JSONObject(committed.content).getString("code"))
            assertNull(EtaKernel.pluginSkill(oldSkill, "stale after restart"))
            assertTrue(EtaKernel.agentToolBindings().none { it.ownerId == id })
            assertTrue(EtaKernel.skillEntries().none { it.id == oldSkill.id })
            assertTrue(EtaKernel.uiPages().none { it.id == page.id })
            assertTrue(EtaKernel.features().none { it.id == feature.id })
            assertNull(EtaKernel.runFeature(feature.id))
        } finally {
            try {
                EtaKernel.shutdown()
            } finally {
                Thread.setDefaultUncaughtExceptionHandler(previousCrashHandler)
            }
        }
    }

    private fun samplePackage(): File {
        val workingDirectory = File(requireNotNull(System.getProperty("user.dir"))).canonicalFile
        return generateSequence(workingDirectory) { it.parentFile }
            .map { File(it, "samples/plugins/eta-demo-kit.etap") }
            .firstOrNull { it.isFile }
            ?: throw AssertionError("Repository sample samples/plugins/eta-demo-kit.etap was not found")
    }
}
