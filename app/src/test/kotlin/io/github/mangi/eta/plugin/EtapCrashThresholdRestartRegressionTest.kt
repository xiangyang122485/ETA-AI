package io.github.mangi.eta.plugin

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.scheduler.PluginBackgroundEventBus
import io.github.mangi.eta.agent.scheduler.ScheduledTaskEvents
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import org.json.JSONArray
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
class EtapCrashThresholdRestartRegressionTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val composition = PluginCompositionSpec(base = emptyList())

    @Test
    fun `only current demo generation counts toward persisted crash disable`() = withIsolatedKernel { context ->
        val manifest = demoArchive().inputStream().use(EtaKernel::installEtapPackage)
        val id = manifest.id
        assertEquals(1, manifest.maxCrashes)
        val host = requireNotNull(EtaKernel.pluginHost())
        val store = SharedPreferencesPluginStateStore(context)
        host.grantCapabilities(id, manifest.capabilities)
        host.enable(id, manual = true)
        val oldGeneration = EtaKernel.agentToolBindings().single().activationGeneration
        host.disable(id)
        host.enable(id, manual = true)
        val currentTool = EtaKernel.agentToolBindings().single()
        val currentSkill = EtaKernel.skillEntries().single()
        val generation = currentTool.activationGeneration
        assertTrue(generation > oldGeneration)

        repeat(3) { reportCrash(id, oldGeneration, "stale failure") }
        assertEquals(0, host.status().single().crashCount)
        assertEquals(0, store.crashCount(id))
        assertNull(store.lastCrash())
        assertFalse(EtaKernel.isSafeMode())
        assertFalse(store.safeMode())
        assertTrue(host.isActive(id, generation))
        assertEquals(generation, EtaKernel.agentToolBindings().single().activationGeneration)

        reportCrash(id, generation, "current failure")
        assertEquals(PluginHost.PluginState.CRASHED, host.status().single().state)
        assertFalse(EtaKernel.isSafeMode())
        assertNoDemoContributions()
        val disabledGeneration = store.activationGeneration(id)
        assertTrue(disabledGeneration > generation)

        EtaKernel.shutdown()
        val report = requireNotNull(EtaKernel.install(context, builtinComposition = composition))
        val restartedHost = requireNotNull(EtaKernel.pluginHost())
        assertNotSame(host, restartedHost)
        assertFalse(report.safeMode)
        assertEquals("DISABLED", report.skipped[id])
        reportCrash(id, oldGeneration, "stale failure after restart")
        reportCrash(id, generation, "replayed crash after restart")
        assertPersistedDisable(context, manifest, disabledGeneration)
        assertTrue(restartedHost.lastCrash().orEmpty().endsWith(": current failure"))
        assertFalse(restartedHost.isActive(id, oldGeneration))
        assertFalse(restartedHost.isActive(id, generation))
        assertNull(EtaKernel.executeAgentTool(AgentModelClient.ToolCall("stale", currentTool.modelName, "{}"), currentTool))
        assertNull(EtaKernel.pluginSkill(currentSkill, "stale after restart"))
        assertNoDemoContributions()
    }

    @Test
    fun `session safe mode survives rebuild without restoring demo subscriptions`() = withIsolatedKernel { context ->
        val manifest = demoArchiveWithBackgroundEvent().inputStream().use(EtaKernel::installEtapPackage)
        val id = manifest.id
        assertEquals(1, manifest.maxCrashes)
        val host = requireNotNull(EtaKernel.pluginHost())
        val store = SharedPreferencesPluginStateStore(context)
        val bus = PluginBackgroundEventBus.instance
        val eventPoint = ExtensionPoints.BACKGROUND_EVENT_SUBSCRIPTIONS
        val event = EtapBackgroundEventDefinition(ScheduledTaskEvents.POWER_CONNECTED, "void 0", null)
        val crashedGenerations = mutableListOf<Long>()
        host.grantCapabilities(id, manifest.capabilities)

        repeat(3) { index ->
            // Manual enable resets the plugin counter, not the Host's count for this session.
            host.enable(id, manual = true)
            val generation = requireNotNull(host.activationGeneration(id))
            assertTrue(crashedGenerations.all { it < generation })
            crashedGenerations += generation
            assertEquals(0, store.crashCount(id))
            assertEquals(id, EtaKernel.agentToolBindings().single().ownerId)
            assertEquals(listOf(id to event), host.activeExtensionsWithOwner(eventPoint))
            assertTrue(EtaKernel.isBackgroundEventBindingActive(id, generation))
            assertEquals(1, bus.subscriptionIds(id, generation).size)

            reportCrash(id, generation, "session failure ${index + 1}")
            assertEquals(PluginHost.PluginState.CRASHED, host.status().single().state)
            assertEquals(manifest.maxCrashes, store.crashCount(id))
            assertFalse(store.isEnabled(id, default = true))
            assertEquals(index == 2, EtaKernel.isSafeMode())
            assertEquals(index == 2, store.safeMode())
            assertFalse(EtaKernel.isBackgroundEventBindingActive(id, generation))
            assertTrue(bus.subscriptionIds(id, generation).isEmpty())
            assertTrue(host.activeExtensionsWithOwner(eventPoint).isEmpty())
            assertNoDemoContributions()
        }
        val disabledGeneration = store.activationGeneration(id)

        EtaKernel.shutdown()
        val report = requireNotNull(EtaKernel.install(context, builtinComposition = composition))
        val restartedHost = requireNotNull(EtaKernel.pluginHost())
        assertNotSame(host, restartedHost)
        assertTrue(report.safeMode)
        assertTrue(EtaKernel.isSafeMode())
        assertTrue(SharedPreferencesPluginStateStore(context).safeMode())
        assertEquals("SAFE_MODE", report.skipped[id])
        assertPersistedDisable(context, manifest, disabledGeneration)
        assertNoDemoContributions()
        assertTrue(restartedHost.activeExtensionsWithOwner(eventPoint).isEmpty())
        (crashedGenerations + disabledGeneration).forEach { generation ->
            assertFalse(EtaKernel.isBackgroundEventBindingActive(id, generation))
            assertTrue(bus.subscriptionIds(id, generation).isEmpty())
        }
    }

    private fun reportCrash(id: String, generation: Long, message: String) {
        EtaKernel.recordPluginFailure(id, generation, IllegalStateException(message))
    }

    private fun assertPersistedDisable(context: Context, manifest: PluginManifest, generation: Long) {
        val id = manifest.id
        val store = SharedPreferencesPluginStateStore(context)
        val host = requireNotNull(EtaKernel.pluginHost())
        assertEquals(manifest.maxCrashes, store.crashCount(id))
        assertEquals(manifest.maxCrashes, host.status().single { it.id == id }.crashCount)
        assertFalse(store.isEnabled(id, default = true))
        assertFalse(host.isEnabled(id))
        assertFalse(store.activationResumable(id))
        assertEquals(generation, store.activationGeneration(id))
    }

    private fun assertNoDemoContributions() {
        assertTrue(EtaKernel.agentToolBindings().isEmpty())
        assertTrue(EtaKernel.skillEntries().isEmpty())
        assertTrue(EtaKernel.uiPages().isEmpty())
        assertTrue(EtaKernel.features().isEmpty())
        assertTrue(EtaKernel.settingsEntries().isEmpty())
    }

    private fun withIsolatedKernel(test: (Context) -> Unit) {
        val app = RuntimeEnvironment.getApplication()
        val filesRoot = temporaryFolder.newFolder("kernel-files")
        val prefsPrefix = "etap-crash-threshold-${UUID.randomUUID()}"
        val prefsNames = mutableSetOf<String>()
        val context = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = filesRoot
            override fun getSharedPreferences(name: String, mode: Int) =
                app.getSharedPreferences("$prefsPrefix-$name".also { prefsNames.add(it) }, mode)
        }
        val previousCrashHandler = Thread.getDefaultUncaughtExceptionHandler()
        try {
            EtaKernel.shutdown()
            requireNotNull(EtaKernel.install(context, builtinComposition = composition))
            test(context)
        } finally {
            try {
                EtaKernel.shutdown()
            } finally {
                Thread.setDefaultUncaughtExceptionHandler(previousCrashHandler)
                prefsNames.forEach { app.deleteSharedPreferences(it) }
            }
        }
    }

    private fun demoArchive(): File =
        generateSequence(File(requireNotNull(System.getProperty("user.dir"))).canonicalFile) { it.parentFile }
            .map { File(it, "samples/plugins/eta-demo-kit.etap") }
            .firstOrNull { it.isFile }
            ?: throw AssertionError("Repository sample samples/plugins/eta-demo-kit.etap was not found")

    private fun demoArchiveWithBackgroundEvent(): ByteArray {
        // Preserve the real demo payload; its shipped manifest has no background event declaration.
        val bytes = ByteArrayOutputStream()
        ZipFile(demoArchive()).use { demo ->
            ZipOutputStream(bytes).use { output ->
                demo.entries().asSequence().forEach { entry ->
                    output.putNextEntry(ZipEntry(entry.name))
                    val payload = demo.getInputStream(entry).use { it.readBytes() }
                    if (entry.name == "manifest.json") {
                        val root = JSONObject(payload.toString(Charsets.UTF_8))
                        root.getJSONObject("manifest").getJSONArray("capabilities")
                            .put(PluginCapability.EVENT)
                            .put(PluginCapability.BACKGROUND_EVENTS)
                        val event = JSONObject().put("eventKey", ScheduledTaskEvents.POWER_CONNECTED)
                            .put("script", "events/background.js")
                        root.put("scheduler", JSONObject().put("version", 1).put("events", JSONArray().put(event)))
                        output.write(root.toString().toByteArray(Charsets.UTF_8))
                    } else {
                        output.write(payload)
                    }
                    output.closeEntry()
                    if (entry.name == "manifest.json") {
                        output.putNextEntry(ZipEntry("events/background.js"))
                        output.write("void 0".toByteArray(Charsets.UTF_8))
                        output.closeEntry()
                    }
                }
            }
        }
        return bytes.toByteArray()
    }
}
