package io.github.mangi.eta.plugin

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/**
 * 动态技能提供者的轻量 JSON 协议。
 *
 * 列表脚本返回 `{ "skills": [{ "id", "name", "description"?, "hasScripts"?, ... }] }`
 * 或直接返回数组；读取脚本返回 `{ "name"?, "description"?, "body", "references"? }`。
 * 宿主负责命名空间化、大小限制与失败隔离，脚本本身不能写入宿主技能索引。
 */
object EtaDynamicSkillProtocol {
    const val MAX_SKILLS_PER_PROVIDER = 128
    const val MAX_NAME_CHARS = 120
    const val MAX_DESCRIPTION_CHARS = 600
    const val MAX_BODY_BYTES = 128 * 1024
    const val MAX_REFERENCES = 32
    const val MAX_REFERENCE_CHARS = 500
    const val MAX_LIST_OUTPUT_CHARS = 1024 * 1024

    private val ID_PATTERN = Regex("^[a-z0-9][a-z0-9._-]{1,63}$")

    data class ListItem(
        val id: String,
        val rawId: String,
        val name: String,
        val description: String,
        val hasScripts: Boolean = false,
        val hasReferences: Boolean = false,
        val hasAssets: Boolean = false,
        val hasEvals: Boolean = false,
    )

    data class ReadResult(
        val name: String?,
        val description: String?,
        val body: String,
        val references: List<String>,
    )

    fun parseList(providerId: String, output: String): List<ListItem> {
        if (output.length > MAX_LIST_OUTPUT_CHARS) {
            throw IllegalArgumentException("ETAP_SKILL_PROVIDER_LIST_TOO_LARGE")
        }
        val parsed = runCatching { JSONTokener(output).nextValue() }.getOrNull()
            ?: throw IllegalArgumentException("ETAP_SKILL_PROVIDER_LIST_INVALID")
        val array: JSONArray = when (parsed) {
            is JSONArray -> parsed
            is JSONObject -> parsed.optJSONArray("skills")
                ?: throw IllegalArgumentException("ETAP_SKILL_PROVIDER_LIST_INVALID")
            else -> throw IllegalArgumentException("ETAP_SKILL_PROVIDER_LIST_INVALID")
        }
        if (array.length() > MAX_SKILLS_PER_PROVIDER) {
            throw IllegalArgumentException("ETAP_SKILL_PROVIDER_LIST_TOO_LARGE")
        }
        val result = ArrayList<ListItem>(array.length())
        val seen = mutableSetOf<String>()
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index)
                ?: throw IllegalArgumentException("ETAP_SKILL_PROVIDER_ITEM_INVALID")
            val rawId = item.optString("id").trim()
            require(ID_PATTERN.matches(rawId)) { "ETAP_SKILL_PROVIDER_SKILL_ID_INVALID" }
            val name = item.optString("name").trim()
            require(name.isNotEmpty() && name.length <= MAX_NAME_CHARS) { "ETAP_SKILL_PROVIDER_NAME_INVALID" }
            val description = item.optString("description").trim()
            require(description.length <= MAX_DESCRIPTION_CHARS) { "ETAP_SKILL_PROVIDER_DESCRIPTION_INVALID" }
            val namespacedId = "$providerId.$rawId"
            require(namespacedId.length <= 128 && seen.add(namespacedId)) { "ETAP_SKILL_PROVIDER_DUPLICATE" }
            result += ListItem(
                id = namespacedId,
                rawId = rawId,
                name = name,
                description = description,
                hasScripts = item.optBoolean("hasScripts", false),
                hasReferences = item.optBoolean("hasReferences", false),
                hasAssets = item.optBoolean("hasAssets", false),
                hasEvals = item.optBoolean("hasEvals", false),
            )
        }
        return result
    }

    fun parseRead(output: String): ReadResult? {
        val root = runCatching { JSONObject(output) }.getOrNull() ?: return null
        val body = root.optString("body")
        if (body.isBlank() || body.toByteArray(Charsets.UTF_8).size > MAX_BODY_BYTES) return null
        val name = root.optString("name").trim().takeIf { it.isNotEmpty() }?.also {
            if (it.length > MAX_NAME_CHARS) return null
        }
        val description = root.optString("description").trim().takeIf { it.isNotEmpty() }?.also {
            if (it.length > MAX_DESCRIPTION_CHARS) return null
        }
        val referencesJson = root.optJSONArray("references") ?: JSONArray()
        if (referencesJson.length() > MAX_REFERENCES) return null
        val references = (0 until referencesJson.length()).map { index ->
            val value = referencesJson.opt(index) as? String ?: return null
            if (value.isBlank() || value.length > MAX_REFERENCE_CHARS) return null
            value
        }
        return ReadResult(name = name, description = description, body = body, references = references)
    }
}
