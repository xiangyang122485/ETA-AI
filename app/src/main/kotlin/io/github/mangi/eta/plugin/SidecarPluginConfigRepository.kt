package io.github.mangi.eta.plugin

import android.content.Context
import org.json.JSONObject

/**
 * 侧车插件配置覆盖存储：用户在设置页填写的 JSON 对象按 (ownerId, pluginId) 持久化，
 * 内置侧车部署时覆盖 ETAP 包声明的默认 config，并触发插件清单摘要变化从而重建侧车。
 *
 * 仅保存覆盖值本身，不读取或回显插件清单里可能含密钥的默认配置；外部回环侧车由用户自行维护 plugin.json。
 */
internal object SidecarPluginConfigRepository {
    const val MAX_BYTES = EtapPackageLoader.MAX_SIDECAR_CONFIG_BYTES

    private const val PREFS = "eta_sidecar_plugin_config"
    private val ID_PATTERN = Regex("^[a-zA-Z0-9][a-zA-Z0-9._-]{0,63}$")

    enum class ConfigError {
        INVALID_ID,
        INVALID_JSON,
        NOT_OBJECT,
        TOO_LARGE,
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun key(ownerId: String, pluginId: String): String = "$ownerId::$pluginId"

    fun overrideFor(context: Context, ownerId: String, pluginId: String): String? {
        if (!validId(ownerId) || !validId(pluginId)) return null
        return prefs(context).getString(key(ownerId, pluginId), null)
    }

    fun hasOverride(context: Context, ownerId: String, pluginId: String): Boolean =
        overrideFor(context, ownerId, pluginId) != null

    /** 保存覆盖配置；空白内容等价于恢复包内默认配置。 */
    fun saveOverride(context: Context, ownerId: String, pluginId: String, raw: String): ConfigError? {
        if (!validId(ownerId) || !validId(pluginId)) return ConfigError.INVALID_ID
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) {
            clearOverride(context, ownerId, pluginId)
            return null
        }
        if (!trimmed.startsWith("{")) return ConfigError.NOT_OBJECT
        if (trimmed.toByteArray(Charsets.UTF_8).size > MAX_BYTES) return ConfigError.TOO_LARGE
        val parsed = runCatching { JSONObject(trimmed) }.getOrNull() ?: return ConfigError.INVALID_JSON
        val normalized = parsed.toString()
        if (normalized.toByteArray(Charsets.UTF_8).size > MAX_BYTES) return ConfigError.TOO_LARGE
        prefs(context).edit().putString(key(ownerId, pluginId), normalized).apply()
        return null
    }

    fun clearOverride(context: Context, ownerId: String, pluginId: String) {
        if (!validId(ownerId) || !validId(pluginId)) return
        prefs(context).edit().remove(key(ownerId, pluginId)).apply()
    }

    fun effectiveConfig(context: Context, ownerId: String, pluginId: String, packageConfig: String): String =
        overrideFor(context, ownerId, pluginId) ?: packageConfig

    private fun validId(value: String): Boolean = ID_PATTERN.matches(value)
}
