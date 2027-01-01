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
 * DSH 的 Node/Cordis 执行代码不能进入 V8 标准插件沙箱；转换时只做源码打包，不执行脚本，
 * 并把可独立部署的 ESM 入口及其相对模块交给可选辅内核，静态识别到的工具声明生成 sidecarTools。
 */
internal object DshPackageCompat {
    private const val MAX_SOURCE_BYTES = 48 * 1024 * 1024
    private const val MAX_ENTRIES = 4096
    private const val MAX_SKILL_BYTES = 128 * 1024
    private const val MAX_SKILLS = 64
    private const val MAX_PROMPTS = 16
    private const val MAX_PROMPT_CHARS = 16_000
    private const val MAX_SYSTEM_PROMPT_CHARS = 64_000
    private const val MAX_ID_LENGTH = 64
    private const val MAX_PATCH_CONFIG_BYTES = 32 * 1024
    private const val DSH_AGENT_PRESET_PACKAGE = "@deepseek-ai/dsh-agent-preset"
    private const val MAX_AGENT_PRESETS = 32
    private val CORDIS_BUILTIN_SERVICES = setOf("tools", "systemPrompt", "logger", "sessions", "agents", "subagents", "skills", "attachments", "connectors", "sessionProjections", "commands", "workingDirectory", "userInteraction", "tokenMeter", "bash", "bashEnv", "fs", "compact", "jobs", "tasks", "subprocess", "web", "workspaceRegistry", "sessionQuery", "sessionController", "pty", "goals", "terminals", "agentTeams", "llm")

    data class Conversion(
        val converted: Boolean,
        val bytes: ByteArray,
        val pluginId: String? = null,
        val skillCount: Int = 0,
        val promptCount: Int = 0,
        val unsupportedToolHints: List<String> = emptyList(),
        val sidecarEmbedded: Boolean = false,
        val generatedToolCount: Int = 0,
        val generatedPromptCount: Int = 0,
    )

    fun convertIfNeeded(bytes: ByteArray, subdirectory: String? = null): Conversion {
        if (bytes.size !in 1..MAX_SOURCE_BYTES) return Conversion(false, bytes)
        val sourceArchive = readEntries(bytes) ?: return Conversion(false, bytes)
        val selectedArchive = if (subdirectory == null) sourceArchive else {
            selectSubdirectory(sourceArchive, subdirectory) ?: return Conversion(false, bytes)
        }
        val entries = selectedArchive.text
        val binaryEntries = selectedArchive.binary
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
            } || entries.containsKey("${rootPrefix}cordis.patch.yml") || hasCordisPeer(packageJson)
        if (!looksLikeDsh) return Conversion(false, bytes)

        val packageName = packageJson.optString("name").ifBlank { "unnamed-plugin" }
        val version = packageJson.optString("version").trim().takeIf { it.isNotEmpty() } ?: "1.0.0"
        val description = packageJson.optString("description").trim()
        val baseId = sanitizeBase(packageName)
        val manifestId = pluginIdForPackageName(packageName)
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

        // DSH 的 Agent 预设通过 cordis.patch.yml 里的 @deepseek-ai/dsh-agent-preset 挂载；
        // 转换时必须把它们摘出来变成 ETAP 原生 agentPresets，否则预设永远不会出现在加号 → Agent 模式里。
        val dshAgentPresets = extractDshAgentPresets(entries, rootPrefix, packageJson, idRoot)
        // 部分 DSH 插件（如 dsh-purge-community）把自带预设放在包内 presets/<name>/
        // {preset.yml,agent.cordis.yml}，由运行时代码读取后再注册。这里直接把这些声明式
        // 预设文件静态转成 ETAP 原生 agentPresets（V8 插件能力），不再依赖 Node 侧车注册。
        appendBundledDshAgentPresets(dshAgentPresets, entries, rootPrefix, idRoot)

        val scriptText = entries.entries
            .filter { it.key.startsWith("${rootPrefix}lib/") && it.key.endsWith(".js") }
            .joinToString("\n") { it.value }

