package io.github.mangi.eta.plugin

import android.util.AtomicFile
import java.io.File
import java.security.MessageDigest
import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject

/** Localized text in a DSH Go market index. Missing locales fall back like DSH Go. */
data class DshGoMarketText(val values: Map<String, String>) {
    fun resolve(locale: String = "zh"): String {
        val normalized = locale.replace('_', '-').lowercase()
        val language = normalized.substringBefore('-')
        return values[normalized]
            ?: values[language]
            ?: values["zh"]
            ?: values["en"]
            ?: values.values.firstOrNull().orEmpty()
    }

    val all: List<String> get() = values.values.toList()
}

data class DshGoMarketDeclaration(val id: String, val title: DshGoMarketText)

enum class DshGoMarketRisk(val rank: Int) {
    LOW(0), MEDIUM(1), HIGH(2);

    companion object {
        fun parse(raw: String): DshGoMarketRisk? = entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }
    }
}

data class DshGoMarketSource(
    val type: String,
    val registry: String? = null,
    val url: String? = null,
    val commit: String? = null,
    val path: String? = null,
) {
    val label: String
        get() = when (type) {
            "npm" -> "npm ${registry ?: "https://registry.npmjs.org/"}"
            "git" -> "git ${url.orEmpty()}#${commit.orEmpty().take(12)}${path?.let { " · $it" }.orEmpty()}"
            else -> type
        }
}

data class DshGoMarketVersion(
    val version: String,
    val publishedEpochSeconds: Long,
    val source: DshGoMarketSource,
    val enginesDsh: String? = null,
)

data class DshGoMarketPlugin(
    val name: String,
    val title: DshGoMarketText? = null,
    val description: DshGoMarketText? = null,
    val icon: String? = null,
    val author: String? = null,
    val homepage: String? = null,
    val category: String? = null,
    val keywords: List<String> = emptyList(),
    val labels: List<String> = emptyList(),
    val versions: List<DshGoMarketVersion>,
    val stars: Long? = null,
    val weeklyDownloads: Long? = null,
) {
    val latest: DshGoMarketVersion get() = versions.first()

    /** 社区索引自带的关注量/下载量（如 DSH Market Pro 的 sortKeys），没有则为空。 */
    fun metricsText(): String? = buildList {
        weeklyDownloads?.takeIf { it > 0 }?.let { add("下载 " + compactCount(it)) }
        stars?.takeIf { it > 0 }?.let { add("★ " + compactCount(it)) }
    }.takeIf { it.isNotEmpty() }?.joinToString(" · ")

    private fun compactCount(value: Long): String = when {
        value >= 10_000 -> String.format(java.util.Locale.US, "%.1fw", value / 10_000.0)
        value >= 1_000 -> String.format(java.util.Locale.US, "%.1fk", value / 1_000.0)
        else -> value.toString()
    }
}

data class DshGoMarketListing(
    val name: String,
    val version: String,
    val tier: String,
    val title: DshGoMarketText? = null,
    val summary: DshGoMarketText? = null,
    val screenshots: List<String> = emptyList(),
    val adapted: Boolean = false,
    val minApp: String? = null,
    val features: List<String> = emptyList(),
    val risk: DshGoMarketRisk = DshGoMarketRisk.LOW,
    val flags: List<String> = emptyList(),
    val integrity: String? = null,
    val checkedAt: String? = null,
    val blockedVersions: Set<String> = emptySet(),
) {
    val isAdapted: Boolean get() = adapted && "not-adapted" !in flags
    val needsConfirm: Boolean get() = risk != DshGoMarketRisk.LOW
}

enum class DshGoMarketSection { OFFICIAL, ADAPTED }

enum class DshGoMarketScope { ALL, OFFICIAL, ADAPTED }

data class DshGoMarketFilter(
    val query: String = "",
    val category: String? = null,
    val tags: Set<String> = emptySet(),
    val scope: DshGoMarketScope = DshGoMarketScope.ALL,
    val showWebOnly: Boolean = true,
) {
    val terms: List<String>
        get() = query.trim().lowercase().split(Regex("\\s+")).filter(String::isNotEmpty)
}

