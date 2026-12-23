package io.github.mangi.eta.agent.mcp

import io.github.mangi.eta.agent.model.provider.AgentHttpClient
import io.github.mangi.eta.data.model.McpProtocolMode
import io.github.mangi.eta.data.model.McpServerSetting
import io.github.mangi.eta.data.model.McpToolDefinition
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong
import okhttp3.Call
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSource
import org.json.JSONObject

/**
 * 2024 版 HTTP+SSE 传输：先 GET 一条事件流，服务器用 `endpoint` 事件告知回话地址，
 * 之后所有请求 POST 到该地址，响应或者随 POST 直接返回，或者经事件流按 id 送达。
 *
 * 百度网盘官方 MCP 就是这一档：对同一个地址 POST 一律 405，只有 GET 才是事件流。
 * 与 [McpHttpClient] 共享工具解析、鉴权与 401 换一次令牌的语义，但协议头、会话和
 * 响应通道完全不同，所以单列一份实现。
 */
private data class TrackedMcpPost(val response: Response, val call: Call)

internal class McpSseClient(
    private val server: McpServerSetting,
    bearerToken: String?,
    private val customHeaders: Map<String, String> = emptyMap(),
    private val tokenRefresher: ((String?) -> String?)? = null,
    private val urlKeyValue: String? = null,
    private val followRedirects: Boolean = true,
    dns: Dns? = null,
    private val sameOriginEndpoints: Boolean = false,
) : McpClient {
    @Volatile
    private var bearerToken: String? = bearerToken

    private val streamUrl = validateMcpEndpoint(server.url)
        .withUrlKey(server.urlKeyParam, urlKeyValue)
    private val requestIds = AtomicLong(1)
    private val pending = ConcurrentHashMap<Long, CompletableFuture<JSONObject>>()
    private val postCalls = ConcurrentHashMap.newKeySet<Call>()
    private val connectLock = Any()
    private val initializeLock = Any()
    private val lifecycleLock = Any()

    /**
     * 事件流的长连接关掉总超时，但不能永远静默：半小时没有一行数据就认为连接已死，
     * 由 [onStreamEnded] 标记失败，下一次请求重新建流。
     */
    private val streamClient = AgentHttpClient.toolClient.newBuilder()
        .pinMcpConnection(dns)
        .followRedirects(followRedirects)
        .followSslRedirects(followRedirects)
        .connectTimeout(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .readTimeout(STREAM_IDLE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .callTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    /** POST 回话必须有终点：服务器不回包时不能把调用线程一直挂到进程结束。 */
    private val postClient = AgentHttpClient.toolClient.newBuilder()
        .pinMcpConnection(dns)
        .followRedirects(followRedirects)
        .followSslRedirects(followRedirects)
        .callTimeout(RESPONSE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .build()

    @Volatile
    private var messageUrl: HttpUrl? = null
    /** 是否已有后台线程在建立事件流；由 [connectLock] 保护，避免并发重复开流。 */
    private var connecting = false
    @Volatile
    private var endpointFailure: IOException? = null
    @Volatile
    private var endpointLatch = CountDownLatch(1)
    @Volatile
    private var streamCall: Call? = null
    @Volatile
    private var readerThread: Thread? = null
    @Volatile
    private var negotiatedVersion: String? = null
    @Volatile
    private var serverInstructions: String? = null
    @Volatile
    private var closed = false

    override fun discoverTools(): McpToolDiscovery {
        val version = ensureInitialized()
        val tools = McpToolParsing.collect { cursor ->
            val params = JSONObject()
            cursor?.let { params.put("cursor", it) }
            unwrapResult(request("tools/list", params))
        }
        return McpToolDiscovery(version, tools, cacheTtlMs = null, instructions = serverInstructions)
    }

    override fun callTool(tool: McpToolDefinition, arguments: JSONObject): JSONObject {
        ensureInitialized()
        return unwrapResult(
            request("tools/call", JSONObject().put("name", tool.name).put("arguments", arguments)),
        )
    }

    override fun close() {
        val call: Call?
        val posts: List<Call>
        val reader: Thread?
        synchronized(lifecycleLock) {
            if (closed) return
            closed = true
            call = streamCall
            streamCall = null
            posts = postCalls.toList()
            postCalls.clear()
            reader = readerThread
            readerThread = null
            messageUrl = null
            negotiatedVersion = null
            serverInstructions = null
        }
        endpointLatch.countDown()
        call?.cancel()
        posts.forEach(Call::cancel)
        failPending(IOException("MCP SSE 客户端已关闭"))
        reader?.join(READER_JOIN_MS)
    }

    private fun ensureInitialized(): String {
        synchronized(initializeLock) {
            negotiatedVersion?.let { return it }
            val result = unwrapResult(
                request(
                    "initialize",
                    JSONObject()
                        .put("protocolVersion", SSE_PROTOCOL_VERSION)
                        .put("capabilities", JSONObject())
                        .put(
                            "clientInfo",
                            JSONObject().put("name", MCP_CLIENT_NAME).put("version", MCP_CLIENT_VERSION),
                        ),
                ),
            )
            val version = result.optString("protocolVersion")
            require(version in SUPPORTED_MCP_LEGACY_VERSIONS) {
                "MCP 服务器返回了不支持的协议版本"
            }
            serverInstructions = normalizeMcpInstructions(result.opt("instructions") as? String)
            notification("notifications/initialized")
            negotiatedVersion = version
            return version
        }
    }

    private fun request(method: String, params: JSONObject): JSONObject {
        val id = requestIds.getAndIncrement()
        val message = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", id)
            .put("method", method)
            .put("params", params)
        val future = CompletableFuture<JSONObject>()
        pending[id] = future
        try {
            val inline = postMessage(message, expectedId = id)
            val response = inline ?: try {
                future.get(RESPONSE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            } catch (timeout: TimeoutException) {
                throw IOException("MCP SSE 响应超时")
            } catch (broken: ExecutionException) {
                throw (broken.cause as? IOException) ?: IOException(broken.cause?.message, broken.cause)
            }
            if (response.opt("id")?.toString() != id.toString()) {
                throw IOException("MCP 响应 id 不匹配")
            }
            response.optJSONObject("error")?.let { error ->
                throw McpJsonRpcException(
                    code = error.optInt("code"),
                    safeMessage = error.optString("message").take(MAX_ERROR_CHARS),
                )
            }
            return response
        } finally {
            pending.remove(id)
        }
    }

    private fun notification(method: String) {
        postMessage(
            JSONObject()
                .put("jsonrpc", "2.0")
                .put("method", method)
                .put("params", JSONObject()),
            expectedId = null,
        )
    }

    /** 回话地址由服务器的 `endpoint` 事件给出：多数是 `/message?sessionId=…` 这类相对路径。 */
    private fun ensureConnected() {
        require(server.protocolMode != McpProtocolMode.LATEST) {
            "SSE 传输不支持 ${McpProtocolMode.LATEST} 无状态协议"
        }
        val latch: CountDownLatch
        synchronized(connectLock) {
            check(!closed) { "MCP SSE 客户端已关闭" }
            if (messageUrl != null) return
            // 握手放到后台线程：不在锁里等 HTTP 响应头，服务器不回包时 close() 与等待方都不被拖住。
            if (!connecting) {
                connecting = true
                endpointFailure = null
                endpointLatch = CountDownLatch(1)
                Thread({
                    try {
                        openStream()
                    } catch (failure: Throwable) {
                        endpointFailure = failure as? IOException ?: IOException(failure.message, failure)
                        endpointLatch.countDown()
                    } finally {
                        synchronized(connectLock) { connecting = false }
                    }
                }, "eta-mcp-sse-connect").apply { isDaemon = true }.start()
            }
            latch = endpointLatch
        }
        if (!latch.await(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
            synchronized(lifecycleLock) { streamCall }?.cancel()
            throw IOException("MCP SSE 未在时限内给出 endpoint 事件")
        }
        endpointFailure?.let { throw it }
        if (messageUrl == null) {
            throw IOException(if (closed) "MCP SSE 客户端已关闭" else "MCP SSE 未给出 endpoint 事件")
        }
    }

    private fun registerStreamCall(call: Call) {
        synchronized(lifecycleLock) {
            if (closed) {
                call.cancel()
                throw IOException("MCP SSE 客户端已关闭")
            }
            streamCall = call
        }
    }

    private fun openStream() {
        fun build(): Request = Request.Builder()
            .url(streamUrl)
            .header("Accept", "text/event-stream")
            .header("Cache-Control", "no-cache")
            .applyAuthorization()
            .build()
        var call = streamClient.newCall(build())
        registerStreamCall(call)
        var response = call.execute()
        if (response.code == 401) {
            response.close()
            val refreshed = tokenRefresher?.invoke(bearerToken)?.takeIf { it.isNotBlank() }
            if (refreshed != null && refreshed != bearerToken) {
                bearerToken = refreshed
                call = streamClient.newCall(build())
                registerStreamCall(call)
                response = call.execute()
            }
        }
        if (!response.isSuccessful) {
            val code = response.code
            val summary = response.message.take(MAX_ERROR_CHARS).ifBlank { "HTTP $code" }
            response.close()
            throw McpHttpStatusException(code, summary)
        }
        if (!response.header("Content-Type").orEmpty().contains("text/event-stream", ignoreCase = true)) {
            response.close()
            throw IOException("MCP SSE 端点没有返回事件流")
        }
        val reader = Thread { readStream(response) }.apply {
            isDaemon = true
            name = "eta-mcp-sse-reader"
        }
        synchronized(lifecycleLock) {
            if (closed) {
                response.close()
                throw IOException("MCP SSE 客户端已关闭")
            }
            streamCall = call
            readerThread = reader
        }
        reader.start()
    }

    private fun readStream(response: Response) {
        val decoder = McpSseEventDecoder()
        val failure = try {
            val source = requireNotNull(response.body).source()
            // 上限按单个事件算：一条会话可能跑很多轮工具，累计字节迟早超过 1 MiB；
            // 心跳注释不携带数据，也不该把额度耗掉。
            var eventBytes = 0L
            while (true) {
                val line = source.readUtf8Line() ?: break
                val lineBytes = line.toByteArray().size + 1L
                require(lineBytes <= MAX_RESPONSE_BYTES) { "MCP SSE 事件超过大小限制" }
                if (line.startsWith("data:")) {
                    eventBytes += lineBytes
                    require(eventBytes <= MAX_RESPONSE_BYTES) { "MCP SSE 事件超过大小限制" }
                }
                val event = decoder.feed(line) ?: continue
                eventBytes = 0L
                when (event.name) {
                    "endpoint" -> onEndpointEvent(event.data)
                    else -> routeMessage(event.data)
                }
            }
            IOException("MCP SSE 连接已断开")
        } catch (broken: Throwable) {
            broken as? IOException ?: IOException(broken.message, broken)
        } finally {
            response.close()
        }
        onStreamEnded(failure)
    }

    private fun onEndpointEvent(raw: String) {
        val resolved = resolveMcpSseEndpoint(streamUrl, raw, sameOriginEndpoints)
        if (resolved == null) {
            endpointFailure = IOException("MCP SSE endpoint 无效")
            endpointLatch.countDown()
            return
        }
        messageUrl = resolved.withUrlKey(server.urlKeyParam, urlKeyValue)
        endpointLatch.countDown()
    }

    private fun routeMessage(data: String) {
        val json = runCatching { JSONObject(data) }.getOrNull() ?: return
        val id = json.opt("id")?.toString()?.toLongOrNull() ?: return
        pending.remove(id)?.complete(json)
    }

    private fun onStreamEnded(failure: IOException) {
        synchronized(lifecycleLock) {
            if (closed) return
            messageUrl = null
            streamCall = null
            readerThread = null
            negotiatedVersion = null
            serverInstructions = null
        }
        endpointFailure = failure
        endpointLatch.countDown()
        failPending(failure)
    }

    private fun failPending(failure: IOException) {
        val snapshot = pending.values.toList()
        pending.clear()
        snapshot.forEach { it.completeExceptionally(failure) }
    }

    private fun postMessage(message: JSONObject, expectedId: Long?): JSONObject? {
        ensureConnected()
        val target = requireNotNull(messageUrl) { "MCP SSE 尚未连上" }
        fun build(): Request = Request.Builder()
            .url(target)
            .post(message.toString().toRequestBody(JSON_MEDIA_TYPE))
            .header("Accept", "application/json, text/event-stream")
            .applyAuthorization()
            .build()
        val tracked = execute(::build)
        try {
            tracked.response.use {
                if (!it.isSuccessful) {
                    throw McpHttpStatusException(
                        code = it.code,
                        safeMessage = it.message.take(MAX_ERROR_CHARS).ifBlank { "HTTP ${it.code}" },
                    )
                }
                if (expectedId == null) return null
                if (it.header("Content-Type").orEmpty().contains("text/event-stream", ignoreCase = true)) {
                    return readInlineEvent(it, expectedId)
                }
                val text = readBounded(it.body.source()).trim()
                if (text.isEmpty()) return null
                return JSONObject(text)
            }
        } finally {
            postCalls.remove(tracked.call)
        }
    }

    private fun execute(build: () -> Request): TrackedMcpPost {
        val first = executeTracked(build)
        if (first.response.code != 401) return first
        first.response.close()
        postCalls.remove(first.call)
        val refreshed = tokenRefresher?.invoke(bearerToken)?.takeIf { it.isNotBlank() }
        if (refreshed == null || refreshed == bearerToken) {
            throw McpHttpStatusException(401, "Unauthorized")
        }
        bearerToken = refreshed
        return executeTracked(build)
    }

    private fun executeTracked(build: () -> Request): TrackedMcpPost {
        val call = postClient.newCall(build())
        synchronized(lifecycleLock) {
            if (closed) throw IOException("MCP SSE 客户端已关闭")
            postCalls.add(call)
        }
        return try {
            TrackedMcpPost(call.execute(), call)
        } catch (failure: Throwable) {
            postCalls.remove(call)
            throw failure
        }
    }

    private fun readInlineEvent(response: Response, expectedId: Long): JSONObject? {
        val decoder = McpSseEventDecoder()
        val source = response.body.source()
        var totalBytes = 0L
        while (true) {
            val line = source.readUtf8Line() ?: break
            totalBytes += line.toByteArray().size + 1L
            require(totalBytes <= MAX_RESPONSE_BYTES) { "MCP 响应超过大小限制" }
            val event = decoder.feed(line) ?: continue
            val json = runCatching { JSONObject(event.data) }.getOrNull() ?: continue
            if (json.opt("id")?.toString() == expectedId.toString()) return json
        }
        return null
    }

    private fun readBounded(source: BufferedSource): String {
        val bytes = source.use { input ->
            val buffer = okio.Buffer()
            while (buffer.size <= MAX_RESPONSE_BYTES) {
                val read = input.read(
                    buffer,
                    minOf(8_192L, MAX_RESPONSE_BYTES + 1L - buffer.size),
                )
                if (read == -1L) break
            }
            buffer.readByteArray()
        }
        require(bytes.size <= MAX_RESPONSE_BYTES) { "MCP 响应超过大小限制" }
        return bytes.toString(Charsets.UTF_8)
    }

    private fun Request.Builder.applyAuthorization(): Request.Builder = apply {
        bearerToken?.trim()?.takeIf { it.isNotBlank() }?.let { token ->
            header("Authorization", "Bearer $token")
        }
        McpCustomHeaders.apply(this, customHeaders)
    }

    private fun unwrapResult(response: JSONObject): JSONObject =
        response.optJSONObject("result") ?: error("MCP 响应缺少 result")

    private companion object {
        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        const val SSE_PROTOCOL_VERSION = "2024-11-05"
        const val CONNECT_TIMEOUT_MS = 30_000L
        const val RESPONSE_TIMEOUT_MS = 300_000L
        const val STREAM_IDLE_TIMEOUT_MS = 30 * 60_000L
        const val READER_JOIN_MS = 2_000L
        /** 与 HTTP 传输保持一致，取更宽松的 8 MiB。 */
        const val MAX_RESPONSE_BYTES = 8L * 1024 * 1024
        const val MAX_ERROR_CHARS = 200
    }
}

/** 一个 SSE 事件：事件名可省略（省略即默认的 `message`），数据允许由多行 `data:` 拼成。 */
internal data class McpSseEvent(val name: String?, val data: String)

/**
 * `endpoint` 事件给的是相对路径（`/message?sessionId=…`），按事件流地址解析；绝对地址仅接受同源。
 * 空值、跨源目标或解析失败返回 null，由调用方判失败。
 */
internal fun resolveMcpSseEndpoint(base: HttpUrl, raw: String, sameOriginOnly: Boolean = false): HttpUrl? {
    val trimmed = raw.trim()
    val resolved = if (trimmed.isEmpty()) null else base.resolve(trimmed)
    return resolved?.takeIf {
        !sameOriginOnly || it.scheme == base.scheme && it.host == base.host && it.port == base.port
    }
}

/**
 * 逐行喂入的 SSE 解码器：空行分派事件，`:` 开头是注释，其余字段只认 `event` 与 `data`。
 *
 * 单独拆出来只为可测：真机链路依赖长连接，解析规则没法靠联网反复试。
 */
internal class McpSseEventDecoder {
    private val data = StringBuilder()
    private var name: String? = null

    fun feed(line: String): McpSseEvent? {
        if (line.isEmpty()) {
            if (name == null && data.isEmpty()) return null
            val event = McpSseEvent(name, data.toString())
            name = null
            data.setLength(0)
            return event
        }
        if (line.startsWith(":")) return null
        val separator = line.indexOf(':')
        val field = if (separator < 0) line else line.substring(0, separator)
        var value = if (separator < 0) "" else line.substring(separator + 1)
        if (value.startsWith(" ")) value = value.substring(1)
        when (field) {
            "event" -> name = value
            "data" -> {
                if (data.isNotEmpty()) data.append('\n')
                data.append(value)
            }
        }
        return null
    }
}