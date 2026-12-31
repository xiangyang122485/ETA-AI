package io.github.mangi.eta.kernel

import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONObject

enum class EtaSidecarKind { NODE, PYTHON, CUSTOM }

data class EtaSidecarDescriptor(
    val id: String,
    val displayName: String,
    val kind: EtaSidecarKind,
)

data class EtaSidecarHealth(
    val available: Boolean,
    val version: String? = null,
    val protocol: Int? = null,
    val capabilities: Set<String> = emptySet(),
    val detail: String? = null,
)

class EtaSidecarException(val code: String, message: String) : Exception(message)

/** 辅内核协议：主内核只通过受控调用访问，不假设辅内核与主内核共享进程或内存。 */
interface EtaSidecarKernel {
    val id: String
    val displayName: String
    val kind: EtaSidecarKind
    fun health(): EtaSidecarHealth
    fun call(method: String, paramsJson: String = "{}"): String

    /** 模型流式调用（当前仅 `llm.stream`），按 NDJSON 逐行回调；默认实现保持旧侧车兼容。 */
    fun stream(method: String, paramsJson: String, onLine: (String) -> Unit) {
        throw EtaSidecarException("SIDECAR_STREAM_UNSUPPORTED", "sidecar streaming is unavailable")
    }
}

/** 插件可通过宿主 RPC 查询当前已装配的辅内核，不暴露 endpoint/token。 */
interface EtaSidecarCatalog {
    fun list(): List<EtaSidecarDescriptor>
    fun health(ownerId: String): EtaSidecarHealth
    fun call(ownerId: String, method: String, paramsJson: String): String

    /** 在受控 Linux 环境中执行一段 Python/Node 脚本；需 sidecar_plugin 能力。 */
    fun executeRuntime(ownerId: String, runtime: String, script: String, argsJson: String, timeoutMs: Long): String =
        throw EtaSidecarException("SIDECAR_METHOD_NOT_ALLOWED", "plugin runtime execution is unavailable")

    /** 已获授 sidecar_plugin 与 agent_tools 的插件通过工具桥接调用自身侧车模块的工具。 */
    fun invokePluginTool(ownerId: String, pluginId: String, tool: String, argsJson: String): String =
        throw EtaSidecarException("SIDECAR_METHOD_NOT_ALLOWED", "plugin tool bridge is unavailable")
}

class EtaSidecarRegistry {
    private val entries = ConcurrentHashMap<String, EtaSidecarKernel>()

    fun register(kernel: EtaSidecarKernel): Boolean {
        require(kernel.id.matches(Regex("^[a-z0-9][a-z0-9._-]{1,63}$"))) { "invalid sidecar id" }
        return entries.putIfAbsent(kernel.id, kernel) == null
    }

    fun unregister(id: String): Boolean = entries.remove(id) != null

    fun get(id: String): EtaSidecarKernel? = entries[id]

    fun list(): List<EtaSidecarKernel> = entries.values.sortedBy { it.id }
}

data class EtaSidecarHttpResult(val status: Int, val body: String)

fun interface EtaSidecarHttpTransport {
    fun post(url: String, headers: Map<String, String>, body: String, timeoutMs: Int): EtaSidecarHttpResult
}

/** 只允许访问本机回环地址的 HTTP 传输，避免辅内核 token 被发往局域网。 */
object EtaJdkSidecarTransport : EtaSidecarHttpTransport {
    const val MAX_RESPONSE_BYTES = 4 * 1024 * 1024

    override fun post(url: String, headers: Map<String, String>, body: String, timeoutMs: Int): EtaSidecarHttpResult {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.connectTimeout = timeoutMs
            connection.readTimeout = timeoutMs
            connection.doOutput = true
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            headers.forEach { (key, value) -> connection.setRequestProperty(key, value) }
            val bytes = body.toByteArray(Charsets.UTF_8)
            connection.setFixedLengthStreamingMode(bytes.size)
            connection.outputStream.use { it.write(bytes) }
            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val responseText = stream?.use { input ->
                val buffer = ByteArray(8192)
                val output = java.io.ByteArrayOutputStream()
                var total = 0
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    require(total <= MAX_RESPONSE_BYTES) { "sidecar response too large" }
                    output.write(buffer, 0, count)
                }
                output.toString("UTF-8")
            }.orEmpty()
            return EtaSidecarHttpResult(status, responseText)
        } finally {
            connection.disconnect()
        }
    }
}

