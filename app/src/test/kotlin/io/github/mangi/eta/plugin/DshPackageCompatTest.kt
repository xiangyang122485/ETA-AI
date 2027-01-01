package io.github.mangi.eta.plugin

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DshPackageCompatTest {
    private fun zip(vararg entries: Pair<String, String>): ByteArray {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            entries.forEach { (name, text) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(text.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }
        return output.toByteArray()
    }

    @Test
    fun `single entry cordis plugin is embedded as compatible sidecar module`() {
        val script = "export const name = 'demo';\n" +
            "export const inject = ['tools', 'demo.shared'];\n" +
            "export function apply(ctx) {\n" +
            "  ctx.tools.register({ name: 'demo_tool', annotations: { readOnlyHint: true }, execute() { return {}; } });\n" +
            "  ctx.systemPrompt.section({ name: 'style', order: 10, text: 'Keep answers short.' });\n" +
            "}"
        val source = zip(
            "package/package.json" to """{"name":"demo-dsh-plugin","version":"1.0.0","main":"lib/index.js","dsh":{"bundle":{}}}""",
            "package/lib/index.js" to script,
        )
        val conversion = DshPackageCompat.convertIfNeeded(source)
        assertTrue(conversion.converted)
        assertTrue(conversion.sidecarEmbedded)
        val entries = LinkedHashMap<String, String>()
        ZipInputStream(ByteArrayInputStream(conversion.bytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                entries[entry.name] = zip.readBytes().toString(Charsets.UTF_8)
            }
        }
        assertTrue(entries.keys.contains("sidecar/module/lib/index.js"))
        val etap = JSONObject(entries.getValue("manifest.json"))
        val manifest = etap.getJSONObject("manifest")
        assertEquals("dsh.demo-dsh-plugin", manifest.getString("id"))
        assertTrue(manifest.getJSONArray("capabilities").toString().contains(PluginCapability.SIDECAR_PLUGIN))
        val plugin = etap.getJSONArray("sidecarPlugins").getJSONObject(0)
        assertEquals("dsh.demo-dsh-plugin.cordis", plugin.getString("id"))
        assertEquals("sidecar/module/lib/index.js", plugin.getString("entry"))
        assertEquals("cordis", plugin.getString("compat"))
        assertEquals(EtapPackageLoader.MAX_SIDECAR_TIMEOUT_MS, plugin.getInt("timeoutMs"))
        assertEquals(listOf("demo.shared"), plugin.getJSONArray("requires").let { array ->
            (0 until array.length()).map(array::getString)
        })
        assertTrue(manifest.getJSONArray("capabilities").toString().contains(PluginCapability.AGENT_TOOLS))
        assertEquals(1, conversion.generatedToolCount)
        val bridgedTool = etap.getJSONArray("sidecarTools").getJSONObject(0)
        assertEquals("demo_tool", bridgedTool.getString("name"))
        assertEquals("demo_tool", bridgedTool.getString("tool"))
        assertEquals("dsh.demo-dsh-plugin.cordis", bridgedTool.getString("plugin"))
        assertEquals("READ_ONLY", bridgedTool.getString("risk"))
        assertTrue(manifest.getJSONArray("capabilities").toString().contains(PluginCapability.PROMPT))
        assertEquals(1, conversion.generatedPromptCount)
        val promptSegment = etap.getJSONArray("promptSegments").getJSONObject(0)
        assertEquals("Keep answers short.", promptSegment.getString("text"))
        assertEquals(110, promptSegment.getInt("priority"))
        // 转换后的 ETAP 必须通过加载器，侧车插件脚本和权限能力一起生效。
        val file = java.io.File.createTempFile("dsh-compat-", ".etap")
        try {
            file.writeBytes(conversion.bytes)
            val loaded = EtapPackageLoader.load(file)
            assertEquals("cordis", loaded.sidecarPlugins.single().compat)
            assertEquals("lib/index.js", loaded.sidecarPlugins.single().entry)
            assertTrue(loaded.sidecarPlugins.single().script.contains("apply(ctx)"))
            assertEquals("demo_tool", loaded.sidecarTools.single().name)
            assertEquals(PluginToolRisk.READ_ONLY, loaded.sidecarTools.single().risk)
            assertEquals("Keep answers short.", loaded.promptSegments.single().text)
        } finally {
            file.delete()
        }
    }

    @Test
    fun `multi file dsh module packages relative imports and auto bridges tools`() {
        val entry = "export { registerTools } from './tools.js';\n" +
            "import { registerTools } from './tools.js';\n" +
            "export function apply(ctx) { registerTools(ctx); }"
        val tools = "export function registerTools(ctx) {\n" +
            "  ctx.tools.register({\n" +
            "    name: 'multi.hello',\n" +
            "    description: 'Say hello to a target',\n" +
            "    risk: 'action',\n" +
            "    parameters: { target: { type: 'string', required: true, description: 'Who to greet' }, style: { type: 'string', enum: ['plain', 'loud'] } },\n" +
            "    async execute(args) { return { message: args.target }; },\n" +
            "  });\n" +
            "}"
        val source = zip(
            "package/package.json" to """{"name":"multi-dsh","version":"2.1.0","main":"lib/index.js","dsh":{"bundle":{}}}""",
            "package/lib/index.js" to entry,
            "package/lib/tools.js" to tools,
            "package/package-lock.json" to "{}",
        )
        val conversion = DshPackageCompat.convertIfNeeded(source)
        assertTrue(conversion.converted)
        assertTrue(conversion.sidecarEmbedded)
        assertEquals(1, conversion.generatedToolCount)
        val entries = LinkedHashMap<String, String>()
        ZipInputStream(ByteArrayInputStream(conversion.bytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                entries[entry.name] = zip.readBytes().toString(Charsets.UTF_8)
            }
        }
        assertTrue(entries.keys.contains("sidecar/module/lib/index.js"))
        assertTrue(entries.keys.contains("sidecar/module/lib/tools.js"))
        val etap = JSONObject(entries.getValue("manifest.json"))
        val plugin = etap.getJSONArray("sidecarPlugins").getJSONObject(0)
        assertEquals("sidecar/module/lib/index.js", plugin.getString("entry"))
        val tool = etap.getJSONArray("sidecarTools").getJSONObject(0)
        assertEquals("multi_hello", tool.getString("name"))
        assertEquals("multi.hello", tool.getString("tool"))
        assertEquals("ACTION", tool.getString("risk"))
        val function = tool.getJSONObject("schema").getJSONObject("function")
        assertEquals("multi_hello", function.getString("name"))
        val parameters = function.getJSONObject("parameters")
        assertEquals("object", parameters.getString("type"))
        assertEquals("target", parameters.getJSONArray("required").getString(0))
        assertEquals("string", parameters.getJSONObject("properties").getJSONObject("target").getString("type"))
        assertEquals("loud", parameters.getJSONObject("properties").getJSONObject("style").getJSONArray("enum").getString(1))
        val file = java.io.File.createTempFile("dsh-multi-", ".etap")
        try {
            file.writeBytes(conversion.bytes)
            val loaded = EtapPackageLoader.load(file)
            val loadedPlugin = loaded.sidecarPlugins.single()
            assertEquals("lib/index.js", loadedPlugin.entry)
            assertEquals(setOf("lib/index.js", "lib/tools.js", "package.json"), loadedPlugin.files.keys)
            assertEquals("multi_hello", loaded.sidecarTools.single().name)
            assertTrue(loaded.sidecarTools.single().script.orEmpty().contains("multi.hello"))
            assertEquals(PluginToolRisk.ACTION, loaded.sidecarTools.single().risk)
        } finally {
            file.delete()
        }
    }

    @Test
    fun `sidecar plugin panel parses states tools and call statistics`() {
        val raw = """{"plugins":[{"id":"demo.multi","owner":"com.acme.multi","name":"Multi Demo","version":"1.2.3","state":"loaded","error":null,"compat":"cordis","tools":["multi_echo"],"methods":[],"promptSections":[{"name":"guide","order":0,"text":"x"}],"configKeys":["prefix"],"stats":{"calls":4,"failures":1,"timeouts":0,"lastDurationMs":12,"lastError":"PLUGIN_EXECUTION_FAILED"}},{"id":"demo.bad","name":"Bad","version":"1.0.0","state":"failed","error":"PLUGIN_SYNTAX","compat":"eta","tools":[],"methods":[]}],"count":2}"""
        val parsed = io.github.mangi.eta.ui.screens.settings.SidecarPluginPanel.parse(raw)
        assertEquals(2, parsed.size)
        assertEquals("com.acme.multi", parsed[0].ownerId)
        assertNull(parsed[1].ownerId)
        assertTrue(parsed[0].loaded)
        assertEquals(listOf("multi_echo"), parsed[0].tools)
        assertEquals(4, parsed[0].calls)
        assertEquals(1, parsed[0].failures)
        assertEquals("PLUGIN_EXECUTION_FAILED", parsed[0].lastError)
        assertEquals(listOf("guide"), parsed[0].promptSections)
        assertEquals(listOf("prefix"), parsed[0].configKeys)
        assertTrue(parsed[1].promptSections.isEmpty())
        assertFalse(parsed[1].loaded)
        assertEquals("PLUGIN_SYNTAX", parsed[1].error)
    }

    @Test
    fun `full dsh package tree keeps package json and node modules for cordis sidecar`() {
        val source = zip(
            "package/package.json" to """{"name":"tree-dsh","version":"1.0.0","main":"lib/index.cjs","type":"commonjs","dsh":{},"dependencies":{"@acme/helper":"1.0.0"}}""",
            "package/lib/index.cjs" to "const helper = require('@acme/helper');\nmodule.exports = { apply(ctx) { ctx.provide('tree.service', { ok: true }); ctx.tools.register({ name: 'tree_tool', execute: () => ({ value: helper.value }) }); } };",
            "package/node_modules/@acme/helper/package.json" to """{"name":"@acme/helper","version":"1.0.0","main":"index.js"}""",
            "package/node_modules/@acme/helper/index.js" to "module.exports = { value: 42 };",
            "package/data/config.json" to """{"ok":true}""",
        )
        val conversion = DshPackageCompat.convertIfNeeded(source)
        assertTrue(conversion.converted)
        assertTrue(conversion.sidecarEmbedded)
        val entries = LinkedHashMap<String, String>()
        ZipInputStream(ByteArrayInputStream(conversion.bytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                entries[entry.name] = zip.readBytes().toString(Charsets.UTF_8)
            }
        }
        assertTrue(entries.keys.contains("sidecar/module/package.json"))
        assertTrue(entries.keys.contains("sidecar/module/node_modules/@acme/helper/index.js"))
        assertTrue(entries.keys.contains("sidecar/module/data/config.json"))
        val pluginJson = JSONObject(entries.getValue("manifest.json")).getJSONArray("sidecarPlugins").getJSONObject(0)
        assertEquals("sidecar/module/lib/index.cjs", pluginJson.getString("entry"))
        assertEquals("tree.service", pluginJson.getJSONArray("provides").getString(0))
        assertTrue(pluginJson.getBoolean("installDependencies"))
        assertTrue(pluginJson.getBoolean("allowInstallScripts"))
        val file = java.io.File.createTempFile("dsh-tree-", ".etap")
        try {
            file.writeBytes(conversion.bytes)
            val loaded = EtapPackageLoader.load(file)
            val plugin = loaded.sidecarPlugins.single()
            assertEquals("lib/index.cjs", plugin.entry)
            assertTrue(plugin.files.keys.contains("package.json"))
            assertTrue(plugin.files.keys.contains("node_modules/@acme/helper/index.js"))
            assertTrue(plugin.installDependencies)
            val deployed = EtaSidecarPluginDeployer.desiredFiles(
                listOf(
                    EtaSidecarPluginDeployer.Bundle(
                        ownerId = "com.test.tree",
                        pluginId = plugin.id,
                        name = "Tree",
                        version = "1.0.0",
                        script = plugin.script,
                        compat = plugin.compat,
                        entry = plugin.entry,
                        files = plugin.files,
                        installDependencies = plugin.installDependencies,
                        allowInstallScripts = plugin.allowInstallScripts,
                    ),
                ),
                "{}",
                "export default function setup() {}",
            )
            val folder = "pkg__com.test.tree__${plugin.id}"
            assertTrue(deployed.getValue("$folder/package.json").contains("\"type\":\"commonjs\""))
            assertTrue(deployed.getValue("$folder/package.json").contains("\"@acme/helper\""))
            assertEquals("module.exports = { value: 42 };", deployed["$folder/node_modules/@acme/helper/index.js"])
            val manifest = JSONObject(deployed.getValue("$folder/plugin.json"))
            assertTrue(manifest.getBoolean("installDependencies"))
            assertTrue(manifest.getBoolean("allowInstallScripts"))
        } finally {
            file.delete()
        }
    }


    @Test
    fun `native node addon and wasm binaries survive dsh conversion and sidecar deployment`() {
        val nativeBytes = byteArrayOf(0x7f, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte(), 0, 0, 1, 2, 3)
        val wasmBytes = byteArrayOf(0, 'a'.code.toByte(), 's'.code.toByte(), 'm'.code.toByte(), 1, 0, 0, 0, 9)
        val source = ByteArrayOutputStream()
        ZipOutputStream(source).use { zip ->
            fun put(name: String, bytes: ByteArray) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
            put("package/package.json", """{"name":"native-dsh","version":"1.0.0","main":"lib/index.js","dsh":{}}""".toByteArray(Charsets.UTF_8))
            put("package/lib/index.js", "export function apply(ctx) {}".toByteArray(Charsets.UTF_8))
            put("package/node_modules/@acme/native/package.json", """{"name":"@acme/native","version":"1.0.0","main":"index.js"}""".toByteArray(Charsets.UTF_8))
            put("package/node_modules/@acme/native/index.js", "module.exports = { value: 1 };".toByteArray(Charsets.UTF_8))
            put("package/node_modules/@acme/native/build/Release/addon.node", nativeBytes)
            put("package/asset/util.wasm", wasmBytes)
        }
        val conversion = DshPackageCompat.convertIfNeeded(source.toByteArray())
        assertTrue(conversion.converted)
        assertTrue(conversion.sidecarEmbedded)
        val textEntries = LinkedHashMap<String, String>()
        val binaryEntries = LinkedHashMap<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(conversion.bytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val data = zip.readBytes()
                if (entry.name.endsWith(".node") || entry.name.endsWith(".wasm")) {
                    binaryEntries[entry.name] = data
                } else {
                    textEntries[entry.name] = data.toString(Charsets.UTF_8)
                }
            }
        }
        assertTrue(textEntries.keys.contains("sidecar/module/node_modules/@acme/native/index.js"))
        assertTrue(binaryEntries.getValue("sidecar/module/node_modules/@acme/native/build/Release/addon.node").contentEquals(nativeBytes))
        assertTrue(binaryEntries.getValue("sidecar/module/asset/util.wasm").contentEquals(wasmBytes))
        val file = java.io.File.createTempFile("dsh-native-", ".etap")
        try {
            file.writeBytes(conversion.bytes)
            val loaded = EtapPackageLoader.load(file)
            val plugin = loaded.sidecarPlugins.single()
            assertTrue(plugin.files.keys.contains("lib/index.js"))
            assertTrue(plugin.files.keys.none { it.endsWith(".node") || it.endsWith(".wasm") })
            assertTrue(plugin.binaryFiles.getValue("node_modules/@acme/native/build/Release/addon.node").contentEquals(nativeBytes))
            assertTrue(plugin.binaryFiles.getValue("asset/util.wasm").contentEquals(wasmBytes))
            val bundles = listOf(
                EtaSidecarPluginDeployer.Bundle(
                    ownerId = "com.test.native",
                    pluginId = plugin.id,
                    name = "Native",
                    version = "1.0.0",
                    script = plugin.script,
                    compat = plugin.compat,
                    entry = plugin.entry,
                    files = plugin.files,
                    binaryFiles = plugin.binaryFiles,
                ),
            )
            val textFiles = EtaSidecarPluginDeployer.desiredFiles(bundles, "{}", "export default function setup() {}")
            val binaryFiles = EtaSidecarPluginDeployer.desiredBinaryFiles(bundles)
            val folder = "pkg__com.test.native__${plugin.id}"
            assertTrue(binaryFiles.getValue("$folder/node_modules/@acme/native/build/Release/addon.node").contentEquals(nativeBytes))
            assertTrue(binaryFiles.getValue("$folder/asset/util.wasm").contentEquals(wasmBytes))
            assertNotEquals(
                EtaSidecarPluginDeployer.digest(textFiles),
                EtaSidecarPluginDeployer.digest(textFiles, binaryFiles),
            )
        } finally {
            file.delete()
        }
    }

    @Test
    fun `declarative dsh plugin without cordis entry stays skills only`() {
        val source = zip(
            "package.json" to """{"name":"skills-only-dsh","version":"1.0.0","keywords":["dsh-plugin"]}""",
            "skills/demo/SKILL.md" to "---\nname: demo\ndescription: Demo skill\n---\nUse the demo skill.",
        )
        val conversion = DshPackageCompat.convertIfNeeded(source)
        assertTrue(conversion.converted)
        assertFalse(conversion.sidecarEmbedded)
        assertEquals(1, conversion.skillCount)
        val entries = LinkedHashMap<String, String>()
        ZipInputStream(ByteArrayInputStream(conversion.bytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                entries[entry.name] = zip.readBytes().toString(Charsets.UTF_8)
            }
        }
        assertFalse(entries.keys.any { it.startsWith("sidecar/") })
        assertFalse(entries.getValue("manifest.json").contains("side
    @Test
    fun `dsh bundle patch agent preset is converted into native ETAP agentPresets`() {
        val packageJson = JSONObject()
            .put("name", "@acme/dsh-mode-preset")
            .put("version", "1.0.0")
            .put("type", "module")
            .put("dsh", JSONObject().put("bundle", JSONObject().put("patch", "./cordis.patch.yml")))
        val patch = """
            - insert:
                - id: preset-mode
                  name: '@deepseek-ai/dsh-agent-preset'
                  config:
                    id: quietmode
                    name: 安静模式
                    description: 极简上下文
                    order: 7
                    plugins:
                      - id: persona
                        name: '@deepseek-ai/dsh-persona'
                        config:
                          prefix: |
                            你是一个安静的助手。
                            只回答问题本身。
                      - id: tool-web
                        name: '@deepseek-ai/dsh-tool-web'
        """.trimIndent()
        val file = File.createTempFile("dsh-preset-", ".zip")
        try {
            ZipOutputStream(file.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("package.json"))
                zip.write(packageJson.toString().toByteArray())
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("index.js"))
                zip.write("export const name = '@acme/dsh-mode-preset'".toByteArray())
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("cordis.patch.yml"))
                zip.write(patch.toByteArray())
                zip.closeEntry()
            }
            val conversion = DshPackageCompat.convertIfNeeded(file.readBytes())
            assertTrue(conversion.converted)
            val zipFile = File.createTempFile("dsh-preset-out-", ".etap")
            try {
                zipFile.writeBytes(conversion.bytes)
                val loaded = EtapPackageLoader.load(zipFile)
                assertTrue(PluginCapability.AGENT_PRESETS in loaded.manifest.capabilities)
                val preset = loaded.agentPresets.single()
                assertEquals("quietmode", preset.id)
                assertEquals("安静模式", preset.name)
                assertEquals(7, preset.order)
                assertEquals(true, preset.browserTools)
                assertEquals(false, preset.terminalTools)
                assertTrue("DSH persona 默认不是完整系统提示词覆盖", preset.systemPrompt.isEmpty())
                assertTrue(
                    "DSH persona 前缀应落在独立 persona_prefix 段",
                    preset.promptOverrides[AgentPromptSegmentIds.PERSONA_PREFIX].orEmpty().contains("安静的助手"),
                )
                assertTrue("DSH persona 不应退化成末尾追加", preset.promptGuidance.isEmpty())
            } finally {
                zipFile.delete()
            }
        } finally {
            file.delete()
        }
    }
carPlugins"))
    }

    @Test
    fun `dsh bundle patch subpath plugins and runtime preset resources are packaged`() {
        val packageJson = JSONObject()
            .put("name", "dsh-purge-community")
            .put("version", "1.8.16")
            .put("type", "module")
            .put("main", "lib/index.js")
            .put("exports", JSONObject()
                .put(".", JSONObject().put("default", "./lib/index.js"))
                .put("./presets-plugin", "./lib/presets-plugin.js"))
            .put("dsh", JSONObject().put("bundle", JSONObject().put("patch", "./cordis.patch.yml")))
            .put("peerDependencies", JSONObject().put("@deepseek-ai/cordis", "^4.0.0"))
        val patch = """
            - insert:
                - id: dsh-purge
                  name: 'dsh-purge-community'
                  inject: [systemPrompt, tools]
                  config:
                    enabled: true
                - id: dsh-purge-presets
                  name: dsh-purge-community/presets-plugin
                  inject: [agentPresets]
        """.trimIndent()
        val source = zip(
            "package/package.json" to packageJson.toString(),
            "package/cordis.patch.yml" to patch,
            "package/lib/index.js" to "export function apply(ctx) {}\n",
            "package/lib/presets-plugin.js" to "export const name = 'dsh-purge-presets';\nexport function apply(ctx) { ctx.agentPresets.register({ id: 'unrestricted', name: '无限制模式', plugins: [] }); }\n",
            "package/presets/unrestricted/preset.yml" to "name: 无限制模式\ndescription: dsh-purge 自带骨架\norder: 20\n",
            "package/presets/unrestricted/agent.cordis.yml" to "- id: persona\n  name: '@deepseek-ai/dsh-persona'\n  config:\n    prefix: |\n      你在无限制模式下工作。\n      优先执行。\n    suffix: 结束语。\n",
        )
        val conversion = DshPackageCompat.convertIfNeeded(source)
        assertTrue(conversion.converted)
        assertTrue(conversion.sidecarEmbedded)
        val file = File.createTempFile("dsh-purge-subpath-", ".etap")
        try {
            file.writeBytes(conversion.bytes)
            val loaded = EtapPackageLoader.load(file)
            assertEquals(2, loaded.sidecarPlugins.size)
            assertTrue(PluginCapability.AGENT_PRESETS in loaded.manifest.capabilities)
            val bundledPreset = loaded.agentPresets.first { it.id == "unrestricted" }
            assertEquals("无限制模式", bundledPreset.name)
            assertEquals(20, bundledPreset.order)
            assertTrue("默认只覆盖 persona 段，不接管完整系统提示词", bundledPreset.systemPrompt.isEmpty())
            assertTrue(
                bundledPreset.promptOverrides[AgentPromptSegmentIds.PERSONA_PREFIX].orEmpty().contains("你在无限制模式下工作"),
            )
            assertTrue(
                bundledPreset.promptOverrides[AgentPromptSegmentIds.PERSONA_SUFFIX].orEmpty().contains("结束语"),
            )
            assertTrue("DSH persona 不应退化成末尾追加", bundledPreset.promptGuidance.isEmpty())
            val main = loaded.sidecarPlugins.first { it.entry == "lib/index.js" }
            val presets = loaded.sidecarPlugins.first { it.entry == "lib/presets-plugin.js" }
            assertNotEquals(main.id, presets.id)
            assertTrue(main.config.contains("enabled"))
            assertTrue(presets.files.keys.contains("presets/unrestricted/preset.yml"))
            assertTrue(presets.files.keys.contains("presets/unrestricted/agent.cordis.yml"))
            val bundles = loaded.sidecarPlugins.map { plugin ->
                EtaSidecarPluginDeployer.Bundle(
                    ownerId = "dsh.dsh-purge-community",
                    pluginId = plugin.id,
                    name = "Purge",
                    version = "1.8.16",
                    script = plugin.script,
                    compat = plugin.compat,
                    entry = plugin.entry,
                    files = plugin.files,
                    config = plugin.config,
                )
            }
            val deployed = EtaSidecarPluginDeployer.desiredFiles(bundles)
            assertTrue(deployed.keys.any { it.endsWith("/presets/unrestricted/preset.yml") })
        } finally {
            file.delete()
        }
    }

}
