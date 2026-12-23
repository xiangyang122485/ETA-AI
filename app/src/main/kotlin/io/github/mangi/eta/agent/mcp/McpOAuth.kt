package io.github.mangi.eta.agent.mcp

import io.github.mangi.eta.agent.auth.LoopbackAuthorizationReceiver
import io.github.mangi.eta.agent.auth.ProviderAuthException
import io.github.mangi.eta.agent.model.provider.AgentHttpClient
import io.github.mangi.eta.agent.model.provider.ProviderHttpsBroker
import io.github.mangi.eta.agent.runtime.AgentRunController
import java.io.IOException
import java.net.Proxy
import java.net.InetAddress
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import okhttp3.ConnectionPool
import okhttp3.Credentials
import okhttp3.Dns
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/** 登录失败只说一句人能照着做的原因；code 留给日志与调用方分支。 */
internal class McpOAuthException(val code: String, override val message: String) : IOException(message)

/**
 * 一次 MCP 登录换到的凭据。
 *
 * 客户端注册信息与端点一起存：刷新令牌时要原样带上 client_id/secret，
 * 而动态注册的服务每次登录都会给新的 client，不能从目录里重新猜。
 */
internal data class McpOAuthCredential(
    val accessToken: String,
    val refreshToken: String?,
    val expiresAt: Long?,
    val clientId: String,
    val clientSecret: String?,
    val tokenEndpoint: String,
    val authorizationEndpoint: String,
    val issuer: String?,
    val scope: String?,
    val resource: String,
    val tokenEndpointAuthMethod: String,
) {
    /** 提前一分钟判过期：一次 run 可能跨过到期点，别等 401 再发现。 */
    fun isFresh(now: Long = System.currentTimeMillis()): Boolean =
        expiresAt == null || now < expiresAt - EXPIRY_SKEW_MS

    fun encoded(): String = JSONObject()
        .put("access_token", accessToken)
        .put("refresh_token", refreshToken.orEmpty())
        .put("expires_at", expiresAt ?: 0L)
        .put("client_id", clientId)
        .put("client_secret", clientSecret.orEmpty())
        .put("token_endpoint", tokenEndpoint)
        .put("authorization_endpoint", authorizationEndpoint)
        .put("issuer", issuer.orEmpty())
        .put("scope", scope.orEmpty())
        .put("resource", resource)
        .put("token_endpoint_auth_method", tokenEndpointAuthMethod)
        .toString()

    companion object {
        const val EXPIRY_SKEW_MS = 60_000L

        fun decode(raw: String?): McpOAuthCredential? {
            if (raw.isNullOrBlank()) return null
            val json = runCatching { JSONObject(raw) }.getOrNull() ?: return null
            fun value(key: String): String = json.optString(key).takeUnless { it == "null" }.orEmpty()
            val accessToken = value("access_token").takeIf { it.isNotBlank() } ?: return null
            val clientId = value("client_id").takeIf { it.isNotBlank() } ?: return null
            val tokenEndpoint = value("token_endpoint").takeIf { it.isNotBlank() } ?: return null
            val resource = value("resource").takeIf { it.isNotBlank() } ?: return null
            return McpOAuthCredential(
                accessToken = accessToken,
                refreshToken = value("refresh_token").takeIf { it.isNotBlank() },
                expiresAt = json.optLong("expires_at", 0L).takeIf { it > 0L },
                clientId = clientId,
                clientSecret = value("client_secret").takeIf { it.isNotBlank() },
                tokenEndpoint = tokenEndpoint,
                authorizationEndpoint = value("authorization_endpoint"),
                issuer = value("issuer").takeIf { it.isNotBlank() },
                scope = value("scope").takeIf { it.isNotBlank() },
                resource = resource,
                tokenEndpointAuthMethod = value("token_endpoint_auth_method").ifBlank { "none" },
            )
        }
    }
}

/**
 * MCP 标准授权（2025-06-18）：先按 401 挑战找到资源元数据，再走授权服务器元数据与动态注册，
 * 最后用 PKCE + 本机回环回调换令牌。所有家共用同一条链路，目录里只需要记住端点。
 */
internal object McpOAuth {

