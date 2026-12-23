package io.github.mangi.eta.ui.app

import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import android.content.Intent
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.mangi.eta.data.model.AppearanceSettings
import io.github.mangi.eta.plugin.EtaKernel
import io.github.mangi.eta.plugin.EtaPlugin
import io.github.mangi.eta.plugin.ExtensionPoints
import io.github.mangi.eta.plugin.MemoryPluginStateStore
import io.github.mangi.eta.plugin.PluginCapability
import io.github.mangi.eta.plugin.PluginContext
import io.github.mangi.eta.plugin.PluginHost
import io.github.mangi.eta.plugin.PluginManifest
import io.github.mangi.eta.plugin.PluginRuntime
import io.github.mangi.eta.plugin.UiPageContribution
import io.github.mangi.eta.ui.MainActivity
import io.github.mangi.eta.ui.navigation.AgentNavigator
import io.github.mangi.eta.ui.navigation.AppRoute
import io.github.mangi.eta.ui.components.ACTION_SPEECH_SETTINGS
import java.io.ByteArrayInputStream
import java.util.zip.ZipInputStream
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.nav.core.NavDisplay
import top.yukonga.miuix.kmp.nav.core.navBackStackOf

@RunWith(AndroidJUnit4::class)
class PluginNavigationAndroidTest {
    @Test
    fun disablingVisiblePluginReplacesItsPageWithPluginSettings() = withPluginNavigation(
        initialRoutes = listOf(AppRoute.PluginSettings, AppRoute.PluginPage(PAGE_ID)),
    ) { host, navigator, scenario ->
        awaitNavigation(scenario) { navigator.current() == AppRoute.PluginPage(PAGE_ID) }

        scenario.onActivity { host.disable(PLUGIN_ID) }

        awaitNavigation(scenario) { navigator.current() == AppRoute.PluginSettings }
        scenario.onActivity {
            assertEquals(listOf(AppRoute.PluginSettings), navigator.backStack.toList())
        }
    }

    @Test
    fun invalidPluginRouteBelowAnotherPageDoesNotPopThatPage() = withPluginNavigation(
        initialRoutes = listOf(AppRoute.PluginSettings, AppRoute.PluginPage(PAGE_ID)),
    ) { host, navigator, scenario ->
        awaitNavigation(scenario) { navigator.current() == AppRoute.PluginPage(PAGE_ID) }
        scenario.onActivity { navigator.push(AppRoute.Settings) }
        awaitNavigation(scenario) { navigator.current() == AppRoute.Settings }

        scenario.onActivity { host.disable(PLUGIN_ID) }

        scenario.onActivity {
            assertEquals(AppRoute.Settings, navigator.current())
            navigator.pop()
        }
        awaitNavigation(scenario) { navigator.current() == AppRoute.PluginSettings }
        scenario.onActivity {
            assertEquals(listOf(AppRoute.PluginSettings), navigator.backStack.toList())
        }
    }

    @Test
    fun revokingRealEtapUiGrantOnProductionPageReturnsToPluginSettings() = withProductionEtapNavigation { host, scenario ->
        openRealEtapPage(scenario)
        awaitUiText(ETAP_PAGE_TITLE)

        scenario.onActivity { host.revokeCapabilities(ETAP_PLUGIN_ID, setOf(PluginCapability.UI)) }

        awaitUiText(PLUGIN_STATUS_TITLE)
        awaitUiTextAbsent(ETAP_PAGE_TITLE)
    }

    @Test
    fun disablingVisibleRealEtapPageOnProductionRouteReturnsToPluginSettings() = withProductionEtapNavigation { host, scenario ->
        openRealEtapPage(scenario)
        awaitUiText(ETAP_PAGE_BODY)

        scenario.onActivity { host.disable(ETAP_PLUGIN_ID) }

        awaitUiText(PLUGIN_STATUS_TITLE)
        awaitUiTextAbsent(ETAP_PAGE_BODY)
    }

    @Test
    fun revokingRealEtapUiGrantBehindProductionSpeechRouteDoesNotPopUnrelatedRoute() = withProductionEtapNavigation { host, scenario ->
        openRealEtapPage(scenario)
        awaitUiText(ETAP_PAGE_BODY)
        openProductionSpeechRoute(scenario)
        awaitUiText(SPEECH_SETTINGS_TITLE)

        scenario.onActivity { host.revokeCapabilities(ETAP_PLUGIN_ID, setOf(PluginCapability.UI)) }
        awaitUiText(SPEECH_SETTINGS_TITLE)
        scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }

