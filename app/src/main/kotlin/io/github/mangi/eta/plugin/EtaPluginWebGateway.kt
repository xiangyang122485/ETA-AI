package io.github.mangi.eta.plugin

import org.json.JSONObject

/**
 * 把 ETAP 声明的 Web 路由映射到宿主的本地 HTTP 网关。
 * 路径形如 `/plugins/<ownerId>/<routePath>`，只有插件已启用且 UI 能力有效时才可访问。
 */
internal object EtaPluginWebGateway {
    const val PREFIX = "/plugins/"
    const val MAX_REQUEST_BODY = 1024 * 1024
    const val MAX_RESPONSE_BODY = 2 * 1024 * 1024
    private const val MAX_RESPONSE_HEADERS = 32
    private const val MAX_HEADER_VALUE = 2048
    private const val DEFAULT_CONTENT_TYPE = "application/json; charset=utf-8"

    data class Request(
        val method: String,
        val target: String,
        val headers: Map<String, String>,
        val body: ByteArray,
    )

    data class Response(
        val status: Int,
        val body: String,
        val contentType: String,
        val headers: Map<String, String>,
    )

    fun handle(host: PluginHost?, request: Request): Response? {
        val path = request.target.substringBefore('?')
        if (!path.startsWith(PREFIX)) return null
        val rest = path.removePrefix(PREFIX)
        val ownerId = rest.substringBefore('/', "")
        val routePath = rest.substringAfter('/', "").trim('/')
        if (ownerId.isBlank() || routePath.isBlank()) return notFound()
        if (host == null) return notFound()

        val active = host.activeExtensionsWithOwner(ExtensionPoints.WEB_ROUTES)
            .filter { (owner, _) -> owner == ownerId && PluginCapability.UI in host.grantedCapabilities(owner) }
            .map { it.second }
        val samePath = active.filter { it.path == routePath }
        if (samePath.isEmpty()) return notFound()

        val method = request.method.uppercase()
        val route = samePath.firstOrNull { it.method.equals(method, ignoreCase = true) }
            ?: return error(
                status = 405,
                code = "WEB_ROUTE_METHOD_NOT_ALLOWED",
                message = "route $routePath does not accept $method",
                headers = mapOf("allow" to samePath.map { it.method }.distinct().sorted().joinToString(", ")),
            )
        if (request.body.size > MAX_REQUEST_BODY) {
            return error(413, "WEB_ROUTE_REQUEST_TOO_LARGE", "request body exceeds $MAX_REQUEST_BODY bytes")
        }
        val generation = host.activationGeneration(ownerId) ?: return notFound()
        if (!host.isActiveContribution(ownerId, generation, ExtensionPoints.WEB_ROUTES, route)) return notFound()

        val headers = JSONObject()
        val normalizedHeaders = request.headers.entries.associate { it.key.lowercase() to it.value }
        listOf("content-type", "accept", "x-request-id").forEach { key ->
            normalizedHeaders[key]?.let { headers.put(key, it) }
        }
        val payload = JSONObject()
            .put("method", method)
            .put("routeId", route.id)
            .put("path", route.path)
            .put("query", request.target.substringAfter('?', ""))
            .put("headers", headers)
            .put("body", request.body.toString(Charsets.UTF_8))

        val raw = try {
            host.executeWebRoute(ownerId, generation, route, payload.toString()) {
                host.activationGeneration(ownerId) != generation
            }
        } catch (failure: Throwable) {
            host.recordCrash(ownerId, generation, failure)
            return error(502, "WEB_ROUTE_EXECUTION_FAILED", "plugin web route failed")
        }
        return try {
            parseResponse(raw)
        } catch (failure: IllegalArgumentException) {
            host.recordCrash(ownerId, generation, failure)
            error(502, "WEB_ROUTE_RESPONSE_INVALID", failure.message ?: "invalid plugin web route response")
        }
    }

    internal fun parseResponse(raw: String): Response {
        val json = runCatching { JSONObject(raw) }
            .getOrElse { throw IllegalArgumentException("plugin web route must return a JSON object") }
        val status = if (json.has("status")) {
            val value = json.opt("status")
            require(value is Int && value in 200..599) { "route status must be between 200 and 599" }
            value
        } else {
            200
        }
        val contentType = if (json.has("contentType")) {
            val value = json.optString("contentType")
            require(value.isNotBlank() && value.length <= 128 && value.none { it == '\r' || it == '\n' }) {
                "route contentType is invalid"
            }
            value
        } else {
            DEFAULT_CONTENT_TYPE
        }
        val headers = linkedMapOf("x-content-type-options" to "nosniff")
        val rawHeaders = json.optJSONObject("headers")
        if (rawHeaders != null) {
            require(rawHeaders.length() <= MAX_RESPONSE_HEADERS) { "route returns too many headers" }
            rawHeaders.keys().forEach { original ->
                val key = original.lowercase()
                require(key.startsWith("x-") && key != "x-content-type-options") {
                    "route header $original is not allowed"
                }
                val value = rawHeaders.opt(original)?.toString().orEmpty()
                require(value.length <= MAX_HEADER_VALUE && value.none { it == '\r' || it == '\n' }) {
                    "route header $original value is invalid"
                }
                headers[key] = value
            }
        }
        val body = when (val value = json.opt("body")) {
            null, JSONObject.NULL -> ""
            is String -> value
            is JSONObject, is org.json.JSONArray -> value.toString()
            else -> value.toString()
        }
        require(body.toByteArray(Charsets.UTF_8).size <= MAX_RESPONSE_BODY) {
            "route response exceeds $MAX_RESPONSE_BODY bytes"
        }
        return Response(status, body, contentType, headers)
    }

    private fun notFound(): Response = error(404, "WEB_ROUTE_NOT_FOUND", "no active plugin web route at this path")

    private fun error(status: Int, code: String, message: String, headers: Map<String, String> = emptyMap()): Response {
        val body = JSONObject()
            .put("ok", false)
            .put("error", JSONObject().put("code", code).put("message", message))
            .toString()
        return Response(
            status = status,
            body = body,
            contentType = DEFAULT_CONTENT_TYPE,
            headers = headers + ("x-content-type-options" to "nosniff"),
        )
    }
}
