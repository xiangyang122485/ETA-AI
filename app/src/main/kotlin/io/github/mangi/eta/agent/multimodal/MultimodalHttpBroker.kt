package io.github.mangi.eta.agent.multimodal

import io.github.mangi.eta.agent.model.provider.AgentHttpClient
import io.github.mangi.eta.kernel.EtaHostRpc
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import okhttp3.Call
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSource
import org.json.JSONArray
import org.json.JSONObject

/** 宿主 HTTP broker 收到的单次请求（已完成格式与安全校验）。 */
internal data class BrokerHttpRequest(
    val method: String,
    val url: HttpUrl,
    val headers: List<Pair<String, String>>,
    val body: ByteArray?,
)

/** 宿主 HTTP broker 返回给脚本之前的原始响应。 */
internal data class BrokerHttpResponse(
    val status: Int,
    val contentType: String,
    val body: ByteArray,
)

internal fun interface MultimodalHttpTransport {
    fun execute(request: BrokerHttpRequest, isCancelled: () -> Boolean): BrokerHttpResponse
}

internal class BrokerHttpCancelledException : IOException("cancelled")

internal class BrokerHttpResponseTooLargeException : IOException("response too large")

/**
 * 多模态服务商插件专用 HTTP broker。
 *
 * 脚本通过 `hostCall("http.request", {...})` 发起受限请求，由宿主统一完成：
 * - 只允许 HTTPS 443 端口、拒绝 URL 内嵌账号密码；
 * - DNS 解析结果必须全部是公网单播地址，阻断 localhost、私网、链路本地、云元数据等目标；
 * - 不跟随重定向，禁止覆盖 Host/Content-Length/Connection 等传输层请求头；
 * - 请求体、请求头、响应体、等待时间都有上限；
 * - 返回给脚本的正文最多 1 MiB，隔离进程 hostCall 结果上限已同步放宽到 4 MiB。
 *
 * 返回与宿主 RPC 一致的 JSON 信封：成功为 `{"ok":true,"result":{"status":..,"contentType":..,"body":".."}}`，
 * 失败为 `{"ok":false,"error":{"code":..,"message":..}}`。HTTP 4xx/5xx 仍算传输成功，由脚本按 `status` 处理。
 */
internal object MultimodalHttpBroker {
    const val METHOD_NAME = "http.request"
    const val METHOD_STREAM_OPEN = "http.stream.open"
    const val METHOD_STREAM_READ = "http.stream.read"
    const val METHOD_STREAM_CLOSE = "http.stream.close"
    const val MAX_PAYLOAD_BYTES = 1024 * 1024
    const val MAX_URL_LENGTH = 8192
    const val MAX_HEADERS = 48
    const val MAX_HEADER_NAME_CHARS = 64
    const val MAX_HEADER_VALUE_BYTES = 4096
    const val MAX_HEADER_TOTAL_BYTES = 16384
    const val MAX_REQUEST_BODY_BYTES = 1024 * 1024
    const val MAX_AUDIO_UPLOAD_BYTES = 16 * 1024 * 1024
    const val MAX_DOCUMENT_UPLOAD_BYTES = 32 * 1024 * 1024
    const val MAX_RESPONSE_BYTES = 1024 * 1024
    const val MAX_RESULT_BYTES = 4 * 1024 * 1024
    const val MAX_STREAM_CHUNK_BYTES = 1024 * 1024
    const val MAX_STREAMS_PER_OWNER = 16
    const val MAX_STREAM_IDLE_MS = 5 * 60 * 1000L
    const val MAX_STREAM_LIFETIME_MS = 15 * 60 * 1000L
    const val MAX_DELAY_MS = 30_000
    const val MAX_RESPONSE_PREVIEW = 300

    private val ALLOWED_METHODS = setOf("GET", "POST", "PUT", "PATCH", "DELETE")
    private val FIELD_NAME_PATTERN = Regex("^[A-Za-z0-9._-]{1,64}$")
    private val CONTENT_TYPE_PATTERN = Regex("^[a-z0-9.+-]{1,40}/[a-z0-9.+-]{1,80}$")
    private val HEADER_NAME_PATTERN = Regex("^[A-Za-z0-9!#$%&'*+.^_`|~-]{1,64}$")
    private val BLOCKED_HEADERS = setOf(
        "host",
        "content-length",
        "connection",
        "transfer-encoding",
        "upgrade",
        "proxy-authorization",
        "proxy-connection",
        "te",
        "trailer",
        "keep-alive",
        "expect",
        "accept-encoding",
    )
    private val BLOCKED_HOST_SUFFIXES = listOf(
        ".localhost",
        ".local",
        ".internal",
        ".home.arpa",
    )
    private val BLOCKED_HOSTS = setOf("localhost", "metadata.google.internal")

