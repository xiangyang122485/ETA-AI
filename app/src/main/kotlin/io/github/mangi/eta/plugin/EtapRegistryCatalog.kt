package io.github.mangi.eta.plugin

import java.io.InputStream
import java.net.URI
import java.net.URISyntaxException
import java.util.Base64
import org.json.JSONObject

internal fun normalizeEtapRegistryIndexReference(reference: String): String {
    val trimmed = reference.trim()
    val normalized = if (trimmed.contains("://")) trimmed else "https://$trimmed"
    return normalized.takeIf { isEtapRegistrySourceReference("remote", it) }
        ?: throw IllegalArgumentException("REGISTRY_REMOTE_SOURCE_INVALID")
}

internal fun isEtapRegistrySourceReference(kind: String, reference: String): Boolean {
    val uri = try {
        URI(reference)
    } catch (_: URISyntaxException) {
        return false
    }
    if (uri.rawFragment != null || uri.rawUserInfo != null) return false
    return when (kind) {
        "local" -> uri.scheme == "content" && uri.rawAuthority?.matches(Regex("[A-Za-z0-9._-]+")) == true
        "remote" -> uri.scheme.equals("https", ignoreCase = true) && uri.host != null &&
            (uri.port == -1 || uri.port in 1..65535)
        "npm" -> runCatching { EtapNpmPackageReference.parse(reference); true }.getOrDefault(false)
        else -> false
    }
}

/** Versioned, metadata-only ETAP registry catalog. It never installs, executes, or grants a package. */
data class EtapRegistryCategory(
    val id: String,
    val title: String,
)

data class EtapRegistrySource(
    val kind: String,
    val reference: String,
    val publisher: String,
)

data class EtapPublisherProof(
    val keyId: String,
    val signatureBase64: String,
)

data class EtapRegistryCandidate(
    val pluginId: String,
    val name: String,
    val version: String,
    val archiveDigest: String,
    val source: EtapRegistrySource,
    val summary: String = "",
    /** 由索引源声明的分类、标签与详情文案；宿主不再按插件 ID 硬编码。 */
    val category: String = "",
    val tags: List<String> = emptyList(),
    val highlights: List<String> = emptyList(),
    val tryPrompt: String? = null,
    val setupHint: String = "",
    val archiveSource: EtapRegistrySource? = null,
    val publisherProof: EtapPublisherProof? = null,
) {
    val effectiveArchiveSource: EtapRegistrySource get() = archiveSource ?: source

    fun signedPayload(catalog: EtapRegistryCatalog): ByteArray {
        val baseFields = listOf(
            "ETA-ETAP-PUBLISHER-PROOF",
            "1",
            catalog.schemaVersion.toString(),
            catalog.id,
            catalog.source.kind,
            catalog.source.reference,
            catalog.source.publisher,
            pluginId,
            name,
            version,
            archiveDigest,
            source.kind,
            source.reference,
            source.publisher,
            effectiveArchiveSource.kind,
            effectiveArchiveSource.reference,
            summary,
        )
        // 保持旧签名载荷不变；只有索引实际携带展示元数据时才追加到签名范围。
        val metadataFields = if (category.isNotEmpty() || tags.isNotEmpty() || highlights.isNotEmpty() ||
            tryPrompt != null || setupHint.isNotEmpty()
        ) {
            listOf(
                "META-1",
                category,
                tags.joinToString("\n"),
                highlights.joinToString("\n"),
                tryPrompt.orEmpty(),
                setupHint,
            )
        } else {
            emptyList()
        }
        val fields = (baseFields + metadataFields).map { it.toByteArray(Charsets.UTF_8) }
        val output = java.io.ByteArrayOutputStream()
        java.io.DataOutputStream(output).use { data ->
            fields.forEach { field ->
                data.writeInt(field.size)
                data.write(field)
            }
        }
        return output.toByteArray()
    }
}

data class EtapRegistryCatalog(
    val schemaVersion: Int,
    val id: String,
    val name: String,
    val source: EtapRegistrySource,
    val candidates: List<EtapRegistryCandidate>,
    val categories: List<EtapRegistryCategory> = emptyList(),
    val description: String = "",
)

class EtapRegistryCatalogException(message: String) : IllegalArgumentException(message)

object EtapRegistryCatalogParser {
    const val CURRENT_SCHEMA_VERSION = 1
    private val ID = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")
    private val VERSION = Regex("[0-9]+\\.[0-9]+\\.[0-9]+(?:[-+][0-9A-Za-z.-]+)?")
    private val DIGEST = Regex("[0-9a-f]{64}")
    const val MAX_INPUT_BYTES = 16 * 1024 * 1024
    const val MAX_CANDIDATES = 256
    const val MAX_FIELD_LENGTH = 4096

