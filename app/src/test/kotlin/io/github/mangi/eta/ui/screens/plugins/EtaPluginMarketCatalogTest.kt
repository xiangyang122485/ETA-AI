package io.github.mangi.eta.ui.screens.plugins

import io.github.mangi.eta.plugin.EtapPackageLoader
import io.github.mangi.eta.plugin.EtapRegistryCatalogParser
import java.io.ByteArrayInputStream
import java.net.URI
import java.io.File
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EtaPluginMarketCatalogTest {
    private fun catalogBytes(): ByteArray = File("../samples/plugins/registry.json").readBytes()

    private fun catalog() = EtapRegistryCatalogParser.parse(ByteArrayInputStream(catalogBytes()))

    private fun sha256(file: File): String = MessageDigest.getInstance("SHA-256")
        .digest(file.readBytes())
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    @Test
    fun remoteRegistryCandidatesMatchRepositoryPackages() {
        val parsed = catalog()
        assertEquals("io.github.mangi.eta.featured", parsed.id)
        assertTrue(parsed.candidates.size >= 6)
        parsed.candidates.forEach { candidate ->
            val fileName = URI(candidate.effectiveArchiveSource.reference).path.substringAfterLast('/')
            val archive = File("../samples/plugins/$fileName")
            assertTrue("missing repository archive for ${candidate.pluginId}", archive.isFile)
            assertEquals("digest mismatch for ${candidate.pluginId}", candidate.archiveDigest, sha256(archive))
            val loaded = EtapPackageLoader.load(archive)
            assertEquals(candidate.pluginId, loaded.manifest.id)
            assertEquals(candidate.version, loaded.manifest.version)
            val guide = EtaPluginMarketDefaults.guideFor(candidate.pluginId)
            assertTrue(guide.highlights.isNotEmpty())
            assertTrue(guide.category in EtaPluginMarketDefaults.CATEGORIES)
        }
    }

    @Test
    fun findCandidateMatchesPluginIdDisplayNameAndNpmStyleAlias() {
        val parsed = catalog()
        assertEquals("eta.pollinations.image", EtaPluginMarketDefaults.findCandidate(parsed, "eta.pollinations.image")?.pluginId)
        assertEquals("eta.pollinations.image", EtaPluginMarketDefaults.findCandidate(parsed, "Pollinations 图像生成")?.pluginId)
        assertEquals("eta.pollinations.image", EtaPluginMarketDefaults.findCandidate(parsed, "pollinations 图像生成")?.pluginId)
        assertEquals("eta.pollinations.image", EtaPluginMarketDefaults.findCandidate(parsed, "eta-pollinations-image")?.pluginId)
        assertEquals(null, EtaPluginMarketDefaults.findCandidate(parsed, "io.example.unknown"))
    }

    @Test
    fun filterMatchesQueryAndCategory() {
        val parsed = catalog()
        val image = EtaPluginMarketDefaults.filterCandidates(parsed, query = "生图", category = "全部")
        assertTrue(image.any { it.pluginId == "eta.pollinations.image" })

        val searchCategory = EtaPluginMarketDefaults.filterCandidates(parsed, query = "", category = "搜索")
        assertEquals(
            setOf("demo.wikipedia.search", "demo.jina.reader"),
            searchCategory.map { it.pluginId }.toSet(),
        )
        assertTrue(EtaPluginMarketDefaults.filterCandidates(parsed, query = "no-such-plugin", category = "全部").isEmpty())
    }

    @Test
    fun unknownPluginGetsSafeDefaultGuide() {
        val guide = EtaPluginMarketDefaults.guideFor("io.example.unknown")
        assertNotNull(guide)
        assertTrue(guide.highlights.isNotEmpty())
        assertEquals("扩展", EtaPluginMarketDefaults.categoryOf("io.example.unknown"))
    }

    @Test
    fun shortDigestKeepsEnds() {
        val digest = "0123456789abcdef0123456789abcdef"
        assertEquals("01234567…89abcdef", EtaPluginMarketDefaults.shortDigest(digest))
        assertEquals("short", EtaPluginMarketDefaults.shortDigest("short"))
    }
}