    private class BrokerException(val code: String, override val message: String) : Exception(message)

    private class ActiveHttpStream(
        val ownerId: String,
        val generation: Long,
        val call: Call,
        val response: Response,
        val source: BufferedSource?,
    ) {
        val createdAt: Long = System.currentTimeMillis()
        @Volatile var lastUsedAt: Long = createdAt
        @Volatile var closed: Boolean = false

        fun closeQuietly() {
            if (closed) return
            closed = true
            runCatching { source?.close() }
            runCatching { response.close() }
            runCatching { call.cancel() }
        }
    }

    private val activeStreams = ConcurrentHashMap<String, ActiveHttpStream>()

    private fun failure(code: String, message: String): String = EtaHostRpc.failure(code, message)

    /**
     * 执行一次 broker 请求。参数默认值用于生产环境，测试可注入假的 DNS 解析与传输层。
     */
    fun request(
        payloadJson: String,
        isCancelled: () -> Boolean,
        resolver: (String) -> List<InetAddress> = ::resolveHostAddresses,
        transport: MultimodalHttpTransport = OkHttpTransport,
        sleeper: (Long, () -> Boolean) -> Unit = ::sleepCancellable,
        audioResolver: (String) -> ByteArray? = { null },
    ): String = try {
        if (payloadJson.toByteArray(Charsets.UTF_8).size > MAX_PAYLOAD_BYTES) {
            throw BrokerException("HTTP_PAYLOAD_TOO_LARGE", "HTTP 请求参数超过 1 MiB 限制")
        }
        if (isCancelled()) throw BrokerHttpCancelledException()
        val payload = runCatching { JSONObject(payloadJson) }.getOrNull()
            ?: throw BrokerException("HTTP_PAYLOAD_INVALID", "HTTP 请求参数必须是 JSON 对象")
        val method = payload.optString("method").trim().uppercase().ifEmpty { "GET" }
        if (method !in ALLOWED_METHODS) {
            throw BrokerException("HTTP_METHOD_INVALID", "不支持的 HTTP 方法：$method")
        }
        val rawUrl = payload.optString("url").trim()
        val url = validateUrl(rawUrl)
        val lookupHost = url.host.removePrefix("[").removeSuffix("]").lowercase().trimEnd('.')
        val literalAddress = parseLiteralAddress(lookupHost)
        if (literalAddress != null && !isPublicAddress(literalAddress)) {
            throw BrokerException("HTTP_URL_BLOCKED", "IP 字面量不是公网地址，已拒绝访问")
        }
        val addresses = try {
            resolver(lookupHost)
        } catch (blocked: BrokerException) {
            throw blocked
        } catch (failure: Throwable) {
            throw BrokerException("HTTP_HOST_UNRESOLVABLE", "无法解析目标主机：$lookupHost")
        }
        if (addresses.isEmpty() || addresses.any { !isPublicAddress(it) }) {
            throw BrokerException("HTTP_URL_BLOCKED", "目标地址不是公网地址，已拒绝访问")
        }
        var headers = parseHeaders(payload.optJSONObject("headers"))
        val uploadBody = parseUploadBody(payload, audioResolver)
        val body = if (uploadBody != null) {
            headers = headers.filterNot { it.first.equals("Content-Type", ignoreCase = true) } +
                ("Content-Type" to uploadBody.second)
            uploadBody.first
        } else {
            parseBody(payload, method)
        }
        val delayMs = parseDelay(payload)
        if (delayMs > 0) sleeper(delayMs.toLong(), isCancelled)
        if (isCancelled()) throw BrokerHttpCancelledException()
        val response = transport.execute(
            BrokerHttpRequest(method = method, url = url, headers = headers, body = body),
            isCancelled,
        )
        if (isCancelled()) throw BrokerHttpCancelledException()
        if (response.body.size > MAX_RESPONSE_BYTES) {
            throw BrokerException("HTTP_RESPONSE_TOO_LARGE", "响应内容超过 1 MiB 限制")
        }
        val text = runCatching { String(response.body, Charsets.UTF_8) }.getOrElse {
            throw BrokerException("HTTP_RESPONSE_INVALID", "响应内容无法解码为 UTF-8 文本")
        }
        val result = JSONObject()
            .put("status", response.status)
            .put("contentType", response.contentType.substringBefore(';').trim().lowercase().take(120))
            .put("body", text)
        val envelope = EtaHostRpc.success(result)
        if (envelope.toByteArray(Charsets.UTF_8).size > MAX_RESULT_BYTES) {
            throw BrokerException("HTTP_RESULT_TOO_LARGE", "响应内容转义后超过 4 MiB 限制")
        }
        envelope
    } catch (cancelled: BrokerHttpCancelledException) {
        failure("HTTP_CANCELLED", "HTTP 请求已取消")
    } catch (tooLarge: BrokerHttpResponseTooLargeException) {
        failure("HTTP_RESPONSE_TOO_LARGE", "响应内容超过 1 MiB 限制")
    } catch (broker: BrokerException) {
        failure(broker.code, broker.message)
    } catch (failure: IOException) {
        failure("HTTP_REQUEST_FAILED", "HTTP 请求失败：${failure.message.orEmpty().take(200).ifBlank { "网络异常" }}")
    } catch (failure: Throwable) {
        failure("HTTP_REQUEST_FAILED", "HTTP 请求失败：${failure.message.orEmpty().take(200).ifBlank { failure.javaClass.simpleName }}")
    }

