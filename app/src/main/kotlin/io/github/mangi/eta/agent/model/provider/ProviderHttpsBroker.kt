package io.github.mangi.eta.agent.model.provider

import io.github.mangi.eta.agent.runtime.AgentRunCancelledException
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.data.model.GeminiEndpointMode
import io.github.mangi.eta.data.model.OpenAiEndpointMode
import io.github.mangi.eta.data.model.ProviderAuthModes
import io.github.mangi.eta.data.model.ProviderSourceTypes
import io.github.mangi.eta.data.model.ProviderTypes
import io.github.mangi.eta.plugin.ExtensionPoints
import io.github.mangi.eta.plugin.PluginCapability
import io.github.mangi.eta.plugin.PluginHost
import io.github.mangi.eta.plugin.ProviderAdapterContribution
import java.io.IOException
import java.io.InterruptedIOException
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.util.Base64
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.TimeoutException
import java.util.concurrent.CancellationException
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okio.Buffer
import okio.BufferedSink
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.contentOrNull
import org.json.JSONArray
import org.json.JSONObject

internal class ProviderBrokerBinding(
    private val host: PluginHost,
    val ownerId: String,
    val generation: Long,
    private val contribution: ProviderAdapterContribution,
) {
    val baseUrl: String get() = contribution.normalizedBaseUrl

    fun isCurrent(): Boolean = synchronized(host) {
        host.isActiveContribution(ownerId, generation, ExtensionPoints.PROVIDER_ADAPTERS, contribution) &&
            host.grantedCapabilities(ownerId).containsAll(requiredGrants)
    }

    fun register(cancel: () -> Unit): AutoCloseable = synchronized(host) {
        if (!isCurrent()) throw revoked()
        host.registerOwnedResource(ownerId, generation, requiredGrants, AutoCloseable(cancel)) ?: throw revoked()
    }

    fun attributeFailure(failure: AgentModelFailure) = synchronized(host) {
        if (!isCurrent()) throw revoked()
        host.recordCrash(ownerId, generation, failure)
    }


    private companion object {
        val requiredGrants = setOf(PluginCapability.MODEL, PluginCapability.NETWORK)
    }
}

data class BrokeredProviderRequest(val pathSegments: List<String>, val body: JSONObject)
internal data class BrokeredProviderCompletion(val assistantMessage: JSONObject)

