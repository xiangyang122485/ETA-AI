package io.github.mangi.eta.agent.device

import io.github.mangi.eta.agent.model.provider.AgentHttpClient
import io.github.mangi.eta.data.model.DeviceEndpoint
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

internal data class BridgeAddress(val host: String, val port: Int)

internal data class PairClaim(
    val deviceId: String,
    val token: String,
    val pcName: String?,
)

/**
 * 配对不走既有设备的令牌：claim 用的是电脑上一次性生成的配对码/二维码密钥，
 * 换回来的是这台手机专属的长期令牌；电脑确认之前它不能用来访问任何接口。
 */
internal object PairingClient {
    private val http: OkHttpClient = AgentHttpClient.client.newBuilder()
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    suspend fun claim(address: BridgeAddress, codeOrSecret: String, phoneName: String, model: String): PairClaim =
        withContext(Dispatchers.IO) {
            val text = codeOrSecret.trim()
            val isSecret = text.length >= 32 && text.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }
            val body = JSONObject()
            if (isSecret) body.put("secret", text.lowercase()) else body.put("code", text)
            body.put("name", phoneName)
            body.put("model", model)
            val request = Request.Builder()
                .url("http://${address.host}:${address.port}/pair/claim")
                .post(body.toString().toRequestBody(PAIR_MEDIA_TYPE))
                .build()
            http.newCall(request).execute().use { response ->
                val payload = response.body.string()
                val json = runCatching { JSONObject(payload) }.getOrNull()
                if (!response.isSuccessful) {
                    throw IOException(json?.optString("error")?.takeIf { it.isNotBlank() } ?: "HTTP ${response.code}")
                }
                val token = json?.optString("token").orEmpty()
                if (token.isBlank()) throw IOException("电脑没有返回设备令牌")
                PairClaim(
                    deviceId = json?.optString("device_id").orEmpty(),
                    token = token,
                    pcName = json?.optString("pc_name")?.takeIf { it.isNotBlank() },
                )
            }
        }

    /** true=电脑已允许；false=仍在等待；null=令牌被电脑撤销或拒绝。 */
    suspend fun status(address: BridgeAddress, token: String): Boolean? = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("http://${address.host}:${address.port}/pair/status")
            .header("Authorization", "Bearer ${token.trim()}")
            .get()
            .build()
        http.newCall(request).execute().use { response ->
            if (response.code == 401) return@withContext null
            val json = runCatching { JSONObject(response.body.string()) }.getOrNull()
            json?.optBoolean("approved", false) ?: false
        }
    }

    private val PAIR_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
}

/**
 * 接受 `192.168.1.5`、`192.168.1.5:8765`、`http://192.168.1.5:8765/` 三种写法。
 * 桥只提供明文 HTTP（局域网内），所以协议头一律剥掉。
 */
internal fun parseBridgeAddress(rawHost: String, rawPort: String): BridgeAddress? {
    var raw = rawHost.trim()
    if (raw.isEmpty()) return null
    raw = raw.removePrefix("https://").removePrefix("http://").trimEnd('/')
    if (raw.isEmpty() || raw.contains('/') || raw.contains(' ')) return null
    var host = raw
    var port = 8765
    val portText = rawPort.trim()
    if (portText.isNotEmpty()) port = portText.toIntOrNull() ?: return null
    val colon = raw.lastIndexOf(':')
    if (colon > 0 && raw.count { it == ':' } == 1) {
        host = raw.substring(0, colon)
        port = raw.substring(colon + 1).toIntOrNull() ?: return null
    }
    if (host.isBlank()) return null
    if (port !in 1..65535) return null
    return BridgeAddress(host, port)
}

internal data class BridgeHealth(
    val protocol: String?,
    val elevated: Boolean?,
    val runMode: String?,
    val remoteEnabled: Boolean?,
    val sshUser: String?,
    val sshPort: Int?,
)

internal data class BridgeSshGrant(
    val added: Boolean,
    val user: String?,
    val port: Int?,
)

internal data class BridgeAdminStatus(
    val elevated: Boolean,
    val runMode: String,
    val setupReady: Boolean,
)

internal data class BridgeAdminResult(
    val changed: Boolean,
    val setup: String?,
    val switching: String?,
    val runMode: String?,
)

internal data class BridgeRemoteStatus(
    val width: Int?,
    val height: Int?,
    val originX: Int = 0,
    val originY: Int = 0,
    val foregroundTitle: String?,
    val streamClients: Int?,
)

