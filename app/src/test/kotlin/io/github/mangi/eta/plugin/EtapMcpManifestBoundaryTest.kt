package io.github.mangi.eta.plugin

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

class EtapMcpManifestBoundaryTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private fun archive(
        capabilities: List<String> = listOf(PluginCapability.MCP, PluginCapability.NETWORK),
        servers: JSONArray = JSONArray(),
        rawServers: String? = null,
    ): File {
        val manifest = JSONObject()
            .put("id", "test.plugin")
            .put("name", "Test")
            .put("version", "1.0.0")
            .put("runtime", "JS")
            .put("defaultEnabled", false)
            .put("maxCrashes", 1)
            .put("capabilities", JSONArray(capabilities))
        val payload = """{"manifest":$manifest,"mcpServers":${rawServers ?: servers}}"""
        val file = temporaryFolder.newFile("${UUID.randomUUID()}.etap")
        ZipOutputStream(FileOutputStream(file)).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(payload.toByteArray(Charsets.UTF_8))
            zip.closeEntry()
        }
        return file
    }

    private fun server(id: Any = "remote.one", name: Any = "Remote MCP", url: Any = "https://mcp.example.com/rpc") =
        JSONObject().put("id", id).put("name", name).put("url", url)

    private fun assertRejected(file: File) {
        assertTrue(runCatching { EtapPackageLoader.load(file) }.isFailure)
    }

    @Test
    fun rejectsUnpairedMcpAndNetworkCapabilities() {
        assertRejected(archive(capabilities = listOf(PluginCapability.MCP)))
        assertRejected(archive(capabilities = listOf(PluginCapability.NETWORK)))
    }

    @Test
    fun rejectsWrongRawJsonTypesForServerFields() {
        listOf(
            """{"id":7,"name":"Remote MCP","url":"https://mcp.example.com/rpc"}""",
            """{"id":"remote.one","name":false,"url":"https://mcp.example.com/rpc"}""",
            """{"id":"remote.one","name":"Remote MCP","url":42}""",
            """{"id":"remote.one","name":"Remote MCP","url":"https://mcp.example.com/rpc","transport":"http"}""",
            """{"id":"remote.one","name":"Remote MCP","url":"https://mcp.example.com/rpc","redirects":true}""",
        ).forEach { raw -> assertRejected(archive(rawServers = "[$raw]")) }
    }

    @Test
    fun rejectsCredentialsQueryAndFragmentInUrls() {
        listOf(
            "https://user:secret@mcp.example.com/rpc",
            "https://mcp.example.com/rpc?token=secret",
            "https://mcp.example.com/rpc#fragment",
        ).forEach { url -> assertRejected(archive(servers = JSONArray().put(server(url = url)))) }
    }

    @Test
    fun rejectsDuplicateIdsAndNames() {
        val sameId = JSONArray()
            .put(server(id = "remote.one", name = "First"))
            .put(server(id = "remote.one", name = "Second"))
        val sameName = JSONArray()
            .put(server(id = "remote.one", name = "Remote"))
            .put(server(id = "remote.two", name = "Remote"))
        assertRejected(archive(servers = sameId))
        assertRejected(archive(servers = sameName))
    }

    @Test
    fun enforcesNonEmptyAndMaximumServerList() {
        assertRejected(archive())
        val tooMany = JSONArray()
        repeat(EtapPackageLoader.MAX_MCP_SERVERS + 1) { index ->
            tooMany.put(server(id = "remote.$index", name = "Remote $index"))
        }
        assertRejected(archive(servers = tooMany))
    }

    @Test
    fun acceptsMaximumServerListWithFixedTransportAndNoNetworkRequest() {
        val servers = JSONArray()
        repeat(EtapPackageLoader.MAX_MCP_SERVERS) { index ->
            servers.put(server(id = "remote.$index", name = "Remote $index"))
        }
        val loaded = EtapPackageLoader.load(archive(servers = servers))
        assertEquals(EtapPackageLoader.MAX_MCP_SERVERS, loaded.mcpServers.size)
        assertTrue(loaded.mcpServers.all { it.definitionJson.getString("transport") == "http" })
        assertTrue(loaded.mcpServers.all { it.definitionJson.getBoolean("enabled") })
    }

    @Test
    fun revalidationRejectsDuplicateNamesAndNonCanonicalTransportValues() {
        val servers = JSONArray()
            .put(server(id = "remote.one", name = "Remote one"))
            .put(server(id = "remote.two", name = "Remote two"))
        val loaded = EtapPackageLoader.load(archive(servers = servers))
        loaded.mcpServers[1].definitionJson.put("name", "Remote one")
        assertTrue(runCatching { EtapPackageLoader.validateLoadedPackage(loaded) }.isFailure)

        val single = EtapPackageLoader.load(archive(servers = JSONArray().put(server())))
        single.mcpServers.single().definitionJson.put("transport", "sse")
        assertTrue(runCatching { EtapPackageLoader.validateLoadedPackage(single) }.isFailure)
        single.mcpServers.single().definitionJson.put("transport", "http")
            .put("protocolMode", "legacy")
        assertTrue(runCatching { EtapPackageLoader.validateLoadedPackage(single) }.isFailure)
    }
}