    private fun secureOAuthClient(): OkHttpClient {
        val pinned = ConcurrentHashMap<String, List<InetAddress>>()
        val publicDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> =
                pinned.computeIfAbsent(hostname.lowercase()) {
                    ProviderHttpsBroker.resolvePublicAddresses(hostname, Dns.SYSTEM)
                }
        }
        return AgentHttpClient.client.newBuilder()
            .dns(publicDns)
            .proxy(Proxy.NO_PROXY)
            .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    fun login(
        endpoint: String,
        controller: AgentRunController,
        onAuthorize: (String) -> Unit,
        http: OkHttpClient = secureOAuthClient(),
        callbackPath: String = "/auth/callback",
        receiverFactory: (expectedIssuer: String?, callbackPath: String) -> LoopbackAuthorizationReceiver =
            { expected, path -> LoopbackAuthorizationReceiver(expectedIssuer = expected, callbackPath = path) },
    ): McpOAuthCredential {
        val resource = endpoint.trim().toHttpUrlOrNull()
            ?: throw McpOAuthException("invalid_endpoint", "服务地址无效")
        val challenge = probe(resource, http, controller)
        val resourceMetadata = fetchResourceMetadata(resource, challenge, http, controller)
        // 少数服务没有资源元数据，却在端点源站公布了授权配置（如 Atlassian）；按源站再试一次。
        val advertisedIssuers = resourceMetadata?.authorizationServers().orEmpty()
        val issuerCandidates = advertisedIssuers.ifEmpty { listOf(resource.origin()) }
        var issuer = issuerCandidates.first()
        var serverMetadata: JSONObject? = null
        for (candidate in issuerCandidates) {
            serverMetadata = fetchAuthorizationServerMetadata(candidate, resource, http, controller)
            if (serverMetadata != null) {
                issuer = candidate
                break
            }
        }
        val metadata = serverMetadata
            ?: throw McpOAuthException("oauth_metadata_missing", "该服务没有公布可用的登录配置，可能只支持访问令牌")
        val authorizationEndpoint = metadata.optString("authorization_endpoint")
            .takeIf { it.isNotBlank() }
            ?: throw McpOAuthException("oauth_metadata_invalid", "授权服务器元数据缺少授权地址")
        val tokenEndpoint = metadata.optString("token_endpoint")
            .takeIf { it.isNotBlank() }
            ?: throw McpOAuthException("oauth_metadata_invalid", "授权服务器元数据缺少令牌地址")
        // 令牌端点直接收授权码/refresh_token：元数据由服务器自己给，不能让它把凭据引到明文信道上。
        requireSecureEndpoint(tokenEndpoint, "令牌地址")
        requireSecureEndpoint(authorizationEndpoint, "授权地址")
        val configuredIssuer = metadata.optString("issuer").takeIf { it.isNotBlank() } ?: issuer
        val scope = (challenge.scope ?: resourceMetadata?.scopesSupported())
            ?.takeIf { it.isNotBlank() }

        val receiver = try {
            receiverFactory(configuredIssuer, callbackPath)
        } catch (_: IOException) {
            throw McpOAuthException("oauth_callback_unavailable", "无法启动登录回调，请结束其他登录后重试")
        }
        return receiver.use {
            val registration = registerClient(
                registrationEndpoint = metadata.optString("registration_endpoint"),
                redirectUri = receiver.redirectUri,
                scope = scope,
                http = http,
                controller = controller,
            )
            val state = randomValue()
            val verifier = randomValue()
            val authorize = authorizationEndpoint.toHttpUrlOrNull()?.newBuilder()
                ?.addQueryParameter("response_type", "code")
                ?.addQueryParameter("client_id", registration.clientId)
                ?.addQueryParameter("redirect_uri", receiver.redirectUri)
                ?.addQueryParameter("state", state)
                ?.addQueryParameter("code_challenge", s256(verifier))
                ?.addQueryParameter("code_challenge_method", "S256")
                ?.addQueryParameter("resource", resource.toString())
                ?.apply { scope?.let { addQueryParameter("scope", it) } }
                ?.build()
                ?: throw McpOAuthException("oauth_metadata_invalid", "授权地址无效")
            controller.throwIfCancelled()
            onAuthorize(authorize.toString())
            val code = try {
                receiver.awaitCode(state, controller)
            } catch (failure: ProviderAuthException) {
                throw if (failure.code == "oauth_access_denied") {
                    McpOAuthException("oauth_access_denied", "登录未获授权")
                } else {
                    McpOAuthException(failure.code, failure.message ?: "登录未完成")
                }
            }
            controller.throwIfCancelled()
            exchangeCode(
                credential = McpOAuthCredential(
                    accessToken = "",
                    refreshToken = null,
                    expiresAt = null,
                    clientId = registration.clientId,
                    clientSecret = registration.clientSecret,
                    tokenEndpoint = tokenEndpoint,
                    authorizationEndpoint = authorizationEndpoint,
                    issuer = configuredIssuer,
                    scope = scope,
                    resource = resource.toString(),
                    tokenEndpointAuthMethod = registration.tokenEndpointAuthMethod,
                ),
                code = code,
                redirectUri = receiver.redirectUri,
                verifier = verifier,
                http = http,
                controller = controller,
            )
        }
    }

