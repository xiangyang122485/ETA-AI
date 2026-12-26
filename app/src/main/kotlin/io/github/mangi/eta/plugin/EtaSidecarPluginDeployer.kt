package io.github.mangi.eta.plugin

import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject

/**
 * 把 ETAP 包声明的侧车插件整理成 Node 侧车可加载的目录布局。
 *
 * 这里只做纯文本装配，不执行任何脚本：每个 ETAP 包最多贡献 8 个模块，宿主总计最多部署 32 个模块；
 * 模块目录名由包 owner 与模块 id 组成，避免不同包之间因同名目录互相覆盖。
 */
internal object EtaSidecarPluginDeployer {
    const val SAMPLE_PLUGIN_ID = "eta.sample.text"
    const val MAX_DEPLOYED_PLUGINS = 32

    private val ID_PATTERN = Regex("^[a-z0-9][a-z0-9._-]{1,63}$")
    private val SERVICE_PATTERN = Regex("^[a-z][a-z0-9._-]{1,79}$")
    private val ENTRY_PATTERN = Regex("^[A-Za-z0-9][A-Za-z0-9@._+-]{0,79}(/[A-Za-z0-9@][A-Za-z0-9@._+-]{0,79}){0,10}\\.(mjs|js|cjs)$")
    private val FILE_PATTERN = Regex("^[A-Za-z0-9@][A-Za-z0-9@._+-]{0,79}(/[A-Za-z0-9@][A-Za-z0-9@._+-]{0,79}){0,10}\\.(mjs|js|cjs|json)$")
    private val BINARY_FILE_PATTERN = Regex("^[A-Za-z0-9@][A-Za-z0-9@._+-]{0,79}(/[A-Za-z0-9@][A-Za-z0-9@._+-]{0,79}){0,10}\\.(node|wasm)$")

    data class Bundle(
        val ownerId: String,
        val pluginId: String,
        val name: String,
        val version: String,
        val script: String,
        val provides: List<String> = emptyList(),
        val requires: List<String> = emptyList(),
        val timeoutMs: Int = 3000,
        val compat: String = "eta",
        val entry: String = "index.mjs",
        val files: Map<String, String> = emptyMap(),
        val binaryFiles: Map<String, ByteArray> = emptyMap(),
        val config: String = "{}",
        val installDependencies: Boolean = false,
        val allowInstallScripts: Boolean = false,
    ) {
        val modules: Map<String, String>
            get() = files.ifEmpty { mapOf("index.mjs" to script) }
    }

    /** 返回相对 plugins 根目录的 `路径 -> 文本内容`；包含内置示例模块。 */
    fun desiredFiles(
        bundles: List<Bundle>,
        sampleManifest: String,
        sampleScript: String,
    ): Map<String, String> {
        val files = sortedMapOf<String, String>()
        if (sampleManifest.isNotBlank() && sampleScript.isNotBlank()) {
            files["$SAMPLE_PLUGIN_ID/plugin.json"] = sampleManifest
            files["$SAMPLE_PLUGIN_ID/index.mjs"] = sampleScript
        }
        val usedIds = mutableSetOf(SAMPLE_PLUGIN_ID)
        val remaining = (MAX_DEPLOYED_PLUGINS - files.keys.map { it.substringBefore('/') }.toSet().size).coerceAtLeast(0)
        val accepted = bundles.asSequence()
            .filter { it.isValid() }
            .sortedWith(compareBy<Bundle> { it.ownerId }.thenBy { it.pluginId })
            .filter { usedIds.add(it.pluginId) }
            .take(remaining)
            .toList()
        accepted.forEach { bundle ->
            val folder = folderFor(bundle.ownerId, bundle.pluginId)
            files["$folder/plugin.json"] = manifestJson(bundle)
            val packageJson = bundle.modules["package.json"]
                ?.takeIf { it.isNotBlank() && runCatching { JSONObject(it) }.isSuccess }
                ?: PACKAGE_JSON
            files["$folder/package.json"] = packageJson
            bundle.modules.toSortedMap().forEach { (relative, source) ->
                if (relative != "package.json") files["$folder/$relative"] = source
            }
        }
        return files
    }

    /** 返回相对 plugins 根目录的原生二进制文件（.node/.wasm），由宿主按字节写入 rootfs。 */
    fun desiredBinaryFiles(bundles: List<Bundle>): Map<String, ByteArray> {
        val files = sortedMapOf<String, ByteArray>()
        val usedIds = mutableSetOf(SAMPLE_PLUGIN_ID)
        bundles.asSequence()
            .filter { it.isValid() && it.binaryFiles.isNotEmpty() }
            .sortedWith(compareBy<Bundle> { it.ownerId }.thenBy { it.pluginId })
            .filter { usedIds.add(it.pluginId) }
            .take(MAX_DEPLOYED_PLUGINS)
            .forEach { bundle ->
                val folder = folderFor(bundle.ownerId, bundle.pluginId)
                bundle.binaryFiles.toSortedMap().forEach { (relative, content) ->
                    files["$folder/$relative"] = content
                }
            }
        return files
    }

    fun folderFor(ownerId: String, pluginId: String): String = "pkg__${ownerId}__${pluginId}"

