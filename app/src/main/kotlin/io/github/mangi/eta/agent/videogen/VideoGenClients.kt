package io.github.mangi.eta.agent.videogen

import android.util.Base64
import io.github.mangi.eta.agent.model.provider.AgentHttpClient
import io.github.mangi.eta.agent.runtime.AgentRunCancelledException
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.data.model.VideoGenBackend
import io.github.mangi.eta.data.repository.ImageGenSettingsRepository
import io.github.mangi.eta.data.repository.VideoGenRuntimeConfig
import java.io.File
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject

internal data class VideoGenRequest(
    val prompt: String,
    val aspectRatio: String = "16:9",
    val durationSeconds: Int = 8,
    val resolution: String = "720p",
)

internal data class VideoGenOutput(
    val tempFile: File,
    val mimeType: String = "video/mp4",
    val durationSeconds: Int,
)

internal class VideoGenException(
    val code: String,
    override val message: String,
    val httpCode: Int? = null,
) : RuntimeException(message)

/**
 * 多后端文生视频客户端：统一创建任务、轮询状态并把成片流式下载到临时文件。
 * 凭据只随对应官方域名发送，所有请求禁止跨源重定向。
 */
internal object VideoGenClient {
    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    private const val POLL_INTERVAL_MS = 5_000L
    private const val POLL_TIMEOUT_MS = 15 * 60 * 1000L
    private const val MAX_JSON_BYTES = 2 * 1024 * 1024
    private const val MAX_VIDEO_BYTES = 400L * 1024L * 1024L

    private val apiClient: OkHttpClient by lazy {
        AgentHttpClient.client.newBuilder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .build()
    }