    fun refresh(
        credential: McpOAuthCredential,
        controller: AgentRunController,
        http: OkHttpClient = secureOAuthClient(),
    ): McpOAuthCredential {
        val refreshToken = credential.refreshToken?.takeIf { it.isNotBlank() }
            ?: throw McpOAuthException("oauth_session_expired", "登录已失效，请重新登录")
        val form = tokenForm(
            credential,
            "grant_type" to "refresh_token",
            "refresh_token" to refreshToken,
            "client_id" to credential.clientId,
            "resource" to credential.resource,
        )
        val request = Request.Builder()
            .url(credential.tokenEndpoint)
            .post(form)
            .header("Accept", "application/json")
            .applyClientAuthentication(credential)
            .build()
        controller.throwIfCancelled()
        val (code, body) = execute(request, http, controller)
        val json = parseJson(body)
        if (code !in 200..299) {
            val error = json?.optString("error").orEmpty()
            throw if (error in SESSION_EXPIRED_ERRORS) {
                McpOAuthException("oauth_session_expired", "登录已失效，请重新登录")
            } else {
                McpOAuthException("oauth_request_failed", "刷新登录失败（HTTP $code），请稍后重试")
            }
        }
        return credential.copy(
            accessToken = json?.requiredToken() ?: throw McpOAuthException(
                "oauth_invalid_response",
                "授权服务返回的数据不完整",
            ),
            expiresAt = json.expiresAt(),
            refreshToken = json?.optString("refresh_token")?.takeIf { it.isNotBlank() } ?: refreshToken,
            scope = json?.optString("scope")?.takeIf { it.isNotBlank() } ?: credential.scope,
        )
    }

    private fun exchangeCode(
        credential: McpOAuthCredential,
        code: String,
        redirectUri: String,
        verifier: String,
        http: OkHttpClient,
        controller: AgentRunController,
    ): McpOAuthCredential {
        val form = tokenForm(
            credential,
            "grant_type" to "authorization_code",
            "code" to code,
            "redirect_uri" to redirectUri,
            "client_id" to credential.clientId,
            "code_verifier" to verifier,
            "resource" to credential.resource,
        )
        val request = Request.Builder()
            .url(credential.tokenEndpoint)
            .post(form)
            .header("Accept", "application/json")
            .applyClientAuthentication(credential)
            .build()
        controller.throwIfCancelled()
        val (status, body) = execute(request, http, controller)
        val json = parseJson(body)
        if (status !in 200..299) {
            val error = json?.optString("error").orEmpty()
            throw if (error == "invalid_grant") {
                McpOAuthException("oauth_code_rejected", "授权码无效或已过期，请重新登录")
            } else {
                McpOAuthException("oauth_request_failed", "换取登录凭证失败（HTTP $status），请稍后重试")
            }
        }
        val accessToken = json?.requiredToken()
            ?: throw McpOAuthException("oauth_invalid_response", "授权服务返回的数据不完整")
        return credential.copy(
            accessToken = accessToken,
            refreshToken = json?.optString("refresh_token").takeIf { !it.isNullOrBlank() },
            expiresAt = json.expiresAt(),
            scope = json?.optString("scope").takeIf { !it.isNullOrBlank() } ?: credential.scope,
        )
    }

