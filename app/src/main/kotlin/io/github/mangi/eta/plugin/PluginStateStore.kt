package io.github.mangi.eta.plugin

import android.content.Context
import org.json.JSONObject

/**
 * 插件启用状态、崩溃计数与安全模式的持久化。
 *
 * 与 SharedPreferences 解耦是为了让内核在 JVM 单测里不需要 Context；
 * 生产实现只用 App 私有配置，不写 RemotePreferences。
 */
interface PluginStateStore {
    fun isEnabled(id: String, default: Boolean): Boolean
    fun setEnabled(id: String, enabled: Boolean)
    fun crashCount(id: String): Int
    fun setCrashCount(id: String, count: Int)
    fun safeMode(): Boolean
    fun setSafeMode(enabled: Boolean)
    fun lastCrash(): String?
    fun setLastCrash(description: String?)
    fun config(id: String): String?
    fun setConfig(id: String, json: String?)
    fun grantedCapabilities(id: String): Set<String>
    fun setGrantedCapabilities(id: String, capabilities: Set<String>)
    fun dependencyOwners(id: String): Map<String, String>
    fun setDependencyOwners(id: String, owners: Map<String, String>)
    fun activationGeneration(id: String): Long
    fun profileGeneration(id: String): Long
    fun activationResumable(id: String): Boolean
    fun beginActivation(id: String, resumePersistedProfileLease: Boolean): Long
    fun completeActivation(id: String)
    fun revokeActivation(id: String, disablePreference: Boolean): Long
    fun snapshotPluginState(id: String): PluginStateSnapshot
    fun clearPluginState(id: String)
    fun restorePluginState(id: String, snapshot: PluginStateSnapshot)
}

/** Per-plugin preference snapshot for uninstall rollback; monotonic generations are deliberately excluded. */
data class PluginStateSnapshot(
    val enabledOverride: Boolean?,
    val crashCount: Int?,
    val configJson: String?,
    val grantedCapabilities: Set<String>?,
    val activationResumable: Boolean?,
    val dependencyOwners: Map<String, String>? = null,
)

/** 单测与无 Context 场景的进程内实现。 */
class MemoryPluginStateStore : PluginStateStore {
    private val enabled = HashMap<String, Boolean>()
    private val crashes = HashMap<String, Int>()
    private var safe = false
    private var crash: String? = null
    private val configs = HashMap<String, String>()
    private val granted = HashMap<String, Set<String>>()
    private val dependencies = HashMap<String, Map<String, String>>()
    private val generations = HashMap<String, Long>()
    private val profileGenerations = HashMap<String, Long>()
    private val resumableActivations = HashMap<String, Boolean>()

    override fun isEnabled(id: String, default: Boolean): Boolean = enabled[id] ?: default
    override fun setEnabled(id: String, enabled: Boolean) {
        this.enabled[id] = enabled
    }

    override fun crashCount(id: String): Int = crashes[id] ?: 0
    override fun setCrashCount(id: String, count: Int) {
        crashes[id] = count
    }

    override fun safeMode(): Boolean = safe
    override fun setSafeMode(enabled: Boolean) {
        safe = enabled
    }

    override fun lastCrash(): String? = crash
    override fun setLastCrash(description: String?) {
        crash = description
    }

    override fun config(id: String): String? = configs[id]
    override fun setConfig(id: String, json: String?) {
        if (json == null) configs.remove(id) else configs[id] = json
    }

    override fun grantedCapabilities(id: String): Set<String> = PluginCapability.normalizeAll(granted[id].orEmpty())

    override fun setGrantedCapabilities(id: String, capabilities: Set<String>) {
        granted[id] = PluginCapability.normalizeAll(capabilities)
    }

    override fun dependencyOwners(id: String): Map<String, String> = dependencies[id].orEmpty()

    override fun setDependencyOwners(id: String, owners: Map<String, String>) {
        dependencies[id] = owners.toMap()
    }

    @Synchronized
    override fun activationGeneration(id: String): Long = generations[id] ?: 0L

    @Synchronized
    override fun profileGeneration(id: String): Long = profileGenerations[id] ?: 0L

    @Synchronized
    override fun activationResumable(id: String): Boolean = resumableActivations[id] == true

    @Synchronized
    override fun beginActivation(id: String, resumePersistedProfileLease: Boolean): Long {
        val activationGeneration = (generations[id] ?: 0L) + 1L
        val priorProfileGeneration = profileGenerations[id]
        val profileGeneration = if (resumePersistedProfileLease && resumableActivations[id] == true && priorProfileGeneration != null) {
            priorProfileGeneration
        } else {
            (priorProfileGeneration ?: 0L) + 1L
        }
        generations[id] = activationGeneration
        profileGenerations[id] = profileGeneration
        resumableActivations[id] = false
        enabled[id] = true
        return activationGeneration
    }