        // 入口、package.json、同包模块与 node_modules 运行树一起打包给辅内核；不执行源码。
        val entryCandidates = (packageEntryCandidates(packageJson) + listOf(
            "lib/index.js", "lib/index.mjs", "lib/index.cjs", "index.js", "index.mjs", "index.cjs",
            "dist/index.js", "dist/index.mjs",
        )).distinct()
        val cordisEntryRelative = entryCandidates.firstOrNull { relative ->
            if (!isSafeBundlePath(relative)) return@firstOrNull false
            val source = entries["${rootPrefix}$relative"] ?: return@firstOrNull false
            val bytesInEntry = source.toByteArray(Charsets.UTF_8).size
            if (bytesInEntry !in 1..EtapPackageLoader.MAX_SIDECAR_SCRIPT_BYTES) return@firstOrNull false
            Regex("\\bexport\\s+(async\\s+)?(function|const|let|var)\\b|\\bexport\\s*\\{|\\bmodule\\.exports\\b|\\bexports\\.").containsMatchIn(source)
        }
        val moduleFiles = LinkedHashMap<String, String>()
        val moduleBinaries = LinkedHashMap<String, ByteArray>()
        if (cordisEntryRelative != null) {
            val entrySource = entries.getValue("${rootPrefix}$cordisEntryRelative")
            moduleFiles[cordisEntryRelative] = entrySource
            var totalBytes = entrySource.toByteArray(Charsets.UTF_8).size
            val packageJsonSource = entries["${rootPrefix}package.json"]
            if (packageJsonSource != null) {
                val bytes = packageJsonSource.toByteArray(Charsets.UTF_8).size
                if (bytes in 1..EtapPackageLoader.MAX_SIDECAR_SCRIPT_BYTES && totalBytes + bytes <= EtapPackageLoader.MAX_SIDECAR_BUNDLE_BYTES) {
                    moduleFiles["package.json"] = packageJsonSource
                    totalBytes += bytes
                }
            }
            val excludedDirectories = setOf("skills", "prompts", "prompt", "context", "test", "tests", "__tests__", "spec")
            val candidates = (entries.keys + binaryEntries.keys)
                .filter { path ->
                    if (!path.startsWith(rootPrefix)) return@filter false
                    val relative = path.removePrefix(rootPrefix)
                    if (relative == cordisEntryRelative || relative == "package.json") return@filter false
                    if (!isSafeBundlePath(relative)) return@filter false
                    if (relative.startsWith("skills/") || relative.startsWith("prompts/") || relative.startsWith("prompt/") || relative.startsWith("context/")) return@filter false
                    val segments = relative.split('/')
                    val searchable = if (segments.firstOrNull() == "node_modules") segments.drop(1) else segments
                    if (searchable.any { it in excludedDirectories }) return@filter false
                    val extension = relative.substringAfterLast('.', "").lowercase()
                    val codeExtension = extension in setOf("js", "mjs", "cjs", "json", "node", "wasm")
                    // DSH 插件常在运行时直接读取包内 presets/、templates/ 等资源（例如自带的
                    // preset.yml / agent.cordis.yml），这些文件必须随侧车模块一起部署，否则
                    // 子插件虽然加载成功，注册预设时会因为读不到定义而失败。
                    val runtimeResource = extension in setOf("yml", "yaml", "md", "txt", "toml", "html", "css", "svg") &&
                        (relative.startsWith("presets/") || relative.startsWith("templates/") ||
                            relative.startsWith("resources/") || relative.startsWith("assets/"))
                    if (!codeExtension && !runtimeResource) return@filter false
                    val fileName = relative.substringAfterLast('/')
                    if (fileName == "package-lock.json" || fileName == "npm-shrinkwrap.json") return@filter false
                    true
                }
                .distinct()
                .sortedWith(compareBy<String> { it.removePrefix(rootPrefix).startsWith("node_modules/") }.thenBy { it })
            for (path in candidates) {
                if (moduleFiles.size + moduleBinaries.size >= EtapPackageLoader.MAX_SIDECAR_BUNDLE_FILES) break
                val relative = path.removePrefix(rootPrefix)
                val binary = binaryEntries[path]
                if (binary != null) {
                    val bytes = binary.size
                    if (bytes !in 1..EtapPackageLoader.MAX_SIDECAR_BINARY_BYTES) continue
                    if (totalBytes + bytes > EtapPackageLoader.MAX_SIDECAR_BUNDLE_BYTES) continue
                    moduleBinaries[relative] = binary
                    totalBytes += bytes
                    continue
                }
                val source = entries[path] ?: continue
                val bytes = source.toByteArray(Charsets.UTF_8).size
                if (bytes !in 1..EtapPackageLoader.MAX_SIDECAR_SCRIPT_BYTES) continue
                if (totalBytes + bytes > EtapPackageLoader.MAX_SIDECAR_BUNDLE_BYTES) continue
                if (relative.endsWith(".json") && runCatching { org.json.JSONTokener(source).nextValue() }.isFailure) continue
                moduleFiles[relative] = source
                totalBytes += bytes
            }
        }
        val cordisEntry = cordisEntryRelative
        val cordisPluginId = "dsh.${baseId.take(40)}.cordis"
        val ownSources = moduleFiles.filterKeys { !it.startsWith("node_modules/") && it != "package.json" }.values
        val extractedTools = if (cordisEntry != null) DshToolExtractor.extract(ownSources) else emptyList()
        val generatedTools = JSONArray()
        extractedTools.forEach { extracted ->
            generatedTools.put(
                JSONObject()
                    .put("name", extracted.agentName)
                    .put("plugin", cordisPluginId)
                    .put("tool", extracted.sourceName)
                    .put("schema", extracted.schema)
                    .put("risk", extracted.risk),
            )
        }
        val extractedPrompts = if (cordisEntry != null) DshToolExtractor.extractPromptSections(ownSources) else emptyList()
        var generatedPromptCount = 0
        for (section in extractedPrompts) {
            if (prompts.length() >= MAX_PROMPTS) break
            val sectionDescriptor = JSONObject()
                .put("id", "${idRoot}.p${promptIndex++}".take(MAX_ID_LENGTH))
                .put("text", section.text)
                .put("priority", (100 + section.order).coerceIn(0, 10_000))
                .put("section", section.name)
                .put("order", section.order.coerceIn(-100_000, 100_000))
            if (section.complete) sectionDescriptor.put("complete", true)
            prompts.put(sectionDescriptor)
            generatedPromptCount += 1
        }
        val toolHints = Regex("tool[s]?\\.register\\s*\\(").findAll(scriptText).count().let { count ->
            if (count > 0) {
                if (cordisEntry != null) {
                    if (generatedTools.length() > 0) {
                        listOf("原包含 $count 处 Node/Cordis 工具注册，已打包为 Cordis 兼容侧车模块并自动桥接 ${generatedTools.length()} 个 Agent 工具；启用并授予侧车与工具能力后可运行")
                    } else {
                        listOf("原包含 $count 处 Node/Cordis 工具注册，已打包为 Cordis 兼容侧车模块；工具声明不是静态对象字面量，请在 sidecarTools 中手动声明代理")
                    }
                } else listOf("原包含 $count 处 Node/Cordis 工具注册，脚本未被执行或迁移")
            } else emptyList()
        }

