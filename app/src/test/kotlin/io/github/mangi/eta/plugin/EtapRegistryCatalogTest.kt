package io.github.mangi.eta.plugin

import java.io.ByteArrayInputStream
import java.io.InputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EtapRegistryCatalogTest {
    private fun catalog(
        candidate: String = """{"pluginId":"demo.plugin","name":"Demo","version":"1.2.3","archiveDigest":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","source":{"kind":"local","reference":"content://catalog/demo.etap","publisher":"local-user"},"summary":"read only"}""",
        source: String = """{"kind":"local","reference":"content://catalog.json","publisher":"local-user"}""",
    ): String = """{"schemaVersion":1,"id":"local.catalog","name":"Local catalog","source":$source,"candidates":[$candidate]}"""

    @Test
    fun `parses versioned catalog with provenance and digest`() {
        val parsed = EtapRegistryCatalogParser.parse(catalog())
        assertEquals(1, parsed.schemaVersion)
        assertEquals("local-user", parsed.source.publisher)
        assertEquals("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", parsed.candidates.single().archiveDigest)
    }

    @Test
    fun `repository lists searches and filters without side effects`() {
        var opened = 0
        val repository = EtapRegistryCatalogRepository(EtapRegistrySourceProvider {
            opened++
            ByteArrayInputStream(catalog().toByteArray())
        })
        assertEquals("demo.plugin", repository.list().single().pluginId)
        assertEquals(1, repository.search("read only").size)
        assertEquals(1, repository.filter(version = "1.2.3").size)
        assertEquals(3, opened)
    }

    @Test
    fun `rejects unsupported schema invalid digest and remote non https provenance`() {
        assertFailure(catalog().replace("\"schemaVersion\":1", "\"schemaVersion\":2"))
        assertFailure(catalog(candidate = """{"pluginId":"demo.plugin","name":"Demo","version":"1.2.3","archiveDigest":"bad","source":{"kind":"local","reference":"content://catalog/demo.etap","publisher":"local-user"}}"""))
        assertFailure(catalog(source = """{"kind":"remote","reference":"http://example.invalid/catalog.json","publisher":"unknown"}"""))
    }

    @Test
    fun `rejects misleading source references with credentials fragments or malformed authorities`() {
        assertFailure(catalog(source = """{"kind":"local","reference":"content://user:pass@catalog/item","publisher":"p"}"""))
        assertFailure(catalog(source = """{"kind":"local","reference":"content://catalog/item#fragment","publisher":"p"}"""))
        assertFailure(catalog(source = """{"kind":"remote","reference":"https://user:pass@host.example/catalog.json","publisher":"p"}"""))
        assertFailure(catalog(source = """{"kind":"remote","reference":"https://host.example/catalog.json#fragment","publisher":"p"}"""))
        assertFailure(catalog(source = """{"kind":"remote","reference":"https://host.example:99999/catalog.json","publisher":"p"}"""))
    }

    @Test
    fun `normalizes bare registry host to https and rejects explicit http`() {
        assertEquals(
            "https://dshopen.org/index.json",
            normalizeEtapRegistryIndexReference("dshopen.org/index.json"),
        )
        assertEquals(
            "https://dshopen.org/index.json",
            normalizeEtapRegistryIndexReference(" https://dshopen.org/index.json "),
        )
        assertEquals(null, runCatching { normalizeEtapRegistryIndexReference("http://dshopen.org/index.json") }.getOrNull())
    }

    @Test
    fun `remote source remains metadata only and requires explicit HTTPS reference`() {
        val parsed = EtapRegistryCatalogParser.parse(
            catalog(source = """{"kind":"remote","reference":"https://configured.example/catalog.json","publisher":"configured-owner"}"""),
        )
        assertEquals("remote", parsed.source.kind)
        assertTrue(parsed.candidates.single().source.reference.startsWith("content://"))
    }

    @Test
    fun `bounds input candidates and field lengths and closes stream`() {
        var closed = false
        val input = object : InputStream() {
            private val delegate = ByteArrayInputStream(catalog().toByteArray())
            override fun read(): Int = delegate.read()
            override fun close() { closed = true; delegate.close() }
        }
        EtapRegistryCatalogParser.parse(input)
        assertTrue(closed)
        assertFailure(" ".repeat(EtapRegistryCatalogParser.MAX_INPUT_BYTES + 1))
        val many = (0..EtapRegistryCatalogParser.MAX_CANDIDATES).joinToString(",") { catalog().substringAfter("candidates\":[").substringBeforeLast("]") }
        assertFailure("""{"schemaVersion":1,"id":"local.catalog","name":"x","source":{"kind":"local","reference":"content://catalog","publisher":"p"},"candidates":[$many]}""")
        assertFailure(catalog().replace("Local catalog", "x".repeat(EtapRegistryCatalogParser.MAX_FIELD_LENGTH + 1)))
    }

    @Test
    fun `accepts a catalog larger than the previous one mebibyte limit`() {
        val candidate = catalog().substringAfter("candidates\":[").substringBeforeLast("]")
        val padding = "x".repeat(4_000)
        val candidates = (0 until 256).joinToString(",") { index ->
            candidate.replace("demo.plugin", "demo.plugin$index")
                .replace("read only", padding)
        }
        val large = """{"schemaVersion":1,"id":"large.catalog","name":"Large catalog","source":{"kind":"local","reference":"content://catalog.json","publisher":"local-user"},"candidates":[$candidates]}"""
        assertTrue(large.toByteArray().size > 1024 * 1024)
        assertEquals(256, EtapRegistryCatalogParser.parse(ByteArrayInputStream(large.toByteArray())).candidates.size)
    }

    @Test
    fun `accepts npm source with exact package version and entry`() {
        val reference = "npm+https://registry.npmjs.org/%40eta-plugins%2Fweather/1.2.3?entry=eta.etap"
        val parsed = EtapRegistryCatalogParser.parse(
            catalog(source = """{"kind":"npm","reference":"$reference","publisher":"eta"}"""),
        )
        assertEquals("npm", parsed.source.kind)
        assertEquals(reference, parsed.source.reference)
    }

    @Test
    fun `rejects npm ranges latest git references and unsafe entries`() {
        listOf(
            "npm+https://registry.npmjs.org/demo/latest?entry=eta.etap",
            "npm+https://registry.npmjs.org/demo/%5E1.0.0?entry=eta.etap",
            "git+https://github.com/example/demo.git",
            "npm+https://registry.npmjs.org/demo/1.0.0?entry=../eta.etap",
        ).forEach { reference ->
            assertFailure(catalog(source = """{"kind":"npm","reference":"$reference","publisher":"eta"}"""))
        }
    }

    @Test
    fun `rejects unknown fields at each object boundary`() {
        assertFailure(catalog().replace("\"name\":\"Local catalog\"", "\"name\":\"Local catalog\",\"other\":true"))
        assertFailure(catalog(source = """{"kind":"local","reference":"content://catalog.json","publisher":"local-user","extra":1}"""))
        assertFailure(catalog(candidate = """{"pluginId":"demo.plugin","name":"Demo","version":"1.2.3","archiveDigest":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","source":{"kind":"local","reference":"content://catalog/demo.etap","publisher":"p"},"unknown":true}"""))
    }

    private fun assertFailure(json: String) {
        val failure = runCatching { EtapRegistryCatalogParser.parse(json) }.exceptionOrNull()
        assertTrue("expected catalog validation failure", failure is EtapRegistryCatalogException)
    }
}