    @Synchronized
    override fun completeActivation(id: String) {
        resumableActivations[id] = true
        enabled[id] = true
    }

    @Synchronized
    override fun revokeActivation(id: String, disablePreference: Boolean): Long {
        val generation = (generations[id] ?: 0L) + 1L
        generations[id] = generation
        profileGenerations[id] = (profileGenerations[id] ?: 0L) + 1L
        resumableActivations[id] = false
        if (disablePreference) enabled[id] = false
        return generation
    }

    @Synchronized
    override fun snapshotPluginState(id: String): PluginStateSnapshot = PluginStateSnapshot(
        enabledOverride = enabled[id],
        crashCount = crashes[id],
        configJson = configs[id],
        grantedCapabilities = granted[id]?.toSet(),
        activationResumable = resumableActivations[id],
        dependencyOwners = dependencies[id]?.toMap(),
    )

    @Synchronized
    override fun clearPluginState(id: String) {
        enabled.remove(id)
        crashes.remove(id)
        configs.remove(id)
        granted.remove(id)
        dependencies.remove(id)
        resumableActivations.remove(id)
    }

    @Synchronized
    override fun restorePluginState(id: String, snapshot: PluginStateSnapshot) {
        snapshot.enabledOverride?.let { enabled[id] = it } ?: enabled.remove(id)
        snapshot.crashCount?.let { crashes[id] = it } ?: crashes.remove(id)
        snapshot.configJson?.let { configs[id] = it } ?: configs.remove(id)
        snapshot.grantedCapabilities?.let { granted[id] = it.toSet() } ?: granted.remove(id)
        snapshot.dependencyOwners?.let { dependencies[id] = it.toMap() } ?: dependencies.remove(id)
        snapshot.activationResumable?.let { resumableActivations[id] = it } ?: resumableActivations.remove(id)
    }
}

/** 生产实现：App 私有 SharedPreferences，崩溃计数和解禁状态跨进程重启保留。 */
class SharedPreferencesPluginStateStore(context: Context) : PluginStateStore {
    private val prefs = context.applicationContext
        .getSharedPreferences("eta_plugin_state", Context.MODE_PRIVATE)

    internal fun builtinCompositionJson(): String? = prefs.getString("builtin_composition", null)

    internal fun setBuiltinComposition(spec: PluginCompositionSpec) {
        val encoded = PluginCompositionCodec.encode(spec)
        check(prefs.edit().putString("builtin_composition", encoded).commit()) { "PLUGIN_STATE_WRITE_FAILED" }
    }

    internal fun setBuiltinCompositionJson(json: String) {
        val spec = PluginCompositionCodec.decode(json)
        val encoded = PluginCompositionCodec.encode(spec)
        check(prefs.edit().putString("builtin_composition", encoded).commit()) { "PLUGIN_STATE_WRITE_FAILED" }
    }

    override fun isEnabled(id: String, default: Boolean): Boolean =
        prefs.getBoolean("enabled_$id", default)

    override fun setEnabled(id: String, enabled: Boolean) {
        check(prefs.edit().putBoolean("enabled_$id", enabled).commit()) { "PLUGIN_STATE_WRITE_FAILED" }
    }

    override fun crashCount(id: String): Int = prefs.getInt("crashes_$id", 0)

    override fun setCrashCount(id: String, count: Int) {
        prefs.edit().putInt("crashes_$id", count).apply()
    }

    override fun safeMode(): Boolean = prefs.getBoolean("safe_mode", false)

    override fun setSafeMode(enabled: Boolean) {
        check(prefs.edit().putBoolean("safe_mode", enabled).commit()) { "PLUGIN_STATE_WRITE_FAILED" }
    }

    override fun lastCrash(): String? = prefs.getString("last_crash", null)

    override fun setLastCrash(description: String?) {
        prefs.edit().putString("last_crash", description).apply()
    }

    override fun config(id: String): String? = prefs.getString("config_$id", null)

    override fun setConfig(id: String, json: String?) {
        check(prefs.edit().putString("config_$id", json).commit()) { "PLUGIN_STATE_WRITE_FAILED" }
    }

    override fun grantedCapabilities(id: String): Set<String> =
        PluginCapability.normalizeAll(prefs.getStringSet("granted_capabilities_$id", emptySet()).orEmpty())

    override fun setGrantedCapabilities(id: String, capabilities: Set<String>) {
        prefs.edit().putStringSet("granted_capabilities_$id", PluginCapability.normalizeAll(capabilities)).apply()
    }

    override fun dependencyOwners(id: String): Map<String, String> = runCatching {
        JSONObject(prefs.getString("dependency_owners_$id", "{}") ?: "{}").let { value ->
            value.keys().asSequence().associateWith(value::getString)
        }
    }.getOrDefault(emptyMap())

