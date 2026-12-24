package io.github.mangi.eta.plugin

import java.security.KeyStore
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject

internal data class EtapSettingField(
    val key: String,
    val label: String,
    val description: String,
    val type: String,
    val defaultValue: String,
    val required: Boolean,
    val maxLength: Int,
    val options: List<String> = emptyList(),
    val localizedLabels: Map<String, String> = emptyMap(),
    val localizedDescriptions: Map<String, String> = emptyMap(),
) {
    val secret: Boolean get() = type == SECRET
    val multiline: Boolean get() = type == MULTILINE
    val toggle: Boolean get() = type == TOGGLE

    fun localizedLabel(localeTag: String?): String = pickLocalized(localizedLabels, localeTag) ?: label

    fun localizedDescription(localeTag: String?): String =
        pickLocalized(localizedDescriptions, localeTag) ?: description

    fun isValidValue(value: String): Boolean = when (type) {
        NUMBER -> if (value.isBlank()) !required else NUMBER_PATTERN.matches(value)
        URL -> value.isBlank() || isValidHttpUrl(value)
        TOGGLE -> value == "true" || value == "false"
        SELECT -> value in options
        else -> true
    }

    private fun pickLocalized(values: Map<String, String>, localeTag: String?): String? {
        if (values.isEmpty() || localeTag.isNullOrBlank()) return null
        val normalized = localeTag.replace('_', '-').lowercase()
        values[normalized]?.let { return it }
        val language = normalized.substringBefore('-')
        return values[language] ?: values.entries.firstOrNull { it.key.substringBefore('-') == language }?.value
    }

    companion object {
        const val TEXT = "text"
        const val MULTILINE = "multiline"
        const val SECRET = "secret"
        const val TOGGLE = "toggle"
        const val SELECT = "select"
        const val NUMBER = "number"
        const val URL = "url"
        val TYPES = setOf(TEXT, MULTILINE, SECRET, TOGGLE, SELECT, NUMBER, URL)

        private val NUMBER_PATTERN = Regex("^-?[0-9]{1,15}(\\.[0-9]{1,6})?$")
        private val LOCALE_TAG_PATTERN = Regex("^[a-z]{2,3}(-[a-z0-9]{2,8}){0,2}$")

        fun isValidHttpUrl(value: String): Boolean {
            if (value.length > 2_048) return false
            val uri = runCatching { java.net.URI(value) }.getOrNull() ?: return false
            val scheme = uri.scheme?.lowercase() ?: return false
            return (scheme == "http" || scheme == "https") &&
                !uri.host.isNullOrBlank() &&
                uri.userInfo == null &&
                !uri.host.contains(' ')
        }

        fun parseLocaleMap(
            value: org.json.JSONObject?,
            maxLength: Int,
            errorCode: String,
        ): Map<String, String> {
            if (value == null) return emptyMap()
            require(value.length() <= 8) { errorCode }
            val result = linkedMapOf<String, String>()
            value.keys().forEach { rawKey ->
                val key = rawKey.replace('_', '-').lowercase()
                val text = value.opt(rawKey) as? String ?: throw IllegalArgumentException(errorCode)
                require(LOCALE_TAG_PATTERN.matches(key) && text.isNotBlank() && text.length <= maxLength) { errorCode }
                require(result.put(key, text) == null) { errorCode }
            }
            return result
        }
    }
}

internal data class EtapPluginSettingsSchema(val version: Int, val fields: List<EtapSettingField>) {
    val defaults: JSONObject
        get() = JSONObject().apply {
            fields.filterNot(EtapSettingField::secret).forEach { put(it.key, it.defaultValue) }
        }

    fun validate(values: JSONObject, allowPartialSecrets: Boolean = false): JSONObject {
        val keys = fields.mapTo(mutableSetOf(), EtapSettingField::key)
        require(values.keys().asSequence().all { it in keys }) { "ETAP_SETTINGS_UNKNOWN_FIELD" }
        val normalized = JSONObject()
        fields.forEach { field ->
            if (field.secret && allowPartialSecrets && !values.has(field.key)) return@forEach
            require(!values.has(field.key) || values.opt(field.key) is String) { "ETAP_SETTINGS_VALUE_INVALID" }
            val value = if (values.has(field.key)) values.getString(field.key) else field.defaultValue
            if (allowPartialSecrets && value.isBlank() && (field.secret || field.required)) return@forEach
            require(value.length <= field.maxLength) { "ETAP_SETTINGS_VALUE_TOO_LONG" }
            require(field.isValidValue(value)) { "ETAP_SETTINGS_VALUE_INVALID" }
            if (field.required && !allowPartialSecrets) require(value.isNotBlank()) { "ETAP_SETTINGS_REQUIRED" }
            normalized.put(field.key, value)
        }
        return normalized
    }

    fun field(key: String): EtapSettingField? = fields.firstOrNull { it.key == key }