class DshGoMarketEntry(
    val plugin: DshGoMarketPlugin,
    val listing: DshGoMarketListing?,
    val category: DshGoMarketDeclaration?,
    val labels: List<DshGoMarketDeclaration>,
    val webOnly: Boolean,
) {
    val name: String get() = plugin.name
    val latest: DshGoMarketVersion get() = plugin.latest
    val section: DshGoMarketSection?
        get() = when {
            listing?.tier == "official" -> DshGoMarketSection.OFFICIAL
            listing?.isAdapted == true -> DshGoMarketSection.ADAPTED
            else -> null
        }

    val risk: DshGoMarketRisk get() = listing?.risk ?: DshGoMarketRisk.LOW
    val flags: List<String> get() = listing?.flags.orEmpty()
    val isOfficial: Boolean get() = section == DshGoMarketSection.OFFICIAL
    val isAdapted: Boolean get() = section == DshGoMarketSection.ADAPTED

    val haystack: String = buildString {
        append(plugin.name).append('\n')
        plugin.title?.all?.forEach { append(it).append('\n') }
        plugin.description?.all?.forEach { append(it).append('\n') }
        listing?.title?.all?.forEach { append(it).append('\n') }
        listing?.summary?.all?.forEach { append(it).append('\n') }
        category?.title?.all?.forEach { append(it).append('\n') }
        labels.forEach { label ->
            append(label.id).append('\n')
            label.title.all.forEach { append(it).append('\n') }
        }
        listing?.features?.forEach { append(it).append('\n') }
        plugin.keywords.forEach { append(it).append('\n') }
        append(plugin.author.orEmpty())
    }.lowercase()

    fun title(locale: String = "zh"): String =
        listing?.title?.resolve(locale)?.takeIf(String::isNotBlank)
            ?: plugin.title?.resolve(locale)?.takeIf(String::isNotBlank)
            ?: plugin.name

    fun summary(locale: String = "zh"): String =
        listing?.summary?.resolve(locale)?.takeIf(String::isNotBlank)
            ?: plugin.description?.resolve(locale).orEmpty()

    fun matches(terms: List<String>): Boolean = terms.all(haystack::contains)
}

class DshGoMarketCatalog(
    val sourceId: String,
    val title: DshGoMarketText,
    val categories: Map<String, DshGoMarketDeclaration>,
    val labels: Map<String, DshGoMarketDeclaration>,
    val entries: List<DshGoMarketEntry>,
    val issues: List<String> = emptyList(),
) {
    val byName: Map<String, DshGoMarketEntry> by lazy { entries.associateBy { it.name } }

    fun categoriesFor(entries: List<DshGoMarketEntry> = this.entries): List<DshGoMarketDeclaration> {
        val present = entries.mapNotNull { it.plugin.category }.toSet()
        return categories.values.filter { it.id in present }
    }

    fun labelsFor(entries: List<DshGoMarketEntry> = this.entries): List<DshGoMarketDeclaration> {
        val present = entries.flatMap { it.plugin.labels }.toSet()
        return labels.values.filter { it.id in present }
    }
}

private val PACKAGE_NAME = Regex("^(?:@[a-z0-9][a-z0-9._~-]*/)?[a-z0-9][a-z0-9._~-]*$", RegexOption.IGNORE_CASE)
private const val NUMERIC = "(?:0|[1-9]\\d*)"
private val SEMVER = Regex("^($NUMERIC)\\.($NUMERIC)\\.($NUMERIC)(?:-((?:$NUMERIC|\\d*[a-zA-Z-][0-9a-zA-Z-]*)(?:\\.(?:$NUMERIC|\\d*[a-zA-Z-][0-9a-zA-Z-]*))*))?(?:\\+[0-9a-zA-Z-]+(?:\\.[0-9a-zA-Z-]+)*)?$")
private val COMMIT = Regex("^[0-9a-f]{40}$")
private val DATA_ICON = Regex("^data:(?:image/svg\\+xml|image/png|image/jpeg|image/webp);base64,[A-Za-z0-9+/]*={0,2}$")
private const val MAX_INLINE_ICON_BYTES = 32 * 1024
private const val MAX_MARKET_BYTES = 32L * 1024 * 1024
private val WEB_ONLY_CATEGORY_IDS = setOf("ui", "skin", "skins", "theme", "themes", "client", "clients", "web", "webui", "web-ui")
private val WEB_ONLY_CATEGORY_TITLE = Regex("\\b(?:ui|themes?|skins?|panels?|clients?|appearance)\\b", RegexOption.IGNORE_CASE)
private val WEB_ONLY_NAME = Regex("(?:client-ui|web-ui|webui|(?:^|[-/])(?:themes?|skins?)(?:-|$))")
private val RISK_FLAG_LEVELS = mapOf(
    "install-scripts" to DshGoMarketRisk.HIGH,
    "native-code" to DshGoMarketRisk.HIGH,
    "shell" to DshGoMarketRisk.MEDIUM,
    "filesystem" to DshGoMarketRisk.MEDIUM,
    "obfuscated" to DshGoMarketRisk.MEDIUM,
    "before-send" to DshGoMarketRisk.MEDIUM,
    "network" to DshGoMarketRisk.LOW,
    "canvas" to DshGoMarketRisk.LOW,
    "not-adapted" to DshGoMarketRisk.LOW,
)

