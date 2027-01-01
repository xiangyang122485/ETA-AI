package io.github.mangi.eta.agent.pet

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.URI
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

class PetMarketRepository(private val context: Context) {
    private val appContext = context.applicationContext
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(35, TimeUnit.SECONDS)
        .writeTimeout(35, TimeUnit.SECONDS)
        .build()
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val store = PetMarketStore(appContext)

    suspend fun loadCatalog(sources: List<PetMarketSource>): PetCatalogLoad = coroutineScope {
        val active = sources.filter { it.enabled }
        val results = active.map { source ->
            async(Dispatchers.IO) {
                runCatching { loadSource(source) }.fold(
                    onSuccess = { Triple(source, it, null) },
                    onFailure = { Triple(source, emptyList(), it.message ?: it.javaClass.simpleName) },
                )
            }
        }.awaitAll()
        val items = mutableListOf<PetMarketItem>()
        val errors = mutableListOf<String>()
        results.forEach { (source, list, error) ->
            if (error != null) errors += "${source.name}: $error" else items += list
        }
        PetCatalogLoad(items = items, errors = errors)
    }

    suspend fun install(item: PetMarketItem): Result<InstalledPet> = withContext(Dispatchers.IO) {
        runCatching {
            val pair = when (item.downloadMode) {
                "manifest" -> downloadCodexHubPackage(item)
                "pair" -> downloadPair(item)
                "zip" -> unzipPetBytes(downloadBytes(item.downloadUrl))
                else -> throw IOException("这个来源只支持打开原站浏览")
            }
            savePackage(
                item = item,
                petJsonBytes = pair.first,
                spriteBytes = pair.second,
                sourceName = item.sourceName,
                fallbackId = item.slug,
            )
        }
    }

