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

class EtapReplacementTransactionTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private fun archive(script: String, version: String = "1.0.0"): ByteArray {
        val manifest = """{"manifest":{"id":"replacement.test","name":"Replacement","version":"$version","runtime":"V8","defaultEnabled":false,"capabilities":["${PluginCapability.AGENT_TOOLS}"]},"tools":[{"name":"echo","schema":{"type":"function","function":{"name":"echo","description":"echo","parameters":{"type":"object","properties":{}}}},"script":"tools/echo.js","risk":"READ_ONLY"}]}"""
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
    fun `published callback failure restores old archive and pin but keeps plugin state revoked across restart`() {
        val directory = temporaryFolder.newFolder("replacement-rollback")
        val repository = EtapPackageRepository(directory)
        val store = MemoryPluginStateStore()
        val host = createHost(store)
        val oldBytes = archive("JSON.stringify({version: 1})")
        val oldPackage = repository.install(ByteArrayInputStream(oldBytes)).packageDefinition
        host.registerInstalledPackage(oldPackage, imported = true)
        host.grantCapabilities(oldPackage.manifest.id, setOf(PluginCapability.AGENT_TOOLS))
        store.setConfig(oldPackage.manifest.id, "{\"privateSetting\":true}")
        host.enable(oldPackage.manifest.id, manual = true)
        val packageFile = File(directory, "replacement.test.etap")
        val pinFile = pinFor(packageFile)
        val oldPin = pinFile.readText(Charsets.US_ASCII)
        val failure = IllegalStateException("injected publication failure")

        val thrown = runCatching {
            repository.replace(
                ByteArrayInputStream(archive("JSON.stringify({version: 2})")),
                onBegin = host::beginExternalReplacement,
                onPublished = {
                    host.replaceExternalPackage(it)
                    throw failure
                },
                onRollback = host::replaceExternalPackage,
                onComplete = host::completeExternalReplacement,
                onUncertain = host::markExternalReplacementUncertain,
            )
        }.exceptionOrNull()

        assertEquals(failure, thrown)
        assertTrue(packageFile.readBytes().contentEquals(oldBytes))
        assertEquals(oldPin, pinFile.readText(Charsets.US_ASCII))
        assertEquals(sha256(oldBytes), oldPin)
        assertTrue(repository.verifyContent(packageFile))
        assertFalse(File(directory, "replacement.test.replace-in-progress").exists())
        assertFalse(host.isEnabled(oldPackage.manifest.id))
        assertTrue(host.explicitlyGrantedCapabilities(oldPackage.manifest.id).isEmpty())
        assertEquals(null, store.config(oldPackage.manifest.id))
        assertTrue(host.status().single().state == PluginHost.PluginState.DISABLED)

        val restartedHost = createHost(store)
        restartedHost.registerInstalledPackage(EtapPackageLoader.load(packageFile), imported = false)
        restartedHost.startAll()

        assertFalse(restartedHost.isEnabled(oldPackage.manifest.id))
        assertTrue(restartedHost.explicitlyGrantedCapabilities(oldPackage.manifest.id).isEmpty())
        assertEquals(null, store.config(oldPackage.manifest.id))
    }

    @Test
    fun `failed owner replacement restores only that owner's archive and leaves its sibling intact`() {
        val directory = temporaryFolder.newFolder("owner-replacement-failure")
        val repository = EtapPackageRepository(directory)
        val store = MemoryPluginStateStore()
        val host = createHost(store)
        val targetOwner = "replacement.test.target"
        val siblingOwner = "replacement.test.sibling"
        val oldBytes = archive("JSON.stringify({version: 1})")
        val siblingBytes = archive("JSON.stringify({version: 1})")
        val target = repository.install(ByteArrayInputStream(oldBytes), ownerId = targetOwner)
        val sibling = repository.install(ByteArrayInputStream(siblingBytes), ownerId = siblingOwner)
        host.registerInstalledPackage(target.packageDefinition, ownerId = targetOwner)
        host.registerInstalledPackage(sibling.packageDefinition, ownerId = siblingOwner)
        host.grantCapabilities(targetOwner, setOf(PluginCapability.AGENT_TOOLS))
        host.enable(targetOwner, manual = true)
        val failure = IllegalStateException("injected owner publication failure")

        val thrown = runCatching {
            repository.replace(
                ByteArrayInputStream(archive("JSON.stringify({version: 2})", "2.0.0")),
                onBegin = host::beginExternalReplacement,
                onPublished = { definition ->
                    host.replaceExternalPackage(targetOwner, definition)
                    throw failure
                },
                onRollback = { definition -> host.replaceExternalPackage(targetOwner, definition) },
                onComplete = host::completeExternalReplacement,
                onUncertain = host::markExternalReplacementUncertain,
                ownerId = targetOwner,
            )
        }.exceptionOrNull()

        assertEquals(failure, thrown)
        assertTrue(target.file.readBytes().contentEquals(oldBytes))
        assertTrue(sibling.file.readBytes().contentEquals(siblingBytes))
        assertTrue(repository.verifyContent(target.file))
        assertTrue(repository.verifyContent(sibling.file))
        assertFalse(File(directory, "$targetOwner.replace-in-progress").exists())
        assertTrue(host.status().any { it.ownerId == targetOwner && it.state == PluginHost.PluginState.DISABLED })
        assertTrue(host.status().any { it.ownerId == siblingOwner })
        assertTrue(host.explicitlyGrantedCapabilities(targetOwner).isEmpty())
    }

