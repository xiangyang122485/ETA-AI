package io.github.mangi.eta.plugin

import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.runtime.AgentRuntimeRunExecutor
import io.github.mangi.eta.ui.app.reconcileInactivePluginPageRoutes
import io.github.mangi.eta.ui.navigation.AgentNavigator
import io.github.mangi.eta.ui.navigation.AppRoute
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class EtapDemoPackageCrashClosureTest {
    @get:Rule
    val temporaryFolder = org.junit.rules.TemporaryFolder()

    @Test
    fun `real demo package crash disables surfaces and rejects old generation after reenable`() {
        val packageCopy = File(temporaryFolder.root, "eta-demo-kit-crash.etap")
        packageCopy.writeBytes(withThrowingDemoTool(samplePackage().readBytes()))
        val loadedPackage = EtapPackageLoader.load(packageCopy)
        assertEquals(1, loadedPackage.manifest.maxCrashes)
        assertEquals(THROWING_DEMO_TOOL, loadedPackage.tools.single().script)

        val oldCallEntered = CountDownLatch(1)
        val releaseOldCall = CountDownLatch(1)
        val invocation = AtomicInteger()
        val host = PluginHost(
            store = MemoryPluginStateStore(),
            grantedCapabilities = PluginCapability.all,
            requireExplicitCapabilityGrants = true,
            isolatedScriptExecutor = { _, _, script, _, _ ->
                assertEquals(THROWING_DEMO_TOOL, script)
                when (invocation.incrementAndGet()) {
                    1 -> {
                        oldCallEntered.countDown()
                        check(releaseOldCall.await(5, TimeUnit.SECONDS))
                        "late-old-generation-result"
                    }
                    else -> error("demo tool exploded")
                }
            },
        )
        host.registerInstalledPackage(loadedPackage, imported = true)
        host.startAll()
        val id = loadedPackage.manifest.id

        val denied = runCatching { host.enable(id, manual = true) }.exceptionOrNull()
        assertEquals("CAPABILITY_DENIED", (denied as? PluginException)?.code)
        assertSurfacesUnavailable(host)

        host.grantCapabilities(id, loadedPackage.manifest.capabilities)
        host.enable(id, manual = true)
        val oldBinding = EtaKernel.agentToolBindings(host).single { it.contribution.name == "demo_text_stats" }
        val oldGeneration = oldBinding.activationGeneration
        val skill = EtaKernel.skillEntries(host).single { it.id == "eta.demo.style-guide" }
        val page = EtaKernel.uiPages(host).single { it.id == "eta.demo.kit.reading-card" }
        assertTrue(EtaKernel.pluginSkill(skill, "crash test", source = host) != null)

        val oldCall = AgentModelClient.ToolCall("late-call", oldBinding.modelName, "{}")
        val oldResult = AtomicReference<AgentModelClient.ToolResult?>()
        val worker = Thread { oldResult.set(EtaKernel.executeAgentTool(oldCall, oldBinding, source = host)) }
        worker.start()
        assertTrue("first script invocation did not start", oldCallEntered.await(5, TimeUnit.SECONDS))

        val failingCall = AgentModelClient.ToolCall("failing-call", oldBinding.modelName, "{}")
        val failure = requireNotNull(EtaKernel.executeAgentTool(failingCall, oldBinding, source = host))
        assertEquals("PLUGIN_TOOL_FAILED", JSONObject(failure.content).optString("code"))
        assertEquals(PluginHost.PluginState.CRASHED, host.status().single().state)
        assertEquals(1, host.status().single().crashCount)
        assertTrue(host.lastCrash().orEmpty().contains(id))
        assertTrue(host.lastCrash().orEmpty().contains("demo tool exploded"))
        assertFalse(host.isEnabled(id))
        assertFalse(host.isActive(id, oldGeneration))
        assertSurfacesUnavailable(host)
        assertNull(EtaKernel.pluginSkill(skill, "after crash", source = host))

        val pageRoute = AppRoute.PluginPage(page.id)
        val navigator = AgentNavigator(top.yukonga.miuix.kmp.nav.core.navBackStackOf(AppRoute.PluginSettings, pageRoute))
        reconcileInactivePluginPageRoutes(
            routes = navigator.backStack.filterIsInstance<AppRoute.PluginPage>(),
            activePageIds = EtaKernel.uiPages(host).map { it.id }.toSet(),
            navigator = navigator,
        )
        assertEquals(AppRoute.PluginSettings, navigator.current())
        assertEquals(
            "PLUGIN_TOOL_UNAVAILABLE",
            JSONObject(AgentRuntimeRunExecutor.commitPluginToolResult(failingCall.name, oldBinding, failure, host).content)
                .optString("code"),
        )

        try {
            releaseOldCall.countDown()
            worker.join(5_000)
            assertFalse("old-generation execution did not finish", worker.isAlive)
            assertEquals(
                "PLUGIN_TOOL_UNAVAILABLE",
                JSONObject(AgentRuntimeRunExecutor.commitPluginToolResult(oldCall.name, oldBinding, oldResult.get(), host).content)
                    .optString("code"),
            )

            host.enable(id, manual = true)
            val newBinding = EtaKernel.agentToolBindings(host).single { it.contribution.name == "demo_text_stats" }
            assertTrue(newBinding.activationGeneration > oldGeneration)
            assertTrue(EtaKernel.skillEntries(host).isNotEmpty())
            assertTrue(EtaKernel.uiPages(host).isNotEmpty())
            val secondFailure = requireNotNull(
                EtaKernel.executeAgentTool(
                    AgentModelClient.ToolCall("reenabled-failing-call", newBinding.modelName, "{}"),
                    newBinding,
                    source = host,
                ),
            )
            assertEquals("PLUGIN_TOOL_FAILED", JSONObject(secondFailure.content).optString("code"))
            assertEquals(PluginHost.PluginState.CRASHED, host.status().single().state)
            assertEquals(1, host.status().single().crashCount)
            assertFalse(host.isEnabled(id))
            assertSurfacesUnavailable(host)
        } finally {
            releaseOldCall.countDown()
            worker.join(5_000)
        }
    }

    private fun assertSurfacesUnavailable(host: PluginHost) {
        assertTrue(EtaKernel.agentToolBindings(host).isEmpty())
        assertTrue(EtaKernel.skillEntries(host).isEmpty())
        assertTrue(EtaKernel.uiPages(host).isEmpty())
        assertTrue(EtaKernel.features(host).isEmpty())
    }

    private fun withThrowingDemoTool(original: ByteArray): ByteArray = ByteArrayOutputStream().also { bytes ->
        var replaced = false
        ZipInputStream(ByteArrayInputStream(original)).use { source ->
            ZipOutputStream(bytes).use { target ->
                while (true) {
                    val entry = source.nextEntry ?: break
                    val payload = source.readBytes()
                    target.putNextEntry(ZipEntry(entry.name))
                    if (entry.name == DEMO_TOOL_ENTRY) {
                        target.write(THROWING_DEMO_TOOL.toByteArray(Charsets.UTF_8))
                        replaced = true
                    } else {
                        target.write(payload)
                    }
                    target.closeEntry()
                    source.closeEntry()
                }
            }
        }
        check(replaced) { "The real sample archive must contain $DEMO_TOOL_ENTRY" }
    }.toByteArray()

    private fun samplePackage(): File {
        var candidate = File(requireNotNull(System.getProperty("user.dir"))).canonicalFile
        repeat(8) {
            val packageFile = File(candidate, "samples/plugins/eta-demo-kit.etap")
            if (packageFile.isFile) return packageFile
            candidate = candidate.parentFile
                ?: throw AssertionError("Repository root containing samples/plugins/eta-demo-kit.etap was not found")
        }
        throw AssertionError("Repository root containing samples/plugins/eta-demo-kit.etap was not found")
    }

    private companion object {
        const val DEMO_TOOL_ENTRY = "tools/demo_text_stats.js"
        const val THROWING_DEMO_TOOL = "throw new Error('demo tool exploded');"
    }
}
