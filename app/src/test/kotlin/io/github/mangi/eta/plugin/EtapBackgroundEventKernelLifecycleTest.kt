package io.github.mangi.eta.plugin

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import io.github.mangi.eta.agent.scheduler.PluginBackgroundEventBus
import io.github.mangi.eta.agent.scheduler.ScheduledTaskEvents
import io.github.mangi.eta.data.db.EtaDatabase
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
class EtapBackgroundEventKernelLifecycleTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `archive registers event lease in production kernel and revocation retires its generation`() = runBlocking {
        val ownerId = "test.etap.events-${UUID.randomUUID()}"
        val capability = setOf(PluginCapability.EVENT, PluginCapability.BACKGROUND_EVENTS)
        val eventKey = ScheduledTaskEvents.NOTIFICATION_POSTED
        val sourcePackage = "io.example.etapfixture"
        val app = RuntimeEnvironment.getApplication()
        val filesRoot = temporaryFolder.newFolder("kernel-files")
        val context = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = filesRoot
            override fun getSharedPreferences(name: String, mode: Int) =
                app.getSharedPreferences("$ownerId-$name", mode)
        }
        val previousCrashHandler = Thread.getDefaultUncaughtExceptionHandler()
        EtaKernel.shutdown()
        EtaDatabase.closeForTests()
        app.deleteDatabase("eta.db")

        try {
            assertTrue("Kernel must initialize", EtaKernel.install(context) != null)
            val manifest = archive(ownerId, eventKey, sourcePackage).inputStream().use {
                EtaKernel.installEtapPackage(it)
            }
            assertEquals(ownerId, manifest.id)
            assertEquals(capability, manifest.capabilities)
            val host = requireNotNull(EtaKernel.pluginHost())
            val bus = PluginBackgroundEventBus.instance
            val point = ExtensionPoints.BACKGROUND_EVENT_SUBSCRIPTIONS
            assertEquals(PluginHost.PluginState.REGISTERED, host.status().single { it.id == ownerId }.state)
            val denied = runCatching { host.enable(ownerId, manual = true) }.exceptionOrNull()
            assertEquals("CAPABILITY_DENIED", (denied as? PluginException)?.code)
            assertTrue(host.activeExtensionsWithOwner(point).none { it.first == ownerId })

            host.grantCapabilities(ownerId, capability)
            host.enable(ownerId, manual = true)
            val oldGeneration = requireNotNull(host.activationGeneration(ownerId))
            assertTrue(EtaKernel.isBackgroundEventBindingActive(ownerId, oldGeneration))
            assertEquals(
                listOf(ownerId to EtapBackgroundEventDefinition(eventKey, "void 0", sourcePackage)),
                host.activeExtensionsWithOwner(point).filter { it.first == ownerId },
            )
            val oldSubscription = bus.subscriptionIds(ownerId, oldGeneration).single()

            host.revokeCapabilities(ownerId, capability)
            assertTrue(host.grantedCapabilities(ownerId).isEmpty())
            assertFalse(host.isEnabled(ownerId))
            assertFalse(EtaKernel.isBackgroundEventBindingActive(ownerId, oldGeneration))
            assertTrue(bus.subscriptionIds(ownerId, oldGeneration).isEmpty())
            assertTrue(host.activeExtensionsWithOwner(point).none { it.first == ownerId })
            host.grantCapabilities(ownerId, capability)
            host.enable(ownerId, manual = true)
            val newGeneration = requireNotNull(host.activationGeneration(ownerId))
            assertTrue(newGeneration > oldGeneration)
            assertTrue(EtaKernel.isBackgroundEventBindingActive(ownerId, newGeneration))
            assertFalse(EtaKernel.isBackgroundEventBindingActive(ownerId, oldGeneration))
            assertTrue(bus.subscriptionIds(ownerId, oldGeneration).isEmpty())
            assertNotEquals(oldSubscription, bus.subscriptionIds(ownerId, newGeneration).single())
            assertTrue(bus.subscriptionIds(ownerId, newGeneration).isNotEmpty())
        } finally {
            EtaKernel.shutdown()
            Thread.setDefaultUncaughtExceptionHandler(previousCrashHandler)
            EtaDatabase.closeForTests()
            app.deleteDatabase("eta.db")
        }
    }


    private fun archive(ownerId: String, eventKey: String, sourcePackage: String): ByteArray {
        val manifest = JSONObject()
            .put("id", ownerId)
            .put("name", "ETAP background event fixture")
            .put("version", "1.0.0")
            .put("runtime", "JS")
            .put("capabilities", JSONArray().put(PluginCapability.EVENT).put(PluginCapability.BACKGROUND_EVENTS))
        val declaration = JSONObject().put("eventKey", eventKey).put("sourcePackageName", sourcePackage)
            .put("script", "events/background.js")
        val contents = JSONObject()
            .put("manifest", manifest)
            .put("scheduler", JSONObject().put("version", 1).put("events", JSONArray().put(declaration)))
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(contents.toString().toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("events/background.js"))
            zip.write("void 0".toByteArray(Charsets.UTF_8))
            zip.closeEntry()
        }
        return bytes.toByteArray()
    }
}
