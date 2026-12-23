package io.github.mangi.eta.plugin

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import io.github.mangi.eta.R
import io.github.mangi.eta.ui.screens.plugins.runPluginFeatureWithFeedback
import java.io.ByteArrayInputStream
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class EtapDemoFeatureDispatchConsumerTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun productionFeatureButtonDispatchRequiresCurrentUiGrantAndActivation() = runBlocking {
        EtaKernel.shutdown()
        val app = RuntimeEnvironment.getApplication()
        val filesRoot = temporaryFolder.newFolder("feature-dispatch-files")
        val preferencesPrefix = "feature-dispatch-${UUID.randomUUID()}"
        val context = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = filesRoot
            override fun getSharedPreferences(name: String, mode: Int) =
                app.getSharedPreferences("$preferencesPrefix-$name", mode)
        }
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()

        try {
            assertTrue(EtaKernel.install(context, builtinComposition = PluginCompositionSpec(base = emptyList())) != null)
            val manifest = EtaKernel.installEtapPackage(ByteArrayInputStream(samplePackage().readBytes()))
            val host = requireNotNull(EtaKernel.pluginHost())
            val featureId = "eta.demo.reading-card"
            val expectedResponse = "Reading card: Eta extensions are installed only when you choose, activated only after explicit capability grants, and removed from active surfaces when those grants are revoked."

            host.grantCapabilities(manifest.id, manifest.capabilities - PluginCapability.UI)
            assertEquals(
                "CAPABILITY_DENIED",
                runCatching { host.enable(manifest.id, manual = true) }.exceptionOrNull()?.let { (it as? PluginException)?.code },
            )
            assertTrue(EtaKernel.features(host).isEmpty())

            host.grantCapabilities(manifest.id, setOf(PluginCapability.UI))
            host.enable(manifest.id, manual = true)
            assertEquals(listOf(featureId), EtaKernel.features(host).map { it.id })

            runPluginFeatureWithFeedback(context, featureId)
            assertEquals(
                "${context.getString(R.string.tool_status_success)}\n$expectedResponse",
                ShadowToast.getTextOfLatestToast(),
            )

            host.disable(manifest.id)
            assertFalse(host.isEnabled(manifest.id))
            runPluginFeatureWithFeedback(context, featureId)
            assertEquals(context.getString(R.string.tool_status_failed), ShadowToast.getTextOfLatestToast())

            host.grantCapabilities(manifest.id, setOf(PluginCapability.UI))
            host.enable(manifest.id, manual = true)
            assertEquals(listOf(featureId), EtaKernel.features(host).map { it.id })
            host.revokeCapabilities(manifest.id, setOf(PluginCapability.UI))
            assertFalse(host.isEnabled(manifest.id))
            assertTrue(EtaKernel.features(host).isEmpty())

            runPluginFeatureWithFeedback(context, featureId)
            assertEquals(context.getString(R.string.tool_status_failed), ShadowToast.getTextOfLatestToast())
        } finally {
            try {
                EtaKernel.shutdown()
            } finally {
                Thread.setDefaultUncaughtExceptionHandler(previousHandler)
            }
        }
    }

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
}
