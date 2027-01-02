package io.github.mangi.eta.data.datastore

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.data.mind.MindSettings
import io.github.mangi.eta.data.model.AppearanceAccentColor
import io.github.mangi.eta.data.model.AppearancePaletteStyle
import io.github.mangi.eta.data.model.AppearanceSettings
import io.github.mangi.eta.data.model.AppearanceThemeMode
import io.github.mangi.eta.data.model.AssistantOverlaySettings
import io.github.mangi.eta.data.model.ConversationTitleSettings
import io.github.mangi.eta.data.model.DeviceSpaceSettings
import io.github.mangi.eta.data.model.AudioGenSettings
import io.github.mangi.eta.data.model.ImageGenSettings
import io.github.mangi.eta.data.model.VideoGenSettings
import io.github.mangi.eta.data.model.SpeechSettings
import io.github.mangi.eta.data.model.VirtualScreenSettings
import io.github.mangi.eta.data.model.DEFAULT_VIRTUAL_SCREEN_IDLE_MINUTES
import io.github.mangi.eta.data.model.DEFAULT_VIRTUAL_SCREEN_OPEN_MODE
import io.github.mangi.eta.data.model.DEFAULT_VIRTUAL_SCREEN_RESOLUTION_SCALE
import io.github.mangi.eta.data.model.SubagentSettings
import io.github.mangi.eta.data.model.WebToolsSettings
import io.github.mangi.eta.data.repository.migration.EtaMigrationSettings
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import io.github.mangi.eta.data.model.Settings
import java.io.IOException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

@Serializable
data class EtapMarketIndexPreference(
    val name: String,
    val url: String,
    val enabled: Boolean = true,
    val mirrorUrls: List<String> = emptyList(),
)

