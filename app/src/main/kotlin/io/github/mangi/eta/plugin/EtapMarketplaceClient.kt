package io.github.mangi.eta.plugin

import java.io.ByteArrayOutputStream
import android.content.Context
import android.util.AtomicFile
import android.util.Base64 as AndroidBase64
import java.io.File
import java.io.IOException
import java.io.ByteArrayInputStream
import java.util.zip.GZIPInputStream
import java.util.zip.ZipFile
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import okhttp3.Call
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import io.github.mangi.eta.agent.model.provider.ProviderHttpsBroker
import kotlinx.coroutines.CancellationException
import org.json.JSONObject
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Trust metadata is separate from catalog provenance and can be rotated or revoked by the host. */
data class EtapPublisherTrustKey(
    val keyId: String,
    val publisher: String,
    val publicKeyBase64: String,
    val revoked: Boolean = false,
)

interface EtapPublisherTrustStore {
    fun find(keyId: String): EtapPublisherTrustKey?
    fun all(): List<EtapPublisherTrustKey>
    fun put(key: EtapPublisherTrustKey)
    fun revoke(keyId: String)
}

class EtapPublisherSignatureVerifier(
    private val trustStore: EtapPublisherTrustStore,
) {
    fun verify(catalog: EtapRegistryCatalog, candidate: EtapRegistryCandidate): Boolean {
        val proof = candidate.publisherProof ?: return false
        val key = trustStore.find(proof.keyId) ?: return false
        if (key.revoked || key.publisher != candidate.source.publisher) return false
        return runCatching {
            val publicKey = KeyFactory.getInstance("Ed25519").generatePublic(
                X509EncodedKeySpec(Base64.getDecoder().decode(key.publicKeyBase64)),
            )
            Signature.getInstance("Ed25519").run {
                initVerify(publicKey)
                update(candidate.signedPayload(catalog))
                verify(Base64.getDecoder().decode(proof.signatureBase64))
            }
        }.getOrDefault(false)
    }
}

class PersistentEtapPublisherTrustStore(context: Context) : EtapPublisherTrustStore {
    private val preferences = context.applicationContext.getSharedPreferences("eta_etap_publisher_trust", Context.MODE_PRIVATE)

    @Synchronized
    override fun find(keyId: String): EtapPublisherTrustKey? {
        val encoded = preferences.getString(keyId, null) ?: return null
        val parts = runCatching {
            JSONObject(String(AndroidBase64.decode(encoded, AndroidBase64.NO_WRAP), Charsets.UTF_8))
        }.getOrNull() ?: return null
        return EtapPublisherTrustKey(
            keyId = keyId,
            publisher = parts.optString("publisher"),
            publicKeyBase64 = parts.optString("publicKeyBase64"),
            revoked = parts.optBoolean("revoked", false),
        ).takeIf { it.publisher.isNotBlank() && it.publicKeyBase64.isNotBlank() }
    }

    @Synchronized
    override fun all(): List<EtapPublisherTrustKey> = preferences.all.keys.mapNotNull(::find)

    @Synchronized
    override fun put(key: EtapPublisherTrustKey) {
        require(key.keyId.isNotBlank() && key.publisher.isNotBlank() && key.publicKeyBase64.isNotBlank())
        val encoded = JSONObject()
            .put("publisher", key.publisher)
            .put("publicKeyBase64", key.publicKeyBase64)
            .put("revoked", key.revoked)
            .toString()
            .toByteArray(Charsets.UTF_8)
            .let { AndroidBase64.encodeToString(it, AndroidBase64.NO_WRAP) }
        check(preferences.edit().putString(key.keyId, encoded).commit()) { "ETAP_PUBLISHER_KEY_SAVE_FAILED" }
    }

    @Synchronized
    override fun revoke(keyId: String) {
        val key = requireNotNull(find(keyId)) { "ETAP_PUBLISHER_KEY_UNKNOWN" }
        put(key.copy(revoked = true))
    }
}

