package io.github.mangi.eta.plugin

import android.app.Application
import android.os.PowerManager
import io.github.mangi.eta.agent.runtime.ipc.AgentEvent
import io.github.mangi.eta.agent.runtime.ipc.AgentRuntimeWire
import io.github.mangi.eta.agent.scheduler.ScheduledTaskReportedOutcome
import io.github.mangi.eta.agent.scheduler.ScheduledTaskRunReportRegistry
import io.github.mangi.eta.agent.scheduler.ScheduledTaskRunner
import io.github.mangi.eta.agent.scheduler.ScheduledTaskRuntime
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.data.datastore.SettingsDataStore
import io.github.mangi.eta.data.db.EtaDatabase
import io.github.mangi.eta.data.model.Model
import io.github.mangi.eta.data.model.OpenAiCompatibleProviderSetting
import io.github.mangi.eta.data.model.ScheduledTask
import io.github.mangi.eta.data.model.ScheduledTaskCapabilities
import io.github.mangi.eta.data.model.ScheduledTaskDeliveryMode
import io.github.mangi.eta.data.model.ScheduledTaskRunStatus
import io.github.mangi.eta.data.model.ScheduledTaskSessionMode
import io.github.mangi.eta.data.repository.ProviderRepository
import io.github.mangi.eta.data.repository.ScheduledTaskRepository
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
class PluginTaskSchedulerTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val runtimes = mutableListOf<ControlledRuntime>()

    @Before
    fun setUp() {
        EtaDatabase.closeForTests()
        context.deleteDatabase("eta.db")
        Prefs.initLocal(context)
        SettingsDataStore.init(context)
        ScheduledTaskRepository.init(context)
        ProviderRepository.init(context)
        // 视为已加入电池优化白名单，走静默执行分支，避免静态 ExecutionLeaseRegistry/FGS 残留。
        val powerManager = context.getSystemService(PowerManager::class.java)
        shadowOf(powerManager).setIgnoringBatteryOptimizations(context.packageName, true)
    }

    @After
    fun tearDown() = runBlocking {
        runtimes.forEach { it.release.countDown() }
        val deadline = System.nanoTime() + 5_000_000_000L
        while (ScheduledTaskRunner.activeTaskIds.value.isNotEmpty() && System.nanoTime() < deadline) {
            delay(20)
        }
        // 取消后的 NonCancellable 持久化在 completion 回调里异步收敛，给一次短暂缓冲再关库。
        delay(100)
        EtaDatabase.closeForTests()
    }

    @Test
    fun enabledPluginCreatesOwnedTaskAndDisableRevokesItsSchedule() = runBlocking {
        EtaDatabase.closeForTests()
        ScheduledTaskRepository.init(context)
        val ownerId = "scheduler.plugin"
        val grants = setOf(PluginCapability.SCHEDULER)
        lateinit var scheduler: PluginTaskScheduler
        val host = PluginHost(
            store = MemoryPluginStateStore(),
            grantedCapabilities = grants,
            requireExplicitCapabilityGrants = true,
            pluginTaskSchedulerFactory = { owner, generation, grantedCapabilities, isCurrent ->
                PluginTaskSchedulerAccess(context, owner, generation, grantedCapabilities, isCurrent)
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
            ),
            object : EtaPlugin {
                override fun enable(context: PluginContext) {
                    scheduler = context.scheduler
                }
            },
        )
        host.grantCapabilities(ownerId, grants)
        host.enable(ownerId, manual = true)
        val generation = host.activationGeneration(ownerId) ?: error("plugin generation missing")
        val denied = runCatching {
            scheduler.saveTask(ScheduledTask(id = "plugin-denied", name = "Denied", prompt = "Denied"))
        }.exceptionOrNull()
        assertTrue(denied is IllegalArgumentException)
        assertTrue(denied!!.message!!.contains("SCHEDULER_TASK_CAPABILITY_DENIED"))
        val eventDenied = runCatching {
            scheduler.saveTask(
                ScheduledTask(
                    id = "plugin-event-denied",
                    name = "Event denied",
                    prompt = "Do not receive notification text",
                    schedule = io.github.mangi.eta.data.model.ScheduledTaskSchedule(
                        kind = io.github.mangi.eta.data.model.ScheduledTaskTriggerKind.EVENT,
                        eventKey = "notification_posted",
                    ),
                    capabilities = ScheduledTaskCapabilities(
                        browserTools = false,
                        deviceReadTools = false,
                        deviceActionTools = false,
                        terminalTools = false,
                        mcpTools = false,
                        guiTools = false,
                    ),
                ),
            )
        }.exceptionOrNull()
        assertTrue(eventDenied is IllegalArgumentException)
        assertTrue(eventDenied!!.message!!.contains("SCHEDULER_EVENT_CAPABILITY_DENIED"))

        val taskId = "plugin-task-${UUID.randomUUID()}"
        val task = scheduler.saveTask(
            ScheduledTask(
                id = taskId,
                name = "Plugin check",
                prompt = "Check plugin-owned state",
                capabilities = ScheduledTaskCapabilities(
                    browserTools = false,
                    deviceReadTools = false,
                    deviceActionTools = false,
                    terminalTools = false,
                    mcpTools = false,
                    guiTools = false,
                ),
            ),
        )

        assertEquals(ownerId, task.pluginOwnerId)
        assertEquals(generation, task.pluginActivationGeneration)
        assertTrue(task.enabled)

        host.stopAll()
        assertTrue(ScheduledTaskRepository.getTask(taskId, context)!!.enabled)
        host.disable(ownerId)
        val deadline = System.nanoTime() + 3_000_000_000L
        var stored = ScheduledTaskRepository.getTask(taskId, context)
        while (stored?.enabled == true && System.nanoTime() < deadline) {
            delay(10)
            stored = ScheduledTaskRepository.getTask(taskId, context)
        }

        assertNotNull(stored)
        assertFalse(stored!!.enabled)
        assertEquals(ownerId, stored.pluginOwnerId)
        assertEquals(generation, stored.pluginActivationGeneration)
        val failure = runCatching { scheduler.listTasks() }.exceptionOrNull()
        assertTrue(failure is PluginException)
        assertEquals("PLUGIN_DISABLED", (failure as PluginException).code)
    }

    @Test
    fun schedulerHostDefaultsRemainIdleWithoutPlugins() = runBlocking {
        ScheduledTaskRunner.onEventFired(context, "unhandled_host_event")
        assertTrue(ScheduledTaskRunner.activeTaskIds.value.isEmpty())
        assertTrue(ScheduledTaskRepository.allTasks(context).isEmpty())
    }

    @Test
    fun safeModeAndCrashThresholdRevokeSchedulerAccess() = runBlocking {
        val model = seedModel()
        val safeModeFixture = createFixture(controlledRuntime())
        safeModeFixture.scheduler.saveTask(pluginTask("safe-mode-task", model.id, "safe mode"))
        safeModeFixture.host.setSafeMode(true)
        assertFalse(safeModeFixture.host.isEnabled(safeModeFixture.ownerId))
        val safeModeFailure = runCatching { safeModeFixture.scheduler.listTasks() }.exceptionOrNull()
        assertTrue(safeModeFailure is PluginException)
        assertEquals("PLUGIN_DISABLED", (safeModeFailure as PluginException).code)

        val crashFixture = createFixture(controlledRuntime(), maxCrashes = 1)
        val crashScheduler = crashFixture.scheduler
        crashScheduler.saveTask(pluginTask("crash-threshold-task", model.id, "crash threshold"))
        crashFixture.host.recordCrash(crashFixture.ownerId, IllegalStateException("threshold"))
        assertFalse(crashFixture.host.isEnabled(crashFixture.ownerId))
        val crashFailure = runCatching { crashScheduler.triggerTask("crash-threshold-task") }.exceptionOrNull()
        assertTrue(crashFailure is PluginException)
        assertEquals("PLUGIN_DISABLED", (crashFailure as PluginException).code)
    }

    @Test
    fun pluginTriggerStartsRuntimeRunAndCommitsDeliveredResult() = runBlocking {
        val model = seedModel()
        val runtime = controlledRuntime()
        val fixture = createFixture(runtime)
        val taskId = "plugin-task-${UUID.randomUUID()}"
        val prompt = "Check plugin-owned state"
        val saved = fixture.scheduler.saveTask(pluginTask(taskId, model.id, prompt))
        assertEquals(fixture.generation, saved.pluginActivationGeneration)

        assertEquals(PluginTaskScheduler.TriggerResult.STARTED, fixture.scheduler.triggerTask(taskId))
        assertTrue("runtime run should be entered", runtime.entered.await(10, TimeUnit.SECONDS))
        val request = requireNotNull(runtime.lastRequest)
        val runId = request.runId
        assertTrue(runId.startsWith("sched-"))
        assertEquals(prompt, request.prompt)
        assertEquals("scheduler-plugin-model", request.config.model)
        assertEquals(runId, request.modelSessionId)
        val handoff = requireNotNull(request.handoff)
        assertEquals(AgentRuntimeWire.SCHEDULED_TASK_HANDOFF_SOURCE, handoff.source)
        val adapterPayload = JSONObject(handoff.payload).getJSONObject("adapterPayload")
        assertTrue(adapterPayload.getBoolean("scheduled_task"))
        assertEquals(taskId, adapterPayload.getString("task_id"))
        assertEquals(runId, adapterPayload.getString("run_id"))

        awaitUntil { ScheduledTaskRepository.getRun(runId, context)?.status == ScheduledTaskRunStatus.RUNNING }
        assertEquals(
            ScheduledTaskRunStatus.RUNNING,
            ScheduledTaskRepository.getTask(taskId, context)?.lastStatus,
        )

        runtime.release.countDown()
        awaitUntil(10_000) {
            ScheduledTaskRepository.getRun(runId, context)?.status == ScheduledTaskRunStatus.DELIVERED
        }
        val finishedTask = requireNotNull(ScheduledTaskRepository.getTask(taskId, context))
        assertEquals(ScheduledTaskRunStatus.DELIVERED, finishedTask.lastStatus)
        assertTrue(finishedTask.enabled)
        assertEquals(fixture.ownerId, finishedTask.pluginOwnerId)
        assertEquals(fixture.generation, finishedTask.pluginActivationGeneration)
        val run = requireNotNull(ScheduledTaskRepository.getRun(runId, context))
        assertEquals(ScheduledTaskRunStatus.DELIVERED, run.status)
        assertEquals(fixture.generation, fixture.host.activationGeneration(fixture.ownerId))
        awaitNoActiveTasks()
    }

    @Test
    fun pluginTriggerRecordsNoChangeWhenRuntimeReportsIt() = runBlocking {
        val model = seedModel()
        val runtime = controlledRuntime(reportNoChange = true)
        val fixture = createFixture(runtime)
        val taskId = "plugin-task-${UUID.randomUUID()}"
        val saved = fixture.scheduler.saveTask(
            pluginTask(
                taskId = taskId,
                modelId = model.id,
                prompt = "Watch plugin-owned state",
                deliveryMode = ScheduledTaskDeliveryMode.ON_CHANGE,
            ),
        )
        assertEquals(fixture.generation, saved.pluginActivationGeneration)

        assertEquals(PluginTaskScheduler.TriggerResult.STARTED, fixture.scheduler.triggerTask(taskId))
        assertTrue("runtime run should be entered", runtime.entered.await(10, TimeUnit.SECONDS))
        val runId = requireNotNull(runtime.lastRequest).runId

        runtime.release.countDown()
        awaitUntil(10_000) {
            ScheduledTaskRepository.getRun(runId, context)?.status == ScheduledTaskRunStatus.NO_CHANGE
        }
        val run = requireNotNull(ScheduledTaskRepository.getRun(runId, context))
        assertEquals(ScheduledTaskRunStatus.NO_CHANGE, run.status)
        assertEquals("no change", run.summary)
        assertFalse(run.notified)
        val finishedTask = requireNotNull(ScheduledTaskRepository.getTask(taskId, context))
        assertEquals(ScheduledTaskRunStatus.NO_CHANGE, finishedTask.lastStatus)
        assertTrue(finishedTask.enabled)
        assertEquals(fixture.generation, finishedTask.pluginActivationGeneration)
        awaitNoActiveTasks()
    }

    @Test
    fun staleSchedulerHandleCannotDeleteTaskReboundToNewGeneration() = runBlocking {
        val model = seedModel()
        val fixture = createFixture(controlledRuntime())
        val taskId = "plugin-delete-${UUID.randomUUID()}"
        val firstGenerationTask = fixture.scheduler.saveTask(pluginTask(taskId, model.id, "first generation"))
        val staleScheduler = fixture.scheduler

        fixture.host.disable(fixture.ownerId)
        fixture.host.enable(fixture.ownerId, manual = true)
        val currentScheduler = fixture.scheduler
        val currentTask = currentScheduler.saveTask(firstGenerationTask.copy(enabled = true))
        assertNotEquals(firstGenerationTask.pluginActivationGeneration, currentTask.pluginActivationGeneration)

        val staleDelete = runCatching { staleScheduler.deleteTask(taskId) }.exceptionOrNull()
        assertTrue(staleDelete is PluginException)
        assertEquals(taskId, ScheduledTaskRepository.getTask(taskId, context)?.id)
        assertEquals(currentTask.pluginActivationGeneration, ScheduledTaskRepository.getTask(taskId, context)?.pluginActivationGeneration)
    }

    @Test
    fun leaseClosedAtRunStartCannotSubmitRunningStateWhileHostBindingIsCurrent() = runBlocking {
        val model = seedModel()
        val runtime = controlledRuntime()
        val fixture = createFixture(runtime)
        val taskId = "plugin-close-at-start-${UUID.randomUUID()}"
        fixture.scheduler.saveTask(pluginTask(taskId, model.id, "must not run"))
        val ownerId = fixture.ownerId
        val generation = fixture.generation
        val leaseOpen = AtomicBoolean(true)

        val result = ScheduledTaskRunner.triggerPluginRun(
            context = context,
            taskId = taskId,
            ownerId = ownerId,
            generation = generation,
            isCurrent = { leaseOpen.get() },
            runtime = runtime,
            isBindingActive = {
                // The caller's lease closes at the repository gate, not the Host activation.
                leaseOpen.set(false)
                fixture.host.isActiveSchedulerTask(ownerId, generation)
            },
        )

        assertEquals(ScheduledTaskRunner.ManualTriggerResult.Started, result)
        awaitUntil {
            runtime.entered.count == 0L || ScheduledTaskRepository.listRuns(taskId, context = context)
                .any { it.status == ScheduledTaskRunStatus.CANCELLED }
        }
        assertEquals("the revoked lease must not reach runtime", 1L, runtime.entered.count)
        val task = requireNotNull(ScheduledTaskRepository.getTask(taskId, context))
        assertTrue(fixture.host.isActiveSchedulerTask(ownerId, generation))
        assertTrue(task.enabled)
        assertNull(task.lastStatus)
        assertNull(task.lastRunAt)
        awaitNoActiveTasks()
    }

    @Test
    fun pluginDisableMidRunCancelsAndStaleSuccessCannotTouchNewGeneration() = runBlocking {
        val model = seedModel()
        val runtime = controlledRuntime()
        val fixture = createFixture(runtime)
        val taskId = "plugin-task-${UUID.randomUUID()}"
        val prompt = "Check plugin-owned state"
        val saved = fixture.scheduler.saveTask(pluginTask(taskId, model.id, prompt))
        val generation1 = fixture.generation
        assertEquals(generation1, saved.pluginActivationGeneration)

        assertEquals(PluginTaskScheduler.TriggerResult.STARTED, fixture.scheduler.triggerTask(taskId))
        assertTrue("runtime run should be entered", runtime.entered.await(10, TimeUnit.SECONDS))
        val runId = requireNotNull(runtime.lastRequest).runId
        awaitUntil { ScheduledTaskRepository.getRun(runId, context)?.status == ScheduledTaskRunStatus.RUNNING }
        assertEquals(
            ScheduledTaskRunStatus.RUNNING,
            ScheduledTaskRepository.getTask(taskId, context)?.lastStatus,
        )

        fixture.host.disable(fixture.ownerId)
        assertTrue("runtime cancel should be requested", runtime.cancelCalled.await(5, TimeUnit.SECONDS))
        assertTrue(runtime.cancelCount >= 1)
        awaitUntil { ScheduledTaskRepository.getTask(taskId, context)?.enabled == false }

        val staleScheduler = fixture.scheduler
        fixture.host.enable(fixture.ownerId, manual = true)
        val scheduler2 = fixture.scheduler
        val generation2 = fixture.generation
        assertNotEquals(generation1, generation2)
        val staleTrigger = runCatching { staleScheduler.triggerTask(taskId) }.exceptionOrNull()
        assertTrue(staleTrigger is PluginException)
        assertEquals("PLUGIN_DISABLED", (staleTrigger as PluginException).code)
        val reSaved = scheduler2.saveTask(saved.copy(enabled = true))
        assertEquals(fixture.ownerId, reSaved.pluginOwnerId)
        assertEquals(generation2, reSaved.pluginActivationGeneration)
        assertTrue(reSaved.enabled)
        assertNotNull(reSaved.nextRunAt)

        // 释放被禁用打断的旧执行：runtime 返回成功结果，但旧代际已失效，只能落 CANCELLED 历史。
        runtime.release.countDown()
        awaitUntil(10_000) {
            ScheduledTaskRepository.getRun(runId, context)?.status == ScheduledTaskRunStatus.CANCELLED
        }
        awaitNoActiveTasks()
        delay(150)

        val finalTask = requireNotNull(ScheduledTaskRepository.getTask(taskId, context))
        assertTrue(finalTask.enabled)
        assertEquals(fixture.ownerId, finalTask.pluginOwnerId)
        assertEquals(generation2, finalTask.pluginActivationGeneration)
        assertNotEquals(ScheduledTaskRunStatus.DELIVERED, finalTask.lastStatus)
        assertNull(finalTask.lastStatus)
        assertEquals("", finalTask.lastSummary)
        val runs = ScheduledTaskRepository.listRuns(taskId, context = context)
        assertEquals(listOf(ScheduledTaskRunStatus.CANCELLED), runs.map { it.status })
        assertEquals(ScheduledTaskRunStatus.CANCELLED, ScheduledTaskRepository.getRun(runId, context)?.status)
        assertEquals(generation2, fixture.host.activationGeneration(fixture.ownerId))
    }

    private suspend fun seedModel(): Model {
        val model = Model(
            id = "scheduler-plugin-model-row",
            modelId = "scheduler-plugin-model",
            displayName = "Scheduler fixture model",
        )
        ProviderRepository.addProvider(
            OpenAiCompatibleProviderSetting(
                id = "scheduler-plugin-provider",
                name = "Scheduler fixture provider",
                baseUrl = "https://example.invalid/v1",
                apiKey = "fixture-key",
                models = listOf(model),
            ),
        )
        return model
    }

    private fun controlledRuntime(reportNoChange: Boolean = false): ControlledRuntime =
        ControlledRuntime(reportNoChange).also { runtimes += it }

    private fun pluginTask(
        taskId: String,
        modelId: String,
        prompt: String,
        deliveryMode: ScheduledTaskDeliveryMode = ScheduledTaskDeliveryMode.ALWAYS,
    ): ScheduledTask = ScheduledTask(
        id = taskId,
        name = "Plugin scheduler $taskId",
        prompt = prompt,
        deliveryMode = deliveryMode,
        sessionMode = ScheduledTaskSessionMode.ISOLATED,
        modelId = modelId,
        capabilities = ScheduledTaskCapabilities(
            browserTools = false,
            deviceReadTools = false,
            deviceActionTools = false,
            terminalTools = false,
            mcpTools = false,
            guiTools = false,
        ),
    )

    /**
     * 真实 [PluginHost] + 显式 SCHEDULER 授权。工厂直接返回生产同构的
     * [PluginTaskSchedulerAccess]（仅注入实例级 runtime 与同一真实 Host 的
     * owner + generation 活性判定，生产不传即回落真实 AgentRuntimeClient 与内核判定）；
     * 插件在 enable 时捕获真实 [PluginContext.scheduler]，用例因此始终经过真实
     * access 自己的 saveTask/triggerTask/listTasks 入口，而不是测试重写的 triggerTask。
     */
    private fun createFixture(runtime: ScheduledTaskRuntime, maxCrashes: Int = 5): SchedulerFixture {
        val ownerId = "scheduler.plugin"
        val grants = setOf(PluginCapability.SCHEDULER)
        val schedulers = mutableListOf<PluginTaskScheduler>()
        lateinit var host: PluginHost
        host = PluginHost(
            store = MemoryPluginStateStore(),
            grantedCapabilities = grants,
            requireExplicitCapabilityGrants = true,
            pluginTaskSchedulerFactory = { owner, generation, grantedCapabilities, isCurrent ->
                PluginTaskSchedulerAccess(
                    context = context,
                    ownerId = owner,
                    activationGenerationValue = generation,
                    grantedCapabilities = grantedCapabilities,
                    isCurrent = isCurrent,
                    runtime = runtime,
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
        return SchedulerFixture(host = host, ownerId = ownerId, schedulers = schedulers)
    }

    private suspend fun awaitUntil(
        timeoutMs: Long = 5_000,
        condition: suspend () -> Boolean,
    ) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (!condition()) {
            if (System.nanoTime() > deadline) error("condition not satisfied within ${timeoutMs}ms")
            delay(20)
        }
    }

    private suspend fun awaitNoActiveTasks(timeoutMs: Long = 8_000) {
        awaitUntil(timeoutMs) { ScheduledTaskRunner.activeTaskIds.value.isEmpty() }
    }

    private class SchedulerFixture(
        val host: PluginHost,
        val ownerId: String,
        val schedulers: MutableList<PluginTaskScheduler>,
    ) {
        /** enable 时插件捕获的真实 [PluginContext.scheduler]；重新激活后为新一代 access。 */
        val scheduler: PluginTaskScheduler get() = schedulers.last()

        val generation: Long
            get() = host.activationGeneration(ownerId) ?: error("plugin generation missing")
    }

    private class ControlledRuntime(
        private val reportNoChange: Boolean = false,
    ) : ScheduledTaskRuntime {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val cancelCalled = CountDownLatch(1)
        private val cancelRequests = AtomicInteger()

        @Volatile
        var lastRequest: AgentRuntimeWire.RunRequest? = null

        val cancelCount: Int get() = cancelRequests.get()

        override fun run(
            request: AgentRuntimeWire.RunRequest,
            onEvent: (AgentEvent) -> Unit,
        ): AgentRuntimeWire.RunResult {
            lastRequest = request
            entered.countDown()
            release.await(15, TimeUnit.SECONDS)
            if (reportNoChange) {
                ScheduledTaskRunReportRegistry.record(
                    runId = request.runId,
                    outcome = ScheduledTaskReportedOutcome(
                        outcome = ScheduledTaskReportedOutcome.Outcome.NO_CHANGE,
                        summary = "no change",
                    ),
                )
            }
            return AgentRuntimeWire.RunResult(
                runId = request.runId,
                ok = true,
                content = "scheduler fixture delivered content",
            )
        }

        override fun cancel(runId: String): Boolean {
            cancelRequests.incrementAndGet()
            cancelCalled.countDown()
            return true
        }
    }
}