    private val downloadClient: OkHttpClient by lazy {
        AgentHttpClient.client.newBuilder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(300, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(false)
            .retryOnConnectionFailure(true)
            .build()
    }

    fun generate(
        config: VideoGenRuntimeConfig,
        request: VideoGenRequest,
        cacheDir: File,
        runController: AgentRunController? = null,
    ): VideoGenOutput {
        runController?.throwIfCancelled()
        if (!config.enabled) {
            throw VideoGenException("VIDEO_GEN_DISABLED", "AI 视频生成尚未启用，请前往「设置 → AI 视频生成」开启")
        }
        if (config.apiKey.isBlank()) {
            throw VideoGenException("VIDEO_GEN_MISSING_API_KEY", "AI 视频生成尚未配置 API Key，请前往「设置 → AI 视频生成」填写")
        }
        if (config.model.isBlank()) {
            throw VideoGenException("VIDEO_GEN_MISSING_MODEL", "未配置视频模型 ID，请检查视频生成设置")
        }
        ImageGenSettingsRepository.validateEndpointUrl(config.baseUrl)?.let { error ->
            throw VideoGenException("VIDEO_GEN_INVALID_URL", error)
        }
        val prompt = request.prompt.trim()
        if (prompt.isEmpty()) {
            throw VideoGenException("VIDEO_GEN_EMPTY_PROMPT", "视频提示词不能为空")
        }
        val aspect = request.aspectRatio.trim().takeIf { it.isNotEmpty() && it != "auto" } ?: config.defaultAspectRatio
        val duration = request.durationSeconds.coerceAtLeast(2)
        val taskId = when (config.backend) {
            VideoGenBackend.OPENAI_COMPATIBLE -> createOpenAiTask(config, prompt, aspect, duration)
            VideoGenBackend.DOUBAO_ARK -> createDoubaoTask(config, prompt, aspect, duration)
            VideoGenBackend.KLING -> createKlingTask(config, prompt, aspect, duration)
            VideoGenBackend.ALIYUN_BAILIAN_WAN -> createWanTask(config, prompt, aspect, duration)
            VideoGenBackend.GEMINI_VEO -> createVeoTask(config, prompt, aspect, duration, request.resolution)
        }
        val remote = pollTask(config, taskId, runController)
        val target = File(cacheDir.apply { mkdirs() }, "video_${System.currentTimeMillis()}.mp4")
        try {
            downloadVideo(
                url = remote.url,
                target = target,
                headers = remote.headers,
                runController = runController,
            )
        } catch (error: Exception) {
            target.delete()
            throw error
        }
        val durationSeconds = remote.durationSeconds ?: duration
        return VideoGenOutput(tempFile = target, mimeType = remote.mimeType, durationSeconds = durationSeconds)
    }

    // ── 各后端任务创建 ──────────────────────────────────────────────

    private fun createOpenAiTask(config: VideoGenRuntimeConfig, prompt: String, aspect: String, duration: Int): String {
        val body = JSONObject()
            .put("model", config.model)
            .put("prompt", prompt)
            .put("seconds", duration.toString())
        openAiSizeFor(aspect)?.let { body.put("size", it) }
        val json = postJson(
            url = "${config.baseUrl.trimEnd('/')}/videos",
            body = body,
            headers = bearer(config.apiKey),
        )
        val id = json.optString("id").trim()
        if (id.isEmpty()) throw VideoGenException("VIDEO_GEN_BAD_RESPONSE", "视频任务创建成功但未返回任务 ID")
        return id
    }

    private fun createDoubaoTask(config: VideoGenRuntimeConfig, prompt: String, aspect: String, duration: Int): String {
        val content = JSONArray().put(
            JSONObject()
                .put("type", "text")
                .put("text", "$prompt --ratio $aspect --duration $duration"),
        )
        val body = JSONObject()
            .put("model", config.model)
            .put("content", content)
        val json = postJson(
            url = "${config.baseUrl.trimEnd('/')}/contents/generations/tasks",
            body = body,
            headers = bearer(config.apiKey),
        )
        val id = json.optString("id").trim()
        if (id.isEmpty()) throw VideoGenException("VIDEO_GEN_BAD_RESPONSE", "视频任务创建成功但未返回任务 ID")
        return id
    }

    private fun createKlingTask(config: VideoGenRuntimeConfig, prompt: String, aspect: String, duration: Int): String {
        val body = JSONObject()
            .put("model_name", config.model)
            .put("prompt", prompt)
            .put("duration", duration.toString())
            .put("aspect_ratio", aspect)
        val json = postJson(
            url = "${config.baseUrl.trimEnd('/')}/videos/text2video",
            body = body,
            headers = bearer(klingJwt(config.apiKey)),
        )
        val id = json.optJSONObject("data")?.optString("task_id")?.trim().orEmpty()
        if (id.isEmpty()) throw VideoGenException("VIDEO_GEN_BAD_RESPONSE", "可灵任务创建成功但未返回任务 ID")
        return id
    }

    private fun createWanTask(config: VideoGenRuntimeConfig, prompt: String, aspect: String, duration: Int): String {
        val body = JSONObject()
            .put("model", config.model)
            .put("input", JSONObject().put("prompt", prompt))
            .put(
                "parameters",
                JSONObject()
                    .put("size", wanSizeFor(aspect))
                    .put("duration", duration),
            )
        val headers = linkedMapOf(
            "Authorization" to "Bearer ${config.apiKey}",
            "X-DashScope-Async" to "enable",
        )
        val json = postJson(
            url = "${config.baseUrl.trimEnd('/')}/api/v1/services/aigc/video-generation/video-synthesis",
            body = body,
            headers = headers,
        )
        val id = json.optJSONObject("output")?.optString("task_id")?.trim().orEmpty()
        if (id.isEmpty()) throw VideoGenException("VIDEO_GEN_BAD_RESPONSE", "通义万相任务创建成功但未返回任务 ID")
        return id
    }

    private fun createVeoTask(
        config: VideoGenRuntimeConfig,
        prompt: String,
        aspect: String,
        duration: Int,
        resolution: String,
    ): String {
        val body = JSONObject()
            .put("instances", JSONArray().put(JSONObject().put("prompt", prompt)))
            .put(
                "parameters",
                JSONObject()
                    .put("aspectRatio", aspect)
                    .put("durationSeconds", veoDurationFor(duration))
                    .put("resolution", resolution.ifBlank { "720p" }),
            )
        val json = postJson(
            url = "${config.baseUrl.trimEnd('/')}/models/${config.model}:predictLongRunning",
            body = body,
            headers = mapOf("x-goog-api-key" to config.apiKey),
        )
        val name = json.optString("name").trim()
        if (name.isEmpty()) throw VideoGenException("VIDEO_GEN_BAD_RESPONSE", "Veo 任务创建成功但未返回任务名称")
        return name
    }

    // ── 轮询状态与提取视频地址 ──────────────────────────────────────

    private data class RemoteVideo(
        val url: String,
        val headers: Map<String, String> = emptyMap(),
        val mimeType: String = "video/mp4",
        val durationSeconds: Int? = null,
    )

    private fun pollTask(
        config: VideoGenRuntimeConfig,
        taskId: String,
        runController: AgentRunController?,
    ): RemoteVideo {
        val deadline = System.currentTimeMillis() + POLL_TIMEOUT_MS
        val base = config.baseUrl.trimEnd('/')
        while (true) {
            runController?.throwIfCancelled()
            val (state, remote, message) = when (config.backend) {
                VideoGenBackend.OPENAI_COMPATIBLE -> queryOpenAi(config, base, taskId)
                VideoGenBackend.DOUBAO_ARK -> queryDoubao(config, base, taskId)
                VideoGenBackend.KLING -> queryKling(config, base, taskId)
                VideoGenBackend.ALIYUN_BAILIAN_WAN -> queryWan(config, base, taskId)
                VideoGenBackend.GEMINI_VEO -> queryVeo(config, base, taskId)
            }
            if (state == TaskState.SUCCEEDED) {
                if (remote != null) return remote
                throw VideoGenException("VIDEO_GEN_NO_VIDEO_URL", "任务已完成，但服务端没有返回可下载的视频地址")
            }
            if (state == TaskState.FAILED) {
                throw VideoGenException(
                    "VIDEO_GEN_TASK_FAILED",
                    message?.takeIf { it.isNotBlank() } ?: "视频生成任务失败",
                )
            }
            if (System.currentTimeMillis() >= deadline) {
                throw VideoGenException("VIDEO_GEN_TIMEOUT", "视频生成超时（超过 15 分钟），请稍后重试")
            }
            runController?.throwIfCancelled()
            try {
                Thread.sleep(POLL_INTERVAL_MS)
            } catch (_: InterruptedException) {
                throw AgentRunCancelledException()
            }
        }
    }

    private enum class TaskState { PENDING, SUCCEEDED, FAILED }

    private fun queryOpenAi(config: VideoGenRuntimeConfig, base: String, id: String): Triple<TaskState, RemoteVideo?, String?> {
        val json = getJson("$base/videos/$id", bearer(config.apiKey))
        val status = json.optString("status").lowercase()
        val state = when (status) {
            "completed", "succeeded", "success", "done" -> TaskState.SUCCEEDED
            "failed", "error", "cancelled", "canceled", "expired" -> TaskState.FAILED
            else -> TaskState.PENDING
        }
        if (state != TaskState.SUCCEEDED) return Triple(state, null, extractErrorMessage(json))
        val direct = json.optString("url").trim().ifEmpty { json.optString("video_url").trim() }
        val remote = if (direct.startsWith("http", true)) {
            RemoteVideo(
                url = direct,
                mimeType = json.optString("mime_type").ifBlank { "video/mp4" },
                durationSeconds = json.optInt("seconds", 0).takeIf { it > 0 },
            )
        } else {
            RemoteVideo(url = "$base/videos/$id/content", headers = bearer(config.apiKey))
        }
        return Triple(state, remote, null)
    }

    private fun queryDoubao(config: VideoGenRuntimeConfig, base: String, id: String): Triple<TaskState, RemoteVideo?, String?> {
        val json = getJson("$base/contents/generations/tasks/$id", bearer(config.apiKey))
        val status = json.optString("status").lowercase()
        val state = when (status) {
            "succeeded", "success", "completed", "done" -> TaskState.SUCCEEDED
            "failed", "failure", "error", "cancelled", "canceled", "expired" -> TaskState.FAILED
            else -> TaskState.PENDING
        }
        if (state != TaskState.SUCCEEDED) return Triple(state, null, extractErrorMessage(json))
        val content = json.optJSONObject("content")
        val url = content?.optString("video_url")?.trim().orEmpty()
            .ifEmpty { content?.optString("url")?.trim().orEmpty() }
            .ifEmpty { json.optString("video_url").trim() }
        val duration = content?.optInt("duration", 0)?.takeIf { it > 0 }
            ?: json.optInt("duration", 0).takeIf { it > 0 }
        return Triple(state, url.takeIf { it.startsWith("http", true) }?.let { RemoteVideo(it, durationSeconds = duration) }, null)
    }

    private fun queryKling(config: VideoGenRuntimeConfig, base: String, id: String): Triple<TaskState, RemoteVideo?, String?> {
        val json = getJson("$base/videos/text2video/$id", bearer(klingJwt(config.apiKey)))
        val data = json.optJSONObject("data")
        val status = data?.optString("task_status")?.lowercase().orEmpty()
        val state = when (status) {
            "succeed", "succeeded", "success", "completed" -> TaskState.SUCCEEDED
            "failed", "failure", "error", "cancelled", "canceled" -> TaskState.FAILED
            else -> TaskState.PENDING
        }
        if (state != TaskState.SUCCEEDED) {
            return Triple(state, null, data?.optString("task_status_msg")?.takeIf { it.isNotBlank() } ?: extractErrorMessage(json))
        }
        val videos = data?.optJSONObject("task_result")?.optJSONArray("videos")
        val url = videos?.optJSONObject(0)?.optString("url")?.trim().orEmpty()
        val duration = videos?.optJSONObject(0)?.optString("duration")?.toIntOrNull()?.takeIf { it > 0 }
        return Triple(state, url.takeIf { it.startsWith("http", true) }?.let { RemoteVideo(it, durationSeconds = duration) }, null)
    }

    private fun queryWan(config: VideoGenRuntimeConfig, base: String, id: String): Triple<TaskState, RemoteVideo?, String?> {
        val json = getJson("$base/api/v1/tasks/$id", bearer(config.apiKey))
        val output = json.optJSONObject("output")
        val status = output?.optString("task_status")?.uppercase().orEmpty()
        val state = when (status) {
            "SUCCEEDED", "SUCCESS", "COMPLETED" -> TaskState.SUCCEEDED
            "FAILED", "FAILURE", "ERROR", "CANCELED", "CANCELLED", "EXPIRED" -> TaskState.FAILED
            else -> TaskState.PENDING
        }
        if (state != TaskState.SUCCEEDED) {
            return Triple(state, null, output?.optString("message")?.takeIf { it.isNotBlank() } ?: extractErrorMessage(json))
        }
        val url = output?.optString("video_url")?.trim().orEmpty()
        return Triple(state, url.takeIf { it.startsWith("http", true) }?.let { RemoteVideo(it) }, null)
    }

    private fun queryVeo(config: VideoGenRuntimeConfig, base: String, operationName: String): Triple<TaskState, RemoteVideo?, String?> {
        val normalized = operationName.trim().removePrefix("/")
        val json = getJson("$base/$normalized", mapOf("x-goog-api-key" to config.apiKey))
        if (json.optBoolean("done", false)) {
            json.optJSONObject("error")?.let { error ->
                return Triple(TaskState.FAILED, null, error.optString("message").takeIf { it.isNotBlank() })
            }
            val response = json.optJSONObject("response")
            val sample = response?.optJSONObject("generateVideoResponse")
                ?.optJSONArray("generatedSamples")?.optJSONObject(0)
                ?.optJSONObject("video")
            val fallbackVideo = response?.optJSONArray("videos")?.optJSONObject(0)
                ?: response?.optJSONArray("generatedVideos")?.optJSONObject(0)?.optJSONObject("video")
            val uri = sample?.optString("uri")?.trim().orEmpty()
                .ifEmpty { fallbackVideo?.optString("uri")?.trim().orEmpty() }
            val mime = sample?.optString("mimeType")?.ifBlank { null }
                ?: fallbackVideo?.optString("mimeType")?.ifBlank { null }
                ?: "video/mp4"
            return Triple(
                TaskState.SUCCEEDED,
                uri.takeIf { it.isNotBlank() }?.let { RemoteVideo(it, headers = mapOf("x-goog-api-key" to config.apiKey), mimeType = mime) },
                null,
            )
        }
        return Triple(TaskState.PENDING, null, null)
    }

    // ── HTTP 与下载 ─────────────────────────────────────────────────

    private fun postJson(url: String, body: JSONObject, headers: Map<String, String>): JSONObject {
        val builder = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
        headers.forEach { (key, value) -> builder.header(key, value) }
        return executeJson(builder.build())
    }

    private fun getJson(url: String, headers: Map<String, String>): JSONObject {
        val builder = Request.Builder().url(url).header("Accept", "application/json").get()
        headers.forEach { (key, value) -> builder.header(key, value) }
        return executeJson(builder.build())
    }

    private fun executeJson(request: Request): JSONObject {
        apiClient.newCall(request).execute().use { response ->
            val text = readText(response, MAX_JSON_BYTES)
            if (!response.isSuccessful) throw httpFailure(response.code, text)
            return runCatching { JSONObject(text) }.getOrElse {
                throw VideoGenException("VIDEO_GEN_BAD_RESPONSE", "视频服务返回了无法解析的数据（HTTP ${response.code}）")
            }
        }
    }

    private fun readText(response: Response, maxBytes: Int): String {
        val body = response.body ?: return ""
        val length = body.contentLength()
        if (length > maxBytes) {
            throw VideoGenException("VIDEO_GEN_RESPONSE_TOO_LARGE", "视频服务返回数据过大")
        }
        val bytes = body.byteStream().use { input ->
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(16 * 1024)
            var total = 0
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                total += read
                if (total > maxBytes) break
                out.write(buffer, 0, read)
            }
            out.toByteArray()
        }
        return bytes.toString(Charsets.UTF_8)
    }

