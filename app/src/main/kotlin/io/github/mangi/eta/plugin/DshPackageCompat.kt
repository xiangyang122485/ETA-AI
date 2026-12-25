package io.github.mangi.eta.plugin

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject

/**
 * DSH 风格插件包的兼容导入：把声明式的 Skills 与 Prompts 迁移为 Eta 原生 ETAP 包。
 *
 * DSH 的 Node/Cordis 执行代码不能进入 QuickJS 沙箱，转换时不会执行或复制这些脚本；
 * 工具依赖由包内说明或兼容层告知用户，避免让模型误以为原 Node 工具已在手机端可用。
 */
internal object DshPackageCompat {
    private const val MAX_SOURCE_BYTES = 4 * 1024 * 1024
    private const val MAX_ENTRIES = 512
    private const val MAX_SKILL_BYTES = 64 * 1024
    private const val MAX_SKILLS = 16
    private const val MAX_PROMPTS = 16
    private const val MAX_PROMPT_CHARS = 4_000
    private const val MAX_ID_LENGTH = 64

    data class Conversion(
        val converted: Boolean,
        val bytes: ByteArray,
        val pluginId: String? = null,
        val skillCount: Int = 0,
        val promptCount: Int = 0,
        val unsupportedToolHints: List<String> = emptyList(),
        val sidecarEmbedded: Boolean = false,
    )

