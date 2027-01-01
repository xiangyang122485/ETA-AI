package io.github.mangi.eta.agent.pet

import android.content.Context
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

class PetMarketStore(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("eta_pet_market", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun sources(): List<PetMarketSource> {
        val raw = prefs.getString(KEY_SOURCES, null)
        if (raw.isNullOrBlank()) return builtinSources()
        return runCatching { json.decodeFromString<List<PetMarketSource>>(raw) }
            .getOrElse { builtinSources() }
    }

    fun saveSources(sources: List<PetMarketSource>) {
        prefs.edit().putString(KEY_SOURCES, json.encodeToString(sources)).apply()
    }

    fun filters(): PetFilterSettings {
        val raw = prefs.getString(KEY_FILTERS, null) ?: return PetFilterSettings()
        return runCatching { json.decodeFromString<PetFilterSettings>(raw) }.getOrElse { PetFilterSettings() }
    }

    fun saveFilters(filters: PetFilterSettings) {
        prefs.edit().putString(KEY_FILTERS, json.encodeToString(filters)).apply()
    }

    fun installed(): List<InstalledPet> {
        val raw = prefs.getString(KEY_INSTALLED, null) ?: return emptyList()
        return runCatching { json.decodeFromString<List<InstalledPet>>(raw) }.getOrElse { emptyList() }
    }

    fun saveInstalled(pets: List<InstalledPet>) {
        prefs.edit().putString(KEY_INSTALLED, json.encodeToString(pets)).apply()
    }

    fun selectedPetId(): String? = prefs.getString(KEY_SELECTED, null)

    fun setSelectedPetId(id: String?) {
        prefs.edit().apply { if (id == null) remove(KEY_SELECTED) else putString(KEY_SELECTED, id) }.apply()
    }

    fun overlayEnabled(): Boolean = prefs.getBoolean(KEY_OVERLAY_ENABLED, false)

    fun setOverlayEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_OVERLAY_ENABLED, enabled).apply()
    }

    fun overlayX(): Int = prefs.getInt(KEY_OVERLAY_X, -1)

    fun overlayY(): Int = prefs.getInt(KEY_OVERLAY_Y, -1)

    fun setOverlayPosition(x: Int, y: Int) {
        prefs.edit().putInt(KEY_OVERLAY_X, x).putInt(KEY_OVERLAY_Y, y).apply()
    }

    fun overlaySizeDp(): Int = prefs.getInt(KEY_OVERLAY_SIZE, 104).coerceIn(72, 152)

    fun setOverlaySizeDp(sizeDp: Int) {
        prefs.edit().putInt(KEY_OVERLAY_SIZE, sizeDp.coerceIn(72, 152)).apply()
    }

    fun selectedPet(): InstalledPet? = selectedPetId()?.let { id -> installed().firstOrNull { it.id == id } }

    fun petsDir(): File = File(appContext.filesDir, "pet_packs").apply { mkdirs() }

    fun petDir(id: String): File = File(petsDir(), safeId(id)).apply { mkdirs() }

    fun deletePet(id: String) {
        val pets = installed().filterNot { it.id == id }
        saveInstalled(pets)
        if (selectedPetId() == id) setSelectedPetId(pets.firstOrNull()?.id)
        runCatching { petDir(id).deleteRecursively() }
    }

    fun upsertPet(pet: InstalledPet) {
        val pets = installed().filterNot { it.id == pet.id } + pet
        saveInstalled(pets)
        if (selectedPetId() == null) setSelectedPetId(pet.id)
    }

    fun localSourceFile(id: String): File = File(appContext.filesDir, "pet_sources/${safeId(id)}.json").apply {
        parentFile?.mkdirs()
    }

    companion object {
        private const val KEY_SOURCES = "sources_v1"
        private const val KEY_FILTERS = "filters_v1"
        private const val KEY_INSTALLED = "installed_v1"
        private const val KEY_SELECTED = "selected_pet"
        private const val KEY_OVERLAY_ENABLED = "overlay_enabled"
        private const val KEY_OVERLAY_X = "overlay_x"
        private const val KEY_OVERLAY_Y = "overlay_y"
        private const val KEY_OVERLAY_SIZE = "overlay_size_dp"

        fun safeId(value: String): String =
            value.trim().lowercase().replace(Regex("[^a-z0-9._-]+"), "-").trim('-').ifBlank { "pet" }.take(64)

        fun builtinSources(): List<PetMarketSource> = listOf(
            PetMarketSource("codexhub", "CodexPetHub", "codexhub", "https://codexpethub.com/api/v1/pets", enabled = true, builtin = true),
            PetMarketSource("petdex", "Petdex", "petdex", "https://petdex.dev/api/manifest", enabled = true, builtin = true),
            PetMarketSource("openpets", "OpenPets", "openpets", "https://openpets.sh/api/pets", enabled = true, builtin = true),
            PetMarketSource("codexpet_top", "codexpet.top", "codexpet_top", "https://codexpet.top/pets.json", enabled = true, builtin = true),
        )
    }
}