    companion object {
        const val MAX_FIELDS = 32
        const val MAX_VALUE_CHARS = 8_192

        fun parse(value: JSONObject?): EtapPluginSettingsSchema? {
            if (value == null) return null
            require(value.keys().asSequence().all { it in setOf("version", "fields") }) {
                "ETAP_SETTINGS_FIELDS_INVALID"
            }
            val version = value.opt("version") as? Number
            require(version != null && version.toDouble() == 1.0) { "ETAP_SETTINGS_VERSION_INVALID" }
            val fieldsJson = value.optJSONArray("fields") ?: error("ETAP_SETTINGS_FIELDS_INVALID")
            require(fieldsJson.length() in 1..MAX_FIELDS) { "ETAP_SETTINGS_FIELD_COUNT_INVALID" }
            val keys = mutableSetOf<String>()
            val fields = (0 until fieldsJson.length()).map { index ->
                val field = fieldsJson.getJSONObject(index)
                require(field.keys().asSequence().all {
                    it in setOf(
                        "key", "label", "description", "type", "default", "required", "maxLength", "options",
                        "localizedLabels", "localizedDescriptions",
                    )
                }) { "ETAP_SETTINGS_FIELD_INVALID" }
                require(field.opt("key") is String && field.opt("label") is String &&
                    field.opt("type") is String && field.opt("default") is String &&
                    (!field.has("description") || field.opt("description") is String) &&
                    (!field.has("maxLength") || field.opt("maxLength") is Number) &&
                    (!field.has("required") || field.opt("required") is Boolean) &&
                    (!field.has("options") || field.opt("options") is JSONArray) &&
                    (!field.has("localizedLabels") || field.opt("localizedLabels") is JSONObject) &&
                    (!field.has("localizedDescriptions") || field.opt("localizedDescriptions") is JSONObject)
                ) { "ETAP_SETTINGS_FIELD_INVALID" }
                val key = field.getString("key")
                val label = field.getString("label")
                val type = field.getString("type")
                val defaultValue = field.getString("default")
                val maxLengthValue = field.opt("maxLength") as? Number
                val maxLength = maxLengthValue?.toInt() ?: 1_024
                require((maxLengthValue == null || maxLengthValue.toDouble() == maxLength.toDouble())) {
                    "ETAP_SETTINGS_VALUE_INVALID"
                }
                require(Regex("^[a-z][a-z0-9_]{0,47}$").matches(key) && keys.add(key)) {
                    "ETAP_SETTINGS_KEY_INVALID"
                }
                require(label.isNotBlank() && label.length <= 80 && type in EtapSettingField.TYPES) {
                    "ETAP_SETTINGS_FIELD_INVALID"
                }
                require(defaultValue.length <= MAX_VALUE_CHARS && maxLength in 1..MAX_VALUE_CHARS &&
                    defaultValue.length <= maxLength
                ) { "ETAP_SETTINGS_VALUE_INVALID" }
                require(field.opt("required") == null || field.opt("required") is Boolean) {
                    "ETAP_SETTINGS_REQUIRED_INVALID"
                }
                val description = field.optString("description")
                require(description.length <= 160) { "ETAP_SETTINGS_FIELD_INVALID" }
                val required = field.optBoolean("required", false)
                val optionsJson = field.optJSONArray("options") ?: JSONArray()
                val options = (0 until optionsJson.length()).map { optionIndex ->
                    optionsJson.opt(optionIndex) as? String ?: error("ETAP_SETTINGS_OPTIONS_INVALID")
                }
                if (type == EtapSettingField.SELECT) {
                    require(options.size in 1..16 && options.distinct().size == options.size && defaultValue in options) {
                        "ETAP_SETTINGS_OPTIONS_INVALID"
                    }
                } else require(options.isEmpty()) { "ETAP_SETTINGS_OPTIONS_INVALID" }
                if (type == EtapSettingField.SECRET) require(defaultValue.isEmpty()) {
                    "ETAP_SETTINGS_SECRET_DEFAULT_INVALID"
                }
                val localizedLabels = EtapSettingField.parseLocaleMap(
                    field.optJSONObject("localizedLabels"),
                    maxLength = 80,
                    errorCode = "ETAP_SETTINGS_LOCALE_INVALID",
                )
                val localizedDescriptions = EtapSettingField.parseLocaleMap(
                    field.optJSONObject("localizedDescriptions"),
                    maxLength = 160,
                    errorCode = "ETAP_SETTINGS_LOCALE_INVALID",
                )
                val typedField = EtapSettingField(
                    key = key,
                    label = label,
                    description = description,
                    type = type,
                    defaultValue = defaultValue,
                    required = required,
                    maxLength = maxLength,
                    options = options,
                    localizedLabels = localizedLabels,
                    localizedDescriptions = localizedDescriptions,
                )
                require(typedField.isValidValue(defaultValue)) { "ETAP_SETTINGS_VALUE_INVALID" }
                typedField
            }
            return EtapPluginSettingsSchema(1, fields)
        }
    }
}

