package io.github.mangi.eta.ui.screens.plugins

import io.github.mangi.eta.plugin.EtapRegistryCandidate
import io.github.mangi.eta.plugin.EtapRegistrySource
import io.github.mangi.eta.plugin.PluginHost
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EtapRegistryUpdateEntryTest {
    private fun archive(version: String = "1.2.3"): ByteArray = ByteArrayOutputStream().also { output ->
        ZipOutputStream(output).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(
                """{"manifest":{"id":"demo.plugin","name":"Demo","version":"$version","runtime":"JS","defaultEnabled":false,"capabilities":["context"]},"context":{"version":1,"sources":[{"sourceId":"about","title":"About","text":"demo"}]}}"""
                    .toByteArray(),
            )
            zip.closeEntry()
        }
    }.toByteArray()

    private fun candidate(bytes: ByteArray, version: String = "1.2.3") = EtapRegistryCandidate(
        pluginId = "demo.plugin",
        name = "Demo",
        version = version,
        archiveDigest = sha256(bytes),
        source = EtapRegistrySource("local", "content://catalog/demo.etap", "test"),
    )

    @Test
    fun registryInstallConflictRejectsSameIdWithoutOfferingReplacement() {
        val candidate = candidate(archive())

        assertEquals("ETAP_PACKAGE_ALREADY_INSTALLED:demo.plugin", registryInstalledConflict(candidate, listOf("demo.plugin")))
        assertEquals(null, registryInstalledConflict(candidate, listOf("another.plugin")))
    }

    @Test
    fun registryUpdateTargetsOnlyTheDefaultOwner() {
        val candidate = candidate(archive(version = "2.0.0"), version = "2.0.0")
        val defaultOwner = PluginHost.PluginStatus(
            id = "demo.plugin",
            state = PluginHost.PluginState.DISABLED,
            crashCount = 0,
            external = true,
            ownerId = "demo.plugin",
            implementationId = "demo.plugin",
        )
        val customOwner = defaultOwner.copy(id = "custom.owner", ownerId = "custom.owner")
        assertEquals("demo.plugin", registryUpdateOwner(candidate, listOf(customOwner, defaultOwner)))
        assertEquals(null, registryUpdateOwner(candidate, listOf(customOwner)))
    }

    @Test
    fun matchingCandidatePassesBothGatesBeforeInstallCallback() {
        val bytes = archive()
        val request = createEtapRegistryImportRequest(candidate(bytes), bytes)
        assertEquals("demo.plugin", request.manifest.id)
        assertEquals("1.2.3", request.manifest.version)
        assertEquals(io.github.mangi.eta.plugin.PluginRuntime.JS, request.manifest.runtime)
        assertEquals(setOf("context"), request.manifest.capabilities)
        var installed: ByteArray? = null

        installEtapRegistryCandidate(bytes, candidate(bytes)) {
            installed = it
            Unit
        }

        assertTrue(installed!!.contentEquals(bytes))
    }

    @Test
    fun digestMismatchDoesNotLoadManifestOrInstall() {
        val bytes = archive()
        var calls = 0

        assertTrue(runCatching {
            installEtapRegistryCandidate(bytes, candidate(bytes).copy(archiveDigest = "0".repeat(64))) {
                calls++
                Unit
            }
        }.isFailure)
        assertTrue(calls == 0)
    }

    @Test
    fun manifestMismatchDoesNotInstall() {
        val bytes = archive(version = "9.9.9")
        var calls = 0

        assertTrue(runCatching {
            installEtapRegistryCandidate(bytes, candidate(bytes)) {
                calls++
                Unit
            }
        }.isFailure)
        assertTrue(calls == 0)
    }

    @Test
    fun staleConfirmationRequestIsRejected() {
        val bytes = archive()
        val request = createEtapRegistryImportRequest(candidate(bytes), bytes)
        val other = createEtapRegistryImportRequest(candidate(bytes), bytes)
        var calls = 0

        assertTrue(runCatching {
            confirmEtapRegistryImport(request, other) {
                calls++
                Unit
            }
        }.isFailure)
        assertTrue(calls == 0)
    }

    private fun sha256(bytes: ByteArray): String = java.security.MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
