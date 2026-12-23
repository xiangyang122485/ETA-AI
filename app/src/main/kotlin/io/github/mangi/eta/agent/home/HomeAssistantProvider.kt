package io.github.mangi.eta.agent.home

import io.github.mangi.eta.data.model.HomeCapability
import io.github.mangi.eta.data.model.HomeCapabilityKind
import io.github.mangi.eta.data.model.HomeDevice
import io.github.mangi.eta.data.model.HomeDeviceCategory
import io.github.mangi.eta.data.model.HomePlatform
import io.github.mangi.eta.data.model.HomePlatformAccount
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/**
 * Home Assistant REST 适配层。
 *
 * HA 的 `GET /api/states` 一次就带全部实体与属性，所以发现阶段直接生成能力；
 * 控制统一走 `POST /api/services/{domain}/{service}`，之后重读实体，保证页面显示的是真实状态。
 * Matter、米家、HomeKit、ESPHome 先接入 HA，这里自然就能看到。
 */
/** `/api/config` 里与连接体验相关的字段。 */
internal data class HomeAssistantInfo(
    val version: String,
    val locationName: String,
)

internal object HomeAssistantProvider : HomePlatformProvider {
    override val platform: HomePlatform = HomePlatform.HOME_ASSISTANT

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    private val supportedDomains = setOf(
        "climate", "light", "switch", "input_boolean", "cover", "fan",
        "sensor", "binary_sensor", "lock", "vacuum", "media_player",
        "humidifier", "water_heater", "camera",
    )

    /**
     * 只验证地址与令牌，不写任何数据；返回版本和实例名，接入页的「测试连接」直接用。
     * 失败时抛出带稳定错误码的 [HomePlatformException]，UI 按错误码给出具体指引。
     */
    suspend fun verify(
        url: String,
        token: String,
        insecureTls: Boolean,
    ): HomeAssistantInfo = withContext(Dispatchers.IO) {
        validate(url.normalizedBaseUrl(), token.trim(), insecureTls)
    }

    override suspend fun discover(
        account: HomePlatformAccount,
        credentials: HomeCredentials,
        sink: HomeCredentialSink,
    ): List<HomeDevice> = withContext(Dispatchers.IO) {
        val base = account.endpoint.normalizedBaseUrl()
        val token = credentials.secret.trim()
        validate(base, token, account.insecureTls)
        val states = runCatching {
            JSONArray(getText(base, token, "/api/states", account.insecureTls))
        }.getOrElse { failure ->
            throw failure.asHaFailure()
        }
        val devices = mutableListOf<HomeDevice>()
        for (index in 0 until states.length()) {
            val entity = states.optJSONObject(index) ?: continue
            val device = entityToDevice(account, entity) ?: continue
            devices += device
            if (devices.size >= MAX_ENTITIES) break
        }
        devices
    }

    private fun validate(base: String, token: String, insecureTls: Boolean): HomeAssistantInfo {
        if (base.isBlank()) {
            throw HomePlatformException("HA_URL_MISSING", "Home Assistant 地址为空")
        }
        if (token.isBlank()) {
            throw HomePlatformException("HA_TOKEN_MISSING", "Home Assistant 长期访问令牌为空")
        }
        val config = runCatching {
            JSONObject(getText(base, token, "/api/config", insecureTls))
        }.getOrElse { failure ->
            throw failure.asHaFailure()
        }
        return HomeAssistantInfo(
            version = config.optString("version"),
            locationName = config.optString("location_name"),
        )
    }

    override suspend fun read(
        account: HomePlatformAccount,
        credentials: HomeCredentials,
        device: HomeDevice,
        sink: HomeCredentialSink,
    ): List<HomeCapability> = withContext(Dispatchers.IO) {
        val base = account.endpoint.normalizedBaseUrl()
        val token = credentials.secret.trim()
        val text = getText(base, token, "/api/states/${device.remoteId}", account.insecureTls)
        val entity = runCatching { JSONObject(text) }.getOrNull()
            ?: throw HomePlatformException("HA_BAD_RESPONSE", "Home Assistant 返回了无法解析的实体")
        entityToDevice(account, entity)?.capabilities.orEmpty()
    }

