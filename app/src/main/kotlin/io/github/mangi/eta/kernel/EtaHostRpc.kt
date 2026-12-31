package io.github.mangi.eta.kernel

import java.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/**
 * 主内核的宿主服务 RPC 调度器。
 *
 * 协议是一问一答的 JSON 信封：
 * - 成功：`{"ok":true,"result":...}`
 * - 失败：`{"ok":false,"error":{"code":"...","message":"..."}}`
 *
 * 调用方（隔离脚本进程）只能指定方法名和参数，owner 由宿主从当前激活的插件身份注入，
 * 因此脚本不能伪造其他插件的存储命名空间。
 */
object EtaHostRpc {
    const val MAX_METHOD_CHARS = 64
    const val MAX_PAYLOAD_BYTES = 1024 * 1024
    const val MAX_RESULT_BYTES = 4 * 1024 * 1024
    const val MAX_CALLS_PER_EXECUTION = 128

    private val METHOD_PATTERN = Regex("^[a-z][a-z0-9._-]{1,63}$")
    private val SIDECAR_METHOD_PATTERN = Regex("^[a-zA-Z0-9][a-zA-Z0-9._-]{1,63}$")

    fun dispatch(
        services: EtaServiceContainer,
        ownerId: String,
        method: String,
        payloadJson: String,
    ): String {
        if (!METHOD_PATTERN.matches(method) || method.length > MAX_METHOD_CHARS) {
            return failure("HOST_METHOD_INVALID", "host method is invalid")
        }
        if (payloadJson.toByteArray(Charsets.UTF_8).size > MAX_PAYLOAD_BYTES) {
            return failure("HOST_PAYLOAD_TOO_LARGE", "host payload exceeds limit")
        }
        val payload = runCatching { JSONObject(payloadJson) }.getOrNull()
            ?: return failure("HOST_PAYLOAD_INVALID", "host payload must be a JSON object")
        val envelope = try {
            route(services, ownerId, method, payload)
        } catch (error: IllegalArgumentException) {
            failure("HOST_PAYLOAD_INVALID", error.message?.take(240) ?: "host payload is invalid")
        } catch (error: Throwable) {
            failure("HOST_SERVICE_FAILED", error.message?.take(240) ?: "host service failed")
        }
        if (envelope.toByteArray(Charsets.UTF_8).size > MAX_RESULT_BYTES) {
            return failure("HOST_RESULT_TOO_LARGE", "host result exceeds limit")
        }
        return envelope
    }

