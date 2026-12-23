package io.github.mangi.eta.plugin

import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.mangi.eta.data.model.AppearanceSettings
import io.github.mangi.eta.ui.MainActivity
import io.github.mangi.eta.ui.app.AgentAppTheme
import io.github.mangi.eta.ui.app.PluginPageRoute
import io.github.mangi.eta.ui.navigation.AgentNavigator
import io.github.mangi.eta.ui.navigation.AppRoute
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.json.JSONObject
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.nav.core.NavDisplay
import top.yukonga.miuix.kmp.nav.core.navBackStackOf

@RunWith(AndroidJUnit4::class)
class EtapUiPackageConsumptionDeviceTest {
    @Test
    fun uiGrantRendersInstalledEtapPageAndRevocationReturnsToPluginSettings() = withInstalledUiPackage { host, navigator, scenario, pluginId, pageId ->
        awaitUiText(PAGE_TITLE)
        awaitUiText(PAGE_BODY)

        scenario.onActivity { host.revokeCapabilities(pluginId, setOf(PluginCapability.UI)) }

        awaitUiText(SETTINGS_TEXT)
        awaitUiTextAbsent(PAGE_TITLE)
        awaitUiTextAbsent(PAGE_BODY)
        scenario.onActivity {
            assertEquals(AppRoute.PluginSettings, navigator.current())
            assertEquals(listOf(AppRoute.PluginSettings), navigator.backStack.toList())
        }
    }

    @Test
    fun disablingInstalledEtapPageRemovesItAndReturnsToPluginSettings() = withInstalledUiPackage { host, navigator, scenario, pluginId, pageId ->
        awaitUiText(PAGE_TITLE)
        awaitUiText(PAGE_BODY)

        scenario.onActivity { host.disable(pluginId) }

        awaitUiText(SETTINGS_TEXT)
        awaitUiTextAbsent(PAGE_TITLE)
        awaitUiTextAbsent(PAGE_BODY)
        scenario.onActivity {
            assertEquals(AppRoute.PluginSettings, navigator.current())
            assertEquals(listOf(AppRoute.PluginSettings), navigator.backStack.toList())
        }
    }

    private fun withInstalledUiPackage(
        block: (PluginHost, AgentNavigator, ActivityScenario<MainActivity>, String, String) -> Unit,
    ) {
        EtaKernel.shutdown()
        val pluginId = "test.etap.ui.${UUID.randomUUID().toString().replace('-', '.')}"
        val pageId = "$pluginId.page"
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        checkNotNull(EtaKernel.install(context))
        val manifest = uiOnlyPackageManifest(pluginId, pageId)
        EtaKernel.installEtapPackage(ByteArrayInputStream(packageArchive(manifest)))
        val host = requireNotNull(EtaKernel.pluginHost())
        host.grantCapabilities(pluginId, setOf(PluginCapability.UI))
        host.enable(pluginId, manual = true)
        assertEquals(setOf(PluginCapability.UI), host.grantedCapabilities(pluginId))

        val navigator = AgentNavigator(navBackStackOf(AppRoute.PluginSettings, AppRoute.PluginPage(pageId)))
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            scenario.onActivity { activity ->
                activity.setContent {
                    AgentAppTheme(appearance = AppearanceSettings()) {
                        NavDisplay(backStack = navigator.backStack, onBack = navigator::pop) {
                            entry<AppRoute.PluginSettings> {
                                Box(Modifier.fillMaxSize()) { Text(SETTINGS_TEXT) }
                            }
                            entry<AppRoute.PluginPage> { route ->
                                PluginPageRoute(
                                    route = route,
                                    navigator = navigator,
                                    onBack = navigator::pop,
                                    onRunFeature = {},
                                    pluginHost = host,
                                )
                            }
                        }
                    }
                }
            }
            block(host, navigator, scenario, pluginId, pageId)
        } finally {
            scenario.close()
            EtaKernel.shutdown()
        }
    }

    private fun uiOnlyPackageManifest(pluginId: String, pageId: String): String = JSONObject().apply {
        put("manifest", JSONObject().apply {
            put("id", pluginId)
            put("name", "ETAP UI device fixture")
            put("version", "1.0.0")
            put("runtime", "JS")
            put("defaultEnabled", false)
            put("essential", false)
            put("capabilities", org.json.JSONArray().put(PluginCapability.UI))
            put("requires", org.json.JSONArray())
            put("maxCrashes", 1)
        })
        put("uiPages", org.json.JSONArray().put(JSONObject().apply {
            put("id", pageId)
            put("title", PAGE_TITLE)
            put("spec", JSONObject().apply {
                put("version", 1)
                put("sections", org.json.JSONArray().put(JSONObject().apply {
                    put("kind", "text")
                    put("key", "$pageId.content")
                    put("text", PAGE_BODY)
                }))
            })
        }))
    }.toString()

    private fun packageArchive(manifest: String): ByteArray = ByteArrayOutputStream().use { output ->
        ZipOutputStream(output).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(manifest.toByteArray(Charsets.UTF_8))
            zip.closeEntry()
        }
        output.toByteArray()
    }

    private fun awaitUiText(text: String) = awaitUiCondition(text, "to appear") { it }

    private fun awaitUiTextAbsent(text: String) = awaitUiCondition(text, "to disappear") { !it }

    private fun awaitUiCondition(text: String, expectation: String, condition: (Boolean) -> Boolean) {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val deadline = SystemClock.uptimeMillis() + 10_000L
        while (SystemClock.uptimeMillis() < deadline) {
            val found = automation.rootInActiveWindow?.containsText(text) ?: false
            if (condition(found)) return
            SystemClock.sleep(16L)
        }
        error("Timed out waiting for accessibility text '$text' $expectation")
    }

    private fun AccessibilityNodeInfo.containsText(expected: String): Boolean {
        if (text?.toString() == expected || contentDescription?.toString() == expected) return true
        return (0 until childCount).any { getChild(it)?.containsText(expected) == true }
    }

    private companion object {
        const val PAGE_TITLE = "ETAP UI device fixture page"
        const val PAGE_BODY = "Installed declaration rendered by the host Compose page."
        const val SETTINGS_TEXT = "Plugin settings destination"
    }
}
