package io.github.mangi.eta.ui.screens.plugins

import android.app.Instrumentation
import android.content.Intent
import android.content.IntentFilter
import android.os.SystemClock
import androidx.core.content.FileProvider
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.mangi.eta.data.model.AppearanceSettings
import io.github.mangi.eta.plugin.EtaKernel
import io.github.mangi.eta.plugin.PluginCapability
import io.github.mangi.eta.ui.MainActivity
import io.github.mangi.eta.ui.app.AgentAppTheme
import io.github.mangi.eta.ui.screens.plugins.PluginSettingsScreen
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class EtapImportConfirmationAndroidTest {
    @Test
    fun cancellingImportConfirmationDoesNotInstallPackage() = withPackagePickerResult { scenario, pluginId ->
        openPackagePicker()
        awaitUiText(CONFIRM_TITLE)
        awaitUiText(RISK_DISCLOSURE)
        awaitUiText(KEEP_DISABLED)

        clickUiText(CANCEL)

        awaitUiTextAbsent(CONFIRM_TITLE)
        scenario.onActivity {
            val host = requireNotNull(EtaKernel.pluginHost())
            assertTrue(host.status().none { it.id == pluginId })
        }
    }

    @Test
    fun confirmingImportInstallsPackageDisabledWithoutGrantingCapabilities() = withPackagePickerResult { scenario, pluginId ->
        openPackagePicker()
        awaitUiText(CONFIRM_TITLE)
        awaitUiText(RISK_DISCLOSURE)
        awaitUiText(KEEP_DISABLED)

        clickUiText(KEEP_DISABLED)

        awaitUiText("Installed $PACKAGE_NAME; it remains disabled until enabled.")
        scenario.onActivity {
            val host = requireNotNull(EtaKernel.pluginHost())
            assertEquals(PluginCapabilitySet, host.declaredCapabilities(pluginId))
            assertTrue(host.status().single { it.id == pluginId }.external)
            assertEquals(io.github.mangi.eta.plugin.PluginHost.PluginState.REGISTERED, host.status().single { it.id == pluginId }.state)
            assertTrue(host.explicitlyGrantedCapabilities(pluginId).isEmpty())
            assertFalse(host.isEnabled(pluginId))
            assertTrue(EtaKernel.uiPages(host).none { it.id == "$pluginId.page" })
        }
    }

    private fun withPackagePickerResult(block: (ActivityScenario<MainActivity>, String) -> Unit) {
        EtaKernel.shutdown()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val pluginId = "test.etap.import.${UUID.randomUUID().toString().replace('-', '.')}"
        checkNotNull(EtaKernel.install(context))
        val packageDirectory = java.io.File(context.cacheDir, "shared_images").apply { mkdirs() }
        val packageFile = java.io.File(packageDirectory, "$pluginId.etap")
        packageFile.writeBytes(packageArchive(pluginId))
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val pickerResult = Instrumentation.ActivityResult(
            android.app.Activity.RESULT_OK,
            Intent().setData(FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", packageFile))
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
        )
        instrumentation.addMonitor(IntentFilter(Intent.ACTION_OPEN_DOCUMENT), pickerResult, true)
        var scenario: ActivityScenario<MainActivity>? = null
        try {
            scenario = ActivityScenario.launch(MainActivity::class.java)
            scenario.onActivity { activity ->
                activity.setContent {
                    AgentAppTheme(appearance = AppearanceSettings()) {
                        PluginSettingsScreen(onBack = {}, onOpenPage = {})
                    }
                }
            }
            awaitUiText(IMPORT_ACTION)
            block(scenario, pluginId)
        } finally {
            scenario?.close()
            EtaKernel.pluginHost()?.let { host ->
                if (host.status().any { it.id == pluginId }) EtaKernel.uninstallEtapPackage(pluginId)
            }
            packageFile.delete()
            EtaKernel.shutdown()
        }
    }

    private fun openPackagePicker() {
        clickUiText(IMPORT_ACTION)
        awaitUiText(CONFIRM_TITLE)
    }

    private fun packageArchive(pluginId: String): ByteArray = ByteArrayOutputStream().use { output ->
        ZipOutputStream(output).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(JSONObject().put("manifest", JSONObject()
                .put("id", pluginId)
                .put("name", PACKAGE_NAME)
                .put("version", "1.0.0")
                .put("runtime", "JS")
                .put("defaultEnabled", false)
                .put("essential", false)
                .put("capabilities", JSONArray().put(PluginCapability.UI))
                .put("requires", JSONArray())
                .put("maxCrashes", 1))
                .toString().toByteArray(Charsets.UTF_8))
            zip.closeEntry()
        }
        output.toByteArray()
    }

    private fun clickUiText(text: String) {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val deadline = SystemClock.uptimeMillis() + 10_000L
        while (SystemClock.uptimeMillis() < deadline) {
            val node = automation.rootInActiveWindow?.findNode(text)
            if (node != null) {
                var target: AccessibilityNodeInfo? = node
                while (target != null && !target.isClickable) target = target.parent
                checkNotNull(target) { "Accessibility text '$text' has no clickable ancestor" }
                    .let { check(it.performAction(AccessibilityNodeInfo.ACTION_CLICK)) { "Could not click '$text'" } }
                return
            }
            SystemClock.sleep(16L)
        }
        error("Timed out finding accessibility text '$text'")
    }

    private fun awaitUiText(text: String) = awaitUiCondition(text) { it }

    private fun awaitUiTextAbsent(text: String) = awaitUiCondition(text) { !it }

    private fun awaitUiCondition(text: String, condition: (Boolean) -> Boolean) {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val deadline = SystemClock.uptimeMillis() + 10_000L
        while (SystemClock.uptimeMillis() < deadline) {
            val found = automation.rootInActiveWindow?.containsText(text) ?: false
            if (condition(found)) return
            SystemClock.sleep(16L)
        }
        error("Timed out waiting for accessibility text '$text'")
    }

    private fun AccessibilityNodeInfo.findNode(expected: String): AccessibilityNodeInfo? {
        if (text?.toString() == expected || contentDescription?.toString() == expected) return this
        for (index in 0 until childCount) {
            getChild(index)?.findNode(expected)?.let { return it }
        }
        return null
    }

    private fun AccessibilityNodeInfo.containsText(expected: String): Boolean = findNode(expected) != null

    private companion object {
        const val PACKAGE_NAME = "Import confirmation fixture"
        const val IMPORT_ACTION = "Import .etap package"
        const val CONFIRM_TITLE = "Trust this package source?"
        const val RISK_DISCLOSURE = "This app verifies package structure and local file integrity, but does not verify a publisher signature. Review the source before importing; any later capability grant is explicit and package updates do not inherit saved grants or configuration."
        const val KEEP_DISABLED = "Import and keep disabled"
        const val CANCEL = "Cancel"
        val PluginCapabilitySet = setOf(PluginCapability.UI)
    }
}