    private fun route(services: EtaServiceContainer, ownerId: String, method: String, payload: JSONObject): String {
        return when (method) {
            "host.info" -> {
                val info = services.get(EtaHostServiceKeys.HOST_INFO).info()
                success(
                    JSONObject()
                        .put("applicationId", info.applicationId)
                        .put("versionName", info.versionName)
                        .put("versionCode", info.versionCode),
                )
            }

            "skills.list" -> {
                val skills = services.get(EtaHostServiceKeys.SKILLS).list().map { skill ->
                    JSONObject()
                        .put("id", skill.id)
                        .put("name", skill.name)
                        .put("description", skill.description)
                }
                success(JSONArray(skills))
            }

            "skills.read" -> {
                val id = payload.optString("id").trim()
                if (id.isBlank() || id.length > 120) {
                    return failure("HOST_PAYLOAD_INVALID", "skill id is invalid")
                }
                val skill = services.get(EtaHostServiceKeys.SKILLS).read(id)
                    ?: return failure("SKILL_NOT_FOUND", "skill $id is not installed")
                success(
                    JSONObject()
                        .put("id", skill.id)
                        .put("name", skill.name)
                        .put("body", skill.bodyMarkdown)
                        .put("references", JSONArray(skill.references)),
                )
            }

            "settings.get" -> {
                val values = services.get(EtaHostServiceKeys.SETTINGS).read(ownerId)
                    ?: return failure("SETTINGS_UNAVAILABLE", "plugin $ownerId has no readable settings")
                val result = JSONObject()
                values.forEach { (key, value) -> result.put(key, value) }
                success(result)
            }

            "sidecar.list" -> {
                val result = services.get(EtaHostServiceKeys.SIDECARS).list().map { sidecar ->
                    JSONObject()
                        .put("id", sidecar.id)
                        .put("displayName", sidecar.displayName)
                        .put("kind", sidecar.kind.name)
                }
                success(JSONArray(result))
            }

            "sidecar.health" -> sidecarEnvelope {
                val health = services.get(EtaHostServiceKeys.SIDECARS).health(ownerId)
                success(
                    JSONObject()
                        .put("available", health.available)
                        .put("version", health.version ?: JSONObject.NULL)
                        .put("protocol", health.protocol ?: JSONObject.NULL)
                        .put("capabilities", JSONArray(health.capabilities.sorted()))
                        .put("detail", health.detail ?: JSONObject.NULL),
                )
            }

            "runtime.exec" -> sidecarEnvelope {
                val runtime = payload.optString("runtime").trim().lowercase()
                val script = payload.optString("script")
                if (runtime !in setOf("python", "python3", "node", "nodejs")) {
                    return@sidecarEnvelope failure("RUNTIME_UNSUPPORTED", "unsupported runtime: $runtime")
                }
                if (script.isBlank() || script.length > 64 * 1024) {
                    return@sidecarEnvelope failure("RUNTIME_SCRIPT_INVALID", "runtime script is blank or too large")
                }
                val args = payload.opt("args")?.let { JSONTokener(it.toString()).nextValue() }
                val timeoutMs = payload.optLong("timeoutMs", 60_000L).coerceIn(1000L, 120_000L)
                val raw = services.get(EtaHostServiceKeys.SIDECARS).executeRuntime(ownerId, runtime, script, args?.toString() ?: "{}", timeoutMs)
                val parsed = runCatching { JSONTokener(raw).nextValue() }.getOrDefault(raw)
                success(parsed)
            }

            "sidecar.invokePluginTool" -> sidecarEnvelope {
                val targetPlugin = payload.optString("plugin").trim()
                val targetTool = payload.optString("tool").trim()
                if (!METHOD_PATTERN.matches(targetPlugin) || !SIDECAR_METHOD_PATTERN.matches(targetTool)) {
                    return@sidecarEnvelope failure("HOST_PAYLOAD_INVALID", "sidecar plugin tool target is invalid")
                }
                val args = when {
                    !payload.has("args") || payload.isNull("args") -> JSONObject()
                    payload.optJSONObject("args") != null -> payload.getJSONObject("args")
                    else -> return@sidecarEnvelope failure("HOST_PAYLOAD_INVALID", "sidecar plugin tool args must be a JSON object")
                }
                val raw = services.get(EtaHostServiceKeys.SIDECARS).invokePluginTool(ownerId, targetPlugin, targetTool, args.toString())
                val parsed = runCatching { JSONTokener(raw).nextValue() }.getOrDefault(raw)
                success(parsed)
            }

            "sidecar.call" -> sidecarEnvelope {
                val callMethod = payload.optString("method").trim()
                if (!SIDECAR_METHOD_PATTERN.matches(callMethod)) {
                    return@sidecarEnvelope failure("HOST_PAYLOAD_INVALID", "sidecar method is invalid")
                }
                val params = when {
                    !payload.has("params") || payload.isNull("params") -> JSONObject()
                    payload.optJSONObject("params") != null -> payload.getJSONObject("params")
                    else -> return@sidecarEnvelope failure("HOST_PAYLOAD_INVALID", "sidecar params must be a JSON object")
                }
                val raw = services.get(EtaHostServiceKeys.SIDECARS).call(ownerId, callMethod, params.toString())
                val parsed = runCatching { JSONTokener(raw).nextValue() }.getOrDefault(raw)
                success(parsed)
            }

            "host.model.complete" -> {
                try {
                    val response = services.get(EtaHostServiceKeys.LLM).complete(ownerId, payload.toString())
                    success(
                        JSONObject()
                            .put("content", response.content)
                            .put("model", response.model)
                            .put("providerName", response.providerName)
                            .put("finishReason", response.finishReason),
                    )
                } catch (error: EtaHostModelException) {
                    failure(error.code, error.message)
                }
            }

            "services.list" -> {
                val listed = services.get(EtaHostServiceKeys.PLUGIN_SERVICES).list(ownerId).map { service ->
                    JSONObject()
                        .put("id", service.id)
                        .put("provider", service.providerId)
                        .put("methods", JSONArray(service.methods.sorted()))
                }
                success(JSONArray(listed))
            }

            "services.call" -> {
                val serviceId = payload.optString("service").trim()
                val callMethod = payload.optString("method").trim()
                if (!METHOD_PATTERN.matches(serviceId)) {
                    return failure("HOST_PAYLOAD_INVALID", "plugin service id is invalid")
                }
                if (!SIDECAR_METHOD_PATTERN.matches(callMethod)) {
                    return failure("HOST_PAYLOAD_INVALID", "plugin service method is invalid")
                }
                val args = when {
                    !payload.has("args") || payload.isNull("args") -> JSONObject()
                    payload.optJSONObject("args") != null -> payload.getJSONObject("args")
                    else -> return failure("HOST_PAYLOAD_INVALID", "plugin service args must be a JSON object")
                }
                val raw = services.get(EtaHostServiceKeys.PLUGIN_SERVICES).call(ownerId, serviceId, callMethod, args.toString())
                val parsed = runCatching { JSONTokener(raw).nextValue() }.getOrDefault(raw)
                success(parsed)
            }

            "events.recent" -> {
                val limit = payload.optInt("limit", 16).coerceIn(1, 64)
                val events = services.get(EtaHostServiceKeys.EVENTS).recent(limit).map { record ->
                    JSONObject()
                        .put("sequence", record.sequence)
                        .put("type", record.event.javaClass.simpleName.ifBlank { record.event.javaClass.name })
                        .put("delivered", record.delivered)
                        .put("timestampMillis", record.timestampMillis)
                }
                success(JSONArray(events))
            }

            "storage.read" -> {
                val path = payload.requirePath()
                val storage = services.get(EtaHostServiceKeys.STORAGE)
                val bytes = storage.read(ownerId, path)
                    ?: return failure("STORAGE_NOT_FOUND", "file is missing or too large")
                success(
                    JSONObject()
                        .put("path", path)
                        .put("dataBase64", Base64.getEncoder().encodeToString(bytes)),
                )
            }

            "storage.write" -> {
                val path = payload.requirePath()
                val encoded = payload.optString("dataBase64")
                val bytes = runCatching { Base64.getDecoder().decode(encoded) }.getOrNull()
                    ?: return failure("HOST_PAYLOAD_INVALID", "dataBase64 is invalid")
                val written = services.get(EtaHostServiceKeys.STORAGE).write(ownerId, path, bytes)
                if (!written) return failure("STORAGE_WRITE_REJECTED", "file was rejected by storage limits")
                success(JSONObject().put("path", path).put("written", true))
            }

            "storage.list" -> {
                val prefix = payload.optString("prefix", "").take(240)
                val paths = services.get(EtaHostServiceKeys.STORAGE).list(ownerId, prefix)
                success(JSONObject().put("paths", JSONArray(paths)))
            }

            "storage.delete" -> {
                val path = payload.requirePath()
                val deleted = services.get(EtaHostServiceKeys.STORAGE).delete(ownerId, path)
                success(JSONObject().put("path", path).put("deleted", deleted))
            }

            else -> failure("HOST_METHOD_UNKNOWN", "unknown host method: $method")
        }
    }

    private inline fun sidecarEnvelope(block: () -> String): String = try {
        block()
    } catch (error: EtaSidecarException) {
        failure(error.code, error.message?.take(240) ?: error.code)
    }

    private fun JSONObject.requirePath(): String {
        val path = optString("path").trim()
        require(path.isNotBlank() && path.length <= 240) { "path is invalid" }
        return path
    }

    fun success(result: Any?): String = JSONObject()
        .put("ok", true)
        .put("result", result ?: JSONObject.NULL)
        .toString()

    fun failure(code: String, message: String): String = JSONObject()
        .put("ok", false)
        .put(
            "error",
            JSONObject()
                .put("code", code)
                .put("message", message.take(300)),
        )
        .toString()
}