package io.github.mangi.eta.plugin

import io.github.mangi.eta.agent.model.EtapCompactionProviderFactory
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

class EtapCompactionProviderPackageTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun packageLoadsAndRegistersOnlyWhenGrantedAndRevokesOnDisable() {
        val definition = EtapPackageLoader.load(archive())
        val provider = definition.compactionProviders.single()
        assertEquals("local", provider.id)
        assertEquals("Local Summary", provider.name)

        val host = host()
        host.registerInstalledPackage(definition)
        val owner = definition.manifest.id
        val denied = runCatching { host.enable(owner, manual = true) }.exceptionOrNull()
        assertTrue(denied is PluginException)
        assertTrue(host.activeExtensionsWithOwner(ExtensionPoints.COMPACTION_PROVIDERS).isEmpty())

        host.grantCapabilities(owner, setOf(PluginCapability.COMPACTION))
        host.enable(owner, manual = true)
        val active = host.activeExtensionsWithOwner(ExtensionPoints.COMPACTION_PROVIDERS)
        assertEquals(1, active.size)
        val (ownerId, contribution) = active.single()
        assertEquals(owner, ownerId)
        assertEquals("local", contribution.id)

        host.disable(owner)
        assertTrue(host.activeExtensionsWithOwner(ExtensionPoints.COMPACTION_PROVIDERS).isEmpty())
    }

    @Test
    fun invalidDeclarationsAreRejectedByLoader() {
        assertRejected(archive(includeProviders = false), "ETAP_CAPABILITY_PAYLOAD_MISMATCH")
        assertRejected(archive(capabilities = listOf(PluginCapability.UI)), "ETAP_CAPABILITY_PAYLOAD_MISMATCH")
        assertRejected(archive(providerId = "Bad ID"), "ETAP_COMPACTION_PROVIDER_ID_INVALID")
        assertRejected(archive(name = ""), "ETAP_COMPACTION_PROVIDER_NAME_INVALID")
        assertRejected(archive(scriptPath = "tools/summary.js"), "ETAP_COMPACTION_SCRIPT_INVALID")
    }

    @Test
    fun factoryValidatesRequestResponseAndCancellation() {
        val contribution = EtapCompactionProviderFactory.contribution("local", "Local Summary", "providers/summary.js") { _, argumentsJson, _ ->
            val arguments = JSONObject(argumentsJson)
            assertEquals("hello", arguments.getString("transcript"))
            assertEquals("old", arguments.getString("previousSummary"))
            assertEquals(1234, arguments.getInt("targetChars"))
            assertTrue(arguments.getBoolean("roleplay"))
            "{\"ok\":true,\"summary\":\"condensed summary\"}"
        }
        val result = contribution.provider.summarize(
            PluginCompactionRequest("hello", "old", 1234, true),
            { false },
        )
        assertEquals("condensed summary", result.summary)

        val failed = EtapCompactionProviderFactory.contribution("local", "Local Summary", "providers/summary.js") { _, _, _ ->
            "{\"ok\":false,\"message\":\"summary offline\"}"
        }
        assertEquals("summary offline", runCatching {
            failed.provider.summarize(PluginCompactionRequest("hello"), { false })
        }.exceptionOrNull()?.message)

        val invalid = EtapCompactionProviderFactory.contribution("local", "Local Summary", "providers/summary.js") { _, _, _ -> "not json" }
        assertEquals("COMPACTION_PLUGIN_RESPONSE_INVALID", runCatching {
            invalid.provider.summarize(PluginCompactionRequest("hello"), { false })
        }.exceptionOrNull()?.message)

        val empty = EtapCompactionProviderFactory.contribution("local", "Local Summary", "providers/summary.js") { _, _, _ ->
            "{\"ok\":true,\"summary\":\"   \"}"
        }
        assertEquals("COMPACTION_SUMMARY_EMPTY", runCatching {
            empty.provider.summarize(PluginCompactionRequest("hello"), { false })
        }.exceptionOrNull()?.message)

        val cancellation = EtapCompactionProviderFactory.contribution("local", "Local Summary", "providers/summary.js") { _, _, _ -> "{}" }
        assertEquals("COMPACTION_PLUGIN_CANCELLED", runCatching {
            cancellation.provider.summarize(PluginCompactionRequest("hello"), { true })
        }.exceptionOrNull()?.message)
    }

    @Test
    fun optionalNetworkCapabilityEnablesHostHttpBrokerForCompactionProvider() {
        var calls = 0
        val host = host(
            capabilities = listOf(PluginCapability.COMPACTION, PluginCapability.NETWORK),
            broker = { payload, _, _ ->
                assertEquals("https://summary.example.com/compact", JSONObject(payload).getString("url"))
                calls++
                EtaHostRpc.success(JSONObject().put("status", 200).put("contentType", "application/json").put("body", "{\"ok\":true}"))
            },
        )
        val definition = EtapPackageLoader.load(archive(capabilities = listOf(PluginCapability.COMPACTION, PluginCapability.NETWORK)))
        host.registerInstalledPackage(definition)
        val owner = definition.manifest.id
        host.grantCapabilities(owner, setOf(PluginCapability.COMPACTION, PluginCapability.NETWORK))
        host.enable(owner, manual = true)
        val generation = requireNotNull(host.activationGeneration(owner))
        val envelope = JSONObject(
            host.handleIsolatedHostCall(
                owner,
                generation,
                "http.request",
                JSONObject().put("url", "https://summary.example.com/compact").put("method", "GET").toString(),
                { false },
            ),
        )
        assertTrue(envelope.getBoolean("ok"))
        assertEquals(1, calls)
    }

    private fun host(
        capabilities: List<String> = listOf(PluginCapability.COMPACTION),
        broker: ((String, () -> Boolean, (String) -> ByteArray?) -> String)? = null,
    ): PluginHost = PluginHost(
        store = MemoryPluginStateStore(),
        grantedCapabilities = capabilities.toSet(),
        requireExplicitCapabilityGrants = true,
        isolatedScriptExecutor = { _, _, _, _, _ -> "{\"ok\":true,\"summary\":\"fixture\"}" },
        networkRequestBroker = broker,
        compactionContributionFactory = { id, name, _, script, _ ->
            EtapCompactionProviderFactory.contribution(id, name, script) { _, _, _ ->
                "{\"ok\":true,\"summary\":\"fixture\"}"
            }
        },
    )

    private fun assertRejected(file: File, expectedCode: String) {
        val failure = runCatching { EtapPackageLoader.load(file) }.exceptionOrNull()
        assertEquals(expectedCode, failure?.message)
    }

    private fun archive(
        capabilities: List<String> = listOf(PluginCapability.COMPACTION),
        providerId: String = "local",
        name: String = "Local Summary",
        scriptPath: String = "providers/summary.js",
        includeProviders: Boolean = true,
    ): File {
        val file = temporaryFolder.newFile("${UUID.randomUUID()}.etap")
        val manifest = JSONObject()
            .put("id", "dev.compaction.fixture")
            .put("name", "Compaction provider fixture")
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
        if (includeProviders) root.put("compactionProviders", JSONArray().put(provider))
        ZipOutputStream(FileOutputStream(file)).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(root.toString().toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            if (scriptPath == "providers/summary.js") {
                zip.putNextEntry(ZipEntry("providers/summary.js"))
                zip.write("return JSON.stringify({ ok: true, summary: \"fixture\" });".toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }
        return file
    }
}