    override suspend fun write(
        account: HomePlatformAccount,
        credentials: HomeCredentials,
        device: HomeDevice,
        capability: HomeCapability,
        value: String,
        sink: HomeCredentialSink,
    ): List<HomeCapability> = withContext(Dispatchers.IO) {
        val base = account.endpoint.normalizedBaseUrl()
        val token = credentials.secret.trim()
        val domain = device.remoteId.substringBefore('.')
        val payload = JSONObject().put("entity_id", device.remoteId)
        val (serviceDomain, service) = serviceFor(domain, capability, value, payload)
        postJson(base, token, "/api/services/$serviceDomain/$service", payload.toString(), account.insecureTls)
        read(account, credentials, device, sink)
    }

    // ---------------------------------------------------------------- mapping

    private fun entityToDevice(account: HomePlatformAccount, entity: JSONObject): HomeDevice? {
        val entityId = entity.optString("entity_id").ifBlank { return null }
        val domain = entityId.substringBefore('.')
        if (domain !in supportedDomains) return null
        val attributes = entity.optJSONObject("attributes") ?: JSONObject()
        val state = entity.optString("state")
        return HomeDevice(
            id = "${account.id}:$entityId",
            accountId = account.id,
            platform = HomePlatform.HOME_ASSISTANT,
            remoteId = entityId,
            name = attributes.optString("friendly_name").ifBlank { entityId },
            category = categoryOf(domain),
            room = attributes.optString("area_name"),
            online = state != "unavailable" && state != "unknown" && state.isNotBlank(),
            capabilities = capabilitiesFor(domain, entity, attributes),
        )
    }

    private fun categoryOf(domain: String): HomeDeviceCategory = when (domain) {
        "climate" -> HomeDeviceCategory.CLIMATE
        "light" -> HomeDeviceCategory.LIGHT
        "switch", "input_boolean" -> HomeDeviceCategory.SWITCH
        "cover" -> HomeDeviceCategory.COVER
        "fan" -> HomeDeviceCategory.FAN
        "lock" -> HomeDeviceCategory.LOCK
        "vacuum" -> HomeDeviceCategory.VACUUM
        "media_player" -> HomeDeviceCategory.MEDIA
        "camera" -> HomeDeviceCategory.CAMERA
        "sensor", "binary_sensor" -> HomeDeviceCategory.SENSOR
        else -> HomeDeviceCategory.OTHER
    }