class InMemoryEtapPublisherTrustStore(
    keys: Collection<EtapPublisherTrustKey> = emptyList(),
) : EtapPublisherTrustStore {
    private val keysById = keys.associateBy(EtapPublisherTrustKey::keyId).toMutableMap()

    override fun find(keyId: String): EtapPublisherTrustKey? = keysById[keyId]

    override fun all(): List<EtapPublisherTrustKey> = keysById.values.toList()

    override fun put(key: EtapPublisherTrustKey) {
        require(key.keyId.isNotBlank() && key.publisher.isNotBlank())
        keysById[key.keyId] = key
    }

    override fun revoke(keyId: String) {
        val key = requireNotNull(keysById[keyId])
        keysById[keyId] = key.copy(revoked = true)
    }
}

class EtapMarketplaceDownloadException(message: String) : IllegalArgumentException(message)

private class PublicOnlyDns(private val delegate: Dns) : Dns {
    override fun lookup(hostname: String): List<InetAddress> =
        ProviderHttpsBroker.resolvePublicAddresses(hostname, delegate)
}

data class EtapRegistryCatalogDocument(
    val raw: String,
    val catalog: EtapRegistryCatalog,
)

class EtapRegistryCatalogCache(private val directory: File) {
    fun read(sourceUrl: String): EtapRegistryCatalog? = runCatching {
        val baseFile = fileFor(sourceUrl)
        if (baseFile.length() !in 1..EtapRegistryCatalogParser.MAX_INPUT_BYTES.toLong()) return null
        val raw = AtomicFile(baseFile).openRead().use { it.readBytes().toString(Charsets.UTF_8) }
        EtapRegistryCatalogParser.parse(raw)
    }.getOrNull()

    fun write(sourceUrl: String, document: EtapRegistryCatalogDocument) {
        val file = AtomicFile(fileFor(sourceUrl))
        val output = file.startWrite()
        try {
            output.write(document.raw.toByteArray(Charsets.UTF_8))
            file.finishWrite(output)
        } catch (failure: Throwable) {
            file.failWrite(output)
            throw failure
        }
    }