    fun parse(input: InputStream): EtapRegistryCatalog = input.use { stream ->
        val bytes = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = stream.read(buffer)
            if (count < 0) break
            if (bytes.size() + count > MAX_INPUT_BYTES) throw EtapRegistryCatalogException("REGISTRY_CATALOG_TOO_LARGE")
            bytes.write(buffer, 0, count)
        }
        parse(bytes.toByteArray().toString(Charsets.UTF_8))
    }

    fun parse(json: String): EtapRegistryCatalog {
        requireCatalog(json.toByteArray(Charsets.UTF_8).size <= MAX_INPUT_BYTES, "REGISTRY_CATALOG_TOO_LARGE")
        val root = runCatching { JSONObject(json) }.getOrElse {
            throw EtapRegistryCatalogException("REGISTRY_CATALOG_INVALID_JSON")
        }
        requireFields(root, setOf("schemaVersion", "id", "name", "source", "candidates", "categories", "description"), "catalog")
        val schemaVersion = requiredInt(root, "schemaVersion")
        requireCatalog(schemaVersion == CURRENT_SCHEMA_VERSION, "REGISTRY_CATALOG_UNSUPPORTED_SCHEMA")
        val id = requiredId(root, "id")
        val name = requiredText(root, "name")
        val source = parseSource(root.requiredObject("source"), "catalog.source")
        val description = optionalText(root, "description", "catalog")
        val categories = parseCategories(root.optJSONArray("categories"))
        val rawCandidates = root.optJSONArray("candidates")
            ?: throw EtapRegistryCatalogException("REGISTRY_CATALOG_CANDIDATES_REQUIRED")
        requireCatalog(rawCandidates.length() <= MAX_CANDIDATES, "REGISTRY_CATALOG_TOO_MANY_CANDIDATES")
        val candidates = buildList {
            for (index in 0 until rawCandidates.length()) {
                val item = rawCandidates.optJSONObject(index)
                    ?: throw EtapRegistryCatalogException("REGISTRY_CATALOG_CANDIDATE_INVALID_$index")
                add(parseCandidate(item, index, categories))
            }
        }
        requireCatalog(candidates.map { it.pluginId to it.version }.toSet().size == candidates.size,
            "REGISTRY_CATALOG_DUPLICATE_CANDIDATE")
        return EtapRegistryCatalog(schemaVersion, id, name, source, candidates, categories, description)
    }

    private fun parseCandidate(item: JSONObject, index: Int, categories: List<EtapRegistryCategory>): EtapRegistryCandidate {
        val prefix = "candidates[$index]"
        requireFields(item, setOf("pluginId", "name", "version", "archiveDigest", "source", "summary", "category", "tags", "highlights", "tryPrompt", "setupHint", "archiveSource", "publisherProof"), prefix)
        val source = parseSource(item.requiredObject("source"), "$prefix.source")
        val archiveSource = item.optJSONObject("archiveSource")?.let {
            parseSource(it, "$prefix.archiveSource")
        }
        val proof = item.optJSONObject("publisherProof")?.let { proofJson ->
            requireFields(proofJson, setOf("keyId", "signatureBase64"), "$prefix.publisherProof")
            val keyId = requiredId(proofJson, "keyId", "$prefix.publisherProof")
            val signature = requiredText(proofJson, "signatureBase64", "$prefix.publisherProof")
            val decoded = runCatching { Base64.getDecoder().decode(signature) }.getOrElse {
                throw EtapRegistryCatalogException("REGISTRY_PUBLISHER_SIGNATURE_INVALID")
            }
            requireCatalog(decoded.size == 64, "REGISTRY_PUBLISHER_SIGNATURE_INVALID")
            EtapPublisherProof(keyId, signature)
        }
        val category = optionalText(item, "category", prefix)
        if (category.isNotEmpty() && categories.isNotEmpty()) {
            requireCatalog(categories.any { it.id == category || it.title == category }, "$prefix.category_invalid")
        }
        val tags = optionalStringArray(item, "tags", prefix, maxItems = 16, maxLength = 64)
        val highlights = optionalStringArray(item, "highlights", prefix, maxItems = 12, maxLength = 500)
        val tryPrompt = optionalText(item, "tryPrompt", prefix).takeIf(String::isNotEmpty)
        val setupHint = optionalText(item, "setupHint", prefix)
        return EtapRegistryCandidate(
            pluginId = requiredId(item, "pluginId", prefix),
            name = requiredText(item, "name", prefix),
            version = requiredVersion(item, "version", prefix),
            archiveDigest = requiredDigest(item, "archiveDigest", prefix),
            source = source,
            summary = optionalText(item, "summary", prefix),
            category = category,
            tags = tags,
            highlights = highlights,
            tryPrompt = tryPrompt,
            setupHint = setupHint,
            archiveSource = archiveSource,
            publisherProof = proof,
        )
    }

    private fun parseSource(item: JSONObject, path: String): EtapRegistrySource {
        requireFields(item, setOf("kind", "reference", "publisher"), path)
        val kind = requiredText(item, "kind", path)
        requireCatalog(kind == "local" || kind == "remote" || kind == "npm", "$path.kind_invalid")
        val reference = requiredText(item, "reference", path)
        requireCatalog(isEtapRegistrySourceReference(kind, reference), "$path.reference_invalid")
        return EtapRegistrySource(kind, reference, requiredText(item, "publisher", path))
    }

    private fun parseCategories(raw: org.json.JSONArray?): List<EtapRegistryCategory> {
        if (raw == null) return emptyList()
        requireCatalog(raw.length() <= 64, "REGISTRY_CATEGORIES_TOO_MANY")
        val seen = mutableSetOf<String>()
        return (0 until raw.length()).map { index ->
            val item = raw.optJSONObject(index) ?: throw EtapRegistryCatalogException("REGISTRY_CATEGORY_INVALID")
            requireFields(item, setOf("id", "title"), "categories[$index]")
            val id = requiredId(item, "id", "categories[$index]")
            val title = requiredText(item, "title", "categories[$index]")
            requireCatalog(title.length <= 80 && seen.add(id), "REGISTRY_CATEGORY_INVALID")
            EtapRegistryCategory(id, title)
        }
    }

    private fun optionalStringArray(
        item: JSONObject,
        key: String,
        path: String,
        maxItems: Int,
        maxLength: Int,
    ): List<String> {
        if (!item.has(key)) return emptyList()
        val array = item.optJSONArray(key) ?: throw EtapRegistryCatalogException("REGISTRY_FIELD_INVALID:$path.$key")
        requireCatalog(array.length() <= maxItems, "REGISTRY_FIELD_INVALID:$path.$key")
        val result = (0 until array.length()).map { index ->
            val rawValue = array.opt(index)
            requireCatalog(rawValue is String && rawValue.isNotBlank() && rawValue.length <= maxLength,
                "REGISTRY_FIELD_INVALID:$path.$key")
            (rawValue as String).trim()
        }
        requireCatalog(result.distinct().size == result.size, "REGISTRY_FIELD_INVALID:$path.$key")
        return result
    }

    private fun requiredText(item: JSONObject, key: String, path: String = key): String {
        requireCatalog(item.has(key) && item.opt(key) is String, "REGISTRY_FIELD_REQUIRED:$path.$key")
        return item.getString(key).trim().also {
            requireCatalog(it.isNotEmpty(), "REGISTRY_FIELD_EMPTY:$path.$key")
            requireCatalog(it.length <= MAX_FIELD_LENGTH, "REGISTRY_FIELD_TOO_LONG:$path.$key")
        }
    }

    private fun optionalText(item: JSONObject, key: String, path: String): String {
        if (!item.has(key)) return ""
        return requiredText(item, key, path)
    }

    private fun requiredId(item: JSONObject, key: String, path: String = key): String =
        requiredText(item, key, path).also { requireCatalog(ID.matches(it), "REGISTRY_FIELD_INVALID:$path.$key") }

    private fun requiredVersion(item: JSONObject, key: String, path: String): String =
        requiredText(item, key, path).also { requireCatalog(VERSION.matches(it), "REGISTRY_FIELD_INVALID:$path.$key") }

    private fun requiredDigest(item: JSONObject, key: String, path: String): String =
        requiredText(item, key, path).also { requireCatalog(DIGEST.matches(it), "REGISTRY_FIELD_INVALID:$path.$key") }

    private fun requiredInt(item: JSONObject, key: String): Int {
        requireCatalog(item.has(key) && item.opt(key) is Int, "REGISTRY_FIELD_REQUIRED:$key")
        return item.getInt(key)
    }

    private fun requireFields(item: JSONObject, allowed: Set<String>, path: String) {
        val keys = item.keys().asSequence().toSet()
        requireCatalog(keys.all { it in allowed }, "$path.unknown_fields")
    }

    private fun JSONObject.requiredObject(key: String): JSONObject {
        requireCatalog(has(key) && opt(key) is JSONObject, "REGISTRY_FIELD_REQUIRED:$key")
        return getJSONObject(key)
    }

    private fun requireCatalog(condition: Boolean, message: String) {
        if (!condition) throw EtapRegistryCatalogException(message)
    }
}

/** A source is injected by the host; this slice deliberately contains no network client or URL. */
fun interface EtapRegistrySourceProvider {
    fun openCatalog(): InputStream
}

class EtapRegistryCatalogRepository(
    private val sourceProvider: EtapRegistrySourceProvider,
) {
    fun read(): EtapRegistryCatalog = sourceProvider.openCatalog().use(EtapRegistryCatalogParser::parse)

    fun list(catalog: EtapRegistryCatalog = read()): List<EtapRegistryCandidate> = catalog.candidates

    fun search(query: String, catalog: EtapRegistryCatalog = read()): List<EtapRegistryCandidate> {
        val needle = query.trim().lowercase()
        if (needle.isEmpty()) return list(catalog)
        return catalog.candidates.filter {
            listOf(it.pluginId, it.name, it.version, it.summary).any { value ->
                value.lowercase().contains(needle)
            }
        }
    }

    fun filter(
        pluginId: String? = null,
        version: String? = null,
        catalog: EtapRegistryCatalog = read(),
    ): List<EtapRegistryCandidate> = catalog.candidates.filter {
        (pluginId == null || it.pluginId == pluginId) && (version == null || it.version == version)
    }
}
