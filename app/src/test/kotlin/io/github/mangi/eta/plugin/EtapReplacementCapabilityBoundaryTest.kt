package io.github.mangi.eta.plugin

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EtapReplacementCapabilityBoundaryTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private fun archive(script: String): ByteArray {
        val manifest = """{"manifest":{"id":"replacement.boundary","name":"Replacement","version":"1.0.0","runtime":"JS","defaultEnabled":false,"capabilities":["${PluginCapability.AGENT_TOOLS}"]},"tools":[{"name":"echo","schema":{"type":"function","function":{"name":"echo","description":"echo","parameters":{"type":"object","properties":{}}}},"script":"tools/echo.js","risk":"READ_ONLY"}]}"""
        return ByteArrayOutputStream().also { bytes ->
            ZipOutputStream(bytes).use { zip ->
                zip.putNextEntry(ZipEntry("manifest.json"))
                zip.write(manifest.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("tools/echo.js"))
                zip.write(script.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }.toByteArray()
    }

    private fun createHost(store: MemoryPluginStateStore) = PluginHost(
        store = store,
        grantedCapabilities = setOf(PluginCapability.AGENT_TOOLS),
        requireExplicitCapabilityGrants = true,
        isolatedScriptExecutor = { _, _, _, _, _ -> "{}" },
    )

    private fun pinFor(packageFile: File): File = File(packageFile.parentFile, "${packageFile.name}.sha256")

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { byte ->
            "%02x".format(byte.toInt() and 0xff)
        }

    @Test
    fun `successful replacement clears previous grants and config`() {
        val directory = temporaryFolder.newFolder("replace-success")
        val repository = EtapPackageRepository(directory)
        val store = MemoryPluginStateStore()
        val host = createHost(store)
        val oldBytes = archive("JSON.stringify({version: 1})")
        val oldPackage = repository.install(ByteArrayInputStream(oldBytes)).packageDefinition
        val id = oldPackage.manifest.id
        host.registerInstalledPackage(oldPackage, imported = true)
        host.grantCapabilities(id, setOf(PluginCapability.AGENT_TOOLS))
        store.setConfig(id, "{\"privateSetting\":true}")

        repository.replace(
            ByteArrayInputStream(archive("JSON.stringify({version: 2})")),
            onBegin = host::beginExternalReplacement,
            onPublished = host::replaceExternalPackage,
            onRollback = host::replaceExternalPackage,
            onComplete = host::completeExternalReplacement,
            onUncertain = host::markExternalReplacementUncertain,
        )

        assertTrue(host.explicitlyGrantedCapabilities(id).isEmpty())
        assertEquals(null, store.config(id))
        assertFalse(host.isEnabled(id))
        assertTrue(repository.verifyContent(File(directory, "$id.etap")))
    }

    @Test
    fun `rollback restores old bytes and pin without restoring previous grants`() {
        val directory = temporaryFolder.newFolder("replace-rollback")
        val repository = EtapPackageRepository(directory)
        val store = MemoryPluginStateStore()
        val host = createHost(store)
        val oldBytes = archive("JSON.stringify({version: 1})")
        val oldPackage = repository.install(ByteArrayInputStream(oldBytes)).packageDefinition
        val id = oldPackage.manifest.id
        host.registerInstalledPackage(oldPackage, imported = true)
        host.grantCapabilities(id, setOf(PluginCapability.AGENT_TOOLS))
        store.setConfig(id, "{\"privateSetting\":true}")
        val packageFile = File(directory, "$id.etap")
        val pinFile = pinFor(packageFile)
        val oldPin = pinFile.readText(Charsets.US_ASCII)
        val publicationFailure = IllegalStateException("injected publication failure")

        val thrown = runCatching {
            repository.replace(
                ByteArrayInputStream(archive("JSON.stringify({version: 2})")),
                onBegin = host::beginExternalReplacement,
                onPublished = {
                    host.replaceExternalPackage(it)
                    throw publicationFailure
                },
                onRollback = host::replaceExternalPackage,
                onComplete = host::completeExternalReplacement,
                onUncertain = host::markExternalReplacementUncertain,
            )
        }.exceptionOrNull()

        assertEquals(publicationFailure, thrown)
        assertTrue(packageFile.readBytes().contentEquals(oldBytes))
        assertEquals(oldPin, pinFile.readText(Charsets.US_ASCII))
        assertEquals(sha256(oldBytes), oldPin)
        assertTrue(repository.verifyContent(packageFile))
        assertTrue(host.explicitlyGrantedCapabilities(id).isEmpty())
        assertEquals(null, store.config(id))
        assertFalse(host.isEnabled(id))
    }

    @Test
    fun `uncertain replacement rejects enable grant and registration`() {
        val directory = temporaryFolder.newFolder("replace-uncertain")
        val repository = EtapPackageRepository(directory)
        val store = MemoryPluginStateStore()
        val host = createHost(store)
        val oldBytes = archive("JSON.stringify({version: 1})")
        val oldPackage = repository.install(ByteArrayInputStream(oldBytes)).packageDefinition
        val id = oldPackage.manifest.id
        host.registerInstalledPackage(oldPackage, imported = true)
        host.grantCapabilities(id, setOf(PluginCapability.AGENT_TOOLS))
        store.setConfig(id, "{\"privateSetting\":true}")
        val expectedFailure = IllegalStateException("injected publication failure")

        val thrown = runCatching {
            repository.replace(
                ByteArrayInputStream(archive("JSON.stringify({version: 2})")),
                onBegin = host::beginExternalReplacement,
                onPublished = {
                    host.replaceExternalPackage(it)
                    throw expectedFailure
                },
                onRollback = { error("injected rollback failure") },
                onComplete = host::completeExternalReplacement,
                onUncertain = host::markExternalReplacementUncertain,
            )
        }.exceptionOrNull()

        assertEquals(expectedFailure, thrown)
        assertTrue(File(directory, "$id.replace-in-progress").isFile)
        assertTrue(File(directory, "$id.etap").readBytes().contentEquals(oldBytes))
        assertTrue(host.explicitlyGrantedCapabilities(id).isEmpty())
        assertEquals(null, store.config(id))
        assertEquals("ETAP_REPLACEMENT_RECOVERY_REQUIRED", runCatching {
            host.enable(id, manual = true)
        }.exceptionOrNull()?.let { (it as PluginException).code })
        assertEquals("ETAP_REPLACEMENT_RECOVERY_REQUIRED", runCatching {
            host.grantCapabilities(id, setOf(PluginCapability.AGENT_TOOLS))
        }.exceptionOrNull()?.let { (it as PluginException).code })
        assertEquals("ETAP_REPLACEMENT_RECOVERY_REQUIRED", runCatching {
            host.registerInstalledPackage(EtapPackageLoader.load(File(directory, "$id.etap")))
        }.exceptionOrNull()?.let { (it as PluginException).code })
        assertTrue(host.status().none { it.id == id })
    }
}
