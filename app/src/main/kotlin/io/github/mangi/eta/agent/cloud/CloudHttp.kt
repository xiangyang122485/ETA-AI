package io.github.mangi.eta.agent.cloud

import io.github.mangi.eta.agent.model.provider.AgentHttpClient
import java.io.IOException
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/**
 * 两组云盘接口共用的传输层：只负责发请求、限大小、把网络失败折成可归因的错误码。
 *
 * 业务判定（state/code）留在各家的客户端里——115 用 `state` 加数字 `code`，123 用 `code == 0`，
 * 混在这里会把两套语义揉成一套。
 */
internal class CloudHttp(private val client: OkHttpClient = AgentHttpClient.client) {

    fun get(url: String, bearer: String? = null, query: Map<String, String> = emptyMap()): CloudResponse {
        val parsed = url.toHttpUrlOrNull() ?: throw CloudDriveException("CLOUD_DRIVE_BAD_URL", "接口地址不合法")
        val target = parsed.newBuilder().apply { query.forEach { (key, value) -> addQueryParameter(key, value) } }.build()
        return execute(Request.Builder().url(target).get().applyAuth(bearer).build())
    }

    fun postForm(url: String, form: Map<String, String>, bearer: String? = null): CloudResponse {
        val body = FormBody.Builder().apply { form.forEach { (key, value) -> add(key, value) } }.build()
        return execute(Request.Builder().url(url).post(body).applyAuth(bearer).build())
    }

    fun postJson(url: String, body: JSONObject, bearer: String? = null, platform: String? = null): CloudResponse =
        execute(
            Request.Builder().url(url)
                .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
                .applyAuth(bearer)
                .apply { if (platform != null) header("Platform", platform) }
                .build(),
        )

    fun getJson(
        url: String,
        bearer: String? = null,
        platform: String? = null,
        query: Map<String, String> = emptyMap(),
    ): CloudResponse {
        val parsed = url.toHttpUrlOrNull() ?: throw CloudDriveException("CLOUD_DRIVE_BAD_URL", "接口地址不合法")
        val target = parsed.newBuilder().apply { query.forEach { (key, value) -> addQueryParameter(key, value) } }.build()
        return execute(
            Request.Builder().url(target)
                .get()
                .applyAuth(bearer)
                .apply { if (platform != null) header("Platform", platform) }
                .build(),
        )
    }

    private fun Request.Builder.applyAuth(bearer: String?): Request.Builder = apply {
        header("Accept", "application/json")
        header("User-Agent", USER_AGENT)
        if (!bearer.isNullOrBlank()) header("Authorization", "Bearer $bearer")
    }

    private fun execute(request: Request): CloudResponse {
        val call = client.newCall(request)
        try {
            return call.execute().use { response ->
                val source = response.body.source()
                source.request(MAX_BYTES + 1)
                if (source.buffer.size > MAX_BYTES) {
                    throw CloudDriveException("CLOUD_DRIVE_RESPONSE_TOO_LARGE", "云盘返回的数据过大，本次未处理")
                }
                val text = source.readUtf8()
                val json = runCatching { JSONObject(text) }.getOrNull()
                    ?: throw CloudDriveException(
                        "CLOUD_DRIVE_BAD_RESPONSE",
                        "云盘返回了无法解析的响应（HTTP ${response.code}）",
                    )
                CloudResponse(response.code, json)
            }
        } catch (failure: CloudDriveException) {
            throw failure
        } catch (failure: IOException) {
            throw CloudDriveException("CLOUD_DRIVE_NETWORK", "连不上云盘服务，请检查网络后重试")
        }
    }

    internal data class CloudResponse(val status: Int, val json: JSONObject) {
        fun stateOk(): Boolean = json.optBoolean("state", false) || json.optInt("state", 0) == 1
        fun code(): Int = json.optInt("code", Int.MIN_VALUE)
        fun message(): String = json.optString("message").ifBlank { json.optString("error") }
    }

    private companion object {
        const val MAX_BYTES = 4L * 1024 * 1024
        const val USER_AGENT = "Eta"
        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}