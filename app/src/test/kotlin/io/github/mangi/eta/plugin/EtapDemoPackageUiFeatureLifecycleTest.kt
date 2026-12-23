package io.github.mangi.eta.plugin

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EtapDemoPackageUiFeatureLifecycleTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `real demo package page button dispatch follows ui grant lifecycle`() {
        val loaded = EtapPackageLoader.load(samplePackageWithFeatureButton())
        val pluginId = loaded.manifest.id
        val featureId = "eta.demo.reading-card"
        val expectedResponse = loaded.features.single { it.id == featureId }.response
        val host = PluginHost(
            store = MemoryPluginStateStore(),
            grantedCapabilities = setOf(PluginCapability.AGENT_TOOLS, PluginCapability.SKILLS, PluginCapability.UI),
            requireExplicitCapabilityGrants = true,
            isolatedScriptExecutor = { _, _, _, _, _ -> "{}" },
        )

        host.registerInstalledPackage(loaded, imported = true)
        host.grantCapabilities(pluginId, setOf(PluginCapability.AGENT_TOOLS, PluginCapability.SKILLS))

        val denied = runCatching { host.enable(pluginId, manual = true) }.exceptionOrNull()
        assertEquals("CAPABILITY_DENIED", (denied as? PluginException)?.code)
        assertTrue(EtaKernel.uiPages(host).isEmpty())
        assertTrue(EtaKernel.features(host).isEmpty())
        assertNull(EtaKernel.runFeature(featureId, host))

        host.grantCapabilities(pluginId, setOf(PluginCapability.UI))
        host.enable(pluginId, manual = true)

        val page = EtaKernel.uiPages(host).single { it.id == "eta.demo.kit.reading-card" }
        val renderedSections = page.resolvedSections()
        assertEquals(2, renderedSections.size)
        assertEquals("text", renderedSections[0].getString("kind"))
        val button = renderedSections.single { it.getString("kind") == "button" }
        assertEquals("Show reading card", button.getString("label"))
        assertEquals(featureId, button.getString("feature"))
        assertEquals(listOf(featureId), EtaKernel.features(host).map { it.id })
        assertEquals(expectedResponse, EtaKernel.runFeature(button.getString("feature"), host)?.message)

        host.disable(pluginId)
        assertTrue(EtaKernel.uiPages(host).isEmpty())
        assertTrue(EtaKernel.features(host).isEmpty())
        assertNull(EtaKernel.runFeature(featureId, host))

        host.grantCapabilities(pluginId, setOf(PluginCapability.UI))
        host.enable(pluginId, manual = true)
        assertEquals(featureId, EtaKernel.features(host).single().id)
        host.revokeCapabilities(pluginId, setOf(PluginCapability.UI))

        assertFalse(host.isEnabled(pluginId))
        assertTrue(EtaKernel.uiPages(host).isEmpty())
        assertTrue(EtaKernel.features(host).isEmpty())
        assertNull(EtaKernel.runFeature(featureId, host))
    }

    private fun samplePackageWithFeatureButton(): File {
        val source = samplePackage().readBytes()
        val output = ByteArrayOutputStream()
        ZipInputStream(ByteArrayInputStream(source)).use { input ->
            ZipOutputStream(output).use { zip ->
                while (true) {
                    val entry = input.nextEntry ?: break
                    val payload = input.readBytes()
                    zip.putNextEntry(ZipEntry(entry.name))
                    if (entry.name == "manifest.json") {
                        val manifest = JSONObject(payload.toString(Charsets.UTF_8))
                        val page = manifest.getJSONArray("uiPages").getJSONObject(0)
                        page.getJSONObject("spec").getJSONArray("sections").put(
                            JSONObject()
                                .put("kind", "button")
                                .put("key", "eta.demo.kit.reading-card.show")
                                .put("label", "Show reading card")
                                .put("feature", "eta.demo.reading-card"),
                        )
                        zip.write(manifest.toString().toByteArray(Charsets.UTF_8))
                    } else {
                        zip.write(payload)
                    }
                    zip.closeEntry()
                    input.closeEntry()
                }
            }
        }
        return temporaryFolder.newFile("eta-demo-kit-ui-feature.etap").apply { writeBytes(output.toByteArray()) }
    }

    private fun samplePackage(): File {
        var candidate = File(requireNotNull(System.getProperty("user.dir"))).canonicalFile
        repeat(8) {
            val packageFile = File(candidate, "samples/plugins/eta-demo-kit.etap")
            if (packageFile.isFile) return packageFile
            candidate = candidate.parentFile
                ?: throw AssertionError("Repository root containing samples/plugins/eta-demo-kit.etap was not found")
        }
        throw AssertionError("Repository root containing samples/plugins/eta-demo-kit.etap was not found")
    }
}
