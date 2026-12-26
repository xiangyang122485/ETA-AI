package io.github.mangi.eta.plugin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginProviderHubTest {
    @Test
    fun healthTracksFailureAndSuccessPerDomainAndKey() {
        PluginProviderHub.clearHealthForTest()
        PluginProviderHub.recordFailure(PluginProviderHub.Domain.WEB_SEARCH, "owner/search", "SEARCH_PLUGIN_FAILED", 120L)
        val failed = PluginProviderHub.health(PluginProviderHub.Domain.WEB_SEARCH, "owner/search")
        assertNotNull(failed)
        assertEquals("SEARCH_PLUGIN_FAILED", failed!!.lastError)
        assertEquals(1, failed.consecutiveFailures)
        assertEquals(120L, failed.lastFailureMs)
        assertNull(PluginProviderHub.health(PluginProviderHub.Domain.WEB_FETCH, "owner/search"))

        PluginProviderHub.recordSuccess(PluginProviderHub.Domain.WEB_SEARCH, "owner/search", 45L)
        val recovered = PluginProviderHub.health(PluginProviderHub.Domain.WEB_SEARCH, "owner/search")!!
        assertEquals(0, recovered.consecutiveFailures)
        assertEquals(45L, recovered.lastSuccessMs)
        assertEquals("SEARCH_PLUGIN_FAILED", recovered.lastError)
    }

    @Test
    fun selectedAvailabilityDetectsMissingPlugin() {
        val providers = listOf(PluginProviderHub.Option("owner/a", "owner · A"))
        val blank = PluginProviderHub.State(PluginProviderHub.Domain.MEMORY, "", providers)
        assertTrue(blank.selectedAvailable)
        val active = PluginProviderHub.State(PluginProviderHub.Domain.MEMORY, "owner/a", providers)
        assertTrue(active.selectedAvailable)
        val missing = PluginProviderHub.State(PluginProviderHub.Domain.MEMORY, "owner/gone", providers)
        assertFalse(missing.selectedAvailable)
    }

    @Test
    fun domainsHaveStableUniqueIds() {
        val ids = PluginProviderHub.Domain.entries.map { it.id }
        assertEquals(ids.distinct(), ids)
        assertEquals(8, ids.size)
    }
}
