package io.github.mangi.eta.plugin

import android.content.Context
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.mangi.eta.agent.mcp.McpRunSnapshot
import io.github.mangi.eta.agent.mcp.McpToolExecutor
import io.github.mangi.eta.agent.mcp.RoutingToolExecutor
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.tool.AgentToolCapabilities
import io.github.mangi.eta.agent.model.provider.AgentProviderClient
import io.github.mangi.eta.agent.model.provider.EndpointKind
import io.github.mangi.eta.agent.model.provider.ProviderCapabilities
import io.github.mangi.eta.agent.model.provider.ProviderEvent
import io.github.mangi.eta.agent.model.provider.ProviderRequest
import io.github.mangi.eta.agent.model.provider.ProviderResponse
import io.github.mangi.eta.agent.runtime.AgentRunCancelledException
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.agent.runtime.AgentRuntimeRunExecutor
import io.github.mangi.eta.agent.tool.AgentLocalTools
import io.github.mangi.eta.core.AndroidAgentLogger
import java.io.ByteArrayInputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class IsolatedQuickJsDeviceTest {
    @Test
    fun repositoryDemoKitToolRunsInIsolatedQuickJsAndStaleBindingsAreRejected() {
        EtaKernel.shutdown()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val sample = context.assets.open(DEMO_KIT_ASSET).use { it.readBytes() }
        assertTrue("the real repository ETAP archive must be available", sample.isNotEmpty())
        assertNotNull(EtaKernel.install(context))
        var packageInstalled = false
        try {
            val manifest = EtaKernel.installEtapPackage(ByteArrayInputStream(sample))
            packageInstalled = true
            assertEquals(DEMO_KIT_ID, manifest.id)
            val host = requireNotNull(EtaKernel.pluginHost())
            assertTrue(host.status().single { it.id == DEMO_KIT_ID }.external)
            assertTrue(host.explicitlyGrantedCapabilities(DEMO_KIT_ID).isEmpty())
            assertTrue(EtaKernel.agentToolBindings(host).none { it.contribution.name == DEMO_TOOL_NAME })

            host.grantCapabilities(DEMO_KIT_ID, manifest.capabilities)
            host.enable(DEMO_KIT_ID, manual = true)
            val binding = requireNotNull(
                EtaKernel.agentToolBindings(host).singleOrNull { it.contribution.name == DEMO_TOOL_NAME },
            )
            assertEquals(DEMO_KIT_ID, binding.ownerId)
            val schemas = EtaKernel.agentToolSchemas(host)
            assertTrue(
                (0 until schemas.length()).any { index ->
                    schemas.optJSONObject(index)?.optJSONObject("function")?.optString("name") == binding.modelName
                },
            )
            assertEquals(DEMO_TOOL_NAME, binding.contribution.name)
            assertEquals("READ_ONLY", binding.contribution.risk.name)
            val productionCatalog = AtomicReference<JSONArray?>()
            val calls = Executors.newSingleThreadExecutor()
            try {
                val input = "  Eta kernel uses isolated QuickJS services  "
                val baseline = servicePids(context)
                val execution = calls.submit<AgentModelClient.ToolResult?> {
                    executeProductionTool(host, binding, input, productionCatalog)
                }
                val isolated = awaitNewIsolatedService(context, baseline)
                assertIsolatedUid(context, isolated)
                val publishedCatalog = requireNotNull(productionCatalog.get())
                assertTrue(
                    "AgentModelClient production catalog must contain the namespaced repository ETAP tool",
                    (0 until publishedCatalog.length()).any { index ->
                        publishedCatalog.optJSONObject(index)?.optJSONObject("function")
                            ?.optString("name") == binding.modelName
                    },
                )
                val raw = requireNotNull(execution.get(10, TimeUnit.SECONDS))
                awaitServiceExit(context, isolated.pid)
                val payload = JSONObject(raw.content)
                assertTrue("the repository demo tool must succeed: $payload", payload.getBoolean("ok"))
                assertEquals(DEMO_KIT_ID, payload.getString("plugin"))
                assertEquals(input.length, payload.getInt("characters"))
                assertEquals(6, payload.getInt("words"))
                assertEquals(input.uppercase(), payload.getString("uppercase"))
                assertEquals(raw, AgentRuntimeRunExecutor.commitPluginToolResult(binding.modelName, binding, raw, host))

                host.disable(DEMO_KIT_ID)
                assertEquals(PluginHost.PluginState.DISABLED, host.status().single { it.id == DEMO_KIT_ID }.state)
                assertNull(executeNullable(host, binding, JSONObject().put("text", input).toString()))
                assertPluginToolUnavailable(
                    AgentRuntimeRunExecutor.commitPluginToolResult(binding.modelName, binding, raw, host),
                )

                host.enable(DEMO_KIT_ID, manual = true)
                val reenabledBinding = requireNotNull(
                    EtaKernel.agentToolBindings(host).singleOrNull { it.contribution.name == DEMO_TOOL_NAME },
                )
                assertTrue(reenabledBinding.activationGeneration > binding.activationGeneration)
                val revokeToken = "binding-revoke-${UUID.randomUUID()}"
                val reenabledBaseline = servicePids(context)
                val reenabledExecution = calls.submit<AgentModelClient.ToolResult?> {
                    EtaKernel.executeAgentTool(
                        AgentModelClient.ToolCall(
                            UUID.randomUUID().toString(),
                            reenabledBinding.modelName,
                            JSONObject().put("text", revokeToken).toString(),
                        ),
                        reenabledBinding,
                        source = host,
                    )
                }
                val reenabledService = awaitNewIsolatedService(context, reenabledBaseline)
                assertIsolatedUid(context, reenabledService)
                val reenabledRaw = requireNotNull(reenabledExecution.get(10, TimeUnit.SECONDS))
                awaitServiceExit(context, reenabledService.pid)
                assertEquals(revokeToken.uppercase(), JSONObject(reenabledRaw.content).getString("uppercase"))

                host.revokeCapabilities(DEMO_KIT_ID, setOf(PluginCapability.AGENT_TOOLS))
                assertTrue(host.explicitlyGrantedCapabilities(DEMO_KIT_ID).isEmpty())
                assertEquals(PluginHost.PluginState.DISABLED, host.status().single { it.id == DEMO_KIT_ID }.state)
                assertNull(executeNullable(host, reenabledBinding, JSONObject().put("text", revokeToken).toString()))
                assertPluginToolUnavailable(
                    AgentRuntimeRunExecutor.commitPluginToolResult(
                        reenabledBinding.modelName,
                        reenabledBinding,
                        reenabledRaw,
                        host,
                    ),
                )
            } finally {
                calls.shutdown()
                if (!calls.awaitTermination(5, TimeUnit.SECONDS)) {
                    calls.shutdownNow()
                    check(calls.awaitTermination(5, TimeUnit.SECONDS)) { "ETAP device test worker did not exit" }
                }
            }
        } finally {
            try {
                if (packageInstalled) EtaKernel.uninstallEtapPackage(DEMO_KIT_ID)
            } finally {
                EtaKernel.shutdown()
            }
        }
    }

    private fun assertPluginToolUnavailable(result: AgentModelClient.ToolResult) {
        val payload = JSONObject(result.content)
        assertFalse(payload.getBoolean("ok"))
        assertEquals("PLUGIN_TOOL_UNAVAILABLE", payload.getString("code"))
    }

    @Test
    fun etapToolRequiresExplicitGrantAndHostToolStillRoutesAfterDisable() {
        withFixture(
            scripts = mapOf("task_plan" to etapResultScript),
            activate = false,
        ) { fixture ->
            val host = fixture.host
            val id = fixture.packageId
            assertTrue("registered package must be external", host.status().single().external)
            assertTrue(host.explicitlyGrantedCapabilities(id).isEmpty())
            assertTrue(EtaKernel.agentToolBindings(host).isEmpty())
            val denied = runCatching { host.enable(id, manual = true) }.exceptionOrNull() as? PluginException
            assertEquals("CAPABILITY_DENIED", denied?.code)
            assertEquals(PluginHost.PluginState.REGISTERED, host.status().single().state)
            assertEquals(0, EtaKernel.agentToolSchemas(host).length())

            host.grantCapabilities(id, setOf(PluginCapability.AGENT_TOOLS))
            assertEquals(setOf(PluginCapability.AGENT_TOOLS), host.explicitlyGrantedCapabilities(id))
            assertEquals(0, EtaKernel.agentToolSchemas(host).length())
            host.enable(id, manual = true)
            val binding = binding(fixture, "task_plan")
            assertEquals(id, binding.ownerId)
            assertNotEquals("task_plan", binding.modelName)
            val schemas = EtaKernel.agentToolSchemas(host)
            assertEquals(1, schemas.length())
            assertEquals(binding.modelName, schemas.getJSONObject(0).getJSONObject("function").getString("name"))
            val token = UUID.randomUUID().toString()
            val baseline = servicePids(fixture.context)
            val execution = fixture.calls.submit<AgentModelClient.ToolResult> {
                execute(fixture, binding, etapArguments(token))
            }
            val isolated = awaitNewIsolatedService(fixture.context, baseline)
            assertIsolatedUid(fixture.context, isolated)
            val raw = execution.get(10, TimeUnit.SECONDS)
            awaitServiceExit(fixture.context, isolated.pid)
            val committed = AgentRuntimeRunExecutor.commitPluginToolResult(binding.modelName, binding, raw, host)
            assertEtapResult(token, committed)

            host.disable(id)
            assertEquals(PluginHost.PluginState.DISABLED, host.status().single().state)
            assertEquals(0, EtaKernel.agentToolSchemas(host).length())
            val stale = executeNullable(host, binding, etapArguments(token))
            assertNull(stale)
            assertEquals("PLUGIN_TOOL_UNAVAILABLE", JSONObject(
                AgentRuntimeRunExecutor.commitPluginToolResult(binding.modelName, binding, stale, host).content,
            ).getString("code"))

            val snapshot = McpRunSnapshot.EMPTY
            val local = AgentLocalTools(
                context = fixture.context,
                logger = AndroidAgentLogger,
                privilegedAvailable = { false },
                isToolEnabled = { true },
            )
            RoutingToolExecutor(local, McpToolExecutor(snapshot), snapshot).use { routing ->
                val hostResult = routing.execute(AgentModelClient.ToolCall(
                    UUID.randomUUID().toString(), "task_plan", """{"action":"read"}""",
                ))
                val payload = JSONObject(hostResult.content)
                assertTrue("the host task_plan must still execute: $payload", payload.getBoolean("ok"))
                assertEquals(JSONObject.NULL, payload.get("plan"))
            }
        }
    }

    @Test
    fun lateQuickJsResultIsRejectedAtCommitAfterDisableAndReenable() {
        withFixture(mapOf("quickjs_result" to etapResultScript)) { fixture ->
            val host = fixture.host
            val id = fixture.packageId
            val oldBinding = binding(fixture, "quickjs_result")
            val oldToken = UUID.randomUUID().toString()
            val resultReady = CountDownLatch(1)
            val releaseCommit = CountDownLatch(1)
            val pending = fixture.calls.submit<AgentModelClient.ToolResult> {
                val raw = execute(fixture, oldBinding, etapArguments(oldToken))
                assertEtapResult(oldToken, raw)
                // Gate only host commit; the payload above already came back from the isolated service.
                resultReady.countDown()
                check(releaseCommit.await(10, TimeUnit.SECONDS)) { "commit barrier was not released" }
                AgentRuntimeRunExecutor.commitPluginToolResult(oldBinding.modelName, oldBinding, raw, host)
            }
            try {
                val ready = resultReady.await(25, TimeUnit.SECONDS)
                if (!ready && pending.isDone) pending.get()
                assertTrue("the old-generation QuickJS result did not reach the commit barrier", ready)
                assertFalse("the old result must still be pending", pending.isDone)
                host.disable(id)
                host.enable(id, manual = true)

                val newBinding = binding(fixture, "quickjs_result")
                assertEquals(oldBinding.ownerId, newBinding.ownerId)
                assertEquals(oldBinding.modelName, newBinding.modelName)
                assertTrue(newBinding.activationGeneration > oldBinding.activationGeneration)
                assertFalse(host.isActive(id, oldBinding.activationGeneration))
                assertNull(executeNullable(host, oldBinding, etapArguments(oldToken)))

                releaseCommit.countDown()
                val rejected = pending.get(5, TimeUnit.SECONDS)
                val payload = JSONObject(rejected.content)
                assertFalse(payload.getBoolean("ok"))
                assertEquals("PLUGIN_TOOL_UNAVAILABLE", payload.getString("code"))
                assertFalse("the stale payload must not reach the caller", oldToken in rejected.content)

                val newToken = UUID.randomUUID().toString()
                val fresh = execute(fixture, newBinding, etapArguments(newToken))
                assertEtapResult(newToken, AgentRuntimeRunExecutor.commitPluginToolResult(
                    newBinding.modelName, newBinding, fresh, host,
                ))
                assertEquals(PluginHost.PluginState.ENABLED, host.status().single().state)
                assertEquals(0, host.status().single().crashCount)
            } finally {
                releaseCommit.countDown()
            }
        }
    }

    @Test
    fun heapLimitContainsOversizedAllocationToIsolatedService() {
        withFixture(
            mapOf(
                "quickjs_heap_overflow" to
                    "var start = Date.now(); while (Date.now() - start < 500) {} new Uint8Array(40 * 1024 * 1024).length",
                "quickjs_clean_state" to cleanStateScript,
            ),
        ) { fixture ->
            val hostPid = Process.myPid()
            val baseline = servicePids(fixture.context)
            val startedAt = SystemClock.elapsedRealtime()
            val call = fixture.calls.submit<AgentModelClient.ToolResult?> {
                execute(fixture, "quickjs_heap_overflow")
            }
            val isolated = awaitNewIsolatedService(fixture.context, baseline)
            assertIsolatedUid(fixture.context, isolated)
            assertContainedFailure(fixture, call)
            assertBeforeWatchdog(startedAt)
            awaitServiceExit(fixture.context, isolated.pid)
            assertEquals("the isolated allocation must not terminate the host", hostPid, Process.myPid())
            assertEquals(PluginHost.PluginState.CRASHED, fixture.host.status().single().state)

            fixture.host.enable(fixture.packageId, manual = true)
            assertEquals("clean", JSONTokener(execute(fixture, "quickjs_clean_state").content).nextValue() as String)
        }
    }

    @Test
    fun stackLimitContainsUnboundedRecursionToIsolatedService() {
        withFixture(
            mapOf(
                "quickjs_stack_overflow" to
                    "var start = Date.now(); while (Date.now() - start < 500) {} function recurse() { return recurse(); } recurse()",
                "quickjs_clean_state" to cleanStateScript,
            ),
        ) { fixture ->
            val hostPid = Process.myPid()
            val baseline = servicePids(fixture.context)
            val startedAt = SystemClock.elapsedRealtime()
            val call = fixture.calls.submit<AgentModelClient.ToolResult?> {
                execute(fixture, "quickjs_stack_overflow")
            }
            val isolated = awaitNewIsolatedService(fixture.context, baseline)
            assertIsolatedUid(fixture.context, isolated)
            assertContainedFailure(fixture, call)
            assertBeforeWatchdog(startedAt)
            awaitServiceExit(fixture.context, isolated.pid)
            assertEquals("recursive execution must not terminate the host", hostPid, Process.myPid())
            assertEquals(PluginHost.PluginState.CRASHED, fixture.host.status().single().state)

            fixture.host.enable(fixture.packageId, manual = true)
            assertEquals("clean", JSONTokener(execute(fixture, "quickjs_clean_state").content).nextValue() as String)
        }
    }

    @Test
    fun watchdogStopsInfiniteLoopAndReenabledPluginStartsWithoutOldState() {
        withFixture(
            mapOf(
                "quickjs_hang" to "var leakedGlobal = 'dirty'; while (true) {}",
                "quickjs_clean_state" to cleanStateScript,
            ),
        ) { fixture ->
            val hostPid = Process.myPid()
            val baseline = servicePids(fixture.context)
            val startedAt = SystemClock.elapsedRealtime()
            val call = fixture.calls.submit<AgentModelClient.ToolResult?> {
                execute(fixture, "quickjs_hang")
            }
            val isolated = awaitNewIsolatedService(fixture.context, baseline)
            assertIsolatedUid(fixture.context, isolated)
            val result = requireNotNull(call.get(25, TimeUnit.SECONDS))
            assertEquals("PLUGIN_TOOL_FAILED", JSONObject(result.content).getString("code"))
            assertTrue(
                "the isolated service watchdog must end the infinite loop",
                fixture.host.lastCrash().orEmpty().contains("PLUGIN_EXECUTION_TIMEOUT"),
            )
            assertTrue(
                "the call must run until the configured watchdog deadline",
                SystemClock.elapsedRealtime() - startedAt >= IsolatedQuickJsProtocol.EXECUTION_LIMIT_MS,
            )
            assertEquals("the infinite loop must not terminate the host", hostPid, Process.myPid())
            assertEquals(PluginHost.PluginState.CRASHED, fixture.host.status().single().state)
            awaitServiceExit(fixture.context, isolated.pid)

            fixture.host.enable(fixture.packageId, manual = true)
            assertEquals("clean", JSONTokener(execute(fixture, "quickjs_clean_state").content).nextValue() as String)
        }
    }

    @Test
    fun quickJsCannotReadHostPrivateFileOrReflectHostClasses() {
        withFixture(
            mapOf(
                "quickjs_isolation_probe" to
                    "JSON.stringify({javaType: typeof Java, packagesType: typeof Packages, androidType: typeof android, hostType: typeof host, contextType: typeof context, activityType: typeof activity, processType: typeof process, requireType: typeof require, denoType: typeof Deno, bunType: typeof Bun, stdType: typeof std, osType: typeof os, fileType: typeof File, readFileType: typeof readFile, writeFileType: typeof writeFile, javaReflectType: typeof Java !== 'undefined' && typeof Java.type === 'function' ? 'available' : 'unavailable', hostClassReflection: (typeof Java !== 'undefined' && typeof Java.type === 'function' ? (() => { try { Java.type('io.github.mangi.eta.plugin.PluginHost'); return 'available'; } catch (error) { return 'denied'; } })() : 'unavailable'), filePathRead: (typeof Java !== 'undefined' && typeof Java.type === 'function' ? (() => { try { const input = new (Java.type('java.io.FileInputStream'))(args.file); const value = input.read(); input.close(); return String.fromCharCode(value); } catch (error) { return 'denied'; } })() : 'unavailable'), filePathWrite: (typeof Java !== 'undefined' && typeof Java.type === 'function' ? (() => { try { const output = new (Java.type('java.io.FileOutputStream'))(args.file); output.write(65); output.close(); return 'written'; } catch (error) { return 'denied'; } })() : 'unavailable')})",
            ),
        ) { fixture ->
            val sentinel = File(fixture.context.filesDir, "quickjs-device-${UUID.randomUUID()}.txt")
            val sentinelText = "host-private-${UUID.randomUUID()}"
            try {
                sentinel.writeText(sentinelText, Charsets.UTF_8)
                val probeJson = JSONTokener(
                    execute(
                        fixture,
                        "quickjs_isolation_probe",
                        JSONObject().put("file", sentinel.absolutePath).toString(),
                    ).content,
                ).nextValue() as String
                val probe = JSONObject(probeJson)
                listOf(
                    "javaType", "packagesType", "androidType", "hostType", "contextType", "activityType", "processType",
                    "requireType", "denoType", "bunType", "stdType", "osType", "fileType", "readFileType", "writeFileType",
                ).forEach { name ->
                    assertEquals("QuickJS must not expose $name", "undefined", probe.getString(name))
                }
                assertEquals("Java reflection must not be available", "unavailable", probe.getString("javaReflectType"))
                assertNotEquals("QuickJS must not reflect a host class", "available", probe.getString("hostClassReflection"))
                assertNotEquals("QuickJS must not read a host-private file", sentinelText[0].toString(), probe.getString("filePathRead"))
                assertNotEquals("QuickJS must not write a host-private file", "written", probe.getString("filePathWrite"))
                assertEquals("the host-private file must remain unchanged", sentinelText, sentinel.readText(Charsets.UTF_8))
            } finally {
                sentinel.delete()
            }
        }
    }

    @Test
    fun externalCancellationKillsOnlyTheIsolatedExecutionAndAllowsCleanRetry() {
        withFixture(
            mapOf(
                "quickjs_hang" to "while (true) {}",
                "quickjs_clean_state" to cleanStateScript,
            ),
        ) { fixture ->
            val hang = binding(fixture, "quickjs_hang")
            val baseline = servicePids(fixture.context)
            val cancellationRequested = AtomicBoolean(false)
            val call = fixture.calls.submit<AgentModelClient.ToolResult?> {
                executeNullable(fixture.host, hang, "{}", isCancelled = { cancellationRequested.get() })
            }
            val isolated = awaitNewIsolatedService(fixture.context, baseline)
            assertIsolatedUid(fixture.context, isolated)
            SystemClock.sleep(300L)
            assertFalse("the infinite loop must still be in flight before cancellation", call.isDone)

            cancellationRequested.set(true)
            val failure = runCatching { call.get(5, TimeUnit.SECONDS) }.exceptionOrNull()
            assertTrue(
                "external cancellation must cancel the caller; got $failure",
                (failure as? java.util.concurrent.ExecutionException)?.cause is AgentRunCancelledException,
            )
            awaitServiceExit(fixture.context, isolated.pid)
            assertEquals(PluginHost.PluginState.ENABLED, fixture.host.status().single().state)

            assertEquals("clean", JSONTokener(execute(fixture, "quickjs_clean_state").content).nextValue() as String)
            assertEquals(PluginHost.PluginState.ENABLED, fixture.host.status().single().state)
        }
    }

    @Test
    fun isolatedServiceDeathReturnsServiceDiedAndNextRequestCanRetryCleanly() {
        withFixture(
            mapOf("quickjs_clean_state" to cleanStateScript),
        ) { fixture ->
            val hostPid = Process.myPid()
            val binding = binding(fixture, "quickjs_clean_state")
            val baseline = servicePids(fixture.context)
            val inFlight = fixture.calls.submit<String> {
                IsolatedQuickJsRunner.evaluate(
                    fixture.context,
                    fixture.packageId,
                    binding.activationGeneration,
                    "var leakedGlobal = 'dirty'; while (true) {}",
                    "{}",
                )
            }
            val isolated = awaitNewIsolatedService(fixture.context, baseline)
            assertIsolatedUid(fixture.context, isolated)
            SystemClock.sleep(300L)
            assertFalse("the script must still be in flight before service death", inFlight.isDone)

            killIsolatedService(fixture.context, isolated)

            val failure = runCatching { inFlight.get(5, TimeUnit.SECONDS) }.exceptionOrNull()
            val pluginFailure = (failure as? java.util.concurrent.ExecutionException)?.cause as? PluginException
            assertEquals("SERVICE_DIED", pluginFailure?.code)
            awaitServiceExit(fixture.context, isolated.pid)
            assertEquals("isolated service death must not terminate the host", hostPid, Process.myPid())

            assertEquals(
                "clean",
                JSONTokener(execute(fixture, binding, "{}").content).nextValue() as String,
            )
            assertEquals(PluginHost.PluginState.ENABLED, fixture.host.status().single().state)
        }
    }

    @Test
    fun disableCancelsRunningScriptAndRejectsCallsFromOldBinding() {
        withFixture(
            mapOf("quickjs_hang" to "while (true) {}"),
        ) { fixture ->
            val binding = binding(fixture, "quickjs_hang")
            val baseline = servicePids(fixture.context)
            val inFlight = fixture.calls.submit<AgentModelClient.ToolResult?> {
                execute(fixture, binding, "{}")
            }
            val isolated = awaitNewIsolatedService(fixture.context, baseline)
            assertIsolatedUid(fixture.context, isolated)
            SystemClock.sleep(300L)
            assertFalse("the infinite loop must still be in flight before disable", inFlight.isDone)

            fixture.host.disable(fixture.packageId)
            val cancelled = requireNotNull(inFlight.get(5, TimeUnit.SECONDS))
            assertEquals("PLUGIN_DISABLED", JSONObject(cancelled.content).getString("code"))
            assertEquals(PluginHost.PluginState.DISABLED, fixture.host.status().single().state)
            assertNull(executeNullable(fixture.host, binding, "{}"))
            awaitServiceExit(fixture.context, isolated.pid)
        }
    }

    @Test
    fun revokingCapabilityCancelsRunningScriptAndRejectsOldBinding() {
        withFixture(
            mapOf("quickjs_hang" to "while (true) {}"),
        ) { fixture ->
            val binding = binding(fixture, "quickjs_hang")
            val baseline = servicePids(fixture.context)
            val inFlight = fixture.calls.submit<AgentModelClient.ToolResult?> {
                execute(fixture, binding, "{}")
            }
            val isolated = awaitNewIsolatedService(fixture.context, baseline)
            assertIsolatedUid(fixture.context, isolated)
            SystemClock.sleep(300L)
            assertFalse("the infinite loop must still be in flight before revocation", inFlight.isDone)

            fixture.host.revokeCapabilities(fixture.packageId, setOf(PluginCapability.AGENT_TOOLS))

            val cancelled = requireNotNull(inFlight.get(5, TimeUnit.SECONDS))
            assertEquals("PLUGIN_DISABLED", JSONObject(cancelled.content).getString("code"))
            assertTrue(fixture.host.explicitlyGrantedCapabilities(fixture.packageId).isEmpty())
            assertEquals(PluginHost.PluginState.DISABLED, fixture.host.status().single().state)
            assertNull(executeNullable(fixture.host, binding, "{}"))
            awaitServiceExit(fixture.context, isolated.pid)

            val denied = runCatching {
                fixture.host.enable(fixture.packageId, manual = true)
            }.exceptionOrNull() as? PluginException
            assertEquals("CAPABILITY_DENIED", denied?.code)
        }
    }

    @Test
    fun oversizedQuickJsResultIsRejectedBeforeReturningToHost() {
        withFixture(
            mapOf(
                "quickjs_oversized_result" to
                    "var start = Date.now(); while (Date.now() - start < 500) {} JSON.stringify('x'.repeat(600 * 1024))",
            ),
        ) { fixture ->
            val hostPid = Process.myPid()
            val baseline = servicePids(fixture.context)
            val call = fixture.calls.submit<AgentModelClient.ToolResult?> {
                execute(fixture, "quickjs_oversized_result")
            }
            val isolated = awaitNewIsolatedService(fixture.context, baseline)
            assertIsolatedUid(fixture.context, isolated)
            val result = requireNotNull(call.get(10, TimeUnit.SECONDS))
            assertEquals("PLUGIN_TOOL_FAILED", JSONObject(result.content).getString("code"))
            assertTrue(
                "the result must be rejected at the IPC result limit",
                fixture.host.lastCrash().orEmpty().contains("RESULT_TOO_LARGE"),
            )
            assertEquals("an oversized result must not terminate the host", hostPid, Process.myPid())
            awaitServiceExit(fixture.context, isolated.pid)
        }
    }

    private data class DeviceFixture(
        val context: Context,
        val packageId: String,
        val packageFile: File,
        val calls: ExecutorService,
        val host: PluginHost,
    ) : AutoCloseable {
        override fun close() {
            try {
                host.disable(packageId)
            } finally {
                calls.shutdown()
                try {
                    if (!calls.awaitTermination(5, TimeUnit.SECONDS)) {
                        calls.shutdownNow()
                        check(calls.awaitTermination(5, TimeUnit.SECONDS)) { "QuickJS fixture worker did not exit" }
                    }
                } finally {
                    if (!calls.isTerminated) calls.shutdownNow()
                    try {
                        if (host.status().any { it.id == packageId }) {
                            host.revokeCapabilities(packageId, setOf(PluginCapability.AGENT_TOOLS))
                        }
                    } finally {
                        check(!packageFile.exists() || packageFile.delete()) { "ETAP fixture could not be deleted" }
                    }
                }
            }
        }
    }

    private fun withFixture(
        scripts: Map<String, String>,
        activate: Boolean = true,
        test: (DeviceFixture) -> Unit,
    ) = createFixture(scripts, activate).use(test)

    private fun createFixture(scripts: Map<String, String>, activate: Boolean): DeviceFixture {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val packageId = "device.test.quickjs.${UUID.randomUUID()}"
        val packageFile = File(context.cacheDir, "$packageId.etap")
        val calls = Executors.newSingleThreadExecutor()
        val host = PluginHost(
            store = MemoryPluginStateStore(),
            grantedCapabilities = setOf(PluginCapability.AGENT_TOOLS),
            requireExplicitCapabilityGrants = true,
            isolatedScriptExecutor = { id, generation, script, arguments, cancelled ->
                IsolatedQuickJsRunner.evaluate(context, id, generation, script, arguments, cancelled)
            },
        )
        val fixture = DeviceFixture(context, packageId, packageFile, calls, host)
        try {
            writePackage(packageFile, packageId, scripts)
            val definition = EtapPackageLoader.load(packageFile)
            host.registerInstalledPackage(definition, imported = true)
            assertEquals(PluginHost.PluginState.REGISTERED, host.status().single().state)
            if (activate) {
                host.grantCapabilities(packageId, setOf(PluginCapability.AGENT_TOOLS))
                host.enable(packageId, manual = true)
            }
            return fixture
        } catch (failure: Throwable) {
            runCatching { fixture.close() }.exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        }
    }

    private fun etapArguments(token: String): String = JSONObject().put("token", token).toString()

    private fun assertEtapResult(token: String, result: AgentModelClient.ToolResult) {
        val payload = JSONObject(result.content)
        assertTrue("expected successful QuickJS execution: $payload", payload.getBoolean("ok"))
        assertEquals(token.reversed(), payload.getString("reversed"))
    }

    private fun execute(fixture: DeviceFixture, toolName: String, arguments: String = "{}"): AgentModelClient.ToolResult =
        execute(fixture, binding(fixture, toolName), arguments)

    private fun execute(
        fixture: DeviceFixture,
        binding: EtaKernel.AgentToolBinding,
        arguments: String,
    ): AgentModelClient.ToolResult = requireNotNull(executeNullable(fixture.host, binding, arguments))

    private fun executeProductionTool(
        host: PluginHost,
        binding: EtaKernel.AgentToolBinding,
        text: String,
        productionCatalog: AtomicReference<JSONArray?>,
    ): AgentModelClient.ToolResult? {
        val config = AgentModelClient.ModelConfig(
            baseUrl = "https://device-test.invalid/v1",
            apiKey = "device-test",
            model = "device-test",
            systemPrompt = "",
            terminalTools = false,
            browserTools = false,
            deviceDirectTools = false,
        )
        val executedResult = AtomicReference<AgentModelClient.ToolResult?>()
        val provider = object : AgentProviderClient {
            override val id = "repository-etap-device-test"
            override val capabilities = ProviderCapabilities(
                endpoint = EndpointKind.CHAT_COMPLETIONS,
                streamingText = false,
                streamingToolCalls = false,
                imageInput = false,
                toolResultImages = false,
                strictTools = false,
                parallelToolCalls = false,
            )
            private var requestedTool = false

            override fun complete(
                request: ProviderRequest,
                runController: AgentRunController,
                onEvent: (ProviderEvent) -> Unit,
            ): ProviderResponse {
                val tools = request.tools
                val namePublished = (0 until tools.length()).any { index ->
                    tools.optJSONObject(index)?.optJSONObject("function")?.optString("name") == binding.modelName
                }
                assertTrue("the production model request must publish ${binding.modelName}", namePublished)
                productionCatalog.set(JSONArray(tools.toString()))
                if (!requestedTool) {
                    requestedTool = true
                    return ProviderResponse(
                        JSONObject()
                            .put("role", "assistant")
                            .put("content", JSONObject.NULL)
                            .put("finish_reason", "tool_calls")
                            .put(
                                "tool_calls",
                                JSONArray().put(
                                    JSONObject()
                                        .put("id", "demo-tool-call")
                                        .put("type", "function")
                                        .put(
                                            "function",
                                            JSONObject()
                                                .put("name", binding.modelName)
                                                .put("arguments", JSONObject().put("text", text).toString()),
                                        ),
                                ),
                            ),
                    )
                }
                val toolResult = (0 until request.messages.length())
                    .mapNotNull { request.messages.optJSONObject(it) }
                    .lastOrNull { it.optString("role") == "tool" }
                assertNotNull("the production AgentModelClient loop must record the plugin tool result", toolResult)
                assertTrue(JSONObject(requireNotNull(toolResult).optString("content")).getBoolean("ok"))
                return ProviderResponse(
                    JSONObject()
                        .put("role", "assistant")
                        .put("content", "repository sample tool completed")
                        .put("finish_reason", "stop"),
                )
            }
        }
        AgentModelClient.complete(
            config = config,
            prompt = "Use the repository demo text statistics tool for this text and report its output.",
            toolExecutor = AgentModelClient.ToolExecutor { call ->
                val current = EtaKernel.agentToolBindings(host).firstOrNull { it.modelName == call.name }
                EtaKernel.executeAgentTool(call, current ?: binding, source = host)
                    ?.also(executedResult::set)
                    ?: AgentModelClient.ToolResult(JSONObject().put("ok", false).put("code", "PLUGIN_TOOL_UNAVAILABLE").toString())
            },
            provider = provider,
            runController = AgentRunController(),
            capabilitiesProvider = { AgentToolCapabilities() },
            additionalTools = JSONArray().put(EtaKernel.agentToolSchema(binding)),
            stepBudget = 2,
        )
        assertNotNull("the production AgentModelClient must publish a tool catalog", productionCatalog.get())
        return executedResult.get()
    }

    private fun executeNullable(
        host: PluginHost,
        binding: EtaKernel.AgentToolBinding,
        arguments: String,
        isCancelled: () -> Boolean = { false },
    ): AgentModelClient.ToolResult? = EtaKernel.executeAgentTool(
        AgentModelClient.ToolCall(UUID.randomUUID().toString(), binding.modelName, arguments),
        binding,
        source = host,
        isCancelled = isCancelled,
    )

    private fun binding(fixture: DeviceFixture, toolName: String): EtaKernel.AgentToolBinding = requireNotNull(
        EtaKernel.agentToolBindings(fixture.host).firstOrNull { it.contribution.name == toolName },
    )

    private fun assertContainedFailure(
        fixture: DeviceFixture,
        call: Future<AgentModelClient.ToolResult?>,
    ) {
        val result = requireNotNull(call.get(20, TimeUnit.SECONDS))
        assertEquals("the resource-exhausting script must fail in its isolated service", "PLUGIN_TOOL_FAILED", JSONObject(result.content).getString("code"))
    }

    private fun assertBeforeWatchdog(startedAt: Long) {
        assertTrue(
            "resource exhaustion must be distinct from the 15-second execution watchdog",
            SystemClock.elapsedRealtime() - startedAt < IsolatedQuickJsProtocol.EXECUTION_LIMIT_MS,
        )
    }

    private data class IsolatedProcess(val pid: Int, val uid: String)

    private fun servicePids(context: Context): Set<Int> = isolatedProcesses(context).mapTo(mutableSetOf()) { it.pid }

    private fun awaitNewIsolatedService(
        context: Context,
        previousPids: Set<Int>,
    ): IsolatedProcess {
        val deadline = SystemClock.uptimeMillis() + 5_000L
        while (SystemClock.uptimeMillis() < deadline) {
            val process = isolatedProcesses(context).firstOrNull { it.pid !in previousPids }
            if (process != null) return process
            SystemClock.sleep(50L)
        }
        throw AssertionError("a new isolated QuickJS service process did not start")
    }

    private fun isolatedProcesses(context: Context): List<IsolatedProcess> {
        val processName = "${context.packageName}:plugin_js"
        val descriptor = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(
            "ps -A -o PID,UID,NAME | awk -v prefix=\"$processName\" '\$3 == prefix || index(\$3, prefix \":\") == 1 { print \$1, \$2 }'",
        )
        val output = ParcelFileDescriptor.AutoCloseInputStream(descriptor).bufferedReader().use { it.readText() }
        return output.lineSequence().mapNotNull { line ->
            val columns = line.trim().split(Regex("\\s+"))
            if (columns.size < 2) return@mapNotNull null
            val pid = columns[0].toIntOrNull() ?: return@mapNotNull null
            IsolatedProcess(pid, columns[1])
        }.toList()
    }

    private fun assertIsolatedUid(context: Context, process: IsolatedProcess) {
        assertNotEquals("isolated uid", context.applicationInfo.uid.toString(), process.uid)
        assertTrue("isolated uid=${process.uid}", process.uid.contains("_i") || (process.uid.toIntOrNull() ?: 0) >= 90_000)
    }

    private fun killIsolatedService(context: Context, process: IsolatedProcess) {
        val current = isolatedProcesses(context).singleOrNull { it.pid == process.pid }
        assertEquals("the target pid must still belong to the observed isolated service", process, current)
        val descriptor = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(
            "kill -9 ${process.pid}",
        )
        ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { it.readBytes() }
    }

    private fun awaitServiceExit(context: Context, pid: Int) {
        val deadline = SystemClock.uptimeMillis() + 5_000L
        while (SystemClock.uptimeMillis() < deadline) {
            if (isolatedProcesses(context).none { it.pid == pid }) return
            SystemClock.sleep(50L)
        }
        throw AssertionError("isolated QuickJS process $pid did not exit")
    }

    private fun writePackage(file: File, id: String, scripts: Map<String, String>) {
        val manifest = JSONObject()
            .put(
                "manifest",
                JSONObject()
                    .put("id", id)
                    .put("name", "QuickJS device fixture")
                    .put("version", "1.0.0")
                    .put("runtime", "JS")
                    .put("defaultEnabled", false)
                    .put("capabilities", JSONArray().put(PluginCapability.AGENT_TOOLS)),
            )
            .put(
                "tools",
                JSONArray().apply { scripts.forEach { (name, script) -> put(tool(name, "tools/$name.js")) } },
            )
        ZipOutputStream(file.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(manifest.toString().toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            scripts.forEach { (name, script) ->
                zip.putNextEntry(ZipEntry("tools/$name.js"))
                zip.write(script.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }
    }

    private fun tool(name: String, script: String): JSONObject = JSONObject()
        .put("name", name)
        .put("script", script)
        .put("risk", PluginToolRisk.READ_ONLY.name)
        .put(
            "schema",
            JSONObject()
                .put("type", "function")
                .put(
                    "function",
                    JSONObject()
                        .put("name", name)
                        .put("description", "Device test tool")
                        .put("parameters", JSONObject().put("type", "object").put("properties", JSONObject())),
                ),
        )

    private companion object {
        const val DEMO_KIT_ASSET = "eta-demo-kit.etap"
        const val DEMO_KIT_ID = "eta.demo.kit"
        const val DEMO_TOOL_NAME = "demo_text_stats"
        const val etapResultScript =
            "({ ok: true, reversed: args.token.split('').reverse().join('') })"
        const val cleanStateScript =
            "JSON.stringify(typeof leakedGlobal === 'undefined' ? 'clean' : 'dirty')"
    }
}
