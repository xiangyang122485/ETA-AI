package io.github.mangi.eta.plugin

import io.github.mangi.eta.agent.model.provider.AgentModelClient
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EtapDemoPackageLifecycleTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `sample package needs explicit grants contributes skill and tool then revokes owned state`() {
        val packageDefinition = EtapPackageLoader.load(samplePackage())
        val store = MemoryPluginStateStore()
        var executorScript: String? = null
        var executorArguments: String? = null
        val host = PluginHost(
            store = store,
            grantedCapabilities = setOf(PluginCapability.AGENT_TOOLS, PluginCapability.SKILLS),
            requireExplicitCapabilityGrants = true,
            isolatedScriptExecutor = { _, _, script, arguments, _ ->
                executorScript = script
                executorArguments = arguments
                val settings = JSONObject(arguments).getJSONObject("settings")
                val uppercase = if (settings.optString("uppercase") == "true") {
                    "ETA PLUGINS ARE EXPLICIT."
                } else {
                    org.json.JSONObject.NULL
                }
                JSONObject()
                    .put("ok", true)
                    .put("characters", 25)
                    .put("words", 4)
                    .put("uppercase", uppercase)
                    .toString()
            },
        )
        val pluginId = packageDefinition.manifest.id
        host.registerInstalledPackage(packageDefinition, imported = true)
        host.startAll()

        val denied = runCatching { host.enable(pluginId, manual = true) }.exceptionOrNull()
        assertEquals("CAPABILITY_DENIED", (denied as? PluginException)?.code)
        assertTrue(EtaKernel.skillEntries(host).isEmpty())
        assertTrue(EtaKernel.agentToolsWithOwner(host).isEmpty())

        host.grantCapabilities(
            pluginId,
            setOf(PluginCapability.AGENT_TOOLS, PluginCapability.SKILLS, PluginCapability.UI),
        )
        host.enable(pluginId, manual = true)
        val skillEntry = EtaKernel.skillEntries(host).single()
        assertEquals("eta.demo.style-guide", skillEntry.id)
        val skill = requireNotNull(EtaKernel.pluginSkill(skillEntry, "sample package lifecycle", source = host))
        assertTrue(skill.bodyMarkdown.contains("Preserve the author's meaning"))

        val binding = EtaKernel.agentToolBindings(host).single()
        assertEquals("demo_text_stats", binding.contribution.name)
        val arguments = "{\"text\":\"Eta plugins are explicit.\"}"
        val result = EtaKernel.executeAgentTool(
            AgentModelClient.ToolCall(UUID.randomUUID().toString(), binding.modelName, arguments),
            binding,
            source = host,
        )
        assertNotNull(result)
        val actualArguments = JSONObject(requireNotNull(executorArguments))
        assertEquals(arguments, JSONObject().put("text", actualArguments.getString("text")).toString())
        assertEquals("true", actualArguments.getJSONObject("settings").getString("uppercase"))
        assertEquals(binding.contribution.isolatedScript, executorScript)
        assertEquals(25, JSONObject(requireNotNull(result).content).getInt("characters"))
        assertEquals("ETA PLUGINS ARE EXPLICIT.", JSONObject(requireNotNull(result).content).getString("uppercase"))

        host.disable(pluginId)
        host.saveEtapSettings(pluginId, JSONObject().put("uppercase", "false"))
        assertEquals("false", host.etapSettings(pluginId).getString("uppercase"))
        host.enable(pluginId, manual = true)
        val changedBinding = EtaKernel.agentToolBindings(host).single()
        val changedResult = EtaKernel.executeAgentTool(
            AgentModelClient.ToolCall(UUID.randomUUID().toString(), changedBinding.modelName, arguments),
            changedBinding,
            source = host,
        )
        assertEquals(org.json.JSONObject.NULL, JSONObject(requireNotNull(changedResult).content).opt("uppercase"))

        val generation = requireNotNull(host.activationGeneration(pluginId))
        var cancelledCalls = 0
        var closedResources = 0
        assertTrue(IsolatedQuickJsCalls.register(pluginId, generation, "demo-lifecycle-call") { cancelledCalls++ })
        assertNotNull(
            host.registerOwnedResource(
                pluginId,
                generation,
                setOf(PluginCapability.AGENT_TOOLS),
                AutoCloseable { closedResources++ },
            ),
        )
        val generationBeforeDisable = store.activationGeneration(pluginId)

        host.disable(pluginId)

        assertTrue(EtaKernel.skillEntries(host).isEmpty())
        assertNull(EtaKernel.pluginSkill(skillEntry, "after disable", source = host))
        assertTrue(EtaKernel.agentToolsWithOwner(host).isEmpty())
        assertEquals(1, cancelledCalls)
        assertEquals(1, closedResources)
        assertFalse(store.activationResumable(pluginId))
        assertFalse(store.isEnabled(pluginId, false))
        assertTrue(store.activationGeneration(pluginId) > generationBeforeDisable)
        assertTrue("the sample has no scheduler capability or persistent task surface", PluginCapability.SCHEDULER !in packageDefinition.manifest.capabilities)
    }

    @Test
    fun `reimporting the same package id does not inherit old capability grants`() {
        val packageDefinition = EtapPackageLoader.load(samplePackage())
        val store = MemoryPluginStateStore()
        val host = PluginHost(
            store = store,
            grantedCapabilities = setOf(PluginCapability.AGENT_TOOLS, PluginCapability.SKILLS),
            requireExplicitCapabilityGrants = true,
            isolatedScriptExecutor = { _, _, _, _, _ -> "{}" },
        )
        val pluginId = packageDefinition.manifest.id
        host.registerInstalledPackage(packageDefinition, imported = true)
        host.startAll()
        host.grantCapabilities(pluginId, setOf(PluginCapability.AGENT_TOOLS, PluginCapability.SKILLS))
        assertEquals(setOf(PluginCapability.AGENT_TOOLS, PluginCapability.SKILLS), store.grantedCapabilities(pluginId))
        store.setConfig(pluginId, "{\"old\":true}")
        store.setCrashCount(pluginId, 4)

        host.disable(pluginId)

        val restartedHost = PluginHost(
            store = store,
            grantedCapabilities = setOf(PluginCapability.AGENT_TOOLS, PluginCapability.SKILLS),
            requireExplicitCapabilityGrants = true,
            isolatedScriptExecutor = { _, _, _, _, _ -> "{}" },
        )
        restartedHost.registerInstalledPackage(packageDefinition, imported = true)
        restartedHost.startAll()

        assertTrue(store.grantedCapabilities(pluginId).isEmpty())
        assertNull(store.config(pluginId))
        assertEquals(0, store.crashCount(pluginId))
        assertFalse(store.isEnabled(pluginId, false))
        assertTrue(restartedHost.extensions(ExtensionPoints.AGENT_TOOLS).isEmpty())
    }

    @Test
    fun `sample package duplicate import and pin replacement boundaries are enforced`() {
        val bytes = samplePackage().readBytes()
        val replacementBytes = replacementArchive(bytes)
        val repository = EtapPackageRepository(temporaryFolder.newFolder("demo-etap-repository"))
        val installed = repository.install(ByteArrayInputStream(bytes))
        val pin = File(installed.file.parentFile, "${installed.file.name}.sha256")
        assertTrue(repository.verifyContent(installed.file))
        val pinBeforeDuplicate = pin.readText(Charsets.US_ASCII)

        val duplicateFailure = runCatching {
            repository.install(ByteArrayInputStream(replacementBytes))
        }.exceptionOrNull()
        assertTrue(duplicateFailure is IllegalArgumentException)
        assertTrue(duplicateFailure!!.message.orEmpty().contains("ETAP_PACKAGE_ALREADY_INSTALLED"))
        assertEquals("a replacement import cannot overwrite the installed bytes", bytes.toList(), installed.file.readBytes().toList())
        assertEquals("a replacement import cannot overwrite the old pin", pinBeforeDuplicate, pin.readText(Charsets.US_ASCII))
        assertTrue(repository.verifyContent(installed.file))

        val tamperedBytes = bytes.clone().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }
        installed.file.writeBytes(tamperedBytes)
        assertFalse(repository.verifyContent(installed.file))
        val rejected = repository.quarantine(installed.file)
        assertTrue(rejected.isFile)
        assertFalse(pin.exists())
        assertTrue(rejected.readBytes().contentEquals(tamperedBytes))

        val reinstalled = repository.install(ByteArrayInputStream(replacementBytes))
        assertEquals(installed.file.absolutePath, reinstalled.file.absolutePath)
        assertEquals("2.0.0", reinstalled.packageDefinition.manifest.version)
        assertTrue(repository.verifyContent(reinstalled.file))
        assertEquals(replacementBytes.toList(), reinstalled.file.readBytes().toList())
    }

    private fun replacementArchive(bytes: ByteArray): ByteArray = ByteArrayOutputStream().also { output ->
        ZipInputStream(ByteArrayInputStream(bytes)).use { input ->
            ZipOutputStream(output).use { zip ->
                while (true) {
                    val entry = input.nextEntry ?: break
                    val content = input.readBytes()
                    val replacement = if (entry.name == "manifest.json") {
                        val packageJson = JSONObject(content.toString(Charsets.UTF_8))
                        packageJson.getJSONObject("manifest").put("version", "2.0.0")
                        packageJson.toString().toByteArray(Charsets.UTF_8)
                    } else {
                        content
                    }
                    zip.putNextEntry(ZipEntry(entry.name))
                    zip.write(replacement)
                    zip.closeEntry()
                    input.closeEntry()
                }
            }
        }
    }.toByteArray()

    private fun samplePackage(): File {
        var candidate = File(System.getProperty("user.dir")).canonicalFile
        repeat(8) {
            val packageFile = File(candidate, "samples/plugins/eta-demo-kit.etap")
            if (packageFile.isFile) return packageFile
            candidate = candidate.parentFile
                ?: throw AssertionError("Repository root containing samples/plugins/eta-demo-kit.etap was not found")
        }
        throw AssertionError("Repository root containing samples/plugins/eta-demo-kit.etap was not found")
    }
}