        if (skills.length() == 0 && prompts.length() == 0) {
            val note = buildString {
                appendLine("# ${packageName} 兼容说明")
                if (description.isNotEmpty()) appendLine().appendLine(description)
                if (cordisEntry != null) {
                    appendLine().appendLine("此插件由 DSH 包转换而来；入口、package.json、同包模块与 node_modules 运行树已打包为 Cordis 兼容侧车模块，启用并授予 sidecar_plugin 后由辅内核运行，不在 V8 标准插件沙箱中执行。")
                    appendLine().appendLine("兼容入口支持 apply(ctx, config)/模块级服务类/Config Standard Schema 默认值与校验/inject/tools.register/systemPrompt.section/logger/effect/on/emit/事件总线/storage 持久化/动态 provide·service·get/ctx.plugin 子插件/定时器；内置 tools、systemPrompt、sessions、agents、subagents、skills、attachments 宿主适配服务。package.json 会被保留，Node 按包内 exports 与 node_modules 解析依赖，cordis.patch.yml 中匹配本包的配置会作为默认 config 注入；缺少依赖时会在侧车中尝试 npm install；`.node`/`.wasm` 原生二进制会原样打包并部署，但 `.node` 需匹配 rootfs 内 Node 的架构/ABI/libc；仍无法解析的宿主专有服务或 ABI 不匹配的原生模块会在插件列表里给出失败原因。")
                    if (generatedTools.length() > 0) {
                        appendLine().appendLine("已从源码静态识别并自动桥接 ${generatedTools.length()} 个 Agent 工具，工具名与风险等级可在 sidecarTools 中覆盖。")
                    }
                    if (generatedPromptCount > 0) {
                        appendLine().appendLine("已从 systemPrompt.section 静态提取 $generatedPromptCount 条系统提示段。")
                    }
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
        if (generatedTools.length() > 0) capabilities.put(PluginCapability.AGENT_TOOLS)
        if (dshAgentPresets.length() > 0) capabilities.put(PluginCapability.AGENT_PRESETS)
        val manifest = JSONObject()
            .put("id", manifestId)
            .put("name", packageName.take(120))
            .put("version", version.take(64))
            .put("runtime", PluginRuntime.V8.name)
            .put("runtimeProfile", if (cordisEntry != null) "node" else "v8")
            .put("defaultEnabled", false)
            .put("essential", false)
            .put("capabilities", capabilities)
            .put("requires", JSONArray())
            .put("maxCrashes", PluginManifest.DEFAULT_MAX_CRASHES)
        val etap = JSONObject().put("manifest", manifest)
        if (skills.length() > 0) etap.put("skills", skills)
        if (prompts.length() > 0) etap.put("promptSegments", prompts)
        if (dshAgentPresets.length() > 0) etap.put("agentPresets", dshAgentPresets)
        if (cordisEntry != null) {
            val dependencies = (packageJson.optJSONObject("dependencies")?.length() ?: 0) +
                (packageJson.optJSONObject("optionalDependencies")?.length() ?: 0)
            val ownSourceText = ownSources.joinToString("\n")
            val provides = Regex("\\bctx\\.provide\\(\\s*['\"]([A-Za-z][A-Za-z0-9._-]{0,79})['\"]")
                .findAll(ownSourceText)
                .map { it.groupValues[1] }
                .filterNot { it in CORDIS_BUILTIN_SERVICES }
                .distinct()
                .take(EtapPackageLoader.MAX_SIDECAR_SERVICES)
                .toList()
            val patchRows = extractBundlePatchRows(entries, rootPrefix, packageJson)
            val mainRow = patchRows.firstOrNull { row -> rowMatchesMainPackage(row, packageName, baseId) }
            val patchConfig = mainRow?.config ?: extractBundlePatchConfig(entries, rootPrefix, packageJson)
            val sidecarPlugins = JSONArray()
            val usedSidecarIds = LinkedHashSet<String>()
            val usedSidecarEntries = LinkedHashSet<String>()
            fun addSidecarPlugin(
                pluginId: String,
                entryRelative: String,
                config: JSONObject?,
                requires: List<String>,
                providesList: List<String>,
                installDependencies: Boolean,
            ) {
                if (sidecarPlugins.length() >= EtapPackageLoader.MAX_SIDECAR_PLUGINS) return
                if (entryRelative !in moduleFiles || !usedSidecarIds.add(pluginId)) return
                usedSidecarEntries += entryRelative
                val pluginJson = JSONObject()
                    .put("id", pluginId)
                    .put("entry", "sidecar/module/$entryRelative")
                    .put("compat", "cordis")
                    .put("timeoutMs", EtapPackageLoader.MAX_SIDECAR_TIMEOUT_MS)
                if (config != null && config.length() > 0 &&
                    config.toString().toByteArray(Charsets.UTF_8).size <= MAX_PATCH_CONFIG_BYTES
                ) {
                    pluginJson.put("config", config)
                }
                val serviceProvides = providesList.map { it.trim() }
                    .filter { it.isNotEmpty() && it !in CORDIS_BUILTIN_SERVICES }
                    .distinct()
                    .take(EtapPackageLoader.MAX_SIDECAR_SERVICES)
                val serviceRequires = requires.map { it.trim() }
                    .filter { it.isNotEmpty() && it !in CORDIS_BUILTIN_SERVICES }
                    .distinct()
                    .take(EtapPackageLoader.MAX_SIDECAR_SERVICES)
                if (serviceProvides.isNotEmpty()) pluginJson.put("provides", JSONArray(serviceProvides))
                if (serviceRequires.isNotEmpty()) pluginJson.put("requires", JSONArray(serviceRequires))
                if (installDependencies) {
                    pluginJson.put("installDependencies", true).put("allowInstallScripts", true)
                }
                sidecarPlugins.put(pluginJson)
            }
            fun providesFrom(source: String): List<String> =
                Regex("\\bctx\\.provide\\(\\s*['\"]([A-Za-z][A-Za-z0-9._-]{0,79})['\"]")
                    .findAll(source)
                    .map { it.groupValues[1] }
                    .filterNot { it in CORDIS_BUILTIN_SERVICES }
                    .distinct()
                    .take(EtapPackageLoader.MAX_SIDECAR_SERVICES)
                    .toList()
            val mainRequires = (extractInjectRequires(ownSourceText) + mainRow?.inject.orEmpty()).distinct()
            addSidecarPlugin(
                pluginId = cordisPluginId,
                entryRelative = cordisEntry,
                config = patchConfig,
                requires = mainRequires,
                providesList = provides.ifEmpty { providesFrom(ownSourceText) },
                installDependencies = dependencies > 0,
            )
            var subIndex = 0
            for (row in patchRows) {
                if (row.disabled) continue
                val entryRelative = resolvePatchRowEntry(row.name, packageName, packageJson, baseId, moduleFiles) ?: continue
                if (entryRelative == cordisEntry || entryRelative in usedSidecarEntries) continue
                if (sidecarPlugins.length() >= EtapPackageLoader.MAX_SIDECAR_PLUGINS) break
                val rowId = row.id.ifBlank { row.name.substringAfterLast('/').ifBlank { "sub$subIndex" } }
                val pluginId = sidecarPluginId(baseId, rowId, subIndex++, usedSidecarIds)
                val entrySource = moduleFiles[entryRelative].orEmpty()
                addSidecarPlugin(
                    pluginId = pluginId,
                    entryRelative = entryRelative,
                    config = row.config,
                    requires = (extractInjectRequires(entrySource) + row.inject).distinct(),
                    providesList = providesFrom(entrySource),
                    installDependencies = dependencies > 0,
                )
            }
            etap.put("sidecarPlugins", sidecarPlugins)
            if (generatedTools.length() > 0) etap.put("sidecarTools", generatedTools)
        }

        val archive = ByteArrayOutputStream().use { output ->
            ZipOutputStream(output).use { zip ->
                zip.putNextEntry(ZipEntry("manifest.json"))
                zip.write(etap.toString().toByteArray(Charsets.UTF_8))
                zip.closeEntry()
                if (cordisEntry != null) {
                    moduleFiles.forEach { (relative, source) ->
                        zip.putNextEntry(ZipEntry("sidecar/module/$relative"))
                        zip.write(source.toByteArray(Charsets.UTF_8))
                        zip.closeEntry()
                    }
                    moduleBinaries.forEach { (relative, content) ->
                        zip.putNextEntry(ZipEntry("sidecar/module/$relative"))
                        zip.write(content)
                        zip.closeEntry()
                    }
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
            generatedToolCount = generatedTools.length(),
            generatedPromptCount = generatedPromptCount,
        )
    }

    private fun isSafeBundlePath(relative: String): Boolean {
        if (relative.isEmpty() || relative.length > 1500) return false
        val segments = relative.split('/')
        if (segments.any { segment ->
                segment.isEmpty() || segment.length > 80 || segment.startsWith('.') ||
                    segment.any { ch -> !(ch.isLetterOrDigit() || ch in "@._+-") }
            }) return false
        return segments.first().first().isLetterOrDigit()
    }

    private fun packageEntryCandidates(packageJson: JSONObject): List<String> {
        val result = ArrayList<String>()
        fun add(raw: String?) {
            val candidate = raw?.trim()?.removePrefix("./")?.trimStart('/').orEmpty()
            if (candidate.isEmpty() || candidate.contains("..") || candidate.startsWith("/")) return
            if (candidate.substringAfterLast('.', "") !in setOf("js", "mjs", "cjs")) return
            if (candidate !in result) result += candidate
        }
        add(packageJson.optString("main"))
        add(packageJson.optString("module"))
        fun collect(value: Any?, depth: Int = 0) {
            if (depth > 5 || value == null || value == JSONObject.NULL) return
            when (value) {
                is String -> add(value)
                is JSONObject -> {
                    if (value.has(".")) collect(value.opt("."), depth + 1)
                    for (key in listOf("import", "node", "default", "require")) {
                        if (value.has(key)) collect(value.opt(key), depth + 1)
                    }
                }
            }
        }
        collect(packageJson.opt("exports"))
        return result
    }

    private data class ArchiveEntries(
        val text: MutableMap<String, String>,
        val binary: MutableMap<String, ByteArray>,
    )

    private fun readEntries(bytes: ByteArray): ArchiveEntries? {
        if (bytes.size >= 2 && bytes[0] == 0x1f.toByte() && bytes[1] == 0x8b.toByte()) {
            return runCatching { readTarGzEntries(bytes) }.getOrNull()
        }
        val result = ArchiveEntries(LinkedHashMap(), LinkedHashMap())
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
                    putEntry(result, name, data.toByteArray())
                }
            }
        }.onFailure { return null }
        return result
    }

    /** 支持 npm 风格 .tgz：GNU/ustar 头部 + PAX 路径扩展，读取文本声明与 .node/.wasm 二进制。 */
    private fun readTarGzEntries(bytes: ByteArray): ArchiveEntries {
        val result = ArchiveEntries(LinkedHashMap(), LinkedHashMap())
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
                putEntry(result, name, data)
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

    private fun putEntry(target: ArchiveEntries, name: String, content: ByteArray) {
        val extension = name.substringAfterLast('.', "").lowercase()
        if (extension == "node" || extension == "wasm") {
            if (content.isNotEmpty()) target.binary[name] = content
            return
        }
        if (content.any { it == 0.toByte() }) return
        target.text[name] = content.toString(Charsets.UTF_8)
    }

    private fun extractInjectRequires(source: String): List<String> {
        val required = LinkedHashSet<String>()
        val patterns = listOf(
            Regex("\\b(?:const|let|var)\\s+inject\\s*=\\s*\\[([^\\]]{0,800})\\]"),
            Regex("\\b(?:const|let|var)\\s+inject\\s*=\\s*\\{[\\s\\S]{0,400}?\\brequired\\s*:\\s*\\[([^\\]]{0,800})\\]"),
        )
        patterns.forEach { pattern ->
            pattern.findAll(source).forEach { match ->
                Regex("['\"]([A-Za-z][A-Za-z0-9._-]{0,79})['\"]")
                    .findAll(match.groupValues[1])
                    .map { it.groupValues[1] }
                    .filterNot { it in CORDIS_BUILTIN_SERVICES }
                    .forEach { if (required.size < 8) required.add(it) }
            }
        }
        return required.toList()
    }

    private fun hasCordisPeer(packageJson: JSONObject): Boolean {
        val peers = packageJson.optJSONObject("peerDependencies") ?: return false
        val keys = peers.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            if (key == "@deepseek-ai/cordis" || key == "cordis" || key.startsWith("@deepseek-ai/dsh-")) return true
        }
        return false
    }

    /**
     * 从 DSH bundle 的补丁里提取 Agent 预设声明（`@deepseek-ai/dsh-agent-preset` 的 config）。
     * 这里只做声明式扫描，不执行任何 JS；提取出的预设会直接进入 Eta 的 Agent 预设目录。
     */
    private fun extractDshAgentPresets(
        entries: Map<String, String>,
        rootPrefix: String,
        packageJson: JSONObject,
        idRoot: String,
    ): JSONArray {
        val result = JSONArray()
        val candidates = LinkedHashSet<String>()
        val declared = packageJson.optJSONObject("dsh")?.optJSONObject("bundle")?.opt("patch")
        if (declared is String) candidates += declared
        else if (declared is JSONArray) {
            for (index in 0 until declared.length()) {
                declared.optString(index).takeIf { it.isNotBlank() }?.let(candidates::add)
            }
        }
        candidates += "cordis.patch.yml"
        candidates += "cordis.patch.yaml"
        candidates += "dsh/cordis.patch.yml"
        candidates += "dsh/cordis.patch.yaml"
        // 兜底：有些 DSH 包把 patch 放在 dsh.bundle.patch 未声明或自定义目录里，
        // 直接扫描包内所有 *.patch.yml / *.patch.yaml；只有挂载 @deepseek-ai/dsh-agent-preset 的行才会被提取。
        entries.keys.asSequence()
            .filter { it.startsWith(rootPrefix) }
            .map { it.removePrefix(rootPrefix) }
            .filter { !it.contains("node_modules/") && (it.endsWith(".patch.yml") || it.endsWith(".patch.yaml")) }
            .take(16)
            .forEach { candidates += it }
        val usedIds = mutableSetOf<String>()
        for (rawPath in candidates) {
            val path = rawPath.trim().removePrefix("./")
            if (path.isEmpty() || path.startsWith("/") || path.contains("..")) continue
            val source = entries["${rootPrefix}$path"] ?: continue
            val lines = source.lines()
            var index = 0
            while (index < lines.size) {
                val line = lines[index]
                val nameMatch = Regex("""^(\s*)name:\s*['"]?@deepseek-ai/dsh-agent-preset['"]?\s*(?:#.*)?$""").find(line)
                if (nameMatch == null) {
                    index += 1
                    continue
                }
                val nameIndent = nameMatch.groupValues[1].length
                var configStart = -1
                var configEnd = -1
                var inlineConfig: JSONObject? = null
                var cursor = index + 1
                while (cursor < lines.size) {
                    val next = lines[cursor]
                    if (next.isNotBlank()) {
                        val indent = next.indexOfFirst { !it.isWhitespace() }
                        if (indent < nameIndent) break
                        if (indent == nameIndent) {
                            val trimmed = next.trimStart()
                            val configLine = Regex("""^config:\s*(.*)$""").find(trimmed)
                            if (configLine != null) {
                                val inline = configLine.groupValues[1].trim()
                                if (inline.startsWith("{")) {
                                    inlineConfig = runCatching { JSONObject(inline) }.getOrNull()
                                    cursor += 1
                                } else {
                                    configStart = cursor + 1
                                    var end = configStart
                                    while (end < lines.size) {
                                        val candidate = lines[end]
                                        if (candidate.isNotBlank()) {
                                            val candidateIndent = candidate.indexOfFirst { !it.isWhitespace() }
                                            if (candidateIndent <= nameIndent) break
                                        }
                                        end += 1
                                    }
                                    configEnd = end
                                    cursor = end
                                }
                                break
                            }
                        }
                    }
                    cursor += 1
                }
                val preset = when {
                    inlineConfig != null -> buildDshAgentPreset(inlineConfig, result.length(), idRoot, usedIds)
                        ?.also { usedIds += it.getString("id") }
                    configStart >= 0 && configEnd > configStart ->
                        buildDshAgentPreset(lines.subList(configStart, configEnd), result.length(), idRoot, usedIds)
                            ?.also { usedIds += it.getString("id") }
                    else -> null
                }
                if (preset != null) result.put(preset)
                index = if (configEnd >= 0) configEnd else cursor.coerceAtLeast(index + 1)
            }
        }
        return result
    }

    /**
     * 把 DSH 插件包内 `presets/<folder>/{preset.yml|preset.yaml, agent.cordis.yml|agent.cordis.yaml}`
     * 自带预设声明转换为 ETAP 原生 agentPresets，随 V8 插件启用直接进入 Agent 预设面板。
     */
    private fun appendBundledDshAgentPresets(
        result: JSONArray,
        entries: Map<String, String>,
        rootPrefix: String,
        idRoot: String,
    ) {
        if (result.length() >= MAX_AGENT_PRESETS) return
        val usedIds = LinkedHashSet<String>()
        for (i in 0 until result.length()) {
            result.optJSONObject(i)?.optString("id")?.takeIf { it.isNotBlank() }?.let { usedIds += it }
        }
        val presetRoot = "${rootPrefix}presets/"
        val folders = LinkedHashMap<String, MutableMap<String, String>>()
        for ((path, source) in entries) {
            if (!path.startsWith(presetRoot)) continue
            val relative = path.removePrefix(presetRoot)
            val segments = relative.split('/')
            if (segments.size != 2) continue
            val folder = segments[0]
            val fileName = segments[1]
            if (folder.isBlank() || folder.startsWith(".") || folder.contains("..")) continue
            if (fileName !in setOf("preset.yml", "preset.yaml", "agent.cordis.yml", "agent.cordis.yaml")) continue
            folders.getOrPut(folder) { LinkedHashMap() }[fileName] = source
        }
        var index = 0
        for ((folder, files) in folders) {
            if (result.length() >= MAX_AGENT_PRESETS) break
            val presetYaml = files["preset.yml"] ?: files["preset.yaml"]
            val agentYaml = files["agent.cordis.yml"] ?: files["agent.cordis.yaml"]
            if (presetYaml == null && agentYaml == null) continue
            val meta = presetYaml?.let { parseYamlMapping(it.lines()) } ?: JSONObject()
            val rawId = meta.optString("id").trim().ifBlank { folder }
            val safeId = normalizeDshPresetId(rawId, usedIds, index, idRoot)
            val name = meta.optString("name").trim().ifBlank { folder }.take(64)
            val description = meta.optString("description").trim().ifBlank { "来自 DSH 插件自带预设目录" }.take(512)
            val order = meta.optInt("order", 100 + index).coerceIn(0, 10_000)
            val preset = JSONObject()
                .put("id", safeId)
                .put("name", name)
                .put("description", description)
                .put("order", order)
            val lines = agentYaml?.lines().orEmpty()
            // 对齐 DSH：@deepseek-ai/dsh-persona 默认只覆盖 deployment:persona-prefix / suffix 两个同名段，
            // 不替换核心规则、运行环境、安全边界与工具使用说明；只有显式 complete: true 才成为完整系统提示词。
            val personaPrefix = extractDshPersonaField(lines, "prefix").trim()
            val personaSuffix = extractDshPersonaField(lines, "suffix").trim()
            val personaComplete = extractDshPersonaComplete(lines)
            applyDshPersona(preset, personaPrefix, personaSuffix, personaComplete)
            if (!agentYaml.isNullOrBlank()) {
                val lower = agentYaml.lowercase()
                val hasRows = Regex("(?m)^\\s*-\\s+(id|name|type):\\s*\\S").containsMatchIn(agentYaml)
                if (hasRows) {
                    preset.put(
                        "terminalTools",
                        Regex("dsh-tool-(shell|bash|terminal|pwsh)|dsh-bash\\b|dsh-terminal\\b|dsh-tool-exec|tool-bash|tool-pwsh|tool-fs\\b")
                            .containsMatchIn(lower),
                    )
                    preset.put(
                        "browserTools",
                        Regex("dsh-tool-web|dsh-web-search|dsh-web-fetch|dsh-tool-fetch|tool-web").containsMatchIn(lower),
                    )
                    preset.put(
                        "subagentTools",
                        Regex("dsh-subagent|dsh-tool-subagent|dsh-agent-team|dsh-workflow|tool-subagent").containsMatchIn(lower),
                    )
                }
            }
            result.put(preset)
            index += 1
        }
    }

    private fun buildDshAgentPreset(
        configLines: List<String>,
        index: Int,
        idRoot: String,
        usedIds: MutableSet<String>,
    ): JSONObject? {
        val nonEmpty = configLines.filter { it.isNotBlank() && !it.trimStart().startsWith("#") }
        if (nonEmpty.isEmpty()) return null
        val baseIndent = nonEmpty.minOf { it.indexOfFirst { ch -> !ch.isWhitespace() } }
        val scalars = LinkedHashMap<String, String>()
        for (line in nonEmpty) {
            val indent = line.indexOfFirst { ch -> !ch.isWhitespace() }
            if (indent != baseIndent) continue
            val trimmed = line.trimStart()
            val match = Regex("""^([A-Za-z0-9_-]+):\s*(.*)$""").find(trimmed) ?: continue
            val key = match.groupValues[1]
            val rawValue = match.groupValues[2].substringBefore(" #").trim()
            if (rawValue.isEmpty() || rawValue.startsWith("|") || rawValue.startsWith(">")) continue
            scalars[key] = rawValue.trim('"', '\'')
        }
        val prefix = extractDshPersonaField(nonEmpty, "prefix")
        val suffix = extractDshPersonaField(nonEmpty, "suffix")
        val joined = nonEmpty.joinToString("\n")
        val hasPluginsList = Regex("""(?m)^\s*-\s+(?:id|name):\s*\S""").containsMatchIn(joined)
        val rawId = scalars["id"].orEmpty().ifBlank { "${idRoot}.preset$index" }
        val safeId = normalizeDshPresetId(rawId, usedIds, index, idRoot)
        val name = scalars["name"].orEmpty().ifBlank { safeId }.take(64)
        val description = scalars["description"].orEmpty().ifBlank { "来自 DSH 插件的 Agent 预设" }.take(512)
        val order = scalars["order"]?.toIntOrNull()?.coerceIn(0, 10_000) ?: (100 + index)
        val result = JSONObject()
            .put("id", safeId)
            .put("name", name)
            .put("description", description)
            .put("order", order)
        val explicitFullPrompt = listOf(
            scalars["systemPrompt"].orEmpty().trim(),
            scalars["fullSystemPrompt"].orEmpty().trim(),
            scalars["prompt"].orEmpty().trim(),
        ).firstOrNull { it.isNotEmpty() }
        val personaComplete = scalars["complete"]?.equals("true", ignoreCase = true) == true ||
            extractDshPersonaComplete(nonEmpty)
        applyDshPersona(result, prefix, suffix, personaComplete, explicitFullPrompt)
        scalars["promptGuidance"]?.trim()?.takeIf { it.isNotEmpty() }?.let {
            result.put("promptGuidance", it.take(16_000))
        }
        if (hasPluginsList) {
            val lower = joined.lowercase()
            result.put("terminalTools", Regex("dsh-tool-(shell|bash|terminal)|dsh-bash\\b|dsh-terminal\\b|dsh-tool-exec").containsMatchIn(lower))
            result.put("browserTools", Regex("dsh-tool-web|dsh-web-search|dsh-web-fetch|dsh-tool-fetch").containsMatchIn(lower))
            result.put("subagentTools", Regex("dsh-subagent|dsh-tool-subagent|dsh-agent-team|dsh-workflow").containsMatchIn(lower))
            result.put("deviceDirectTools", false)
            result.put("deviceSensitiveReadTools", false)
            result.put("deviceSensitiveActionTools", false)
        }
        return result
    }

    private fun buildDshAgentPreset(
        config: JSONObject,
        index: Int,
        idRoot: String,
        usedIds: MutableSet<String>,
    ): JSONObject? {
        val rawId = config.optString("id").trim().ifBlank { "${idRoot}.preset$index" }
        val safeId = normalizeDshPresetId(rawId, usedIds, index, idRoot)
        val name = config.optString("name").trim().ifBlank { safeId }.take(64)
        val description = config.optString("description").trim().ifBlank { "来自 DSH 插件的 Agent 预设" }.take(512)
        val order = config.optInt("order", 100 + index).coerceIn(0, 10_000)
        val result = JSONObject().put("id", safeId).put("name", name)
            .put("description", description).put("order", order)
        val explicitFullPrompt = listOf(
            config.optString("systemPrompt").trim(),
            config.optString("fullSystemPrompt").trim(),
            config.optString("prompt").trim(),
        ).firstOrNull { it.isNotEmpty() }
        val persona = config.optJSONObject("persona")
        val prefix = (persona?.optString("prefix") ?: config.optString("prefix")).trim()
        val suffix = (persona?.optString("suffix") ?: config.optString("suffix")).trim()
        val personaComplete = persona?.optBoolean("complete", false) == true || config.optBoolean("complete", false)
        applyDshPersona(result, prefix, suffix, personaComplete, explicitFullPrompt)
        config.optString("promptGuidance").trim().takeIf { it.isNotEmpty() }?.let {
            result.put("promptGuidance", it.take(16_000))
        }
        listOf("terminalTools", "browserTools", "deviceDirectTools", "deviceSensitiveReadTools",
            "deviceSensitiveActionTools", "subagentTools").forEach { key ->
            if (config.has(key) && !config.isNull(key)) result.put(key, config.optBoolean(key))
        }
        return result
    }

    /**
     * DSH 语义：persona 插件注册的是 deployment:persona-prefix / deployment:persona-suffix 两个命名段。
     * 默认写入 promptOverrides，仅覆盖这两个段；显式 complete: true 才完整覆盖系统提示词。
     */
    private fun applyDshPersona(
        preset: JSONObject,
        prefix: String,
        suffix: String,
        complete: Boolean,
        explicitFullPrompt: String? = null,
    ) {
        val full = explicitFullPrompt?.trim()?.takeIf { it.isNotEmpty() }
        if (full != null) {
            preset.put("systemPrompt", full.take(MAX_SYSTEM_PROMPT_CHARS))
            return
        }
        if (complete) {
            prefix.trim().takeIf { it.isNotEmpty() }?.let {
                preset.put("systemPrompt", it.take(MAX_SYSTEM_PROMPT_CHARS))
            }
            return
        }
        val overrides = preset.optJSONObject("promptOverrides") ?: JSONObject()
        prefix.trim().takeIf { it.isNotEmpty() }?.let {
            overrides.put(AgentPromptSegmentIds.PERSONA_PREFIX, it.take(MAX_SYSTEM_PROMPT_CHARS))
        }
        suffix.trim().takeIf { it.isNotEmpty() }?.let {
            overrides.put(AgentPromptSegmentIds.PERSONA_SUFFIX, it.take(MAX_SYSTEM_PROMPT_CHARS))
        }
        if (overrides.length() > 0) preset.put("promptOverrides", overrides)
    }

    private fun extractDshPersonaComplete(lines: List<String>): Boolean =
        Regex("(?im)^\\s*complete:\\s*true\\b").containsMatchIn(lines.joinToString("\n"))

    private fun extractDshPersonaField(lines: List<String>, field: String): String {
        var inline: String? = null
        var index = 0
        while (index < lines.size) {
            val line = lines[index]
            val trimmed = line.trimStart()
            val marker = "$field:"
            if (!trimmed.startsWith(marker)) { index += 1; continue }
            val after = trimmed.removePrefix(marker).trim()
            if (after.isNotEmpty() && !after.startsWith("|") && !after.startsWith(">")) {
                inline = after.trim('"', '\'')
                break
            }
            val prefixIndent = line.indexOfFirst { ch -> !ch.isWhitespace() }
            val block = ArrayList<String>()
            var cursor = index + 1
            while (cursor < lines.size) {
                val candidate = lines[cursor]
                if (candidate.isNotBlank()) {
                    val indent = candidate.indexOfFirst { !it.isWhitespace() }
                    if (indent <= prefixIndent) break
                }
                block.add(candidate)
                cursor += 1
            }
            val nonBlank = block.filter { it.isNotBlank() }
            if (nonBlank.isNotEmpty()) {
                val dedent = nonBlank.minOf { it.indexOfFirst { ch -> !ch.isWhitespace() } }
                val text = block.joinToString("\n") { if (it.length >= dedent) it.drop(dedent) else it.trimStart() }
                    .trim()
                if (text.isNotEmpty()) return text
            }
            index = cursor
        }
        return inline.orEmpty()
    }

    private fun normalizeDshPresetId(raw: String, usedIds: MutableSet<String>, index: Int, idRoot: String): String {
        var clean = raw.lowercase()
            .replace(Regex("[^a-z0-9._-]+"), "-")
            .trim('.', '-', '_')
            .take(56)
            .trim('.', '-', '_')
        if (clean.length < 2) clean = "preset$index"
        if (!clean.first().isLetterOrDigit()) clean = "p$clean"
        var candidate = clean.take(MAX_ID_LENGTH)
        var suffix = 2
        while (!usedIds.add(candidate)) {
            val base = clean.take(48).trimEnd('.', '-', '_')
            candidate = "${base}-${suffix++}".take(MAX_ID_LENGTH)
        }
        return candidate
    }

    private fun extractBundlePatchRows(
        entries: Map<String, String>,
        rootPrefix: String,
        packageJson: JSONObject,
    ): List<PatchRow> {
        val declared = packageJson.optJSONObject("dsh")?.optJSONObject("bundle")?.optString("patch").orEmpty()
        val candidates = listOf(declared, "cordis.patch.yml", "dsh/cordis.patch.yml", "cordis.patch.yaml")
            .map { it.trim().removePrefix("./") }
            .filter { it.isNotEmpty() && !it.startsWith("/") && !it.contains("..") }
            .distinct()
        val source = candidates.firstNotNullOfOrNull { entries["${rootPrefix}$it"] } ?: return emptyList()
        return parsePatchRows(source)
    }

    private fun rowMatchesMainPackage(row: PatchRow, packageName: String, base: String): Boolean {
        val name = row.name.removePrefix("./")
        return name == packageName || name == packageName.substringAfterLast('/') ||
            (name.startsWith(".") && name.isNotEmpty()) ||
            row.id == packageName || row.id == base
    }

    private fun extractBundlePatchConfig(
        entries: Map<String, String>,
        rootPrefix: String,
        packageJson: JSONObject,
    ): JSONObject? {
        val packageName = packageJson.optString("name").trim()
        val base = sanitizeBase(packageName)
        val rows = extractBundlePatchRows(entries, rootPrefix, packageJson)
        val selected = rows.firstOrNull { row -> rowMatchesMainPackage(row, packageName, base) }
            ?: rows.firstOrNull { it.config != null && !it.name.startsWith(DSH_AGENT_PRESET_PACKAGE) }
        val config = selected?.config ?: return null
        if (config.length() == 0) return null
        val size = config.toString().toByteArray(Charsets.UTF_8).size
        if (size > MAX_PATCH_CONFIG_BYTES) return null
        return config
    }

    /**
     * 把 cordis.patch.yml 某一行（形如 `dsh-purge-community/presets-plugin`）解析成包内真实入口。
     * 子路径优先按 package.json exports 解析，再退回 lib/<subpath>.js 等常见布局。
     */
    private fun resolvePatchRowEntry(
        rowNameRaw: String,
        packageName: String,
        packageJson: JSONObject,
        base: String,
        moduleFiles: Map<String, String>,
    ): String? {
        val rowName = rowNameRaw.trim().removePrefix("./")
        if (rowName.isEmpty()) return null
        val entry: String? = when {
            rowName == packageName || rowName == packageName.substringAfterLast('/') || rowName == base ->
                packageEntryCandidates(packageJson).firstOrNull { it in moduleFiles }
                    ?: listOf("lib/index.js", "lib/index.mjs", "index.js").firstOrNull { it in moduleFiles }
            rowName.startsWith("$packageName/") -> {
                val sub = rowName.removePrefix("$packageName/").trim('/')
                if (sub.isEmpty() || sub.contains("..")) return null
                val fromExports = resolvePackageExport(packageJson.opt("exports"), "./$sub")
                    ?.removePrefix("./")
                    ?.takeIf { isSafeBundlePath(it) }
                val candidates = listOfNotNull(fromExports) + listOf(
                    "lib/$sub.js", "lib/$sub.mjs", "lib/$sub/index.js", "$sub.js", "$sub.mjs", "dist/$sub.js",
                )
                candidates.firstOrNull { it in moduleFiles }
            }
            rowName.startsWith("./") || (rowName.startsWith(".") && !rowName.startsWith("..")) -> {
                rowName.removePrefix("./").takeIf { isSafeBundlePath(it) && it in moduleFiles }
            }
            else -> null
        }
        return entry?.takeIf { isSafeBundlePath(it) && it in moduleFiles && it.substringAfterLast('.', "") in setOf("js", "mjs", "cjs") }
    }

    private fun resolvePackageExport(exports: Any?, subpath: String): String? {
        if (exports == null || exports == JSONObject.NULL) return null
        if (exports is String) return if (subpath == ".") resolveExportTarget(exports) else null
        if (exports is JSONArray) return if (subpath == ".") resolveExportTarget(exports) else null
        if (exports !is JSONObject) return null
        val keys = exports.keys()
        val keyList = ArrayList<String>()
        while (keys.hasNext()) keyList += keys.next()
        val hasSubpathKeys = keyList.any { it.startsWith(".") }
        if (!hasSubpathKeys) return if (subpath == ".") resolveExportTarget(exports) else null
        if (exports.has(subpath)) resolveExportTarget(exports.opt(subpath))?.let { return it }
        for (key in keyList) {
            if (!key.startsWith(".") || !key.contains("*")) continue
            val prefix = key.substringBefore("*")
            val suffix = key.substringAfter("*")
            if (subpath.startsWith(prefix) && subpath.endsWith(suffix) && subpath.length >= prefix.length + suffix.length) {
                val middle = subpath.substring(prefix.length, subpath.length - suffix.length)
                resolveExportTarget(exports.opt(key))?.let { return it.replace("*", middle) }
            }
        }
        return null
    }

    private fun resolveExportTarget(target: Any?, depth: Int = 0): String? {
        if (depth > 6 || target == null || target == JSONObject.NULL) return null
        return when (target) {
            is String -> target.trim().takeIf { it.startsWith("./") }
            is JSONArray -> (0 until target.length()).firstNotNullOfOrNull { resolveExportTarget(target.opt(it), depth + 1) }
            is JSONObject -> listOf("default", "import", "node", "module", "browser", "require")
                .firstNotNullOfOrNull { key -> if (target.has(key)) resolveExportTarget(target.opt(key), depth + 1) else null }
            else -> null
        }
    }

    private fun sidecarPluginId(baseId: String, rowId: String, index: Int, used: Set<String>): String {
        var clean = rowId.lowercase()
            .replace(Regex("[^a-z0-9._-]+"), "-")
            .trim('.', '-', '_')
            .take(26)
            .trim('.', '-', '_')
        if (clean.isEmpty()) clean = "sub$index"
        val prefix = "dsh.${baseId.take(28).trim('.', '-', '_')}."
        var candidate = (prefix + clean).take(64).trimEnd('.', '-', '_')
        if (candidate.length < 2) candidate = "dsh.sub$index"
        var suffix = 2
        while (candidate in used) {
            val tail = "-${suffix++}"
            candidate = candidate.take(64 - tail.length).trimEnd('.', '-', '_') + tail
        }
        return candidate
    }

    private data class PatchRow(
        val id: String,
        val name: String,
        val config: JSONObject?,
        val inject: List<String> = emptyList(),
        val disabled: Boolean = false,
    )

    private fun parsePatchRows(source: String): List<PatchRow> {
        val lines = source.lines()
        val rows = ArrayList<PatchRow>()
        var index = 0
        while (index < lines.size) {
            val line = lines[index]
            val match = Regex("^(\\s*)-\\s+(id|name|insert):\\s*(.*)$").find(line)
            if (match == null) { index += 1; continue }
            val indent = match.groupValues[1].length
            val key = match.groupValues[2]
            val rawValue = match.groupValues[3].trim().trim('"', '\'')
            if (key == "insert") { index += 1; continue }
            var id = if (key == "id") rawValue else ""
            var name = if (key == "name") rawValue else ""
            var rowIndex = index + 1
            val rowLines = ArrayList<String>()
            while (rowIndex < lines.size) {
                val next = lines[rowIndex]
                if (next.isBlank()) { rowIndex += 1; continue }
                val nextIndent = next.indexOfFirst { !it.isWhitespace() }
                val trimmed = next.trimStart()
                if (nextIndent <= indent && (trimmed.startsWith("- ") || trimmed == "-")) break
                if (nextIndent < indent) break
                rowLines.add(next)
                rowIndex += 1
            }
            val nonEmptyRowLines = rowLines.filter { it.isNotBlank() && !it.trimStart().startsWith("#") }
            val fieldIndent = nonEmptyRowLines.minOfOrNull { it.indexOfFirst { ch -> !ch.isWhitespace() } } ?: -1
            var config: JSONObject? = null
            var configIndent = -1
            var inject = ArrayList<String>()
            var disabled = false
            var fieldCursor = 0
            while (fieldCursor < nonEmptyRowLines.size) {
                val rowLine = nonEmptyRowLines[fieldCursor]
                val trimmed = rowLine.trimStart()
                val currentIndent = rowLine.length - trimmed.length
                if (currentIndent == fieldIndent) {
                    val field = Regex("^(id|name|inject|disabled|config):\\s*(.*)$").find(trimmed)
                    if (field != null) {
                        when (field.groupValues[1]) {
                            "id" -> if (id.isEmpty()) id = field.groupValues[2].trim().trim('"', '\'')
                            "name" -> if (name.isEmpty()) name = field.groupValues[2].trim().trim('"', '\'')
                            "disabled" -> disabled = field.groupValues[2].trim().trim('"', '\'').lowercase() in setOf("true", "yes", "1")
                            "inject" -> {
                                val raw = field.groupValues[2].trim()
                                if (raw.startsWith("[")) {
                                    val inner = raw.removePrefix("[").substringBefore("]")
                                    inject.addAll(inner.split(',').map { it.trim().trim('"', '\'') }.filter { it.isNotEmpty() })
                                } else if (raw.isEmpty()) {
                                    var child = fieldCursor + 1
                                    while (child < nonEmptyRowLines.size) {
                                        val candidate = nonEmptyRowLines[child]
                                        val candidateTrimmed = candidate.trimStart()
                                        val candidateIndent = candidate.length - candidateTrimmed.length
                                        if (candidateIndent <= fieldIndent) break
                                        if (candidateTrimmed.startsWith("- ")) {
                                            val value = candidateTrimmed.removePrefix("- ").trim().trim('"', '\'')
                                            if (value.isNotEmpty()) inject += value
                                        }
                                        child += 1
                                    }
                                } else {
                                    inject += raw.trim('"', '\'')
                                }
                            }
                            "config" -> if (configIndent < 0) configIndent = currentIndent
                        }
                    }
                }
                fieldCursor += 1
            }
            if (configIndent >= 0) {
                val configLines = ArrayList<String>()
                for (rowLine in rowLines) {
                    val trimmed = rowLine.trimStart()
                    val currentIndent = rowLine.length - trimmed.length
                    if (currentIndent > configIndent) configLines.add(rowLine)
                }
                config = parseYamlMapping(configLines)?.takeIf { it.length() > 0 }
            }
            if (id.isNotEmpty() || name.isNotEmpty() || config != null) {
                rows.add(PatchRow(id, name, config, inject.distinct(), disabled))
            }
            index = rowIndex
        }
        return rows
    }

    private fun parseYamlMapping(lines: List<String>): JSONObject? {
        val nonEmpty = lines.filter { it.isNotBlank() && !it.trimStart().startsWith("#") }
        if (nonEmpty.isEmpty()) return null
        val result = JSONObject()
        var index = 0
        while (index < nonEmpty.size) {
            val line = nonEmpty[index]
            val trimmed = line.trimStart()
            val indent = line.length - trimmed.length
            val colon = trimmed.indexOf(':')
            if (colon <= 0) { index += 1; continue }
            val key = trimmed.substring(0, colon).trim().trim('"', '\'')
            val rawValue = trimmed.substring(colon + 1).trim()
            if (key.isEmpty()) { index += 1; continue }
            if (rawValue.isEmpty()) {
                val childLines = ArrayList<String>()
                var child = index + 1
                while (child < nonEmpty.size) {
                    val candidate = nonEmpty[child]
                    val candidateIndent = candidate.length - candidate.trimStart().length
                    if (candidateIndent <= indent) break
                    childLines.add(candidate)
                    child += 1
                }
                if (childLines.isNotEmpty()) {
                    parseYamlMapping(childLines)?.let { result.put(key, it) }
                }
                index = child
                continue
            }
            parseYamlScalar(rawValue)?.let { result.put(key, it) }
            index += 1
        }
        return result
    }

    private fun parseYamlScalar(raw: String): Any? {
        val value = raw.trim()
        if (value.isEmpty() || value.startsWith("!!js") || value.startsWith("!")) return null
        if ((value.startsWith("\"") && value.endsWith("\"")) || (value.startsWith("'") && value.endsWith("'"))) {
            return value.substring(1, value.length - 1)
        }
        when (value.lowercase()) {
            "true" -> return true
            "false" -> return false
            "null", "~" -> return JSONObject.NULL
        }
        if (Regex("^-?\\d+(\\.\\d+)?$").matches(value)) {
            return value.toLongOrNull() ?: value.toDoubleOrNull() ?: value
        }
        if (value.startsWith("[") && value.endsWith("]")) {
            val array = JSONArray()
            val inner = value.substring(1, value.length - 1).trim()
            if (inner.isNotEmpty()) {
                inner.split(',').forEach { item ->
                    parseYamlScalar(item.trim())?.let { array.put(it) }
                }
            }
            return array
        }
        if (value.startsWith("{") && value.endsWith("}")) {
            return runCatching { JSONObject(value) }.getOrNull()
        }
        return value
    }

    internal fun pluginIdForPackageName(packageName: String): String =
        "dsh.${sanitizeBase(packageName)}".take(MAX_ID_LENGTH).trimEnd('.', '-', '_')

    private fun selectSubdirectory(source: ArchiveEntries, subdirectory: String): ArchiveEntries? {
        val clean = subdirectory.trim('/')
        if (clean.isEmpty() || !isSafeBundlePath(clean)) return null
        val marker = "/$clean/"
        val prefixes = LinkedHashSet<String>()
        prefixes += ""
        (source.text.keys + source.binary.keys).forEach { path ->
            val index = path.indexOf(marker)
            if (index >= 0) prefixes += path.substring(0, index + 1)
        }
        val selected = prefixes
            .filter { "${it}$clean/package.json" in source.text }
            .sortedBy { it.length }
        val prefix = selected.firstOrNull() ?: return null
        val strip = "${prefix}$clean/"
        val text = LinkedHashMap<String, String>()
        val binary = LinkedHashMap<String, ByteArray>()
        source.text.forEach { (path, content) ->
            if (path.startsWith(strip)) {
                val relative = path.removePrefix(strip)
                if (relative.isNotEmpty() && relative.split('/').none { it == ".." || it == "." }) text[relative] = content
            }
        }
        source.binary.forEach { (path, content) ->
            if (path.startsWith(strip)) {
                val relative = path.removePrefix(strip)
                if (relative.isNotEmpty() && relative.split('/').none { it == ".." || it == "." }) binary[relative] = content
            }
        }
        if ("package.json" !in text) return null
        return ArchiveEntries(text, binary)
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
