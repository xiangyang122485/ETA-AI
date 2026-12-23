package io.github.mangi.eta.agent.home

import io.github.mangi.eta.data.model.HomeCapability
import io.github.mangi.eta.data.model.HomeCapabilityKind
import io.github.mangi.eta.data.model.HomeDevice
import io.github.mangi.eta.data.model.HomeDeviceCategory
import io.github.mangi.eta.data.model.HomePlatform
import io.github.mangi.eta.data.model.HomePlatformAccount
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/**
 * 涂鸦云 API 适配层。
 *
 * 只走官方 OpenAPI：不保存设备 local_key、不做局域网直连。签名、刷新令牌与设备控制
 * 都按 Tuya IoT Platform 的公开协议实现，出错时把涂鸦的 code/msg 原样带出来。
 */
internal object TuyaHomeProvider : HomePlatformProvider {
    override val platform: HomePlatform = HomePlatform.TUYA

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    private val regionEndpoints = mapOf(
        "cn" to "https://openapi.tuyacn.com",
        "us" to "https://openapi.tuyaus.com",
        "eu" to "https://openapi.tuyaeu.com",
        "in" to "https://openapi.tuyain.com",
    )

    fun endpointFor(region: String): String =
        regionEndpoints[region.lowercase()] ?: regionEndpoints.getValue("cn")

