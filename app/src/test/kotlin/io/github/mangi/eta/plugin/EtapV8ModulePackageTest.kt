package io.github.mangi.eta.plugin

import io.github.mangi.eta.kernel.EtaHostRpc
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EtapV8ModulePackageTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun packageLoadsDeclaredModuleRootsAndPassesThemToModuleAwareExecutor() {
        val definition = EtapPackageLoader.load(archive())
        assertEquals(
            setOf("lib/helper.js", "lib/data.json", "lib/esm-entry.mjs", "node_modules/tiny-pkg/package.json", "node_modules/tiny-pkg/index.js"),
            definition.v8Modules.keys,
        )
        assertTrue(definition.v8Modules.getValue("lib/helper.js").contains("module.exports"))
        assertTrue(definition.v8Modules.getValue("lib/data.json").contains("prefix"))
        assertTrue(definition.v8Modules.getValue("lib/esm-entry.mjs").contains("export default"))

        var captured: Map<String, String>? = null
        var capturedScript = ""
        var legacyCalled = false
        val host = PluginHost(
            store = MemoryPluginStateStore(),
            grantedCapabilities = setOf(PluginCapability.AGENT_TOOLS),
            requireExplicitCapabilityGrants = true,
            isolatedScriptExecutor = { _, _, _, _, _ ->
                legacyCalled = true
                "{\"ok\":false}"
            },
            isolatedModuleScriptExecutor = { _, _, script, _, modules, _ ->
                capturedScript = script
                captured = modules
                "{\"ok\":true}"
            },
        )
        host.registerInstalledPackage(definition)
        val owner = definition.manifest.id
        host.grantCapabilities(owner, setOf(PluginCapability.AGENT_TOOLS))
        host.enable(owner, manual = true)
        val generation = requireNotNull(host.activationGeneration(owner))
        val result = host.executeIsolatedScript(owner, generation, "tools/run.js", "{}")
        assertEquals("{\"ok\":true}", result)
        assertFalse(legacyCalled)
        assertEquals(definition.v8Modules, captured)
        assertEquals("tools/run.js", capturedScript)
    }

    @Test
    fun packageWithoutModulesStillUsesLegacyExecutor() {
        var legacyCalled = 0
        val host = PluginHost(
            store = MemoryPluginStateStore(),
            grantedCapabilities = setOf(PluginCapability.AGENT_TOOLS),
            requireExplicitCapabilityGrants = true,
            isolatedScriptExecutor = { _, _, script, _, _ ->
                legacyCalled++
                assertEquals("tools/run.js", script)
                "{\"ok\":true}"
            },
            isolatedModuleScriptExecutor = { _, _, _, _, _, _ -> "{\"ok\":false}" },
        )
        val definition = EtapPackageLoader.load(archive(moduleRoots = null, modules = emptyMap()))
        host.registerInstalledPackage(definition)
        val owner = definition.manifest.id
        host.grantCapabilities(owner, setOf(PluginCapability.AGENT_TOOLS))
        host.enable(owner, manual = true)
        val result = host.executeIsolatedScript(owner, requireNotNull(host.activationGeneration(owner)), "tools/run.js", "{}")
        assertEquals("{\"ok\":true}", result)
        assertEquals(1, legacyCalled)
    }

    @Test
    fun invalidModuleRootsFilesAndJsonAreRejected() {
        assertRejected(archive(moduleRoots = listOf("src")), "ETAP_V8_MODULE_ROOTS_INVALID")
        assertRejected(archive(moduleRoots = listOf("lib", "lib")), "ETAP_V8_MODULE_ROOTS_INVALID")
        assertRejected(archive(moduleRoots = listOf("modules")), "ETAP_UNREFERENCED_ENTRY")
        assertRejected(archive(extraEntries = mapOf("lib/native.node" to "binary")), "ETAP_ENTRY_PATH_INVALID")
        assertRejected(archive(extraEntries = mapOf("lib/../escape.js" to "module.exports={};")), "ETAP_ENTRY_PATH_INVALID")
        assertRejected(archive(extraEntries = mapOf("lib/broken.json" to "{not json")), "ETAP_V8_MODULE_JSON_INVALID")
        val many = (0 until 62).associate { "lib/m$it.js" to "module.exports=$it;" }
        assertRejected(archive(extraEntries = many), "ETAP_V8_MODULES_TOO_MANY")
    }

    @Test
    fun toolPluginWithAgentToolsAndNetworkCanUseHttpBrokerOnlyWhenBothGrantsExist() {
        var brokerCalls = 0
        val host = PluginHost(
            store = MemoryPluginStateStore(),
            grantedCapabilities = setOf(PluginCapability.AGENT_TOOLS, PluginCapability.NETWORK),
            requireExplicitCapabilityGrants = true,
            isolatedModuleScriptExecutor = { _, _, _, _, _, _ -> "{\"ok\":true}" },
            networkRequestBroker = { _, _, _ ->
                brokerCalls++
                EtaHostRpc.success(
                    JSONObject()
                        .put("status", 200)
                        .put("contentType", "application/json")
                        .put("body", "{\"value\":7}"),
                )
            },
        )
        val definition = EtapPackageLoader.load(archive(network = true))
        host.registerInstalledPackage(definition)
        val owner = definition.manifest.id
        val beforeGrant = JSONObject(host.handleIsolatedHostCall(owner, 1L, "http.request", "{}"))
        assertEquals("CAPABILITY_DENIED", beforeGrant.getJSONObject("error").getString("code"))
        assertEquals(0, brokerCalls)

        host.grantCapabilities(owner, setOf(PluginCapability.AGENT_TOOLS, PluginCapability.NETWORK))
        host.enable(owner, manual = true)
        val generation = requireNotNull(host.activationGeneration(owner))
        val grantBroker = JSONObject(host.handleIsolatedHostCall(owner, generation, "http.request", "{}"))
        assertTrue(grantBroker.getBoolean("ok"))
        assertEquals(200, grantBroker.getJSONObject("result").getInt("status"))
        assertEquals(1, brokerCalls)

        host.revokeCapabilities(owner, setOf(PluginCapability.NETWORK))
        val revoked = JSONObject(host.handleIsolatedHostCall(owner, generation, "http.request", "{}"))
        assertEquals("CAPABILITY_DENIED", revoked.getJSONObject("error").getString("code"))
        assertEquals(1, brokerCalls)
    }

    @Test
    fun packageExportsMetadataAndConditionalTargetsAreCollected() {
        val exportsJson = JSONObject()
            .put("name", "exports-pkg")
            .put("exports", JSONObject().put(".", "./index.mjs").put("./feature", "./feature.js"))
        val modules = mapOf(
            "node_modules/exports-pkg/package.json" to exportsJson.toString(),
            "node_modules/exports-pkg/index.mjs" to "export const kind = 'esm';",
            "node_modules/exports-pkg/feature.js" to "module.exports = { feature: true };",
        )
        val definition = EtapPackageLoader.load(archive(moduleRoots = listOf("node_modules"), modules = modules))
        assertEquals(
            setOf(
                "node_modules/exports-pkg/package.json",
                "node_modules/exports-pkg/index.mjs",
                "node_modules/exports-pkg/feature.js",
            ),
            definition.v8Modules.keys,
        )
        assertTrue(definition.v8Modules.getValue("node_modules/exports-pkg/package.json").contains("\"exports\""))
    }

    private fun assertRejected(file: File, expectedCode: String) {
        val failure = runCatching { EtapPackageLoader.load(file) }.exceptionOrNull()
        assertEquals(expectedCode, failure?.message)
    }

    private fun archive(
        moduleRoots: List<String>? = listOf("lib", "node_modules"),
        modules: Map<String, String> = defaultModules(),
        extraEntries: Map<String, String> = emptyMap(),
        network: Boolean = false,
    ): File {
        val file = temporaryFolder.newFile("${UUID.randomUUID()}.etap")
        val manifest = JSONObject()
            .put("id", "dev.v8modules.fixture")
            .put("name", "V8 modules fixture")
            .put("version", "1.0.0")
            .put("runtime", "V8")
            .put("defaultEnabled", false)
            .put("maxCrashes", 1)
            .put(
                "capabilities",
                JSONArray(
                    if (network) listOf(PluginCapability.AGENT_TOOLS, PluginCapability.NETWORK)
                    else listOf(PluginCapability.AGENT_TOOLS),
                ),
            )
        val schema = JSONObject()
            .put("type", "function")
            .put("function", JSONObject()
                .put("name", "module_fixture")
                .put("description", "fixture")
                .put("parameters", JSONObject().put("type", "object").put("properties", JSONObject())))
        val tool = JSONObject()
            .put("name", "module_fixture")
            .put("script", "tools/run.js")
            .put("risk", "READ_ONLY")
            .put("schema", schema)
        val root = JSONObject().put("manifest", manifest).put("tools", JSONArray().put(tool))
        if (moduleRoots != null) root.put("v8ModuleRoots", JSONArray(moduleRoots))
        ZipOutputStream(FileOutputStream(file)).use { zip ->
            fun put(name: String, text: String) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(text.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
            put("manifest.json", root.toString())
            put("tools/run.js", "module.exports = function(args){ return { ok: true }; };")
            (modules + extraEntries).forEach { (name, text) -> put(name, text) }
        }
        return file
    }

    private fun defaultModules(): Map<String, String> = linkedMapOf(
        "lib/helper.js" to "var data = require('./data.json'); module.exports = function(){ return data.prefix; };",
        "lib/data.json" to "{\"prefix\":\"hello\"}",
        "lib/esm-entry.mjs" to "export const x = 1; export default x;",
        "node_modules/tiny-pkg/package.json" to "{\"name\":\"tiny-pkg\",\"main\":\"index.js\"}",
        "node_modules/tiny-pkg/index.js" to "module.exports = require('../../lib/helper');",
    )
}
