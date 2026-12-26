package io.github.mangi.eta.plugin

import io.github.mangi.eta.agent.mcp.EtapConnectorCatalogProviderFactory
import io.github.mangi.eta.kernel.EtaHostRpc
import io.github.mangi.eta.ui.screens.mcp.McpConnectorCatalog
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

class EtapConnectorCatalogProviderPackageTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun packageLoadsAndRegistersOnlyWhenGrantedAndRevokesOnDisable() {
        val definition = EtapPackageLoader.load(archive())
        val provider = definition.connectorCatalogProviders.single()
        assertEquals("remote", provider.id)
        assertEquals("Remote Catalog", provider.name)

        val host = host()
        host.registerInstalledPackage(definition)
        val owner = definition.manifest.id
        val denied = runCatching { host.enable(owner, manual = true) }.exceptionOrNull()
        assertTrue(denied is PluginException)
        assertTrue(host.activeExtensionsWithOwner(ExtensionPoints.CONNECTOR_CATALOG_PROVIDERS).isEmpty())

        host.grantCapabilities(owner, setOf(PluginCapability.CONNECTORS, PluginCapability.NETWORK))
        host.enable(owner, manual = true)
        val active = host.activeExtensionsWithOwner(ExtensionPoints.CONNECTOR_CATALOG_PROVIDERS)
        assertEquals(1, active.size)
        val (ownerId, contribution) = active.single()
        assertEquals(owner, ownerId)
        assertEquals("remote", contribution.id)