internal open class ProviderHttpsBroker(
    private val resolver: Dns = Dns.SYSTEM,
    private val newClientBuilder: () -> OkHttpClient.Builder = { OkHttpClient.Builder() },
    private val maxResponseBytes: Long = 2L * 1024 * 1024,
    private val onClientBuilt: ((OkHttpClient) -> Unit)? = null,
    private val onResponseBodyRead: (() -> Unit)? = null,
) {
    fun validateConfig(binding: ProviderBrokerBinding, config: AgentModelClient.ModelConfig): HttpUrl {
        val base = normalizeProviderAdapterBase(config.baseUrl)
        if (base == null || !base.isHttps || base.toString().trimEnd('/') != binding.baseUrl ||
            config.providerSourceType != ProviderSourceTypes.CUSTOM || config.authMode != ProviderAuthModes.API_KEY
        ) throw brokerFailure("TARGET_DENIED", "Provider 插件的目标必须精确匹配用户配置的 HTTPS 基址。")
        if (config.providerType != ProviderTypes.OPENAI_COMPATIBLE ||
            config.openAiEndpointMode == OpenAiEndpointMode.RESPONSES ||
            config.authMode != ProviderAuthModes.API_KEY
        ) {
            throw brokerFailure("CONFIG_UNSUPPORTED", "Provider broker 目前只支持 OpenAI-compatible Chat Completions。")
        }
        val host = base.host.trimEnd('.')
        if (!dnsName.matches(host) || host == "localhost" || host.endsWith(".localhost") ||
            host.endsWith(".local") || host == "home.arpa" || host.endsWith(".home.arpa")
        ) throw brokerFailure("TARGET_DENIED", "Provider 插件只支持公网 DNS 域名，不支持 IP 字面量或本地域名。")
        if (config.customHeaders.isNotEmpty() || config.customBody.isNotEmpty() || config.extraBodyJson.isNotBlank() ||
            (config.providerType == ProviderTypes.GEMINI &&
                GeminiEndpointMode.normalize(config.geminiEndpointMode) == GeminiEndpointMode.VERTEX_AI)
        ) throw brokerFailure("CONFIG_UNSUPPORTED", "Provider 插件不支持自定义请求头、请求体覆盖或 Vertex AI 配置。")
        return base
    }

    internal fun endpointPath(config: AgentModelClient.ModelConfig): List<String> = when (config.providerType) {
        ProviderTypes.OPENAI_COMPATIBLE -> when (config.openAiEndpointMode) {
            OpenAiEndpointMode.RESPONSES -> listOf("responses")
            else -> listOf("chat", "completions")
        }
        ProviderTypes.ANTHROPIC -> listOf("v1", "messages")
        ProviderTypes.GEMINI -> listOf("interactions")
        else -> throw brokerFailure("CONFIG_UNSUPPORTED", "Provider 插件不支持该认证协议。")
    }

    open fun execute(
        binding: ProviderBrokerBinding,
        config: AgentModelClient.ModelConfig,
        input: BrokeredProviderRequest,
        controller: AgentRunController,
    ): BrokeredProviderCompletion {
        checkCurrent(binding, controller)
        val base = validateConfig(binding, config)
        val segments = input.pathSegments.toList()
        if (segments != endpointPath(config) || segments.any { !pathSegment.matches(it) }) {
            throw brokerFailure("PATH_DENIED", "Provider 插件只能访问其协议对应的凭据端点。")
        }
        val target = base.newBuilder()
            .apply { segments.forEach { addPathSegment(it) } }.build()
        val json = input.body.toString().toByteArray(Charsets.UTF_8)
        if (json.size > MAX_REQUEST_BYTES) {
            throw brokerFailure("REQUEST_TOO_LARGE", "Provider 插件请求超过 8 MiB。")
        }
        val body = object : RequestBody() {
            override fun contentType() = jsonMediaType
            override fun contentLength() = json.size.toLong()
            override fun isOneShot() = true
            override fun writeTo(sink: BufferedSink) { sink.write(json) }
        }
        val key = config.apiKey
        if (key.isBlank() || key.any { it !in ' '..'~' } || key.length > MAX_CREDENTIAL_CHARS) {
            throw brokerFailure("CREDENTIAL_INVALID", "Provider API Key 缺失、过长或包含非法字符。")
        }
        val request = Request.Builder().url(target).post(body).header("Accept", "application/json").apply {
            when (config.providerType) {
                ProviderTypes.OPENAI_COMPATIBLE -> header("Authorization", "Bearer $key")
                ProviderTypes.ANTHROPIC -> {
                    header("x-api-key", key)
                    header("anthropic-version", "2023-06-01")
                }
                ProviderTypes.GEMINI -> header("x-goog-api-key", key)
                else -> throw brokerFailure("CONFIG_UNSUPPORTED", "Provider 插件不支持该认证协议。")
            }
        }.build()
        val pinned = resolve(binding, controller, target.host)
        val pool = ConnectionPool(0, 1, SECONDS)
        val client = newClientBuilder()
            .dns(pinnedDns(target.host, pinned))
            .proxy(Proxy.NO_PROXY)
            .connectionPool(pool)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .connectTimeout(10, SECONDS)
            .writeTimeout(30, SECONDS)
            .readTimeout(60, SECONDS)
            .callTimeout(90, SECONDS)
            .build()
        onClientBuilt?.invoke(client)
        val call = client.newCall(request)
        try {
            return withCancellation(binding, controller, call::cancel) {
                call.execute().use { response ->
                    checkCurrent(binding, controller)
                    rejectCredentialEcho(response.headers.names().flatMap(response.headers::values), config.apiKey)
                    if (response.code in 300..399) {
                        throw brokerFailure("REDIRECT_DENIED", "Provider 插件请求不接受 HTTP 重定向。")
                    }
                    if (!response.isSuccessful) {
                        throw AgentModelFailure.http(
                            response.code, "", retryAfterHeader = response.header("Retry-After"),
                        )
                    }
                    if (response.body.contentLength() > maxResponseBytes) {
                        throw brokerFailure("RESPONSE_TOO_LARGE", "Provider 插件响应超过宿主大小上限。")
                    }
                    val rawBytes = readBounded(response.body.source(), maxResponseBytes, binding, controller)
                    onResponseBodyRead?.invoke()
                    checkCurrent(binding, controller)
                    val raw = decodeUtf8(rawBytes) ?: throw brokerFailure("RESPONSE_INVALID", "Provider 插件服务返回无效 JSON。")
                    val completion = parseChatCompletion(raw, config.apiKey)
                    rejectCredentialEcho(response.headers.names().flatMap(response.headers::values), config.apiKey)
                    checkCurrent(binding, controller)
                    BrokeredProviderCompletion(completion.assistantMessage)
                }
            }
        } catch (_: InterruptedIOException) {
            checkCurrent(binding, controller)
            throw brokerFailure("NETWORK_TIMEOUT", "Provider 插件 HTTPS 请求超时或被中断。")
        } catch (_: IOException) {
            checkCurrent(binding, controller)
            throw brokerFailure("NETWORK_FAILED", "Provider 插件 HTTPS 请求失败（连接、TLS 或读写错误）。")
        } finally {
            pool.evictAll()
        }
    }

    private fun readBounded(
        source: okio.BufferedSource,
        limit: Long,
        binding: ProviderBrokerBinding,
        controller: AgentRunController,
    ): ByteArray {
        if (limit !in 1..Int.MAX_VALUE.toLong()) throw brokerFailure("RESPONSE_INVALID", "Provider 插件服务返回无效 JSON。")
        val bytes = Buffer()
        while (true) {
            val remaining = limit + 1 - bytes.size
            if (source.read(bytes, minOf(remaining, 8192L)) == -1L) break
            if (bytes.size > limit) throw brokerFailure("RESPONSE_TOO_LARGE", "Provider 插件响应超过宿主大小上限。")
            checkCurrent(binding, controller)
        }
        return bytes.readByteArray()
    }

    private fun rejectCredentialEcho(values: Iterable<String>, apiKey: String) {
        if (values.any { containsCredentialEcho(it, apiKey) }) {
            throw brokerFailure("CREDENTIAL_ECHO", "Provider 响应包含禁止输出的凭据。")
        }
    }

    private fun parseChatCompletion(raw: String, apiKey: String): BrokeredProviderCompletion {
        if (!hasSafeJsonDepth(raw)) throw brokerFailure("RESPONSE_INVALID", "Provider 插件服务返回无效 JSON。")
        val root = try { Json.parseToJsonElement(raw) as? JsonObject } catch (_: Exception) { null }
            ?: throw brokerFailure("RESPONSE_INVALID", "Provider 插件服务返回无效 JSON。")
        if (containsCredentialEcho(root, apiKey)) {
            throw brokerFailure("CREDENTIAL_ECHO", "Provider 响应包含禁止输出的凭据。")
        }
        val choice = (root["choices"] as? JsonArray)?.firstOrNull() as? JsonObject
            ?: throw brokerFailure("RESPONSE_INVALID", "Provider 插件服务未返回有效的 assistant 消息。")
        val message = choice["message"] as? JsonObject
            ?: throw brokerFailure("RESPONSE_INVALID", "Provider 插件服务未返回有效的 assistant 消息。")
        if ((message["role"] as? JsonPrimitive)?.contentOrNull != "assistant") {
            throw brokerFailure("RESPONSE_INVALID", "Provider 插件服务未返回有效的 assistant 消息。")
        }
        val reason = (choice["finish_reason"] as? JsonPrimitive)?.contentOrNull
            ?: throw brokerFailure("RESPONSE_INVALID", "Provider 插件服务未返回有效的 assistant 消息。")
        val status = when (reason) {
            "stop", "tool_calls", "length", "content_filter" -> reason
            null -> throw brokerFailure("RESPONSE_INVALID", "Provider 插件服务未返回有效的 assistant 消息。")
            else -> throw brokerFailure("RESPONSE_INVALID", "Provider 插件服务返回不支持的完成状态。")
        }
        val contentElement = message["content"]
        val content = when {
            contentElement == null || contentElement == kotlinx.serialization.json.JsonNull -> ""
            contentElement is JsonPrimitive -> contentElement.contentOrNull
                ?: throw brokerFailure("RESPONSE_INVALID", "Provider 插件服务返回无效 assistant 内容。")
            else -> throw brokerFailure("RESPONSE_INVALID", "Provider 插件服务返回无效 assistant 内容。")
        }
        val cleanContent = content.takeUnless { echoesCredential(it, apiKey) }
            ?: throw brokerFailure("CREDENTIAL_ECHO", "Provider 响应包含禁止输出的凭据。")
        val output = JSONObject().put("role", "assistant").put("content", cleanContent).put("finish_reason", status)
        if (message["tool_calls"] != null) {
            val callsValue = message["tool_calls"]
            val calls = callsValue as? JsonArray
                ?: throw brokerFailure("RESPONSE_INVALID", "Provider 插件服务返回无效工具调用。")
            val projectedCalls = JSONArray()
            calls.forEach { value ->
                val call = value as? JsonObject ?: throw brokerFailure("RESPONSE_INVALID", "Provider 插件服务返回无效工具调用。")
                val function = call["function"] as? JsonObject ?: throw brokerFailure("RESPONSE_INVALID", "Provider 插件服务返回无效工具调用。")
                val id = (call["id"] as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank)
                    ?: throw brokerFailure("RESPONSE_INVALID", "Provider 插件服务返回无效工具调用。")
                val name = (function["name"] as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank)
                    ?: throw brokerFailure("RESPONSE_INVALID", "Provider 插件服务返回无效工具调用。")
                val args = (function["arguments"] as? JsonPrimitive)?.contentOrNull
                    ?: throw brokerFailure("RESPONSE_INVALID", "Provider 插件服务返回无效工具参数。")
                if (echoesCredential(id, apiKey) || echoesCredential(name, apiKey) || echoesCredential(args, apiKey)) {
                    throw brokerFailure("CREDENTIAL_ECHO", "Provider 响应包含禁止输出的凭据。")
                }
                try { Json.parseToJsonElement(args) } catch (_: Exception) {
                    throw brokerFailure("RESPONSE_INVALID", "Provider 插件服务返回无效工具参数。")
                }
                projectedCalls.put(JSONObject().put("id", id).put("type", "function")
                    .put("function", JSONObject().put("name", name).put("arguments", args)))
            }
            output.put("tool_calls", projectedCalls)
        }
        if (status == "tool_calls" && !output.has("tool_calls")) {
            throw brokerFailure("RESPONSE_INVALID", "Provider 插件服务返回缺失工具调用的终态。")
        }
        return BrokeredProviderCompletion(output)
    }

    private fun echoesCredential(value: String, apiKey: String): Boolean = containsCredentialEcho(value, apiKey)

    private fun containsCredentialEcho(json: JsonElement, apiKey: String): Boolean = when (json) {
        is JsonObject -> json.entries.any { (key, value) ->
            containsCredentialEcho(key, apiKey, 0) || containsCredentialEcho(value, apiKey)
        }
        is JsonArray -> json.any { containsCredentialEcho(it, apiKey) }
        is JsonPrimitive -> json.contentOrNull?.let { containsCredentialEcho(it, apiKey, 0) } == true
        else -> false
    }

    private fun containsCredentialEcho(value: String, apiKey: String): Boolean =
        containsCredentialEcho(value, apiKey, 0)

    private fun containsCredentialEcho(value: String, apiKey: String, embeddedJsonDepth: Int): Boolean {
        if (value.contains(apiKey, ignoreCase = true)) return true
        val encodings = listOf(
            Base64.getEncoder().encodeToString(apiKey.toByteArray(Charsets.UTF_8)),
            Base64.getUrlEncoder().withoutPadding().encodeToString(apiKey.toByteArray(Charsets.UTF_8)),
            URLEncoder.encode(apiKey, Charsets.UTF_8.name()),
        ).filter { it.length >= MIN_ECHO_TOKEN_CHARS }
        if (encodings.any { value.contains(it, ignoreCase = true) }) return true
        val trimmed = value.trimStart()
        if (!trimmed.startsWith('{') && !trimmed.startsWith('[')) return false
        // Unchecked nested JSON cannot be treated as clean: a deeper credential could otherwise
        // bypass the recursive scan while the original argument string is returned to the model.
        if (embeddedJsonDepth >= MAX_EMBEDDED_JSON_ECHO_DEPTH || !hasSafeJsonDepth(value)) return true
        val nested = runCatching { Json.parseToJsonElement(value) }.getOrNull() ?: return true
        return containsCredentialEcho(nested, apiKey, embeddedJsonDepth + 1)
    }

    private fun containsCredentialEcho(json: JsonElement, apiKey: String, embeddedJsonDepth: Int): Boolean = when (json) {
        is JsonObject -> json.entries.any { (key, value) ->
            containsCredentialEcho(key, apiKey, embeddedJsonDepth) ||
                containsCredentialEcho(value, apiKey, embeddedJsonDepth)
        }
        is JsonArray -> json.any { containsCredentialEcho(it, apiKey, embeddedJsonDepth) }
        is JsonPrimitive -> json.contentOrNull?.let { containsCredentialEcho(it, apiKey, embeddedJsonDepth) } == true
        else -> false
    }

    private fun hasSafeJsonDepth(value: String): Boolean {
        var depth = 0
        var quoted = false
        var escaped = false
        value.forEach { char ->
            if (quoted) {
                when {
                    escaped -> escaped = false
                    char == '\\' -> escaped = true
                    char == '"' -> quoted = false
                }
            } else when (char) {
                '"' -> quoted = true
                '{', '[' -> if (++depth > MAX_JSON_DEPTH) return false
                '}', ']' -> depth--
            }
        }
        return depth == 0 && !quoted
    }

    private fun decodeUtf8(bytes: ByteArray): String? = try {
        Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
    } catch (_: CharacterCodingException) { null }

    private fun resolve(binding: ProviderBrokerBinding, controller: AgentRunController, host: String): List<InetAddress> {
        val task = FutureTask { resolver.lookup(host).toList() }
        return withCancellation(binding, controller, { task.cancel(true) }) {
            val addresses = try {
                dnsWorkers.execute(task)
                task.get(5, SECONDS)
            } catch (_: TimeoutException) {
                throw brokerFailure("DNS_TIMEOUT", "Provider 域名解析超时。")
            } catch (_: RejectedExecutionException) {
                throw brokerFailure("DNS_BUSY", "Provider 域名解析资源正忙。")
            } catch (_: ExecutionException) {
                throw brokerFailure("DNS_FAILED", "Provider 域名解析失败。")
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                throw AgentRunCancelledException()
            } finally {
                task.cancel(true)
            }
            if (addresses.isEmpty() || addresses.any { !isPublicAddress(it) }) {
                throw brokerFailure("ADDRESS_DENIED", "Provider 域名未能只解析到允许的公网地址。")
            }
            addresses
        }
    }

    private fun <T> withCancellation(
        binding: ProviderBrokerBinding,
        controller: AgentRunController,
        cancel: () -> Unit,
        work: () -> T,
    ): T {
        checkCurrent(binding, controller)
        val runLease = controller.register(cancel)
        try {
            binding.register(cancel).use {
                checkCurrent(binding, controller)
                return try {
                    work().also { checkCurrent(binding, controller) }
                } catch (failure: Exception) {
                    if (failure is CancellationException || failure is InterruptedIOException) {
                        controller.throwIfCancelled()
                    }
                    if (failure !is AgentModelFailure || !failure.code.startsWith("PROVIDER_BROKER_")) {
                        if (!binding.isCurrent()) throw revoked()
                    }
                    throw failure
                }
            }
        } finally {
            runLease.close()
        }
    }

    companion object {
        private const val MAX_REQUEST_BYTES = 8 * 1024 * 1024
        private const val MAX_CREDENTIAL_CHARS = 16 * 1024
        private const val MIN_ECHO_TOKEN_CHARS = 8
        private const val MAX_JSON_DEPTH = 128
        private const val MAX_EMBEDDED_JSON_ECHO_DEPTH = 4
        private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
        private val pathSegment = Regex("[A-Za-z0-9_-][A-Za-z0-9._~:-]{0,127}")
        private val dnsName = Regex("(?=.{1,253}$)(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z](?:[a-z0-9-]{0,61}[a-z0-9])?")
        // A platform resolver may ignore interruption; bound worker count and fail closed without a queue.
        private val dnsWorkers = ThreadPoolExecutor(2, 2, 30, SECONDS, SynchronousQueue()) { work ->
            Thread(work, "provider-broker-dns").apply { isDaemon = true }
        }.apply { allowCoreThreadTimeOut(true) }

        val default = ProviderHttpsBroker()

        internal fun resolvePublicAddresses(host: String, resolver: Dns): List<InetAddress> {
            val task = FutureTask { resolver.lookup(host).toList() }
            try {
                dnsWorkers.execute(task)
                val addresses = task.get(5, SECONDS)
                if (addresses.isEmpty() || addresses.any { !isPublicAddress(it) }) {
                    throw brokerFailure("ADDRESS_DENIED", "Provider 域名未能只解析到允许的公网地址。")
                }
                return addresses
            } catch (_: TimeoutException) {
                throw brokerFailure("DNS_TIMEOUT", "Provider 域名解析超时。")
            } catch (_: RejectedExecutionException) {
                throw brokerFailure("DNS_BUSY", "Provider 域名解析资源正忙。")
            } catch (_: ExecutionException) {
                throw brokerFailure("DNS_FAILED", "Provider 域名解析失败。")
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                throw AgentRunCancelledException()
            } finally {
                task.cancel(true)
            }
        }

        internal fun pinnedDns(host: String, addresses: List<InetAddress>): Dns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> =
                if (hostname == host) addresses else throw UnknownHostException("Provider broker hostname mismatch")
        }

        private fun isAllocatedGlobalIpv6(firstWord: Int): Boolean =
            firstWord in 0x2000..0x3fff && firstWord != 0x2002

        private fun isSpecialIpv6(firstWord: Int, secondWord: Int, thirdWord: Int): Boolean =
            firstWord in 0xfc00..0xfdff ||
                firstWord in 0xfe80..0xfebf ||
                firstWord == 0x3fff ||
                firstWord == 0x2001 && secondWord < 0x0200 ||
                firstWord == 0x2001 && secondWord == 0x0db8 ||
                firstWord == 0x2620 && secondWord == 0x004f && thirdWord == 0x8000

        internal fun isPublicAddress(address: InetAddress): Boolean {
            if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress ||
                address.isSiteLocalAddress || address.isMulticastAddress
            ) return false
            val bytes = address.address.map { it.toInt() and 255 }
            val (a, b, c) = bytes
            return when (bytes.size) {
                4 -> !(a == 0 || a == 10 || a == 127 || a >= 224 || a == 100 && b in 64..127 ||
                    a == 169 && b == 254 || a == 172 && b in 16..31 || a == 192 &&
                    (b == 0 || b == 2 || b == 88 && c == 99 || b == 168 || b == 175 && c == 48) ||
                    a == 192 && b == 31 && c == 196 || a == 192 && b == 52 && c == 193 ||
                    a == 198 && (b in 18..19 || b == 51 && c == 100) || a == 203 && b == 0 && c == 113)
                16 -> {
                    val firstWord = (bytes[0] shl 8) or bytes[1]
                    val secondWord = (bytes[2] shl 8) or bytes[3]
                    val thirdWord = (bytes[4] shl 8) or bytes[5]
                    val fourthWord = (bytes[6] shl 8) or bytes[7]
                    isAllocatedGlobalIpv6(firstWord) && firstWord != 0x2002 &&
                        !isSpecialIpv6(firstWord, secondWord, thirdWord)
                }
                else -> false
            }
        }
    }
}

internal fun normalizeProviderAdapterBase(value: String): HttpUrl? = value.trim().toHttpUrlOrNull()?.takeIf {
    it.username.isEmpty() && it.password.isEmpty() && it.query == null && it.fragment == null
}

internal fun checkCurrent(binding: ProviderBrokerBinding, controller: AgentRunController) {
    controller.throwIfCancelled()
    if (!binding.isCurrent()) throw revoked()
}

internal fun brokerFailure(code: String, message: String) = AgentModelFailure("PROVIDER_BROKER_$code", false, message)

private fun revoked() = brokerFailure("OWNER_REVOKED", "Provider 插件的授权或激活代际已失效。")