    private fun capabilitiesFor(
        domain: String,
        entity: JSONObject,
        attributes: JSONObject,
    ): List<HomeCapability> {
        val state = entity.optString("state")
        val result = mutableListOf<HomeCapability>()
        val power = {
            result += toggle("power", "Power", isOn(state), writable = true)
        }
        when (domain) {
            "climate" -> {
                power()
                val modes = stringArray(attributes.optJSONArray("hvac_modes"))
                if (modes.isNotEmpty()) {
                    result += enum(
                        key = "hvac_mode",
                        label = "Mode",
                        value = state.takeIf { it in modes } ?: modes.first(),
                        options = modes,
                    )
                }
                val min = attributes.optDouble("min_temp", Double.NaN)
                val max = attributes.optDouble("max_temp", Double.NaN)
                val target = attributes.optDouble("temperature", Double.NaN)
                if (!min.isNaN() && !max.isNaN()) {
                    result += range(
                        key = "temperature",
                        label = "Target temperature",
                        value = if (target.isNaN()) min else target,
                        min = min,
                        max = max,
                        step = attributes.optDouble("target_temp_step", 0.5),
                        unit = attributes.optString("temperature_unit", "°C"),
                    )
                }
                val fans = stringArray(attributes.optJSONArray("fan_modes"))
                if (fans.isNotEmpty()) {
                    result += enum(
                        key = "fan",
                        label = "Fan speed",
                        value = attributes.optString("fan_mode").takeIf { it in fans } ?: fans.first(),
                        options = fans,
                    )
                }
                val swings = stringArray(attributes.optJSONArray("swing_modes"))
                if (swings.isNotEmpty()) {
                    result += enum(
                        key = "swing",
                        label = "Swing",
                        value = attributes.optString("swing_mode").takeIf { it in swings } ?: swings.first(),
                        options = swings,
                    )
                }
                attributes.optDouble("current_temperature", Double.NaN).takeIf { !it.isNaN() }?.let {
                    result += text(
                        "current_temp", "Current temperature",
                        it.toString(), attributes.optString("temperature_unit", "°C"),
                    )
                }
                if (state.isNotBlank()) {
                    result += text("state", "State", prettyState(state))
                }
            }
            "light" -> {
                power()
                val supportsBrightness = attributes.has("brightness") ||
                    stringArray(attributes.optJSONArray("supported_color_modes")).isNotEmpty()
                if (supportsBrightness) {
                    val raw = attributes.optInt("brightness", 0)
                    result += range(
                        key = "brightness",
                        label = "Brightness",
                        value = (raw * 100.0 / 255.0).roundToInt().toDouble(),
                        min = 0.0,
                        max = 100.0,
                        step = 1.0,
                        unit = "%",
                    )
                }
            }
            "switch", "input_boolean" -> power()
            "cover" -> {
                val current = attributes.optInt("current_position", 50)
                result += range(
                    key = "position",
                    label = "Position",
                    value = current.toDouble(),
                    min = 0.0,
                    max = 100.0,
                    step = 1.0,
                    unit = "%",
                )
                if (state.isNotBlank()) result += text("state", "State", prettyState(state))
            }
            "fan" -> {
                power()
                val percentage = attributes.optInt("percentage", -1)
                result += range(
                    key = "fan",
                    label = "Fan speed",
                    value = percentage.coerceAtLeast(0).toDouble(),
                    min = 0.0,
                    max = 100.0,
                    step = 1.0,
                    unit = "%",
                )
            }
            "sensor", "binary_sensor" -> {
                result += text(
                    "state",
                    "State",
                    prettyState(state),
                    attributes.optString("unit_of_measurement"),
                )
            }
            "lock" -> {
                result += enum(
                    key = "lock",
                    label = "Lock",
                    value = state,
                    options = listOf("locked", "unlocked"),
                )
                result += text("state", "State", prettyState(state))
            }
            "vacuum" -> {
                result += text("state", "State", prettyState(state))
                result += enum(
                    key = "action",
                    label = "Action",
                    value = when (state) {
                        "docked" -> "dock"
                        "cleaning" -> "stop"
                        else -> "start"
                    },
                    options = listOf("start", "stop", "dock"),
                )
            }
            "media_player" -> {
                power()
                val volume = attributes.optDouble("volume_level", Double.NaN)
                if (!volume.isNaN()) {
                    result += range(
                        key = "volume",
                        label = "Volume",
                        value = (volume * 100).roundToInt().toDouble(),
                        min = 0.0,
                        max = 100.0,
                        step = 1.0,
                        unit = "%",
                    )
                }
                if (state.isNotBlank()) result += text("state", "State", prettyState(state))
            }
            "humidifier" -> {
                power()
                val humidity = attributes.optInt("humidity", -1)
                if (humidity in 0..100) {
                    result += range(
                        key = "humidity",
                        label = "Humidity",
                        value = humidity.toDouble(),
                        min = 0.0,
                        max = 100.0,
                        step = 1.0,
                        unit = "%",
                    )
                }
                if (state.isNotBlank()) result += text("state", "State", prettyState(state))
            }
            "water_heater" -> {
                power()
                val min = attributes.optDouble("min_temp", Double.NaN)
                val max = attributes.optDouble("max_temp", Double.NaN)
                val target = attributes.optDouble("temperature", Double.NaN)
                if (!min.isNaN() && !max.isNaN()) {
                    result += range(
                        key = "temperature",
                        label = "Target temperature",
                        value = if (target.isNaN()) min else target,
                        min = min,
                        max = max,
                        step = 0.5,
                        unit = attributes.optString("temperature_unit", "°C"),
                    )
                }
                result += text("state", "State", prettyState(state))
            }
            "camera" -> result += text("state", "State", prettyState(state))
        }
        return result
    }

