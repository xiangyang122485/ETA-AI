package io.github.mangi.eta.plugin

import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.mangi.eta.agent.scheduler.ScheduledTaskEvents
import io.github.mangi.eta.agent.scheduler.ScheduledTaskRunner
import io.github.mangi.eta.core.DiagnosticFileLog
import io.github.mangi.eta.data.db.EtaDatabase
import io.github.mangi.eta.data.repository.ScheduledTaskRepository
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PluginBackgroundEventBridgeDeviceTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun productionRunnerDispatchUsesKernelInstalledArchiveAndRejectsDisabledOrRevokedOwner() {
        val ownerId = "androidtest.events.${UUID.randomUUID().toString().replace('-', '.')}"
        val capability = setOf(PluginCapability.EVENT, PluginCapability.BACKGROUND_EVENTS)
        val eventKey = ScheduledTaskEvents.BATTERY_LOW
        val logPath = DiagnosticFileLog.path
        assertTrue("application diagnostic log must be initialized", logPath.isNotBlank())
        ScheduledTaskRepository.init(context)
        EtaKernel.shutdown()
        EtaDatabase.closeForTests()
        checkNotNull(EtaKernel.install(context))
        var packageInstalled = false
        try {
            val manifest = EtaKernel.installEtapPackage(ByteArrayInputStream(archive(ownerId, eventKey)))
            packageInstalled = true
            assertEquals(ownerId, manifest.id)
            val host = requireNotNull(EtaKernel.pluginHost())
            assertEquals(PluginHost.PluginState.REGISTERED, host.status().single { it.id == ownerId }.state)
            val denied = runCatching { host.enable(ownerId, manual = true) }.exceptionOrNull()
            assertEquals("CAPABILITY_DENIED", (denied as? PluginException)?.code)

            host.grantCapabilities(ownerId, capability)
            host.enable(ownerId, manual = true)
            val generation = requireNotNull(host.activationGeneration(ownerId))
            assertTrue(EtaKernel.isBackgroundEventBindingActive(ownerId, generation))
            assertEquals(1, io.github.mangi.eta.agent.scheduler.PluginBackgroundEventBus.instance
                .subscriptionIds(ownerId, generation).size)
            val prefix = "plugin: [$ownerId] background event $eventKey "

            runBlocking { ScheduledTaskRunner.onEventFired(context, eventKey) }
            awaitRecords(logPath, prefix, 1)

            host.disable(ownerId)
            assertFalse(host.isEnabled(ownerId))
            assertTrue(io.github.mangi.eta.agent.scheduler.PluginBackgroundEventBus.instance
                .subscriptionIds(ownerId, generation).isEmpty())
            runBlocking { ScheduledTaskRunner.onEventFired(context, eventKey) }
            assertRecords(logPath, prefix, 1)

            host.enable(ownerId, manual = true)
            val revokedGeneration = requireNotNull(host.activationGeneration(ownerId))
            assertTrue(revokedGeneration > generation)
            assertNotNull(io.github.mangi.eta.agent.scheduler.PluginBackgroundEventBus.instance
                .subscriptionIds(ownerId, revokedGeneration).singleOrNull())
            host.revokeCapabilities(ownerId, capability)
            assertFalse(host.isEnabled(ownerId))
            assertFalse(EtaKernel.isBackgroundEventBindingActive(ownerId, revokedGeneration))
            runBlocking { ScheduledTaskRunner.onEventFired(context, eventKey) }
            assertRecords(logPath, prefix, 1)
        } finally {
            try {
                if (packageInstalled) EtaKernel.uninstallEtapPackage(ownerId)
            } finally {
                EtaKernel.shutdown()
                EtaDatabase.closeForTests()
            }
        }
    }

    private fun awaitRecords(path: String, prefix: String, expected: Int) {
        val deadline = SystemClock.uptimeMillis() + 5_000L
        while (SystemClock.uptimeMillis() < deadline) {
            if (records(path, prefix) >= expected) return
            SystemClock.sleep(10L)
        }
        assertEquals(expected, records(path, prefix))
    }

    private fun assertRecords(path: String, prefix: String, expected: Int) {
        val deadline = SystemClock.uptimeMillis() + 250L
        while (SystemClock.uptimeMillis() < deadline) {
            if (records(path, prefix) > expected) break
            SystemClock.sleep(10L)
        }
        assertEquals(expected, records(path, prefix))
    }

    private fun records(path: String, prefix: String): Int =
        java.io.File(path).takeIf { it.isFile }?.useLines { lines -> lines.count { it.contains(prefix) } } ?: 0

    private fun archive(ownerId: String, eventKey: String): ByteArray {
        val manifest = JSONObject()
            .put("id", ownerId)
            .put("name", "Android background event fixture")
            .put("version", "1.0.0")
            .put("runtime", "JS")
            .put("capabilities", JSONArray().put(PluginCapability.EVENT).put(PluginCapability.BACKGROUND_EVENTS))
        val declaration = JSONObject().put("eventKey", eventKey).put("script", "events/background.js")
        val packageJson = JSONObject()
            .put("manifest", manifest)
            .put("scheduler", JSONObject().put("version", 1).put("events", JSONArray().put(declaration)))
        return ByteArrayOutputStream().use { output ->
            ZipOutputStream(output).use { zip ->
                zip.putNextEntry(ZipEntry("manifest.json"))
                zip.write(packageJson.toString().toByteArray(Charsets.UTF_8))
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("events/background.js"))
                zip.write("void 0".toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
            output.toByteArray()
        }
    }
}
