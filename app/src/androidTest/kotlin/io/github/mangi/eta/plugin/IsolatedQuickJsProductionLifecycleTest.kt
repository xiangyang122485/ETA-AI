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
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class IsolatedQuickJsProductionLifecycleTest {
    @Test
    fun installedToolRevocationServiceDeathAndFreshGeneration() {
        EtaKernel.shutdown()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val id = "device.test.quickjs.${UUID.randomUUID()}"
        val worker = Executors.newSingleThreadExecutor()
        val hostPid = Process.myPid()
        var installed = false
        try {
            EtaKernel.install(context)
            val host = requireNotNull(EtaKernel.pluginHost())
            assertEquals(id, EtaKernel.installEtapPackage(archive(id)).id)
            installed = true
            val grants = setOf(PluginCapability.AGENT_TOOLS)
            fun status() = host.status().single { it.id == id }
            fun binding() = EtaKernel.agentToolBindings().single { it.ownerId == id }
            fun start(binding: EtaKernel.AgentToolBinding, token: String, hold: Boolean = false) =
                worker.submit<AgentModelClient.ToolResult> { requireNotNull(execute(binding, token, hold)) }

            host.grantCapabilities(id, grants)
            host.enable(id, manual = true)
            val first = binding()
            val oldToken = UUID.randomUUID().toString()
            val firstBaseline = processes(context)
            val firstCall = start(first, oldToken)
            val firstService = awaitNewProcess(context, firstBaseline)
            val oldResult = firstCall.get(10, TimeUnit.SECONDS)
            awaitExit(context, firstService)
            assertClean(oldToken, publish(first, oldResult))

            val revokeBaseline = processes(context)
            val revokedCall = start(first, UUID.randomUUID().toString(), hold = true)
            val revokedService = awaitNewProcess(context, revokeBaseline)
            assertFalse("the package script must be in flight at revocation", revokedCall.isDone)
            host.revokeCapabilities(id, grants)
            assertEquals("PLUGIN_DISABLED", payload(revokedCall.get(5, TimeUnit.SECONDS)).getString("code"))
            awaitExit(context, revokedService)
            assertTrue(host.explicitlyGrantedCapabilities(id).isEmpty())
            assertEquals(PluginHost.PluginState.DISABLED, status().state)
            assertEquals(0, status().crashCount)

            host.grantCapabilities(id, grants)
            host.enable(id, manual = true)
            val beforeDeath = binding()
            assertTrue(beforeDeath.activationGeneration > first.activationGeneration)
            assertNull(execute(first, oldToken))
            val rejected = publish(first, oldResult)
            assertEquals("PLUGIN_TOOL_UNAVAILABLE", payload(rejected).getString("code"))
            assertFalse(oldToken in rejected.content)

            val deathBaseline = processes(context)
            val dyingCall = start(beforeDeath, UUID.randomUUID().toString(), hold = true)
            val dyingService = awaitNewProcess(context, deathBaseline)
            // The OS can publish the PID before the service connection callback sends the request.
            SystemClock.sleep(300L)
            assertFalse("the package script must be in flight at service death", dyingCall.isDone)
            killObservedProcess(context, dyingService)
            val failure = dyingCall.get(5, TimeUnit.SECONDS)
            awaitExit(context, dyingService)
            assertEquals("PLUGIN_TOOL_FAILED", payload(failure).getString("code"))
            assertTrue(failure.content, "SERVICE_DIED" in payload(failure).getString("message"))
            assertEquals(PluginHost.PluginState.CRASHED, status().state)
            assertEquals(1, status().crashCount)
            val crash = host.lastCrash().orEmpty()
            assertTrue(crash, crash.startsWith("$id: PluginException:") && "SERVICE_DIED" in crash)
            assertEquals(hostPid, Process.myPid())

            host.enable(id, manual = true)
            val fresh = binding()
            assertTrue(fresh.activationGeneration > beforeDeath.activationGeneration)
            assertNull(execute(beforeDeath, oldToken))
            val freshToken = UUID.randomUUID().toString()
            val freshBaseline = processes(context)
            val freshCall = start(fresh, freshToken)
            val freshService = awaitNewProcess(context, freshBaseline)
            assertNotEquals(dyingService.pid, freshService.pid)
            assertClean(freshToken, publish(fresh, freshCall.get(10, TimeUnit.SECONDS)))
            awaitExit(context, freshService)
            assertEquals(PluginHost.PluginState.ENABLED, status().state)
            assertEquals(0, status().crashCount)
        } finally {
            try {
                if (installed) assertTrue(EtaKernel.uninstallEtapPackage(id))
            } finally {
                try {
                    worker.shutdownNow()
                    assertTrue("production tool worker did not exit", worker.awaitTermination(5, TimeUnit.SECONDS))
                } finally {
                    EtaKernel.shutdown()
                }
            }
        }
    }

    private fun execute(binding: EtaKernel.AgentToolBinding, token: String, hold: Boolean = false) =
        EtaKernel.executeAgentTool(
            AgentModelClient.ToolCall(
                UUID.randomUUID().toString(),
                binding.modelName,
                JSONObject().put("token", token).put("hold", hold).toString(),
            ),
            binding,
        )

    private fun publish(binding: EtaKernel.AgentToolBinding, raw: AgentModelClient.ToolResult): AgentModelClient.ToolResult {
        val recorded = mutableListOf<AgentModelClient.ToolResult>()
        val result = AgentRuntimeRunExecutor.recordPluginToolResultIfCurrent(binding.modelName, binding, raw) {
            recorded.add(it)
        }
        assertEquals(listOf(result), recorded)
        return result
    }

    private fun payload(result: AgentModelClient.ToolResult) = JSONObject(result.content)

    private fun assertClean(token: String, result: AgentModelClient.ToolResult) {
        val json = payload(result)
        assertTrue(result.content, json.getBoolean("ok"))
        assertEquals(token, json.getString("token"))
        assertTrue("the fresh request must not see globals from an older request", json.getBoolean("clean"))
    }

    private data class ServiceProcess(val pid: Int, val uid: Int)

    private fun processes(context: Context): Set<ServiceProcess> {
        val name = "${context.packageName}:plugin_js"
        return shell("ps -A -o PID,UID,NAME").lineSequence().mapNotNull { line ->
            val columns = line.trim().split(Regex("\\s+"), limit = 3)
            val processName = columns.getOrNull(2) ?: return@mapNotNull null
            if (processName != name && !processName.startsWith("$name:")) return@mapNotNull null
            ServiceProcess(columns[0].toInt(), columns[1].toInt())
        }.toSet()
    }

    private fun awaitNewProcess(context: Context, before: Set<ServiceProcess>): ServiceProcess {
        val deadline = SystemClock.uptimeMillis() + 5_000L
        while (SystemClock.uptimeMillis() < deadline) {
            val started = processes(context) - before
            if (started.isNotEmpty()) {
                val service = started.single()
                assertNotEquals("isolated service PID: $service", Process.myPid(), service.pid)
                assertNotEquals("isolated service UID: $service", context.applicationInfo.uid, service.uid)
                assertTrue("Android isolated UID: $service", service.uid % 100_000 in 90_000..99_999)
                return service
            }
            SystemClock.sleep(25L)
        }
        throw AssertionError("the production tool did not start a new isolated service")
    }

    private fun awaitExit(context: Context, service: ServiceProcess) {
        val deadline = SystemClock.uptimeMillis() + 5_000L
        while (SystemClock.uptimeMillis() < deadline) {
            if (service !in processes(context)) return
            SystemClock.sleep(25L)
        }
        throw AssertionError("isolated service $service did not exit")
    }

    private fun killObservedProcess(context: Context, service: ServiceProcess) {
        assertTrue("target no longer matches the observed isolated service: $service", service in processes(context))
        val output = shell("kill -9 ${service.pid} 2>&1; printf '\\nkill_status=%s\\n' \$?")
        assertEquals("test device must allow a signal to the observed isolated PID: $output", "kill_status=0", output.trim().lineSequence().last())
    }

    private fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
        InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command),
    ).bufferedReader().use { it.readText() }

    private fun archive(id: String): ByteArrayInputStream {
        val tool = "quickjs_lifecycle_probe"
        val schema = JSONObject().put("type", "function").put("function", JSONObject()
            .put("name", tool)
            .put("description", "Isolated QuickJS lifecycle probe")
            .put("parameters", JSONObject().put("type", "object").put("properties", JSONObject())))
        val manifest = JSONObject().put("manifest", JSONObject()
            .put("id", id)
            .put("name", "Isolated QuickJS lifecycle probe")
            .put("version", "1.0.0")
            .put("runtime", "JS")
            .put("defaultEnabled", false)
            .put("capabilities", JSONArray().put(PluginCapability.AGENT_TOOLS)))
            .put("tools", JSONArray().put(JSONObject()
                .put("name", tool)
                .put("risk", PluginToolRisk.READ_ONLY.name)
                .put("schema", schema)
                .put("script", "tools/probe.js")))
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            fun entry(path: String, text: String) {
                zip.putNextEntry(ZipEntry(path))
                zip.write(text.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
            entry("manifest.json", manifest.toString())
            entry("tools/probe.js", """
                var clean = typeof previousProbeToken === 'undefined';
                var previousProbeToken = args.token;
                if (args.hold) { while (true) {} }
                var until = Date.now() + 1500;
                while (Date.now() < until) {}
                ({ok: true, token: args.token, clean: clean})
            """.trimIndent())
        }
        return ByteArrayInputStream(output.toByteArray())
    }
}