    /** 动态注册可能给出 client_secret；两种提交形态都要带上，否则授权服务器会当成公开客户端拒绝。 */
    private fun tokenForm(credential: McpOAuthCredential, vararg fields: Pair<String, String>): FormBody {
        val builder = FormBody.Builder()
        fields.forEach { (name, value) -> builder.add(name, value) }
        val secret = credential.clientSecret?.takeIf { it.isNotBlank() }
        if (secret != null && credential.tokenEndpointAuthMethod != "client_secret_basic") {
            builder.add("client_secret", secret)
        }
        return builder.build()
    }

    private fun Request.Builder.applyClientAuthentication(credential: McpOAuthCredential): Request.Builder =
        apply {
            val secret = credential.clientSecret?.takeIf { it.isNotBlank() } ?: return@apply
            if (credential.tokenEndpointAuthMethod == "client_secret_basic") {
                header("Authorization", Credentials.basic(credential.clientId, secret))
            }
        }

    private data class AuthChallenge(val resourceMetadata: String?, val scope: String?)

    private fun probe(url: HttpUrl, http: OkHttpClient, controller: AgentRunController): AuthChallenge {
        controller.throwIfCancelled()
        val request = Request.Builder()
            .url(url)
            .post(
                JSONObject()
                    .put("jsonrpc", "2.0")
                    .put("id", 1)
                    .put("method", "initialize")
                    .put(
                        "params",
                        JSONObject()
                            .put("protocolVersion", "2025-06-18")
                            .put("capabilities", JSONObject())
                            .put("clientInfo", JSONObject().put("name", MCP_CLIENT_NAME).put("version", MCP_CLIENT_VERSION)),
                    )
                    .toString()
                    .toRequestBody(JSON_MEDIA_TYPE)
            )
            .header("Accept", "application/json, text/event-stream")
            .build()
        return withCancellableCall(request, http, controller) { response ->
            if (response.code in 200..299) {
                throw McpOAuthException("no_auth_required", "该服务无需登录，可以直接添加")
            }
            if (response.code != 401) {
                throw McpOAuthException("oauth_probe_failed", "服务返回 HTTP ${response.code}，无法开始登录")
            }
            val challenge = parseBearerChallenge(response.headers.values("WWW-Authenticate"))
            AuthChallenge(challenge.first, challenge.second)
        }
    }

    private fun fetchResourceMetadata(
        resource: HttpUrl,
        challenge: AuthChallenge,
        http: OkHttpClient,
        controller: AgentRunController,
    ): JSONObject? {
        val candidates = LinkedHashSet<String>()
        challenge.resourceMetadata?.let { candidates += it }
        val origin = resource.origin()
        val path = resource.encodedPath.trimEnd('/')
        if (path.isNotEmpty() && path != "/") {
            candidates += "$origin/.well-known/oauth-protected-resource$path"
        }
        candidates += "$origin/.well-known/oauth-protected-resource"
        for (candidate in candidates) {
            controller.throwIfCancelled()
            val json = getJson(candidate, http, controller) ?: continue
            if (json.authorizationServers().isNotEmpty()) return json
        }
        return null
    }

    /**
     * 授权服务器元数据有两种位置：授权服务器自己的 well-known，以及按 RFC 8414 把
     * 资源路径插在 well-known 之后（Sentry 把配置放在 `/.well-known/oauth-authorization-server/mcp`）。
     * 两种都试，别让一个服务因为放错目录就被判成"没有配置"。
     */
    private fun fetchAuthorizationServerMetadata(
        issuer: String,
        resource: HttpUrl,
        http: OkHttpClient,
        controller: AgentRunController,
    ): JSONObject? {
        for (candidate in authorizationServerCandidates(issuer, resource)) {
            controller.throwIfCancelled()
            val json = getJson(candidate, http, controller) ?: continue
            if (json.optString("authorization_endpoint").isNotBlank() &&
                json.optString("token_endpoint").isNotBlank()
            ) {
                return json
            }
        }
        return null
    }

    private fun authorizationServerCandidates(issuer: String, resource: HttpUrl): List<String> {
        val issuerUrl = issuer.trimEnd('/').toHttpUrlOrNull() ?: return emptyList()
        val issuerBase = issuer.trimEnd('/')
        val origin = issuerUrl.origin()
        val issuerPath = issuerUrl.encodedPath.trimEnd('/')
        val resourcePath = resource.encodedPath.trimEnd('/')
        val pathSuffixes = LinkedHashSet<String>().apply {
            add(issuerPath)
            add("")
            if (resourcePath.isNotEmpty() && resourcePath != issuerPath) add(resourcePath)
        }
        val candidates = LinkedHashSet<String>()
        for (document in AS_METADATA_DOCUMENTS) {
            // 保持旧行为：授权服务器可能把 well-known 挂在自述地址下。
            candidates += "$issuerBase/.well-known/$document"
            for (suffix in pathSuffixes) {
                candidates += "$origin/.well-known/$document$suffix"
            }
        }
        return candidates.toList()
    }

