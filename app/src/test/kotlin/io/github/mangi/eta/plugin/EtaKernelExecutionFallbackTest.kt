package io.github.mangi.eta.plugin

import io.github.mangi.eta.agent.terminal.ExecutionIdentity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class EtaKernelExecutionFallbackTest {
    private fun request(
        environmentId: String = ExecutionEnvironmentIds.ANDROID,
        identity: ExecutionIdentity = ExecutionIdentity.USER,
        terminalProfileId: String? = null,
        rootfsPath: String? = null,
    ) = ExecutionShellRequest(
        environmentId = environmentId,
        identity = identity.wireName,
        command = "id",
        rootfsPath = rootfsPath,
        sharedMounts = emptyList(),
        interactivePty = false,
        termType = "dumb",
        terminalProfileId = terminalProfileId,
    )

    @Test
    fun `no host uses built in Android user payload`() {
        EtaKernel.shutdown()
        try {
            assertEquals(
                "sh -c 'id'",
                EtaKernel.withExecutionShellPayload(request()) { it },
            )
        } finally {
            EtaKernel.shutdown()
        }
    }

    @Test
    fun `root fallback is refused without root authorization`() {
        var fallbackCalled = false
        val failure = runCatching {
            EtaKernel.resolveExecutionShellPayload(
                request(identity = ExecutionIdentity.ROOT),
                activeHost = null,
                rootGranted = false,
                launch = { it },
                fallback = { fallbackCalled = true; "root" },
            )
        }.exceptionOrNull()

        assertEquals("ROOT_ACCESS_DENIED", (failure as PluginException).code)
        assertFalse(fallbackCalled)
    }

    @Test
    fun `root fallback is allowed after authorization`() {
        assertEquals(
            "root-payload",
            EtaKernel.resolveExecutionShellPayload(
                request(identity = ExecutionIdentity.ROOT),
                activeHost = null,
                rootGranted = true,
                launch = { it },
                fallback = { "root-payload" },
            ),
        )
    }

    @Test
    fun `missing explicit Android profile never uses default fallback`() {
        var fallbackCalled = false
        val failure = runCatching {
            EtaKernel.resolveExecutionShellPayload(
                request(terminalProfileId = "explicit-profile"),
                activeHost = PluginHost(MemoryPluginStateStore()),
                rootGranted = false,
                launch = { it },
                fallback = { fallbackCalled = true; "default" },
            )
        }.exceptionOrNull()

        assertEquals("TERMINAL_PROFILE_UNAVAILABLE", (failure as PluginException).code)
        assertFalse(fallbackCalled)
    }

    @Test
    fun `active provider wins and provider failure is not hidden by fallback`() {
        var fallbackCalled = false
        fun hostWith(payload: (ExecutionShellRequest) -> String): PluginHost {
            val owner = "test.android.provider"
            val pluginHost = PluginHost(
                store = MemoryPluginStateStore(),
                grantedCapabilities = setOf(PluginCapability.EXECUTION_ENVIRONMENT, PluginCapability.TERMINAL),
                builtInCapabilityGrants = mapOf(
                    owner to setOf(PluginCapability.EXECUTION_ENVIRONMENT, PluginCapability.TERMINAL),
                ),
            )
            pluginHost.register(
                PluginManifest(
                    id = owner,
                    name = owner,
                    version = "1.0.0",
                    runtime = PluginRuntime.BUILTIN,
                    defaultEnabled = true,
                    capabilities = setOf(PluginCapability.EXECUTION_ENVIRONMENT, PluginCapability.TERMINAL),
                ),
                object : EtaPlugin {
                    override fun enable(context: PluginContext) {
                        context.contribute(
                            ExtensionPoints.EXECUTION_ENVIRONMENTS,
                            ExecutionEnvironmentContribution(
                                id = ExecutionEnvironmentIds.ANDROID,
                                label = "Android",
                                shellPayload = payload,
                            ),
                        )
                    }
                },
            )
            pluginHost.startAll()
            return pluginHost
        }

        val provided = EtaKernel.resolveExecutionShellPayload(
            request(),
            activeHost = hostWith { "host-payload" },
            rootGranted = false,
            launch = { it },
            fallback = { fallbackCalled = true; "default-payload" },
        )
        assertEquals("host-payload", provided)
        assertFalse(fallbackCalled)

        val providerFailure = IllegalStateException("provider payload failed")
        val failingHost = hostWith { throw providerFailure }
        val failure = runCatching {
            EtaKernel.resolveExecutionShellPayload(
                request(),
                activeHost = failingHost,
                rootGranted = false,
                launch = { it },
                fallback = { fallbackCalled = true; "must-not-fallback" },
            )
        }.exceptionOrNull()
        assertSame(providerFailure, failure)
        assertFalse(fallbackCalled)
    }

    @Test
    fun `Android request carrying a rootfs never uses fallback`() {
        var fallbackCalled = false
        val failure = runCatching {
            EtaKernel.resolveExecutionShellPayload(
                request(rootfsPath = "/workspace/rootfs"),
                activeHost = null,
                rootGranted = false,
                launch = { it },
                fallback = { fallbackCalled = true; "must-not-fallback" },
            )
        }.exceptionOrNull()
        assertEquals("ANDROID_FALLBACK_NOT_ALLOWED", (failure as PluginException).code)
        assertFalse(fallbackCalled)
    }

    @Test
    fun `Linux and ADB requests never use Android fallback`() {
        listOf(
            Triple(ExecutionEnvironmentIds.LINUX, ExecutionIdentity.USER, "EXECUTION_ENVIRONMENT_UNAVAILABLE"),
            Triple(ExecutionEnvironmentIds.LINUX, ExecutionIdentity.ROOT, "EXECUTION_ENVIRONMENT_UNAVAILABLE"),
            Triple(ExecutionEnvironmentIds.ANDROID, ExecutionIdentity.ADB, "ANDROID_FALLBACK_NOT_ALLOWED"),
        ).forEach { (environmentId, identity, expectedCode) ->
            var fallbackCalled = false
            val failure = runCatching {
                EtaKernel.resolveExecutionShellPayload(
                    request(environmentId = environmentId, identity = identity),
                    activeHost = null,
                    rootGranted = true,
                    launch = { it },
                    fallback = { fallbackCalled = true; "must-not-fallback" },
                )
            }.exceptionOrNull()
            assertEquals(expectedCode, (failure as PluginException).code)
            assertFalse(fallbackCalled)
        }
    }
}