    fun convertIfNeeded(bytes: ByteArray): Conversion {
        if (bytes.size !in 1..MAX_SOURCE_BYTES) return Conversion(false, bytes)
        val entries = readEntries(bytes) ?: return Conversion(false, bytes)
        val packagePath = entries.keys
            .filter { it == "package.json" || it.endsWith("/package.json") }
            .filterNot { it.contains("node_modules/") }
            .minByOrNull { it.count { ch -> ch == '/' } }
            ?: return Conversion(false, bytes)
        val rootPrefix = packagePath.removeSuffix("package.json")
        if (entries.containsKey("${rootPrefix}manifest.json")) return Conversion(false, bytes)
        val packageJson = runCatching { JSONObject(entries.getValue(packagePath)) }.getOrNull()
            ?: return Conversion(false, bytes)
        val looksLikeDsh = packageJson.has("dsh") ||
            (0 until (packageJson.optJSONArray("keywords")?.length() ?: 0)).any {
                packageJson.optJSONArray("keywords")?.optString(it) in setOf("dsh-plugin", "deepseek-harness")
            } || entries.containsKey("${rootPrefix}cordis.patch.yml")
        if (!looksLikeDsh) return Conversion(false, bytes)

        val packageName = packageJson.optString("name").ifBlank { "unnamed-plugin" }
        val version = packageJson.optString("version").trim().takeIf { it.isNotEmpty() } ?: "1.0.0"
        val description = packageJson.optString("description").trim()
        val baseId = sanitizeBase(packageName)
        val manifestId = "dsh.$baseId".take(MAX_ID_LENGTH).trimEnd('.', '-', '_')
        val idRoot = manifestId.take(40)

        val skills = JSONArray()
        val skillFiles = entries.keys
            .filter { it.startsWith("${rootPrefix}skills/") && it.endsWith("/SKILL.md") }
            .sorted()
        var skillIndex = 0
        for (path in skillFiles) {
            if (skills.length() >= MAX_SKILLS) break
            val raw = entries[path] ?: continue
            if (raw.toByteArray(Charsets.UTF_8).size > MAX_SKILL_BYTES) continue
            val instructions = raw.trim()
            if (instructions.isEmpty()) continue
            val front = parseFrontMatter(instructions)
            val folder = path.removePrefix("${rootPrefix}skills/").removeSuffix("/SKILL.md")
                .substringAfterLast('/').ifBlank { "skill" }
            val skillName = front["name"]?.takeIf { it.isNotBlank() } ?: folder
            val skillDescription = front["description"]?.takeIf { it.isNotBlank() } ?: description
            val skillId = "${idRoot}.s${skillIndex++}".take(MAX_ID_LENGTH)
            skills.put(
                JSONObject()
                    .put("id", skillId)
                    .put("name", skillName.take(120))
                    .put("description", skillDescription.take(500))
                    .put("instructions", instructions),
            )
        }

        val prompts = JSONArray()
        val promptFiles = entries.keys
            .filter { path ->
                val relative = path.removePrefix(rootPrefix)
                !path.startsWith("${rootPrefix}skills/") &&
                    (relative.startsWith("prompts/") || relative.startsWith("prompt/") || relative.startsWith("context/")) &&
                    relative.endsWith(".md")
            }
            .sorted()
        var promptIndex = 0
        for (path in promptFiles) {
            if (prompts.length() >= MAX_PROMPTS) break
            val raw = entries[path]?.trim().orEmpty()
            if (raw.isEmpty()) continue
            val text = raw.take(MAX_PROMPT_CHARS).trim()
            if (text.isEmpty()) continue
            prompts.put(
                JSONObject()
                    .put("id", "${idRoot}.p${promptIndex++}".take(MAX_ID_LENGTH))
                    .put("text", text)
                    .put("priority", 100),
            )
        }

        val scriptText = entries.entries
            .filter { it.key.startsWith("${rootPrefix}lib/") && it.key.endsWith(".js") }
            .joinToString("\n") { it.value }

        // 单入口 Cordis/DSH 模块可由辅内核的兼容适配层加载；只打包入口源码，不解析依赖树。
        val mainCandidate = packageJson.optString("main").trim().trimStart('.', '/')
        val entryCandidates = listOf(mainCandidate, "lib/index.js", "lib/index.mjs", "index.js", "index.mjs")
            .filter { it.isNotEmpty() && !it.contains("..") }
            .distinct()
        val cordisEntry = entryCandidates.firstNotNullOfOrNull { relative ->
            val source = entries["${rootPrefix}$relative"] ?: return@firstNotNullOfOrNull null
            val bytesInEntry = source.toByteArray(Charsets.UTF_8).size
            if (bytesInEntry !in 1..EtapPackageLoader.MAX_SIDECAR_SCRIPT_BYTES) return@firstNotNullOfOrNull null
            if (!Regex("\\bexport\\s+(async\\s+)?(function|const|let|var)\\b|\\bexport\\s*\\{").containsMatchIn(source)) {
                return@firstNotNullOfOrNull null
            }
            source
        }
        val cordisPluginId = "dsh.${baseId.take(40)}.cordis"
        val toolHints = Regex("tool[s]?\\.register\\s*\\(").findAll(scriptText).count().let { count ->
            if (count > 0) {
                if (cordisEntry != null) listOf("原包含 $count 处 Node/Cordis 工具注册，已打包为 Cordis 兼容侧车模块，启用并授予 sidecar_plugin 后可运行")
                else listOf("原包含 $count 处 Node/Cordis 工具注册，脚本未被执行或迁移")
            } else emptyList()
        }

        if (skills.length() == 0 && prompts.length() == 0) {
            val note = buildString {
                appendLine("# ${packageName} 兼容说明")
                if (description.isNotEmpty()) appendLine().appendLine(description)
                if (cordisEntry != null) {
                    appendLine().appendLine("此插件由 DSH 包转换而来；入口模块已打包为 Cordis 兼容侧车模块，启用并授予 sidecar_plugin 后由辅内核运行，不在 QuickJS 沙箱中执行。")
                    appendLine().appendLine("兼容入口只覆盖 apply(ctx)/inject/tools.register/systemPrompt.section 与 logger；依赖 npm 包或宿主专有服务的模块可能初始化失败。")
                } else {
                    appendLine().appendLine("此插件由 DSH 声明式包转换而来；它只包含 Node/Cordis 执行逻辑，Eta 沙箱不会运行这些脚本。")
                }
                if (toolHints.isNotEmpty()) appendLine().appendLine(toolHints.joinToString("\n"))
            }.trim()
            skills.put(
                JSONObject()
                    .put("id", "${idRoot}.compat".take(MAX_ID_LENGTH))
                    .put("name", "${packageName.take(80)} 兼容说明")
                    .put("description", "原 DSH 插件的声明式迁移说明与执行边界")
                    .put("instructions", note.take(MAX_SKILL_BYTES)),
            )
        }

        val capabilities = JSONArray()
        if (skills.length() > 0) capabilities.put(PluginCapability.SKILLS)
        if (prompts.length() > 0) capabilities.put(PluginCapability.PROMPT)
        if (cordisEntry != null) capabilities.put(PluginCapability.SIDECAR_PLUGIN)
        val manifest = JSONObject()
            .put("id", manifestId)
            .put("name", packageName.take(120))
            .put("version", version.take(64))
            .put("runtime", PluginRuntime.JS.name)
            .put("defaultEnabled", false)
            .put("essential", false)
            .put("capabilities", capabilities)
            .put("requires", JSONArray())
            .put("maxCrashes", 1)
        val etap = JSONObject().put("manifest", manifest)
        if (skills.length() > 0) etap.put("skills", skills)
        if (prompts.length() > 0) etap.put("promptSegments", prompts)
        if (cordisEntry != null) {
            etap.put(
                "sidecarPlugins",
                JSONArray().put(
                    JSONObject()
                        .put("id", cordisPluginId)
                        .put("entry", "sidecar/module.mjs")
                        .put("compat", "cordis")
                        .put("timeoutMs", EtapPackageLoader.MAX_SIDECAR_TIMEOUT_MS),
                ),
            )
        }

        val archive = ByteArrayOutputStream().use { output ->
            ZipOutputStream(output).use { zip ->
                zip.putNextEntry(ZipEntry("manifest.json"))
                zip.write(etap.toString().toByteArray(Charsets.UTF_8))
                zip.closeEntry()
                if (cordisEntry != null) {
                    zip.putNextEntry(ZipEntry("sidecar/module.mjs"))
                    zip.write(cordisEntry.toByteArray(Charsets.UTF_8))
                    zip.closeEntry()
                }
            }
            output.toByteArray()
        }
        return Conversion(
            converted = true,
            bytes = archive,
            pluginId = manifestId,
            skillCount = skills.length(),
            promptCount = prompts.length(),
            unsupportedToolHints = toolHints,
            sidecarEmbedded = cordisEntry != null,
        )
    }