    private fun httpFailure(code: Int, body: String): VideoGenException {
        val serverMessage = runCatching {
            val root = JSONObject(body)
            extractErrorMessage(root)
                ?: root.optJSONObject("error")?.optString("message")
                ?: root.optString("message")
                ?: root.optString("msg")
        }.getOrNull()?.takeIf { it.isNotBlank() }
        val codeLabel = when (code) {
            401, 403 -> "VIDEO_GEN_AUTH_FAILED"
            404 -> "VIDEO_GEN_NOT_FOUND"
            429 -> "VIDEO_GEN_RATE_LIMITED"
            else -> "VIDEO_GEN_HTTP_ERROR"
        }
        val prefix = when (code) {
            401, 403 -> "API Key 无效或无权限"
            404 -> "视频接口或模型不存在"
            429 -> "请求过于频繁或额度不足"
            else -> "视频服务请求失败"
        }
        val message = if (serverMessage != null) "$prefix：$serverMessage" else "$prefix（HTTP $code）"
        return VideoGenException(codeLabel, message, httpCode = code)
    }

    private fun extractErrorMessage(json: JSONObject): String? {
        val error = json.optJSONObject("error")
        return error?.optString("message")?.takeIf { it.isNotBlank() }
            ?: json.optString("message").takeIf { it.isNotBlank() }
            ?: json.optString("msg").takeIf { it.isNotBlank() }
    }

