package io.github.mangi.eta.agent.extension

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject

internal object AgentExtensionPackageBuilder {
    private val SCRIPT_PATH = Regex("^(tools|hooks|events)/[A-Za-z0-9._-]{1,80}\\.js$")
    private val ASSET_PATH = Regex("^assets/(theme|startup)/[A-Za-z0-9._-]{1,80}\\.(png|jpe?g)$", RegexOption.IGNORE_CASE)

    fun validateMcpEndpoint(raw: String): String {
        val url = raw.trim().toHttpUrlOrNull() ?: error("MCP_SERVER_URL_INVALID")
        require(url.isHttps && url.username.isEmpty() && url.password.isEmpty() && url.query == null && url.fragment == null) {
            "MCP_SERVER_HTTPS_REQUIRED"
        }
        val host = url.host.lowercase().trimEnd('.')
        require(':' !in host) { "MCP_SERVER_HOST_NOT_PUBLIC" }
        require(host != "localhost" && !host.endsWith(".localhost") && !host.endsWith(".local")) {
            "MCP_SERVER_HOST_NOT_PUBLIC"
        }
        require(!host.startsWith("127.") && host != "::1" && host != "0.0.0.0") { "MCP_SERVER_HOST_NOT_PUBLIC" }
        val octets = host.split('.')
        if (octets.size == 4 && octets.all { it.toIntOrNull() in 0..255 }) {
            val first = octets[0].toInt()
            val second = octets[1].toInt()
            require(first != 0 && first != 10 && first != 127 && first < 224 &&
                !(first == 169 && second == 254) && !(first == 172 && second in 16..31) &&
                !(first == 192 && second == 168)) { "MCP_SERVER_HOST_NOT_PUBLIC" }
        }
        return url.toString()
    }

    fun buildSkillArchive(id: String, description: String, instructions: String): ByteArray {
        require(Regex("^[a-z0-9]+(-[a-z0-9]+)*$").matches(id)) { "SKILL_ID_INVALID" }
        require(description.isNotBlank() && description.length <= 1024) { "SKILL_DESCRIPTION_INVALID" }
        require(instructions.isNotBlank() && instructions.toByteArray(Charsets.UTF_8).size <= 512 * 1024) {
            "SKILL_INSTRUCTIONS_INVALID"
        }
        val skillText = "---\nname: $id\ndescription: $description\n---\n\n$instructions\n"
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            zip.putNextEntry(ZipEntry("$id/SKILL.md"))
            zip.write(skillText.toByteArray(Charsets.UTF_8))
            zip.closeEntry()
        }
        return output.toByteArray()
    }

    fun build(
        manifest: JSONObject,
        files: JSONObject,
        contributions: JSONObject = JSONObject(),
        assetsBase64: JSONObject = JSONObject(),
    ): ByteArray {
        require(files.length() + assetsBase64.length() <= 32) { "ETAP_TOO_MANY_ENTRIES" }
        val entries = linkedMapOf<String, ByteArray>()
        val packageManifest = JSONObject(contributions.toString())
        require(!packageManifest.has("manifest")) { "ETAP_MANIFEST_OVERRIDE_FORBIDDEN" }
        packageManifest.put("manifest", JSONObject(manifest.toString()))
        if (files.has("tools.json")) {
            require(!packageManifest.has("tools")) { "ETAP_TOOLS_DUPLICATE" }
            val toolsJson = files.optJSONArray("tools.json") ?: error("ETAP_TOOLS_PAYLOAD_INVALID")
            packageManifest.put("tools", JSONArray(toolsJson.toString()))
        }
        val manifestText = packageManifest.toString()
        val manifestBytes = manifestText.toByteArray(Charsets.UTF_8)
        require(manifestBytes.size <= 1024 * 1024) { "ETAP_EXPANDED_SIZE_INVALID" }
        entries["manifest.json"] = manifestBytes
        var totalBytes = manifestBytes.size
        files.keys().forEach { path ->
            if (path == "tools.json") return@forEach
            require(SCRIPT_PATH.matches(path)) { "ETAP_ENTRY_PATH_INVALID" }
            val content = files.opt(path) as? String ?: error("ETAP_SCRIPT_CONTENT_INVALID")
            val bytes = content.toByteArray(Charsets.UTF_8)
            require(bytes.size <= 128 * 1024) { "ETAP_SCRIPT_TOO_LARGE" }
            totalBytes += bytes.size
            require(totalBytes <= 1024 * 1024) { "ETAP_EXPANDED_SIZE_INVALID" }
            entries[path] = bytes
        }
        var assetBytes = 0
        assetsBase64.keys().forEach { path ->
            require(ASSET_PATH.matches(path)) { "ETAP_ENTRY_PATH_INVALID" }
            val encoded = assetsBase64.opt(path) as? String ?: error("ETAP_ASSET_CONTENT_INVALID")
            require(encoded.length <= 4 * 1024 * 1024) { "ETAP_THEME_ASSETS_TOO_LARGE" }
            val bytes = java.util.Base64.getDecoder().decode(encoded)
            require(bytes.size <= 2 * 1024 * 1024) { "ETAP_THEME_ASSET_TOO_LARGE" }
            assetBytes += bytes.size
            require(assetBytes <= 3 * 1024 * 1024) { "ETAP_THEME_ASSETS_TOO_LARGE" }
            totalBytes += bytes.size
            require(totalBytes <= 4 * 1024 * 1024) { "ETAP_EXPANDED_SIZE_INVALID" }
            entries[path] = bytes
        }
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            entries.forEach { (path, bytes) ->
                zip.putNextEntry(ZipEntry(path))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        val result = output.toByteArray()
        require(result.size in 1..4 * 1024 * 1024) { "ETAP_ARCHIVE_SIZE_INVALID" }
        return result
    }
}
