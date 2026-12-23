package io.github.mangi.eta.plugin

import android.app.Application
import android.os.PowerManager
import io.github.mangi.eta.agent.runtime.ipc.AgentEvent
import io.github.mangi.eta.agent.runtime.ipc.AgentRuntimeWire
import io.github.mangi.eta.agent.scheduler.PluginBackgroundEventBus
import io.github.mangi.eta.agent.scheduler.ScheduledTaskEvents
import io.github.mangi.eta.agent.scheduler.ScheduledTaskRunner
import io.github.mangi.eta.agent.scheduler.ScheduledTaskRuntime
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.data.datastore.SettingsDataStore
import io.github.mangi.eta.data.db.EtaDatabase
import io.github.mangi.eta.data.model.Model
import io.github.mangi.eta.data.model.OpenAiCompatibleProviderSetting
import io.github.mangi.eta.data.model.ScheduledTaskRunStatus
import io.github.mangi.eta.data.model.ScheduledTaskTriggerKind
import io.github.mangi.eta.data.model.ScheduledTaskTriggerSource
import io.github.mangi.eta.data.repository.ProviderRepository
import io.github.mangi.eta.data.repository.ScheduledTaskRepository
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class EtapStaticEventSchedulerLifecycleTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val context get() = RuntimeEnvironment.getApplication()
    private val runtime = HeldResultRuntime()
    private val leases = mutableMapOf<String, PluginTaskSchedulerAccess>()
    private lateinit var host: PluginHost
    private lateinit var events: PluginBackgroundEventBus

    @Before
    fun setUp() {
        EtaDatabase.closeForTests()
        context.deleteDatabase("eta.db")
        Prefs.initLocal(context)
        SettingsDataStore.init(context)
        ScheduledTaskRepository.init(context)
        ProviderRepository.init(context)
        shadowOf(context.getSystemService(PowerManager::class.java))
            .setIgnoringBatteryOptimizations(context.packageName, true)
        events = PluginBackgroundEventBus(
            bindingGate = { owner, generation -> host.isActiveSchedulerTask(owner, generation) },
            failureHandler = { owner, generation, failure -> host.recordCrash(owner, generation, failure) },
        )
        host = PluginHost(
            store = MemoryPluginStateStore(),
            grantedCapabilities = grants,
            requireExplicitCapabilityGrants = true,
            isolatedScriptExecutor = { _, _, _, _, _ -> "{}" },
            pluginTaskSchedulerFactory = { owner, generation, capabilities, isCurrent ->
                PluginTaskSchedulerAccess(context, owner, generation, capabilities, isCurrent, runtime) {
                    host.isActiveSchedulerTask(owner, generation)
                }.also { leases[owner] = it }
            },
            pluginBackgroundEventsFactory = { owner, generation, capabilities, isCurrent ->
                PluginBackgroundEventAccess(owner, generation, capabilities, isCurrent, events)
            },
        )
        host.startAll()
    }

    @After
    fun tearDown() = runBlocking {
        runtime.release.countDown()
        try {
            if (::host.isInitialized) host.stopAll()
            awaitUntil { taskIds.none(ScheduledTaskRunner::isTaskRunning) }
        } finally {
            EtaDatabase.closeForTests()
            context.deleteDatabase("eta.db")
        }
        Unit
    }

    @Test
    fun `scheduler capability revocation cancels the old event run and rejects its late success`() =
        verifyRevocation(
            revoke = { host.revokeCapabilities(OWNER, setOf(PluginCapability.SCHEDULER)) },
            recover = { host.grantCapabilities(OWNER, setOf(PluginCapability.SCHEDULER)) },
        )

    @Test
    fun `safe mode cancels the old event run and rejects its late success`() =
        verifyRevocation(
            revoke = { host.setSafeMode(true) },
            recover = { host.setSafeMode(false) },
        )

    @Test
    fun `crash threshold cancels the old event run and rejects its late success`() =
        verifyRevocation(revoke = { generation ->
            host.recordCrash(OWNER, generation, IllegalStateException("scheduler fixture crash"))
            assertEquals(PluginHost.PluginState.CRASHED, host.status().single { it.id == OWNER }.state)
        })

    @Test
    fun `another ETAP scheduler lease cannot see or trigger an owned event task`() = runBlocking {
        val ownerLease = install(OWNER, TASK)
        val otherLease = install(OTHER_OWNER, OTHER_TASK)
        assertEquals(listOf(TASK), ownerLease.listTasks().map { it.id })
        assertEquals(listOf(OTHER_TASK), otherLease.listTasks().map { it.id })
        assertEquals(PluginTaskScheduler.TriggerResult.NOT_FOUND, otherLease.triggerTask(TASK))
        assertFalse(ScheduledTaskRunner.isTaskRunning(TASK))
        assertTrue(ScheduledTaskRepository.listRuns(TASK, context = context).isEmpty())

        val otherBefore = otherLease.listTasks().single()
        host.revokeCapabilities(OWNER, setOf(PluginCapability.SCHEDULER))
        awaitUntil { task()?.enabled == false }
        assertTrue(host.isActiveSchedulerTask(OTHER_OWNER, otherLease.activationGeneration))
        assertEquals(otherBefore, otherLease.listTasks().single())
    }

    private fun verifyRevocation(revoke: (Long) -> Unit, recover: () -> Unit = {}) = runBlocking {
        val model = Model(id = "etap-event-model-row", modelId = "etap-event-model", displayName = "Event fixture")
        ProviderRepository.addProvider(
            OpenAiCompatibleProviderSetting(
                id = "etap-event-lifecycle-provider",
                name = "ETAP event lifecycle fixture",
                baseUrl = "https://example.invalid/v1",
                apiKey = "fixture-key",
                models = listOf(model),
            ),
        )
        val oldLease = install(OWNER, TASK)
        val oldGeneration = requireNotNull(host.activationGeneration(OWNER))
        val original = oldLease.listTasks().single()
        assertEquals(OWNER, original.pluginOwnerId)
        assertEquals(oldGeneration, original.pluginActivationGeneration)
        assertEquals(ScheduledTaskTriggerKind.EVENT, original.schedule.kind)
        assertNull(original.nextRunAt)
        oldLease.saveTask(original.copy(modelId = model.id))

        firePowerConnected()
        val oldRunId = withTimeout(WAIT_MS) { runtime.started.await() }
        assertEquals(ScheduledTaskRunStatus.RUNNING, ScheduledTaskRepository.getRun(oldRunId, context)?.status)

        revoke(oldGeneration)
        assertEquals(oldRunId, withTimeout(WAIT_MS) { runtime.cancelled.await() })
        assertFalse(host.isActiveSchedulerTask(OWNER, oldGeneration))
        assertLeaseRevoked(oldLease)
        awaitUntil { task()?.enabled == false }
        val disabled = requireNotNull(task())
        assertEquals(oldGeneration, disabled.pluginActivationGeneration)

        // Recheck event admission with no active execution, so overlap cannot hide a stale launch.
        runtime.release.countDown()
        awaitUntil { !ScheduledTaskRunner.isTaskRunning(TASK) }
        val cancelled = requireNotNull(ScheduledTaskRepository.getRun(oldRunId, context))
        assertEquals(ScheduledTaskRunStatus.CANCELLED, cancelled.status)
        assertEquals(ScheduledTaskTriggerSource.EVENT, cancelled.triggerSource)
        assertFalse(cancelled.notified)
        assertEquals(disabled, task())
        firePowerConnected()
        assertFalse(ScheduledTaskRunner.isTaskRunning(TASK))
        assertEquals(1, runtime.invocationCount.get())
        assertEquals(listOf(cancelled), ScheduledTaskRepository.listRuns(TASK, context = context))

        recover()
        host.enable(OWNER, manual = true)
        val current = requireNotNull(task())
        val currentGeneration = requireNotNull(host.activationGeneration(OWNER))
        assertTrue(currentGeneration > oldGeneration)
        assertTrue(current.enabled)
        assertEquals(OWNER, current.pluginOwnerId)
        assertEquals(currentGeneration, current.pluginActivationGeneration)
        assertLeaseRevoked(oldLease)

        // Force the liveness callback to pass to exercise the persisted generation check itself.
        val lateCommit = ScheduledTaskRepository.recordRunFinished(
            run = cancelled.copy(status = ScheduledTaskRunStatus.DELIVERED, summary = HeldResultRuntime.OUTPUT),
            advanceSchedule = false,
            rescheduleAlarm = false,
            context = context,
            expectedPluginOwnerId = OWNER,
            expectedPluginActivationGeneration = oldGeneration,
            isCurrentBinding = { true },
        )
        assertNull(lateCommit)
        assertEquals(current, task())
        assertEquals(cancelled, ScheduledTaskRepository.getRun(oldRunId, context))
    }

    private suspend fun assertLeaseRevoked(lease: PluginTaskSchedulerAccess) {
        val failure = runCatching { lease.triggerTask(TASK) }.exceptionOrNull() as? PluginException
        assertEquals("PLUGIN_DISABLED", failure?.code)
    }

    private suspend fun task() = ScheduledTaskRepository.getTask(TASK, context)

    private suspend fun firePowerConnected() {
        ScheduledTaskRunner.onEventFired(
            context = context,
            eventKey = ScheduledTaskEvents.POWER_CONNECTED,
            eventRegistry = events,
            isPluginBindingActive = host::isActiveSchedulerTask,
            runtime = runtime,
        )
    }

    private fun install(owner: String, taskId: String): PluginTaskSchedulerAccess {
        host.registerInstalledPackage(EtapPackageLoader.load(eventArchive(owner, taskId)))
        host.grantCapabilities(owner, grants)
        host.enable(owner, manual = true)
        return leases.getValue(owner)
    }

    private fun eventArchive(owner: String, taskId: String): File {
        val manifest = JSONObject()
            .put("id", owner)
            .put("name", "ETAP scheduler lifecycle fixture")
            .put("version", "1.0.0")
            .put("runtime", "JS")
            .put("defaultEnabled", false)
            .put("maxCrashes", 1)
            .put("capabilities", JSONArray().also { array -> grants.forEach { array.put(it) } })
        val eventKey = ScheduledTaskEvents.POWER_CONNECTED
        val definition = JSONObject().put("taskId", taskId).put("name", taskId)
            .put("prompt", "Handle the power connection event").put("eventKey", eventKey)
        val subscription = JSONObject().put("eventKey", eventKey).put("script", "events/background.js")
        val contents = JSONObject().put("manifest", manifest).put(
            "scheduler",
            JSONObject().put("version", 1).put("tasks", JSONArray().put(definition))
                .put("events", JSONArray().put(subscription)),
        )
        return temporaryFolder.newFile("$taskId.etap").also { archive ->
            ZipOutputStream(archive.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("manifest.json"))
                zip.write(contents.toString().toByteArray(Charsets.UTF_8))
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("events/background.js"))
                zip.write("void 0".toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }
    }

    private suspend fun awaitUntil(condition: suspend () -> Boolean) {
        withTimeout(WAIT_MS) {
            while (!condition()) delay(10)
        }
    }

    private class HeldResultRuntime : ScheduledTaskRuntime {
        val invocationCount = AtomicInteger()
        val started = CompletableDeferred<String>()
        val cancelled = CompletableDeferred<String>()
        val release = CountDownLatch(1)

        override fun run(request: AgentRuntimeWire.RunRequest, onEvent: (AgentEvent) -> Unit): AgentRuntimeWire.RunResult {
            invocationCount.incrementAndGet()
            started.complete(request.runId)
            check(release.await(30, TimeUnit.SECONDS)) { "Event runtime was not released" }
            return AgentRuntimeWire.RunResult(request.runId, ok = true, content = OUTPUT)
        }

        override fun cancel(runId: String): Boolean {
            cancelled.complete(runId)
            return true
        }

        companion object {
            const val OUTPUT = "Late scheduler success"
        }
    }

    private companion object {
        const val OWNER = "test.etap.scheduler.event-lifecycle"
        const val OTHER_OWNER = "test.etap.scheduler.event-other"
        const val TASK = "event-lifecycle-task"
        const val OTHER_TASK = "event-other-task"
        const val WAIT_MS = 10_000L
        val taskIds = listOf(TASK, OTHER_TASK)
        val grants = setOf(PluginCapability.SCHEDULER, PluginCapability.EVENT, PluginCapability.BACKGROUND_EVENTS)
    }
}