    override fun setDependencyOwners(id: String, owners: Map<String, String>) {
        check(prefs.edit().putString("dependency_owners_$id", JSONObject(owners).toString()).commit()) {
            "PLUGIN_STATE_WRITE_FAILED"
        }
    }

    override fun activationGeneration(id: String): Long = prefs.getLong("activation_generation_$id", 0L)

    override fun profileGeneration(id: String): Long = prefs.getLong("profile_generation_$id", 0L)

    override fun activationResumable(id: String): Boolean = prefs.getBoolean("activation_resumable_$id", false)

    @Synchronized
    override fun beginActivation(id: String, resumePersistedProfileLease: Boolean): Long {
        val generationKey = "activation_generation_$id"
        val profileGenerationKey = "profile_generation_$id"
        val resumableKey = "activation_resumable_$id"
        val activationGeneration = prefs.getLong(generationKey, 0L) + 1L
        val hasProfileGeneration = prefs.contains(profileGenerationKey)
        val oldProfileGeneration = prefs.getLong(profileGenerationKey, 0L)
        val profileGeneration = if (resumePersistedProfileLease && prefs.getBoolean(resumableKey, false) && hasProfileGeneration) {
            oldProfileGeneration
        } else {
            oldProfileGeneration + 1L
        }
        check(
            prefs.edit()
                .putLong(generationKey, activationGeneration)
                .putLong(profileGenerationKey, profileGeneration)
                .putBoolean("enabled_$id", true)
                .putBoolean(resumableKey, false)
                .commit(),
        ) { "PLUGIN_STATE_WRITE_FAILED" }
        return activationGeneration
    }

    @Synchronized
    override fun completeActivation(id: String) {
        check(
            prefs.edit()
                .putBoolean("enabled_$id", true)
                .putBoolean("activation_resumable_$id", true)
                .commit(),
        ) { "PLUGIN_STATE_WRITE_FAILED" }
    }

    @Synchronized
    override fun revokeActivation(id: String, disablePreference: Boolean): Long {
        val generationKey = "activation_generation_$id"
        val profileGenerationKey = "profile_generation_$id"
        val generation = prefs.getLong(generationKey, 0L) + 1L
        val profileGeneration = prefs.getLong(profileGenerationKey, 0L) + 1L
        val editor = prefs.edit()
            .putLong(generationKey, generation)
            .putLong(profileGenerationKey, profileGeneration)
            .putBoolean("activation_resumable_$id", false)
        if (disablePreference) editor.putBoolean("enabled_$id", false)
        check(editor.commit()) { "PLUGIN_STATE_WRITE_FAILED" }
        return generation
    }

    @Synchronized
    override fun snapshotPluginState(id: String): PluginStateSnapshot = PluginStateSnapshot(
        enabledOverride = prefs.getBoolean("enabled_$id", false).takeIf { prefs.contains("enabled_$id") },
        crashCount = prefs.getInt("crashes_$id", 0).takeIf { prefs.contains("crashes_$id") },
        configJson = prefs.getString("config_$id", null).takeIf { prefs.contains("config_$id") },
        grantedCapabilities = prefs.getStringSet("granted_capabilities_$id", null)?.toSet(),
        activationResumable = prefs.getBoolean("activation_resumable_$id", false)
            .takeIf { prefs.contains("activation_resumable_$id") },
        dependencyOwners = dependencyOwners(id).takeIf { prefs.contains("dependency_owners_$id") },
    )

    @Synchronized
    override fun clearPluginState(id: String) {
        check(
            prefs.edit()
                .remove("enabled_$id")
                .remove("crashes_$id")
                .remove("config_$id")
                .remove("granted_capabilities_$id")
                .remove("dependency_owners_$id")
                .remove("activation_resumable_$id")
                .commit(),
        ) { "PLUGIN_STATE_WRITE_FAILED" }
    }

    @Synchronized
    override fun restorePluginState(id: String, snapshot: PluginStateSnapshot) {
        val editor = prefs.edit()
        fun applyValue(key: String, value: Any?) {
            when (value) {
                null -> editor.remove(key)
                is Boolean -> editor.putBoolean(key, value)
                is Int -> editor.putInt(key, value)
                is String -> editor.putString(key, value)
                is Set<*> -> editor.putStringSet(key, value.filterIsInstance<String>().toSet())
                else -> error("PLUGIN_STATE_SNAPSHOT_INVALID")
            }
        }
        applyValue("enabled_$id", snapshot.enabledOverride)
        applyValue("crashes_$id", snapshot.crashCount)
        applyValue("config_$id", snapshot.configJson)
        applyValue("granted_capabilities_$id", snapshot.grantedCapabilities)
        applyValue("dependency_owners_$id", snapshot.dependencyOwners?.let { JSONObject(it).toString() })
        applyValue("activation_resumable_$id", snapshot.activationResumable)
        check(editor.commit()) { "PLUGIN_STATE_WRITE_FAILED" }
    }
}
