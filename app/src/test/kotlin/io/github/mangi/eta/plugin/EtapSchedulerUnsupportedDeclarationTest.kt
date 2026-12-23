package io.github.mangi.eta.plugin

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import io.github.mangi.eta.agent.scheduler.ScheduledTaskEvents
import io.github.mangi.eta.data.db.EtaDatabase
import java.io.File
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class EtapSchedulerUnsupportedDeclarationTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val previousCrashHandler = Thread.getDefaultUncaughtExceptionHandler()
    private lateinit var context: Context
    private lateinit var state: SharedPreferencesPluginStateStore

    @Before
    fun setUp() {
        EtaKernel.shutdown()
        EtaDatabase.closeForTests()
        val app = RuntimeEnvironment.getApplication()
        val namespace = UUID.randomUUID().toString()
        val filesRoot = temporaryFolder.newFolder("kernel-files")
        context = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = filesRoot
            override fun getSharedPreferences(name: String, mode: Int) =
                app.getSharedPreferences("$namespace-$name", mode)
        }
        state = SharedPreferencesPluginStateStore(context)
        requireNotNull(EtaKernel.install(context, PluginCompositionSpec(base = emptyList())))
    }

    @After
    fun tearDown() {
        EtaKernel.shutdown()
        Thread.setDefaultUncaughtExceptionHandler(previousCrashHandler)
        EtaDatabase.closeForTests()
    }

    @Test
    fun `static event task is persisted and revoked with its activation generation`() = runBlocking {
        val host = requireNotNull(EtaKernel.pluginHost())
        val ownerId = "test.etap.scheduler.lifecycle"
        val archive = archive(ownerId, hasTasks = true, declaresScheduler = true, hasEvents = true,
            eventKey = ScheduledTaskEvents.POWER_CONNECTED)
        val manifest = archive.inputStream().use { EtaKernel.installEtapPackage(it) }
        assertEquals(ownerId, manifest.id)
        host.grantCapabilities(ownerId, setOf(PluginCapability.SCHEDULER, PluginCapability.EVENT, PluginCapability.BACKGROUND_EVENTS))
        host.enable(ownerId, manual = true)
        val task = EtaDatabase.get(context).scheduledTaskDao().tasksForPlugin(ownerId).single()
        assertEquals(ownerId, task.pluginOwnerId)
        host.disable(ownerId)
        withTimeout(5_000) {
            while (EtaDatabase.get(context).scheduledTaskDao().tasksForPlugin(ownerId).single().enabled) {
                delay(10)
            }
        }
    }

    @Test
    fun `static tasks rebind after restart and reject unauthorized replacement`() = runBlocking {
        val ownerId = "test.etap.scheduler.cleanup"
        val eventKey = ScheduledTaskEvents.POWER_CONNECTED
        val capabilities = setOf(PluginCapability.SCHEDULER, PluginCapability.EVENT, PluginCapability.BACKGROUND_EVENTS)
        val first = archive(
            ownerId,
            hasTasks = true,
            declaresScheduler = true,
            hasEvents = true,
            eventKey = eventKey,
            taskId = "fixture.task.v1",
        )
        val manifest = first.inputStream().use { EtaKernel.installEtapPackage(it) }
        var host = requireNotNull(EtaKernel.pluginHost())
        host.grantCapabilities(ownerId, capabilities)
        host.enable(ownerId, manual = true)
        val dao = EtaDatabase.get(context).scheduledTaskDao()
        val firstTask = dao.tasksForPlugin(ownerId).single()
        val firstGeneration = firstTask.pluginActivationGeneration

        EtaKernel.shutdown()
        requireNotNull(EtaKernel.install(context, PluginCompositionSpec(base = emptyList())))
        host = requireNotNull(EtaKernel.pluginHost())
        val restoredTask = dao.tasksForPlugin(ownerId).single()
        assertTrue(requireNotNull(restoredTask.pluginActivationGeneration) > requireNotNull(firstGeneration))
        assertTrue(restoredTask.enabled)
        assertEquals("fixture.task.v1", restoredTask.id)

        val replacement = archive(
            ownerId,
            hasTasks = true,
            declaresScheduler = true,
            hasEvents = true,
            eventKey = eventKey,
            taskId = "fixture.task.v2",
            version = "2.0.0",
        )
        val replacementFailure = assertThrows(PluginException::class.java) {
            EtaKernel.replaceEtapPackage(replacement.inputStream())
        }
        assertEquals("ETAP_UPDATE_CONFIRMATION_REQUIRED", replacementFailure.code)
        assertEquals("fixture.task.v1", dao.tasksForPlugin(ownerId).single().id)

        assertTrue(EtaKernel.uninstallEtapPackage(ownerId))
        assertTrue(dao.tasksForPlugin(ownerId).isEmpty())
        assertEquals(ownerId, manifest.id)
    }

    @Test
    fun `empty static tasks preserve the independent background events contract`() =
        verifyArchives(hasTasks = false)

    private fun verifyArchives(hasTasks: Boolean) = runBlocking {
        val host = requireNotNull(EtaKernel.pluginHost())
        val dao = EtaDatabase.get(context).scheduledTaskDao()
        val tasksBefore = dao.allTasks()
        val eventKey = ScheduledTaskEvents.POWER_CONNECTED
        val event = EtapBackgroundEventDefinition(eventKey, "void 0", null)

        for (declaresScheduler in listOf(false, true)) {
            for (hasEvents in listOf(false, true)) {
                for (hasSchedulerGrant in listOf(false, true)) {
                    val ownerId = "test.etap.scheduler-$declaresScheduler-$hasEvents-$hasSchedulerGrant"
                    val grants = if (hasSchedulerGrant) setOf(PluginCapability.SCHEDULER) else emptySet()
                    // Rejected packages cannot be granted through the host; seed a pre-existing grant instead.
                    state.setGrantedCapabilities(ownerId, grants)
                    assertEquals(ownerId, grants, host.explicitlyGrantedCapabilities(ownerId))
                    val archive = archive(ownerId, hasTasks, declaresScheduler, hasEvents, eventKey)
                    val expectedError = when {
                        hasTasks -> "ETAP_SCHEDULER_TASKS_UNSUPPORTED"
                        declaresScheduler -> "ETAP_CAPABILITY_PAYLOAD_MISMATCH"
                        else -> null
                    }

                    if (expectedError != null) {
                        val loadFailure = assertThrows(ownerId, IllegalArgumentException::class.java) {
                            EtapPackageLoader.load(archive)
                        }
                        assertEquals(ownerId, expectedError, loadFailure.message)
                        val installFailure = assertThrows(ownerId, IllegalArgumentException::class.java) {
                            archive.inputStream().use { EtaKernel.installEtapPackage(it) }
                        }
                        assertEquals(ownerId, expectedError, installFailure.message)
                        assertTrue(ownerId, host.status().none { it.id == ownerId })
                    } else {
                        val loaded = EtapPackageLoader.load(archive)
                        assertTrue(ownerId, loaded.schedulerTasks.isEmpty())
                        assertEquals(ownerId, if (hasEvents) listOf(event) else emptyList(), loaded.backgroundEvents)
                        assertEquals(loaded.manifest, archive.inputStream().use { EtaKernel.installEtapPackage(it) })
                        if (hasEvents) {
                            val denied = assertThrows(ownerId, PluginException::class.java) {
                                host.enable(ownerId, manual = true)
                            }
                            assertEquals(ownerId, "CAPABILITY_DENIED", denied.code)
                            host.grantCapabilities(ownerId, setOf(PluginCapability.EVENT, PluginCapability.BACKGROUND_EVENTS))
                            host.enable(ownerId, manual = true)
                            assertEquals(
                                ownerId,
                                listOf(ownerId to event),
                                host.activeExtensionsWithOwner(ExtensionPoints.BACKGROUND_EVENT_SUBSCRIPTIONS)
                                    .filter { it.first == ownerId },
                            )
                        }
                    }
                    assertEquals("$ownerId must not change persisted tasks", tasksBefore, dao.allTasks())
                }
            }
        }
    }

    private fun archive(
        ownerId: String,
        hasTasks: Boolean,
        declaresScheduler: Boolean,
        hasEvents: Boolean,
        eventKey: String,
        taskId: String = "fixture.task",
        version: String = "1.0.0",
    ): File {
        val capabilities = JSONArray()
        if (declaresScheduler) capabilities.put(PluginCapability.SCHEDULER)
        if (hasEvents) capabilities.put(PluginCapability.EVENT).put(PluginCapability.BACKGROUND_EVENTS)
        if (capabilities.length() == 0) capabilities.put(PluginCapability.PROMPT)
        val manifest = JSONObject()
            .put("id", ownerId)
            .put("name", "ETAP scheduler fixture")
            .put("version", version)
            .put("runtime", "JS")
            .put("capabilities", capabilities)
        val tasks = JSONArray()
        if (hasTasks) {
            tasks.put(
                JSONObject().put("taskId", taskId).put("name", "Fixture task")
                    .put("prompt", "Fixture prompt").put("eventKey", eventKey),
            )
        }
        val events = JSONArray()
        if (hasEvents) events.put(JSONObject().put("eventKey", eventKey).put("script", "events/background.js"))
        val contents = JSONObject().put("manifest", manifest).put(
            "scheduler",
            JSONObject().put("version", 1).put("tasks", tasks).put("events", events),
        )
        if (!declaresScheduler && !hasEvents) {
            contents.put("promptSegments", JSONArray().put(JSONObject().put("id", "fixture.prompt").put("text", "Fixture")))
        }
        return temporaryFolder.newFile("$ownerId-$version-$taskId.etap").also { file ->
            ZipOutputStream(file.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("manifest.json"))
                zip.write(contents.toString().toByteArray(Charsets.UTF_8))
                zip.closeEntry()
                if (hasEvents) {
                    zip.putNextEntry(ZipEntry("events/background.js"))
                    zip.write("void 0".toByteArray(Charsets.UTF_8))
                    zip.closeEntry()
                }
            }
        }
    }
}