    @Test
    fun `rollback validates retained digest replaces through host and invalidates prior generation`() {
        val directory = temporaryFolder.newFolder("rollback-history")
        val repository = EtapPackageRepository(directory)
        val store = MemoryPluginStateStore()
        val host = createHost(store)
        val original = archive("JSON.stringify({version: 1})")
        val originalPackage = repository.install(ByteArrayInputStream(original)).packageDefinition
        host.registerInstalledPackage(originalPackage, imported = true)
        host.grantCapabilities(originalPackage.manifest.id, setOf(PluginCapability.AGENT_TOOLS))
        host.enable(originalPackage.manifest.id, manual = true)
        val oldBinding = EtaKernel.agentToolBindings(host).single()

        fun replace(bytes: ByteArray) = repository.replace(
            ByteArrayInputStream(bytes), host::beginExternalReplacement,
            host::replaceExternalPackage, host::replaceExternalPackage,
            host::completeExternalReplacement, host::markExternalReplacementUncertain,
        )
        val replacement = archive("JSON.stringify({version: 2})", "2.0.0")
        replace(replacement)
        val selected = requireNotNull(repository.rollbackHistoryStatus(originalPackage.manifest.id).retained)
        assertEquals("1.0.0", selected.version)
        assertEquals(sha256(original), selected.digest)

        val rolledBack = repository.rollback(
            selected, host::beginExternalReplacement, host::replaceExternalPackage,
            host::replaceExternalPackage, host::completeExternalReplacement,
            host::markExternalReplacementUncertain,
        )

        val installed = File(directory, "replacement.test.etap")
        assertEquals(installed, rolledBack.file)
        assertTrue(installed.readBytes().contentEquals(original))
        assertTrue(repository.verifyContent(installed))
        assertEquals("1.0.0", EtapPackageLoader.load(installed).manifest.version)
        val nextSelection = requireNotNull(repository.rollbackHistoryStatus(originalPackage.manifest.id).retained)
        assertEquals("2.0.0", nextSelection.version)
        assertEquals(sha256(original), nextSelection.installedDigest)
        assertFalse(File(directory, "replacement.test.rollback-pending").exists())
        assertEquals(nextSelection, repository.rollbackHistoryStatus(originalPackage.manifest.id).retained)
        assertFalse(EtaKernel.isCurrentAgentToolBinding(oldBinding, host))
        assertTrue(host.explicitlyGrantedCapabilities(originalPackage.manifest.id).isEmpty())
        assertFalse(host.isEnabled(originalPackage.manifest.id))
    }

    @Test
    fun `committed marker recovery keeps new pinned archive and rejects state before startup registration`() {
        val directory = temporaryFolder.newFolder("replacement-committed-recovery")
        var failMarkerDelete = false
        val repository = EtapPackageRepository(directory, deleteFile = { file ->
            if (failMarkerDelete && file.name.endsWith(".replace-in-progress")) false else file.delete()
        })
        val store = MemoryPluginStateStore()
        val host = createHost(store)
        val oldPackage = repository.install(ByteArrayInputStream(archive("JSON.stringify({version: 1})"))).packageDefinition
        host.registerInstalledPackage(oldPackage, imported = true)
        host.grantCapabilities(oldPackage.manifest.id, setOf(PluginCapability.AGENT_TOOLS))
        store.setConfig(oldPackage.manifest.id, "{\"privateSetting\":true}")
        host.enable(oldPackage.manifest.id, manual = true)
        val newBytes = archive("JSON.stringify({version: 2})")
        failMarkerDelete = true

        val failure = runCatching {
            repository.replace(
                ByteArrayInputStream(newBytes),
                onBegin = host::beginExternalReplacement,
                onPublished = host::replaceExternalPackage,
                onRollback = host::replaceExternalPackage,
                onComplete = host::completeExternalReplacement,
                onUncertain = host::markExternalReplacementUncertain,
            )
        }.exceptionOrNull()

        assertEquals("ETAP_REPLACEMENT_MARKER_CLEANUP_FAILED", failure?.message)
        val packageFile = File(directory, "replacement.test.etap")
        val marker = File(directory, "replacement.test.replace-in-progress")
        assertTrue(marker.isFile)
        assertTrue(packageFile.readBytes().contentEquals(newBytes))
        assertEquals(sha256(newBytes), pinFor(packageFile).readText(Charsets.US_ASCII))

        val restartedStore = store
        val restartedHost = createHost(restartedStore)
        val recoveryRepository = EtapPackageRepository(directory)
        val interrupted = recoveryRepository.recoverInterruptedReplacements(restartedHost::rejectInterruptedReplacement)

        assertEquals(setOf(oldPackage.manifest.id), interrupted)
        assertFalse(marker.exists())
        assertTrue(packageFile.readBytes().contentEquals(newBytes))
        assertTrue(recoveryRepository.verifyContent(packageFile))
        assertTrue(restartedHost.explicitlyGrantedCapabilities(oldPackage.manifest.id).isEmpty())
        assertEquals(null, restartedStore.config(oldPackage.manifest.id))
        assertFalse(restartedHost.isEnabled(oldPackage.manifest.id))
        assertFalse(restartedHost.status().any { it.id == oldPackage.manifest.id })
    }
}
