package io.github.mangi.eta.plugin

import android.content.Context
import io.github.mangi.eta.agent.model.AgentPluginPolicyAccess
import io.github.mangi.eta.plugin.builtin.BuiltinPlugins
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PluginCompositionManagementEntryTest {
    private lateinit var context: Context

    @Before
    fun resetKernelAndPersistedComposition() {
        EtaKernel.shutdown()
        context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("eta_plugin_state", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun `management save entry survives kernel restart and changes active builtin instances`() {
        val edited = BuiltinPlugins.defaultComposition.copy(
            base = BuiltinPlugins.defaultComposition.base.map { entry ->
                when (entry.implementationId) {
                    "core.prompt" -> entry.copy(enabled = false)
                    "core.compaction" -> entry.copy(config = mapOf("maxSummaryChars" to 777))
                    else -> entry
                }
            },
        )

        assertNotNull(EtaKernel.install(context))
        EtaKernel.saveBuiltinComposition(PluginCompositionCodec.encode(edited))
        EtaKernel.shutdown()

        assertNotNull(EtaKernel.install(context))
        val host = requireNotNull(EtaKernel.pluginHost())
        assertTrue(host.status().none { it.implementationId == "core.prompt" })
        assertEquals(777, AgentPluginPolicyAccess.compaction(host).maxSummaryChars)
    }

    @Test
    fun `management save rejects invalid draft without replacing persisted composition`() {
        val original = PluginCompositionCodec.encode(BuiltinPlugins.defaultComposition)
        assertNotNull(EtaKernel.install(context))
        EtaKernel.saveBuiltinComposition(original)

        val invalid = original.replace("core.prompt", "unknown.core")
        runCatching { EtaKernel.saveBuiltinComposition(invalid) }
            .onSuccess { error("invalid composition draft was accepted") }

        EtaKernel.shutdown()
        assertNotNull(EtaKernel.install(context))
        assertEquals(
            BuiltinPlugins.defaultComposition.base.map { it.implementationId },
            requireNotNull(EtaKernel.pluginHost()).status().map { it.implementationId },
        )
    }
}