object DshGoMarketParser {
    fun parseIndex(raw: String, sourceId: String): DshGoMarketCatalog = parseIndex(raw, sourceId, emptyMap())

    fun parseIndex(raw: String, sourceId: String, listings: Map<String, DshGoMarketListing>): DshGoMarketCatalog {
        require(raw.toByteArray(Charsets.UTF_8).size <= MAX_MARKET_BYTES) { "DSH_GO_MARKET_TOO_LARGE" }
        val root = runCatching { JSONObject(raw) }.getOrElse { throw IllegalArgumentException("DSH_GO_MARKET_INVALID_JSON") }
        require(root.opt("format") == 1) { "DSH_GO_MARKET_FORMAT_UNSUPPORTED" }
        val rawPlugins = root.optJSONArray("plugins") ?: throw IllegalArgumentException("DSH_GO_MARKET_PLUGINS_REQUIRED")
        val issues = ArrayList<String>()
        val metadata = root.optJSONObject("metadata") ?: JSONObject()
        val categories = parseDeclarations(metadata.optJSONObject("categories"), "categories", issues)
        val labels = parseDeclarations(metadata.optJSONObject("labels"), "labels", issues)
        val seen = HashSet<String>()
        val plugins = ArrayList<DshGoMarketPlugin>()
        for (position in 0 until rawPlugins.length()) {
            val item = rawPlugins.optJSONObject(position)
            if (item == null) {
                issues += "plugins[$position]: must be an object"
                continue
            }
            val plugin = parsePlugin(item, position, issues) ?: continue
            if (!seen.add(plugin.name)) {
                issues += "plugins[$position]: duplicate ${plugin.name}"
                continue
            }
            plugins += plugin
        }
        val entries = plugins.map { plugin ->
            val categoryId = plugin.category?.takeIf(categories::containsKey)
            val declaredLabels = plugin.labels.mapNotNull(labels::get)
            val listing = listings[plugin.name]?.takeIf { it.version == plugin.latest.version }
            val webOnly = isWebOnly(plugin.name, categoryId, categories[categoryId])
            DshGoMarketEntry(plugin, listing, categoryId?.let(categories::get), declaredLabels, webOnly)
        }
        val title = parseText(root.opt("title")) ?: DshGoMarketText(mapOf("en" to sourceId))
        return DshGoMarketCatalog(sourceId, title, categories, labels, entries, issues)
    }

    fun parseCommunity(raw: String, sourceId: String): DshGoMarketCatalog = parseIndex(raw, sourceId)

    fun parseSidecar(raw: String): Map<String, DshGoMarketListing> {
        val root = runCatching { JSONObject(raw) }.getOrElse { throw IllegalArgumentException("DSH_GO_SIDECAR_INVALID_JSON") }
        require(root.opt("schema") == 1) { "DSH_GO_SIDECAR_SCHEMA_UNSUPPORTED" }
        val plugins = root.optJSONObject("plugins") ?: throw IllegalArgumentException("DSH_GO_SIDECAR_PLUGINS_REQUIRED")
        val out = LinkedHashMap<String, DshGoMarketListing>()
        val keys = plugins.keys()
        while (keys.hasNext()) {
            val name = keys.next()
            val value = plugins.optJSONObject(name) ?: continue
            val version = value.optString("version").takeIf { SEMVER.matches(it) } ?: continue
            val tier = value.optString("tier").takeIf { it == "official" || it == "community" } ?: continue
            val riskJson = value.optJSONObject("risk") ?: continue
            val declaredRisk = DshGoMarketRisk.parse(riskJson.optString("level")) ?: continue
            val rawFlags = riskJson.optJSONArray("flags") ?: JSONArray()
            val flags = buildList {
                for (index in 0 until rawFlags.length()) {
                    val flag = rawFlags.optString(index)
                    if (flag.isNotBlank()) add(flag)
                }
            }
            val effectiveRisk = (listOf(declaredRisk) + flags.mapNotNull(RISK_FLAG_LEVELS::get))
                .maxByOrNull { it.rank } ?: declaredRisk
            val dshGo = value.optJSONObject("dshGo")
            val integrity = value.optString("integrity").takeIf { Regex("^sha(?:256|384|512)-[A-Za-z0-9+/]+={0,2}$").matches(it) }
            out[name] = DshGoMarketListing(
                name = name,
                version = version,
                tier = tier,
                title = parseText(value.opt("title")),
                summary = parseText(value.opt("summary")),
                screenshots = stringList(value.optJSONArray("screenshots")?.let(::listFrom))
                    .filter { it.startsWith("https://") }.take(4),
                adapted = dshGo?.optBoolean("adapted") == true,
                minApp = dshGo?.optString("minApp")?.takeIf(String::isNotBlank),
                features = stringList(dshGo?.optJSONArray("features")?.let(::listFrom)),
                risk = effectiveRisk,
                flags = flags,
                integrity = integrity,
                checkedAt = value.optString("checkedAt").takeIf(String::isNotBlank),
                blockedVersions = stringList(value.optJSONArray("blockedVersions")?.let(::listFrom)).toSet(),
            )
        }
        return out
    }

