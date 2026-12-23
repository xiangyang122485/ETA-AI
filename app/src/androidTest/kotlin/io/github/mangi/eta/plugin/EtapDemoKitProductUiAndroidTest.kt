package io.github.mangi.eta.plugin

import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.runtime.mutableStateListOf
import androidx.activity.compose.setContent
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.mangi.eta.data.model.AppearanceSettings
import io.github.mangi.eta.ui.MainActivity
import io.github.mangi.eta.ui.app.AgentAppTheme
import io.github.mangi.eta.ui.app.PluginPageRoute
import io.github.mangi.eta.ui.navigation.AgentNavigator
import io.github.mangi.eta.ui.navigation.AppRoute
import io.github.mangi.eta.ui.screens.plugins.PluginSettingsScreen
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import top.yukonga.miuix.kmp.nav.core.NavDisplay
import top.yukonga.miuix.kmp.nav.core.navBackStackOf

@RunWith(AndroidJUnit4::class)
class EtapDemoKitProductUiAndroidTest {
    @Test
    fun repositorySampleRendersInProductScreensAndRevocationReturnsToSettings() {
        EtaKernel.shutdown()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val sample = context.assets.open(SAMPLE_ASSET).use { it.readBytes() }
        assertTrue(ZipInputStream(ByteArrayInputStream(sample)).use { zip ->
            generateSequence { zip.nextEntry?.name }.toSet().containsAll(setOf("manifest.json", "tools/demo_text_stats.js"))
        })
        assertNotNull(EtaKernel.install(context))
        val currentHost = requireNotNull(EtaKernel.pluginHost())
        var packageInstalled = false
        try {
            check(currentHost.status().none { it.id == PLUGIN_ID }) {
                "${PLUGIN_ID} is already registered; refusing to reuse stale test state"
            }
            val manifest = EtaKernel.installEtapPackage(ByteArrayInputStream(sampleWithFeatureButton(sample)))
            packageInstalled = true
            assertEquals(PLUGIN_ID, manifest.id)
            val host = requireNotNull(EtaKernel.pluginHost())
            host.grantCapabilities(PLUGIN_ID, setOf(PluginCapability.UI))
            host.enable(PLUGIN_ID, manual = true)
            assertTrue(PLUGIN_ID in host.status().map { it.id })

            val navigator = AgentNavigator(
                navBackStackOf(AppRoute.PluginSettings, AppRoute.PluginPage(PAGE_ID)),
            )
            val dispatchedFeatures = mutableStateListOf<String>()
            val dispatchedFeatureMessages = mutableStateListOf<String>()
            val scenario = ActivityScenario.launch(MainActivity::class.java)
            try {
                scenario.onActivity { activity ->
                    activity.setContent {
                        AgentAppTheme(appearance = AppearanceSettings()) {
                            NavDisplay(backStack = navigator.backStack, onBack = navigator::pop) {
                                entry<AppRoute.PluginSettings> {
                                    PluginSettingsScreen(
                                        onBack = navigator::pop,
                                        onOpenPage = { pageId -> navigator.push(AppRoute.PluginPage(pageId)) },
                                    )
                                }
                                entry<AppRoute.PluginPage> { route ->
                                    PluginPageRoute(
                                        route = route,
                                        navigator = navigator,
                                        onBack = navigator::pop,
                                        onRunFeature = { featureId ->
                                            dispatchedFeatures += featureId
                                            dispatchedFeatureMessages +=
                                                EtaKernel.runFeature(featureId, host)?.message.orEmpty()
                                        },
                                        pluginHost = host,
                                    )
                                }
                            }
                        }
                    }
                }

                awaitUiText(PAGE_TITLE)
                awaitUiText(PAGE_BODY)
                awaitUiText(FEATURE_LABEL)
                clickUiText(FEATURE_LABEL)
                awaitUiCondition(FEATURE_ID) { dispatchedFeatures.contains(FEATURE_ID) }
                awaitUiCondition(FEATURE_RESPONSE) { dispatchedFeatureMessages.contains(FEATURE_RESPONSE) }
                scenario.onActivity {
                    assertEquals(listOf(FEATURE_ID), dispatchedFeatures.toList())
                    assertEquals(listOf(FEATURE_RESPONSE), dispatchedFeatureMessages.toList())
                }
                scenario.onActivity {
                    host.revokeCapabilities(PLUGIN_ID, setOf(PluginCapability.UI))
                    assertTrue(EtaKernel.features(host).none { it.id == FEATURE_ID })
                    assertEquals(null, EtaKernel.runFeature(FEATURE_ID, host))
                }
                awaitUiText(SETTINGS_TITLE)
                awaitUiTextAbsent(PAGE_TITLE)
                awaitUiTextAbsent(PAGE_BODY)
                scenario.onActivity {
                    assertEquals(AppRoute.PluginSettings, navigator.current())
                    assertEquals(listOf(AppRoute.PluginSettings), navigator.backStack.toList())
                }
            } finally {
                scenario.close()
            }
        } finally {
            try {
                if (packageInstalled) EtaKernel.uninstallEtapPackage(PLUGIN_ID)
            } finally {
                EtaKernel.shutdown()
            }
        }
    }