    override suspend fun discover(
        account: HomePlatformAccount,
        credentials: HomeCredentials,
        sink: HomeCredentialSink,
    ): List<HomeDevice> = withContext(Dispatchers.IO) {
        val token = ensureToken(account, credentials, sink)
        val uid = token.uid.ifBlank {
            throw HomePlatformException("TUYA_UID_MISSING", "涂鸦没有返回用户 uid，请确认 Access ID 已绑定 App 账号")
        }
        val base = endpointFor(account.region)
        val devices = mutableListOf<HomeDevice>()
        var page = 1
        while (page <= MAX_PAGES) {
            val url = "$base/v1.0/users/$uid/devices?page_no=$page&page_size=$PAGE_SIZE"
            val result = requestJson("GET", url, account, token, null).opt("result")
            val array = when (result) {
                is JSONArray -> result
                is JSONObject -> result.optJSONArray("devices") ?: JSONArray()
                else -> JSONArray()
            }
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val id = item.optString("id").ifBlank { continue }
                devices += HomeDevice(
                    id = "${account.id}:$id",
                    accountId = account.id,
                    platform = HomePlatform.TUYA,
                    remoteId = id,
                    name = item.optString("name").ifBlank { id },
                    category = categoryOf(item.optString("category")),
                    room = item.optString("room_name"),
                    online = item.optBoolean("online", true),
                )
            }
            if (array.length() < PAGE_SIZE) break
            page++
        }
        devices
    }

    override suspend fun read(
        account: HomePlatformAccount,
        credentials: HomeCredentials,
        device: HomeDevice,
        sink: HomeCredentialSink,
    ): List<HomeCapability> = withContext(Dispatchers.IO) {
        val token = ensureToken(account, credentials, sink)
        val base = endpointFor(account.region)
        val spec = requestJson(
            "GET",
            "$base/v1.0/devices/${device.remoteId}/specifications",
            account,
            token,
            null,
        ).optJSONObject("result") ?: JSONObject()
        val status = requestJson(
            "GET",
            "$base/v1.0/devices/${device.remoteId}/status",
            account,
            token,
            null,
        ).opt("result")
        capabilitiesFrom(spec, status)
    }

    override suspend fun write(
        account: HomePlatformAccount,
        credentials: HomeCredentials,
        device: HomeDevice,
        capability: HomeCapability,
        value: String,
        sink: HomeCredentialSink,
    ): List<HomeCapability> = withContext(Dispatchers.IO) {
        val token = ensureToken(account, credentials, sink)
        val base = endpointFor(account.region)
        val command = JSONObject()
            .put("code", capability.nativeKey.ifBlank { capability.key })
            .put("value", typedValue(capability, value))
        val body = JSONObject().put("commands", JSONArray().put(command)).toString()
        requestJson(
            "POST",
            "$base/v1.0/devices/${device.remoteId}/commands",
            account,
            token,
            body,
        )
        read(account, token, device, sink)
    }

    // ---------------------------------------------------------------- token

    private fun ensureToken(
        account: HomePlatformAccount,
        credentials: HomeCredentials,
        sink: HomeCredentialSink,
    ): HomeCredentials {
        val now = System.currentTimeMillis()
        if (credentials.accessToken.isNotBlank() && credentials.expiresAt > now + 60_000) {
            return credentials
        }
        val refreshed = runCatching {
            fetchToken(account, credentials, refresh = credentials.refreshToken.isNotBlank())
        }.getOrElse {
            fetchToken(account, credentials, refresh = false)
        }
        sink.save(refreshed)
        return refreshed
    }

    private fun fetchToken(
        account: HomePlatformAccount,
        credentials: HomeCredentials,
        refresh: Boolean,
    ): HomeCredentials {
        val base = endpointFor(account.region)
        val query = if (refresh && credentials.refreshToken.isNotBlank()) {
            "grant_type=refresh_token&refresh_token=" +
                URLEncoder.encode(credentials.refreshToken, "UTF-8")
        } else {
            "grant_type=1"
        }
        val now = System.currentTimeMillis()
        val json = requestJson(
            method = "GET",
            url = "$base/v1.0/token?$query",
            account = account,
            credentials = credentials.copy(accessToken = ""),
            body = null,
        )
        val result = json.optJSONObject("result")
            ?: throw HomePlatformException("TUYA_TOKEN_MISSING", "涂鸦没有返回令牌")
        val expiresIn = result.optLong("expire_time", 7200L).coerceAtLeast(60L)
        return credentials.copy(
            accessToken = result.optString("access_token"),
            refreshToken = result.optString("refresh_token", credentials.refreshToken),
            expiresAt = now + expiresIn * 1000,
            uid = result.optString("uid", credentials.uid),
        )
    }

    // ---------------------------------------------------------------- request

    private fun requestJson(
        method: String,
        url: String,
        account: HomePlatformAccount,
        credentials: HomeCredentials,
        body: String?,
    ): JSONObject {
        val secret = credentials.secret
        if (secret.isBlank()) {
            throw HomePlatformException("TUYA_SECRET_MISSING", "涂鸦 Access Secret 为空")
        }
        if (account.clientId.isBlank()) {
            throw HomePlatformException("TUYA_CLIENT_ID_MISSING", "涂鸦 Access ID 为空")
        }
        val base = endpointFor(account.region)
        val path = if (url.startsWith(base)) url.removePrefix(base) else url
        val t = System.currentTimeMillis().toString()
        val nonce = UUID.randomUUID().toString().replace("-", "")
        val sign = sign(
            clientId = account.clientId,
            secret = secret,
            timestamp = t,
            nonce = nonce,
            accessToken = credentials.accessToken,
            method = method,
            pathWithQuery = path,
            body = body,
        )
        val builder = Request.Builder()
            .url(url)
            .header("client_id", account.clientId)
            .header("sign", sign)
            .header("t", t)
            .header("nonce", nonce)
            .header("sign_method", "HMAC-SHA256")
            .header("Accept", "application/json")
        if (credentials.accessToken.isNotBlank()) {
            builder.header("access_token", credentials.accessToken)
        }
        if (body != null) {
            builder.method(method, body.toRequestBody(jsonMediaType))
        } else {
            builder.method(method, null)
        }
        val text = HomeHttp.execute(builder.build())
        val json = runCatching { JSONObject(text) }.getOrElse {
            throw HomePlatformException("TUYA_BAD_RESPONSE", "涂鸦返回了无法解析的内容")
        }
        if (!json.optBoolean("success", false)) {
            val code = json.optString("code").ifBlank { "TUYA_ERROR" }
            val message = json.optString("msg").ifBlank { json.optString("message") }
            throw HomePlatformException(code, message.ifBlank { "涂鸦接口返回失败（$code）" })
        }
        return json
    }

    private fun sign(
        clientId: String,
        secret: String,
        timestamp: String,
        nonce: String,
        accessToken: String,
        method: String,
        pathWithQuery: String,
        body: String?,
    ): String {
        val contentHash = sha256(body.orEmpty())
        val stringToSign = "$method\n$contentHash\n\n$pathWithQuery"
        val payload = clientId + accessToken + timestamp + nonce + stringToSign
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return mac.doFinal(payload.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02X".format(it) }
    }

    private fun sha256(text: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    // ---------------------------------------------------------------- mapping

    private fun categoryOf(raw: String): HomeDeviceCategory {
        val category = raw.lowercase()
        return when {
            category.startsWith("kt") -> HomeDeviceCategory.AIR_CONDITIONER
            category.startsWith("dj") || category.startsWith("dd") || category.startsWith("xdd") ->
                HomeDeviceCategory.LIGHT
            category.startsWith("kg") || category.startsWith("cz") -> HomeDeviceCategory.SWITCH
            category.startsWith("cl") -> HomeDeviceCategory.COVER
            category.startsWith("fs") -> HomeDeviceCategory.FAN
            category == "wsdcg" || category == "mcs" || category == "pir" || category.startsWith("ths") ->
                HomeDeviceCategory.SENSOR
            category.startsWith("ms") -> HomeDeviceCategory.LOCK
            category.startsWith("sd") -> HomeDeviceCategory.VACUUM
            category.startsWith("sp") -> HomeDeviceCategory.CAMERA
            else -> HomeDeviceCategory.OTHER
        }
    }

    private fun capabilitiesFrom(spec: JSONObject, rawStatus: Any?): List<HomeCapability> {
        val statusValues = statusMap(rawStatus)
        val functions = spec.optJSONArray("functions") ?: JSONArray()
        val functionCodes = mutableSetOf<String>()
        val result = mutableListOf<HomeCapability>()
        for (index in 0 until functions.length()) {
            val function = functions.optJSONObject(index) ?: continue
            val code = function.optString("code").ifBlank { continue }
            functionCodes += code
            result += writableCapability(function, statusValues[code])
        }
        val statusSpecs = spec.optJSONArray("status") ?: JSONArray()
        for (index in 0 until statusSpecs.length()) {
            val item = statusSpecs.optJSONObject(index) ?: continue
            val code = item.optString("code").ifBlank { continue }
            if (code in functionCodes) continue
            result += readOnlyCapability(item, statusValues[code])
        }
        // 规格缺失时至少把当前状态展示出来，不把设备做成空白页。
        if (result.isEmpty() && statusValues.isNotEmpty()) {
            statusValues.forEach { (code, value) ->
                result += readOnlyCapability(
                    JSONObject().put("code", code).put("type", "String"),
                    value,
                )
            }
        }
        return result
    }

    private fun statusMap(raw: Any?): Map<String, Any?> {
        val map = linkedMapOf<String, Any?>()
        when (raw) {
            is JSONArray -> {
                for (index in 0 until raw.length()) {
                    val item = raw.optJSONObject(index) ?: continue
                    val code = item.optString("code").ifBlank { continue }
                    map[code] = item.opt("value")
                }
            }
            is JSONObject -> raw.keys().forEach { code -> map[code] = raw.opt(code) }
        }
        return map
    }

    private fun writableCapability(function: JSONObject, current: Any?): HomeCapability {
        val code = function.optString("code")
        val type = function.optString("type")
        val values = function.opt("values")
        val normalized = normalize(code, readOnly = false)
        val range = rangeOf(values)
        val options = enumOptions(values)
        val kind = when {
            type.equals("Boolean", ignoreCase = true) -> HomeCapabilityKind.TOGGLE
            range != null -> HomeCapabilityKind.RANGE
            options.isNotEmpty() -> HomeCapabilityKind.ENUM
            type.equals("Enum", ignoreCase = true) -> HomeCapabilityKind.ENUM
            else -> HomeCapabilityKind.TEXT
        }
        return HomeCapability(
            key = normalized.first,
            label = normalized.second,
            kind = kind,
            value = formatValue(current, kind),
            min = range?.first,
            max = range?.second,
            step = range?.third ?: 1.0,
            unit = rangeUnit(values),
            options = options,
            writable = true,
            nativeKey = code,
            nativeType = type,
        )
    }

    private fun readOnlyCapability(meta: JSONObject, current: Any?): HomeCapability {
        val code = meta.optString("code")
        val type = meta.optString("type")
        val normalized = normalize(code, readOnly = true)
        val values = meta.opt("values")
        val kind = when {
            type.equals("Boolean", ignoreCase = true) -> HomeCapabilityKind.TOGGLE
            type.equals("Integer", ignoreCase = true) || type.equals("Long", ignoreCase = true) ||
                rangeOf(values) != null -> HomeCapabilityKind.TEXT
            else -> HomeCapabilityKind.TEXT
        }
        return HomeCapability(
            key = normalized.first,
            label = normalized.second,
            kind = kind,
            value = formatValue(current, kind),
            unit = unitFor(normalized.first),
            writable = false,
            nativeKey = code,
            nativeType = type,
        )
    }

    /** 归一化键与英文 fallback 标签；UI 再用 `home_cap_*` 覆盖成界面语言。 */
    private fun normalize(code: String, readOnly: Boolean): Pair<String, String> {
        val lower = code.lowercase()
        if (readOnly) {
            return when {
                lower == "temp_current" -> "current_temp" to "Current temperature"
                lower.contains("humidity") -> "humidity" to "Humidity"
                lower.contains("battery") -> "battery" to "Battery"
                lower.contains("pm25") -> "pm25" to "PM2.5"
                lower.contains("temp") -> "current_temp" to "Current temperature"
                else -> lower to code
            }
        }
        return when {
            lower.startsWith("switch") || lower == "power" -> "power" to "Power"
            lower.startsWith("temp_set") || lower == "target_temp" -> "temperature" to "Target temperature"
            lower == "mode" || lower.startsWith("mode_") || lower == "work_mode" -> "hvac_mode" to "Mode"
            lower.startsWith("fan_speed") || lower.contains("windspeed") -> "fan" to "Fan speed"
            lower.startsWith("swing") || lower == "wind_swing_vertical" -> "swing" to "Swing"
            lower.startsWith("bright") -> "brightness" to "Brightness"
            lower.startsWith("color_temp") || lower == "temp_value" -> "color_temp" to "Color temperature"
            lower == "position" || lower.startsWith("percent_control") -> "position" to "Position"
            lower == "eco" || lower == "sleep" -> "eco" to "Eco"
            else -> lower to code
        }
    }

    private fun rangeOf(values: Any?): Triple<Double, Double, Double?>? {
        when (values) {
            is JSONObject -> {
                if (!values.has("min") || !values.has("max")) return null
                val min = values.optDouble("min", Double.NaN)
                val max = values.optDouble("max", Double.NaN)
                if (min.isNaN() || max.isNaN()) return null
                val step = values.optDouble("step", Double.NaN).takeIf { !it.isNaN() && it > 0 }
                return Triple(min, max, step)
            }
            is String -> {
                val parts = values.split("-")
                if (parts.size != 2) return null
                val min = parts[0].trim().toDoubleOrNull() ?: return null
                val max = parts[1].trim().toDoubleOrNull() ?: return null
                return Triple(min, max, null)
            }
            else -> return null
        }
    }

    private fun enumOptions(values: Any?): List<String> {
        val json = values as? JSONObject ?: return emptyList()
        val range = json.optJSONArray("range") ?: return emptyList()
        return (0 until range.length()).mapNotNull { index ->
            range.opt(index)?.toString()?.takeIf { it.isNotBlank() }
        }
    }

    private fun rangeUnit(values: Any?): String {
        val json = values as? JSONObject ?: return ""
        return json.optString("unit")
    }

    private fun unitFor(key: String): String = when (key) {
        "current_temp", "temperature" -> "℃"
        "humidity" -> "%"
        "battery" -> "%"
        "pm25" -> "μg/m³"
        else -> ""
    }

    private fun formatValue(value: Any?, kind: HomeCapabilityKind): String = when {
        value == null || value == JSONObject.NULL -> ""
        kind == HomeCapabilityKind.TOGGLE -> value.toString().toBoolean().toString()
        value is Double -> {
            if (value % 1.0 == 0.0) value.toLong().toString() else value.toString()
        }
        else -> value.toString()
    }

    private fun typedValue(capability: HomeCapability, value: String): Any = when {
        capability.nativeType.equals("Boolean", ignoreCase = true) ->
            value.equals("true", ignoreCase = true) || value == "1" || value.equals("on", ignoreCase = true)
        capability.nativeType.equals("Integer", ignoreCase = true) ->
            value.toIntOrNull() ?: value.toDouble().toInt()
        capability.kind == HomeCapabilityKind.RANGE ->
            value.toDoubleOrNull() ?: value
        else -> value
    }

    private const val PAGE_SIZE = 100
    private const val MAX_PAGES = 10
}