    /** Official entries win on a package-name clash, matching DSH Go's merged community view. */
    fun mergeCommunityWithOfficial(
        community: DshGoMarketCatalog,
        official: DshGoMarketCatalog,
    ): DshGoMarketCatalog {
        val listed = community.entries.map { it.name }.toSet()
        val merged = buildList {
            community.entries.forEach { entry -> add(official.byName[entry.name] ?: entry) }
            official.entries.filterTo(this) { it.name !in listed }
        }
        val categories = LinkedHashMap(community.categories) + official.categories
        val labels = LinkedHashMap(community.labels) + official.labels
        return DshGoMarketCatalog(
            sourceId = community.sourceId,
            title = community.title,
            categories = categories,
            labels = labels,
            entries = merged,
            issues = community.issues + official.issues,
        )
    }

    fun filter(
        catalog: DshGoMarketCatalog,
        filter: DshGoMarketFilter,
        limit: Int = Int.MAX_VALUE,
    ): List<DshGoMarketEntry> {
        val terms = filter.terms
        val out = ArrayList<DshGoMarketEntry>()
        for (entry in catalog.entries) {
            if (filter.scope == DshGoMarketScope.OFFICIAL && !entry.isOfficial) continue
            if (filter.scope == DshGoMarketScope.ADAPTED && !entry.isAdapted) continue
            if (filter.category != null && entry.plugin.category != filter.category) continue
            if (filter.tags.isNotEmpty() && !entry.plugin.labels.containsAll(filter.tags)) continue
            if (!filter.showWebOnly && entry.webOnly) continue
            if (terms.isNotEmpty() && !entry.matches(terms)) continue
            out += entry
            if (out.size >= limit) break
        }
        return out
    }

    private fun parsePlugin(item: JSONObject, position: Int, issues: MutableList<String>): DshGoMarketPlugin? {
        val name = item.optString("name")
        if (name.isBlank() || name.length > 214 || !PACKAGE_NAME.matches(name)) {
            issues += "plugins[$position].name: invalid npm package name"
            return null
        }
        val rawVersions = item.optJSONArray("versions") ?: JSONArray()
        val versions = ArrayList<DshGoMarketVersion>()
        val seenVersions = HashSet<String>()
        for (index in 0 until rawVersions.length()) {
            val raw = rawVersions.optJSONObject(index) ?: continue
            val version = parseVersion(raw) ?: continue
            if (seenVersions.add(version.version)) versions += version
        }
        if (versions.isEmpty()) {
            issues += "plugins[$position].versions: no valid version"
            return null
        }
        versions.sortWith { left, right -> DshGoSemver.compare(right.version, left.version) }
        val metadata = item.optJSONObject("metadata") ?: JSONObject()
        val sortKeys = metadata.optJSONObject("sortKeys")
        val stars = sortKeys?.optLong("stars", -1L)?.takeIf { it > 0 }
            ?: sortKeys?.optLong("likes", -1L)?.takeIf { it > 0 }
            ?: sortKeys?.optLong("heartCount", -1L)?.takeIf { it > 0 }
        val weeklyDownloads = sortKeys?.optLong("npm_weekly_downloads", -1L)?.takeIf { it > 0 }
            ?: sortKeys?.optLong("downloads", -1L)?.takeIf { it > 0 }
            ?: sortKeys?.optLong("downloadCount", -1L)?.takeIf { it > 0 }
        val homepage = httpsOrHttpUrl(item.optString("homepage"))
        return DshGoMarketPlugin(
            name = name,
            title = parseText(item.opt("title")),
            description = parseText(item.opt("description")),
            icon = parseIcon(item.optString("icon")),
            author = item.optString("author").takeIf(String::isNotBlank),
            homepage = homepage,
            category = metadata.optString("category").takeIf(String::isNotBlank),
            keywords = stringList(metadata.optJSONArray("keywords")?.let(::listFrom)),
            labels = stringList(metadata.optJSONArray("labels")?.let(::listFrom)),
            versions = versions,
            stars = stars,
            weeklyDownloads = weeklyDownloads,
        )
    }