    /**
     * 流式 HTTP：open 建立长连接并返回句柄，read 分块读取 base64 字节，close 释放。
     *
     * 流按 owner + generation 隔离，最多保留 16 条；空闲 5 分钟或总寿命 15 分钟自动回收。
     * 返回 base64 是为了让 V8 侧 Buffer.concat 后统一 UTF-8 解码，避免多字节字符跨块截断。
     */
    fun handleStream(
        ownerId: String,
        generation: Long,
        method: String,
        payloadJson: String,
        isCancelled: () -> Boolean = { false },
    ): String = try {
        if (payloadJson.toByteArray(Charsets.UTF_8).size > MAX_PAYLOAD_BYTES) {
            throw BrokerException("HTTP_PAYLOAD_TOO_LARGE", "HTTP 请求参数超过 1 MiB 限制")
        }
        sweepStreams()
        val payload = runCatching { JSONObject(payloadJson) }.getOrNull()
            ?: throw BrokerException("HTTP_PAYLOAD_INVALID", "HTTP 请求参数必须是 JSON 对象")
        val result = when (method) {
            METHOD_STREAM_OPEN -> openStream(ownerId, generation, payload, isCancelled)
            METHOD_STREAM_READ -> readStream(ownerId, generation, payload)
            METHOD_STREAM_CLOSE -> closeStream(ownerId, generation, payload)
            else -> throw BrokerException("HTTP_METHOD_INVALID", "不支持的流式 HTTP 操作")
        }
        val envelope = EtaHostRpc.success(result)
        if (envelope.toByteArray(Charsets.UTF_8).size > MAX_RESULT_BYTES) {
            throw BrokerException("HTTP_RESULT_TOO_LARGE", "流式响应分块超过结果上限")
        }
        envelope
    } catch (cancelled: BrokerHttpCancelledException) {
        failure("HTTP_CANCELLED", "HTTP 请求已取消")
    } catch (broker: BrokerException) {
        failure(broker.code, broker.message)
    } catch (failure: IOException) {
        failure("HTTP_REQUEST_FAILED", "HTTP 请求失败：${failure.message.orEmpty().take(200).ifBlank { "网络异常" }}")
    } catch (failure: Throwable) {
        failure("HTTP_REQUEST_FAILED", "HTTP 请求失败：${failure.message.orEmpty().take(200).ifBlank { failure.javaClass.simpleName }}")
    }