    private fun downloadVideo(
        url: String,
        target: File,
        headers: Map<String, String>,
        runController: AgentRunController?,
    ) {
        val builder = Request.Builder().url(url)
        headers.forEach { (key, value) -> builder.header(key, value) }
        downloadClient.newCall(builder.build()).execute().use { response ->
            if (!response.isSuccessful) {
                val text = readText(response, 64 * 1024)
                throw httpFailure(response.code, text)
            }
            val body = response.body ?: throw VideoGenException("VIDEO_GEN_DOWNLOAD_FAILED", "视频下载响应为空")
            val length = body.contentLength()
            if (length > MAX_VIDEO_BYTES) {
                throw VideoGenException("VIDEO_GEN_TOO_LARGE", "生成视频体积超过 400MB 限制")
            }
            val temp = File(target.parentFile, target.name + ".part")
            var total = 0L
            try {
                body.byteStream().use { input ->
                    temp.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            runController?.throwIfCancelled()
                            val read = input.read(buffer)
                            if (read <= 0) break
                            total += read
                            if (total > MAX_VIDEO_BYTES) {
                                throw VideoGenException("VIDEO_GEN_TOO_LARGE", "生成视频体积超过 400MB 限制")
                            }
                            output.write(buffer, 0, read)
                        }
                    }
                }
                if (total <= 0L) throw VideoGenException("VIDEO_GEN_DOWNLOAD_FAILED", "下载到的视频为空")
                if (target.exists()) target.delete()
                if (!temp.renameTo(target)) {
                    temp.copyTo(target, overwrite = true)
                    temp.delete()
                }
            } catch (error: Throwable) {
                temp.delete()
                throw error
            }
        }
    }

    // ── 参数与鉴权辅助 ──────────────────────────────────────────────

    private fun bearer(token: String): Map<String, String> = mapOf("Authorization" to "Bearer $token")

    private fun openAiSizeFor(aspect: String): String? = when (aspect) {
        "16:9", "4:3" -> "1280x720"
        "9:16", "3:4" -> "720x1280"
        else -> null
    }

    private fun wanSizeFor(aspect: String): String = when (aspect) {
        "9:16" -> "720*1280"
        "1:1" -> "960*960"
        "4:3" -> "1104*832"
        "3:4" -> "832*1104"
        else -> "1280*720"
    }

    private fun veoDurationFor(duration: Int): Int = listOf(4, 6, 8).minByOrNull {
        kotlin.math.abs(it - duration)
    } ?: 8

    /** 可灵使用 AccessKey:SecretKey 现场签发 30 分钟有效的 HS256 JWT。 */
    private fun klingJwt(apiKey: String): String {
        val parts = apiKey.split(":", limit = 2)
        if (parts.size != 2 || parts[0].isBlank() || parts[1].isBlank()) {
            throw VideoGenException("VIDEO_GEN_INVALID_KLING_KEY", "可灵 API Key 格式应为 AccessKey:SecretKey")
        }
        val now = System.currentTimeMillis() / 1000L
        val header = android.util.Base64.encodeToString(
            "{\"alg\":\"HS256\",\"typ\":\"JWT\"}".toByteArray(Charsets.UTF_8),
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING,
        )
        val payloadJson = JSONObject()
            .put("iss", parts[0].trim())
            .put("exp", now + 1800)
            .put("nbf", now - 5)
            .toString()
        val payload = android.util.Base64.encodeToString(
            payloadJson.toByteArray(Charsets.UTF_8),
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING,
        )
        val signingInput = "$header.$payload"
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(parts[1].trim().toByteArray(Charsets.UTF_8), "HmacSHA256"))
        val signature = android.util.Base64.encodeToString(
            mac.doFinal(signingInput.toByteArray(Charsets.UTF_8)),
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING,
        )
        return "$signingInput.$signature"
    }
}