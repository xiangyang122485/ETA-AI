package io.github.mangi.eta.plugin

import io.github.mangi.eta.agent.scheduler.PluginBackgroundEventBus
import io.github.mangi.eta.agent.scheduler.ScheduledTaskEvents
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.Rule

class EtapBackgroundEventBoundaryRegressionTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `event script first use loads and repeated script path is rejected`() {
        val loaded = EtapPackageLoader.load(archive(listOf("com.example.first" to "events/first.js")))
        assertEquals(1, loaded.backgroundEvents.size)
        assertEquals("void 0", loaded.backgroundEvents.single().script)

        val duplicateScript = assertThrows(IllegalArgumentException::class.java) {
            EtapPackageLoader.load(
                archive(
                    listOf(
                        "com.example.first" to "events/same.js",
                        "com.example.second" to "events/same.js",
                    ),
                ),
            )
        }
        assertEquals("ETAP_BACKGROUND_EVENT_SCRIPT_DUPLICATE", duplicateScript.message)
    }

    @Test
    fun `loader rejects declarations beyond per event key subscription limit`() {
        val failure = assertThrows(IllegalArgumentException::class.java) {
            EtapPackageLoader.load(
                archive((1..5).map { "com.example.app$it" to "events/$it.js" }),
            )
        }
        assertEquals("ETAP_BACKGROUND_EVENT_SUBSCRIPTION_LIMIT_EXCEEDED", failure.message)
    }

    @Test
    fun `notification source package matching is case sensitive`() {
        val bus = PluginBackgroundEventBus(
            bindingGate = { _, _ -> true },
            failureHandler = { _, _, _ -> },
        )
        val access = PluginBackgroundEventAccess(
            ownerId = "events.case",
            activationGenerationValue = 1L,
            grantedCapabilities = { setOf(PluginCapability.BACKGROUND_EVENTS) },
            isCurrent = { true },
            registry = bus,
        )
        val delivered = CountDownLatch(1)
        access.subscribe(ScheduledTaskEvents.NOTIFICATION_POSTED, "Com.Example.App") { delivered.countDown() }

        bus.dispatch(ScheduledTaskEvents.NOTIFICATION_POSTED, "com.example.app", 1_000L)

        assertFalse(delivered.await(250, TimeUnit.MILLISECONDS))
        access.close()
    }

    private fun archive(events: List<Pair<String, String>>): java.io.File =
        temporaryFolder.newFile("events-${System.nanoTime()}.etap").also { file ->
            ZipOutputStream(file.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("manifest.json"))
                zip.write(
                    JSONObject()
                        .put(
                            "manifest",
                            JSONObject()
                                .put("id", "events.boundary")
                                .put("name", "Event boundary")
                                .put("version", "1.0.0")
                                .put("runtime", "JS")
                                .put("capabilities", JSONArray().put(PluginCapability.EVENT)
                                    .put(PluginCapability.BACKGROUND_EVENTS)),
                        )
                        .put(
                            "scheduler",
                            JSONObject().put(
                                "version",
                                1,
                            ).put(
                                "events",
                                JSONArray().also { declarations ->
                                    events.forEach { (packageName, scriptPath) ->
                                        declarations.put(
                                            JSONObject()
                                                .put("eventKey", ScheduledTaskEvents.NOTIFICATION_POSTED)
                                                .put("sourcePackageName", packageName)
                                                .put("script", scriptPath),
                                        )
                                    }
                                },
                            ),
                        )
                        .toString()
                        .toByteArray(Charsets.UTF_8),
                )
                zip.closeEntry()
                events.map { it.second }.distinct().forEach { scriptPath ->
                    zip.putNextEntry(ZipEntry(scriptPath))
                    zip.write("void 0".toByteArray(Charsets.UTF_8))
                    zip.closeEntry()
                }
            }
        }
}