    // ---------------------------------------------------------------- services

    private fun serviceFor(
        domain: String,
        capability: HomeCapability,
        value: String,
        payload: JSONObject,
    ): Pair<String, String> {
        val on = value.equals("true", ignoreCase = true) || value.equals("on", ignoreCase = true)
        return when (capability.key) {
            "power" -> when (domain) {
                "light" -> "light" to if (on) "turn_on" else "turn_off"
                "switch", "input_boolean" -> "switch" to if (on) "turn_on" else "turn_off"
                "fan" -> "fan" to if (on) "turn_on" else "turn_off"
                "media_player" -> "media_player" to if (on) "turn_on" else "turn_off"
                "humidifier" -> "humidifier" to if (on) "turn_on" else "turn_off"
                "water_heater" -> "water_heater" to if (on) "turn_on" else "turn_off"
                "cover" -> "cover" to if (on) "open_cover" else "close_cover"
                "climate" -> "climate" to if (on) "turn_on" else "turn_off"
                else -> unsupported(domain, capability.key)
            }
            "brightness" -> {
                payload.put("brightness_pct", value.toDoubleOrNull()?.roundToInt() ?: 100)
                "light" to "turn_on"
            }
            "temperature" -> when (domain) {
                "climate", "water_heater", "humidifier" -> {
                    payload.put("temperature", value.toDoubleOrNull() ?: return unsupported(domain, capability.key))
                    domain to "set_temperature"
                }
                else -> unsupported(domain, capability.key)
            }
            "hvac_mode" -> {
                payload.put("hvac_mode", value)
                "climate" to "set_hvac_mode"
            }
            "fan" -> when (domain) {
                "climate" -> {
                    payload.put("fan_mode", value)
                    "climate" to "set_fan_mode"
                }
                "fan" -> {
                    payload.put("percentage", value.toDoubleOrNull()?.roundToInt() ?: 0)
                    "fan" to "set_percentage"
                }
                else -> unsupported(domain, capability.key)
            }
            "swing" -> {
                payload.put("swing_mode", value)
                "climate" to "set_swing_mode"
            }
            "position" -> {
                payload.put("position", value.toDoubleOrNull()?.roundToInt() ?: 0)
                "cover" to "set_cover_position"
            }
            "volume" -> {
                val level = (value.toDoubleOrNull() ?: 0.0) / 100.0
                payload.put("volume_level", level)
                "media_player" to "volume_set"
            }
            "humidity" -> {
                payload.put("humidity", value.toDoubleOrNull()?.roundToInt() ?: 0)
                "humidifier" to "set_humidity"
            }
            "lock" -> when (value.lowercase()) {
                "locked", "lock" -> "lock" to "lock"
                "unlocked", "unlock" -> "lock" to "unlock"
                else -> unsupported(domain, capability.key)
            }
            "action" -> when (value.lowercase()) {
                "start" -> "vacuum" to "start"
                "stop" -> "vacuum" to "stop"
                "dock", "return" -> "vacuum" to "return_to_base"
                else -> unsupported(domain, capability.key)
            }
            else -> unsupported(domain, capability.key)
        }
    }

    private fun unsupported(domain: String, key: String): Nothing =
        throw HomePlatformException(
            "HA_UNSUPPORTED_CONTROL",
            "$domain 不支持控制项 $key",
        )

    // ---------------------------------------------------------------- http

    private fun getText(base: String, token: String, path: String, insecureTls: Boolean): String {
        val request = Request.Builder()
            .url(base + path)
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/json")
            .get()
            .build()
        return HomeHttp.execute(request, insecureTls)
    }