internal object SettingsDataStore {
    private val SPEECH_SETTINGS = stringPreferencesKey("speech_settings_v1")
    private val WEB_TOOLS_SETTINGS = stringPreferencesKey("web_tools_settings_v1")
    private val IMAGE_GEN_SETTINGS = stringPreferencesKey("image_gen_settings_v1")
    private val VIDEO_GEN_SETTINGS = stringPreferencesKey("video_gen_settings_v1")
    private val AUDIO_GEN_SETTINGS = stringPreferencesKey("audio_gen_settings_v1")
    private val SUBAGENT_SETTINGS = stringPreferencesKey("subagent_settings_v1")
    private val DEVICE_SPACE_SETTINGS = stringPreferencesKey("device_space_settings_v1")
    private val CONVERSATION_TITLE_SETTINGS = stringPreferencesKey("conversation_title_settings_v1")
    private val ASSISTANT_OVERLAY_SETTINGS = stringPreferencesKey("assistant_overlay_settings_v1")
    private val MIND_SETTINGS = stringPreferencesKey("mind_settings_v1")
    private val speechJson = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        coerceInputValues = true
    }

    fun speechSettingsFlow(): Flow<SpeechSettings> {
        ensureInitialized()
        return dataStore.data
            .catch { cause ->
                if (cause is IOException) emit(emptyPreferences()) else throw cause
            }
            .map { prefs ->
                // 迁移包会把这份字符串原样写回；解不开时退回默认值，不能让语音/设置页直接崩。
                prefs[SPEECH_SETTINGS]?.let { raw ->
                    runCatching { speechJson.decodeFromString<SpeechSettings>(raw) }.getOrNull()
                } ?: SpeechSettings()
            }
    }

    suspend fun speechSettings() = speechSettingsFlow().first()

    suspend fun setSpeechSettings(settings: SpeechSettings) {
        ensureInitialized()
        dataStore.edit { it[SPEECH_SETTINGS] = speechJson.encodeToString(settings) }
    }

    fun webToolsSettingsFlow(): Flow<WebToolsSettings> {
        ensureInitialized()
        return dataStore.data
            .catch { cause ->
                if (cause is IOException) emit(emptyPreferences()) else throw cause
            }
            .map { prefs ->
                prefs[WEB_TOOLS_SETTINGS]?.let { raw ->
                    runCatching { speechJson.decodeFromString<WebToolsSettings>(raw) }.getOrNull()
                } ?: WebToolsSettings()
            }
    }

    suspend fun webToolsSettings(): WebToolsSettings = webToolsSettingsFlow().first()

    suspend fun setWebToolsSettings(settings: WebToolsSettings) {
        ensureInitialized()
        dataStore.edit { it[WEB_TOOLS_SETTINGS] = speechJson.encodeToString(settings) }
    }

    fun imageGenSettingsFlow(): Flow<ImageGenSettings> {
        ensureInitialized()
        return dataStore.data
            .catch { cause ->
                if (cause is IOException) emit(emptyPreferences()) else throw cause
            }
            .map { prefs ->
                prefs[IMAGE_GEN_SETTINGS]?.let { raw ->
                    runCatching { speechJson.decodeFromString<ImageGenSettings>(raw) }.getOrNull()
                } ?: ImageGenSettings()
            }
    }

    suspend fun imageGenSettings(): ImageGenSettings = imageGenSettingsFlow().first()

    suspend fun setImageGenSettings(settings: ImageGenSettings) {
        ensureInitialized()
        dataStore.edit { it[IMAGE_GEN_SETTINGS] = speechJson.encodeToString(settings) }
    }

    fun videoGenSettingsFlow(): Flow<VideoGenSettings> {
        ensureInitialized()
        return dataStore.data
            .catch { cause ->
                if (cause is IOException) emit(emptyPreferences()) else throw cause
            }
            .map { prefs ->
                prefs[VIDEO_GEN_SETTINGS]?.let { raw ->
                    runCatching { speechJson.decodeFromString<VideoGenSettings>(raw) }.getOrNull()
                } ?: VideoGenSettings()
            }
    }

    suspend fun videoGenSettings(): VideoGenSettings = videoGenSettingsFlow().first()

    suspend fun setVideoGenSettings(settings: VideoGenSettings) {
        ensureInitialized()
        dataStore.edit { it[VIDEO_GEN_SETTINGS] = speechJson.encodeToString(settings) }
    }

    fun audioGenSettingsFlow(): Flow<AudioGenSettings> {
        ensureInitialized()
        return dataStore.data
            .catch { cause ->
                if (cause is IOException) emit(emptyPreferences()) else throw cause
            }
            .map { prefs ->
                prefs[AUDIO_GEN_SETTINGS]?.let { raw ->
                    runCatching { speechJson.decodeFromString<AudioGenSettings>(raw) }.getOrNull()
                } ?: AudioGenSettings()
            }
    }

    suspend fun audioGenSettings(): AudioGenSettings = audioGenSettingsFlow().first()

    suspend fun setAudioGenSettings(settings: AudioGenSettings) {
        ensureInitialized()
        dataStore.edit { it[AUDIO_GEN_SETTINGS] = speechJson.encodeToString(settings) }
    }

    fun subagentSettingsFlow(): Flow<SubagentSettings> {
        ensureInitialized()
        return dataStore.data
            .catch { cause ->
                if (cause is IOException) emit(emptyPreferences()) else throw cause
            }
            .map { prefs ->
                prefs[SUBAGENT_SETTINGS]?.let { raw ->
                    runCatching { speechJson.decodeFromString<SubagentSettings>(raw) }.getOrNull()
                } ?: SubagentSettings()
            }
    }

    suspend fun subagentSettings(): SubagentSettings = subagentSettingsFlow().first()

    suspend fun setSubagentSettings(settings: SubagentSettings) {
        ensureInitialized()
        dataStore.edit { it[SUBAGENT_SETTINGS] = speechJson.encodeToString(settings) }
    }

    fun deviceSpaceSettingsFlow(): Flow<DeviceSpaceSettings> {
        ensureInitialized()
        return dataStore.data
            .catch { cause ->
                if (cause is IOException) emit(emptyPreferences()) else throw cause
            }
            .map { prefs ->
                prefs[DEVICE_SPACE_SETTINGS]?.let { raw ->
                    runCatching { speechJson.decodeFromString<DeviceSpaceSettings>(raw) }.getOrNull()
                } ?: DeviceSpaceSettings()
            }
    }

    suspend fun deviceSpaceSettings(): DeviceSpaceSettings = deviceSpaceSettingsFlow().first()

    suspend fun setDeviceSpaceSettings(settings: DeviceSpaceSettings) {
        ensureInitialized()
        dataStore.edit { it[DEVICE_SPACE_SETTINGS] = speechJson.encodeToString(settings) }
    }

    fun conversationTitleSettingsFlow(): Flow<ConversationTitleSettings> {
        ensureInitialized()
        return dataStore.data
            .catch { cause ->
                if (cause is IOException) emit(emptyPreferences()) else throw cause
            }
            .map { prefs ->
                prefs[CONVERSATION_TITLE_SETTINGS]?.let { raw ->
                    runCatching { speechJson.decodeFromString<ConversationTitleSettings>(raw) }.getOrNull()
                } ?: ConversationTitleSettings()
            }
    }

    suspend fun conversationTitleSettings(): ConversationTitleSettings = conversationTitleSettingsFlow().first()

    suspend fun setConversationTitleSettings(settings: ConversationTitleSettings) {
        ensureInitialized()
        dataStore.edit { it[CONVERSATION_TITLE_SETTINGS] = speechJson.encodeToString(settings) }
    }

    fun assistantOverlaySettingsFlow(): Flow<AssistantOverlaySettings> {
        ensureInitialized()
        return dataStore.data
            .catch { cause ->
                if (cause is IOException) emit(emptyPreferences()) else throw cause
            }
            .map { prefs ->
                prefs[ASSISTANT_OVERLAY_SETTINGS]?.let { raw ->
                    runCatching { speechJson.decodeFromString<AssistantOverlaySettings>(raw) }.getOrNull()
                } ?: AssistantOverlaySettings()
            }
    }

    suspend fun assistantOverlaySettings(): AssistantOverlaySettings = assistantOverlaySettingsFlow().first()

    suspend fun setAssistantOverlaySettings(settings: AssistantOverlaySettings) {
        ensureInitialized()
        dataStore.edit { it[ASSISTANT_OVERLAY_SETTINGS] = speechJson.encodeToString(settings) }
    }

    fun mindSettingsFlow(): Flow<MindSettings> {
        ensureInitialized()
        return dataStore.data
            .catch { cause ->
                if (cause is IOException) emit(emptyPreferences()) else throw cause
            }
            .map { prefs ->
                prefs[MIND_SETTINGS]?.let { raw ->
                    runCatching { speechJson.decodeFromString<MindSettings>(raw) }.getOrNull()
                } ?: defaultMindSettingsFromPrefs()
            }
    }

    suspend fun mindSettings(): MindSettings = mindSettingsFlow().first()

    suspend fun setMindSettings(settings: MindSettings) {
        ensureInitialized()
        val normalized = normalizeMindSettings(settings)
        dataStore.edit { it[MIND_SETTINGS] = speechJson.encodeToString(normalized) }
        syncMindSettingsToPrefs(normalized)
    }

    suspend fun updateMindSettings(transform: (MindSettings) -> MindSettings): MindSettings {
        ensureInitialized()
        var resolved = defaultMindSettingsFromPrefs()
        dataStore.edit { prefs ->
            val current = prefs[MIND_SETTINGS]?.let { raw ->
                runCatching { speechJson.decodeFromString<MindSettings>(raw) }.getOrNull()
            } ?: defaultMindSettingsFromPrefs()
            resolved = normalizeMindSettings(transform(current))
            prefs[MIND_SETTINGS] = speechJson.encodeToString(resolved)
        }
        syncMindSettingsToPrefs(resolved)
        return resolved
    }

    private fun defaultMindSettingsFromPrefs(): MindSettings = MindSettings(
        enabled = Prefs.isMindEnabled(),
        multiSourceDigestEnabled = Prefs.isMindMultiSourceEnabled(),
        proactiveNotificationsEnabled = Prefs.isMindProactiveNotificationsEnabled(),
        excludedPackages = Prefs.mindExcludedPackages(),
    )

    suspend fun setMindEnabled(enabled: Boolean) {
        updateMindSettings { it.copy(enabled = enabled) }
    }

    suspend fun setMindMultiSourceEnabled(enabled: Boolean) {
        updateMindSettings { it.copy(multiSourceDigestEnabled = enabled) }
    }

    suspend fun setMindProactiveNotificationsEnabled(enabled: Boolean) {
        updateMindSettings { it.copy(proactiveNotificationsEnabled = enabled) }
    }

    suspend fun setMindExcludedPackages(excludedPackages: Set<String>) {
        updateMindSettings { it.copy(excludedPackages = excludedPackages) }
    }

    private fun normalizeMindSettings(settings: MindSettings): MindSettings = settings.copy(
        excludedPackages = settings.excludedPackages
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSet(),
        triageModelId = settings.triageModelId?.trim()?.takeIf { it.isNotEmpty() },
        dailyTokenBudget = settings.effectiveDailyTokenBudget,
    )

    private fun syncMindSettingsToPrefs(settings: MindSettings) {
        Prefs.syncMindPreferences(
            enabled = settings.enabled,
            multiSourceEnabled = settings.multiSourceDigestEnabled,
            proactiveNotificationsEnabled = settings.proactiveNotificationsEnabled,
            excludedPackages = settings.excludedPackages,
        )
    }

    private const val STORE_NAME = "eta_settings"

    private val SELECTED_PROVIDER_ID = stringPreferencesKey("selected_provider_id")
    private val STARTUP_CONVERSATION_MODE = stringPreferencesKey("startup_conversation_mode")
    private val SELECTED_MODEL_ID = stringPreferencesKey("selected_model_id")
    private val OFFICIAL_MODEL_CATALOG_REVISION = intPreferencesKey("official_model_catalog_revision")
    private val ETAP_MARKET_INDEXES = stringPreferencesKey("etap_market_indexes_v1")
    private val MEMORY_ENABLED = booleanPreferencesKey("memory_enabled")
    private val LINUX_DISTRIBUTION = stringPreferencesKey("linux_distribution")
    private val ONBOARDING_COMPLETED = booleanPreferencesKey("onboarding_completed")
    private val APPEARANCE_THEME_MODE = stringPreferencesKey("appearance_theme_mode")
    private val APPEARANCE_MONET_ENABLED = booleanPreferencesKey("appearance_monet_enabled")
    private val APPEARANCE_PALETTE_STYLE = stringPreferencesKey("appearance_palette_style")
    private val APPEARANCE_ACCENT_COLOR = stringPreferencesKey("appearance_accent_color")
    private val APPEARANCE_PURE_BLACK_ENABLED = booleanPreferencesKey("appearance_pure_black_enabled")
    private val APPEARANCE_PROGRESSIVE_BLUR_ENABLED =
        booleanPreferencesKey("appearance_progressive_blur_enabled")
    private val APPEARANCE_SWIPE_DISMISS_ENABLED =
        booleanPreferencesKey("appearance_swipe_dismiss_enabled")
    private val APPEARANCE_PREDICTIVE_BACK_ENABLED =
        booleanPreferencesKey("appearance_predictive_back_enabled")
    private val APPEARANCE_INTERFACE_SCALE = floatPreferencesKey("appearance_interface_scale")
    private val APPEARANCE_TEXT_SCALE = floatPreferencesKey("appearance_text_scale")
    private val APPEARANCE_CHAT_BACKGROUND_PATH =
        stringPreferencesKey("appearance_chat_background_path")
    private val APPEARANCE_PLUGIN_THEME_OWNER = stringPreferencesKey("appearance_plugin_theme_owner")
    private val APPEARANCE_PLUGIN_THEME_ID = stringPreferencesKey("appearance_plugin_theme_id")
    private val APPEARANCE_STARTUP_ANIMATION_OWNER = stringPreferencesKey("appearance_startup_animation_owner")
    private val APPEARANCE_STARTUP_ANIMATION_ID = stringPreferencesKey("appearance_startup_animation_id")
    private val VIRTUAL_SCREEN_ENABLED = booleanPreferencesKey("virtual_screen_enabled")
    private val VIRTUAL_SCREEN_IDLE_MINUTES = intPreferencesKey("virtual_screen_idle_minutes")
    private val VIRTUAL_SCREEN_OPEN_MODE = stringPreferencesKey("virtual_screen_open_mode")
    private val VIRTUAL_SCREEN_RESOLUTION_SCALE = intPreferencesKey("virtual_screen_resolution_scale")
    private val VIRTUAL_SCREEN_ALLOW_MAIN_SCREEN_RETURN =
        booleanPreferencesKey("virtual_screen_allow_main_screen_return")
    private val VIRTUAL_SCREEN_ALLOW_SCREEN_OFF =
        booleanPreferencesKey("virtual_screen_allow_screen_off")
    private const val SELECTED_MODEL_BY_PROVIDER_PREFIX = "selected_model_id_by_provider."

    // 迁移包只带走与设备无关的偏好；路径键、同步时间戳与 Linux 环境状态由迁移逻辑单独处理。
    private val MIGRATION_STRING_KEYS = setOf(
        "speech_settings_v1", "web_tools_settings_v1", "subagent_settings_v1",
        "conversation_title_settings_v1", "assistant_overlay_settings_v1",
        "linux_distribution",
        "appearance_ui_style", "appearance_theme_mode", "appearance_palette_style",
        "appearance_accent_color", "appearance_top_bar_blur_style",
        "virtual_screen_open_mode",
    )
    private val MIGRATION_BOOLEAN_KEYS = setOf(
        "memory_enabled",
        "appearance_monet_enabled", "appearance_pure_black_enabled", "appearance_blur_enabled",
        "appearance_swipe_dismiss_enabled", "appearance_predictive_back_enabled",
        "virtual_screen_enabled", "virtual_screen_allow_main_screen_return",
        "virtual_screen_allow_screen_off",
    )
    private val MIGRATION_INT_KEYS = setOf(
        "virtual_screen_idle_minutes", "virtual_screen_resolution_scale",
    )
    private val MIGRATION_FLOAT_KEYS = setOf(
        "appearance_interface_scale", "appearance_text_scale",
    )

    private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = STORE_NAME)

    @Volatile
    private lateinit var dataStore: DataStore<Preferences>

    @Volatile
    private var cachedSettings: Settings? = null

    fun init(context: Context) {
        dataStore = context.applicationContext.dataStore
        cachedSettings = null
    }

    fun cachedSettingsOrNull(): Settings? = cachedSettings

    suspend fun etapMarketIndexes(): List<EtapMarketIndexPreference> {
        ensureInitialized()
        val raw = dataStore.data.first()[ETAP_MARKET_INDEXES] ?: return emptyList()
        return runCatching {
            Json.decodeFromString<List<EtapMarketIndexPreference>>(raw)
                .filter { it.name.isNotBlank() && io.github.mangi.eta.plugin.isEtapRegistrySourceReference("remote", it.url) }
                .map { index ->
                    index.copy(mirrorUrls = index.mirrorUrls.filter {
                        it != index.url && io.github.mangi.eta.plugin.isEtapRegistrySourceReference("remote", it)
                    }.distinct())
                }
                .distinctBy(EtapMarketIndexPreference::url)
        }.getOrDefault(emptyList())
    }

    suspend fun setEtapMarketIndexes(indexes: List<EtapMarketIndexPreference>) {
        ensureInitialized()
        require(indexes.all(::validEtapMarketIndex))
        require(indexes.map(EtapMarketIndexPreference::url).distinct().size == indexes.size)
        dataStore.edit { it[ETAP_MARKET_INDEXES] = Json.encodeToString(indexes) }
    }

    suspend fun addEtapMarketIndex(index: EtapMarketIndexPreference) {
        ensureInitialized()
        require(validEtapMarketIndex(index))
        dataStore.edit { preferences ->
            val current = preferences[ETAP_MARKET_INDEXES]?.let {
                runCatching { Json.decodeFromString<List<EtapMarketIndexPreference>>(it) }.getOrDefault(emptyList())
            }.orEmpty()
            require(current.none { it.url == index.url }) { "ETAP_MARKET_INDEX_DUPLICATE" }
            preferences[ETAP_MARKET_INDEXES] = Json.encodeToString(current + index)
        }
    }

    suspend fun setEtapMarketIndexMirrors(url: String, mirrorUrls: List<String>) {
        ensureInitialized()
        require(mirrorUrls.all { io.github.mangi.eta.plugin.isEtapRegistrySourceReference("remote", it) })
        require(mirrorUrls.distinct().size == mirrorUrls.size && url !in mirrorUrls)
        dataStore.edit { preferences ->
            val current = preferences[ETAP_MARKET_INDEXES]?.let {
                runCatching { Json.decodeFromString<List<EtapMarketIndexPreference>>(it) }.getOrDefault(emptyList())
            }.orEmpty()
            preferences[ETAP_MARKET_INDEXES] = Json.encodeToString(
                current.map { if (it.url == url) it.copy(mirrorUrls = mirrorUrls) else it },
            )
        }
    }

    suspend fun setEtapMarketIndexEnabled(url: String, enabled: Boolean) {
        ensureInitialized()
        dataStore.edit { preferences ->
            val current = preferences[ETAP_MARKET_INDEXES]?.let {
                runCatching { Json.decodeFromString<List<EtapMarketIndexPreference>>(it) }.getOrDefault(emptyList())
            }.orEmpty()
            preferences[ETAP_MARKET_INDEXES] = Json.encodeToString(
                current.map { if (it.url == url) it.copy(enabled = enabled) else it },
            )
        }
    }

    suspend fun removeEtapMarketIndex(url: String) {
        ensureInitialized()
        dataStore.edit { preferences ->
            val current = preferences[ETAP_MARKET_INDEXES]?.let {
                runCatching { Json.decodeFromString<List<EtapMarketIndexPreference>>(it) }.getOrDefault(emptyList())
            }.orEmpty()
            preferences[ETAP_MARKET_INDEXES] = Json.encodeToString(current.filterNot { it.url == url })
        }
    }

    private fun validEtapMarketIndex(index: EtapMarketIndexPreference): Boolean =
        index.name.isNotBlank() && io.github.mangi.eta.plugin.isEtapRegistrySourceReference("remote", index.url)

    fun settingsFlow(): Flow<Settings> {
        ensureInitialized()
        return dataStore.data
            .catch { cause ->
                if (cause is IOException) {
                    emit(emptyPreferences())
                } else {
                    throw cause
                }
            }
            .map { preferences -> preferences.toSettings().also { cachedSettings = it } }
    }

    suspend fun settings(): Settings = settingsFlow().first()

    suspend fun officialModelCatalogRevision(): Int {
        ensureInitialized()
        return dataStore.data.first()[OFFICIAL_MODEL_CATALOG_REVISION] ?: 0
    }

    suspend fun setOfficialModelCatalogRevision(revision: Int) {
        ensureInitialized()
        dataStore.edit { preferences ->
            preferences[OFFICIAL_MODEL_CATALOG_REVISION] = revision
        }
    }

    private fun freePoolSyncedAtKey(providerId: String) =
        longPreferencesKey("free_pool_synced_at_$providerId")

    suspend fun freePoolSyncedAt(providerId: String): Long {
        ensureInitialized()
        return dataStore.data.first()[freePoolSyncedAtKey(providerId)] ?: 0L
    }

    suspend fun setFreePoolSyncedAt(providerId: String, at: Long) {
        ensureInitialized()
        dataStore.edit { preferences ->
            preferences[freePoolSyncedAtKey(providerId)] = at
        }
    }

    suspend fun updateSettings(transform: (Settings) -> Settings) {
        ensureInitialized()
        dataStore.edit { prefs ->
            val current = prefs.toSettings()
            val updated = transform(current)
            prefs.putOrRemove(SELECTED_PROVIDER_ID, updated.selectedProviderId)
            prefs.putOrRemove(SELECTED_MODEL_ID, updated.selectedModelId)
            prefs[STARTUP_CONVERSATION_MODE] = updated.startupConversationMode.persistedValue
            prefs[MEMORY_ENABLED] = updated.memoryEnabled
            prefs.putAppearance(updated.appearance.normalized())
            prefs.putVirtualScreen(updated.virtualScreen.normalized())
        }
    }

    fun selectedProviderIdFlow(): Flow<String?> =
        settingsFlow().map { it.selectedProviderId }

    fun selectedModelIdFlow(): Flow<String?> =
        settingsFlow().map { it.selectedModelId }
    fun startupConversationModeFlow(): Flow<io.github.mangi.eta.data.model.StartupConversationMode> =
        settingsFlow().map { it.startupConversationMode }

    suspend fun setStartupConversationMode(mode: io.github.mangi.eta.data.model.StartupConversationMode) {
        updateSettings { it.copy(startupConversationMode = mode) }
    }


    suspend fun selectedModelIdForProvider(providerId: String): String? {
        ensureInitialized()
        return dataStore.data
            .catch { cause ->
                if (cause is IOException) {
                    emit(emptyPreferences())
                } else {
                    throw cause
                }
            }
            .map { prefs -> prefs[selectedModelByProviderKey(providerId)] }
            .first()
    }

    fun memoryEnabledFlow(): Flow<Boolean> =
        settingsFlow().map { it.memoryEnabled }

    fun linuxDistributionFlow(): Flow<String?> {
        ensureInitialized()
        return dataStore.data
            .catch { cause ->
                if (cause is IOException) emit(emptyPreferences()) else throw cause
            }
            .map { preferences -> preferences[LINUX_DISTRIBUTION] }
    }

    fun linuxBackendFlow(distribution: String): Flow<String?> {
        ensureInitialized()
        return dataStore.data.catch { cause ->
            if (cause is IOException) emit(emptyPreferences()) else throw cause
        }.map { it[stringPreferencesKey("linux_backend.$distribution")] }
    }

    suspend fun setLinuxBackend(distribution: String, backend: String?) {
        ensureInitialized()
        dataStore.edit { preferences ->
            val key = stringPreferencesKey("linux_backend.$distribution")
            if (backend == null) preferences.remove(key) else preferences[key] = backend
        }
    }

    fun appearanceSettingsFlow(): Flow<AppearanceSettings> =
        settingsFlow().map { it.appearance }

    fun virtualScreenSettingsFlow(): Flow<VirtualScreenSettings> =
        settingsFlow().map { it.virtualScreen }

    suspend fun updateVirtualScreenSettings(
        transform: (VirtualScreenSettings) -> VirtualScreenSettings,
    ) {
        updateSettings { settings ->
            settings.copy(virtualScreen = transform(settings.virtualScreen).normalized())
        }
    }

    /** 迁移包导出：只取允许跨设备的偏好；选中服务商/模型由核心备份恢复。 */
    suspend fun migrationSnapshot(): EtaMigrationSettings {
        ensureInitialized()
        val strings = sortedMapOf<String, String>()
        val booleans = sortedMapOf<String, Boolean>()
        val ints = sortedMapOf<String, Int>()
        val floats = sortedMapOf<String, Float>()
        dataStore.data.first().asMap().forEach { (key, value) ->
            val name = key.name
            when {
                value is String && (name in MIGRATION_STRING_KEYS ||
                    name.startsWith(SELECTED_MODEL_BY_PROVIDER_PREFIX)) -> strings[name] = value
                value is Boolean && name in MIGRATION_BOOLEAN_KEYS -> booleans[name] = value
                value is Int && name in MIGRATION_INT_KEYS -> ints[name] = value
                value is Float && name in MIGRATION_FLOAT_KEYS -> floats[name] = value
            }
        }
        return EtaMigrationSettings(
            strings = strings, booleans = booleans, ints = ints, floats = floats,
        )
    }

    /**
     * 迁移包导入：只接受上面登记的键，避免被手改过的包写进未知或类型不符的项；
     * 动态键同步成包里的集合，包里没有的旧项删掉。背景图路径由调用方先落好文件再传进来。
     */
    suspend fun restoreMigrationSettings(settings: EtaMigrationSettings, chatBackgroundPath: String?) {
        ensureInitialized()
        dataStore.edit { prefs ->
            settings.strings.forEach { (name, value) ->
                if (name in MIGRATION_STRING_KEYS || name.startsWith(SELECTED_MODEL_BY_PROVIDER_PREFIX)) {
                    prefs[stringPreferencesKey(name)] = value
                }
            }
            settings.booleans.forEach { (name, value) ->
                if (name in MIGRATION_BOOLEAN_KEYS) prefs[booleanPreferencesKey(name)] = value
            }
            settings.ints.forEach { (name, value) ->
                if (name in MIGRATION_INT_KEYS) prefs[intPreferencesKey(name)] = value
            }
            settings.floats.forEach { (name, value) ->
                if (name in MIGRATION_FLOAT_KEYS) prefs[floatPreferencesKey(name)] = value
            }
            if (chatBackgroundPath.isNullOrBlank()) {
                prefs.remove(APPEARANCE_CHAT_BACKGROUND_PATH)
            } else {
                prefs[APPEARANCE_CHAT_BACKGROUND_PATH] = chatBackgroundPath
            }
            val keep = settings.strings.keys.filter { it.startsWith(SELECTED_MODEL_BY_PROVIDER_PREFIX) }.toSet()
            prefs.asMap().keys.map { it.name }
                .filter { it.startsWith(SELECTED_MODEL_BY_PROVIDER_PREFIX) && it !in keep }
                .forEach { prefs.remove(stringPreferencesKey(it)) }
        }
    }

    suspend fun setSelectedProviderId(id: String?) {
        updateSettings { it.copy(selectedProviderId = id) }
    }

    suspend fun setSelectedModelId(id: String?) {
        updateSettings { it.copy(selectedModelId = id) }
    }

    suspend fun setSelection(providerId: String?, modelId: String?) {
        ensureInitialized()
        dataStore.edit { prefs ->
            val previousProviderId = prefs[SELECTED_PROVIDER_ID]
            val previousModelId = prefs[SELECTED_MODEL_ID]
            if (previousProviderId != null && previousModelId != null) {
                prefs[selectedModelByProviderKey(previousProviderId)] = previousModelId
            }

            prefs.putOrRemove(SELECTED_PROVIDER_ID, providerId)
            prefs.putOrRemove(SELECTED_MODEL_ID, modelId)
            if (providerId != null && modelId != null) {
                prefs[selectedModelByProviderKey(providerId)] = modelId
            }
        }
    }

    suspend fun clearSelectedModelIdForProvider(providerId: String) {
        ensureInitialized()
        dataStore.edit { prefs ->
            prefs.remove(selectedModelByProviderKey(providerId))
        }
    }

    suspend fun setMemoryEnabled(enabled: Boolean) {
        updateSettings { it.copy(memoryEnabled = enabled) }
    }

    suspend fun setLinuxDistribution(value: String?) {
        ensureInitialized()
        dataStore.edit { preferences -> preferences.putOrRemove(LINUX_DISTRIBUTION, value) }
    }

    fun onboardingCompletedFlow(): Flow<Boolean> {
        ensureInitialized()
        return dataStore.data
            .catch { cause ->
                if (cause is IOException) emit(emptyPreferences()) else throw cause
            }
            .map { preferences -> preferences[ONBOARDING_COMPLETED] ?: false }
    }

    suspend fun onboardingCompleted(): Boolean = onboardingCompletedFlow().first()

    suspend fun setOnboardingCompleted(completed: Boolean) {
        ensureInitialized()
        dataStore.edit { preferences ->
            preferences[ONBOARDING_COMPLETED] = completed
        }
    }

    suspend fun setAppearanceSettings(settings: AppearanceSettings) {
        updateSettings { it.copy(appearance = settings) }
    }

    suspend fun updateAppearanceSettings(transform: (AppearanceSettings) -> AppearanceSettings) {
        updateSettings { settings ->
            settings.copy(appearance = transform(settings.appearance))
        }
    }

    private fun ensureInitialized() {
        check(::dataStore.isInitialized) {
            "SettingsDataStore.init(context) must be called in Application.onCreate()"
        }
    }

    private fun selectedModelByProviderKey(providerId: String): Preferences.Key<String> =
        stringPreferencesKey("$SELECTED_MODEL_BY_PROVIDER_PREFIX$providerId")

    private fun MutablePreferences.putOrRemove(key: Preferences.Key<String>, value: String?) {
        if (value.isNullOrBlank()) {
            remove(key)
        } else {
            this[key] = value
        }
    }

    private fun Preferences.toSettings(): Settings = Settings(
        selectedProviderId = this[SELECTED_PROVIDER_ID],
        selectedModelId = this[SELECTED_MODEL_ID],
        startupConversationMode = io.github.mangi.eta.data.model.StartupConversationMode.fromPersistedValue(
            this[STARTUP_CONVERSATION_MODE],
        ),
        memoryEnabled = this[MEMORY_ENABLED] ?: true,
        appearance = AppearanceSettings(
            themeMode = AppearanceThemeMode.fromPersistedValue(this[APPEARANCE_THEME_MODE]),
            monetEnabled = this[APPEARANCE_MONET_ENABLED] ?: false,
            paletteStyle = AppearancePaletteStyle.fromPersistedValue(this[APPEARANCE_PALETTE_STYLE]),
            accentColor = AppearanceAccentColor.fromPersistedValue(this[APPEARANCE_ACCENT_COLOR]),
            pureBlackEnabled = this[APPEARANCE_PURE_BLACK_ENABLED] ?: false,
            progressiveBlurEnabled = this[APPEARANCE_PROGRESSIVE_BLUR_ENABLED] ?: true,
            swipeDismissEnabled = this[APPEARANCE_SWIPE_DISMISS_ENABLED] ?: true,
            predictiveBackEnabled = this[APPEARANCE_PREDICTIVE_BACK_ENABLED] ?: true,
            interfaceScale = this[APPEARANCE_INTERFACE_SCALE] ?: 1f,
            textScale = this[APPEARANCE_TEXT_SCALE] ?: 1f,
            chatBackgroundPath = this[APPEARANCE_CHAT_BACKGROUND_PATH]?.takeIf(String::isNotBlank),
            selectedPluginThemeOwner = this[APPEARANCE_PLUGIN_THEME_OWNER],
            selectedPluginThemeId = this[APPEARANCE_PLUGIN_THEME_ID],
            selectedStartupAnimationOwner = this[APPEARANCE_STARTUP_ANIMATION_OWNER],
            selectedStartupAnimationId = this[APPEARANCE_STARTUP_ANIMATION_ID],
        ).normalized(),
        virtualScreen = VirtualScreenSettings(
            enabled = this[VIRTUAL_SCREEN_ENABLED] ?: false,
            idleTimeoutMinutes = this[VIRTUAL_SCREEN_IDLE_MINUTES]
                ?: DEFAULT_VIRTUAL_SCREEN_IDLE_MINUTES,
            openMode = this[VIRTUAL_SCREEN_OPEN_MODE] ?: DEFAULT_VIRTUAL_SCREEN_OPEN_MODE,
            resolutionScalePercent = this[VIRTUAL_SCREEN_RESOLUTION_SCALE]
                ?: DEFAULT_VIRTUAL_SCREEN_RESOLUTION_SCALE,
            allowMainScreenReturn = this[VIRTUAL_SCREEN_ALLOW_MAIN_SCREEN_RETURN] ?: true,
            allowScreenOffExecution = this[VIRTUAL_SCREEN_ALLOW_SCREEN_OFF] ?: false,
        ).normalized(),
    )

    private fun MutablePreferences.putVirtualScreen(settings: VirtualScreenSettings) {
        this[VIRTUAL_SCREEN_ENABLED] = settings.enabled
        this[VIRTUAL_SCREEN_IDLE_MINUTES] = settings.idleTimeoutMinutes
        this[VIRTUAL_SCREEN_OPEN_MODE] = settings.openMode
        this[VIRTUAL_SCREEN_RESOLUTION_SCALE] = settings.resolutionScalePercent
        this[VIRTUAL_SCREEN_ALLOW_MAIN_SCREEN_RETURN] = settings.allowMainScreenReturn
        this[VIRTUAL_SCREEN_ALLOW_SCREEN_OFF] = settings.allowScreenOffExecution
    }

    private fun MutablePreferences.putAppearance(settings: AppearanceSettings) {
        this[APPEARANCE_THEME_MODE] = settings.themeMode.persistedValue
        this[APPEARANCE_MONET_ENABLED] = settings.monetEnabled
        this[APPEARANCE_PALETTE_STYLE] = settings.paletteStyle.persistedValue
        this[APPEARANCE_ACCENT_COLOR] = settings.accentColor.persistedValue
        this[APPEARANCE_PURE_BLACK_ENABLED] = settings.pureBlackEnabled
        this[APPEARANCE_PROGRESSIVE_BLUR_ENABLED] = settings.progressiveBlurEnabled
        this[APPEARANCE_SWIPE_DISMISS_ENABLED] = settings.swipeDismissEnabled
        this[APPEARANCE_PREDICTIVE_BACK_ENABLED] = settings.predictiveBackEnabled
        this[APPEARANCE_INTERFACE_SCALE] = settings.interfaceScale
        this[APPEARANCE_TEXT_SCALE] = settings.textScale
        val backgroundPath = settings.chatBackgroundPath?.takeIf(String::isNotBlank)
        putOrRemove(APPEARANCE_PLUGIN_THEME_OWNER, settings.selectedPluginThemeOwner)
        putOrRemove(APPEARANCE_PLUGIN_THEME_ID, settings.selectedPluginThemeId)
        putOrRemove(APPEARANCE_STARTUP_ANIMATION_OWNER, settings.selectedStartupAnimationOwner)
        putOrRemove(APPEARANCE_STARTUP_ANIMATION_ID, settings.selectedStartupAnimationId)
        if (backgroundPath == null) {
            remove(APPEARANCE_CHAT_BACKGROUND_PATH)
        } else {
            this[APPEARANCE_CHAT_BACKGROUND_PATH] = backgroundPath
        }
    }
}