        awaitUiText(PLUGIN_STATUS_TITLE)
        awaitUiTextAbsent(ETAP_PAGE_BODY)
    }

    @Test
    fun disablingRealEtapPageBehindProductionSpeechRouteDoesNotPopUnrelatedRoute() = withProductionEtapNavigation { host, scenario ->
        openRealEtapPage(scenario)
        awaitUiText(ETAP_PAGE_TITLE)
        openProductionSpeechRoute(scenario)
        awaitUiText(SPEECH_SETTINGS_TITLE)

        scenario.onActivity { host.disable(ETAP_PLUGIN_ID) }
        scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }

        awaitUiText(PLUGIN_STATUS_TITLE)
        awaitUiTextAbsent(ETAP_PAGE_TITLE)
    }

    @Test
    fun reenabledRealEtapOwnerDoesNotRestoreRemovedProductionRoute() = withProductionEtapNavigation { host, scenario ->
        openRealEtapPage(scenario)
        awaitUiText(ETAP_PAGE_TITLE)
        openProductionSpeechRoute(scenario)
        awaitUiText(SPEECH_SETTINGS_TITLE)
        val previousGeneration = checkNotNull(host.activationGeneration(ETAP_PLUGIN_ID))

        scenario.onActivity { host.disable(ETAP_PLUGIN_ID) }
        awaitUiTextAbsent(ETAP_PAGE_BODY)
        scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        awaitUiText(PLUGIN_STATUS_TITLE)
        awaitUiTextAbsent(ETAP_PAGE_TITLE)

        scenario.onActivity { host.enable(ETAP_PLUGIN_ID, manual = true) }
        awaitCondition { host.activationGeneration(ETAP_PLUGIN_ID)?.let { it != previousGeneration } == true }
        awaitUiText(PLUGIN_STATUS_TITLE)
        awaitUiText(ETAP_PAGE_TITLE)
        awaitUiTextAbsent(ETAP_PAGE_BODY)
    }

    private fun withProductionEtapNavigation(
        block: (PluginHost, ActivityScenario<MainActivity>) -> Unit,
    ) {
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
            check(requireNotNull(EtaKernel.pluginHost()).status().none { it.id == ETAP_PLUGIN_ID }) {
                "$ETAP_PLUGIN_ID is already registered; refusing to reuse stale test state"
            }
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
        if (isUiTextVisible(ETAP_PAGE_BODY)) return
        if (!isUiTextVisible(PLUGIN_STATUS_TITLE)) {
            scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
            awaitUiText(PLUGIN_STATUS_TITLE)
        }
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
        val deadline = SystemClock.uptimeMillis() + 10_000L
        while (SystemClock.uptimeMillis() < deadline) {
            val node = automation.rootInActiveWindow?.findTextNode(text)
            if (node != null) {
                var target: AccessibilityNodeInfo? = node
                while (target != null && !target.isClickable) target = target.parent
                checkNotNull(target) { "Accessibility text '$text' has no clickable ancestor" }
                    .let { check(it.performAction(AccessibilityNodeInfo.ACTION_CLICK)) { "Could not click accessibility text '$text'" } }
                return
            }
            SystemClock.sleep(16L)
        }
        error("Timed out finding accessibility text '$text'")
    }

    private fun isUiTextVisible(text: String): Boolean =
        InstrumentationRegistry.getInstrumentation().uiAutomation.rootInActiveWindow?.findTextNode(text) != null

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

    private fun AccessibilityNodeInfo.containsText(expected: String): Boolean = findTextNode(expected) != null

    private fun AccessibilityNodeInfo.findTextNode(expected: String): AccessibilityNodeInfo? {
        if (text?.toString() == expected || contentDescription?.toString() == expected) return this
        for (index in 0 until childCount) {
            val match = getChild(index)?.findTextNode(expected)
            if (match != null) return match
        }
        return null
    }

    private fun awaitCondition(condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 10_000L
        while (SystemClock.uptimeMillis() < deadline) {
            if (condition()) return
            SystemClock.sleep(16L)
        }
        error("Condition did not become true before timeout")
    }

    private fun withPluginNavigation(
        initialRoutes: List<AppRoute>,
        block: (PluginHost, AgentNavigator, ActivityScenario<MainActivity>) -> Unit,
    ) {
        val host = PluginHost(
            store = MemoryPluginStateStore(),
            grantedCapabilities = setOf(PluginCapability.UI),
        )
        host.register(
            PluginManifest(
                id = PLUGIN_ID,
                name = "UI navigation fixture",
                version = "1.0.0",
                runtime = PluginRuntime.BUILTIN,
                defaultEnabled = true,
                capabilities = setOf(PluginCapability.UI),
            ),
            object : EtaPlugin {
                override fun enable(context: PluginContext) {
                    context.contribute(
                        ExtensionPoints.UI_PAGES,
                        UiPageContribution(
                            id = PAGE_ID,
                            title = "Navigation fixture page",
                            spec = JSONObject("""{"version":1,"sections":[{"kind":"text","text":"Fixture content"}]}"""),
                        ),
                    )
                }
            },
        )
        host.startAll()
        val navigator = AgentNavigator(navBackStackOf(*initialRoutes.toTypedArray()))
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            scenario.onActivity { activity ->
                activity.setContent {
                    AgentAppTheme(appearance = AppearanceSettings()) {
                        NavDisplay(
                            backStack = navigator.backStack,
                            onBack = navigator::pop,
                        ) {
                            entry<AppRoute.PluginSettings> {
                                Box(Modifier.fillMaxSize()) { Text("Plugin settings destination") }
                            }
                            entry<AppRoute.PluginPage> { route ->
                                PluginPageRoute(
                                    route = route,
                                    navigator = navigator,
                                    onBack = { navigator.pop() },
                                    onRunFeature = {},
                                    pluginHost = host,
                                )
                            }
                            entry<AppRoute.Settings> {
                                Box(Modifier.fillMaxSize()) { Text("Unrelated settings destination") }
                            }
                        }
                    }
                }
            }
            block(host, navigator, scenario)
        } finally {
            scenario.close()
            host.stopAll()
        }
    }

    private fun awaitNavigation(
        scenario: ActivityScenario<MainActivity>,
        condition: () -> Boolean,
    ) {
        val deadline = android.os.SystemClock.uptimeMillis() + 10_000L
        while (android.os.SystemClock.uptimeMillis() < deadline) {
            var reached = false
            scenario.onActivity { reached = condition() }
            if (reached) return
            android.os.SystemClock.sleep(16L)
        }
        error("Navigation did not reach the expected route before timeout")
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
        const val PLUGIN_ID = "test.plugin.navigation"
        const val PAGE_ID = "test.plugin.navigation.page"
    }
}