    private fun parseVersion(raw: JSONObject): DshGoMarketVersion? {
        val version = raw.optString("version").takeIf { SEMVER.matches(it) } ?: return null
        val published = raw.optLong("publishTimestamp", -1L)
        if (published < 0 || published >= 100_000_000_000L) return null
        val sourceJson = raw.optJSONObject("source") ?: return null
        val source = when (sourceJson.optString("type")) {
            "npm" -> {
                val registryRaw = sourceJson.optString("registry").takeIf(String::isNotBlank)
                val registry = registryRaw?.let { httpsUrl(it) } ?: if (registryRaw == null) null else return null
                DshGoMarketSource("npm", registry = registry)
            }
            "git" -> {
                val url = httpsUrl(sourceJson.optString("url")) ?: return null
                val commit = sourceJson.optString("commit").takeIf { COMMIT.matches(it) } ?: return null
                val path = sourceJson.optString("path").takeIf(String::isNotBlank)?.takeIf(::safeRelativePath)
                if (sourceJson.has("path") && path == null) return null
                DshGoMarketSource("git", url = url, commit = commit, path = path)
            }
            else -> return null
        }
        val engines = raw.optJSONObject("engines")?.optString("dsh")?.takeIf(String::isNotBlank)
        return DshGoMarketVersion(version, published, source, engines)
    }

    private fun parseDeclarations(
        raw: JSONObject?,
        field: String,
        issues: MutableList<String>,
    ): Map<String, DshGoMarketDeclaration> {
        if (raw == null) return emptyMap()
        val out = LinkedHashMap<String, DshGoMarketDeclaration>()
        val keys = raw.keys()
        while (keys.hasNext()) {
            val id = keys.next()
            val value = raw.optJSONObject(id)
            val title = parseText(value?.opt("title"))
            if (id.isBlank() || title == null) {
                issues += "metadata.$field.$id: invalid declaration"
                continue
            }
            out[id] = DshGoMarketDeclaration(id, title)
        }
        return out
    }

    private fun parseText(value: Any?): DshGoMarketText? = when (value) {
        is String -> value.trim().takeIf(String::isNotEmpty)?.let { DshGoMarketText(mapOf("en" to it)) }
        is JSONObject -> {
            val values = LinkedHashMap<String, String>()
            val keys = value.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val text = value.optString(key).trim()
                if (key.isNotBlank() && text.isNotEmpty()) values[key] = text
            }
            values.takeIf { it.isNotEmpty() }?.let(::DshGoMarketText)
        }
        else -> null
    }

    private fun isWebOnly(
        name: String,
        categoryId: String?,
        category: DshGoMarketDeclaration?,
    ): Boolean {
        if (categoryId != null) {
            if (categoryId.lowercase() in WEB_ONLY_CATEGORY_IDS) return true
            val en = category?.title?.values?.get("en")
            if (en != null && WEB_ONLY_CATEGORY_TITLE.containsMatchIn(en)) return true
        }
        return WEB_ONLY_NAME.containsMatchIn(name)
    }

    private fun httpsOrHttpUrl(raw: String): String? {
        val url = raw.trim().takeIf(String::isNotEmpty) ?: return null
        val uri = runCatching { java.net.URI(url) }.getOrNull() ?: return null
        if (uri.host.isNullOrBlank() || uri.rawUserInfo != null) return null
        if (!uri.scheme.equals("https", true) && !uri.scheme.equals("http", true)) return null
        return url
    }

    private fun httpsUrl(raw: String): String? {
        val url = httpsOrHttpUrl(raw) ?: return null
        return url.takeIf { java.net.URI(it).scheme.equals("https", true) }
    }

    private fun parseIcon(raw: String): String? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        if (text.startsWith("data:")) {
            if (!DATA_ICON.matches(text)) return null
            val payload = text.substringAfter("base64,")
            val padding = if (payload.endsWith("==")) 2 else if (payload.endsWith("=")) 1 else 0
            return text.takeIf { payload.length / 4 * 3 - padding <= MAX_INLINE_ICON_BYTES }
        }
        return httpsUrl(text)
    }

    private fun safeRelativePath(path: String): Boolean =
        path.isNotBlank() && path.split('/').all { it.isNotEmpty() && it != "." && it != ".." && Regex("^[A-Za-z0-9._@+-]+$").matches(it) }

    private fun listFrom(array: JSONArray): List<Any?> = (0 until array.length()).map { array.opt(it) }

    private fun stringList(values: List<Any?>?): List<String> = values.orEmpty().mapNotNull { it as? String }.filter(String::isNotBlank)
}

