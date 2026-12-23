package io.github.mangi.eta.ui.app

import android.app.Application
import io.github.mangi.eta.R
import io.github.mangi.eta.plugin.EtaKernel
import io.github.mangi.eta.plugin.EtaPlugin
import io.github.mangi.eta.plugin.ExtensionPoints
import io.github.mangi.eta.plugin.FeatureContribution
import io.github.mangi.eta.plugin.MemoryPluginStateStore
import io.github.mangi.eta.plugin.PluginCapability
import io.github.mangi.eta.plugin.PluginContext
import io.github.mangi.eta.plugin.PluginHost
import io.github.mangi.eta.plugin.PluginManifest
import io.github.mangi.eta.plugin.PluginRuntime
import io.github.mangi.eta.plugin.SettingsEntryContribution
import io.github.mangi.eta.plugin.SkillContribution
import io.github.mangi.eta.plugin.UiPageContribution
import io.github.mangi.eta.ui.model.SkillItemUi
import io.github.mangi.eta.ui.screens.skills.skillsWithActivePlugins
import io.github.mangi.eta.ui.navigation.AgentNavigator
import io.github.mangi.eta.ui.navigation.AppRoute
import io.github.mangi.eta.ui.screens.plugins.formatPluginFeatureFeedback
import io.github.mangi.eta.ui.screens.plugins.pluginCapabilityLabelRes
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import top.yukonga.miuix.kmp.nav.core.rememberNavBackStack

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class PluginUiTest {
    @Test
    fun invalidPluginRouteReconcilesOnlyWhenStillCurrent() {
        val page = AppRoute.PluginPage("missing")
        assertTrue(shouldReconcilePluginPageRoute(page, page, pageIsActive = false))
        assertFalse(shouldReconcilePluginPageRoute(page, AppRoute.Settings, pageIsActive = false))
        assertFalse(shouldReconcilePluginPageRoute(page, page, pageIsActive = true))
    }

    @Test
    fun surfaceChangeRemovesInactiveRoutesAnywhereInTheBackStackWithoutDroppingUnrelatedPages() {
        val pluginSettings = AppRoute.PluginSettings
        val pageOne = AppRoute.PluginPage("demo.one")
        val settings = AppRoute.Settings
        val pageTwo = AppRoute.PluginPage("demo.two")
        val navigator = AgentNavigator(top.yukonga.miuix.kmp.nav.core.navBackStackOf(
            pluginSettings,
            pageOne,
            settings,
            pageTwo,
        ))

        reconcileInactivePluginPageRoutes(
            routes = navigator.backStack.filterIsInstance<AppRoute.PluginPage>(),
            activePageIds = emptySet(),
            navigator = navigator,
        )

        assertEquals(listOf(pluginSettings, settings), navigator.backStack.toList())
        assertEquals(settings, navigator.current())

        navigator.push(pageOne)
        assertEquals(pageOne, navigator.current())
        reconcileInactivePluginPageRoutes(
            routes = navigator.backStack.filterIsInstance<AppRoute.PluginPage>(),
            activePageIds = emptySet(),
            navigator = navigator,
        )
        assertEquals(listOf(pluginSettings, settings), navigator.backStack.toList())
        assertEquals(settings, navigator.current())
    }

    @Test
    fun uiSettingsEntriesAreRemovedAndRestoredWithPluginSurfaceRevision() {
        val host = enabledHost()
        val enabledRevision = host.surfaceRevision.value
        assertEquals(listOf("demo.page"), EtaKernel.settingsEntries(host).map { it.id })

        host.disable(PLUGIN_ID)
        val disabledRevision = host.surfaceRevision.value
        assertTrue(disabledRevision > enabledRevision)
        assertTrue(EtaKernel.settingsEntries(host).isEmpty())

        host.enable(PLUGIN_ID, manual = true)
        assertTrue(host.surfaceRevision.value > disabledRevision)
        assertEquals(listOf("demo.page"), EtaKernel.settingsEntries(host).map { it.id })
    }

    @Test
    fun revokedUiEntryDisappearsAndRouteReturnsToItsOrigin() {
        val host = enabledHost()
        for (origin in listOf(AppRoute.Settings, AppRoute.PluginSettings)) {
            val navigator = AgentNavigator(top.yukonga.miuix.kmp.nav.core.navBackStackOf(AppRoute.Home, origin, pageRoute))
            val revision = host.surfaceRevision.value
            host.revokeCapabilities(PLUGIN_ID, setOf(PluginCapability.UI))
            assertTrue(host.surfaceRevision.value > revision)
            assertTrue(EtaKernel.settingsEntries(host).isEmpty())

            reconcileInactivePluginPageRoutes(
                routes = navigator.backStack.filterIsInstance<AppRoute.PluginPage>(),
                activePageIds = EtaKernel.uiPages(host).map { it.id }.toSet(),
                navigator = navigator,
            )
            assertEquals(listOf(AppRoute.Home, origin), navigator.backStack.toList())

            host.grantCapabilities(PLUGIN_ID, setOf(PluginCapability.UI))
            host.enable(PLUGIN_ID, manual = true)
            assertEquals(listOf(pageRoute.pageId), EtaKernel.settingsEntries(host).map { it.id })
            assertEquals(origin, navigator.current())
        }
    }

    @Test
    fun externalCapabilitiesNeverBorrowTheAgentToolsLabel() {
        assertEquals(R.string.plugins_capability_agent_tools, pluginCapabilityLabelRes(PluginCapability.AGENT_TOOLS))
        assertEquals(R.string.ui_system_prompt_word_193981, pluginCapabilityLabelRes(PluginCapability.PROMPT))
        assertEquals(R.string.route_mcp_servers, pluginCapabilityLabelRes(PluginCapability.MCP))
        assertNotEquals(R.string.plugins_capability_agent_tools, pluginCapabilityLabelRes(PluginCapability.NETWORK))
    }

    @Test
    fun skillListTracksActiveContributionsWithoutMutatingLocalSkills() {
        val host = enabledHost()
        val local = SkillItemUi("local", "Local skill", "", "user", enabled = true, installed = true, capabilities = emptyList())
        val enabledRevision = host.surfaceRevision.value
        assertEquals(listOf("local", "demo.skill"), skillsWithActivePlugins(listOf(local), EtaKernel.skillEntries(host)).map { it.id })
        assertEquals("plugin:$PLUGIN_ID", skillsWithActivePlugins(emptyList(), EtaKernel.skillEntries(host)).single().source)

        val conflict = local.copy(id = "demo.skill")
        assertEquals(listOf(conflict), skillsWithActivePlugins(listOf(conflict), EtaKernel.skillEntries(host)))

        host.revokeCapabilities(PLUGIN_ID, setOf(PluginCapability.SKILLS))
        assertTrue(host.surfaceRevision.value > enabledRevision)
        assertEquals(listOf(local), skillsWithActivePlugins(listOf(local), EtaKernel.skillEntries(host)))

        host.grantCapabilities(PLUGIN_ID, setOf(PluginCapability.SKILLS))
        host.enable(PLUGIN_ID, manual = true)
        assertEquals(listOf("local", "demo.skill"), skillsWithActivePlugins(listOf(local), EtaKernel.skillEntries(host)).map { it.id })

        host.setSafeMode(true)
        assertEquals(listOf(local), skillsWithActivePlugins(listOf(local), EtaKernel.skillEntries(host)))
    }

    @Test
    fun featureSuccessShowsLocalizedCompletionAndPayload() {
        val context = RuntimeEnvironment.getApplication()
        val outcome = EtaKernel.runFeature(FEATURE_ID, enabledHost())

        assertEquals(
            "${context.getString(R.string.tool_status_success)}\nPlugin response",
            formatPluginFeatureFeedback(context, outcome),
        )
    }

    @Test
    fun featureErrorUnavailableAndBlankResultNeverShowSuccessOrId() {
        val context = RuntimeEnvironment.getApplication()
        val host = enabledHost { error("feature exploded") }
        val failed = context.getString(R.string.tool_status_failed)

        val failureFeedback = formatPluginFeatureFeedback(context, EtaKernel.runFeature(FEATURE_ID, host))
        assertTrue(failureFeedback.startsWith("$failed\n"))
        assertFalse(failureFeedback.contains(PLUGIN_ID))
        assertEquals(failed, formatPluginFeatureFeedback(context, EtaKernel.runFeature("demo.missing", host)))
        assertEquals(
            failed,
            formatPluginFeatureFeedback(context, EtaKernel.runFeature(FEATURE_ID, enabledHost { "  " })),
        )
    }

    private fun enabledHost(handler: () -> String = { "Plugin response" }): PluginHost {
        val host = PluginHost(
            store = MemoryPluginStateStore(),
            grantedCapabilities = setOf(PluginCapability.UI, PluginCapability.SKILLS),
            requireExplicitCapabilityGrants = true,
        )
        host.register(
            PluginManifest(
                id = PLUGIN_ID,
                name = "Demo UI",
                version = "1.0.0",
                runtime = PluginRuntime.BUILTIN,
                defaultEnabled = true,
                capabilities = setOf(PluginCapability.UI, PluginCapability.SKILLS),
                maxCrashes = 1,
            ),
            object : EtaPlugin {
                override fun enable(context: PluginContext) {
                    context.contribute(
                        ExtensionPoints.UI_PAGES,
                        UiPageContribution(pageRoute.pageId, "Demo page", JSONObject("""{"version":1,"sections":[]}""")),
                    )
                    context.contribute(
                        ExtensionPoints.SETTINGS_ENTRIES,
                        SettingsEntryContribution(pageRoute.pageId, "Demo page", "Open demo page"),
                    )
                    context.contribute(
                        ExtensionPoints.FEATURES,
                        FeatureContribution(id = FEATURE_ID, title = "Demo feature", handler = handler),
                    )
                    context.contribute(
                        ExtensionPoints.SKILLS,
                        SkillContribution("demo.skill", "Demo skill", "Demo description", "# Demo"),
                    )
                }
            },
        )
        host.grantCapabilities(PLUGIN_ID, setOf(PluginCapability.UI, PluginCapability.SKILLS))
        host.startAll()
        return host
    }

    private val pageRoute = AppRoute.PluginPage("demo.page")

    private companion object {
        const val PLUGIN_ID = "demo.ui"
        const val FEATURE_ID = "demo.feature"
    }
}
