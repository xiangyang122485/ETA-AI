package io.github.mangi.eta.plugin

import android.app.Application
import android.os.PowerManager
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.data.datastore.SettingsDataStore
import io.github.mangi.eta.data.db.EtaDatabase
import io.github.mangi.eta.data.model.ScheduledTask
import io.github.mangi.eta.data.model.ScheduledTaskCapabilities
import io.github.mangi.eta.data.repository.ProviderRepository
import io.github.mangi.eta.data.repository.ScheduledTaskRepository
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
class PluginMultiInstanceSchedulerIsolationTest {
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
    fun tearDown() {
        EtaDatabase.closeForTests()
    }

    @Test
    fun `disabling one same implementation owner revokes only its scheduled tasks`() = runBlocking {
        val ownerA = "demo.shared.scheduler.a"
        val ownerB = "demo.shared.scheduler.b"
        val manifest = PluginManifest(
            id = "demo.shared.scheduler.implementation",
            name = "Shared scheduler implementation",
            version = "1.0.0",
            runtime = PluginRuntime.BUILTIN,
            defaultEnabled = false,
            capabilities = setOf(PluginCapability.SCHEDULER),
        )
        val schedulers = mutableMapOf<String, PluginTaskScheduler>()
        val host = PluginHost(
            store = MemoryPluginStateStore(),
            grantedCapabilities = setOf(PluginCapability.SCHEDULER),
            requireExplicitCapabilityGrants = true,
            pluginTaskSchedulerFactory = { owner, generation, grants, isCurrent ->
                PluginTaskSchedulerAccess(context, owner, generation, grants, isCurrent)
            },
        )
        listOf(ownerA, ownerB).forEach { owner ->
            host.register(PluginInstanceIdentity(owner, manifest.id), manifest, object : EtaPlugin {
                override fun enable(context: PluginContext) {
                    schedulers[owner] = context.scheduler
                }
            })
            host.grantCapabilities(owner, setOf(PluginCapability.SCHEDULER))
        }
        host.enable(ownerA, manual = true)
        host.enable(ownerB, manual = true)
        val taskA = "${ownerA}.task"
        val taskB = "${ownerB}.task"
        val taskCapabilities = ScheduledTaskCapabilities(
            browserTools = false,
            deviceReadTools = false,
            deviceActionTools = false,
            terminalTools = false,
            mcpTools = false,
            guiTools = false,
        )
        schedulers.getValue(ownerA).saveTask(
            ScheduledTask(id = taskA, name = "A", prompt = "A", capabilities = taskCapabilities),
        )
        schedulers.getValue(ownerB).saveTask(
            ScheduledTask(id = taskB, name = "B", prompt = "B", capabilities = taskCapabilities),
        )

        host.disable(ownerA)

        var storedA = ScheduledTaskRepository.getTask(taskA, context)
        val deadline = System.nanoTime() + 3_000_000_000L
        while (storedA?.enabled == true && System.nanoTime() < deadline) {
            delay(10)
            storedA = ScheduledTaskRepository.getTask(taskA, context)
        }
        val storedB = ScheduledTaskRepository.getTask(taskB, context)
        assertFalse(requireNotNull(storedA).enabled)
        assertTrue(requireNotNull(storedB).enabled)
        assertEquals(listOf(taskB), schedulers.getValue(ownerB).listTasks().map { it.id })
        assertEquals("PLUGIN_DISABLED", (runCatching {
            schedulers.getValue(ownerA).listTasks()
        }.exceptionOrNull() as PluginException).code)
        host.disable(ownerB)
    }
}