    private fun HttpUrl.origin(): String =
        newBuilder().encodedPath("/").query(null).fragment(null).build().toString().trimEnd('/')

    private fun JSONObject.authorizationServers(): List<String> =
        optJSONArray("authorization_servers")
            ?.let { array -> (0 until array.length()).mapNotNull { array.optString(it).takeIf(String::isNotBlank) } }
            .orEmpty()

    private fun JSONObject.scopesSupported(): String? =
        optJSONArray("scopes_supported")?.joinStrings()

    private data class Registration(
        val clientId: String,
        val clientSecret: String?,
        val tokenEndpointAuthMethod: String,
    )

    private fun registerClient(
        registrationEndpoint: String,
        redirectUri: String,
        scope: String?,
        http: OkHttpClient,
        controller: AgentRunController,
    ): Registration {
        if (registrationEndpoint.isBlank()) {
            throw McpOAuthException(
                "oauth_registration_unsupported",
                "该服务的授权服务器不允许自动注册客户端，请改用手动填写访问令牌",
            )
        }
        requireSecureEndpoint(registrationEndpoint, "客户端注册地址")
        val body = JSONObject()
            .put("client_name", "Eta")
            .put("software_id", "io.github.mangi.eta")
            .put("redirect_uris", org.json.JSONArray().put(redirectUri))
            .put("grant_types", org.json.JSONArray().put("authorization_code").put("refresh_token"))
            .put("response_types", org.json.JSONArray().put("code"))
            .put("token_endpoint_auth_method", "none")
            .apply { scope?.let { put("scope", it) } }
        val request = Request.Builder()
            .url(registrationEndpoint)
            .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
            .header("Accept", "application/json")
            .build()
        controller.throwIfCancelled()
        val (status, responseBody) = execute(request, http, controller)
        val json = parseJson(responseBody)
        if (status !in 200..299 || json == null) {
            // 注册被拒时服务商会把原因写在 body 里（如 invalid_redirect_uri）；
            // 只报状态码会把「回调路径不被接受」说成无法排查的 400。
            val detail = json?.optString("error_description").orEmpty()
                .ifBlank { json?.optString("error").orEmpty() }
                .take(MAX_ERROR_CHARS)
            throw McpOAuthException(
                "oauth_registration_failed",
                buildString {
                    append("注册登录客户端失败（HTTP $status）")
                    if (detail.isNotBlank()) append("：").append(detail)
                },
            )
        }
        val clientId = json.optString("client_id").takeIf { it.isNotBlank() }
            ?: throw McpOAuthException("oauth_registration_failed", "授权服务器没有返回客户端标识")
        return Registration(
            clientId = clientId,
            clientSecret = json.optString("client_secret").takeIf { it.isNotBlank() },
            tokenEndpointAuthMethod = json.optString("token_endpoint_auth_method").ifBlank { "none" },
        )
    }

    private fun getJson(url: String, http: OkHttpClient, controller: AgentRunController): JSONObject? {
        val target = url.toHttpUrlOrNull() ?: return null
        val request = Request.Builder().url(target).header("Accept", "application/json").get().build()
        return try {
            withCancellableCall(request, http, controller) { response ->
                if (response.isSuccessful) {
                    parseJson(response.body?.string()?.take(MAX_BODY_CHARS))
                } else null
            }
        } catch (_: IOException) {
            controller.throwIfCancelled()
            null
        }
    }

    private fun execute(
        request: Request,
        http: OkHttpClient,
        controller: AgentRunController,
    ): Pair<Int, String> = withCancellableCall(request, http, controller) { response ->
        response.code to response.body?.string()?.take(MAX_BODY_CHARS).orEmpty()
    }

