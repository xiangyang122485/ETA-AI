package io.github.mangi.eta.ui.screens.plugins

import io.github.mangi.eta.data.datastore.EtapMarketIndexPreference
import org.junit.Assert.assertEquals
import org.junit.Test

class EtapMarketIndexStatusTest {
    @Test
    fun enabledIndexShowsLoadStatusAndDisabledIndexHidesStaleStatus() {
        val enabled = EtapMarketIndexPreference("Community", "https://community.example/index.json", true)
        val disabled = enabled.copy(enabled = false)
        assertEquals(
            "https://community.example/index.json · Enabled · 12 plugins",
            marketIndexStatusLabel(enabled, "12 plugins"),
        )
        assertEquals(
            "https://community.example/index.json · Disabled",
            marketIndexStatusLabel(disabled, "Loading"),
        )
    }
}
