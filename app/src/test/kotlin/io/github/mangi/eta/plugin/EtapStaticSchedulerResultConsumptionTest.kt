package io.github.mangi.eta.plugin

import android.app.Application
import android.content.Context
import android.os.PowerManager
import io.github.mangi.eta.agent.runtime.ipc.AgentEvent
import io.github.mangi.eta.agent.runtime.ipc.AgentRuntimeWire
import io.github.mangi.eta.agent.scheduler.ScheduledTaskEvents
import io.github.mangi.eta.agent.scheduler.ScheduledTaskRunner
import io.github.mangi.eta.agent.scheduler.ScheduledTaskRuntime
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.data.datastore.SettingsDataStore
import io.github.mangi.eta.data.db.EtaDatabase
import io.github.mangi.eta.data.model.Model
import io.github.mangi.eta.data.model.OpenAiCompatibleProviderSetting
import io.github.mangi.eta.data.model.ScheduledTaskRunStatus
import io.github.mangi.eta.data.repository.ProviderRepository
import io.github.mangi.eta.data.repository.ScheduledTaskRepository
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class EtapStaticSchedulerResultConsumptionTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val context: Context get() = RuntimeEnvironment.getApplication()
    private var host: PluginHost? = null

    @After
    fun tearDown() {
        runBlocking {
            host?.let { runCatching { it.disable(OWNER_ID) } }
            val deadline = System.nanoTime() + 5_000_000_000L
            while (ScheduledTaskRunner.activeTaskIds.value.isNotEmpty() && System.nanoTime() < deadline) {
                delay(10)
            }
            delay(50)
            EtaDatabase.closeForTests()
            context.deleteDatabase("eta.db")
        }
    }

    @Test
    fun `real ETAP event task reaches runtime and commits delivered result`() = runBlocking {
        EtaDatabase.closeForTests()
        context.deleteDatabase("eta.db")
        Prefs.initLocal(context)
        SettingsDataStore.init(context)
        ScheduledTaskRepository.init(context)
        ProviderRepository.init(context)
        shadowOf(context.getSystemService(PowerManager::class.java))
            .setIgnoringBatteryOptimizations(context.packageName, true)

        val model = Model(
            id = "etap-static-scheduler-model-row",
            modelId = "etap-static-scheduler-model",
            displayName = "ETAP scheduler fixture model",
        )
        ProviderRepository.addProvider(
            OpenAiCompatibleProviderSetting(
                id = "etap-static-scheduler-provider",
                name = "ETAP scheduler fixture provider",
                baseUrl = "https://example.invalid/v1",
                apiKey = "fixture-key",
                models = listOf(model),
            ),
        )

        val runtime = RecordingRuntime()
        val schedulers = mutableListOf<PluginTaskSchedulerAccess>()
        lateinit var activeHost: PluginHost
        activeHost = PluginHost(
            store = MemoryPluginStateStore(),
            grantedCapabilities = setOf(PluginCapability.SCHEDULER, PluginCapability.EVENT, PluginCapability.BACKGROUND_EVENTS),
            requireExplicitCapabilityGrants = true,
            isolatedScriptExecutor = { _, _, _, _, _ -> "{}" },
            pluginTaskSchedulerFactory = { owner, generation, grants, isCurrent ->
                PluginTaskSchedulerAccess(
                    context = context,
                    ownerId = owner,
                    activationGenerationValue = generation,
                    grantedCapabilities = grants,
                    isCurrent = isCurrent,
                    runtime = runtime,
                    isBindingActive = { activeHost.isActiveSchedulerTask(owner, generation) },
                ).also(schedulers::add)
            },
            pluginBackgroundEventsFactory = { owner, generation, grants, isCurrent ->
                PluginBackgroundEventAccess(owner, generation, grants, isCurrent)
            },
        )
        host = activeHost
        val loaded = EtapPackageLoader.load(staticEventArchive())
        activeHost.registerInstalledPackage(loaded)
        activeHost.startAll()
        activeHost.grantCapabilities(
            OWNER_ID,
            setOf(PluginCapability.SCHEDULER, PluginCapability.EVENT, PluginCapability.BACKGROUND_EVENTS),
        )
        activeHost.enable(OWNER_ID, manual = true)

        val generation = requireNotNull(activeHost.activationGeneration(OWNER_ID))
        val scheduler = schedulers.single()
        val persisted = scheduler.listTasks().single()
        assertEquals(generation, persisted.pluginActivationGeneration)
        assertEquals(OWNER_ID, persisted.pluginOwnerId)
        val configured = scheduler.saveTask(persisted.copy(modelId = model.id))
        assertTrue(configured.enabled)

        ScheduledTaskRunner.onEventFired(
            context = context,
            eventKey = ScheduledTaskEvents.POWER_CONNECTED,
            isPluginBindingActive = { owner, taskGeneration ->
                activeHost.isActiveSchedulerTask(owner, taskGeneration)
            },
            runtime = runtime,
        )

        val run = withTimeout(10_000) {
            while (true) {
                ScheduledTaskRepository.listRuns(configured.id, context = context)
                    .firstOrNull { it.id == runtime.runId.get() && it.status == ScheduledTaskRunStatus.DELIVERED }
                    ?.let { return@withTimeout it }
                delay(10)
            }
            error("unreachable")
        }
        assertEquals("EVENT", run.triggerSource.name)
        assertEquals("Scheduled event result", runtime.result.get())
        assertEquals(ScheduledTaskRunStatus.DELIVERED,
            ScheduledTaskRepository.getTask(configured.id, context)?.lastStatus)
        assertEquals(generation, ScheduledTaskRepository.getTask(configured.id, context)?.pluginActivationGeneration)
        assertNotNull(runtime.request.get())

        activeHost.disable(OWNER_ID)
        val completedRunId = runtime.runId.get()
        ScheduledTaskRunner.onEventFired(
            context = context,
            eventKey = ScheduledTaskEvents.POWER_CONNECTED,
            isPluginBindingActive = { owner, taskGeneration ->
                activeHost.isActiveSchedulerTask(owner, taskGeneration)
            },
            runtime = runtime,
        )
        assertFalse(activeHost.isEnabled(OWNER_ID))
        assertEquals(completedRunId, runtime.runId.get())
    }

    private fun staticEventArchive(): File {
        val task = JSONObject()
            .put("taskId", TASK_ID)
            .put("name", "ETAP event task")
            .put("prompt", "Consume the connected event")
            .put("eventKey", ScheduledTaskEvents.POWER_CONNECTED)
        val manifest = JSONObject()
            .put("id", OWNER_ID)
            .put("name", "ETAP scheduler fixture")
            .put("version", "1.0.0")
            .put("runtime", "JS")
            .put("defaultEnabled", false)
            .put("maxCrashes", 1)
            .put("capabilities", JSONArray()
                .put(PluginCapability.SCHEDULER)
                .put(PluginCapability.EVENT)
                .put(PluginCapability.BACKGROUND_EVENTS))
        val packageJson = JSONObject()
            .put("manifest", manifest)
            .put("scheduler", JSONObject()
                .put("version", 1)
                .put("tasks", JSONArray().put(task))
                .put("events", JSONArray().put(JSONObject()
                    .put("eventKey", ScheduledTaskEvents.POWER_CONNECTED).put("script", "events/background.js"))))
        return temporaryFolder.newFile("static-task.etap").also { archive ->
            ZipOutputStream(archive.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("manifest.json"))
                zip.write(packageJson.toString().toByteArray(Charsets.UTF_8))
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("events/background.js"))
                zip.write("void 0".toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }
    }

    private class RecordingRuntime : ScheduledTaskRuntime {
        val request = AtomicReference<AgentRuntimeWire.RunRequest?>()
        val runId = AtomicReference<String?>()
        val result = AtomicReference<String?>()

        override fun run(
            request: AgentRuntimeWire.RunRequest,
            onEvent: (AgentEvent) -> Unit,
        ): AgentRuntimeWire.RunResult {
            this.request.set(request)
            runId.set(request.runId)
            result.set("Scheduled event result")
            return AgentRuntimeWire.RunResult(request.runId, ok = true, content = "Scheduled event result")
        }

        override fun cancel(runId: String): Boolean = true
    }

    private companion object {
        const val OWNER_ID = "test.etap.static-scheduler.result"
        const val TASK_ID = "static-event-task"
    }
}
