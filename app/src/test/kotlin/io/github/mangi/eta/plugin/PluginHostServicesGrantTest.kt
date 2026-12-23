package io.github.mangi.eta.plugin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginHostServicesGrantTest {
    @Test
    fun `trusted builtin services grant remains effective with explicit grants required`() {
        val owner = "trusted.service"
        val host = PluginHost(
            store = MemoryPluginStateStore(),
            grantedCapabilities = setOf(PluginCapability.SERVICES),
            builtInCapabilityGrants = mapOf(owner to setOf(PluginCapability.SERVICES)),
            requireExplicitCapabilityGrants = true,
        )
        host.register(
            manifest(owner),
            object : EtaPlugin {
                override fun enable(context: PluginContext) {
                    context.provide(String::class.java, "trusted")
                }
            },
        )

        val report = host.startAll()

        assertTrue(report.failed.isEmpty())
        assertEquals("trusted", host.service(String::class.java))
    }

    @Test
    fun `trusted services grant remains bounded by host ceiling and manifest`() {
        val outsideHostCeiling = "trusted.outside.ceiling"
        val undeclared = "trusted.undeclared"
        val host = PluginHost(
            store = MemoryPluginStateStore(),
            grantedCapabilities = emptySet(),
            builtInCapabilityGrants = mapOf(
                outsideHostCeiling to setOf(PluginCapability.SERVICES),
                undeclared to setOf(PluginCapability.SERVICES),
            ),
            requireExplicitCapabilityGrants = true,
        )
        host.register(
            manifest(outsideHostCeiling),
            object : EtaPlugin {
                override fun enable(context: PluginContext) {
                    context.provide(String::class.java, outsideHostCeiling)
                }
            },
        )
        host.register(
            manifest(undeclared, capabilities = emptySet()),
            object : EtaPlugin {
                override fun enable(context: PluginContext) {
                    context.provide(String::class.java, undeclared)
                }
            },
        )

        val report = host.startAll()

        assertEquals("CAPABILITY_DENIED", report.failed[outsideHostCeiling])
        assertEquals("CAPABILITY_NOT_DECLARED", report.failed[undeclared])
        assertTrue(host.grantedCapabilities(outsideHostCeiling).isEmpty())
        assertTrue(host.grantedCapabilities(undeclared).isEmpty())
    }

    private fun manifest(id: String, capabilities: Set<String> = setOf(PluginCapability.SERVICES)) =
        PluginManifest(
            id = id,
            name = id,
            version = "1.0.0",
            runtime = PluginRuntime.BUILTIN,
            defaultEnabled = true,
            capabilities = capabilities,
        )
}