    private fun readEntries(bytes: ByteArray): Map<String, String>? {
        if (bytes.size >= 2 && bytes[0] == 0x1f.toByte() && bytes[1] == 0x8b.toByte()) {
            return runCatching { readTarGzEntries(bytes) }.getOrNull()
        }
        val result = LinkedHashMap<String, String>()
        var total = 0
        var count = 0
        runCatching {
            ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    if (entry.isDirectory) continue
                    if (++count > MAX_ENTRIES) error("too many entries")
                    val name = normalizeEntryName(entry.name)
                    if (name == null) continue
                    val data = ByteArrayOutputStream()
                    val buffer = ByteArray(8 * 1024)
                    while (true) {
                        val read = zip.read(buffer)
                        if (read < 0) break
                        total += read
                        if (total > MAX_SOURCE_BYTES) error("archive too large")
                        data.write(buffer, 0, read)
                    }
                    putTextEntry(result, name, data.toByteArray())
                }
            }
        }.onFailure { return null }
        return result
    }

    /** 支持 npm 风格 .tgz：GNU/ustar 头部 + PAX 路径扩展，只读取文本声明文件。 */
    private fun readTarGzEntries(bytes: ByteArray): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        var total = 0
        var count = 0
        var pendingLongName: String? = null
        var pendingPaxPath: String? = null
        GZIPInputStream(ByteArrayInputStream(bytes)).use { input ->
            val header = ByteArray(512)
            val buffer = ByteArray(8 * 1024)
            while (true) {
                if (!readFully(input, header, 0, 512)) break
                if (header.all { it == 0.toByte() }) break
                val shortName = cString(header, 0, 100)
                val prefix = cString(header, 345, 155)
                val size = parseOctal(header, 124, 12)
                require(size >= 0 && size <= MAX_SOURCE_BYTES && total + size <= MAX_SOURCE_BYTES) { "tar too large" }
                val type = header[156].toInt().toChar()
                val data = ByteArray(size.toInt())
                if (size > 0) require(readFully(input, data, 0, size.toInt())) { "truncated tar entry" }
                total += size.toInt()
                val padding = ((512 - (size % 512)) % 512).toInt()
                if (padding > 0) {
                    var remaining = padding
                    while (remaining > 0) {
                        val read = input.read(buffer, 0, minOf(buffer.size, remaining))
                        if (read < 0) break
                        remaining -= read
                    }
                }
                when (type) {
                    'L' -> {
                        pendingLongName = cString(data, 0, data.size)
                        continue
                    }
                    'x', 'g' -> {
                        val pax = String(data, Charsets.UTF_8)
                        pax.lineSequence().forEach { line ->
                            val space = line.indexOf(' ')
                            if (space > 0 && line.substring(space + 1).startsWith("path=")) {
                                pendingPaxPath = line.substring(space + 1).removePrefix("path=")
                            }
                        }
                        continue
                    }
                    '0', '\u0000' -> Unit
                    else -> {
                        pendingLongName = null
                        pendingPaxPath = null
                        continue
                    }
                }
                if (++count > MAX_ENTRIES) error("too many entries")
                val rawName = pendingPaxPath ?: pendingLongName ?: if (prefix.isNotEmpty()) "$prefix/$shortName" else shortName
                pendingLongName = null
                pendingPaxPath = null
                val name = normalizeEntryName(rawName) ?: continue
                putTextEntry(result, name, data)
            }
        }
        return result
    }

    private fun readFully(input: java.io.InputStream, target: ByteArray, offset: Int, length: Int): Boolean {
        var written = 0
        while (written < length) {
            val read = input.read(target, offset + written, length - written)
            if (read < 0) return false
            written += read
        }
        return true
    }

    private fun cString(bytes: ByteArray, offset: Int, length: Int): String {
        val end = (offset until minOf(bytes.size, offset + length))
            .firstOrNull { bytes[it] == 0.toByte() } ?: minOf(bytes.size, offset + length)
        return String(bytes, offset, (end - offset).coerceAtLeast(0), Charsets.UTF_8).trim()
    }

    private fun parseOctal(bytes: ByteArray, offset: Int, length: Int): Long {
        val text = String(bytes, offset, length, Charsets.US_ASCII).trim().trimEnd('\u0000').trim()
        if (text.isEmpty()) return 0L
        return text.toLongOrNull(8) ?: 0L
    }

    private fun normalizeEntryName(raw: String): String? {
        val name = raw.replace('\\', '/').trimStart('/').removePrefix("./")
        if (name.isEmpty() || name.contains('\u0000') || name.split('/').any { it == ".." }) return null
        return name
    }

    private fun putTextEntry(target: MutableMap<String, String>, name: String, text: ByteArray) {
        if (text.any { it == 0.toByte() }) return
        target[name] = text.toString(Charsets.UTF_8)
    }

    private fun sanitizeBase(raw: String): String {
        val cleaned = raw.lowercase()
            .replace(Regex("[^a-z0-9._-]+"), ".")
            .trim('.', '-', '_')
            .take(54)
            .trim('.', '-', '_')
        return cleaned.takeIf { it.length >= 2 } ?: "plugin"
    }

    private fun parseFrontMatter(text: String): Map<String, String> {
        if (!text.startsWith("---")) return emptyMap()
        val end = text.indexOf("\n---", startIndex = 3)
        if (end <= 0) return emptyMap()
        val yaml = text.substring(3, end)
        return yaml.lineSequence().mapNotNull { line ->
            val index = line.indexOf(':')
            if (index <= 0) return@mapNotNull null
            val key = line.substring(0, index).trim().lowercase()
            val value = line.substring(index + 1).trim().trim('"', '\'')
            if (key.isEmpty() || value.isEmpty()) null else key to value
        }.toMap()
    }
}