    suspend fun importLocalZip(uri: Uri): Result<InstalledPet> = withContext(Dispatchers.IO) {
        runCatching {
            val bytes = appContext.contentResolver.openInputStream(uri)?.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(8192)
                var total = 0
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > MAX_ZIP_BYTES) throw IOException("ZIP 超过 32MB 限制")
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            } ?: throw IOException("无法读取所选文件")
            val pair = unzipPetBytes(bytes)
            savePackage(
                item = PetMarketItem(
                    key = "local:${System.currentTimeMillis()}",
                    sourceId = "local",
                    sourceName = "本地导入",
                    slug = "local-${System.currentTimeMillis()}",
                    name = "",
                ),
                petJsonBytes = pair.first,
                spriteBytes = pair.second,
                sourceName = "本地导入",
                fallbackId = "local-${System.currentTimeMillis()}",
            )
        }
    }

    fun addCustomSource(name: String, url: String): Result<PetMarketSource> = runCatching {
        val cleaned = url.trim()
        if (cleaned.isEmpty()) throw IOException("请输入源地址")
        if (!cleaned.startsWith("https://") && !cleaned.startsWith("http://") && !cleaned.startsWith("file://")) {
            throw IOException("源地址必须是 http(s) 或本地文件")
        }
        val sources = store.sources().toMutableList()
        val id = "custom-" + PetMarketStore.safeId(name.ifBlank { "source" }) + "-" + System.currentTimeMillis().toString().takeLast(5)
        val source = PetMarketSource(id, name.trim().ifBlank { "自定义源" }, "custom_json", cleaned, enabled = true, builtin = false)
        sources += source
        store.saveSources(sources)
        source
    }

    fun addLocalSourceFile(name: String, jsonText: String): Result<PetMarketSource> = runCatching {
        if (jsonText.isBlank()) throw IOException("文件为空")
        val parsed = json.parseToJsonElement(jsonText)
        val rootName = if (parsed is JsonObject) parsed.stringOr("name") else ""
        val sources = store.sources().toMutableList()
        val id = "custom-" + PetMarketStore.safeId(name.ifBlank { rootName.ifBlank { "local" } }) + "-" + System.currentTimeMillis().toString().takeLast(5)
        val file = store.localSourceFile(id)
        file.writeText(jsonText)
        val source = PetMarketSource(
            id = id,
            name = name.trim().ifBlank { rootName.ifBlank { "本地源" } },
            kind = "custom_json",
            url = Uri.fromFile(file).toString(),
            enabled = true,
            builtin = false,
        )
        sources += source
        store.saveSources(sources)
        source
    }

    private fun loadSource(source: PetMarketSource): List<PetMarketItem> = when (source.kind) {
        "codexhub" -> loadCodexHub(source)
        "petdex" -> loadPetdex(source)
        "openpets" -> loadOpenPets(source)
        "codexpet_top" -> loadCodexPetTop(source)
        "custom_json" -> loadCustomSource(source)
        else -> throw IOException("不支持的源类型")
    }

    private fun loadCodexHub(source: PetMarketSource): List<PetMarketItem> {
        val root = json.parseToJsonElement(fetchText(source.url + if (source.url.contains('?')) "&limit=50" else "?limit=50")).jsonObject
        val array = root["items"] as? JsonArray ?: JsonArray(emptyList())
        return array.mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val slug = obj.stringOr("slug")
            if (slug.isBlank()) return@mapNotNull null
            val description = obj.stringOr("description")
            val provenance = obj.stringOr("provenance_risk")
            val license = obj.stringOr("license")
            val name = obj.stringOr("display_name").ifBlank { slug }
            val author = obj.stringOr("author_name")
            val manifest = absolute("https://codexpethub.com", obj.stringOr("manifest_url"))
            PetMarketItem(
                key = "${source.id}:$slug",
                sourceId = source.id,
                sourceName = source.name,
                slug = slug,
                name = name,
                author = author,
                description = description,
                licenseRaw = license,
                licenseClass = PetLicensePolicy.classify(license, description, provenance).id,
                risk = PetLicensePolicy.riskFlag(license, description, provenance),
                riskNote = PetLicensePolicy.riskNote(license, description, provenance),
                pageUrl = "https://codexpethub.com/pets/$slug",
                imageUrl = absolute("https://codexpethub.com", obj.stringOr("spritesheet_url")),
                previewUrl = absolute("https://codexpethub.com", obj.stringOr("thumb_url")),
                downloadMode = if (manifest.isNotBlank()) "manifest" else "none",
                downloadUrl = manifest,
            )
        }
    }

    private fun loadPetdex(source: PetMarketSource): List<PetMarketItem> {
        val root = json.parseToJsonElement(fetchText(source.url)).jsonObject
        val array = root["pets"] as? JsonArray ?: JsonArray(emptyList())
        return array.mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val slug = obj.stringOr("slug")
            if (slug.isBlank()) return@mapNotNull null
            val name = obj.stringOr("displayName").ifBlank { slug }
            val author = obj.stringOr("submittedBy")
            val description = obj.stringOr("description")
            val sprite = absolute("https://petdex.dev", obj.stringOr("spritesheetUrl"))
            val petJson = absolute("https://petdex.dev", obj.stringOr("petJsonUrl"))
            val zip = absolute("https://petdex.dev", obj.stringOr("zipUrl"))
            val license = obj.stringOr("license").ifBlank { obj.stringOr("licenseName") }
            val provenance = obj.stringOr("provenanceRisk").ifBlank { obj.stringOr("provenance_risk") }
            val risk = PetLicensePolicy.riskFlag(license, description, provenance)
            PetMarketItem(
                key = "${source.id}:$slug",
                sourceId = source.id,
                sourceName = source.name,
                slug = slug,
                name = name,
                author = author,
                description = description,
                licenseRaw = license,
                licenseClass = PetLicensePolicy.classify(license, description, provenance).id,
                risk = risk,
                riskNote = PetLicensePolicy.riskNote(license, description, provenance),
                pageUrl = "https://petdex.dev/pets/$slug",
                // Petdex 清单不提供独立缩略图，不要把整张 1536×1872 精灵图当卡片预览下载。
                imageUrl = "",
                downloadMode = if (petJson.isNotBlank() && sprite.isNotBlank()) "pair" else if (zip.isNotBlank()) "zip" else "none",
                downloadUrl = zip,
                petJsonUrl = petJson,
                spriteUrl = sprite,
            )
        }
    }

    private fun loadOpenPets(source: PetMarketSource): List<PetMarketItem> {
        val root = json.parseToJsonElement(fetchText(source.url + if (source.url.contains('?')) "&limit=80" else "?limit=80")).jsonObject
        val array = root["pets"] as? JsonArray ?: JsonArray(emptyList())
        return array.mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val slug = obj.stringOr("id")
            if (slug.isBlank()) return@mapNotNull null
            val name = obj.stringOr("displayName").ifBlank { slug }
            val description = obj.stringOr("description")
            val license = obj.stringOr("license")
            val risk = PetLicensePolicy.riskFlag(license, description, "")
            PetMarketItem(
                key = "${source.id}:$slug",
                sourceId = source.id,
                sourceName = source.name,
                slug = slug,
                name = name,
                author = obj.stringOr("ownerName"),
                description = description,
                licenseRaw = license,
                licenseClass = PetLicensePolicy.classify(license, description, "").id,
                risk = risk,
                riskNote = PetLicensePolicy.riskNote(license, description, ""),
                pageUrl = "https://openpets.sh/pets/$slug",
                imageUrl = absolute("https://openpets.sh", obj.stringOr("spritesheetUrl")),
                previewUrl = absolute("https://openpets.sh", obj.stringOr("previewUrl")),
                // OpenPets download endpoints require a one-time ticket issued by its own app.
                downloadMode = "none",
            )
        }
    }

    private fun loadCodexPetTop(source: PetMarketSource): List<PetMarketItem> {
        val parsed = json.parseToJsonElement(fetchText(source.url))
        val array = parsed as? JsonArray ?: JsonArray(emptyList())
        return array.mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val slug = obj.stringOr("slug")
            if (slug.isBlank()) return@mapNotNull null
            val description = obj.stringOr("description")
            val license = obj.stringOr("license")
            val sourceType = obj.stringOr("sourceType")
            val risk = sourceType.equals("fan-art", ignoreCase = true) ||
                PetLicensePolicy.riskFlag(license, description, "")
            val rawBase = "https://raw.githubusercontent.com/legeling/awesome-codex-pet/main/pets/$slug"
            PetMarketItem(
                key = "${source.id}:$slug",
                sourceId = source.id,
                sourceName = source.name,
                slug = slug,
                name = obj.stringOr("displayName").ifBlank { obj.stringOr("name").ifBlank { slug } },
                author = obj.stringOr("author"),
                description = description,
                licenseRaw = license,
                licenseClass = PetLicensePolicy.classify(license, description, "").id,
                risk = risk,
                riskNote = if (risk) "同人/IP" else "",
                pageUrl = "https://codexpet.top/pets/$slug",
                imageUrl = absolute("https://codexpet.top", obj.stringOr("previewImage")),
                previewUrl = absolute("https://codexpet.top", obj.stringOr("previewImage")),
                downloadMode = "pair",
                petJsonUrl = "$rawBase/pet.json",
                spriteUrl = "$rawBase/spritesheet.webp",
            )
        }
    }

    private fun loadCustomSource(source: PetMarketSource): List<PetMarketItem> {
        val text = if (source.url.startsWith("file://")) {
            File(URI(source.url)).readText()
        } else {
            fetchText(source.url)
        }
        val parsed = json.parseToJsonElement(text)
        val rootName: String
        val array: JsonArray
        if (parsed is JsonObject) {
            rootName = parsed.stringOr("name").ifBlank { source.name }
            val rawItems = parsed["items"] ?: parsed["pets"]
            array = rawItems as? JsonArray ?: JsonArray(emptyList())
        } else {
            rootName = source.name
            array = parsed as? JsonArray ?: JsonArray(emptyList())
        }
        return array.mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val slug = obj.stringOr("slug").ifBlank { obj.stringOr("id") }
            if (slug.isBlank()) return@mapNotNull null
            val description = obj.stringOr("description")
            val license = obj.stringOr("license")
            val provenance = obj.stringOr("provenanceRisk").ifBlank { obj.stringOr("provenance_risk") }
            val zip = obj.stringOr("zipUrl")
            val petJson = obj.stringOr("petJsonUrl")
            val sprite = obj.stringOr("spritesheetUrl")
            val downloadMode = when {
                zip.isNotBlank() -> "zip"
                petJson.isNotBlank() && sprite.isNotBlank() -> "pair"
                else -> "none"
            }
            PetMarketItem(
                key = "${source.id}:$slug",
                sourceId = source.id,
                sourceName = rootName,
                slug = slug,
                name = obj.stringOr("name").ifBlank { obj.stringOr("displayName").ifBlank { slug } },
                author = obj.stringOr("author"),
                description = description,
                licenseRaw = license,
                licenseClass = PetLicensePolicy.classify(license, description, provenance).id,
                risk = PetLicensePolicy.riskFlag(license, description, provenance),
                riskNote = PetLicensePolicy.riskNote(license, description, provenance),
                pageUrl = obj.stringOr("pageUrl"),
                imageUrl = obj.stringOr("imageUrl"),
                previewUrl = obj.stringOr("previewUrl").ifBlank { obj.stringOr("imageUrl") },
                downloadMode = downloadMode,
                downloadUrl = zip,
                petJsonUrl = petJson,
                spriteUrl = sprite,
            )
        }
    }

    private fun downloadCodexHubPackage(item: PetMarketItem): Pair<ByteArray, ByteArray> {
        val manifest = json.parseToJsonElement(fetchText(item.downloadUrl)).jsonObject
        val files = manifest["files"] as? JsonArray ?: throw IOException("安装清单缺少文件")
        val petEntry = files.mapNotNull { it as? JsonObject }.firstOrNull { it.stringOr("role") == "pet_json" }
            ?: throw IOException("安装清单缺少 pet.json")
        val spriteEntry = files.mapNotNull { it as? JsonObject }.firstOrNull { it.stringOr("role") == "spritesheet" }
            ?: throw IOException("安装清单缺少 spritesheet.webp")
        val petBytes = downloadBytes(absolute("https://codexpethub.com", petEntry.stringOr("url")))
        verifySha256(petBytes, petEntry.stringOr("sha256"))
        val spriteBytes = downloadBytes(absolute("https://codexpethub.com", spriteEntry.stringOr("url")))
        verifySha256(spriteBytes, spriteEntry.stringOr("sha256"))
        return petBytes to spriteBytes
    }

    private fun downloadPair(item: PetMarketItem): Pair<ByteArray, ByteArray> {
        val headers = if (item.pageUrl.contains("petdex.dev")) {
            mapOf("Referer" to "https://petdex.dev/", "User-Agent" to "Mozilla/5.0")
        } else emptyMap()
        val petBytes = downloadBytes(item.petJsonUrl, headers)
        val spriteBytes = downloadBytes(item.spriteUrl, headers)
        return petBytes to spriteBytes
    }

    private fun unzipPetBytes(bytes: ByteArray): Pair<ByteArray, ByteArray> {
        var petBytes: ByteArray? = null
        var spriteBytes: ByteArray? = null
        ZipInputStream(bytes.inputStream()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (entry.isDirectory) continue
                val name = entry.name.replace('\\', '/').substringAfterLast('/')
                when (name.lowercase()) {
                    "pet.json" -> petBytes = readLimited(zip, MAX_META_BYTES)
                    "spritesheet.webp", "spritesheet.png" -> spriteBytes = readLimited(zip, MAX_SPRITE_BYTES)
                }
                if (petBytes != null && spriteBytes != null) break
            }
        }
        return (petBytes ?: throw IOException("ZIP 里没有 pet.json")) to
            (spriteBytes ?: throw IOException("ZIP 里没有 spritesheet.webp"))
    }

    private fun savePackage(
        item: PetMarketItem,
        petJsonBytes: ByteArray,
        spriteBytes: ByteArray,
        sourceName: String,
        fallbackId: String,
    ): InstalledPet {
        if (petJsonBytes.size > MAX_META_BYTES) throw IOException("pet.json 超过 1MB")
        if (spriteBytes.size > MAX_SPRITE_BYTES) throw IOException("精灵图超过 12MB")

        val meta = runCatching { json.parseToJsonElement(petJsonBytes.toString(Charsets.UTF_8)).jsonObject }
            .getOrElse { throw IOException("pet.json 不是合法 JSON") }
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(spriteBytes, 0, spriteBytes.size, opts)
        if (opts.outWidth <= 0 || opts.outHeight <= 0) throw IOException("精灵图无法解码")
        // Codex Pet 固定 8x9 图集；单元格为纵向矩形（标准 192x208），拒不合理的图片以免显示错乱或超大位图。
        if (opts.outWidth < 8 || opts.outHeight < 9) throw IOException("精灵图尺寸过小，需要 8×9 图集")
        if (opts.outWidth % 8 != 0 || opts.outHeight % 9 != 0) throw IOException("精灵图尺寸需为 8×9 网格")
        val cellW = opts.outWidth / 8
        val cellH = opts.outHeight / 9
        if (cellW < 32 || cellH < 32) throw IOException("精灵图单元格过小")
        val cellRatio = cellW.toDouble() / cellH.toDouble()
        if (cellRatio < 0.75 || cellRatio > 1.15) throw IOException("精灵图单元格比例不符合 Codex Pet 规范")

        val name = item.name.ifBlank { meta.stringOr("displayName").ifBlank { meta.stringOr("name") } }
        val author = item.author.ifBlank { meta.stringOr("author") }
        val description = item.description.ifBlank { meta.stringOr("description") }
        val license = item.licenseRaw.ifBlank { meta.stringOr("license") }
        val licenseClass = if (item.licenseRaw.isNotBlank()) {
            PetLicenseClass.fromId(item.licenseClass)
        } else {
            PetLicensePolicy.classify(license, description, item.riskNote)
        }
        val rawId = fallbackId.ifBlank {
            meta.stringOr("id").ifBlank { meta.stringOr("displayName").ifBlank { meta.stringOr("name") } }
        }.ifBlank { "local-${System.currentTimeMillis()}" }
        val id = PetMarketStore.safeId(rawId) + "-" + sha256(rawId).take(6)
        val dir = store.petDir(id)
        dir.mkdirs()
        val petFile = File(dir, "pet.json")
        val spriteFile = File(dir, "spritesheet.webp")
        petFile.writeBytes(petJsonBytes)
        spriteFile.writeBytes(spriteBytes)

        val pet = InstalledPet(
            id = id,
            name = name,
            author = author,
            description = description,
            licenseRaw = license,
            licenseClass = licenseClass.id,
            sourceName = sourceName,
            risk = item.risk,
            dir = dir.absolutePath,
        )
        store.upsertPet(pet)
        return pet
    }

    private fun fetchText(url: String): String {
        val bytes = downloadBytes(url)
        return bytes.toString(Charsets.UTF_8)
    }

    private fun downloadBytes(url: String, headers: Map<String, String> = emptyMap()): ByteArray {
        val builder = Request.Builder().url(url).header("User-Agent", "EtaPetMarket/1.0")
        headers.forEach { (k, v) -> builder.header(k, v) }
        client.newCall(builder.build()).execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            if (response.body.contentLength() > MAX_SPRITE_BYTES) throw IOException("文件过大")
            val out = ByteArrayOutputStream()
            val buf = ByteArray(16384)
            var total = 0
            response.body.byteStream().use { input ->
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > MAX_SPRITE_BYTES) throw IOException("文件过大")
                    out.write(buf, 0, n)
                }
            }
            if (total == 0) throw IOException("空响应")
            return out.toByteArray()
        }
    }

    private fun readLimited(input: ZipInputStream, limit: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > limit) throw IOException("压缩包内文件过大")
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun verifySha256(bytes: ByteArray, expected: String) {
        if (expected.isBlank()) return
        val actual = sha256(bytes)
        if (!actual.equals(expected, ignoreCase = true)) throw IOException("SHA-256 校验失败")
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun sha256(text: String): String = sha256(text.toByteArray(Charsets.UTF_8))

    private fun absolute(base: String, path: String): String {
        val p = path.trim()
        if (p.isBlank()) return ""
        if (p.startsWith("http://") || p.startsWith("https://")) return p
        return runCatching { URI(base).resolve(p).toString() }.getOrDefault(p)
    }

    private fun JsonObject.stringOr(key: String, default: String = ""): String {
        val value = this[key] ?: return default
        if (value is JsonPrimitive) {
            if (value.isString) return value.content
            return value.contentOrNull ?: default
        }
        return default
    }

    companion object {
        private const val MAX_META_BYTES = 1024 * 1024
        private const val MAX_SPRITE_BYTES = 12 * 1024 * 1024
        private const val MAX_ZIP_BYTES = 32 * 1024 * 1024
    }
}
