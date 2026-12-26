package io.github.mangi.eta.plugin

import io.github.mangi.eta.agent.knowledge.EtapKnowledgeParserFactory
import io.github.mangi.eta.kernel.EtaHostRpc
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EtapKnowledgeParserPackageTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun packageLoadsAndRegistersOnlyWhenBothCapabilitiesGrantedAndRevokesOnDisable() {
        val definition = EtapPackageLoader.load(archive())
        val parser = definition.knowledgeParsers.single()
        assertEquals("fixture.ocr", parser.id)
        assertEquals("Fixture OCR", parser.name)

        val host = host()
        host.registerInstalledPackage(definition)
        val denied = runCatching { host.enable(definition.manifest.id, manual = true) }.exceptionOrNull()
        assertTrue(denied is PluginException)
        assertTrue(host.activeExtensionsWithOwner(ExtensionPoints.KNOWLEDGE_PARSERS).isEmpty())

        host.grantCapabilities(definition.manifest.id, setOf(PluginCapability.KNOWLEDGE, PluginCapability.NETWORK))
        host.enable(definition.manifest.id, manual = true)
        val active = host.activeExtensionsWithOwner(ExtensionPoints.KNOWLEDGE_PARSERS)
        assertEquals(1, active.size)
        val (owner, contribution) = active.single()
        assertEquals(definition.manifest.id, owner)
        assertEquals("fixture.ocr", contribution.id)

        host.disable(definition.manifest.id)
        assertTrue(host.activeExtensionsWithOwner(ExtensionPoints.KNOWLEDGE_PARSERS).isEmpty())
    }

    @Test
    fun invalidDeclarationsAreRejectedByLoader() {
        assertRejected(archive(includeParsers = false), "ETAP_CAPABILITY_PAYLOAD_MISMATCH")
        assertRejected(archive(capabilities = listOf(PluginCapability.KNOWLEDGE)), "ETAP_KNOWLEDGE_CAPABILITY_PAIR_INVALID")
        assertRejected(archive(parserId = "Bad ID"), "ETAP_KNOWLEDGE_PARSER_ID_INVALID")
        assertRejected(archive(name = ""), "ETAP_KNOWLEDGE_PARSER_NAME_INVALID")
        assertRejected(archive(scriptPath = "tools/parser.js"), "ETAP_KNOWLEDGE_SCRIPT_INVALID")
    }

    @Test
    fun documentUploadUsesOneTimeHandleOnlyWithBothGrantsAndFactoryParsesSegments() {
        val document = byteArrayOf(5, 6, 7, 8)
        var calls = 0
        lateinit var hostRef: PluginHost
        var capturedHandle: String? = null
        val host = host(
            broker = { payload, isCancelled, resolver ->
                assertTrue(!isCancelled())
                val handle = JSONObject(payload).getJSONObject("document").getString("handle")
                val bytes = resolver(handle)
                if (bytes == null) {
                    EtaHostRpc.failure("HTTP_UPLOAD_INVALID", "文件句柄无效或已过期")
                } else {
                    capturedHandle = handle
                    assertArrayEquals(document, bytes)
                    calls++
                    EtaHostRpc.success(JSONObject().put("status", 200).put("contentType", "application/json").put("body", "{\"ok\":true}"))
                }
            },
            executor = { ownerId, generation, _, args, _ ->
                val handle = JSONObject(args).getJSONObject("document").getString("handle")
                val envelope = JSONObject(
                    hostRef.handleIsolatedHostCall(
                        ownerId,
                        generation,
                        "http.request",
                        JSONObject().put("url", "https://api.example.com/ocr")
                            .put("document", JSONObject().put("handle", handle)).toString(),
                        { false },
                    ),
                )
                assertTrue(envelope.getBoolean("ok"))
                "{\"ok\":true,\"segments\":[{\"locator\":\"第1页\",\"text\":\"扫描文字\"}],\"format\":\"pdf\"}"
            },
        )
        hostRef = host
        val definition = EtapPackageLoader.load(archive())
        host.registerInstalledPackage(definition)
        val owner = definition.manifest.id
        val denied = JSONObject(host.handleIsolatedHostCall(owner, 1L, "http.request", "{}"))
        assertEquals("CAPABILITY_DENIED", denied.getJSONObject("error").getString("code"))
        assertEquals(0, calls)

        host.grantCapabilities(owner, setOf(PluginCapability.KNOWLEDGE, PluginCapability.NETWORK))
        host.enable(owner, manual = true)
        val generation = requireNotNull(host.activationGeneration(owner))
        val result = host.executeEtapKnowledgeParserScript(owner, generation, "providers/parser.js", "{}", document) { false }
        assertTrue(result.contains("扫描文字"))
        assertEquals(1, calls)
        val handle = requireNotNull(capturedHandle)
        val expired = JSONObject(
            host.handleIsolatedHostCall(
                owner,
                generation,
                "http.request",
                JSONObject().put("url", "https://api.example.com/ocr")
                    .put("document", JSONObject().put("handle", handle)).toString(),
                { false },
            ),
        )
        assertEquals("HTTP_UPLOAD_INVALID", expired.getJSONObject("error").getString("code"))

        val contribution = EtapKnowledgeParserFactory.contribution("fixture.ocr", "Fixture OCR", "providers/parser.js") { _, _, _, _ ->
            "{\"ok\":true,\"format\":\"pdf\",\"segments\":[{\"locator\":\"第1页\",\"text\":\"扫描文字\"}],\"notes\":[\"OCR\"]}"
        }
        val parsed = contribution.parser.parse(
            PluginKnowledgeRequest(document, "scan.pdf", "application/pdf", "pdf"),
            { false },
        )
        assertEquals("pdf", parsed.format)
        assertEquals("第1页", parsed.segments.single().locator)
        assertEquals("扫描文字", parsed.segments.single().text)
        assertEquals(listOf("OCR"), parsed.notes)
    }

    private fun host(
        broker: ((String, () -> Boolean, (String) -> ByteArray?) -> String)? = null,
        executor: ((String, Long, String, String, () -> Boolean) -> String)? = null,
    ): PluginHost = PluginHost(
        store = MemoryPluginStateStore(),
        grantedCapabilities = setOf(PluginCapability.KNOWLEDGE, PluginCapability.NETWORK),
        requireExplicitCapabilityGrants = true,
        isolatedScriptExecutor = executor ?: { _, _, _, _, _ -> "{}" },
        networkRequestBroker = broker,
        knowledgeContributionFactory = { id, name, _, _, _ ->
            KnowledgeParserContribution(
                id = id,
                name = name,
                parser = PluginKnowledgeParser { _, _ -> error("unused") },
            )
        },
    )

    private fun assertRejected(file: File, expectedCode: String) {
        val failure = runCatching { EtapPackageLoader.load(file) }.exceptionOrNull()
        assertEquals(expectedCode, failure?.message)
    }

    private fun archive(
        capabilities: List<String> = listOf(PluginCapability.KNOWLEDGE, PluginCapability.NETWORK),
        parserId: String = "fixture.ocr",
        name: String = "Fixture OCR",
        scriptPath: String = "providers/parser.js",
        includeParsers: Boolean = true,
    ): File {
        val file = temporaryFolder.newFile("${UUID.randomUUID()}.etap")
        val manifest = JSONObject()
            .put("id", "dev.knowledge.fixture")
            .put("name", "Knowledge fixture")
            .put("version", "1.0.0")
            .put("runtime", "V8")
            .put("defaultEnabled", false)
            .put("maxCrashes", 1)
            .put("capabilities", JSONArray(capabilities))
        val parser = JSONObject()
            .put("id", parserId)
            .put("name", name)
            .put("script", scriptPath)
        val root = JSONObject().put("manifest", manifest)
        if (includeParsers) root.put("knowledgeParsers", JSONArray().put(parser))
        ZipOutputStream(FileOutputStream(file)).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(root.toString().toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            if (scriptPath == "providers/parser.js") {
                zip.putNextEntry(ZipEntry("providers/parser.js"))
                zip.write("return JSON.stringify({ ok: true, text: 'fixture' });".toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }
        return file
    }
}
