package io.github.mangi.eta.ui.screens.plugins

import io.github.mangi.eta.plugin.EtapRegistryCandidate
import io.github.mangi.eta.plugin.EtapRegistrySource
import org.junit.Assert.assertEquals
import org.junit.Test

class EtapRegistryPickerTest {
    private val candidate = EtapRegistryCandidate(
        pluginId = "eta.demo",
        name = "Demo Plugin",
        version = "1.2.3",
        archiveDigest = "a".repeat(64),
        source = EtapRegistrySource("remote", "https://registry.example/demo.etap", "publisher"),
        summary = "A sample assistant tool",
    )

    @Test
    fun searchMatchesIdNameVersionAndSummaryIgnoringCase() {
        listOf("ETA.DEMO", "demo plugin", "1.2.3", "assistant tool").forEach { query ->
            assertEquals(listOf(candidate), filterRegistryCandidates(listOf(candidate), query))
        }
    }

    @Test
    fun blankQueryReturnsAllAndUnknownQueryReturnsNone() {
        assertEquals(listOf(candidate), filterRegistryCandidates(listOf(candidate), "  "))
        assertEquals(emptyList<EtapRegistryCandidate>(), filterRegistryCandidates(listOf(candidate), "missing"))
    }
}