object DshGoSemver {
    /** SemVer 2.0 precedence comparison; invalid versions compare as strings. */
    fun compare(a: String, b: String): Int {
        val ma = SEMVER.matchEntire(a)
        val mb = SEMVER.matchEntire(b)
        if (ma == null || mb == null) {
            return when {
                ma == null && mb == null -> a.compareTo(b)
                ma == null -> -1
                else -> 1
            }
        }
        for (group in 1..3) {
            val c = ma.groupValues[group].toBigInteger().compareTo(mb.groupValues[group].toBigInteger())
            if (c != 0) return c
        }
        val pa = ma.groupValues[4].takeIf(String::isNotEmpty)
        val pb = mb.groupValues[4].takeIf(String::isNotEmpty)
        if (pa == null || pb == null) {
            return when {
                pa == null && pb == null -> 0
                pa == null -> 1
                else -> -1
            }
        }
        val xa = pa.split('.')
        val xb = pb.split('.')
        for (index in 0 until minOf(xa.size, xb.size)) {
            val na = xa[index].toBigIntegerOrNull()
            val nb = xb[index].toBigIntegerOrNull()
            val c = when {
                na != null && nb != null -> na.compareTo(nb)
                na != null -> -1
                nb != null -> 1
                else -> xa[index].compareTo(xb[index])
            }
            if (c != 0) return c
        }
        return xa.size.compareTo(xb.size)
    }
}

data class DshGoCommunitySource(
    val id: String,
    val title: String,
    val urls: List<String>,
) {
    companion object {
        val DSH_MARKET_PRO = DshGoCommunitySource(
            id = "dsh-market-pro",
            title = "DSH Market Pro",
            urls = listOf(
                "https://dsh-market-pro.com/index.json",
                "https://fastly.jsdelivr.net/gh/bruc3van/awesome-dsh-plugin-pro@main/data/dsh-market-index.json",
                "https://cdn.jsdelivr.net/gh/bruc3van/awesome-dsh-plugin-pro@main/data/dsh-market-index.json",
                "https://bruc3van.com/dsh-plugins/index.json",
            ),
        )
        val DSHFIND = DshGoCommunitySource(
            id = "dshfind",
            title = "dshfind",
            urls = listOf("https://api.dshfind.com/market/dsh-index.json"),
        )
        val presets = listOf(DSH_MARKET_PRO, DSHFIND)
    }
}

