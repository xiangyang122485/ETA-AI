package io.github.mangi.eta.plugin

import java.io.File
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EtapToolCapabilityDeclarationTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `external tool capability requirements require explicit grants`() {
        val archive = packageArchive(
            requiredCapabilities = listOf(PluginCapability.TERMINAL, PluginCapability.FILES),
        )
        val loaded = EtapPackageLoader.load(archive)
        val host = PluginHost(
            store = MemoryPluginStateStore(),
            grantedCapabilities = setOf(PluginCapability.AGENT_TOOLS) + PluginCapability.agentToolRequirements,
            requireExplicitCapabilityGrants = true,
            isolatedScriptExecutor = { _, _, _, _, _ -> "{}" },
        )
        host.registerInstalledPackage(loaded)
        host.grantCapabilities("sample.tools", setOf(PluginCapability.AGENT_TOOLS))
        val denied = assertThrows(PluginException::class.java) {
            host.enable("sample.tools", manual = true)
        }
        assertEquals("CAPABILITY_DENIED", denied.code)
        assertEquals(true, host.canGrantCapability("sample.tools", PluginCapability.TERMINAL))
        host.grantCapabilities(
            "sample.tools",
            setOf(PluginCapability.AGENT_TOOLS, PluginCapability.TERMINAL, PluginCapability.FILES),
        )
        host.enable("sample.tools", manual = true)

        val contribution = host.activeExtensions(ExtensionPoints.AGENT_TOOLS).single()
        assertEquals(setOf(PluginCapability.TERMINAL, PluginCapability.FILES), contribution.requiredCapabilities)
        val binding = EtaKernel.agentToolBindings(host).single()
        assertEquals(1, EtaKernel.agentToolSchemas(host).length())
        assertEquals(
            "{}",
            EtaKernel.executeAgentTool(
                io.github.mangi.eta.agent.model.provider.AgentModelClient.ToolCall("call-1", binding.modelName, "{}"),
                binding,
                source = host,
            )?.content,
        )
        host.revokeCapabilities("sample.tools", setOf(PluginCapability.TERMINAL))
        assertEquals(0, EtaKernel.agentToolSchemas(host).length())
        assertEquals(
            null,
            EtaKernel.executeAgentTool(
                io.github.mangi.eta.agent.model.provider.AgentModelClient.ToolCall("call-2", binding.modelName, "{}"),
                binding,
                source = host,
            ),
        )
        assertEquals(
            setOf(PluginCapability.AGENT_TOOLS, PluginCapability.FILES),
            host.explicitlyGrantedCapabilities("sample.tools"),
        )
    }

    @Test
    fun `external tool capability requirements reject unknown and duplicate values`() {
        val unknown = assertThrows(IllegalArgumentException::class.java) {
            EtapPackageLoader.load(
                packageArchive(
                    requiredCapabilities = listOf("shell_escape"),
                    manifestCapabilities = listOf(PluginCapability.AGENT_TOOLS, "shell_escape"),
                ),
            )
        }
        assertEquals(true, unknown.message.orEmpty().contains("unknown capabilities"))

        val duplicate = assertThrows(IllegalArgumentException::class.java) {
            EtapPackageLoader.load(
                packageArchive(
                    requiredCapabilities = listOf(PluginCapability.DEVICE, PluginCapability.DEVICE),
                    requiredCapabilityValues = listOf(PluginCapability.DEVICE, PluginCapability.DEVICE),
                    manifestCapabilities = listOf(PluginCapability.AGENT_TOOLS, PluginCapability.DEVICE),
                ),
            )
        }
        assertEquals("ETAP_TOOL_CAPABILITY_INVALID", duplicate.message)
    }

    @Test
    fun `external tool capability requirements reject non string values`() {
        val failure = assertThrows(IllegalStateException::class.java) {
            EtapPackageLoader.load(packageArchive(requiredCapabilityValues = listOf(PluginCapability.TERMINAL, 1)))
        }
        assertEquals("ETAP_TOOL_CAPABILITY_INVALID", failure.message)
    }

    private fun packageArchive(
        requiredCapabilities: List<String> = emptyList(),
        requiredCapabilityValues: List<Any> = requiredCapabilities,
        manifestCapabilities: List<String> = listOf(PluginCapability.AGENT_TOOLS) + requiredCapabilities,
    ): File {
        val manifest = JSONObject()
            .put("id", "sample.tools")
            .put("name", "Sample tools")
            .put("version", "1.0.0")
            .put("runtime", "JS")
            .put("capabilities", JSONArray(manifestCapabilities))
        val tool = JSONObject()
            .put("name", "inspect")
            .put("script", "tools/inspect.js")
            .put("schema", JSONObject()
                .put("type", "function")
                .put("function", JSONObject()
                    .put("name", "inspect")
                    .put("parameters", JSONObject().put("type", "object"))))
            .put("requiredCapabilities", JSONArray(requiredCapabilityValues))
        val payload = JSONObject()
            .put("manifest", manifest)
            .put("tools", JSONArray().put(tool))
        return temporaryFolder.newFile("sample-${UUID.randomUUID()}.etap").also { archive ->
            ZipOutputStream(archive.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("manifest.json"))
                zip.write(payload.toString().toByteArray(Charsets.UTF_8))
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("tools/inspect.js"))
                zip.write("return JSON.stringify({ ok: true });".toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }
    }
}