    /** 稳定摘要：路径与内容都参与，用于检测插件集合变化后是否需要重启侧车进程。 */
    fun digest(files: Map<String, String>, binaryFiles: Map<String, ByteArray> = emptyMap()): String {
        val sha = MessageDigest.getInstance("SHA-256")
        files.toSortedMap().forEach { (path, content) ->
            sha.update(path.toByteArray(Charsets.UTF_8))
            sha.update(0)
            sha.update(content.toByteArray(Charsets.UTF_8))
            sha.update(0)
        }
        binaryFiles.toSortedMap().forEach { (path, content) ->
            sha.update(path.toByteArray(Charsets.UTF_8))
            sha.update(0)
            sha.update(content)
            sha.update(0)
        }
        return sha.digest().joinToString("") { byte -> "%02x".format(byte) }
    }

    /** 按插件目录分别计算摘要，键为 plugin.json 里的插件 id；用于单插件热重载的增量目标计算。 */
    fun pluginDigests(files: Map<String, String>, binaryFiles: Map<String, ByteArray> = emptyMap()): Map<String, String> {
        val folders = (files.keys + binaryFiles.keys)
            .map { it.substringBefore('/') }
            .filter { it.isNotBlank() }
            .toSortedSet()
        val result = sortedMapOf<String, String>()
        folders.forEach { folder ->
            val prefix = "$folder/"
            val folderFiles = files.filterKeys { it.startsWith(prefix) }
            val folderBinary = binaryFiles.filterKeys { it.startsWith(prefix) }
            val id = folderFiles["${prefix}plugin.json"]
                ?.let { runCatching { JSONObject(it).optString("id") }.getOrNull() }
                ?.takeIf { it.isNotBlank() }
                ?: folder
            result[id] = digest(folderFiles, folderBinary)
        }
        return result
    }

    /** 返回新增、内容变化或已移除的插件 id 列表（稳定排序）。 */
    fun changedPluginIds(previous: Map<String, String>, current: Map<String, String>): List<String> =
        (previous.keys + current.keys)
            .filter { previous[it] != current[it] }
            .distinct()
            .sorted()

    private fun manifestJson(bundle: Bundle): String {
        val config = runCatching { JSONObject(bundle.config.ifBlank { "{}" }) }.getOrNull() ?: JSONObject()
        return JSONObject()
            .put("id", bundle.pluginId)
            .put("owner", bundle.ownerId)
            .put("name", bundle.name.trim().take(120).ifBlank { bundle.pluginId })
            .put("version", bundle.version.trim().take(64).ifBlank { "1.0.0" })
            .put("entry", bundle.entry)
            .put("provides", JSONArray(bundle.provides))
            .put("requires", JSONArray(bundle.requires))
            .put("compat", bundle.compat)
            .put("config", config)
            .put("timeoutMs", bundle.timeoutMs.coerceIn(100, EtapPackageLoader.MAX_SIDECAR_TIMEOUT_MS))
            .apply {
                if (bundle.installDependencies) put("installDependencies", true)
                if (bundle.allowInstallScripts) put("allowInstallScripts", true)
            }
            .toString()
    }

    private fun Bundle.isValid(): Boolean {
        val moduleFiles = modules
        val binaries = this.binaryFiles
        return ID_PATTERN.matches(ownerId) &&
            ID_PATTERN.matches(pluginId) &&
            script.isNotBlank() &&
            script.toByteArray(Charsets.UTF_8).size <= EtapPackageLoader.MAX_SIDECAR_SCRIPT_BYTES &&
            ENTRY_PATTERN.matches(entry) && isSafeRelativePath(entry) &&
            entry in moduleFiles &&
            moduleFiles.size + binaries.size <= EtapPackageLoader.MAX_SIDECAR_BUNDLE_FILES &&
            (moduleFiles.values.sumOf { it.toByteArray(Charsets.UTF_8).size } +
                binaries.values.sumOf { it.size }) <= EtapPackageLoader.MAX_SIDECAR_BUNDLE_BYTES &&
            moduleFiles.all { (path, source) ->
                FILE_PATTERN.matches(path) && isSafeRelativePath(path) && source.isNotBlank() &&
                    source.toByteArray(Charsets.UTF_8).size <= EtapPackageLoader.MAX_SIDECAR_SCRIPT_BYTES &&
                    (!path.endsWith(".json") || runCatching { org.json.JSONTokener(source).nextValue() }.isSuccess)
            } &&
            binaries.all { (path, content) ->
                BINARY_FILE_PATTERN.matches(path) && isSafeRelativePath(path) &&
                    path !in moduleFiles && content.size in 1..EtapPackageLoader.MAX_SIDECAR_BINARY_BYTES
            } &&
            script == moduleFiles[entry] &&
            (!allowInstallScripts || installDependencies) &&
            config.toByteArray(Charsets.UTF_8).size <= EtapPackageLoader.MAX_SIDECAR_CONFIG_BYTES &&
            runCatching { JSONObject(config.ifBlank { "{}" }) }.isSuccess &&
            provides.size <= EtapPackageLoader.MAX_SIDECAR_SERVICES &&
            requires.size <= EtapPackageLoader.MAX_SIDECAR_SERVICES &&
            provides.distinct().size == provides.size &&
            requires.distinct().size == requires.size &&
            provides.all(SERVICE_PATTERN::matches) &&
            requires.all(SERVICE_PATTERN::matches) &&
            timeoutMs in 100..EtapPackageLoader.MAX_SIDECAR_TIMEOUT_MS &&
            compat in setOf("eta", "cordis")
    }

    private fun isSafeRelativePath(path: String): Boolean =
        path.isNotEmpty() && path.split('/').all { it.isNotEmpty() && it != "." && it != ".." }

    private const val PACKAGE_JSON = "{\"type\":\"module\"}"
}