class DshGoMarketClient(
    httpClient: OkHttpClient,
    private val cacheDir: File? = null,
    callTimeoutSeconds: Long = 60,
) {
    private val remote = EtapMarketplaceRemoteClient(httpClient, callTimeoutSeconds = callTimeoutSeconds)

    suspend fun loadOfficial(refresh: Boolean = false): DshGoMarketCatalog {
        val cached = readCache("official-index", "official-sidecar", refresh)
        if (cached != null) return parseOfficial(cached.first, cached.second)
        var lastFailure: Throwable? = null
        for (base in OFFICIAL_BASES) {
            try {
                val index = remote.fetchPublicBytes("${base}index.json", MAX_MARKET_BYTES).toString(Charsets.UTF_8)
                val sidecar = runCatching {
                    remote.fetchPublicBytes("${base}dsh-go.json", MAX_MARKET_BYTES).toString(Charsets.UTF_8)
                }.getOrElse { failure ->
                    if (failure is CancellationException) throw failure
                    null
                }
                val catalog = parseOfficial(index, sidecar.orEmpty())
                writeCache("official-index", index)
                if (sidecar != null) writeCache("official-sidecar", sidecar)
                return catalog
            } catch (failure: Throwable) {
                if (failure is CancellationException) throw failure
                lastFailure = failure
            }
        }
        val stale = readCache("official-index", "official-sidecar", forceRefresh = false, allowExpired = true)
        if (stale != null) return parseOfficial(stale.first, stale.second)
        throw lastFailure ?: IllegalArgumentException("DSH_GO_MARKET_UNAVAILABLE")
    }

    suspend fun loadCommunity(
        source: DshGoCommunitySource = DshGoCommunitySource.DSH_MARKET_PRO,
        refresh: Boolean = false,
    ): DshGoMarketCatalog {
        val cached = readCache("community-${source.id}", null, refresh)
        if (cached != null) return DshGoMarketParser.parseCommunity(cached.first, source.id)
        val orderedUrls = if (GitHubDownloadMirror.isEnabled()) {
            source.urls.sortedBy { if (it.contains("jsdelivr.net", ignoreCase = true)) 0 else 1 }
        } else {
            source.urls
        }
        var lastFailure: Throwable? = null
        for ((index, url) in orderedUrls.withIndex()) {
            try {
                val bytes = if (index < orderedUrls.lastIndex) {
                    // 镜像回退不能让第一个直连地址卡满 180 秒；中间候选最多等 25 秒就切换。
                    withTimeoutOrNull(25_000L) { remote.fetchPublicBytes(url, MAX_MARKET_BYTES) }
                        ?: throw EtapMarketplaceDownloadException("REGISTRY_TIMEOUT")
                } else {
                    remote.fetchPublicBytes(url, MAX_MARKET_BYTES)
                }
                val raw = bytes.toString(Charsets.UTF_8)
                val catalog = DshGoMarketParser.parseCommunity(raw, source.id)
                writeCache("community-${source.id}", raw)
                return catalog
            } catch (failure: Throwable) {
                if (failure is CancellationException) throw failure
                lastFailure = failure
            }
        }
        val stale = readCache("community-${source.id}", null, forceRefresh = false, allowExpired = true)
        if (stale != null) return DshGoMarketParser.parseCommunity(stale.first, source.id)
        throw lastFailure ?: IllegalArgumentException("DSH_GO_COMMUNITY_MARKET_UNAVAILABLE")
    }

    private fun parseOfficial(indexRaw: String, sidecarRaw: String?): DshGoMarketCatalog {
        val listings = if (sidecarRaw.isNullOrBlank()) emptyMap() else runCatching {
            DshGoMarketParser.parseSidecar(sidecarRaw)
        }.getOrElse { emptyMap() }
        return DshGoMarketParser.parseIndex(indexRaw, "official", listings)
    }

    private fun cacheFile(key: String): File? = cacheDir?.let { File(it, "dsh-go-$key.json") }
    private fun stampFile(key: String): File? = cacheDir?.let { File(it, "dsh-go-$key.stamp") }

    private fun readCache(
        indexKey: String,
        sidecarKey: String?,
        forceRefresh: Boolean,
        allowExpired: Boolean = false,
    ): Pair<String, String?>? {
        val indexFile = cacheFile(indexKey) ?: return null
        if (!indexFile.isFile) return null
        val stamp = stampFile(indexKey)?.let { file ->
            if (file.isFile) file.readText().trim().toLongOrNull() else null
        } ?: 0L
        val age = System.currentTimeMillis() - stamp
        if (!allowExpired && (forceRefresh || age > CACHE_TTL_MS)) return null
        val index = runCatching { AtomicFile(indexFile).openRead().use { it.readBytes().toString(Charsets.UTF_8) } }.getOrNull()
            ?: return null
        val sidecar = sidecarKey?.let { key ->
            cacheFile(key)?.takeIf(File::isFile)?.let { file ->
                runCatching { AtomicFile(file).openRead().use { it.readBytes().toString(Charsets.UTF_8) } }.getOrNull()
            }
        }
        return index to sidecar
    }

    private fun writeCache(key: String, value: String) {
        val dir = cacheDir ?: return
        runCatching {
            dir.mkdirs()
            val file = AtomicFile(File(dir, "dsh-go-$key.json"))
            val out = file.startWrite()
            try {
                out.write(value.toByteArray(Charsets.UTF_8))
                file.finishWrite(out)
            } catch (failure: Throwable) {
                file.failWrite(out)
                throw failure
            }
            stampFile(key)?.writeText(System.currentTimeMillis().toString())
        }
    }

    companion object {
        const val CACHE_TTL_MS = 6 * 60 * 60 * 1000L
        val OFFICIAL_BASES = listOf(
            "https://dl.chimneys.ai/market/",
            "https://go.chimneys.ai/market/",
        )
    }
}

internal data class DshGoPreparedInstall(
    val packageName: String,
    val version: String,
    val pluginId: String,
    val etapeBytes: ByteArray,
    val archiveSha256: String,
    val sourceLabel: String,
    val converted: DshPackageCompat.Conversion,
)