    private fun <T> withCancellableCall(
        request: Request,
        http: OkHttpClient,
        controller: AgentRunController,
        consume: (okhttp3.Response) -> T,
    ): T {
        controller.throwIfCancelled()
        val call = http.newCall(request)
        val binding = controller.register { call.cancel() }
        return try {
            call.execute().use(consume)
        } catch (failure: IOException) {
            controller.throwIfCancelled()
            throw failure
        } finally {
            binding.close()
        }
    }

    private fun parseJson(body: String?): JSONObject? =
        body?.takeIf { it.isNotBlank() }?.let { runCatching { JSONObject(it) }.getOrNull() }

    private fun JSONObject.requiredToken(): String? =
        optString("access_token").takeIf { it.isNotBlank() }?.also {
            if (!optString("token_type").equals("Bearer", ignoreCase = true)) {
                throw McpOAuthException("oauth_invalid_response", "授权服务返回的令牌类型不受支持")
            }
        }

    private fun JSONObject?.expiresAt(): Long? {
        val seconds = this?.optLong("expires_in", -1L) ?: -1L
        if (seconds <= 0L) return null
        return System.currentTimeMillis() + seconds.coerceAtMost(31_536_000L) * 1_000L
    }

    /** 只认 Bearer 挑战里的两个参数；多段头按顺序拼起来看，取最后一次出现的值。 */
    internal fun parseBearerChallenge(headers: List<String>): Pair<String?, String?> {
        var resourceMetadata: String? = null
        var scope: String? = null
        for (header in headers) {
            val scheme = header.trim().substringBefore(' ')
            if (!scheme.equals("Bearer", ignoreCase = true)) continue
            val params = parseAuthParams(header.trim().substringAfter(' ', ""))
            params["resource_metadata"]?.takeIf { it.isNotBlank() }?.let { resourceMetadata = it }
            params["scope"]?.takeIf { it.isNotBlank() }?.let { scope = it }
        }
        return resourceMetadata to scope
    }

    private fun parseAuthParams(text: String): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        var index = 0
        while (index < text.length) {
            while (index < text.length && (text[index] == ',' || text[index].isWhitespace())) index++
            val nameStart = index
            while (index < text.length && text[index] != '=' && text[index] != ',') index++
            val name = text.substring(nameStart, index).trim()
            if (name.isEmpty() || index >= text.length || text[index] != '=') {
                while (index < text.length && text[index] != ',') index++
                continue
            }
            index++
            val value = if (index < text.length && text[index] == '"') {
                index++
                val builder = StringBuilder()
                while (index < text.length && text[index] != '"') {
                    if (text[index] == '\\' && index + 1 < text.length) index++
                    builder.append(text[index])
                    index++
                }
                index++
                builder.toString()
            } else {
                val start = index
                while (index < text.length && text[index] != ',') index++
                text.substring(start, index).trim()
            }
            result[name] = value
            while (index < text.length && text[index] != ',') index++
        }
        return result
    }

    private fun org.json.JSONArray.joinStrings(): String =
        (0 until length()).mapNotNull { optString(it).takeIf(String::isNotBlank) }.joinToString(" ")

    private fun s256(verifier: String): String = Base64.getUrlEncoder().withoutPadding().encodeToString(
        MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)),
    )

    private fun randomValue(): String = Base64.getUrlEncoder().withoutPadding()
        .encodeToString(ByteArray(32).also { SecureRandom().nextBytes(it) })

    /** 只允许 https，本机回环地址例外（本地开发服务器没有证书）。 */
    private fun requireSecureEndpoint(raw: String, label: String) {
        val url = raw.trim().toHttpUrlOrNull()
            ?: throw McpOAuthException("oauth_metadata_invalid", "${label}无效")
        val loopback = url.host == "localhost" || url.host == "127.0.0.1" || url.host == "::1"
        if (url.scheme != "https" && !loopback) {
            throw McpOAuthException(
                "oauth_metadata_invalid",
                "${label}不是 HTTPS（${url.scheme}://${url.host}），已拒绝在该地址提交登录凭据",
            )
        }
    }

    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    private val AS_METADATA_DOCUMENTS = listOf("oauth-authorization-server", "openid-configuration")
    private const val MAX_BODY_CHARS = 262_144
    private const val MAX_ERROR_CHARS = 200
    private val SESSION_EXPIRED_ERRORS = setOf("invalid_grant", "invalid_refresh_token", "expired_token")
}