interface EtapPluginSecretStore {
    fun read(ownerId: String, key: String): String?
    fun write(ownerId: String, key: String, value: String)
    fun snapshotOwner(ownerId: String): Map<String, String>
    fun restoreOwner(ownerId: String, values: Map<String, String>)
    fun clearOwner(ownerId: String)
}

internal class MemoryEtapPluginSecretStore : EtapPluginSecretStore {
    private val values = mutableMapOf<Pair<String, String>, String>()

    @Synchronized
    override fun read(ownerId: String, key: String): String? = values[ownerId to key]

    @Synchronized
    override fun write(ownerId: String, key: String, value: String) {
        if (value.isBlank()) values.remove(ownerId to key) else values[ownerId to key] = value
    }

    @Synchronized
    override fun snapshotOwner(ownerId: String): Map<String, String> = values
        .filterKeys { it.first == ownerId }
        .mapKeys { it.key.second }

    @Synchronized
    override fun restoreOwner(ownerId: String, values: Map<String, String>) {
        clearOwner(ownerId)
        values.forEach { (key, value) -> this.values[ownerId to key] = value }
    }

    @Synchronized
    override fun clearOwner(ownerId: String) {
        values.keys.removeAll { it.first == ownerId }
    }
}

internal class EncryptedEtapPluginSecretStore(context: Context) : EtapPluginSecretStore {
    private val preferences = context.applicationContext.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)

    @Synchronized
    override fun read(ownerId: String, key: String): String? = decode(storageKey(ownerId, key), preferences.getString(storageKey(ownerId, key), null))

    @Synchronized
    override fun write(ownerId: String, key: String, value: String) {
        val storageKey = storageKey(ownerId, key)
        val indexKey = ownerIndexKey(ownerId)
        val keys = preferences.getStringSet(indexKey, emptySet()).orEmpty().toMutableSet()
        val editor = preferences.edit()
        if (value.isBlank()) {
            editor.remove(storageKey)
            keys.remove(key)
        } else {
            editor.putString(storageKey, encode(storageKey, value))
            keys += key
        }
        if (keys.isEmpty()) editor.remove(indexKey) else editor.putStringSet(indexKey, keys)
        check(editor.commit()) { "ETAP_SECRET_STORAGE_FAILED" }
    }

    @Synchronized
    override fun snapshotOwner(ownerId: String): Map<String, String> = preferences
        .getStringSet(ownerIndexKey(ownerId), emptySet()).orEmpty()
        .mapNotNull { key -> read(ownerId, key)?.let { key to it } }
        .toMap()

    @Synchronized
    override fun restoreOwner(ownerId: String, values: Map<String, String>) {
        val indexKey = ownerIndexKey(ownerId)
        val previousKeys = preferences.getStringSet(indexKey, emptySet()).orEmpty()
        val editor = preferences.edit()
        previousKeys.forEach { editor.remove(storageKey(ownerId, it)) }
        if (values.isEmpty()) editor.remove(indexKey) else {
            val restored = values.keys.toSet()
            values.forEach { (key, value) -> editor.putString(storageKey(ownerId, key), encode(storageKey(ownerId, key), value)) }
            editor.putStringSet(indexKey, restored)
        }
        check(editor.commit()) { "ETAP_SECRET_STORAGE_FAILED" }
    }

    @Synchronized
    override fun clearOwner(ownerId: String) {
        val indexKey = ownerIndexKey(ownerId)
        val keys = preferences.getStringSet(indexKey, emptySet()).orEmpty()
        val editor = preferences.edit().remove(indexKey)
        keys.forEach { editor.remove(storageKey(ownerId, it)) }
        check(editor.commit()) { "ETAP_SECRET_STORAGE_FAILED" }
    }

    private fun storageKey(ownerId: String, key: String): String =
        "secret_${sha256("$ownerId/$key")}" 

    private fun ownerIndexKey(ownerId: String): String = "owner_${sha256(ownerId)}"

    private fun encode(aad: String, value: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        cipher.updateAAD(aad.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(cipher.iv + cipher.doFinal(value.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
    }

    private fun decode(aad: String, value: String?): String? = runCatching {
        val payload = Base64.decode(value ?: return null, Base64.NO_WRAP)
        require(payload.size > GCM_IV_BYTES)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(GCM_TAG_BITS, payload, 0, GCM_IV_BYTES))
        cipher.updateAAD(aad.toByteArray(Charsets.UTF_8))
        cipher.doFinal(payload, GCM_IV_BYTES, payload.size - GCM_IV_BYTES).toString(Charsets.UTF_8)
    }.getOrNull()

    private fun secretKey(): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER).run {
            init(
                KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setRandomizedEncryptionRequired(true)
                    .build(),
            )
            generateKey()
        }
    }

    private fun sha256(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    private companion object {
        const val PREFERENCES_NAME = "eta_etap_secrets"
        const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        const val KEY_ALIAS = "eta_etap_secrets_v1"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val GCM_IV_BYTES = 12
        const val GCM_TAG_BITS = 128
    }
}