    private fun openStream(
        ownerId: String,
        generation: Long,
        payload: JSONObject,
        isCancelled: () -> Boolean,
    ): JSONObject {
        if (isCancelled()) throw BrokerHttpCancelledException()
        val method = payload.optString("method").trim().uppercase().ifEmpty { "GET" }
        if (method !in ALLOWED_METHODS) {
            throw BrokerException("HTTP_METHOD_INVALID", "不支持的 HTTP 方法：$method")
        }
        val rawUrl = payload.optString("url").trim()
        val url = validateUrl(rawUrl)
        val lookupHost = url.host.removePrefix("[").removeSuffix("]").lowercase().trimEnd('.')
        val literalAddress = parseLiteralAddress(lookupHost)
        if (literalAddress != null && !isPublicAddress(literalAddress)) {
            throw BrokerException("HTTP_URL_BLOCKED", "IP 字面量不是公网地址，已拒绝访问")
        }
        val addresses = try {
            resolveHostAddresses(lookupHost)
        } catch (failure: Throwable) {
            throw BrokerException("HTTP_HOST_UNRESOLVABLE", "无法解析目标主机：$lookupHost")
        }
        if (addresses.isEmpty() || addresses.any { !isPublicAddress(it) }) {
            throw BrokerException("HTTP_URL_BLOCKED", "目标地址不是公网地址，已拒绝访问")
        }
        var headers = parseHeaders(payload.optJSONObject("headers"))
        val uploadBody = parseUploadBody(payload) { null }
        val body = if (uploadBody != null) {
            headers = headers.filterNot { it.first.equals("Content-Type", ignoreCase = true) } +
                ("Content-Type" to uploadBody.second)
            uploadBody.first
        } else {
            parseBody(payload, method)
        }
        val delayMs = parseDelay(payload)
        if (delayMs > 0) sleepCancellable(delayMs.toLong(), isCancelled)
        if (isCancelled()) throw BrokerHttpCancelledException()
        val activeForOwner = activeStreams.values.count { it.ownerId == ownerId && !it.closed }
        if (activeForOwner >= MAX_STREAMS_PER_OWNER) {
            throw BrokerException("HTTP_STREAM_LIMIT", "单个插件最多同时保留 $MAX_STREAMS_PER_OWNER 条流式请求，请先 close")
        }
        val reqBuilder = Request.Builder().url(url)
        headers.forEach { (name, value) -> reqBuilder.header(name, value) }
        if (method == "GET") {
            reqBuilder.get()
        } else {
            reqBuilder.method(method, (body ?: ByteArray(0)).toRequestBody(null))
        }
        val call = StreamingOkHttpTransport.newCall(reqBuilder.build())
        val response = try {
            call.execute()
        } catch (failure: IOException) {
            call.cancel()
            throw failure
        }
        val bodyObj = response.body
        if (bodyObj == null) {
            runCatching { response.close() }
            call.cancel()
            throw BrokerException("HTTP_RESPONSE_INVALID", "目标服务器没有返回响应体")
        }
        val stream = ActiveHttpStream(ownerId, generation, call, response, bodyObj.source())
        val handle = UUID.randomUUID().toString()
        activeStreams[handle] = stream
        return JSONObject()
            .put("handle", handle)
            .put("status", response.code)
            .put("contentType", response.header("Content-Type").orEmpty().substringBefore(';').trim().lowercase().take(120))
            .put("contentLength", bodyObj.contentLength())
    }

    private fun readStream(ownerId: String, generation: Long, payload: JSONObject): JSONObject {
        val handle = payload.optString("handle").trim()
        if (handle.isEmpty() || handle.length > 128) {
            throw BrokerException("HTTP_STREAM_INVALID", "stream handle 不合法")
        }
        val stream = activeStreams[handle]
        if (stream == null || stream.closed || stream.ownerId != ownerId || stream.generation != generation) {
            throw BrokerException("HTTP_STREAM_NOT_FOUND", "流式请求不存在或已失效")
        }
        val now = System.currentTimeMillis()
        if (now - stream.lastUsedAt > MAX_STREAM_IDLE_MS || now - stream.createdAt > MAX_STREAM_LIFETIME_MS) {
            activeStreams.remove(handle, stream)
            stream.closeQuietly()
            throw BrokerException("HTTP_STREAM_EXPIRED", "流式请求长时间未读取，已自动关闭")
        }
        val source = stream.source
        if (source == null) {
            activeStreams.remove(handle, stream)
            stream.closeQuietly()
            return JSONObject().put("done", true).put("bytes", 0).put("base64", "")
        }
        val requested = if (payload.has("maxBytes") && !payload.isNull("maxBytes")) {
            val raw = payload.opt("maxBytes")
            if (raw !is Number) throw BrokerException("HTTP_STREAM_INVALID", "maxBytes 必须是整数")
            val value = raw.toDouble()
            if (value.isNaN() || value != value.toLong().toDouble()) {
                throw BrokerException("HTTP_STREAM_INVALID", "maxBytes 必须是整数")
            }
            value.toInt().coerceIn(1, MAX_STREAM_CHUNK_BYTES)
        } else {
            256 * 1024
        }
        val buffer = ByteArray(requested)
        val count = try {
            source.read(buffer, 0, requested)
        } catch (failure: IOException) {
            activeStreams.remove(handle, stream)
            stream.closeQuietly()
            throw BrokerException("HTTP_REQUEST_FAILED", "读取流式响应失败：${failure.message.orEmpty().take(160)}")
        }
        stream.lastUsedAt = System.currentTimeMillis()
        if (count <= 0) {
            activeStreams.remove(handle, stream)
            stream.closeQuietly()
            return JSONObject().put("done", true).put("bytes", 0).put("base64", "")
        }
        val chunk = buffer.copyOf(count)
        return JSONObject()
            .put("done", false)
            .put("bytes", count)
            .put("base64", Base64.getEncoder().encodeToString(chunk))
    }