    private fun postJson(
        base: String,
        token: String,
        path: String,
        body: String,
        insecureTls: Boolean,
    ) {
        val request = Request.Builder()
            .url(base + path)
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/json")
            .post(body.toRequestBody(jsonMediaType))
            .build()
        HomeHttp.execute(request, insecureTls)
    }

    // ---------------------------------------------------------------- 错误归类

    /**
     * 把 OkHttp 的底层异常收敛成几个稳定错误码，接入页据此给出可执行的提示，
     * 而不是只丢一句「网络错误」。
     */
    private fun Throwable.asHaFailure(): HomePlatformException {
        val platform = this as? HomePlatformException
        if (platform != null) {
            return when (platform.code) {
                "HTTP_401", "HTTP_403" ->
                    HomePlatformException("HA_AUTH", "Home Assistant 拒绝了令牌（${platform.code}）")
                "HTTP_404" ->
                    HomePlatformException("HA_NOT_FOUND", "地址可连通，但接口不存在；确认端口是 8123 且没有多余路径")
                else -> platform
            }
        }
        findCause<UnknownHostException>()?.let {
            return HomePlatformException("HA_DNS", "无法解析主机名（${it.message ?: "DNS 失败"}）")
        }
        findCause<SSLException>()?.let {
            return HomePlatformException("HA_TLS", "TLS 证书校验失败（${it.message ?: "证书错误"}）")
        }
        findCause<SocketTimeoutException>()?.let {
            return HomePlatformException("HA_TIMEOUT", "连接超时（${it.message ?: "timeout"}）")
        }
        findCause<InterruptedIOException>()?.let {
            return HomePlatformException("HA_TIMEOUT", "连接超时（${it.message ?: "timeout"}）")
        }
        findCause<ConnectException>()?.let {
            return HomePlatformException("HA_CONNECT", "连接被拒绝（${it.message ?: "connect failed"}）")
        }
        return HomePlatformException("HA_UNREACHABLE", message ?: "网络错误")
    }

    private inline fun <reified T : Throwable> Throwable.findCause(): T? {
        var current: Throwable? = this
        while (current != null) {
            if (current is T) return current
            current = current.cause
        }
        return null
    }

    // ---------------------------------------------------------------- helpers

    private fun toggle(key: String, label: String, on: Boolean, writable: Boolean): HomeCapability =
        HomeCapability(
            key = key,
            label = label,
            kind = HomeCapabilityKind.TOGGLE,
            value = on.toString(),
            writable = writable,
        )

    private fun range(
        key: String,
        label: String,
        value: Double,
        min: Double,
        max: Double,
        step: Double,
        unit: String,
    ): HomeCapability = HomeCapability(
        key = key,
        label = label,
        kind = HomeCapabilityKind.RANGE,
        value = if (value % 1.0 == 0.0) value.toLong().toString() else value.toString(),
        min = min,
        max = max,
        step = step,
        unit = unit,
        writable = true,
    )

    private fun enum(
        key: String,
        label: String,
        value: String,
        options: List<String>,
    ): HomeCapability = HomeCapability(
        key = key,
        label = label,
        kind = HomeCapabilityKind.ENUM,
        value = value,
        options = options,
        writable = true,
    )

    private fun text(
        key: String,
        label: String,
        value: String,
        unit: String = "",
    ): HomeCapability = HomeCapability(
        key = key,
        label = label,
        kind = HomeCapabilityKind.TEXT,
        value = value,
        unit = unit,
        writable = false,
    )

    private fun stringArray(array: JSONArray?): List<String> {
        if (array == null) return emptyList()
        return (0 until array.length()).mapNotNull { index ->
            array.opt(index)?.toString()?.takeIf { it.isNotBlank() }
        }
    }

    private fun isOn(state: String): Boolean {
        val lower = state.lowercase()
        return lower !in setOf("off", "unavailable", "unknown", "closed", "locked", "idle", "")
    }

    private fun prettyState(state: String): String = state.replace('_', ' ')

    private const val MAX_ENTITIES = 500
}
