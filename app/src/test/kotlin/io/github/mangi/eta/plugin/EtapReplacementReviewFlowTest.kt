package io.github.mangi.eta.plugin

import android.content.Context
import android.content.ContextWrapper
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.rules.TemporaryFolder
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class EtapReplacementReviewFlowTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `preflight cancellation stale binding and confirmed replacement preserve exact candidate boundary`() {
        EtaKernel.shutdown()
        val filesRoot = temporaryFolder.newFolder("replacement-review-files")
        val app = RuntimeEnvironment.getApplication()
        val preferencesPrefix = "replacement-review-${UUID.randomUUID()}"
        val context = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = filesRoot
            override fun getSharedPreferences(name: String, mode: Int) =
                app.getSharedPreferences("$preferencesPrefix-$name", mode)
        }
        val installedBytes = archive("1.0.0", "JSON.stringify({version: 1})")
        val candidateBytes = archive("2.0.0", "JSON.stringify({version: 2})")

        try {
            assertTrue(EtaKernel.install(context) != null)
            val implementationId = EtaKernel.installEtapPackage(installedBytes.inputStream()).id
            val ownerId = "replacement.review.owner"
            EtaKernel.installEtapPackage(installedBytes.inputStream(), ownerId = ownerId)
            val host = requireNotNull(EtaKernel.pluginHost())
            host.grantCapabilities(ownerId, setOf(PluginCapability.AGENT_TOOLS))
            host.enable(ownerId, manual = true)
            val packageFile = File(filesRoot, "plugins/etap/$ownerId.etap")
            val otherOwnerFile = File(filesRoot, "plugins/etap/$implementationId.etap")
            val repository = EtapPackageRepository(packageFile.parentFile)
            val initialBinding = requireNotNull(host.runtimeBinding(ownerId))

            val staleReview = EtaKernel.preflightEtapReplacement(ownerId, candidateBytes)
            assertEquals("1.0.0", staleReview.preflight.oldVersion)
            assertEquals("2.0.0", staleReview.preflight.candidateVersion)
            assertTrue(staleReview.preflight.candidateArchiveSha256.isNotBlank())
            assertTrue(staleReview.preflight.installedArchiveSha256.isNotBlank())
            assertEquals(initialBinding, staleReview.oldRuntime)

            host.disable(ownerId)
            host.enable(ownerId, manual = true)
            val staleFailure = assertThrows(PluginException::class.java) {
                EtaKernel.replaceEtapPackage(staleReview, explicitlyConfirmed = true)
            }
            assertEquals("ETAP_UPDATE_RUNTIME_BINDING_STALE", staleFailure.code)
            assertTrue(packageFile.readBytes().contentEquals(installedBytes))
            assertTrue(repository.verifyContent(packageFile))

            val review = EtaKernel.preflightEtapReplacement(ownerId, candidateBytes)
            val unconfirmedFailure = assertThrows(PluginException::class.java) {
                EtaKernel.replaceEtapPackage(review, explicitlyConfirmed = false)
            }
            assertEquals("ETAP_UPDATE_CONFIRMATION_REQUIRED", unconfirmedFailure.code)
            assertTrue(packageFile.readBytes().contentEquals(installedBytes))
            assertTrue(host.isEnabled(ownerId))

            val replaced = EtaKernel.replaceEtapPackage(review, explicitlyConfirmed = true)
            assertEquals(implementationId, replaced.id)
            assertEquals("2.0.0", replaced.version)
            assertTrue(packageFile.readBytes().contentEquals(candidateBytes))
            assertTrue(repository.verifyContent(packageFile))
            assertTrue(otherOwnerFile.readBytes().contentEquals(installedBytes))
            assertTrue(repository.verifyContent(otherOwnerFile))
            assertFalse(host.isEnabled(ownerId))
            assertTrue(host.explicitlyGrantedCapabilities(ownerId).isEmpty())
            assertEquals(ownerId, repository.rollbackHistoryStatus(ownerId).retained?.ownerId)
            assertEquals(null, repository.rollbackHistoryStatus(implementationId).retained)

            val replayFailure = assertThrows(PluginException::class.java) {
                EtaKernel.replaceEtapPackage(review, explicitlyConfirmed = true)
            }
            assertEquals("ETAP_UPDATE_RUNTIME_BINDING_STALE", replayFailure.code)
            assertTrue(packageFile.readBytes().contentEquals(candidateBytes))
        } finally {
            EtaKernel.shutdown()
        }
    }

    @Test
    fun `replacement authorization rejects owner and candidate runtime identity mismatch`() {
        EtaKernel.shutdown()
        val filesRoot = temporaryFolder.newFolder("replacement-identity-files")
        val app = RuntimeEnvironment.getApplication()
        val preferencesPrefix = "replacement-identity-${UUID.randomUUID()}"
        val context = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = filesRoot
            override fun getSharedPreferences(name: String, mode: Int) =
                app.getSharedPreferences("$preferencesPrefix-$name", mode)
        }
        val installedBytes = archive("1.0.0", "JSON.stringify({version: 1})")
        val candidateBytes = archive("2.0.0", "JSON.stringify({version: 2})")

        try {
            assertTrue(EtaKernel.install(context) != null)
            val implementationId = EtaKernel.installEtapPackage(installedBytes.inputStream()).id
            val ownerId = "replacement.identity.owner"
            EtaKernel.installEtapPackage(installedBytes.inputStream(), ownerId = ownerId)
            val review = EtaKernel.preflightEtapReplacement(ownerId, candidateBytes)
            val installedFile = File(filesRoot, "plugins/etap/$ownerId.etap")
            val repository = EtapPackageRepository(requireNotNull(installedFile.parentFile).canonicalFile)

            val wrongOwner = runCatching {
                EtaKernel.replaceEtapPackage(
                    review.openArchive(),
                    review.authorization(true).copy(ownerId = implementationId),
                )
            }.exceptionOrNull() as PluginException
            assertEquals("ETAP_REPLACEMENT_IDENTITY_MISMATCH", wrongOwner.code)
            assertTrue(installedFile.readBytes().contentEquals(installedBytes))
            assertTrue(repository.verifyContent(installedFile))

            val wrongCandidateGeneration = runCatching {
                EtaKernel.replaceEtapPackage(
                    review.openArchive(),
                    review.authorization(true).copy(
                        candidateRuntime = review.candidateRuntime.copy(
                            generation = review.candidateRuntime.generation + 1,
                        ),
                    ),
                )
            }.exceptionOrNull() as PluginException
            assertEquals("ETAP_REPLACEMENT_IDENTITY_MISMATCH", wrongCandidateGeneration.code)
            assertTrue(installedFile.readBytes().contentEquals(installedBytes))
            assertTrue(repository.verifyContent(installedFile))
        } finally {
            EtaKernel.shutdown()
        }
    }

    private fun archive(version: String, script: String): ByteArray {
        val manifest = """{"manifest":{"id":"replacement.review","name":"Replacement review","version":"$version","runtime":"V8","defaultEnabled":false,"capabilities":["${PluginCapability.AGENT_TOOLS}"]},"tools":[{"name":"echo","schema":{"type":"function","function":{"name":"echo","description":"echo","parameters":{"type":"object","properties":{}}}},"script":"tools/echo.js","risk":"READ_ONLY"}]}"""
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
}
