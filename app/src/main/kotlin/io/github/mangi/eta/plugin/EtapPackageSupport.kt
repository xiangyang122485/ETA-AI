package io.github.mangi.eta.plugin

import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.zip.ZipFile
import io.github.mangi.eta.agent.scheduler.ScheduledTaskEvents
import io.github.mangi.eta.agent.terminal.RuntimeArtifact
import io.github.mangi.eta.agent.terminal.RuntimeCatalog
import io.github.mangi.eta.agent.terminal.RuntimeFamily
import io.github.mangi.eta.agent.terminal.RuntimePayload
import io.github.mangi.eta.agent.terminal.RuntimeVersion
import io.github.mangi.eta.agent.terminal.linux.VerifiedArtifact
import io.github.mangi.eta.kernel.EtaMiddlewareStage
import io.github.mangi.eta.kernel.EtaUiNode
import io.github.mangi.eta.kernel.EtaUiSlotContribution
import io.github.mangi.eta.kernel.EtaUiSlotValidationException
import io.github.mangi.eta.kernel.EtaUiSlotValidator
import io.github.mangi.eta.kernel.EtaUiSlots
import io.github.mangi.eta.kernel.EtaUiTextStyle
import io.github.mangi.eta.kernel.EtaUiTone
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import io.github.mangi.eta.data.model.ScheduledTask
import io.github.mangi.eta.data.model.ScheduledTaskCapabilities
import io.github.mangi.eta.data.model.ScheduledTaskSchedule
import io.github.mangi.eta.data.model.ScheduledTaskTriggerKind
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import io.github.mangi.eta.plugin.EtapPackageLoader.MAX_AGENT_PRESETS
import io.github.mangi.eta.plugin.EtapPackageLoader.MAX_EXPANDED_BYTES
import io.github.mangi.eta.plugin.EtapPackageLoader.MAX_JSON_DEPTH
import io.github.mangi.eta.plugin.EtapPackageLoader.MAX_PROMPT_TEXT_LENGTH
import io.github.mangi.eta.plugin.EtapPackageLoader.MAX_THEME_ASSET_BYTES
import io.github.mangi.eta.plugin.EtapPackageLoader.MAX_THEME_ASSET_DIMENSION


    internal const val MANIFEST_ENTRY = "manifest.json"
    internal val SCRIPT_PATH = Regex("^(tools|hooks|events)/[a-zA-Z0-9._-]{1,80}\\.js$")
    internal val PROVIDER_SCRIPT_PATH = Regex("^providers/[a-zA-Z0-9._-]{1,80}\\.js$")
    internal val MULTIMODAL_PROVIDER_SCRIPT_PATH = Regex("^providers/[a-zA-Z0-9._-]{1,80}\\.js$")
    internal val SIDECAR_SCRIPT_PATH = Regex("^sidecar/[A-Za-z0-9][A-Za-z0-9@._+-]{0,79}(/[A-Za-z0-9@][A-Za-z0-9@._+-]{0,79}){0,10}\\.(mjs|js|cjs)$")
    // 侧车模块除 JS/JSON 外还需携带运行时读取的资源（DSH 插件自带的 presets/*.yml 等）。
    internal val SIDECAR_ANY_FILE = Regex("^sidecar/[A-Za-z0-9@][A-Za-z0-9@._+-]{0,79}(/[A-Za-z0-9@][A-Za-z0-9@._+-]{0,79}){0,10}\\.(mjs|js|cjs|json|ya?ml|md|txt|toml|html|css|svg)$")
    internal val SIDECAR_ANY_BINARY = Regex("^sidecar/[A-Za-z0-9@][A-Za-z0-9@._+-]{0,79}(/[A-Za-z0-9@][A-Za-z0-9@._+-]{0,79}){0,10}\\.(node|wasm)$")
    internal val SIDECAR_DIRECTORY_PATH = Regex("^sidecar/([A-Za-z0-9@._+-]{1,80}/)+$")
    internal val SIDECAR_RELATIVE_ENTRY = Regex("^[A-Za-z0-9][A-Za-z0-9@._+-]{0,79}(/[A-Za-z0-9@][A-Za-z0-9@._+-]{0,79}){0,10}\\.(mjs|js|cjs)$")
    internal val SIDECAR_RELATIVE_FILE = Regex("^[A-Za-z0-9@][A-Za-z0-9@._+-]{0,79}(/[A-Za-z0-9@][A-Za-z0-9@._+-]{0,79}){0,10}\\.(mjs|js|cjs|json|ya?ml|md|txt|toml|html|css|svg)$")
    internal val SIDECAR_RELATIVE_BINARY = Regex("^[A-Za-z0-9@][A-Za-z0-9@._+-]{0,79}(/[A-Za-z0-9@][A-Za-z0-9@._+-]{0,79}){0,10}\\.(node|wasm)$")
    internal val SIDECAR_PLUGIN_ID = Regex("^[a-z][a-z0-9._-]{1,63}$")
    internal val SIDECAR_TOOL_PATTERN = Regex("^[a-zA-Z0-9][a-zA-Z0-9._-]{0,63}$")
    internal val SIDECAR_TOOL_AGENT_NAME = Regex("^[a-z][a-z0-9_]{0,39}$")
    internal val SIDECAR_SERVICE_ID = Regex("^[A-Za-z][A-Za-z0-9._-]{1,79}$")
    internal val THEME_ASSET_PATH = Regex("^assets/(theme|startup)/[a-zA-Z0-9._-]{1,80}\\.(png|jpe?g)$", RegexOption.IGNORE_CASE)
    internal val V8_MODULE_FILE_PATH = Regex("^(lib|modules|node_modules)/([A-Za-z0-9@._-]+/)*[A-Za-z0-9@._-]+\\.(js|cjs|mjs|json)$")
    internal val RESOURCE_FILE_PATH = Regex("^((resources|skills|references|ui)/|assets/docs/)([A-Za-z0-9@][A-Za-z0-9@._+-]{0,79}/)*[A-Za-z0-9@][A-Za-z0-9@._+-]{0,79}\\.(md|markdown|txt|rst|adoc|json|jsonl|ya?ml|toml|ini|properties|conf|csv|tsv|xml|html?|css|svg|sql|sh|bash|zsh|py|js|mjs|cjs|ts)$", RegexOption.IGNORE_CASE)
    internal val RESOURCE_DIRECTORY_PATH = Regex("^((resources|skills|references|ui)/|assets/docs/)([A-Za-z0-9@._+-]{1,80}/)*$", RegexOption.IGNORE_CASE)
    internal val V8_MODULE_DIRECTORY_PATH = Regex("^(lib|modules|node_modules)/([A-Za-z0-9@._-]+/)*$")
    /**
     * 兼容 V8 插件与 DSH 社区包常见的三种 agentPresets 写法：
     * 数组、{ presets: [...] }、以 id 为 key 的对象映射，以及单个描述对象。
     */
    internal fun agentPresetPayloadArray(packageJson: JSONObject): JSONArray? {
        val container = when {
            packageJson.has("agentPresets") -> packageJson
            else -> packageJson.optJSONObject("manifest")?.takeIf { it.has("agentPresets") } ?: return null
        }
        return when (val value = container.opt("agentPresets")) {
            is JSONArray -> value
            is JSONObject -> {
                val nested = value.optJSONArray("presets")
                if (nested != null) return nested
                if (value.has("id") || value.has("name") || value.has("title")) {
                    return JSONArray().put(value)
                }
                val result = JSONArray()
                val keys = value.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val item = value.opt(key) as? JSONObject ?: continue
                    val copy = JSONObject(item.toString())
                    if (copy.optString("id").isBlank()) copy.put("id", key)
                    result.put(copy)
                }
                result
            }
            else -> null
        }
    }

    internal val PAYLOAD_ID = Regex("^[a-z0-9][a-z0-9._-]{1,63}$")
    internal val EXECUTION_BACKEND_ID = Regex("^[a-z][a-z0-9._-]{1,63}$")
    internal val BROWSER_PROVIDER_ID = Regex("^[a-z][a-z0-9._-]{1,63}$")
    internal val PLUGIN_SERVICE_ID = Regex("^[a-z][a-z0-9._-]{1,63}$")
    internal val PLUGIN_SERVICE_METHOD = Regex("^[a-zA-Z0-9][a-zA-Z0-9._-]{0,63}$")
    internal val RUNTIME_FAMILY_ID = Regex("^[a-z][a-z0-9-]{1,23}$")
    internal val RUNTIME_VERSION = Regex("^[A-Za-z0-9][A-Za-z0-9._+-]{0,40}$")
    internal val RUNTIME_ARTIFACT_ID = Regex("^[a-z0-9][a-z0-9._-]{1,63}$")
    internal val RUNTIME_FILE_NAME = Regex("^[A-Za-z0-9][A-Za-z0-9._+-]{0,127}$")
    internal val RUNTIME_SHA256 = Regex("^[0-9a-f]{64}$")
    internal val RUNTIME_COMMAND = Regex("^[a-zA-Z0-9][a-zA-Z0-9._+-]{0,63}$")
    internal val CONNECTOR_CATALOG_ID = Regex("^[a-z0-9][a-z0-9._-]{1,63}$")
    internal val CONNECTOR_KEY_PARAM = Regex("^[A-Za-z_][A-Za-z0-9_.-]{0,40}$")
    internal val CONNECTOR_ENV_KEY = Regex("^[A-Za-z_][A-Za-z0-9_]{0,63}$")
    internal val CONNECTOR_OAUTH_PATH = Regex("^/[A-Za-z0-9/_-]{1,64}$")
    internal val CONNECTOR_COLOR = Regex("^#([0-9A-Fa-f]{6}|[0-9A-Fa-f]{8})$")
    internal val CONNECTOR_CATEGORIES = setOf("office", "email", "dev", "data", "collab", "design", "commerce", "cloud", "bot", "local")
    internal val CONNECTOR_AUTHS = setOf("oauth", "bearer", "headers", "url_key", "public", "command", "manual", "custom")
    internal val PACKAGE_NAME_PATTERN = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+$")
    internal val BROWSER_ACTIONS = setOf("navigate", "get_readable", "get_text", "find_elements", "click", "type", "scroll", "screenshot", "get_page_info", "go_back", "go_forward", "reload", "wait_for_selector")
    internal val BROWSER_READ_ACTIONS = setOf("get_readable", "get_text", "find_elements", "screenshot", "get_page_info", "wait_for_selector")

    internal fun isSafeMcpHttpUrl(raw: String): Boolean {
        val url = raw.toHttpUrlOrNull() ?: return false
        if (!url.isHttps || url.username.isNotEmpty() || url.password.isNotEmpty() || url.query != null || url.fragment != null) {
            return false
        }
        val host = url.host.lowercase().trimEnd('.')
        if (host == "localhost" || host.endsWith(".localhost") || host.endsWith(".local")) return false
        if (host.startsWith("127.") || host == "::1" || host == "0.0.0.0") return false
        val octets = host.split('.')
        if (octets.size == 4 && octets.all { it.toIntOrNull() in 0..255 }) {
            val a = octets[0].toInt()
            val b = octets[1].toInt()
            if (a == 10 || a == 0 || a == 127 || (a == 169 && b == 254) ||
                (a == 172 && b in 16..31) || (a == 192 && b == 168) || a >= 224
            ) return false
        }
        return true
    }

    internal fun rejectUnsupportedTrustMetadata(json: JSONObject) {
        val unsupportedKey = json.keys().asSequence().firstOrNull { key ->
            val normalized = key.lowercase().replace("_", "").replace("-", "")
            normalized.contains("publisher") ||
                normalized.contains("signer") ||
                normalized.contains("signedby") ||
                normalized.contains("signature") ||
                normalized.contains("signingkey") ||
                normalized.contains("trust") ||
                normalized == "key" || normalized == "keys" ||
                normalized.contains("keyid") ||
                normalized.contains("publickey") ||
                normalized.contains("privatekey") ||
                normalized.contains("verificationkey") ||
                normalized.contains("certificate") ||
                normalized.contains("rotation") ||
                normalized.contains("revocation") ||
                normalized.contains("revoked")
        }
        require(unsupportedKey == null) { "ETAP_TRUST_METADATA_UNSUPPORTED" }
    }

    /**
     * 旧版 DSH 转换没有保留 cordis.patch.yml，会把预设配置塞进 sidecarPlugins[].config。
     * 只要残留 config 同时带有 id/name/description/order 且包本身与 preset 有关，就恢复成 Agent 预设。
     */
    internal fun extractLegacyDshAgentPresets(packageJson: JSONObject, manifestId: String, manifestName: String): JSONArray {
        val result = JSONArray()
        val sidecarPlugins = packageJson.optJSONArray("sidecarPlugins") ?: return result
        for (index in 0 until sidecarPlugins.length()) {
            if (result.length() >= MAX_AGENT_PRESETS) break
            val item = sidecarPlugins.optJSONObject(index) ?: continue
            val compat = item.optString("compat").lowercase()
            if (compat.isNotEmpty() && compat !in setOf("cordis", "dsh")) continue
            val config = item.optJSONObject("config") ?: continue
            val id = config.optString("id").trim()
            val name = config.optString("name").trim()
            val description = config.optString("description").trim()
            if (!config.has("order") || id.isEmpty() || name.isEmpty() || description.isEmpty()) continue
            val pluginId = item.optString("id")
            val looksLikePreset = manifestId.contains("preset", ignoreCase = true) ||
                manifestName.contains("preset", ignoreCase = true) ||
                pluginId.contains("preset", ignoreCase = true) ||
                config.has("plugins")
            if (!looksLikePreset || !PAYLOAD_ID.matches(id)) continue
            val descriptor = JSONObject()
                .put("id", id)
                .put("name", name.take(64))
                .put("description", description.take(512))
                .put("order", config.optInt("order", 100 + index).coerceIn(0, 10_000))
            val chatMode = id == "chatmode" || name.contains("聊天")
            if (chatMode) {
                descriptor.put("terminalTools", false)
                    .put("browserTools", true)
                    .put("deviceDirectTools", false)
                    .put("deviceSensitiveReadTools", false)
                    .put("deviceSensitiveActionTools", false)
                    .put("subagentTools", false)
            } else {
                listOf("terminalTools", "browserTools", "deviceDirectTools", "deviceSensitiveReadTools",
                    "deviceSensitiveActionTools", "subagentTools").forEach { key ->
                    if (config.has(key) && !config.isNull(key)) descriptor.put(key, config.optBoolean(key))
                }
            }
            val guidance = config.optString("promptGuidance").trim().ifEmpty { description }
            descriptor.put("promptGuidance", guidance.take(MAX_PROMPT_TEXT_LENGTH))
            result.put(descriptor)
        }
        return result
    }

    internal fun requireKeys(json: JSONObject, allowed: Set<String>, required: Set<String>) {
        val keys = json.keys().asSequence().toSet()
        require(keys.all { it in allowed } && keys.containsAll(required)) { "ETAP_PAYLOAD_FIELDS_INVALID" }
    }

    internal fun validateJsonStructure(text: String) {
        var index = 0
        fun skipWhitespace() {
            while (index < text.length && text[index].isWhitespace()) index++
        }
        fun parseString(): String {
            val start = index
            index++
            while (index < text.length) {
                when (text[index++]) {
                    '\\' -> index++
                    '\"' -> return JSONObject("{${text.substring(start, index)}:null}").keys().next()
                }
            }
            error("ETAP_JSON_INVALID")
        }
        fun parseValue(depth: Int) {
            skipWhitespace()
            require(depth <= MAX_JSON_DEPTH) { "ETAP_JSON_DEPTH_INVALID" }
            when (text.getOrNull(index)) {
                '{' -> {
                    index++
                    skipWhitespace()
                    val keys = mutableSetOf<String>()
                    if (text.getOrNull(index) == '}') { index++; return }
                    while (true) {
                        skipWhitespace()
                        val key = parseString()
                        require(keys.add(key)) { "ETAP_JSON_DUPLICATE_KEY" }
                        skipWhitespace()
                        require(text.getOrNull(index++) == ':') { "ETAP_JSON_INVALID" }
                        parseValue(depth + 1)
                        skipWhitespace()
                        when (text.getOrNull(index++)) {
                            '}' -> return
                            ',' -> Unit
                            else -> error("ETAP_JSON_INVALID")
                        }
                    }
                }
                '[' -> {
                    index++
                    skipWhitespace()
                    if (text.getOrNull(index) == ']') { index++; return }
                    while (true) {
                        parseValue(depth + 1)
                        skipWhitespace()
                        when (text.getOrNull(index++)) {
                            ']' -> return
                            ',' -> Unit
                            else -> error("ETAP_JSON_INVALID")
                        }
                    }
                }
                '\"' -> parseString()
                null -> error("ETAP_JSON_INVALID")
                else -> {
                    while (index < text.length && text[index] !in charArrayOf(',', '}', ']', ' ', '\n', '\r', '\t')) index++
                }
            }
        }
        parseValue(0)
        skipWhitespace()
        require(index == text.length) { "ETAP_JSON_INVALID" }
    }

    internal fun decodeUtf8(bytes: ByteArray): String = Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(bytes))
        .toString()

    internal fun validateThemeImageBytes(bytes: ByteArray) {
        require(bytes.size in 1..MAX_THEME_ASSET_BYTES) { "ETAP_THEME_ASSET_SIZE_INVALID" }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        require(bounds.outWidth in 1..MAX_THEME_ASSET_DIMENSION && bounds.outHeight in 1..MAX_THEME_ASSET_DIMENSION) {
            "ETAP_THEME_ASSET_INVALID"
        }
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            ?: error("ETAP_THEME_ASSET_INVALID")
        try {
            require(bitmap.width == bounds.outWidth && bitmap.height == bounds.outHeight) { "ETAP_THEME_ASSET_INVALID" }
        } finally {
            bitmap.recycle()
        }
    }

    internal fun buildSidecarToolScript(pluginId: String, tool: String): String {
        val pluginJson = JSONObject.quote(pluginId)
        val toolJson = JSONObject.quote(tool)
        return """(function () {
  var envelope = hostCall("sidecar.invokePluginTool", { plugin: $pluginJson, tool: $toolJson, args: (args && typeof args === "object") ? args : {} });
  var parsed = JSON.parse(envelope);
  if (!parsed || parsed.ok !== true) {
    var error = parsed && parsed.error ? parsed.error : {};
    throw new Error((error.code || "SIDECAR_CALL_FAILED") + ": " + (error.message || "sidecar tool call failed"));
  }
  return parsed.result;
})()"""
    }

    internal fun isSafeResourcePath(path: String): Boolean = path.isNotBlank() && path.length <= 512 &&
        path.split('/').all { it.isNotEmpty() && it != "." && it != ".." }

    internal fun isSafeV8ModuleDirectory(name: String): Boolean {
        if (!V8_MODULE_DIRECTORY_PATH.matches(name) || name.length > 200) return false
        return name.dropLast(1).split('/').none { it.isEmpty() || it == "." || it == ".." }
    }

    internal fun isSafeV8ModuleFile(name: String): Boolean {
        if (!V8_MODULE_FILE_PATH.matches(name) || name.length > 200) return false
        return name.split('/').none { it.isEmpty() || it == "." || it == ".." }
    }

    internal fun isSafeSidecarRelativePath(path: String): Boolean =
        path.isNotEmpty() && path.split('/').all { it.isNotEmpty() && it != "." && it != ".." }

    internal fun readBounded(
        input: java.io.InputStream,
        perEntryLimit: Int,
        expanded: IntArray,
    ): ByteArray {
        input.use { source ->
            val output = ByteArrayOutputStream(minOf(perEntryLimit, 8192))
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val count = source.read(buffer)
                if (count < 0) break
                require(output.size() + count <= perEntryLimit) { "ETAP_ENTRY_TOO_LARGE" }
                expanded[0] += count
                require(expanded[0] <= MAX_EXPANDED_BYTES) { "ETAP_EXPANDED_SIZE_INVALID" }
                output.write(buffer, 0, count)
            }
            return output.toByteArray()
        }
    }
}

internal fun String.isPublicRuntimeHost(): Boolean {
    val host = lowercase()
    return host.isNotEmpty() && host != "localhost" && !host.endsWith(".localhost") &&
        host != "::1" && !host.startsWith("127.") && !host.startsWith("10.") &&
        !host.startsWith("192.168.") && !host.startsWith("169.254.") &&
        !RUNTIME_PRIVATE_172.containsMatchIn(host)
}

internal val RUNTIME_PRIVATE_172 = Regex("^172\\.(1[6-9]|2[0-9]|3[01])\\.")
