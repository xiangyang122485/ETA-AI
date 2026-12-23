package io.github.mangi.eta.data.datastore

import io.github.mangi.eta.EtaApp
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = EtaApp::class, sdk = [36])
class EtapMarketIndexPreferenceTest {
    @Test
    fun indexSourcesPersistAndCanBeRemovedAtomically() = runBlocking {
        val original = SettingsDataStore.etapMarketIndexes()
        val first = EtapMarketIndexPreference("Community", "https://community.example/index.json")
        try {
            SettingsDataStore.addEtapMarketIndex(first)
            assertTrue(SettingsDataStore.etapMarketIndexes().contains(first))
            SettingsDataStore.setEtapMarketIndexEnabled(first.url, false)
            assertFalse(SettingsDataStore.etapMarketIndexes().single { it.url == first.url }.enabled)
            SettingsDataStore.setEtapMarketIndexEnabled(first.url, true)
            assertTrue(SettingsDataStore.etapMarketIndexes().single { it.url == first.url }.enabled)
            SettingsDataStore.removeEtapMarketIndex(first.url)
            assertFalse(SettingsDataStore.etapMarketIndexes().contains(first))
        } finally {
            SettingsDataStore.setEtapMarketIndexes(original)
        }
    }

    @Test
    fun mirrorUrlsPersistAndInvalidOrDuplicateMirrorsAreRejected() = runBlocking {
        val original = SettingsDataStore.etapMarketIndexes()
        val index = EtapMarketIndexPreference("Community", "https://community.example/index.json")
        val mirrors = listOf("https://mirror-one.example/index.json", "https://mirror-two.example/index.json")
        try {
            SettingsDataStore.addEtapMarketIndex(index)
            SettingsDataStore.setEtapMarketIndexMirrors(index.url, mirrors)
            assertEquals(mirrors, SettingsDataStore.etapMarketIndexes().single { it.url == index.url }.mirrorUrls)
            assertTrue(runCatching {
                SettingsDataStore.setEtapMarketIndexMirrors(index.url, listOf("http://mirror.example/index.json"))
            }.isFailure)
            assertTrue(runCatching {
                SettingsDataStore.setEtapMarketIndexMirrors(index.url, listOf(mirrors.first(), mirrors.first()))
            }.isFailure)
            assertTrue(runCatching {
                SettingsDataStore.setEtapMarketIndexMirrors(index.url, listOf(index.url))
            }.isFailure)
        } finally {
            SettingsDataStore.setEtapMarketIndexes(original)
        }
    }

    @Test
    fun duplicateAndNonHttpsSourcesAreRejected() = runBlocking {
        val original = SettingsDataStore.etapMarketIndexes()
        val index = EtapMarketIndexPreference("Community", "https://community.example/index.json")
        try {
            SettingsDataStore.addEtapMarketIndex(index)
            val duplicate = runCatching { SettingsDataStore.addEtapMarketIndex(index) }.exceptionOrNull()
            assertEquals("ETAP_MARKET_INDEX_DUPLICATE", duplicate?.message)
            val invalid = runCatching {
                SettingsDataStore.addEtapMarketIndex(EtapMarketIndexPreference("Insecure", "http://community.example/index.json"))
            }.exceptionOrNull()
            assertTrue(invalid is IllegalArgumentException)
        } finally {
            SettingsDataStore.setEtapMarketIndexes(original)
        }
    }
}
