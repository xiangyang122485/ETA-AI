package io.github.mangi.eta.ui.screens.plugins

import org.junit.Assert.assertEquals
import org.junit.Test

class EtapRegistryMirrorFallbackTest {
    @Test
    fun rawGitHubIndexUsesJsDelivrBeforeConfiguredMirrors() {
        assertEquals(
            listOf(
                "https://raw.githubusercontent.com/eta-plugins/registry/main/index.json",
                "https://cdn.jsdelivr.net/gh/eta-plugins/registry@main/index.json",
                "https://fastly.jsdelivr.net/gh/eta-plugins/registry@main/index.json",
                "https://backup.example/catalog.json",
            ),
            registryIndexFetchOrder(
                "https://raw.githubusercontent.com/eta-plugins/registry/main/index.json",
                listOf("https://backup.example/catalog.json"),
            ),
        )
    }

    @Test
    fun jsDelivrIndexGetsRawAndAlternateCdnFallbacks() {
        assertEquals(
            listOf(
                "https://cdn.jsdelivr.net/gh/eta-plugins/registry@main/index.json",
                "https://raw.githubusercontent.com/eta-plugins/registry/main/index.json",
                "https://fastly.jsdelivr.net/gh/eta-plugins/registry@main/index.json",
            ),
            registryIndexFetchOrder("https://cdn.jsdelivr.net/gh/eta-plugins/registry@main/index.json", emptyList()),
        )
    }

    @Test
    fun nonGitHubIndexDoesNotGainAnInferredMirror() {
        assertEquals(
            listOf("https://index.example/catalog.json", "https://mirror.example/catalog.json"),
            registryIndexFetchOrder(
                "https://index.example/catalog.json",
                listOf("https://mirror.example/catalog.json"),
            ),
        )
    }

    @Test
    fun primaryIsTriedFirstThenMirrorsInDeclaredOrderWithoutDuplicates() {
        assertEquals(
            listOf("https://index.example/catalog.json", "https://mirror.example/catalog.json", "https://backup.example/catalog.json"),
            registryIndexFetchOrder(
                "https://index.example/catalog.json",
                listOf(
                    "https://mirror.example/catalog.json",
                    "https://index.example/catalog.json",
                    "https://backup.example/catalog.json",
                    "https://mirror.example/catalog.json",
                ),
            ),
        )
    }
}
