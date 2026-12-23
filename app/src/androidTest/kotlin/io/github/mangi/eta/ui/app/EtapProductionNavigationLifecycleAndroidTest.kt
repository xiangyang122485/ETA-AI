package io.github.mangi.eta.ui.app

import android.content.Intent
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.mangi.eta.plugin.EtaKernel
import io.github.mangi.eta.plugin.PluginCapability
import io.github.mangi.eta.plugin.PluginHost
import io.github.mangi.eta.ui.MainActivity
import io.github.mangi.eta.ui.components.ACTION_SPEECH_SETTINGS
import java.io.ByteArrayInputStream
import java.util.zip.ZipInputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class EtapProductionNavigationLifecycleAndroidTest {
    @Test
    fun revokingVisibleRealEtapPageReturnsToProductionPluginSettings() = withProductionEtapNavigation { host, scenario ->
        openRealEtapPage(scenario)

        scenario.onActivity { host.revokeCapabilities(ETAP_PLUGIN_ID, setOf(PluginCapability.UI)) }

        awaitUiText(PLUGIN_STATUS_TITLE)
        awaitUiTextAbsent(ETAP_PAGE_TITLE)
    }

    @Test
    fun disablingVisibleRealEtapPageReturnsToProductionPluginSettings() = withProductionEtapNavigation { host, scenario ->
        openRealEtapPage(scenario)

        scenario.onActivity { host.disable(ETAP_PLUGIN_ID) }

        awaitUiText(PLUGIN_STATUS_TITLE)
        awaitUiTextAbsent(ETAP_PAGE_BODY)
    }

    @Test
    fun disablingNonCurrentRealEtapPagePreservesUnrelatedRouteAndDoesNotRestoreItAfterReenable() =
        withProductionEtapNavigation { host, scenario ->
            openRealEtapPage(scenario)
            openProductionSpeechRoute(scenario)
            val previousGeneration = checkNotNull(host.activationGeneration(ETAP_PLUGIN_ID))

            scenario.onActivity { host.disable(ETAP_PLUGIN_ID) }
            awaitUiText(SPEECH_SETTINGS_TITLE)
            awaitUiTextAbsent(ETAP_PAGE_TITLE)

            scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
            awaitUiText(PLUGIN_STATUS_TITLE)
            awaitUiTextAbsent(ETAP_PAGE_BODY)

            scenario.onActivity { host.enable(ETAP_PLUGIN_ID, manual = true) }
            awaitCondition { host.activationGeneration(ETAP_PLUGIN_ID)?.let { it != previousGeneration } == true }
            awaitUiText(PLUGIN_STATUS_TITLE)
            awaitUiText(ETAP_PAGE_TITLE)
            awaitUiTextAbsent(ETAP_PAGE_BODY)

            scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
            awaitUiText(SETTINGS_ROUTE_TITLE)
            awaitUiTextAbsent(ETAP_PAGE_TITLE)
        }

    private fun withProductionEtapNavigation(block: (PluginHost, ActivityScenario<MainActivity>) -> Unit) {
        EtaKernel.shutdown()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        checkNotNull(EtaKernel.install(context))
        var packageInstalled = false
        var scenario: ActivityScenario<MainActivity>? = null
        try {
            val sample = context.assets.open(ETAP_SAMPLE_ASSET).use { it.readBytes() }
            assertTrue(ZipInputStream(ByteArrayInputStream(sample)).use { archive ->
                generateSequence { archive.nextEntry?.name }.toSet()
                    .containsAll(setOf("manifest.json", "tools/demo_text_stats.js"))
            })
            checkNotNull(EtaKernel.pluginHost()).status().none { it.id == ETAP_PLUGIN_ID }
            EtaKernel.installEtapPackage(ByteArrayInputStream(sample))
            packageInstalled = true
            val host = requireNotNull(EtaKernel.pluginHost())
            host.grantCapabilities(ETAP_PLUGIN_ID, setOf(PluginCapability.UI))
            host.enable(ETAP_PLUGIN_ID, manual = true)
            assertTrue(EtaKernel.uiPages(host).any { it.id == ETAP_PAGE_ID })

            scenario = ActivityScenario.launch(MainActivity::class.java)
            awaitUiText(SETTINGS_ROUTE_TITLE)
            clickUiText(SETTINGS_ROUTE_TITLE)
            awaitUiText(PLUGINS_ROUTE_TITLE)
            clickUiText(PLUGINS_ROUTE_TITLE)
            awaitUiText(PLUGIN_STATUS_TITLE)
            block(host, checkNotNull(scenario))
        } finally {
            scenario?.close()
            try {
                if (packageInstalled) EtaKernel.uninstallEtapPackage(ETAP_PLUGIN_ID)
            } finally {
                EtaKernel.shutdown()
            }
        }
    }

    private fun openRealEtapPage(scenario: ActivityScenario<MainActivity>) {
        awaitUiText(ETAP_PAGE_TITLE)
        clickUiText(ETAP_PAGE_TITLE)
        awaitUiText(ETAP_PAGE_BODY)
    }

    private fun openProductionSpeechRoute(scenario: ActivityScenario<MainActivity>) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        context.startActivity(
            Intent(context, MainActivity::class.java)
                .setAction(ACTION_SPEECH_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        awaitUiText(SPEECH_SETTINGS_TITLE)
    }

    private fun clickUiText(text: String) {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val deadline = SystemClock.uptimeMillis() + TIMEOUT_MILLIS
        while (SystemClock.uptimeMillis() < deadline) {
            val node = automation.rootInActiveWindow?.findTextNode(text)
            if (node != null) {
                var target: AccessibilityNodeInfo? = node
                while (target != null && !target.isClickable) target = target.parent
                checkNotNull(target) { "Accessibility text '$text' has no clickable ancestor" }
                    .let { check(it.performAction(AccessibilityNodeInfo.ACTION_CLICK)) { "Could not click '$text'" } }
                return
            }
            SystemClock.sleep(POLL_MILLIS)
        }
        error("Timed out finding accessibility text '$text'")
    }

    private fun awaitUiText(text: String) = awaitUiCondition(text) { it }

    private fun awaitUiTextAbsent(text: String) = awaitUiCondition(text) { !it }

    private fun awaitUiCondition(text: String, condition: (Boolean) -> Boolean) {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val deadline = SystemClock.uptimeMillis() + TIMEOUT_MILLIS
        while (SystemClock.uptimeMillis() < deadline) {
            val found = automation.rootInActiveWindow?.findTextNode(text) != null
            if (condition(found)) return
            SystemClock.sleep(POLL_MILLIS)
        }
        error("Timed out waiting for accessibility text '$text'")
    }

    private fun AccessibilityNodeInfo.findTextNode(expected: String): AccessibilityNodeInfo? {
        if (text?.toString() == expected || contentDescription?.toString() == expected) return this
        for (index in 0 until childCount) {
            val match = getChild(index)?.findTextNode(expected)
            if (match != null) return match
        }
        return null
    }

    private fun awaitCondition(condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + TIMEOUT_MILLIS
        while (SystemClock.uptimeMillis() < deadline) {
            if (condition()) return
            SystemClock.sleep(POLL_MILLIS)
        }
        error("Condition did not become true before timeout")
    }

    private companion object {
        const val ETAP_SAMPLE_ASSET = "eta-demo-kit.etap"
        const val ETAP_PLUGIN_ID = "eta.demo.kit"
        const val ETAP_PAGE_ID = "eta.demo.kit.reading-card"
        const val ETAP_PAGE_TITLE = "Eta Demo Reading Card"
        const val ETAP_PAGE_BODY = "Eta extensions are installed only when you choose, activated only after explicit capability grants, and removed from active surfaces when those grants are revoked."
        const val SETTINGS_ROUTE_TITLE = "Settings"
        const val PLUGINS_ROUTE_TITLE = "Plugins"
        const val PLUGIN_STATUS_TITLE = "Registered plugins"
        const val SPEECH_SETTINGS_TITLE = "Speech"
        const val TIMEOUT_MILLIS = 10_000L
        const val POLL_MILLIS = 16L
    }
}
