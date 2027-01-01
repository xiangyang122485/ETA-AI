package io.github.mangi.eta.plugin

import java.security.KeyPairGenerator
import java.util.Base64
import java.io.File
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class EtapMarketplaceClientTest {
    @Test
    fun `catalog cache is isolated by source and rejects corrupted snapshots`() {
        val directory = File(System.getProperty("java.io.tmpdir"), "etap-market-cache-${System.nanoTime()}")
        val cache = EtapRegistryCatalogCache(directory)
        val sourceUrl = "https://registry.example/catalog.json"
        val raw = """{"schemaVersion":1,"id":"catalog.one","name":"Catalog","source":{"kind":"remote","reference":"$sourceUrl","publisher":"publisher.one"},"candidates":[]}"""
        val document = EtapRegistryCatalogDocument(raw, EtapRegistryCatalogParser.parse(raw))
        try {
            cache.write(sourceUrl, document)
            assertEquals("catalog.one", cache.read(sourceUrl)?.id)
            assertNull(cache.read("https://other.example/catalog.json"))
            directory.listFiles()!!.single().writeText("not a catalog")
            assertNull(cache.read(sourceUrl))
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun `publisher signature verifies and revoked key fails`() {
        val generator = KeyPairGenerator.getInstance("Ed25519")
        val pair = generator.generateKeyPair()
        val candidate = EtapRegistryCandidate(
            pluginId = "demo.plugin",
            name = "Demo",
            version = "1.0.0",
            archiveDigest = "a".repeat(64),
            source = EtapRegistrySource("remote", "https://registry.example/catalog.json", "publisher.one"),
            summary = "demo",
            archiveSource = EtapRegistrySource("remote", "https://registry.example/demo.etap", "publisher.one"),
        )
        val catalog = EtapRegistryCatalog(
            1,
            "catalog.one",
            "Catalog",
            candidate.source,
            listOf(candidate),
        )
        val signature = java.security.Signature.getInstance("Ed25519").apply {
            initSign(pair.private)
            update(candidate.signedPayload(catalog))
        }.sign()
        val proof = EtapPublisherProof("key.one", Base64.getEncoder().encodeToString(signature))
        val signed = candidate.copy(publisherProof = proof)
        val trust = InMemoryEtapPublisherTrustStore(listOf(
            EtapPublisherTrustKey(
                "key.one",
                "publisher.one",
                Base64.getEncoder().encodeToString(pair.public.encoded),
            ),
        ))
        val verifier = EtapPublisherSignatureVerifier(trust)
        assertTrue(verifier.verify(catalog, signed))
        // 目录元数据变化不影响证明；包身份字段被替换则必须失败。
        assertTrue(verifier.verify(catalog.copy(source = catalog.source.copy(reference = "https://other.example/catalog.json")), signed))
        assertFalse(verifier.verify(catalog, signed.copy(archiveDigest = "b".repeat(64))))
        assertFalse(verifier.verify(catalog, signed.copy(source = signed.source.copy(publisher = "publisher.two"))))
        trust.revoke("key.one")
        assertFalse(verifier.verify(catalog, signed))
    }

    @Test
    fun `github repository input requires exactly an https owner and repository`() {
        val client = EtapMarketplaceRemoteClient(OkHttpClient())
        assertTrue(client.isGitHubRepositoryReference("https://github.com/example/plugin"))
        assertFalse(client.isGitHubRepositoryReference("https://github.com/example/plugin/releases"))
        assertFalse(client.isGitHubRepositoryReference("https://user@github.com/example/plugin"))
        assertFalse(client.isGitHubRepositoryReference("http://github.com/example/plugin"))
        assertFalse(client.isGitHubRepositoryReference("https://github.com:444/example/plugin"))
        assertFalse(client.isGitHubRepositoryReference("https://github.com/example/plugin?ref=main"))
    }

    @Test
    fun `direct archive entry point rejects non https input before network access`() = runBlocking {
        val client = EtapMarketplaceRemoteClient(OkHttpClient())
        val failure = runCatching { client.fetchRemoteEtapArchive("http://example.invalid/plugin.etap") }.exceptionOrNull()
        assertEquals("REGISTRY_REMOTE_SOURCE_INVALID", failure?.message)
    }

    @Test
    fun `npm archive entry point rejects package names without exact version and entry`() = runBlocking {
        val client = EtapMarketplaceRemoteClient(OkHttpClient())
        val failure = runCatching { client.fetchNpmEtapArchive("example-plugin") }.exceptionOrNull()
        assertEquals("ETAP_NPM_REFERENCE_INVALID", failure?.message)
    }

    @Test
    fun `unsigned or publisher-mismatched candidate fails closed`() {
        val catalogSource = EtapRegistrySource("remote", "https://registry.example/catalog.json", "publisher.one")
        val candidate = EtapRegistryCandidate("demo.plugin", "Demo", "1.0.0", "a".repeat(64), catalogSource)
        val catalog = EtapRegistryCatalog(1, "catalog.one", "Catalog", catalogSource, listOf(candidate))
        val trust = InMemoryEtapPublisherTrustStore()
        assertFalse(EtapPublisherSignatureVerifier(trust).verify(catalog, candidate))
    }
}