    @Test
    fun staleFeatureIdDispatchUsesCurrentGenerationAfterReenable() {
        EtaKernel.shutdown()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val sample = context.assets.open(SAMPLE_ASSET).use { it.readBytes() }
        assertNotNull(EtaKernel.install(context))
        val host = requireNotNull(EtaKernel.pluginHost())
        var packageInstalled = false
        try {
            check(host.status().none { it.id == PLUGIN_ID })
            EtaKernel.installEtapPackage(ByteArrayInputStream(sampleWithFeatureButton(sample)))
            packageInstalled = true
            host.grantCapabilities(PLUGIN_ID, setOf(PluginCapability.UI))
            host.enable(PLUGIN_ID, manual = true)
            val staleGeneration = requireNotNull(host.activationGeneration(PLUGIN_ID))
            val route = AppRoute.PluginPage(PAGE_ID)
            val navigator = AgentNavigator(navBackStackOf(AppRoute.PluginSettings, route))
            val staleDispatches = mutableStateListOf<String>()
            val scenario = ActivityScenario.launch(MainActivity::class.java)
            try {
                scenario.onActivity { activity ->
                    activity.setContent {
                        AgentAppTheme(appearance = AppearanceSettings()) {
                            NavDisplay(backStack = navigator.backStack, onBack = navigator::pop) {
                                entry<AppRoute.PluginSettings> {
                                    PluginSettingsScreen(onBack = navigator::pop, onOpenPage = { navigator.push(AppRoute.PluginPage(it)) })
                                }
                                entry<AppRoute.PluginPage> { pageRoute ->
                                    PluginPageRoute(
                                        route = pageRoute,
                                        navigator = navigator,
                                        onBack = navigator::pop,
                                        onRunFeature = { featureId -> staleDispatches += featureId },
                                        pluginHost = host,
                                    )
                                }
                            }
                        }
                    }
                }
                awaitUiText(FEATURE_LABEL)
                clickUiText(FEATURE_LABEL)
                awaitUiCondition(FEATURE_ID) { staleDispatches.contains(FEATURE_ID) }

                scenario.onActivity { host.disable(PLUGIN_ID) }
                awaitUiTextAbsent(FEATURE_LABEL)
                scenario.onActivity {
                    assertFalse(host.isActive(PLUGIN_ID, staleGeneration))
                    assertEquals(AppRoute.PluginSettings, navigator.current())
                    assertEquals(listOf(AppRoute.PluginSettings), navigator.backStack.toList())
                    assertEquals(listOf(FEATURE_ID), staleDispatches.toList())

                    host.enable(PLUGIN_ID, manual = true)
                    val currentGeneration = requireNotNull(host.activationGeneration(PLUGIN_ID))
                    assertTrue(currentGeneration > staleGeneration)
                    assertFalse(host.isActive(PLUGIN_ID, staleGeneration))
                    assertEquals(FEATURE_RESPONSE, EtaKernel.runFeature(staleDispatches.single(), host)?.message)
                    assertTrue(staleDispatches.isEmpty())
                }
                awaitUiText(SETTINGS_TITLE)
                awaitUiTextAbsent(FEATURE_LABEL)
            } finally {
                scenario.close()
            }
        } finally {
            try {
                if (packageInstalled) EtaKernel.uninstallEtapPackage(PLUGIN_ID)
            } finally {
                EtaKernel.shutdown()
            }
        }
    }

    private fun sampleWithFeatureButton(sample: ByteArray): ByteArray {
        val output = ByteArrayOutputStream()
        ZipInputStream(ByteArrayInputStream(sample)).use { input ->
            ZipOutputStream(output).use { zip ->
                while (true) {
                    val entry = input.nextEntry ?: break
                    val payload = input.readBytes()
                    zip.putNextEntry(ZipEntry(entry.name))
                    if (entry.name == "manifest.json") {
                        val manifest = JSONObject(payload.toString(Charsets.UTF_8))
                        manifest.getJSONArray("uiPages").getJSONObject(0)
                            .getJSONObject("spec").getJSONArray("sections")
                            .put(JSONObject()
                                .put("kind", "button")
                                .put("key", "eta.demo.kit.reading-card.show")
                                .put("label", FEATURE_LABEL)
                                .put("feature", FEATURE_ID))
                        zip.write(manifest.toString().toByteArray(Charsets.UTF_8))
                    } else {
                        zip.write(payload)
                    }
                    zip.closeEntry()
                    input.closeEntry()
                }
            }
        }
        return output.toByteArray()
    }

    private fun clickUiText(text: String) {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val deadline = SystemClock.uptimeMillis() + 10_000L
        while (SystemClock.uptimeMillis() < deadline) {
            val node = automation.rootInActiveWindow?.findNode(text)
            if (node != null) {
                check(node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) { "Could not click '$text'" }
                return
            }
            SystemClock.sleep(16L)
        }
        error("Timed out finding accessibility text '$text'")
    }

    private fun AccessibilityNodeInfo.findNode(expected: String): AccessibilityNodeInfo? {
        if (text?.toString() == expected || contentDescription?.toString() == expected) {
            if (isClickable) return this
            for (index in 0 until childCount) {
                val child = getChild(index) ?: continue
                if (child.isClickable) return child
            }
        }
        for (index in 0 until childCount) {
            getChild(index)?.findNode(expected)?.let { return it }
        }
        return null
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

    private fun AccessibilityNodeInfo.containsText(expected: String): Boolean {
        if (text?.toString() == expected || contentDescription?.toString() == expected) return true
        return (0 until childCount).any { getChild(it)?.containsText(expected) == true }
    }

    private companion object {
        const val SAMPLE_ASSET = "eta-demo-kit.etap"
        const val PLUGIN_ID = "eta.demo.kit"
        const val PAGE_ID = "eta.demo.kit.reading-card"
        const val PAGE_TITLE = "Eta Demo Reading Card"
        const val PAGE_BODY = "Eta extensions are installed only when you choose, activated only after explicit capability grants, and removed from active surfaces when those grants are revoked."
        const val FEATURE_LABEL = "Show reading card"
        const val FEATURE_ID = "eta.demo.reading-card"
        const val FEATURE_RESPONSE = "Reading card: $PAGE_BODY"
        const val SETTINGS_TITLE = "Plugins"
    }
}