internal class DshGoMarketInstaller(
    httpClient: OkHttpClient,
) {
    private val remote = EtapMarketplaceRemoteClient(httpClient)

    suspend fun prepare(entry: DshGoMarketEntry, listing: DshGoMarketListing? = entry.listing): DshGoPreparedInstall {
        val version = entry.latest
        val raw = when (version.source.type) {
            "npm" -> fetchNpmTarball(entry.name, version.version, version.source.registry, listing?.integrity)
            "git" -> fetchGitHubTarball(version.source)
            else -> throw IllegalArgumentException("DSH_GO_MARKET_SOURCE_UNSUPPORTED")
        }
        val conversion = DshPackageCompat.convertIfNeeded(raw, subdirectory = version.source.path)
        require(conversion.converted) { "DSH_GO_MARKET_NOT_DSH_BUNDLE" }
        val pluginId = conversion.pluginId ?: error("DSH_GO_MARKET_PLUGIN_ID_MISSING")
        return DshGoPreparedInstall(
            packageName = entry.name,
            version = version.version,
            pluginId = pluginId,
            etapeBytes = conversion.bytes,
            archiveSha256 = sha256Hex(conversion.bytes),
            sourceLabel = version.source.label,
            converted = conversion,
        )
    }

    fun install(prepared: DshGoPreparedInstall, ownerId: String? = null): PluginManifest =
        EtaKernel.installEtapPackage(java.io.ByteArrayInputStream(prepared.etapeBytes), ownerId = ownerId)

    fun preflightUpdate(ownerId: String, prepared: DshGoPreparedInstall): EtapReplacementReview =
        EtaKernel.preflightEtapReplacement(
            ownerId,
            prepared.etapeBytes,
            EtapSourceProvenance("dsh-go-market:${prepared.packageName}@${prepared.version}"),
        )

    private suspend fun fetchNpmTarball(
        packageName: String,
        version: String,
        sourceRegistry: String?,
        officialIntegrity: String?,
    ): ByteArray {
        val registry = (sourceRegistry ?: "https://registry.npmjs.org/").trimEnd('/')
        require(registry.startsWith("https://")) { "DSH_GO_MARKET_REGISTRY_INSECURE" }
        val encoded = if (packageName.startsWith("@")) {
            "%40" + packageName.drop(1).replace("/", "%2f")
        } else packageName
        val metadataUrl = "$registry/$encoded/$version"
        val metadata = JSONObject(remote.fetchPublicBytes(metadataUrl, 2 * 1024 * 1024).toString(Charsets.UTF_8))
        require(metadata.optString("name") == packageName && metadata.optString("version") == version) {
            "DSH_GO_MARKET_NPM_VERSION_MISMATCH"
        }
        val dist = metadata.optJSONObject("dist") ?: error("DSH_GO_MARKET_NPM_DIST_MISSING")
        val tarballUrl = dist.optString("tarball")
        val tarballUri = runCatching { java.net.URI(tarballUrl) }.getOrNull()
        require(tarballUri != null && tarballUri.scheme.equals("https", true) &&
            !tarballUri.host.isNullOrBlank() && tarballUri.rawUserInfo == null) {
            "DSH_GO_MARKET_TARBALL_URL_INVALID"
        }
        val registryIntegrity = dist.optString("integrity")
        require(registryIntegrity.startsWith("sha512-")) { "DSH_GO_MARKET_NPM_INTEGRITY_MISSING" }
        if (officialIntegrity != null) {
            require(officialIntegrity == registryIntegrity) { "DSH_GO_MARKET_INTEGRITY_MISMATCH" }
        }
        val bytes = remote.fetchPublicBytes(tarballUrl, MAX_DOWNLOAD_BYTES)
        require(SRI.matches(registryIntegrity)) { "DSH_GO_MARKET_NPM_INTEGRITY_INVALID" }
        val expected = Base64.getDecoder().decode(registryIntegrity.substringAfter('-'))
        val actual = MessageDigest.getInstance("SHA-512").digest(bytes)
        require(MessageDigest.isEqual(expected, actual)) { "DSH_GO_MARKET_TARBALL_INTEGRITY_MISMATCH" }
        return bytes
    }

    private suspend fun fetchGitHubTarball(source: DshGoMarketSource): ByteArray {
        val rawUrl = source.url ?: error("DSH_GO_MARKET_GIT_URL_MISSING")
        val uri = runCatching { java.net.URI(rawUrl) }.getOrNull()
        require(uri != null && uri.scheme.equals("https", true) && uri.host.equals("github.com", true) &&
            uri.rawUserInfo == null && uri.rawFragment == null && uri.rawQuery == null) {
            "DSH_GO_MARKET_GIT_HOST_UNSUPPORTED"
        }
        val segments = uri.path.trim('/').split('/').filter(String::isNotBlank)
        require(segments.size == 2 && segments.all { Regex("^[A-Za-z0-9_.-]+$").matches(it) }) {
            "DSH_GO_MARKET_GIT_URL_INVALID"
        }
        val commit = source.commit?.takeIf { COMMIT.matches(it) } ?: error("DSH_GO_MARKET_GIT_COMMIT_INVALID")
        val tarballUrl = "https://codeload.github.com/${segments[0]}/${segments[1]}/tar.gz/$commit"
        return remote.fetchPublicBytes(tarballUrl, MAX_DOWNLOAD_BYTES)
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }

    companion object {
        const val MAX_DOWNLOAD_BYTES = 56L * 1024 * 1024
        private val SRI = Regex("^sha(?:256|384|512)-[A-Za-z0-9+/]+={0,2}$")
    }
}