/**
 * Node 侧车辅内核的客户端协议 PoC：Android 端只负责发现、认证和调用；
 * Node 进程由用户在 Termux 等外部运行环境启动（见 docs/SIDECAR_KERNEL.md）。
 */
class EtaNodeSidecarKernel(
    override val id: String = "node.sidecar",
    override val displayName: String = "Node 侧车",
    private val endpoint: String,
    private val token: String? = null,
    private val timeoutMs: Int = 5000,
    private val transport: EtaSidecarHttpTransport = EtaJdkSidecarTransport,
) : EtaSidecarKernel {
    override val kind: EtaSidecarKind = EtaSidecarKind.NODE
    private val baseUrl: String = normalizeEndpoint(endpoint)

    override fun health(): EtaSidecarHealth = try {
        val result = JSONObject(call("node.info", "{}"))
        val capabilities = result.optJSONArray("capabilities")?.let { array ->
            (0 until array.length()).mapNotNull { index -> array.optString(index).takeIf(String::isNotBlank) }.toSet()
        }.orEmpty()
        EtaSidecarHealth(
            available = true,
            version = result.optString("version").takeIf(String::isNotBlank),
            protocol = result.optInt("protocol", -1).takeIf { it > 0 },
            capabilities = capabilities,
        )
    } catch (failure: Throwable) {
        EtaSidecarHealth(false, detail = (failure as? EtaSidecarException)?.code ?: "SIDECAR_UNAVAILABLE")
    }

    override fun call(method: String, paramsJson: String): String {
        require(METHOD_PATTERN.matches(method)) { "invalid sidecar method" }
        val params = runCatching { JSONObject(paramsJson) }.getOrElse {
            throw EtaSidecarException("SIDECAR_PARAMS_INVALID", "sidecar params must be a JSON object")
        }
        val request = JSONObject().put("method", method).put("params", params).toString()
        require(request.toByteArray(Charsets.UTF_8).size <= MAX_REQUEST_BYTES) {
            "sidecar request too large"
        }
        val headers = buildMap {
            token?.takeIf(String::isNotBlank)?.let { put("X-Eta-Sidecar-Token", it) }
        }
        val callTimeoutMs = if (method == "plugins.invoke" || method == "plugins.invokeTool" || method == "plugins.reload") {
            maxOf(timeoutMs, PLUGIN_CALL_TIMEOUT_MS)
        } else timeoutMs
        val response = try {
            transport.post("$baseUrl/rpc", headers, request, callTimeoutMs)
        } catch (failure: Throwable) {
            throw EtaSidecarException("SIDECAR_UNAVAILABLE", "node sidecar is unreachable")
        }
        val json = runCatching { JSONObject(response.body) }.getOrNull()
            ?: throw EtaSidecarException("SIDECAR_RESPONSE_INVALID", "sidecar returned non-JSON response")
        if (response.status !in 200..299) {
            val error = json.optJSONObject("error")
            throw EtaSidecarException(
                error?.optString("code")?.takeIf(String::isNotBlank) ?: "SIDECAR_HTTP_${response.status}",
                error?.optString("message")?.takeIf(String::isNotBlank) ?: "sidecar HTTP ${response.status}",
            )
        }
        if (!json.optBoolean("ok", false)) {
            val error = json.optJSONObject("error")
            throw EtaSidecarException(
                error?.optString("code")?.takeIf(String::isNotBlank) ?: "SIDECAR_CALL_FAILED",
                error?.optString("message")?.takeIf(String::isNotBlank) ?: "sidecar call failed",
            )
        }
        return json.opt("result")?.let { if (it == JSONObject.NULL) "null" else it.toString() }
            ?: "null"
    }

    override fun stream(method: String, paramsJson: String, onLine: (String) -> Unit) {
        require(method == "llm.stream") { "unsupported sidecar stream method" }
        val bytes = paramsJson.toByteArray(Charsets.UTF_8)
        require(bytes.size <= MAX_LLM_REQUEST_BYTES) { "sidecar llm request too large" }
        val connection = URL("$baseUrl/llm/stream").openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.connectTimeout = timeoutMs
            connection.readTimeout = maxOf(timeoutMs, LLM_STREAM_READ_TIMEOUT_MS)
            connection.doOutput = true
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            connection.setRequestProperty("Accept", "application/x-ndjson")
            token?.takeIf(String::isNotBlank)?.let { connection.setRequestProperty("X-Eta-Sidecar-Token", it) }
            connection.setFixedLengthStreamingMode(bytes.size)
            connection.outputStream.use { it.write(bytes) }
            val status = connection.responseCode
            if (status !in 200..299) {
                val body = (connection.errorStream ?: connection.inputStream)?.use {
                    input -> ByteArray(16_384).let { buffer ->
                        val count = input.read(buffer)
                        if (count > 0) String(buffer, 0, count, Charsets.UTF_8) else ""
                    }
                }.orEmpty()
                val error = runCatching { JSONObject(body).optJSONObject("error") }.getOrNull()
                throw EtaSidecarException(
                    error?.optString("code")?.takeIf(String::isNotBlank) ?: "SIDECAR_HTTP_$status",
                    error?.optString("message")?.takeIf(String::isNotBlank) ?: "sidecar stream HTTP $status",
                )
            }
            connection.inputStream.use { input ->
                java.io.BufferedReader(java.io.InputStreamReader(input, Charsets.UTF_8)).use { reader ->
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isBlank()) continue
                        if (line.length > MAX_STREAM_LINE_CHARS) {
                            throw EtaSidecarException("SIDECAR_STREAM_TOO_LARGE", "sidecar stream line too large")
                        }
                        onLine(line)
                    }
                }
            }
        } catch (failure: EtaSidecarException) {
            throw failure
        } catch (failure: java.io.IOException) {
            throw EtaSidecarException("SIDECAR_UNAVAILABLE", "node sidecar stream is unreachable")
        } finally {
            connection.disconnect()
        }
    }

    companion object {
        const val MAX_REQUEST_BYTES = 1024 * 1024
        const val MAX_LLM_REQUEST_BYTES = 4 * 1024 * 1024
        const val MAX_STREAM_LINE_CHARS = 16 * 1024 * 1024
        const val LLM_STREAM_READ_TIMEOUT_MS = 600_000
        const val PLUGIN_CALL_TIMEOUT_MS = 310_000
        private val METHOD_PATTERN = Regex("^[a-zA-Z0-9][a-zA-Z0-9._-]{1,63}$")

        /** 校验并规范化侧车地址；只允许本机回环 HTTP + 显式端口。 */
        fun normalizeEndpoint(raw: String): String {
            val uri = runCatching { URI(raw.trim()) }.getOrNull()
                ?: throw IllegalArgumentException("sidecar endpoint is invalid")
            require(uri.scheme.equals("http", ignoreCase = true)) { "sidecar endpoint must use http" }
            val host = uri.host?.lowercase()
            require(host == "127.0.0.1" || host == "localhost" || host == "::1" || host == "[::1]") {
                "sidecar endpoint must bind to loopback"
            }
            require(uri.port in 1..65535 && uri.userInfo == null) { "sidecar endpoint must include an explicit port" }
            val path = uri.rawPath.orEmpty().trimEnd('/')
            val authority = if (host == "::1" || host == "[::1]") "[::1]" else host
            return "http://$authority:${uri.port}$path"
        }
    }
}
