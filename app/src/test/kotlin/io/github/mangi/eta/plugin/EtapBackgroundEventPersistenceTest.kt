package io.github.mangi.eta.plugin

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import io.github.mangi.eta.agent.scheduler.PluginBackgroundEventBus
import io.github.mangi.eta.agent.scheduler.ScheduledTaskEvents
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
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
class EtapBackgroundEventPersistenceTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `host stop and kernel recreation rebuild subscriptions from package declaration`() {
        val ownerId = "test.etap.persistence-${UUID.randomUUID()}"
        val capability = setOf(PluginCapability.EVENT, PluginCapability.BACKGROUND_EVENTS)
        val eventKey = ScheduledTaskEvents.POWER_CONNECTED
        val app = RuntimeEnvironment.getApplication()
        val context = isolatedContext(app, ownerId, temporaryFolder.newFolder("kernel-files"))
        val bus = PluginBackgroundEventBus.instance
        EtaKernel.shutdown()

        try {
            assertTrue(EtaKernel.install(context) != null)
            EtaKernel.installEtapPackage(archive(ownerId, eventKey).inputStream())
            val firstHost = requireNotNull(EtaKernel.pluginHost())
            firstHost.grantCapabilities(ownerId, capability)
            firstHost.enable(ownerId, manual = true)
            val firstGeneration = requireNotNull(firstHost.activationGeneration(ownerId))
            val firstSubscription = bus.subscriptionIds(ownerId, firstGeneration).single()

            EtaKernel.shutdown()
            assertTrue(bus.subscriptionIds(ownerId, firstGeneration).isEmpty())

            assertTrue(EtaKernel.install(context) != null)
            val restartedHost = requireNotNull(EtaKernel.pluginHost())
            val restartedGeneration = requireNotNull(restartedHost.activationGeneration(ownerId))
            assertTrue(restartedGeneration > firstGeneration)
            assertNotEquals(firstSubscription, bus.subscriptionIds(ownerId, restartedGeneration).single())

            EtaKernel.shutdown()
            assertTrue(bus.subscriptionIds(ownerId, restartedGeneration).isEmpty())
        } finally {
            EtaKernel.shutdown()
        }
    }

    @Test
    fun `crash threshold remains disabled after kernel recreation until manual enable`() {
        val ownerId = "test.etap.crash-persistence-${UUID.randomUUID()}"
        val capability = setOf(PluginCapability.EVENT, PluginCapability.BACKGROUND_EVENTS)
        val eventKey = ScheduledTaskEvents.POWER_CONNECTED
        val app = RuntimeEnvironment.getApplication()
        val context = isolatedContext(app, ownerId, temporaryFolder.newFolder("crash-files"))
        val bus = PluginBackgroundEventBus.instance
        EtaKernel.shutdown()

        try {
            assertTrue(EtaKernel.install(context) != null)
            EtaKernel.installEtapPackage(archive(ownerId, eventKey).inputStream())
            val host = requireNotNull(EtaKernel.pluginHost())
            host.grantCapabilities(ownerId, capability)
            host.enable(ownerId, manual = true)
            val crashedGeneration = requireNotNull(host.activationGeneration(ownerId))
            assertEquals(1, bus.subscriptionIds(ownerId, crashedGeneration).size)

            EtaKernel.recordPluginFailure(ownerId, crashedGeneration, IllegalStateException("threshold"))
            assertTrue(bus.subscriptionIds(ownerId, crashedGeneration).isEmpty())
            assertFalse(host.isEnabled(ownerId))
            EtaKernel.shutdown()

            assertTrue(EtaKernel.install(context) != null)
            val recoveredHost = requireNotNull(EtaKernel.pluginHost())
            assertFalse(recoveredHost.isEnabled(ownerId))
            assertTrue(bus.subscriptionIds(ownerId, crashedGeneration).isEmpty())

            recoveredHost.enable(ownerId, manual = true)
            val manuallyEnabledGeneration = requireNotNull(recoveredHost.activationGeneration(ownerId))
            assertTrue(manuallyEnabledGeneration > crashedGeneration)
            assertEquals(1, bus.subscriptionIds(ownerId, manuallyEnabledGeneration).size)
        } finally {
            EtaKernel.shutdown()
        }
    }

    private fun isolatedContext(app: Context, namespace: String, filesRoot: File) = object : ContextWrapper(app) {
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = filesRoot
        override fun getSharedPreferences(name: String, mode: Int) = app.getSharedPreferences("$namespace-$name", mode)
    }

    private fun archive(ownerId: String, eventKey: String): ByteArray {
        val manifest = JSONObject()
            .put("id", ownerId)
            .put("name", "ETAP background event persistence fixture")
            .put("version", "1.0.0")
            .put("runtime", "JS")
            .put("capabilities", JSONArray().put(PluginCapability.EVENT).put(PluginCapability.BACKGROUND_EVENTS))
        val declaration = JSONObject().put("eventKey", eventKey).put("script", "events/background.js")
        val contents = JSONObject()
            .put("manifest", manifest)
            .put("scheduler", JSONObject().put("version", 1).put("events", JSONArray().put(declaration)))
        return ByteArrayOutputStream().also { bytes ->
            ZipOutputStream(bytes).use { zip ->
                zip.putNextEntry(ZipEntry("manifest.json"))
                zip.write(contents.toString().toByteArray(Charsets.UTF_8))
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("events/background.js"))
                zip.write("void 0".toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }.toByteArray()
    }
}