    private fun closeStream(ownerId: String, generation: Long, payload: JSONObject): JSONObject {
        val handle = payload.optString("handle").trim()
        val stream = activeStreams[handle]
        if (stream == null || stream.ownerId != ownerId || stream.generation != generation) {
            return JSONObject().put("closed", true).put("found", false)
        }
        activeStreams.remove(handle, stream)
        stream.closeQuietly()
        return JSONObject().put("closed", true).put("found", true)
    }

    private fun sweepStreams() {
        val now = System.currentTimeMillis()
        val iterator = activeStreams.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            val stream = entry.value
            if (stream.closed || now - stream.lastUsedAt > MAX_STREAM_IDLE_MS || now - stream.createdAt > MAX_STREAM_LIFETIME_MS) {
                iterator.remove()
                stream.closeQuietly()
            }
        }
    }

    private fun validateUrl(rawUrl: String): HttpUrl {
        if (rawUrl.isEmpty() || rawUrl.length > MAX_URL_LENGTH) {
            throw BrokerException("HTTP_URL_INVALID", "URL 长度必须在 1–4096 字符之间")
        }
        val url = rawUrl.toHttpUrlOrNull()
            ?: throw BrokerException("HTTP_URL_INVALID", "URL 格式不合法")
        if (!url.isHttps) throw BrokerException("HTTP_URL_INVALID", "只允许 HTTPS 地址")
        if (url.port != 443) throw BrokerException("HTTP_URL_INVALID", "只允许 HTTPS 默认 443 端口")
        if (url.username.isNotEmpty() || url.password.isNotEmpty()) {
            throw BrokerException("HTTP_URL_INVALID", "URL 不能包含账号或密码")
        }
        val host = url.host.removePrefix("[").removeSuffix("]").lowercase().trimEnd('.')
        if (host.isBlank() || host.contains('%') || host in BLOCKED_HOSTS ||
            BLOCKED_HOST_SUFFIXES.any { host.endsWith(it) }
        ) {
            throw BrokerException("HTTP_URL_BLOCKED", "不支持的目标主机：${url.host}")
        }
        return url
    }

    private fun parseHeaders(raw: JSONObject?): List<Pair<String, String>> {
        if (raw == null) return emptyList()
        if (raw.length() > MAX_HEADERS) {
            throw BrokerException("HTTP_HEADER_INVALID", "请求头数量超过 $MAX_HEADERS 个限制")
        }
        val seen = mutableSetOf<String>()
        var totalBytes = 0
        val result = ArrayList<Pair<String, String>>(raw.length())
        val keys = raw.keys()
        while (keys.hasNext()) {
            val name = keys.next()
            if (!HEADER_NAME_PATTERN.matches(name)) {
                throw BrokerException("HTTP_HEADER_INVALID", "请求头名称不合法：${name.take(64)}")
            }
            val lower = name.lowercase()
            if (lower in BLOCKED_HEADERS) {
                throw BrokerException("HTTP_HEADER_INVALID", "请求头 $name 由宿主管理，插件不能设置")
            }
            if (!seen.add(lower)) {
                throw BrokerException("HTTP_HEADER_INVALID", "请求头重复：$name")
            }
            val value = raw.opt(name)
            if (value !is String) {
                throw BrokerException("HTTP_HEADER_INVALID", "请求头 $name 的值必须是字符串")
            }
            if (value.any { it == '\r' || it == '\n' || it == '\u0000' }) {
                throw BrokerException("HTTP_HEADER_INVALID", "请求头 $name 包含非法控制字符")
            }
            val valueBytes = value.toByteArray(Charsets.UTF_8).size
            if (valueBytes > MAX_HEADER_VALUE_BYTES) {
                throw BrokerException("HTTP_HEADER_INVALID", "请求头 $name 的值超过 2048 字节限制")
            }
            totalBytes += name.length + valueBytes
            if (totalBytes > MAX_HEADER_TOTAL_BYTES) {
                throw BrokerException("HTTP_HEADER_INVALID", "请求头总量超过 8 KiB 限制")
            }
            result += name to value
        }
        return result
    }

    /**
     * 插件的一次性二进制句柄上传：`audio` 用于语音识别 WAV，`document` 用于知识库导入文件。
     * 两者互斥，且不能与 `body` 同时使用；宿主负责解析句柄并把字节组装成 multipart 文件字段，
     * 避免大音频/文档走 JSON/base64 与 128 KiB 请求体限制。
     */
    private fun parseUploadBody(payload: JSONObject, resolver: (String) -> ByteArray?): Pair<ByteArray, String>? {
        val hasAudio = payload.has("audio") && !payload.isNull("audio")
        val hasDocument = payload.has("document") && !payload.isNull("document")
        if (!hasAudio && !hasDocument) return null
        if (hasAudio && hasDocument) {
            throw BrokerException("HTTP_UPLOAD_INVALID", "audio 与 document 不能同时使用")
        }
        val kind = if (hasAudio) "audio" else "document"
        val prefix = if (hasAudio) "HTTP_AUDIO" else "HTTP_DOCUMENT"
        val label = if (hasAudio) "音频" else "文件"
        val unknownCode = if (hasAudio) "HTTP_AUDIO_INVALID" else "HTTP_UPLOAD_INVALID"
        if (payload.has("body") && !payload.isNull("body")) {
            throw BrokerException(if (hasAudio) "HTTP_AUDIO_INVALID" else "HTTP_UPLOAD_INVALID", "$kind 与 body 不能同时使用")
        }
        val raw = payload.opt(kind) as? JSONObject
            ?: throw BrokerException(if (hasAudio) "HTTP_AUDIO_INVALID" else "HTTP_UPLOAD_INVALID", "$kind 必须是 JSON 对象")
        val handle = raw.optString("handle").trim()
        if (handle.isEmpty() || handle.length > 128) {
            throw BrokerException(unknownCode, "${label}句柄无效")
        }
        val bytes = resolver(handle)
            ?: throw BrokerException(unknownCode, "${label}句柄无效或已过期")
        val maxBytes = if (hasAudio) MAX_AUDIO_UPLOAD_BYTES else MAX_DOCUMENT_UPLOAD_BYTES
        if (bytes.isEmpty() || bytes.size > maxBytes) {
            throw BrokerException("${prefix}_TOO_LARGE", "${label}大小超过限制")
        }
        val field = raw.optString("field", "file").trim()
        if (!FIELD_NAME_PATTERN.matches(field)) {
            throw BrokerException("${prefix}_INVALID", "${label}字段名不合法")
        }
        val filename = raw.optString("filename", if (hasAudio) "speech.wav" else "document.bin").trim()
        if (!FIELD_NAME_PATTERN.matches(filename)) {
            throw BrokerException("${prefix}_INVALID", "${label}文件名不合法")
        }
        val contentType = raw.optString("contentType", if (hasAudio) "audio/wav" else "application/octet-stream").trim().lowercase()
        if (!CONTENT_TYPE_PATTERN.matches(contentType)) {
            throw BrokerException("${prefix}_INVALID", "${label} MIME 类型不合法")
        }
        val fields = raw.optJSONObject("fields")
        if (fields != null && fields.length() > 16) {
            throw BrokerException("${prefix}_INVALID", "附加上传字段超过 16 个")
        }
        val boundary = "----EtaUpload" + UUID.randomUUID().toString().replace("-", "")
        val out = ByteArrayOutputStream()
        fun writeText(text: String) {
            out.write(text.toByteArray(Charsets.UTF_8))
        }
        if (fields != null) {
            val keys = fields.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                if (!FIELD_NAME_PATTERN.matches(key)) {
                    throw BrokerException("${prefix}_INVALID", "上传字段名不合法：${key.take(40)}")
                }
                val value = when (val item = fields.opt(key)) {
                    is String -> item
                    is Number, is Boolean -> item.toString()
                    else -> throw BrokerException("${prefix}_INVALID", "上传字段 $key 必须是字符串或数字")
                }
                if (value.length > 2048 || value.any { it == '\r' || it == '\n' || it == '\u0000' }) {
                    throw BrokerException("${prefix}_INVALID", "上传字段 $key 内容不合法")
                }
                writeText("--$boundary\r\nContent-Disposition: form-data; name=\"$key\"\r\n\r\n$value\r\n")
            }
        }
        writeText("--$boundary\r\nContent-Disposition: form-data; name=\"$field\"; filename=\"$filename\"\r\n")
        writeText("Content-Type: $contentType\r\n\r\n")
        out.write(bytes)
        writeText("\r\n--$boundary--\r\n")
        return out.toByteArray() to "multipart/form-data; boundary=$boundary"
    }

    private fun parseBody(payload: JSONObject, method: String): ByteArray? {
        if (!payload.has("body") || payload.isNull("body")) return null
        val raw = payload.opt("body")
        val bytes = when (raw) {
            is String -> raw.toByteArray(Charsets.UTF_8)
            is JSONObject -> raw.toString().toByteArray(Charsets.UTF_8)
            is JSONArray -> raw.toString().toByteArray(Charsets.UTF_8)
            else -> throw BrokerException("HTTP_BODY_INVALID", "body 必须是字符串或 JSON 对象/数组")
        }
        if (bytes.size > MAX_REQUEST_BODY_BYTES) {
            throw BrokerException("HTTP_BODY_TOO_LARGE", "请求体超过 128 KiB 限制")
        }
        if (method == "GET" && bytes.isNotEmpty()) {
            throw BrokerException("HTTP_BODY_INVALID", "GET 请求不能携带请求体")
        }
        return bytes
    }

    private fun parseDelay(payload: JSONObject): Int {
        if (!payload.has("delayMs") || payload.isNull("delayMs")) return 0
        val raw = payload.opt("delayMs")
        if (raw !is Number) throw BrokerException("HTTP_DELAY_INVALID", "delayMs 必须是 0–10000 的整数")
        val value = raw.toDouble()
        if (value.isNaN() || value != value.toInt().toDouble() || value < 0 || value > MAX_DELAY_MS) {
            throw BrokerException("HTTP_DELAY_INVALID", "delayMs 必须是 0–10000 的整数")
        }
        return value.toInt()
    }

    private fun sleepCancellable(ms: Long, isCancelled: () -> Boolean) {
        val deadline = System.nanoTime() + ms * 1_000_000L
        while (true) {
            if (isCancelled()) throw BrokerHttpCancelledException()
            val remainingMs = (deadline - System.nanoTime()) / 1_000_000L
            if (remainingMs <= 0) return
            try {
                Thread.sleep(minOf(remainingMs, 100L))
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                throw BrokerHttpCancelledException()
            }
        }
    }

    private fun resolveHostAddresses(host: String): List<InetAddress> = InetAddress.getAllByName(host).toList()

    /** IP 字面量不交给可注入的解析器决定，必须在进入 DNS 之前就完成公网校验。 */
    private fun parseLiteralAddress(host: String): InetAddress? {
        val looksLikeIpv4 = host.matches(Regex("^\\d{1,3}(\\.\\d{1,3}){3}$"))
        if (!looksLikeIpv4 && !host.contains(':')) return null
        return runCatching { InetAddress.getByName(host) }.getOrNull()
    }

    /** 生产环境 DNS 解析：任何非公网解析结果都会拒绝，并由 OkHttp 的 Dns 复用同一判定。 */
    fun resolvePublicAddresses(host: String): List<InetAddress> {
        val addresses = InetAddress.getAllByName(host).toList()
        if (addresses.isEmpty() || addresses.any { !isPublicAddress(it) }) {
            throw UnknownHostException("非公网地址被拒绝：$host")
        }
        return addresses
    }

    fun isPublicAddress(address: InetAddress): Boolean {
        if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress ||
            address.isSiteLocalAddress || address.isMulticastAddress
        ) {
            return false
        }
        val bytes = address.address
        return when (address) {
            is Inet4Address -> isPublicIpv4(bytes)
            is Inet6Address -> isPublicIpv6(bytes)
            else -> false
        }
    }

    private fun isPublicIpv4(bytes: ByteArray): Boolean {
        if (bytes.size != 4) return false
        val a = bytes[0].toInt() and 0xff
        val b = bytes[1].toInt() and 0xff
        val c = bytes[2].toInt() and 0xff
        val d = bytes[3].toInt() and 0xff
        if (a == 0 || a == 10 || a == 127) return false
        if (a == 100 && b in 64..127) return false
        if (a == 169 && b == 254) return false
        if (a == 172 && b in 16..31) return false
        if (a == 192 && b == 168) return false
        if (a == 192 && b == 0 && (c == 0 || c == 2)) return false
        if (a == 192 && b == 0 && c == 170) return false
        if (a == 192 && b == 88 && c == 99) return false
        if (a == 198 && (b == 18 || b == 19)) return false
        if (a == 198 && b == 51 && c == 100) return false
        if (a == 203 && b == 0 && c == 113) return false
        if (a >= 224) return false
        if (a == 255 && b == 255 && c == 255 && d == 255) return false
        return true
    }

    private fun isPublicIpv6(bytes: ByteArray): Boolean {
        if (bytes.size != 16) return false
        val b0 = bytes[0].toInt() and 0xff
        val b1 = bytes[1].toInt() and 0xff
        if (b0 == 0xff) return false
        if (b0 == 0xfe && (b1 and 0xc0) == 0x80) return false
        if (b0 == 0xfe && (b1 and 0xc0) == 0xc0) return false
        if ((b0 and 0xfe) == 0xfc) return false
        val firstTenZero = (0 until 10).all { bytes[it].toInt() == 0 }
        val lastTwo = bytes[10].toInt() and 0xff
        val lastThree = bytes[11].toInt() and 0xff
        if (firstTenZero && lastTwo == 0xff && lastThree == 0xff) {
            return isPublicIpv4(bytes.copyOfRange(12, 16))
        }
        val allZero = bytes.all { it.toInt() == 0 }
        if (allZero) return false
        val loopback = (0 until 15).all { bytes[it].toInt() == 0 } && (bytes[15].toInt() and 0xff) == 1
        if (loopback) return false
        // 2001:db8::/32 文档地址
        if (b0 == 0x20 && b1 == 0x01 && (bytes[2].toInt() and 0xff) == 0x0d && (bytes[3].toInt() and 0xff) == 0xb8) {
            return false
        }
        return true
    }

    private fun readLimited(input: InputStream, limit: Int = MAX_RESPONSE_BYTES): ByteArray {
        val output = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            total += count
            if (total > limit) throw BrokerHttpResponseTooLargeException()
            output.write(buffer, 0, count)
        }
        return output.toByteArray()
    }

    private object StreamingOkHttpTransport {
        private val client: OkHttpClient by lazy {
            AgentHttpClient.client.newBuilder()
                .followRedirects(false)
                .followSslRedirects(false)
                .proxy(Proxy.NO_PROXY)
                .retryOnConnectionFailure(false)
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .writeTimeout(15, TimeUnit.SECONDS)
                .callTimeout(0, TimeUnit.SECONDS)
                .dns(Dns { hostname -> resolvePublicAddresses(hostname) })
                .build()
        }

        fun newCall(request: Request): Call = client.newCall(request)
    }

    private object OkHttpTransport : MultimodalHttpTransport {
        private val client: OkHttpClient by lazy {
            AgentHttpClient.client.newBuilder()
                .followRedirects(false)
                .followSslRedirects(false)
                .proxy(Proxy.NO_PROXY)
                .retryOnConnectionFailure(false)
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .writeTimeout(15, TimeUnit.SECONDS)
                .callTimeout(45, TimeUnit.SECONDS)
                .dns(Dns { hostname -> resolvePublicAddresses(hostname) })
                .build()
        }

        override fun execute(request: BrokerHttpRequest, isCancelled: () -> Boolean): BrokerHttpResponse {
            if (isCancelled()) throw BrokerHttpCancelledException()
            val builder = Request.Builder().url(request.url)
            request.headers.forEach { (name, value) -> builder.header(name, value) }
            if (request.method == "GET") {
                builder.get()
            } else {
                builder.method(request.method, (request.body ?: ByteArray(0)).toRequestBody(null))
            }
            client.newCall(builder.build()).execute().use { response ->
                val body = response.body
                val length = body?.contentLength() ?: -1L
                if (length > MAX_RESPONSE_BYTES) throw BrokerHttpResponseTooLargeException()
                val bytes = body?.byteStream()?.use { readLimited(it) } ?: ByteArray(0)
                val contentType = response.header("Content-Type").orEmpty()
                    .substringBefore(';').trim().lowercase()
                return BrokerHttpResponse(response.code, contentType, bytes)
            }
        }
    }
}