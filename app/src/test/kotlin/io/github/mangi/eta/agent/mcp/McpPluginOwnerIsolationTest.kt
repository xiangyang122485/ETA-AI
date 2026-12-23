package io.github.mangi.eta.agent.mcp

import io.github.mangi.eta.plugin.EtaKernel
import io.github.mangi.eta.plugin.EtaPlugin
import io.github.mangi.eta.plugin.ExtensionPoints
import io.github.mangi.eta.plugin.MemoryPluginStateStore
import io.github.mangi.eta.plugin.McpServerContribution
import io.github.mangi.eta.plugin.PluginCapability
import io.github.mangi.eta.plugin.PluginHost
import io.github.mangi.eta.plugin.PluginInstanceIdentity
import io.github.mangi.eta.plugin.PluginManifest
import io.github.mangi.eta.plugin.PluginRuntime
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class McpPluginOwnerIsolationTest {
    @Test
    fun disablingOneOwnerClosesOnlyItsMcpLease() {
        val capabilities = setOf(PluginCapability.MCP, PluginCapability.NETWORK)
        val host = PluginHost(MemoryPluginStateStore(), capabilities)
        val implementationId = "test.mcp.shared-implementation"
        val firstOwner = "test.mcp.owner.one"
        val secondOwner = "test.mcp.owner.two"
        register(
            host,
            implementationId,
            firstOwner,
            "remote.one",
            "Remote one",
        )
        register(
            host,
            implementationId,
            secondOwner,
            "remote.two",
            "Remote two",
        )
        host.startAll()

        val bindings = EtaKernel.pluginMcpServers(host).associateBy { it.ownerId }
        assertEquals(setOf(firstOwner, secondOwner), bindings.keys)
        val firstClosed = AtomicInteger()
        val secondClosed = AtomicInteger()
        val firstLease = EtaKernel.registerPluginMcpClient(
            requireNotNull(bindings[firstOwner]),
            AutoCloseable { firstClosed.incrementAndGet() },
        )
        val secondLease = EtaKernel.registerPluginMcpClient(
            requireNotNull(bindings[secondOwner]),
            AutoCloseable { secondClosed.incrementAndGet() },
        )

        try {
            assertTrue(firstLease != null)
            assertTrue(secondLease != null)
            host.disable(firstOwner)
            assertEquals(1, firstClosed.get())
            assertEquals(0, secondClosed.get())
            assertFalse(EtaKernel.isPluginMcpBindingActive(requireNotNull(bindings[firstOwner])))
            assertTrue(EtaKernel.isPluginMcpBindingActive(requireNotNull(bindings[secondOwner])))
        } finally {
            if (host.activationGeneration(secondOwner) != null) host.disable(secondOwner) else secondLease?.close()
        }
        assertEquals(1, secondClosed.get())
    }

    private fun register(
        host: PluginHost,
        implementationId: String,
        ownerId: String,
        serverId: String,
        serverName: String,
    ) {
        val manifest = PluginManifest(
            id = implementationId,
            name = implementationId,
            version = "1.0.0",
            runtime = PluginRuntime.BUILTIN,
            defaultEnabled = true,
            capabilities = setOf(PluginCapability.MCP, PluginCapability.NETWORK),
        )
        host.register(
            PluginInstanceIdentity(ownerId, implementationId),
            manifest,
            object : EtaPlugin {
                override fun enable(context: io.github.mangi.eta.plugin.PluginContext) {
                    context.contribute(
                        ExtensionPoints.MCP_SERVERS,
                        McpServerContribution(
                            serverId,
                            JSONObject()
                                .put("id", serverId)
                                .put("name", serverName)
                                .put("url", "https://mcp.example.invalid/$serverId")
                                .put("transport", "http")
                                .put("enabled", true)
                                .put("protocolMode", "auto")
                                .put("authorizationType", "none"),
                        ),
                    )
                }
            },
        )
    }
}
