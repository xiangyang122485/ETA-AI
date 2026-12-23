package io.github.mangi.eta.data.repository

import io.github.mangi.eta.data.datastore.SettingsDataStore
import io.github.mangi.eta.data.model.VirtualScreenSettings
import kotlinx.coroutines.flow.Flow

object VirtualScreenSettingsRepository {
    fun settingsFlow(): Flow<VirtualScreenSettings> = SettingsDataStore.virtualScreenSettingsFlow()

    suspend fun settings(): VirtualScreenSettings = SettingsDataStore.settings().virtualScreen

    suspend fun update(transform: (VirtualScreenSettings) -> VirtualScreenSettings) {
        SettingsDataStore.updateVirtualScreenSettings(transform)
    }
}
