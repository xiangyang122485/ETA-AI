package io.github.mangi.eta.plugin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginIdentityContractTest {
    @Test
    fun `composition entry keeps owner and implementation identities distinct`() {
        val manifest = manifest("demo.implementation")
        val entry = PluginCompositionEntry(
            instanceId = PluginCompositionId("demo.instance"),
            implementationId = manifest.id,
            manifest = manifest,
        )

        assertEquals("demo.instance", entry.identity.ownerId)
        assertEquals("demo.implementation", entry.identity.implementationId)
    }

    @Test
    fun `legacy host registration exposes explicit identity aliases`() {
        val host = PluginHost(MemoryPluginStateStore())
        val manifest = manifest("demo.legacy")
        var observed: PluginInstanceIdentity? = null
        val entry = PluginCompositionEntry(
            PluginCompositionId(manifest.id),
            manifest.id,
            manifest,
        )
        host.register(entry.identity, manifest, object : EtaPlugin {
            override fun enable(context: PluginContext) {
                observed = PluginInstanceIdentity(context.ownerId, context.implementationId)
            }
        })

        host.startAll()

        assertEquals(PluginInstanceIdentity(manifest.id, manifest.id), observed)
        val status = host.status().single()
        assertEquals(manifest.id, status.ownerId)
        assertEquals(manifest.id, status.implementationId)
        assertTrue(status.ownerId == status.implementationId)
    }

    private fun manifest(id: String) = PluginManifest(
        id = id,
        name = id,
        version = "1.0.0",
        runtime = PluginRuntime.BUILTIN,
        defaultEnabled = true,
    )
}
