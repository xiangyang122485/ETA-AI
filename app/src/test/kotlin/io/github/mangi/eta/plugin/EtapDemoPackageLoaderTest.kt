package io.github.mangi.eta.plugin

import java.io.File
import java.util.zip.ZipFile
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EtapDemoPackageLoaderTest {
    @Test
    fun `developer kit checklist sample loads through Eta loader`() {
        val root = findRepositoryRoot()
        val loaded = EtapPackageLoader.load(File(root, "samples/plugins/eta-text-checklist.etap"))

        assertEquals("eta.text.checklist", loaded.manifest.id)
        assertEquals(PluginRuntime.V8, loaded.manifest.runtime)
        assertEquals(
            setOf(PluginCapability.AGENT_TOOLS, PluginCapability.SKILLS),
            loaded.manifest.capabilities,
        )
        assertEquals(1, loaded.tools.size)
        assertEquals("text_checklist", loaded.tools.single().name)
        assertTrue(loaded.tools.single().script?.contains("uncheckedItems") == true)
        assertEquals(1, loaded.skills.size)
        assertEquals("eta.text.checklist.guide", loaded.skills.single().id)
    }

    @Test
    fun `pollinations image sample loads through Eta loader`() {
        val root = findRepositoryRoot()
        val loaded = EtapPackageLoader.load(File(root, "samples/plugins/eta-pollinations-image.etap"))

        assertEquals("eta.pollinations.image", loaded.manifest.id)
        assertEquals(
            setOf(PluginCapability.AGENT_TOOLS, PluginCapability.SKILLS, PluginCapability.SECRETS),
            loaded.manifest.capabilities,
        )
        assertEquals(1, loaded.settingsSchema?.fields?.count { it.secret })
        assertEquals("pollinations_image_url", loaded.tools.single().name)
        assertTrue(loaded.tools.single().script?.contains("image.pollinations.ai/prompt") == true)
        assertEquals("eta.pollinations.image.guide", loaded.skills.single().id)
    }

    @Test
    fun `repository demo binary loads and matches its readable sources`() {
        val root = findRepositoryRoot()
        val packageFile = File(root, "samples/plugins/eta-demo-kit.etap")
        val sourceDirectory = File(root, "samples/plugins/eta-demo-kit")
        val loaded = EtapPackageLoader.load(packageFile)

        ZipFile(packageFile).use { archive ->
            val packagedManifest = archive.getInputStream(archive.getEntry("manifest.json")).use { it.readBytes() }
            assertArrayEquals(File(sourceDirectory, "manifest.json").readBytes(), packagedManifest)
            assertEquals(setOf("agent_tools", "skills", "ui"),
                org.json.JSONObject(packagedManifest.toString(Charsets.UTF_8)).getJSONObject("manifest")
                    .getJSONArray("capabilities").let { capabilities ->
                        (0 until capabilities.length()).map { capabilities.getString(it) }.toSet()
                    },
            )
            val packagedScript = archive.getInputStream(archive.getEntry("tools/demo_text_stats.js")).use { it.readBytes() }
            assertArrayEquals(File(sourceDirectory, "tools/demo_text_stats.js").readBytes(), packagedScript)
            assertEquals(setOf("manifest.json", "tools/demo_text_stats.js"), archive.entries().asSequence().map { it.name }.toSet())
        }

        assertEquals("eta.demo.kit", loaded.manifest.id)
        assertEquals("Eta Demo Kit", loaded.manifest.name)
        assertEquals(PluginRuntime.V8, loaded.manifest.runtime)
        assertFalse(loaded.manifest.defaultEnabled)
        assertEquals(1, loaded.manifest.maxCrashes)
        assertEquals(setOf(PluginCapability.AGENT_TOOLS, PluginCapability.SKILLS, PluginCapability.UI), loaded.manifest.capabilities)
        assertEquals(1, loaded.settingsSchema?.fields?.size)
        assertEquals("true", loaded.settingsSchema?.fields?.single()?.defaultValue)

        assertEquals(1, loaded.uiPages.size)
        val page = loaded.uiPages.single()
        assertEquals("eta.demo.kit.reading-card", page.id)
        assertEquals("Eta Demo Reading Card", page.title)
        assertEquals(
            "Eta extensions are installed only when you choose, activated only after explicit capability grants, and removed from active surfaces when those grants are revoked.",
            page.resolvedSections().single().optString("text"),
        )

        assertEquals(1, loaded.features.size)
        assertEquals("eta.demo.reading-card", loaded.features.single().id)
        assertTrue(loaded.features.single().response.startsWith("Reading card:"))

        assertEquals(1, loaded.skills.size)
        val skill = loaded.skills.single()
        assertEquals("eta.demo.style-guide", skill.id)
        assertEquals(
            File(root, "samples/plugins/eta-demo-kit/skills/eta-demo-style-guide.md")
                .readText(Charsets.UTF_8),
            skill.instructions,
        )

        assertEquals(1, loaded.tools.size)
        val tool = loaded.tools.single()
        assertEquals("demo_text_stats", tool.name)
        assertEquals(PluginToolRisk.READ_ONLY, tool.risk)
        assertEquals(
            File(root, "samples/plugins/eta-demo-kit/tools/demo_text_stats.js")
                .readText(Charsets.UTF_8),
            tool.script,
        )
        assertEquals("function", tool.schema.optString("type"))
        assertEquals(tool.name, tool.schema.getJSONObject("function").optString("name"))
    }

    private fun findRepositoryRoot(): File {
        var candidate = File(requireNotNull(System.getProperty("user.dir"))).canonicalFile
        repeat(8) {
            if (File(candidate, "samples/plugins/eta-demo-kit.etap").isFile) return candidate
            candidate = candidate.parentFile ?: throw AssertionError("Repository root containing the sample ETAP was not found")
        }
        throw AssertionError("Repository root containing samples/plugins/eta-demo-kit.etap was not found")
    }
}
