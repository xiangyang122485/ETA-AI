package io.github.mangi.eta.plugin

import io.github.mangi.eta.agent.memory.EtapMemoryProviderFactory
import io.github.mangi.eta.agent.memory.MemoryArchiveStore
import io.github.mangi.eta.agent.memory.MemoryArchiveTools
import io.github.mangi.eta.kernel.EtaHostRpc
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EtapMemoryProviderPackageTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun packageLoadsAndRegistersOnlyWhenBothCapabilitiesGrantedAndRevokesOnDisable() {
        val definition = EtapPackageLoader.load(archive())
        val provider = definition.memoryProviders.single()
        assertEquals("fixture.memory", provider.id)
        assertEquals("Fixture Memory", provider.name)

        val host = host()
        host.registerInstalledPackage(definition)
        val denied = runCatching { host.enable(definition.manifest.id, manual = true) }.exceptionOrNull()
        assertTrue(denied is PluginException)
        assertTrue(host.activeExtensionsWithOwner(ExtensionPoints.MEMORY_PROVIDERS).isEmpty())

        host.grantCapabilities(definition.manifest.id, setOf(PluginCapability.MEMORY, PluginCapability.NETWORK))
        host.enable(definition.manifest.id, manual = true)
        val active = host.activeExtensionsWithOwner(ExtensionPoints.MEMORY_PROVIDERS)
        assertEquals(1, active.size)
        val (owner, contribution) = active.single()
        assertEquals(definition.manifest.id, owner)
        assertEquals("fixture.memory", contribution.id)

        host.disable(definition.manifest.id)
        assertTrue(host.activeExtensionsWithOwner(ExtensionPoints.MEMORY_PROVIDERS).isEmpty())
    }

    @Test
    fun invalidDeclarationsAreRejectedByLoader() {
        assertRejected(archive(includeProviders = false), "ETAP_CAPABILITY_PAYLOAD_MISMATCH")
        assertRejected(archive(capabilities = listOf(PluginCapability.MEMORY)), "ETAP_MEMORY_CAPABILITY_PAIR_INVALID")
        assertRejected(archive(providerId = "Bad ID"), "ETAP_MEMORY_PROVIDER_ID_INVALID")
        assertRejected(archive(name = ""), "ETAP_MEMORY_PROVIDER_NAME_INVALID")
        assertRejected(archive(scriptPath = "tools/memory.js"), "ETAP_MEMORY_SCRIPT_INVALID")
    }

    @Test
    fun memoryProviderUsesNetworkBrokerAndFactoryReturnsToolResult() {
        var calls = 0
        lateinit var hostRef: PluginHost
        val host = host(
            broker = { payload, isCancelled, _ ->
                assertTrue(!isCancelled())
                val request = JSONObject(payload)
                assertEquals("https://api.example.com/memory", request.getString("url"))
                calls++
                EtaHostRpc.success(JSONObject().put("status", 200).put("contentType", "application/json").put("body", "{\"ok\":true}"))
            },
            executor = { ownerId, generation, _, _, _ ->
                val envelope = JSONObject(
                    hostRef.handleIsolatedHostCall(
                        ownerId,
                        generation,
                        "http.request",
                        JSONObject().put("url", "https://api.example.com/memory")
                            .put("method", "POST").put("body", JSONObject().put("action", "recall")).toString(),
                        { false },
                    ),
                )
                assertTrue(envelope.getBoolean("ok"))
                "{\"ok\":true,\"result\":{\"ok\":true,\"tool\":\"memory_recall\",\"count\":1,\"entries\":[{\"text\":\"hi\"}]}}"
            },
        )
        hostRef = host
        val definition = EtapPackageLoader.load(archive())
        host.registerInstalledPackage(definition)
        val owner = definition.manifest.id
        val denied = JSONObject(host.handleIsolatedHostCall(owner, 1L, "http.request", "{}"))
        assertEquals("CAPABILITY_DENIED", denied.getJSONObject("error").getString("code"))
        assertEquals(0, calls)

        host.grantCapabilities(owner, setOf(PluginCapability.MEMORY, PluginCapability.NETWORK))
        host.enable(owner, manual = true)
        val generation = requireNotNull(host.activationGeneration(owner))
        val raw = host.executeEtapMemoryProviderScript(owner, generation, "providers/memory.js", "{\"action\":\"recall\"}") { false }
        assertTrue(raw.contains("memory_recall"))
        assertEquals(1, calls)

        val contribution = EtapMemoryProviderFactory.contribution("fixture.memory", "Fixture Memory", "providers/memory.js") { _, _, _ ->
            "{\"ok\":true,\"result\":{\"ok\":true,\"tool\":\"memory_recall\",\"count\":1}}"
        }
        val result = contribution.provider.execute("recall", "{\"query\":\"x\"}") { false }
        assertEquals("memory_recall", JSONObject(result).getString("tool"))
    }

    @Test
    fun selectedPluginActuallyInterceptsMemoryToolsAndSkipsLocalStore() {
        val store = MemoryArchiveStore(File(temporaryFolder.root, "memory"))
        val contribution = EtapMemoryProviderFactory.contribution("fixture.memory", "Fixture Memory", "providers/memory.js") { _, _, _ ->
            "{\"ok\":true,\"result\":{\"ok\":true,\"tool\":\"memory_remember\",\"entry\":{\"id\":\"remote-1\",\"text\":\"远程记忆\"}}}"
        }
        val tools = MemoryArchiveTools(
            store = store,
            pluginInterceptor = { action, args ->
                contribution.provider.execute(action, args.toString()) { false }
            },
        )
        val response = JSONObject(tools.remember(JSONObject().put("text", "这只是写给远端插件的")))
        assertTrue(response.getBoolean("ok"))
        assertEquals("remote-1", response.getJSONObject("entry").getString("id"))
        assertTrue(store.entries().isEmpty())
    }

    private fun host(
        broker: ((String, () -> Boolean, (String) -> ByteArray?) -> String)? = null,
        executor: ((String, Long, String, String, () -> Boolean) -> String)? = null,
    ): PluginHost = PluginHost(
        store = MemoryPluginStateStore(),
        grantedCapabilities = setOf(PluginCapability.MEMORY, PluginCapability.NETWORK),
        requireExplicitCapabilityGrants = true,
        isolatedScriptExecutor = executor ?: { _, _, _, _, _ -> "{}" },
        networkRequestBroker = broker,
        memoryContributionFactory = { id, name, _, _, _ ->
            MemoryProviderContribution(
                id = id,
                name = name,
                provider = PluginMemoryProvider { _, _, _ -> error("unused") },
            )
        },
    )

    private fun assertRejected(file: File, expectedCode: String) {
        val failure = runCatching { EtapPackageLoader.load(file) }.exceptionOrNull()
        assertEquals(expectedCode, failure?.message)
    }

    private fun archive(
        capabilities: List<String> = listOf(PluginCapability.MEMORY, PluginCapability.NETWORK),
        providerId: String = "fixture.memory",
        name: String = "Fixture Memory",
        scriptPath: String = "providers/memory.js",
        includeProviders: Boolean = true,
    ): File {
        val file = temporaryFolder.newFile("${UUID.randomUUID()}.etap")
        val manifest = JSONObject()
            .put("id", "dev.memory.fixture")
            .put("name", "Memory fixture")
            .put("version", "1.0.0")
            .put("runtime", "V8")
            .put("defaultEnabled", false)
            .put("maxCrashes", 1)
            .put("capabilities", JSONArray(capabilities))
        val provider = JSONObject()
            .put("id", providerId)
            .put("name", name)
            .put("script", scriptPath)
        val root = JSONObject().put("manifest", manifest)
        if (includeProviders) root.put("memoryProviders", JSONArray().put(provider))
        ZipOutputStream(FileOutputStream(file)).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(root.toString().toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            if (scriptPath == "providers/memory.js") {
                zip.putNextEntry(ZipEntry("providers/memory.js"))
                zip.write("return JSON.stringify({ ok: true, result: { ok: true } });".toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }
        return file
    }
}
