package io.github.mangi.eta.plugin

import android.content.Context
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.runtime.AgentRuntimeRunExecutor
import java.io.ByteArrayInputStream
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class IsolatedQuickJsAcceptanceTest {
    @Test
    fun installedEtapAuthorizationRevocationAndStaleGenerationReachProductionConsumer() {
        EtaKernel.shutdown()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val archive = context.assets.open(DEMO_ARCHIVE).use { it.readBytes() }
        assertTrue("the repository ETAP archive must be packaged in the APK", archive.isNotEmpty())
        assertNotNull(EtaKernel.install(context))
        var installed = false
        try {
            val manifest = EtaKernel.installEtapPackage(ByteArrayInputStream(archive))
            installed = true
            assertEquals(PLUGIN_ID, manifest.id)
            val host = requireNotNull(EtaKernel.pluginHost())
            assertTrue(host.explicitlyGrantedCapabilities(PLUGIN_ID).isEmpty())
            assertTrue(EtaKernel.agentToolBindings(host).none { it.contribution.name == TOOL_NAME })

            host.grantCapabilities(PLUGIN_ID, manifest.capabilities)
            host.enable(PLUGIN_ID, manual = true)
            val binding = requireNotNull(EtaKernel.agentToolBindings(host).singleOrNull {
                it.contribution.name == TOOL_NAME
            })
            val token = UUID.randomUUID().toString()
            val raw = execute(host, binding, JSONObject().put("text", token).toString())
            val output = JSONObject(raw.content)
            assertTrue("the real ETAP result must reach the production tool consumer", output.getBoolean("ok"))
            assertEquals(token.uppercase(), output.getString("uppercase"))
            assertEquals(raw, AgentRuntimeRunExecutor.commitPluginToolResult(binding.modelName, binding, raw, host))

            host.disable(PLUGIN_ID)
            host.enable(PLUGIN_ID, manual = true)
            val fresh = requireNotNull(EtaKernel.agentToolBindings(host).singleOrNull {
                it.contribution.name == TOOL_NAME
            })
            assertTrue(fresh.activationGeneration > binding.activationGeneration)
            assertNull(EtaKernel.executeAgentTool(
                AgentModelClient.ToolCall(UUID.randomUUID().toString(), binding.modelName, "{}"),
                binding,
                source = host,
            ))
            val rejected = AgentRuntimeRunExecutor.commitPluginToolResult(binding.modelName, binding, raw, host)
            assertEquals("PLUGIN_TOOL_UNAVAILABLE", JSONObject(rejected.content).getString("code"))
            assertFalse(token in rejected.content)

            host.revokeCapabilities(PLUGIN_ID, setOf(PluginCapability.AGENT_TOOLS))
            assertTrue(host.explicitlyGrantedCapabilities(PLUGIN_ID).isEmpty())
            assertEquals(PluginHost.PluginState.DISABLED, host.status().single { it.id == PLUGIN_ID }.state)
        } finally {
            try {
                if (installed) EtaKernel.uninstallEtapPackage(PLUGIN_ID)
            } finally {
                EtaKernel.shutdown()
            }
        }
    }

    @Test
    fun isolatedServiceDeathIsAttributedAndDoesNotFallbackToHostRuntime() {
        EtaKernel.shutdown()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val archive = context.assets.open(DEMO_ARCHIVE).use { it.readBytes() }
        assertNotNull(EtaKernel.install(context))
        var installed = false
        val calls = Executors.newSingleThreadExecutor()
        try {
            val manifest = EtaKernel.installEtapPackage(ByteArrayInputStream(archive))
            installed = true
            val host = requireNotNull(EtaKernel.pluginHost())
            host.grantCapabilities(PLUGIN_ID, manifest.capabilities)
            host.enable(PLUGIN_ID, manual = true)
            val binding = requireNotNull(EtaKernel.agentToolBindings(host).singleOrNull {
                it.contribution.name == TOOL_NAME
            })
            val before = servicePids(context)
            val pending = calls.submit<Throwable?> {
                runCatching {
                    IsolatedQuickJsRunner.evaluate(
                        context,
                        PLUGIN_ID,
                        binding.activationGeneration,
                        "while (true) {}",
                        "{}",
                    )
                }.exceptionOrNull()
            }
            val process = awaitNewIsolatedService(context, before)
            assertNotEqualsUid(context, process.uid)
            killObservedService(context, process)
            val failure = pending.get(10, TimeUnit.SECONDS)
            assertEquals("SERVICE_DIED", (failure as? PluginException)?.code)
            assertEquals(PluginHost.PluginState.ENABLED, host.status().single { it.id == PLUGIN_ID }.state)

            val result = execute(host, binding, "{\"text\":\"isolated retry\"}")
            assertTrue(JSONObject(result.content).getBoolean("ok"))
            assertEquals(PluginHost.PluginState.ENABLED, host.status().single { it.id == PLUGIN_ID }.state)
        } finally {
            calls.shutdownNow()
            try {
                if (installed) EtaKernel.uninstallEtapPackage(PLUGIN_ID)
            } finally {
                EtaKernel.shutdown()
            }
        }
    }

    private fun execute(
        host: PluginHost,
        binding: EtaKernel.AgentToolBinding,
        arguments: String,
    ): AgentModelClient.ToolResult = requireNotNull(EtaKernel.executeAgentTool(
        AgentModelClient.ToolCall(UUID.randomUUID().toString(), binding.modelName, arguments),
        binding,
        source = host,
    ))

    private data class IsolatedProcess(val pid: Int, val uid: String)

    private fun servicePids(context: Context): Set<Int> = isolatedProcesses(context).mapTo(mutableSetOf()) { it.pid }

    private fun awaitNewIsolatedService(context: Context, before: Set<Int>): IsolatedProcess {
        val deadline = SystemClock.uptimeMillis() + 5_000L
        while (SystemClock.uptimeMillis() < deadline) {
            isolatedProcesses(context).firstOrNull { it.pid !in before }?.let { return it }
            SystemClock.sleep(50L)
        }
        throw AssertionError("the installed APK did not start its isolated QuickJS service")
    }

    private fun isolatedProcesses(context: Context): List<IsolatedProcess> {
        val processName = "${context.packageName}:plugin_js"
        val descriptor = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(
            "ps -A -o PID,UID,NAME | awk -v prefix=\"$processName\" '\$3 == prefix || index(\$3, prefix \":\") == 1 { print \$1, \$2 }'",
        )
        return ParcelFileDescriptor.AutoCloseInputStream(descriptor).bufferedReader().use { reader ->
            reader.lineSequence().mapNotNull { line ->
                val columns = line.trim().split(Regex("\\s+"))
                if (columns.size < 2) return@mapNotNull null
                val pid = columns[0].toIntOrNull() ?: return@mapNotNull null
                IsolatedProcess(pid, columns[1])
            }.toList()
        }
    }

    private fun assertNotEqualsUid(context: Context, uid: String) {
        assertTrue("service must execute under an isolated UID: $uid", uid != context.applicationInfo.uid.toString())
        assertTrue("service UID should be Android isolated", uid.contains("_i") || (uid.toIntOrNull() ?: 0) >= 90_000)
    }

    private fun killObservedService(context: Context, process: IsolatedProcess) {
        assertTrue(isolatedProcesses(context).any { it == process })
        val descriptor = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand("kill -9 ${process.pid}")
        ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { it.readBytes() }
    }

    private companion object {
        const val DEMO_ARCHIVE = "eta-demo-kit.etap"
        const val PLUGIN_ID = "eta.demo.kit"
        const val TOOL_NAME = "demo_text_stats"
    }
}