internal class DeviceBridgeClient(
    private val endpoint: DeviceEndpoint,
    private val token: String,
    // Video bypasses the SSH tunnel: JSch forwards a single channel and stalls on
    // multi-megabit H.264. Media still uses the same per-device token.
    private val mediaEndpoint: DeviceEndpoint = endpoint,
) {
    private val http: OkHttpClient = AgentHttpClient.client.newBuilder()
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    // The bridge emits frames continuously, so a 10 s silence means the stream is dead;
    // throwing lets the player retry instead of hanging on "connecting" forever.
    private val streamHttp: OkHttpClient = AgentHttpClient.client.newBuilder()
        .readTimeout(10, TimeUnit.SECONDS)
        .build()

    private val authHeader = "Bearer ${token.trim()}"

    suspend fun health(): BridgeHealth = withContext(Dispatchers.IO) {
        val json = requestJson(
            Request.Builder().url(url("/health")).header("Authorization", authHeader).get().build(),
        )
        val ssh = json.optJSONObject("ssh")
        BridgeHealth(
            protocol = json.optString("protocol").takeIf { it.isNotBlank() },
            elevated = json.optBooleanOrNull("elevated"),
            runMode = json.optString("run_mode").takeIf { it.isNotBlank() },
            remoteEnabled = json.optBooleanOrNull("remote"),
            sshUser = ssh?.optString("user")?.takeIf { it.isNotBlank() },
            sshPort = ssh?.optInt("port")?.takeIf { it in 1..65535 },
        )
    }

    /** 把手机生成的公钥交给电脑；电脑只把它写进 authorized_keys，不开任何入站端口。 */
    suspend fun authorizeSshKey(publicKey: String): BridgeSshGrant = withContext(Dispatchers.IO) {
        val body = JSONObject().put("public_key", publicKey).toString()
            .toRequestBody(JSON_MEDIA_TYPE)
        val json = requestJson(
            Request.Builder()
                .url(url("/ssh/authorize"))
                .header("Authorization", authHeader)
                .post(body)
                .build(),
        )
        BridgeSshGrant(
            added = json.optBoolean("added", false),
            user = json.optString("user").takeIf { it.isNotBlank() },
            port = json.optInt("port", 0).takeIf { it in 1..65535 },
        )
    }

    suspend fun adminModeStatus(): BridgeAdminStatus = withContext(Dispatchers.IO) {
        val json = requestJson(Request.Builder().url(url("/admin-mode")).header("Authorization", authHeader).get().build())
        BridgeAdminStatus(
            elevated = json.optBoolean("elevated", false),
            runMode = json.optString("run_mode", "user"),
            setupReady = json.optBoolean("setup_ready", false),
        )
    }

    suspend fun setAdminMode(enabled: Boolean): BridgeAdminResult = withContext(Dispatchers.IO) {
        val body = JSONObject().put("enabled", enabled).toString()
            .toRequestBody(JSON_MEDIA_TYPE)
        val json = requestJson(
            Request.Builder()
                .url(url("/admin-mode"))
                .header("Authorization", authHeader)
                .post(body)
                .build(),
        )
        BridgeAdminResult(
            changed = json.optBoolean("changed", false),
            setup = json.optString("setup").takeIf { it.isNotBlank() },
            switching = json.optString("switching").takeIf { it.isNotBlank() },
            runMode = json.optString("run_mode").takeIf { it.isNotBlank() },
        )
    }

    suspend fun remoteStatus(): BridgeRemoteStatus = withContext(Dispatchers.IO) {
        val json = requestJson(Request.Builder().url(url("/remote/status")).header("Authorization", authHeader).get().build())
        val screen = json.optJSONObject("screen")
        BridgeRemoteStatus(
            width = screen?.optInt("width"),
            height = screen?.optInt("height"),
            originX = screen?.optInt("x") ?: 0,
            originY = screen?.optInt("y") ?: 0,
            foregroundTitle = json.optJSONObject("foreground")?.optString("title")?.takeIf { it.isNotBlank() },
            streamClients = json.optInt("stream_clients", 0),
        )
    }

    /** 事件形如 `{"type":"move","x":..,"y":..}`；与桥的 /remote/input 一一对应。 */
    suspend fun sendInput(vararg events: JSONObject) = withContext(Dispatchers.IO) {
        if (events.isEmpty()) return@withContext
        val payload = JSONObject().put("events", org.json.JSONArray().apply { events.forEach { put(it) } })
        val json = requestJson(
            Request.Builder()
                .url(url("/remote/input"))
                .header("Authorization", authHeader)
                .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
                .build(),
        )
        if (!json.optBoolean("ok", false)) throw IOException("输入未被接受")
    }

    /**
     * Opens the H.264 stream. Blocking: call on a worker thread and hand the
     * returned tunnel to the decoder. The response body stays open until closed.
     */
    fun openH264(): H264Tunnel {
        val request = Request.Builder()
            .url(mediaUrl("/remote/h264"))
            .header("Authorization", authHeader)
            .get()
            .build()
        val call = streamHttp.newCall(request)
        val response = call.execute()
        if (!response.isSuccessful) {
            val body = runCatching { response.body.string() }.getOrNull().orEmpty()
            response.close()
            val detail = runCatching { JSONObject(body).optString("error") }.getOrNull()
            throw IOException(detail?.takeIf { it.isNotBlank() } ?: "HTTP ${response.code}")
        }
        val size = response.header("X-Frame-Size").orEmpty().split('x')
        return H264Tunnel(
            width = size.getOrNull(0)?.toIntOrNull(),
            height = size.getOrNull(1)?.toIntOrNull(),
            encoder = response.header("X-Encoder"),
            call = call,
            input = response.body.byteStream(),
        )
    }

    fun openStream(
        fps: Int,
        quality: Int,
        width: Int,
        onFrame: (ByteArray) -> Unit,
        onEnded: (IOException?) -> Unit,
    ): MjpegStream {
        val streamUrl = mediaUrl("/remote/stream")
            .newBuilder()
            .addQueryParameter("fps", fps.toString())
            .addQueryParameter("quality", quality.toString())
            .addQueryParameter("width", width.toString())
            .build()
        return MjpegStream(streamUrl, token, onFrame, onEnded)
    }

    private fun url(path: String): HttpUrl =
        (endpoint.baseUrl + path).toHttpUrl()

    private fun mediaUrl(path: String): HttpUrl =
        (mediaEndpoint.baseUrl + path).toHttpUrl()

    private fun requestJson(request: Request): JSONObject {
        http.newCall(request).execute().use { response ->
            val body = response.body.string()
            if (!response.isSuccessful) {
                val detail = runCatching { JSONObject(body).optString("error") }.getOrNull()
                throw IOException(detail?.takeIf { it.isNotBlank() } ?: "HTTP ${response.code}")
            }
            return JSONObject(body)
        }
    }

    private companion object {
        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}

/** 一条已建立的 H.264 流；字节是 Annex-B，交给 MediaCodec 直接喂。 */
internal class H264Tunnel(
    val width: Int?,
    val height: Int?,
    val encoder: String?,
    private val call: Call,
    val input: java.io.InputStream,
) {
    fun close() {
        runCatching { input.close() }
        runCatching { call.cancel() }
    }
}

/** 远程画面长连接：读线程只负责拆帧，解码与渲染由调用方决定。 */
internal class MjpegStream(
    private val streamUrl: HttpUrl,
    private val token: String,
    private val onFrame: (ByteArray) -> Unit,
    private val onEnded: (IOException?) -> Unit,
) {
    private val client: OkHttpClient = AgentHttpClient.client.newBuilder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    @Volatile
    private var closed = false

    @Volatile
    private var call: Call? = null

    @Volatile
    private var thread: Thread? = null

    fun start() {
        if (thread != null) return
        thread = Thread({ readLoop() }, "eta-mjpeg-stream").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        closed = true
        runCatching { call?.cancel() }
        thread?.interrupt()
        thread = null
    }

    private fun readLoop() {
        var failure: IOException? = null
        try {
            val request = Request.Builder()
                .url(streamUrl)
                .header("Authorization", "Bearer ${token.trim()}")
                .get()
                .build()
            val active = client.newCall(request)
            call = active
            active.execute().use { response ->
                if (!response.isSuccessful) throw IOException("远程画面请求失败：HTTP ${response.code}")
                val contentType = response.header("Content-Type").orEmpty()
                val boundary = contentType.substringAfter("boundary=", "").trim().trim('"')
                if (boundary.isBlank()) throw IOException("远程画面缺少 multipart 边界")
                val source = response.body.source()
                while (!closed) {
                    val frame = MjpegFrames.readFrame(source, boundary) ?: break
                    if (closed) break
                    onFrame(frame.bytes)
                }
                if (!closed) failure = IOException("远程画面已结束")
            }
        } catch (broken: Throwable) {
            failure = broken as? IOException ?: IOException(broken.message ?: broken.javaClass.simpleName, broken)
        } finally {
            closed = true
            onEnded(failure)
        }
    }
}

private fun JSONObject.optBooleanOrNull(key: String): Boolean? =
    if (has(key) && !isNull(key)) optBoolean(key) else null