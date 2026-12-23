package io.github.mangi.eta.data.datastore

import io.github.mangi.eta.data.repository.migration.EtaMigrationSettings
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SettingsMigrationSnapshotTest {
    private val context = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        SettingsDataStore.init(context)
        runBlocking {
            SettingsDataStore.setSelection(null, null)
            SettingsDataStore.setMemoryEnabled(true)
        }
    }

    @Test
    fun snapshotsOnlyAllowlistedKeys() = runBlocking {
        SettingsDataStore.setSelection("migration-provider-a", "model-a")
        SettingsDataStore.setMemoryEnabled(false)
        SettingsDataStore.setOfficialModelCatalogRevision(42)

        val snapshot = SettingsDataStore.migrationSnapshot()
        assertEquals(false, snapshot.booleans["memory_enabled"])
        assertTrue(snapshot.strings.containsKey("selected_model_id_by_provider.migration-provider-a"))
        // 同步时间戳镜像与目录修订号属于本机状态，不跟着迁移包走。
        assertFalse(snapshot.strings.keys.any { it.startsWith("free_pool_synced_at_") })
        assertTrue(snapshot.longs.keys.none { it.contains("catalog_revision") })
        assertTrue(snapshot.ints.keys.none { it.contains("catalog_revision") })
    }

    @Test
    fun restoreWritesAllowlistedValuesAndPrunesDynamicModelKeys() = runBlocking {
        SettingsDataStore.setSelection("migration-provider-a", "model-a")
        SettingsDataStore.setMemoryEnabled(false)
        val snapshot = SettingsDataStore.migrationSnapshot()

        SettingsDataStore.setMemoryEnabled(true)
        SettingsDataStore.setSelection("migration-provider-b", "model-b")
        SettingsDataStore.restoreMigrationSettings(snapshot, chatBackgroundPath = null)

        assertEquals(false, SettingsDataStore.settings().memoryEnabled)
        val dynamicKeys = SettingsDataStore.migrationSnapshot().strings.keys
            .filter { it.startsWith("selected_model_id_by_provider.") }
            .toSet()
        assertEquals(setOf("selected_model_id_by_provider.migration-provider-a"), dynamicKeys)
    }

    @Test
    fun restoreIgnoresUnlistedKeysFromHandEditedPackages() = runBlocking {
        val forged = EtaMigrationSettings(
            strings = mapOf(
                "free_pool_synced_at_openai" to "999",
                "eta_adb_endpoint" to "forged",
            ),
            booleans = mapOf("app_adb_enabled" to true),
            ints = mapOf("notification_history_limit" to 9999),
            floats = mapOf("appearance_text_scale" to 1.5f),
        )
        SettingsDataStore.restoreMigrationSettings(forged, chatBackgroundPath = null)

        val snapshot = SettingsDataStore.migrationSnapshot()
        assertFalse(snapshot.strings.containsKey("free_pool_synced_at_openai"))
        assertFalse(snapshot.strings.containsKey("eta_adb_endpoint"))
        assertFalse(snapshot.booleans.containsKey("app_adb_enabled"))
        assertFalse(snapshot.ints.containsKey("notification_history_limit"))
        // 允许清单内的键照常写入。
        assertEquals(1.5f, snapshot.floats["appearance_text_scale"])
    }
}
