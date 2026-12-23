package io.github.mangi.eta.plugin

import io.github.mangi.eta.agent.scheduler.PluginBackgroundEventBus
import io.github.mangi.eta.agent.scheduler.ScheduledTaskEvents
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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

class EtapBackgroundEventJsIntegrationTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `real etap event dispatch invokes isolated executor with sanitized payload and stops after revoke`() {
        val archive = temporaryFolder.newFile("event-js.etap").also { file ->
            ZipOutputStream(file.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("manifest.json"))
                zip.write(
                    JSONObject()
                        .put(
                            "manifest",
                            JSONObject()
                                .put("id", "event.js")
                                .put("name", "Event JS")
                                .put("version", "1.0.0")
                                .put("runtime", "JS")
                                .put("defaultEnabled", false)
                                .put("maxCrashes", 1)
                                .put("capabilities", JSONArray().put(PluginCapability.EVENT)
                                    .put(PluginCapability.BACKGROUND_EVENTS)),
                        )
                        .put(
                            "scheduler",
                            JSONObject()
                                .put("version", 1)
                                .put(
                                    "events",
                                    JSONArray().put(
                                        JSONObject()
                                            .put("eventKey", ScheduledTaskEvents.NOTIFICATION_POSTED)
                                            .put("sourcePackageName", "com.example.sender")
                                            .put("script", "events/on-notification.js"),
                                    ),
                                ),
                        )
                        .toString()
                        .toByteArray(Charsets.UTF_8),
                )
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("events/on-notification.js"))
                zip.write("JSON.stringify(args)".toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }
        val definition = EtapPackageLoader.load(archive)
        val executorPayloads = CopyOnWriteArrayList<String>()
        val callbackStarted = CountDownLatch(1)
        lateinit var host: PluginHost
        val bus = PluginBackgroundEventBus(
            bindingGate = { owner, generation -> host.isCurrentEventBinding(owner, generation) },
            failureHandler = { owner, generation, failure -> host.recordCrash(owner, generation, failure) },
        )
        host = PluginHost(
            store = MemoryPluginStateStore(),
            grantedCapabilities = setOf(PluginCapability.EVENT, PluginCapability.BACKGROUND_EVENTS),
            requireExplicitCapabilityGrants = true,
            isolatedScriptExecutor = { owner, generation, script, arguments, isCancelled ->
                assertEquals("event.js", owner)
                assertTrue(generation > 0L)
                assertEquals("JSON.stringify(args)", script)
                assertFalse(isCancelled())
                executorPayloads += arguments
                callbackStarted.countDown()
                "null"
            },
            pluginBackgroundEventsFactory = { owner, generation, grants, isCurrent ->
                PluginBackgroundEventAccess(owner, generation, grants, isCurrent, bus)
            },
        )
        host.registerInstalledPackage(definition)
        host.grantCapabilities("event.js", setOf(PluginCapability.EVENT, PluginCapability.BACKGROUND_EVENTS))
        host.enable("event.js", manual = true)

        bus.dispatch(ScheduledTaskEvents.NOTIFICATION_POSTED, "com.example.sender", 1234L)
        assertTrue(callbackStarted.await(5, TimeUnit.SECONDS))
        val payload = JSONObject(executorPayloads.single())
        assertEquals(
            setOf("eventKey", "sourcePackageName", "timestamp"),
            payload.keys().asSequence().toSet(),
        )
        assertEquals(ScheduledTaskEvents.NOTIFICATION_POSTED, payload.getString("eventKey"))
        assertEquals("com.example.sender", payload.getString("sourcePackageName"))
        assertEquals(1234L, payload.getLong("timestamp"))

        host.revokeCapabilities("event.js", setOf(PluginCapability.EVENT, PluginCapability.BACKGROUND_EVENTS))
        bus.dispatch(ScheduledTaskEvents.NOTIFICATION_POSTED, "com.example.sender", 9999L)
        Thread.sleep(100L)
        assertEquals(1, executorPayloads.size)
    }
}