    private fun fileFor(sourceUrl: String): File {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(sourceUrl.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        return File(directory, "registry-$digest.json").also { it.parentFile?.mkdirs() }
    }
}

/** HTTPS-only, bounded network access for registry catalogs and archives. */
class EtapMarketplaceRemoteClient(
    private val httpClient: OkHttpClient,
    private val maxCatalogBytes: Long = EtapRegistryCatalogParser.MAX_INPUT_BYTES.toLong(),
    private val maxArchiveBytes: Long = EtapPackageLoader.MAX_ARCHIVE_BYTES,
    callTimeoutSeconds: Long = 60,
) {
    private val safeClient = httpClient.newBuilder()
        .followRedirects(true)
        .followSslRedirects(false)
        .callTimeout(callTimeoutSeconds, TimeUnit.SECONDS)
        .dns(PublicOnlyDns(httpClient.dns))
        .build()

    suspend fun fetchCatalog(source: EtapRegistrySource, reference: String = source.reference): EtapRegistryCatalog =
        fetchCatalogDocument(source, reference).catalog

    suspend fun fetchCatalogDocument(
        source: EtapRegistrySource,
        reference: String = source.reference,
    ): EtapRegistryCatalogDocument {
        val transport = source.copy(reference = reference)
        requireRemote(transport)
        val raw = fetchBytes(transport.reference, maxCatalogBytes).toString(Charsets.UTF_8)
        return EtapRegistryCatalogDocument(raw, EtapRegistryCatalogParser.parse(raw))
    }

    /** Bounded HTTPS fetch with public-only DNS, shared by the DSH Go market client. */
    suspend fun fetchPublicBytes(
        url: String,
        maxBytes: Long,
        accept: String = "application/json, application/octet-stream",
    ): ByteArray {
        val uri = runCatching { java.net.URI(url) }.getOrNull()
        require(uri != null && uri.scheme.equals("https", true) && uri.host != null &&
            uri.rawUserInfo == null && uri.rawFragment == null) { "REGISTRY_REMOTE_SOURCE_INVALID" }
        if (!GitHubDownloadMirror.isGitHubDownloadUrl(url)) return fetchSinglePublicBytes(url, maxBytes, accept)
        var lastFailure: Throwable? = null
        for (candidate in GitHubDownloadMirror.urlCandidates(url)) {
            try {
                return fetchSinglePublicBytes(candidate, maxBytes, accept)
            } catch (failure: Throwable) {
                if (failure is CancellationException) throw failure
                lastFailure = failure
            }
        }
        throw lastFailure ?: EtapMarketplaceDownloadException("REGISTRY_NETWORK_FAILED")
    }

    private suspend fun fetchSinglePublicBytes(
        url: String,
        maxBytes: Long,
        accept: String = "application/json, application/octet-stream",
    ): ByteArray {
        val request = Request.Builder().url(url).get().header("Accept", accept).build()
        return suspendCancellableCoroutine { continuation ->
            val call = safeClient.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, failure: IOException) {
                    if (continuation.isActive) {
                        continuation.resumeWithException(
                            EtapMarketplaceDownloadException("REGISTRY_NETWORK_FAILED:${failure.javaClass.simpleName}"),
                        )
                    }
                }
                override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                    try {
                        response.use {
                            if (!it.isSuccessful) throw EtapMarketplaceDownloadException("REGISTRY_HTTP_${it.code}")
                            val body = it.body
                            if (body.contentLength() > maxBytes) throw EtapMarketplaceDownloadException("REGISTRY_RESPONSE_TOO_LARGE")
                            val initialSize = minOf(body.contentLength().coerceAtLeast(0), maxBytes).toInt()
                            val output = ByteArrayOutputStream(initialSize)
                            body.byteStream().use { input ->
                                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                                var total = 0L
                                while (true) {
                                    if (!continuation.isActive) throw CancellationException("REGISTRY_REQUEST_CANCELLED")
                                    val count = input.read(buffer)
                                    if (count < 0) break
                                    total += count
                                    if (total > maxBytes) throw EtapMarketplaceDownloadException("REGISTRY_RESPONSE_TOO_LARGE")
                                    output.write(buffer, 0, count)
                                }
                            }
                            if (continuation.isActive) continuation.resume(output.toByteArray())
                        }
                    } catch (failure: Throwable) {
                        if (continuation.isActive) continuation.resumeWithException(failure)
                    }
                }
            })
        }
    }

    suspend fun fetchArchive(candidate: EtapRegistryCandidate): ByteArray {
        val source = candidate.effectiveArchiveSource
        val archive = when (source.kind) {
            "remote" -> fetchRemoteEtapArchive(source.reference, expectedDigest = candidate.archiveDigest)
            "npm" -> fetchNpmArchive(EtapNpmPackageReference.parse(source.reference))
            else -> throw EtapMarketplaceDownloadException("REGISTRY_ARCHIVE_SOURCE_INVALID")
        }
        val digest = sha256(archive)
        if (digest != candidate.archiveDigest) {
            throw EtapMarketplaceDownloadException("REGISTRY_ARCHIVE_DIGEST_MISMATCH")
        }
        return archive
    }

    suspend fun fetchRemoteEtapArchive(reference: String, expectedDigest: String? = null): ByteArray {
        val source = EtapRegistrySource("remote", reference, "direct-source")
        requireRemote(source)
        if (expectedDigest.isNullOrBlank()) {
            return normalizeArchive(fetchBytes(reference, maxArchiveBytes))
        }
        // 摘要针对目录声明的最终 .etap 归档。先按摘要挑选原始下载内容，镜像返回 HTML 或缓存旧包时
        // 继续尝试下一个镜像，避免把错误页面送进容器解包而误报 ETAP_CONTAINER_ENTRY_REQUIRED。
        val candidates = if (GitHubDownloadMirror.isEnabled()) {
            GitHubDownloadMirror.urlCandidates(reference)
        } else {
            listOf(reference)
        }
        var lastFailure: Throwable? = null
        for (url in candidates) {
            try {
                val raw = fetchSingleBytes(url, maxArchiveBytes)
                if (sha256(raw) != expectedDigest) {
                    lastFailure = EtapMarketplaceDownloadException("REGISTRY_ARCHIVE_DIGEST_MISMATCH")
                    continue
                }
                return raw
            } catch (failure: Throwable) {
                if (failure is CancellationException) throw failure
                lastFailure = failure
            }
        }
        throw lastFailure ?: EtapMarketplaceDownloadException("REGISTRY_ARCHIVE_DIGEST_MISMATCH")
    }

    suspend fun fetchNpmEtapArchive(reference: String): ByteArray =
        fetchNpmArchive(EtapNpmPackageReference.parse(reference))

    suspend fun resolveAndFetchPluginArchive(reference: String): ByteArray {
        val raw = reference.trim()
        val normalized = when {
            raw.startsWith("github:") -> "https://github.com/" + raw.removePrefix("github:").trim('/')
            Regex("^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$").matches(raw) -> "https://github.com/$raw"
            else -> raw
        }
        val archive = when {
            normalized.startsWith("npm+https://") -> fetchNpmEtapArchive(normalized)
            normalized.startsWith("npm:") -> fetchNpmPackageArchive(normalized.removePrefix("npm:"))
            normalized.startsWith("@") && normalized.count { it == '/' } == 1 -> fetchNpmPackageArchive(normalized)
            isGitHubRepositoryReference(normalized) -> fetchGitHubReleaseArchive(normalized)
            else -> fetchRemoteEtapArchive(normalized)
        }
        val converted = DshPackageCompat.convertIfNeeded(archive)
        return if (converted.converted) converted.bytes else archive
    }

    private suspend fun fetchGitHubReleaseArchive(reference: String): ByteArray {
        val uri = java.net.URI(reference)
        val segments = uri.path.trim('/').split('/')
        require(uri.scheme.equals("https", true) && uri.host.equals("github.com", true) &&
            uri.rawUserInfo == null && uri.rawFragment == null && uri.rawQuery == null &&
            (uri.port == -1 || uri.port == 443) && segments.size == 2 &&
            segments.all { it.matches(Regex("[A-Za-z0-9_.-]+")) }) {
            "ETAP_GITHUB_REPOSITORY_REFERENCE_INVALID"
        }
        val api = "https://api.github.com/repos/${segments[0]}/${segments[1]}/releases/latest"
        val release = runCatching {
            JSONObject(fetchBytes(api, 1024 * 1024L).toString(Charsets.UTF_8))
        }.getOrNull()
        val assets = release?.optJSONArray("assets")
        val links = assets?.let { array ->
            (0 until array.length()).mapNotNull { array.optJSONObject(it)?.optString("browser_download_url") }
                .filter { it.endsWith(".etap", ignoreCase = true) }
        }.orEmpty()
        if (links.size == 1) return fetchRemoteEtapArchive(links.single())
        require(links.size <= 1) { "ETAP_GITHUB_RELEASE_REQUIRES_SINGLE_ETAP_ASSET" }
        // 没有 .etap Release 时按 DeepSeek Harness 仓库兼容：下载默认分支源码包，由 DshPackageCompat 转换。
        val repoInfo = runCatching {
            JSONObject(fetchBytes("https://api.github.com/repos/${segments[0]}/${segments[1]}", 1024 * 1024L).toString(Charsets.UTF_8))
        }.getOrNull()
        val branch = repoInfo?.optString("default_branch")
            ?.takeIf { it.isNotBlank() && it.matches(Regex("[A-Za-z0-9._/-]+")) }
            ?: "main"
        return fetchBytes(
            "https://codeload.github.com/${segments[0]}/${segments[1]}/tar.gz/$branch",
            DshGoMarketInstaller.MAX_DOWNLOAD_BYTES,
        )
    }

    private suspend fun fetchNpmPackageArchive(input: String): ByteArray {
        val match = Regex("^(@[A-Za-z0-9._-]+/[A-Za-z0-9._~-]+|[A-Za-z0-9._~-]+)(?:@([0-9]+\\.[0-9]+\\.[0-9]+(?:[-+][0-9A-Za-z.-]+)?))?$")
            .matchEntire(input) ?: error("ETAP_NPM_PACKAGE_REFERENCE_INVALID")
        val packageName = match.groupValues[1]
        val versionHint = match.groupValues[2].takeIf(String::isNotEmpty)
        val encoded = if (packageName.startsWith("@")) "%40" + packageName.drop(1).replace("/", "%2f") else packageName
        val metadata = fetchNpmMetadata(encoded)
        require(metadata.optString("name") == packageName) { "ETAP_NPM_PACKAGE_MISMATCH" }
        val version = versionHint ?: metadata.optJSONObject("dist-tags")?.optString("latest")?.takeIf(String::isNotBlank)
            ?: error("ETAP_NPM_LATEST_VERSION_MISSING")
        val entry = metadata.optJSONObject("versions")?.optJSONObject(version) ?: error("ETAP_NPM_VERSION_NOT_FOUND")
        val dist = entry.optJSONObject("dist") ?: error("ETAP_NPM_DIST_MISSING")
        val tarballUrl = dist.optString("tarball").takeIf(String::isNotBlank) ?: error("ETAP_NPM_TARBALL_MISSING")
        val integrity = dist.optString("integrity").takeIf(String::isNotBlank) ?: error("ETAP_NPM_INTEGRITY_MISSING")
        val tarball = fetchNpmTarball(tarballUrl, integrity)
        return extractUniqueEtapFromTarGzip(tarball) ?: tarball
    }

    private fun npmMirrorRegistry(registry: String): String = registry
        .replace("https://registry.npmjs.org", "https://registry.npmmirror.com")
        .replace("http://registry.npmjs.org", "https://registry.npmmirror.com")

    private suspend fun fetchNpmMetadata(encodedPackage: String): JSONObject {
        val official = "https://registry.npmjs.org/$encodedPackage"
        val mirror = "https://registry.npmmirror.com/$encodedPackage"
        // 国内环境优先走 npmmirror 中国镜像，失败再回退 npm 官方源。
        val candidates = listOf(mirror, official)
        var lastFailure: Throwable? = null
        for (url in candidates) {
            try {
                return JSONObject(fetchBytes(url, 4 * 1024 * 1024L).toString(Charsets.UTF_8))
            } catch (failure: Throwable) {
                if (failure is CancellationException) throw failure
                lastFailure = failure
            }
        }
        throw lastFailure ?: EtapMarketplaceDownloadException("ETAP_NPM_REGISTRY_UNAVAILABLE")
    }

    private suspend fun fetchNpmTarball(
        tarballUrl: String,
        integrity: String,
        maxBytes: Long = DshGoMarketInstaller.MAX_DOWNLOAD_BYTES,
    ): ByteArray {
        val mirrored = tarballUrl
            .replace("https://registry.npmjs.org/", "https://registry.npmmirror.com/")
            .replace("http://registry.npmjs.org/", "https://registry.npmmirror.com/")
        val official = tarballUrl.replace("https://registry.npmmirror.com/", "https://registry.npmjs.org/")
        // 国内环境优先走 npmmirror 中国镜像，失败再回退 npm 官方 tarball 地址。
        val candidates = listOf(mirrored, official, tarballUrl).distinct()
        var lastFailure: Throwable? = null
        for (url in candidates) {
            try {
                val bytes = fetchBytes(url, maxBytes)
                requireNpmIntegrity(bytes, integrity)
                return bytes
            } catch (failure: Throwable) {
                if (failure is CancellationException) throw failure
                lastFailure = failure
            }
        }
        throw lastFailure ?: EtapMarketplaceDownloadException("ETAP_NPM_TARBALL_DOWNLOAD_FAILED")
    }

    private fun extractUniqueEtapFromTarGzip(bytes: ByteArray): ByteArray? {
        val matches = mutableListOf<ByteArray>()
        GZIPInputStream(ByteArrayInputStream(bytes)).use { input ->
            val header = ByteArray(512)
            while (true) {
                readFullyOrEnd(input, header) ?: break
                if (header.all { it == 0.toByte() }) break
                val name = header.copyOfRange(0, 100).toString(Charsets.UTF_8).trimEnd('\u0000')
                val size = parseTarSize(header, 124)
                val type = header[156].toInt().toChar()
                val metadataHeader = type == 'x' || type == 'g' || type == 'L' || type == 'K'
                require(metadataHeader || type == '\u0000' || type == '0' || type == '5') { "ETAP_NPM_ENTRY_INVALID" }
                require(size in 0..(DshGoMarketInstaller.MAX_DOWNLOAD_BYTES)) { "ETAP_NPM_TARBALL_TOO_LARGE" }
                require(type != '5' || size == 0L) { "ETAP_NPM_ENTRY_INVALID" }
                val isEntry = type == '\u0000' || type == '0'
                val file = isEntry && (name == "package/eta.etap" || name == "eta.etap")
                if (file) matches += readExact(input, size.toInt()) else skipExact(input, size)
                skipExact(input, (512 - (size % 512)) % 512)
            }
        }
        require(matches.size <= 1) { "ETAP_NPM_ENTRY_AMBIGUOUS" }
        return matches.singleOrNull()
    }

    internal fun isGitHubRepositoryReference(reference: String): Boolean = runCatching {
        val uri = java.net.URI(reference)
        uri.scheme.equals("https", true) && uri.host.equals("github.com", true) &&
            uri.rawUserInfo == null && uri.rawFragment == null && uri.rawQuery == null &&
            (uri.port == -1 || uri.port == 443) && uri.path.trim('/').split('/').size == 2
    }.getOrDefault(false)

    private suspend fun fetchNpmArchive(reference: EtapNpmPackageReference): ByteArray {
        val packagePath = reference.packageName.replace("/", "%2f")
        val metadataRegistries = listOf(
            npmMirrorRegistry(reference.registry),
            "https://registry.npmjs.org",
            reference.registry,
        ).distinct()
        var fetchedMetadata: JSONObject? = null
        var lastFailure: Throwable? = null
        for (registry in metadataRegistries) {
            try {
                val candidate = JSONObject(fetchBytes("$registry/$packagePath", 512 * 1024L).toString(Charsets.UTF_8))
                if (candidate.optString("name") != reference.packageName) {
                    lastFailure = EtapMarketplaceDownloadException("ETAP_NPM_PACKAGE_MISMATCH")
                    continue
                }
                val versionObject = candidate.optJSONObject("versions")?.optJSONObject(reference.version)
                if (versionObject == null || versionObject.optString("name") != reference.packageName ||
                    versionObject.optString("version") != reference.version
                ) {
                    // 镜像元数据可能滞后于官方源，缺目标版本时继续尝试官方 npm。
                    lastFailure = EtapMarketplaceDownloadException("ETAP_NPM_VERSION_NOT_FOUND")
                    continue
                }
                fetchedMetadata = candidate
                break
            } catch (failure: Throwable) {
                if (failure is CancellationException) throw failure
                lastFailure = failure
            }
        }
        val metadata = fetchedMetadata ?: throw lastFailure
            ?: EtapMarketplaceDownloadException("ETAP_NPM_REGISTRY_UNAVAILABLE")
        require(metadata.optString("name") == reference.packageName) { "ETAP_NPM_PACKAGE_MISMATCH" }
        val version = metadata.optJSONObject("versions")?.optJSONObject(reference.version)
            ?: throw EtapMarketplaceDownloadException("ETAP_NPM_VERSION_NOT_FOUND")
        require(version.optString("name") == reference.packageName && version.optString("version") == reference.version) {
            "ETAP_NPM_PACKAGE_MISMATCH"
        }
        val dist = version.optJSONObject("dist") ?: error("ETAP_NPM_DIST_MISSING")
        val tarballUrl = dist.optString("tarball").takeIf { it.isNotBlank() } ?: error("ETAP_NPM_TARBALL_MISSING")
        val integrity = dist.optString("integrity").takeIf { it.isNotBlank() } ?: error("ETAP_NPM_INTEGRITY_MISSING")
        val tarball = fetchNpmTarball(tarballUrl, integrity, maxBytes = 64L * 1024 * 1024)
        return extractEtapFromTarGzip(tarball, reference.entryPath)
    }

    private fun normalizeArchive(bytes: ByteArray): ByteArray {
        val direct = runCatching {
            val file = File.createTempFile("etap-market-direct-", ".etap")
            try {
                file.writeBytes(bytes)
                EtapPackageLoader.load(file)
                bytes
            } finally {
                file.delete()
            }
        }.getOrNull()
        if (direct != null) return direct
        return extractEtapFromZip(bytes)
    }

    private fun extractEtapFromZip(bytes: ByteArray): ByteArray {
        val matches = mutableListOf<ByteArray>()
        java.util.zip.ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val path = entry.name
                require(path == path.replace('\\', '/') && path.split('/').none { it.isEmpty() || it == "." || it == ".." } &&
                    !path.startsWith("/") && !path.contains(':') && !entry.isDirectory) {
                    "ETAP_CONTAINER_ENTRY_INVALID"
                }
                if (path == "eta.etap" || path == "package/eta.etap") {
                    require(entry.method == java.util.zip.ZipEntry.STORED || entry.method == java.util.zip.ZipEntry.DEFLATED) {
                        "ETAP_CONTAINER_ENTRY_INVALID"
                    }
                    matches += readBoundedArchive(zip)
                }
                zip.closeEntry()
            }
        }
        require(matches.size == 1) { "ETAP_CONTAINER_ENTRY_REQUIRED" }
        return matches.single()
    }

    private fun extractEtapFromTarGzip(bytes: ByteArray, entryPath: String): ByteArray {
        // 索引里的 entry 是 npm 包内相对路径（如 eta.etap），而 npm tarball 顶层统一带 package/ 前缀。
        val expectedNames = buildSet {
            add(entryPath)
            if (!entryPath.startsWith("package/")) add("package/$entryPath")
        }
        var found: ByteArray? = null
        GZIPInputStream(ByteArrayInputStream(bytes)).use { input ->
            val header = ByteArray(512)
            while (true) {
                readFullyOrEnd(input, header) ?: break
                if (header.all { it == 0.toByte() }) break
                val name = header.copyOfRange(0, 100).toString(Charsets.UTF_8).trimEnd('\u0000')
                val size = parseTarSize(header, 124)
                val type = header[156].toInt().toChar()
                val metadataHeader = type == 'x' || type == 'g' || type == 'L' || type == 'K'
                require(metadataHeader || type == '\u0000' || type == '0' || type == '5') { "ETAP_NPM_ENTRY_INVALID" }
                require(size in 0..(DshGoMarketInstaller.MAX_DOWNLOAD_BYTES)) { "ETAP_NPM_TARBALL_TOO_LARGE" }
                require(type != '5' || size == 0L) { "ETAP_NPM_ENTRY_INVALID" }
                val data = if ((type == '\u0000' || type == '0') && name in expectedNames) readExact(input, size.toInt()) else null
                if (data != null) {
                    require(found == null) { "ETAP_NPM_ENTRY_DUPLICATE" }
                    found = data
                } else {
                    skipExact(input, size)
                }
                val padding = (512 - (size % 512)) % 512
                skipExact(input, padding)
            }
        }
        return requireNotNull(found) { "ETAP_NPM_ENTRY_REQUIRED" }
    }

    private fun requireNpmIntegrity(bytes: ByteArray, integrity: String) {
        require(integrity.startsWith("sha512-")) { "ETAP_NPM_INTEGRITY_INVALID" }
        val expected = Base64.getDecoder().decode(integrity.removePrefix("sha512-"))
        val actual = java.security.MessageDigest.getInstance("SHA-512").digest(bytes)
        require(java.security.MessageDigest.isEqual(expected, actual)) { "ETAP_NPM_INTEGRITY_MISMATCH" }
    }

    private fun readBoundedArchive(input: java.io.InputStream): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            require(output.size() + count <= maxArchiveBytes) { "ETAP_CONTAINER_ENTRY_TOO_LARGE" }
            output.write(buffer, 0, count)
        }
        return output.toByteArray()
    }

    private fun readFullyOrEnd(input: java.io.InputStream, target: ByteArray): ByteArray? {
        var offset = 0
        while (offset < target.size) {
            val count = input.read(target, offset, target.size - offset)
            if (count < 0) return if (offset == 0) null else error("ETAP_NPM_TARBALL_TRUNCATED")
            offset += count
        }
        return target
    }

    private fun readExact(input: java.io.InputStream, size: Int): ByteArray {
        val bytes = ByteArray(size)
        var offset = 0
        while (offset < size) {
            val count = input.read(bytes, offset, size - offset)
            require(count >= 0) { "ETAP_NPM_TARBALL_TRUNCATED" }
            offset += count
        }
        return bytes
    }

    private fun skipExact(input: java.io.InputStream, size: Long) {
        var remaining = size
        while (remaining > 0) {
            val skipped = input.skip(remaining)
            if (skipped > 0) remaining -= skipped else require(input.read() >= 0) { "ETAP_NPM_TARBALL_TRUNCATED" }
        }
    }

    private fun parseTarSize(header: ByteArray, offset: Int): Long {
        // 不同 npm 打包器会用 NUL 或空格补齐 tar 头里的八进制 size 字段；两者都要剥掉。
        // 之前只 trim() 空白，带尾随 NUL 的合法 tarball 会被误判成 ETAP_NPM_TARBALL_INVALID。
        val text = header.copyOfRange(offset, offset + 12).toString(Charsets.US_ASCII)
            .trim { it == ' ' || it == '\u0000' || it.isWhitespace() }
            .trimStart('0')
            .ifEmpty { "0" }
        require(text.all { it in '0'..'7' }) { "ETAP_NPM_TARBALL_INVALID" }
        return text.toLong(8)
    }

    private suspend fun fetchBytes(url: String, maxBytes: Long): ByteArray {
        if (GitHubDownloadMirror.isGitHubDownloadUrl(url)) {
            var lastFailure: Throwable? = null
            for (candidate in GitHubDownloadMirror.urlCandidates(url)) {
                try {
                    return fetchSingleBytes(candidate, maxBytes)
                } catch (failure: Throwable) {
                    if (failure is CancellationException) throw failure
                    lastFailure = failure
                }
            }
            throw lastFailure ?: EtapMarketplaceDownloadException("REGISTRY_NETWORK_FAILED")
        }
        return fetchSingleBytes(url, maxBytes)
    }

    private suspend fun fetchSingleBytes(url: String, maxBytes: Long): ByteArray {
        val request = Request.Builder().url(url).get().header("Accept", "application/json, application/octet-stream").build()
        return suspendCancellableCoroutine { continuation ->
            val call = safeClient.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, failure: IOException) {
                    if (continuation.isActive) {
                        continuation.resumeWithException(
                            EtapMarketplaceDownloadException("REGISTRY_NETWORK_FAILED:${failure.javaClass.simpleName}"),
                        )
                    }
                }

                override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                    try {
                        response.use {
                            if (!it.isSuccessful) throw EtapMarketplaceDownloadException("REGISTRY_HTTP_${it.code}")
                            val body = it.body
                            if (body.contentLength() > maxBytes) throw EtapMarketplaceDownloadException("REGISTRY_RESPONSE_TOO_LARGE")
                            val initialSize = minOf(body.contentLength().coerceAtLeast(0), maxBytes).toInt()
                            val output = ByteArrayOutputStream(initialSize)
                            body.byteStream().use { input ->
                                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                                var total = 0L
                                while (true) {
                                    if (!continuation.isActive) throw CancellationException("REGISTRY_REQUEST_CANCELLED")
                                    val count = input.read(buffer)
                                    if (count < 0) break
                                    total += count
                                    if (total > maxBytes) throw EtapMarketplaceDownloadException("REGISTRY_RESPONSE_TOO_LARGE")
                                    output.write(buffer, 0, count)
                                }
                            }
                            if (continuation.isActive) continuation.resume(output.toByteArray())
                        }
                    } catch (failure: Throwable) {
                        if (continuation.isActive) continuation.resumeWithException(failure)
                    }
                }
            })
        }
    }

    private fun requireRemote(source: EtapRegistrySource) {
        require(source.kind == "remote" && isEtapRegistrySourceReference("remote", source.reference)) {
            "REGISTRY_REMOTE_SOURCE_INVALID"
        }
    }

    private fun sha256(bytes: ByteArray): String = java.security.MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
