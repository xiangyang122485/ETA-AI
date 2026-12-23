package io.github.mangi.eta.plugin

import android.app.Application
import android.os.PowerManager
import io.github.mangi.eta.agent.scheduler.ScheduledTaskRunner
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.data.datastore.SettingsDataStore
import io.github.mangi.eta.data.db.EtaDatabase
import io.github.mangi.eta.data.model.Model
import io.github.mangi.eta.data.model.OpenAiCompatibleProviderSetting
import io.github.mangi.eta.data.model.ScheduledTask
import io.github.mangi.eta.data.model.ScheduledTaskCapabilities
import io.github.mangi.eta.data.model.ScheduledTaskSchedule
import io.github.mangi.eta.data.model.ScheduledTaskTriggerKind
import io.github.mangi.eta.data.repository.ProviderRepository
import io.github.mangi.eta.data.repository.ScheduledTaskRepository
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SchedulerPersistentLeaseLifecycleTest {
    private val context get() = RuntimeEnvironment.getApplication()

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
    }

    @After
    fun tearDown() = runBlocking {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (ScheduledTaskRunner.activeTaskIds.value.isNotEmpty() && System.nanoTime() < deadline) {
            delay(20)
        }
        EtaDatabase.closeForTests()
    }

    @Test
    fun hostStopPreservesLeaseButDisableAndAlarmReachFinalDatabaseDisable() = runBlocking {
        val fixture = fixture()
        val taskId = "persistent-stop-${System.nanoTime()}"
        val task = fixture.scheduler.saveTask(task(taskId, fixture.model.id))
        val generation = fixture.generation

        fixture.host.stopAll()
        assertTrue(requireNotNull(ScheduledTaskRepository.getTask(taskId, context)).enabled)
        ScheduledTaskRunner.onAlarmFired(context)
        assertTrue(
            "Host stop should preserve the persistent task until explicit disable",
            requireNotNull(ScheduledTaskRepository.getTask(taskId, context)).enabled,
        )

        fixture.host.disable(fixture.ownerId)
        awaitUntil { ScheduledTaskRepository.getTask(taskId, context)?.enabled == false }
        ScheduledTaskRunner.onAlarmFired(context)

        val finalTask = requireNotNull(ScheduledTaskRepository.getTask(taskId, context))
        assertFalse(finalTask.enabled)
        assertEquals(generation, task.pluginActivationGeneration)
        assertEquals(fixture.ownerId, finalTask.pluginOwnerId)
        assertEquals(generation, finalTask.pluginActivationGeneration)
    }

    @Test
    fun safeModeAndCrashThresholdPersistDisableAndInvalidateOldGeneration() = runBlocking {
        val safeMode = fixture()
        val safeTaskId = "persistent-safe-${System.nanoTime()}"
        safeMode.scheduler.saveTask(task(safeTaskId, safeMode.model.id))
        safeMode.host.setSafeMode(true)
        awaitUntil { ScheduledTaskRepository.getTask(safeTaskId, context)?.enabled == false }
        assertFalse(safeMode.host.isEnabled(safeMode.ownerId))
        assertPluginDisabled(safeMode.scheduler, safeTaskId)

        val crash = fixture(maxCrashes = 1)
        val crashTaskId = "persistent-crash-${System.nanoTime()}"
        crash.scheduler.saveTask(task(crashTaskId, crash.model.id))
        val oldGeneration = crash.generation
        crash.host.recordCrash(crash.ownerId, oldGeneration, IllegalStateException("threshold"))
        awaitUntil { ScheduledTaskRepository.getTask(crashTaskId, context)?.enabled == false }
        assertFalse(crash.host.isEnabled(crash.ownerId))
        assertPluginDisabled(crash.scheduler, crashTaskId)

        val staleScheduler = crash.scheduler
        crash.host.enable(crash.ownerId, manual = true)
        assertNotEquals(oldGeneration, crash.generation)
        val staleTrigger = runCatching { staleScheduler.triggerTask(crashTaskId) }.exceptionOrNull()
        assertTrue(staleTrigger is PluginException)
        assertEquals("PLUGIN_DISABLED", (staleTrigger as PluginException).code)
    }

    private suspend fun assertPluginDisabled(scheduler: PluginTaskScheduler, taskId: String) {
        val failure = runCatching { scheduler.triggerTask(taskId) }.exceptionOrNull()
        assertTrue(failure is PluginException)
        assertEquals("PLUGIN_DISABLED", (failure as PluginException).code)
    }

    private suspend fun awaitUntil(condition: suspend () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!condition()) {
            if (System.nanoTime() >= deadline) error("condition not satisfied")
            delay(20)
        }
    }

    private suspend fun fixture(maxCrashes: Int = 5): Fixture {
        val fixtureId = System.nanoTime().toString()
        val model = Model(
            id = "persistent-lease-model-row-$fixtureId",
            modelId = "persistent-lease-model-$fixtureId",
            displayName = "Persistent lease fixture model",
        )
        ProviderRepository.addProvider(
            OpenAiCompatibleProviderSetting(
                id = "persistent-lease-provider-$fixtureId",
                name = "Persistent lease fixture provider-$fixtureId",
                baseUrl = "https://example.invalid/v1",
                apiKey = "fixture-key",
                models = listOf(model),
            ),
        )
        val ownerId = "persistent.lease.plugin.${System.nanoTime()}"
        val grants = setOf(PluginCapability.SCHEDULER)
        val schedulers = mutableListOf<PluginTaskScheduler>()
        lateinit var host: PluginHost
        host = PluginHost(
            store = MemoryPluginStateStore(),
            grantedCapabilities = grants,
            requireExplicitCapabilityGrants = true,
            pluginTaskSchedulerFactory = { owner, generation, capabilities, isCurrent ->
                PluginTaskSchedulerAccess(
                    context = context,
                    ownerId = owner,
                    activationGenerationValue = generation,
                    grantedCapabilities = capabilities,
                    isCurrent = isCurrent,
                    isBindingActive = { host.isActiveSchedulerTask(owner, generation) },
                )
            },
        )
        host.register(
            PluginManifest(
                id = ownerId,
                name = ownerId,
                version = "1.0.0",
                runtime = PluginRuntime.BUILTIN,
                defaultEnabled = false,
                capabilities = grants,
                maxCrashes = maxCrashes,
            ),
            object : EtaPlugin {
                override fun enable(context: PluginContext) {
                    schedulers += context.scheduler
                }
            },
        )
        host.grantCapabilities(ownerId, grants)
        host.enable(ownerId, manual = true)
        return Fixture(host, ownerId, schedulers, model)
    }

    private fun task(id: String, modelId: String) = ScheduledTask(
        id = id,
        name = id,
        prompt = "persistent lease lifecycle",
        modelId = modelId,
        schedule = ScheduledTaskSchedule(
            kind = ScheduledTaskTriggerKind.ONCE,
            triggerAtEpochMs = System.currentTimeMillis() + TimeUnit.HOURS.toMillis(1),
        ),
        capabilities = ScheduledTaskCapabilities(
            browserTools = false,
            deviceReadTools = false,
            deviceActionTools = false,
            terminalTools = false,
            mcpTools = false,
            guiTools = false,
        ),
    )

    private class Fixture(
        val host: PluginHost,
        val ownerId: String,
        private val schedulers: MutableList<PluginTaskScheduler>,
        val model: Model,
    ) {
        val scheduler: PluginTaskScheduler get() = schedulers.last()
        val generation: Long get() = host.activationGeneration(ownerId) ?: error("generation missing")
    }
}
