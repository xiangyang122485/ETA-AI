package io.github.mangi.eta.plugin

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * stopAll 之后、插件未重新启用时，disable / setSafeMode 仍必须撤销 surviveHostStop 的持久 lease。
 *
 * 独立文件：PluginHostTest 正被 task 63 持续编辑，这里不复用其宿主脚手架，避免覆盖他人改动。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PluginHostTerminalLeaseRevokeTest {

    private class Recorder {
        val revoked = AtomicInteger()
        val latch = CountDownLatch(1)
    }

    private fun builtin(id: String) = PluginManifest(
        id = id,
        name = id,
        version = "1.0.0",
        runtime = PluginRuntime.BUILTIN,
        defaultEnabled = true,
        essential = false,
        requires = emptySet(),
        capabilities = setOf(PluginCapability.EXECUTION_ENVIRONMENT, PluginCapability.TERMINAL),
        maxCrashes = 1,
    )

    private fun hostFor(
        id: String,
        profileId: String,
        store: PluginStateStore = MemoryPluginStateStore(),
    ): PluginHost {
        val host = PluginHost(store, PluginCapability.all)
        val contribution = ExecutionEnvironmentContribution(
            id = "android",
            label = "Android profile provider",
            shellPayload = { "sh" },
            terminalProfiles = listOf(
                TerminalProfileContribution(
                    id = profileId,
                    label = profileId,
                    executionEnvironmentId = "android",
                    kind = TerminalProfileKind.ANDROID_NATIVE,
                    workingDirectoryPolicy = TerminalWorkingDirectoryPolicy.ANDROID_IDENTITY_WORKSPACE,
                ),
            ),
        )
        host.register(builtin(id), object : EtaPlugin {
            override fun enable(context: PluginContext) {
                context.contribute(ExtensionPoints.EXECUTION_ENVIRONMENTS, contribution)
            }
        })
        return host
    }

    private fun registerDurableLease(host: PluginHost, profileId: String): Recorder {
        val binding = host.terminalProfileBindings(profileId)
        assertNotNull(binding)
        val recorder = Recorder()
        assertNotNull(
            host.registerTerminalProfileProcess(binding!!, surviveHostStop = true) {
                recorder.revoked.incrementAndGet()
                recorder.latch.countDown()
            },
        )
        return recorder
    }

    @Test
    fun `disable after host stop revokes durable terminal profile leases without restart`() {
        val id = "test.lease.disable"
        val profileId = "durable-disable"
        val store = MemoryPluginStateStore()
        val host = hostFor(id, profileId, store)
        assertEquals(listOf(id), host.startAll().enabled)
        val recorder = registerDurableLease(host, profileId)

        host.stopAll()
        assertEquals("host stop must keep durable leases alive", 1L, recorder.latch.count)
        assertEquals(0, recorder.revoked.get())
        val generationBeforeDisable = store.profileGeneration(id)

        host.disable(id)
        assertTrue("disable must revoke durable leases even when the host already stopped", recorder.latch.await(5, TimeUnit.SECONDS))
        assertEquals(1, recorder.revoked.get())
        assertEquals("disable must advance profileGeneration exactly once", generationBeforeDisable + 1L, store.profileGeneration(id))
    }

    @Test
    fun `safe mode after host stop revokes durable terminal profile leases without restart`() {
        val id = "test.lease.safe-mode"
        val profileId = "durable-safe-mode"
        val store = MemoryPluginStateStore()
        val host = hostFor(id, profileId, store)
        assertEquals(listOf(id), host.startAll().enabled)
        val recorder = registerDurableLease(host, profileId)

        host.stopAll()
        assertEquals("host stop must keep durable leases alive", 1L, recorder.latch.count)
        assertEquals(0, recorder.revoked.get())
        val generationBeforeSafeMode = store.profileGeneration(id)

        host.setSafeMode(true)
        assertTrue("safe mode must revoke durable leases left by a stopped host", recorder.latch.await(5, TimeUnit.SECONDS))
        assertEquals(1, recorder.revoked.get())
        assertEquals("safe mode must advance profileGeneration exactly once", generationBeforeSafeMode + 1L, store.profileGeneration(id))
    }

    @Test
    fun `host stop followed by restart keeps durable terminal profile leases active`() {
        val id = "test.lease.restart"
        val profileId = "durable-restart"
        val store = MemoryPluginStateStore()
        val host = hostFor(id, profileId, store)
        assertEquals(listOf(id), host.startAll().enabled)
        val recorder = registerDurableLease(host, profileId)

        host.stopAll()
        assertEquals(1L, recorder.latch.count)

        host.startAll()
        assertEquals("normal stop-start must not revoke durable leases", 1L, recorder.latch.count)
        assertEquals(0, recorder.revoked.get())

        val generationBeforeDisable = store.profileGeneration(id)
        host.disable(id)
        assertTrue("explicit disable still revokes durable leases after restart", recorder.latch.await(5, TimeUnit.SECONDS))
        assertEquals(1, recorder.revoked.get())
        assertEquals("disable must advance profileGeneration exactly once", generationBeforeDisable + 1L, store.profileGeneration(id))
    }
}