        host.disable(owner)
        assertTrue(host.activeExtensionsWithOwner(ExtensionPoints.CONNECTOR_CATALOG_PROVIDERS).isEmpty())
    }

    @Test
    fun invalidDeclarationsAreRejectedByLoader() {
        assertRejected(archive(includeProviders = false), "ETAP_CAPABILITY_PAYLOAD_MISMATCH")
        assertRejected(archive(capabilities = listOf(PluginCapability.CONNECTORS)), "ETAP_CONNECTORS_CAPABILITY_PAIR_INVALID")
        assertRejected(archive(providerId = "Bad ID"), "ETAP_CONNECTOR_CATALOG_PROVIDER_ID_INVALID")
        assertRejected(archive(name = ""), "ETAP_CONNECTOR_CATALOG_PROVIDER_NAME_INVALID")
        assertRejected(archive(scriptPath = "tools/catalog.js"), "ETAP_CONNECTOR_CATALOG_SCRIPT_INVALID")
    }

    @Test
    fun providerUsesNetworkBrokerAndFactoryParsesValidatedEntries() {
        var calls = 0
        lateinit var hostRef: PluginHost
        val host = host(
            broker = { payload, isCancelled, _ ->
                assertTrue(!isCancelled())
                val request = JSONObject(payload)
                assertEquals("https://catalog.example.com/list", request.getString("url"))
                calls++
                EtaHostRpc.success(JSONObject().put("status", 200).put("contentType", "application/json").put("body", "{\"entries\":[]}"))
            },
            executor = { ownerId, generation, _, _, _ ->
                val envelope = JSONObject(
                    hostRef.handleIsolatedHostCall(
                        ownerId,
                        generation,
                        "http.request",
                        JSONObject().put("url", "https://catalog.example.com/list").put("method", "GET").toString(),
                        { false },
                    ),
                )
                assertTrue(envelope.getBoolean("ok"))
                "{\"ok\":true,\"entries\":[{\"id\":\"team_notes\",\"name\":\"Team Notes\",\"description\":\"Team connector\",\"category\":\"collab\",\"auth\":\"bearer\",\"endpoint\":\"https://mcp.example.com/mcp\"}]}"
            },
        )
        hostRef = host
        val definition = EtapPackageLoader.load(archive())
        host.registerInstalledPackage(definition)
        val owner = definition.manifest.id
        val denied = JSONObject(host.handleIsolatedHostCall(owner, 1L, "http.request", "{}"))
        assertEquals("CAPABILITY_DENIED", denied.getJSONObject("error").getString("code"))
        assertEquals(0, calls)

        host.grantCapabilities(owner, setOf(PluginCapability.CONNECTORS, PluginCapability.NETWORK))
        host.enable(owner, manual = true)
        val generation = requireNotNull(host.activationGeneration(owner))
        val raw = host.executeEtapConnectorCatalogProviderScript(owner, generation, "providers/catalog.js", "{}") { false }
        assertTrue(raw.contains("team_notes"))
        assertEquals(1, calls)

        val contribution = EtapConnectorCatalogProviderFactory.contribution("remote", "Remote Catalog", "providers/catalog.js") { _, _, _ ->
            "{\"ok\":true,\"entries\":[{\"id\":\"team_notes\",\"name\":\"Team Notes\",\"description\":\"Team connector\",\"category\":\"collab\",\"auth\":\"bearer\",\"endpoint\":\"https://mcp.example.com/mcp\",\"keywords\":[\"team notes\"]}]}"
        }
        val entries = contribution.provider.load { false }
        assertEquals(1, entries.size)
        assertEquals("team_notes", entries.single().id)
        assertEquals(listOf("team notes"), entries.single().keywords)

        val arrayFactory = EtapConnectorCatalogProviderFactory.contribution("remote", "Remote Catalog", "providers/catalog.js") { _, _, _ ->
            "[{\"id\":\"array_entry\",\"name\":\"Array Entry\",\"description\":\"From array\",\"category\":\"dev\",\"auth\":\"public\",\"endpoint\":\"https://mcp.example.com/mcp\"}]"
        }
        assertEquals("array_entry", arrayFactory.provider.load { false }.single().id)

        val failedFactory = EtapConnectorCatalogProviderFactory.contribution("remote", "Remote Catalog", "providers/catalog.js") { _, _, _ ->
            "{\"ok\":false,\"message\":\"catalog offline\"}"
        }
        assertTrue(runCatching { failedFactory.provider.load { false } }.exceptionOrNull() is IllegalStateException)

        val emptyFactory = EtapConnectorCatalogProviderFactory.contribution("remote", "Remote Catalog", "providers/catalog.js") { _, _, _ ->
            "{\"ok\":true,\"entries\":[]}"
        }
        assertEquals("CONNECTOR_CATALOG_EMPTY", runCatching { emptyFactory.provider.load { false } }.exceptionOrNull()?.message)

        val invalidFactory = EtapConnectorCatalogProviderFactory.contribution("remote", "Remote Catalog", "providers/catalog.js") { _, _, _ ->
            "{\"ok\":true,\"entries\":[{\"id\":\"bad\",\"name\":\"Bad\",\"description\":\"Bad\",\"category\":\"unknown\",\"auth\":\"bearer\",\"endpoint\":\"https://mcp.example.com/mcp\"}]}"
        }
        assertEquals("ETAP_CONNECTOR_CATALOG_KIND_INVALID", runCatching { invalidFactory.provider.load { false } }.exceptionOrNull()?.message)
    }

    @Test
    fun selectedProviderCatalogCanReplaceBuiltInIdsWhileKeepingCustomEntry() {
        val replacement = ConnectorCatalogContribution(
            id = "github",
            name = "Plugin GitHub",
            description = "公司内部 GitHub 目录",
            category = "dev",
            auth = "bearer",
            endpoint = "https://github.example.com/mcp",
        )
        val catalog = McpConnectorCatalog.catalogWith(listOf(replacement))
        val github = catalog.first { it.id == "github" }
        assertEquals("Plugin GitHub", github.name)
        assertEquals("https://github.example.com/mcp", github.endpoint)
        assertTrue(catalog.any { it.id == "custom" })
    }

    private fun host(
        broker: ((String, () -> Boolean, (String) -> ByteArray?) -> String)? = null,
        executor: ((String, Long, String, String, () -> Boolean) -> String)? = null,
    ): PluginHost = PluginHost(
        store = MemoryPluginStateStore(),
        grantedCapabilities = setOf(PluginCapability.CONNECTORS, PluginCapability.NETWORK),
        requireExplicitCapabilityGrants = true,
        isolatedScriptExecutor = executor ?: { _, _, _, _, _ -> "{}" },
        networkRequestBroker = broker,
        connectorCatalogContributionFactory = { id, name, _, _, _ ->
            ConnectorCatalogProviderContribution(id, name, PluginConnectorCatalogProvider { emptyList() })
        },
    )

    private fun assertRejected(file: File, expectedCode: String) {
        val failure = runCatching { EtapPackageLoader.load(file) }.exceptionOrNull()
        assertEquals(expectedCode, failure?.message)
    }

    private fun archive(
        capabilities: List<String> = listOf(PluginCapability.CONNECTORS, PluginCapability.NETWORK),
        providerId: String = "remote",
        name: String = "Remote Catalog",
        scriptPath: String = "providers/catalog.js",
        includeProviders: Boolean = true,
    ): File {
        val file = temporaryFolder.newFile("${UUID.randomUUID()}.etap")
        val manifest = JSONObject()
            .put("id", "dev.connector.fixture")
            .put("name", "Connector catalog fixture")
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
        if (includeProviders) root.put("connectorCatalogProviders", JSONArray().put(provider))
        ZipOutputStream(FileOutputStream(file)).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(root.toString().toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            if (scriptPath == "providers/catalog.js") {
                zip.putNextEntry(ZipEntry("providers/catalog.js"))
                zip.write("return JSON.stringify({ ok: true, entries: [] });".toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }
        return file
    }
}
