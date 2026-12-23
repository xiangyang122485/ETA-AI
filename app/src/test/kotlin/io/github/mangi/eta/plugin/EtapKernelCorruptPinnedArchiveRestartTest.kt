package io.github.mangi.eta.plugin

import android.content.Context
import android.content.ContextWrapper
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class EtapKernelCorruptPinnedArchiveRestartTest {
    @get:Rule
    val temporaryFolder = org.junit.rules.TemporaryFolder()

    @Test
    fun `restart rejects corrupt archive with matching local pin without quarantining or clearing stored state`() {
        EtaKernel.shutdown()
        val filesRoot = temporaryFolder.newFolder("kernel-corrupt-pinned-etap")
        val app = RuntimeEnvironment.getApplication()
        val preferencesPrefix = "plugin-corrupt-pinned-${UUID.randomUUID()}"
        val context = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = filesRoot
            override fun getSharedPreferences(name: String, mode: Int) =
                app.getSharedPreferences("$preferencesPrefix-$name", mode)
        }

        try {
            assertTrue(EtaKernel.install(context) != null)
            val packageFile = File(filesRoot, "plugins/etap/eta.demo.kit.etap")
            val pinFile = File(packageFile.parentFile, "${packageFile.name}.sha256")
            val store = SharedPreferencesPluginStateStore(context)
            val id = "eta.demo.kit"
            val host = requireNotNull(EtaKernel.pluginHost())
            val manifest = EtaKernel.installEtapPackage(samplePackage().inputStream())
            assertEquals(id, manifest.id)
            host.grantCapabilities(id, manifest.capabilities)
            host.enable(id, manual = true)
            store.setConfig(id, "{\"persisted\":true}")
            val oldGeneration = requireNotNull(host.activationGeneration(id))
            assertTrue(EtaKernel.skillEntries(host).any { it.id == "eta.demo.style-guide" })
            EtaKernel.shutdown()

            val corruptBytes = "not an ETAP archive".toByteArray(Charsets.US_ASCII)
            packageFile.writeBytes(corruptBytes)
            pinFile.writeText(sha256Hex(corruptBytes), Charsets.US_ASCII)

            assertTrue(EtaKernel.install(context) != null)

            val restarted = requireNotNull(EtaKernel.pluginHost())
            assertFalse(restarted.status().any { it.id == id })
            assertTrue(EtaKernel.agentToolBindings(restarted).none { it.ownerId == id })
            assertTrue(EtaKernel.skillEntries(restarted).none { it.id == "eta.demo.style-guide" })
            assertTrue(EtaKernel.uiPages(restarted).isEmpty())
            assertTrue(EtaKernel.features(restarted).isEmpty())
            assertEquals(manifest.capabilities, store.grantedCapabilities(id))
            assertEquals("{\"persisted\":true}", store.config(id))
            assertEquals(oldGeneration, store.activationGeneration(id))
            assertTrue(packageFile.isFile)
            assertTrue(pinFile.isFile)
            assertTrue(EtapPackageRepository(packageFile.parentFile).verifyContent(packageFile))
            assertFalse(File(packageFile.parentFile, "${packageFile.name}.rejected").exists())
        } finally {
            EtaKernel.shutdown()
        }
    }

    @Test
    fun `restart quarantines pin mismatch clears persisted grants and advances owner generations`() {
        EtaKernel.shutdown()
        val filesRoot = temporaryFolder.newFolder("kernel-mismatched-pinned-etap")
        val app = RuntimeEnvironment.getApplication()
        val preferencesPrefix = "plugin-mismatched-pinned-${UUID.randomUUID()}"
        val context = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = filesRoot
            override fun getSharedPreferences(name: String, mode: Int) =
                app.getSharedPreferences("$preferencesPrefix-$name", mode)
        }

        try {
            assertTrue(EtaKernel.install(context) != null)
            val manifest = EtaKernel.installEtapPackage(samplePackage().inputStream())
            val id = manifest.id
            val host = requireNotNull(EtaKernel.pluginHost())
            val store = SharedPreferencesPluginStateStore(context)
            host.grantCapabilities(id, manifest.capabilities)
            host.enable(id, manual = true)
            store.setConfig(id, "{\"persisted\":true}")
            val oldActivationGeneration = store.activationGeneration(id)
            val oldProfileGeneration = store.profileGeneration(id)
            EtaKernel.shutdown()

            val packageFile = File(filesRoot, "plugins/etap/$id.etap")
            val pinFile = File(packageFile.parentFile, "${packageFile.name}.sha256")
            packageFile.writeBytes("tampered archive".toByteArray(Charsets.US_ASCII))

            assertTrue(EtaKernel.install(context) != null)

            val restarted = requireNotNull(EtaKernel.pluginHost())
            assertFalse(restarted.status().any { it.id == id })
            assertTrue(restarted.grantedCapabilities(id).isEmpty())
            assertTrue(store.grantedCapabilities(id).isEmpty())
            assertNull(store.config(id))
            assertFalse(store.isEnabled(id, default = manifest.defaultEnabled))
            assertTrue(store.activationGeneration(id) > oldActivationGeneration)
            assertTrue(store.profileGeneration(id) > oldProfileGeneration)
            assertFalse(packageFile.exists())
            assertFalse(pinFile.exists())
            assertTrue(File(packageFile.parentFile, "${packageFile.name}.rejected").isFile)
        } finally {
            EtaKernel.shutdown()
        }
    }

    @Test
    fun `settings recovery API lists and removes only pinned unreadable unregistered packages`() {
        EtaKernel.shutdown()
        val filesRoot = temporaryFolder.newFolder("kernel-invalid-pinned-recovery")
        val app = RuntimeEnvironment.getApplication()
        val preferencesPrefix = "plugin-invalid-pinned-${UUID.randomUUID()}"
        val context = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = filesRoot
            override fun getSharedPreferences(name: String, mode: Int) =
                app.getSharedPreferences("$preferencesPrefix-$name", mode)
        }
        val id = "eta.demo.kit"
        val packageDirectory = File(filesRoot, "plugins/etap").apply { assertTrue(mkdirs()) }
        val packageFile = File(packageDirectory, "$id.etap")
        val pinFile = File(packageDirectory, "${packageFile.name}.sha256")
        val invalidBytes = "not an ETAP archive".toByteArray(Charsets.US_ASCII)
        packageFile.writeBytes(invalidBytes)
        pinFile.writeText(sha256Hex(invalidBytes), Charsets.US_ASCII)
        val store = SharedPreferencesPluginStateStore(context).apply {
            setGrantedCapabilities(id, setOf(PluginCapability.AGENT_TOOLS))
            setConfig(id, "{\"preserveUntilRemoval\":true}")
        }

        try {
            assertTrue(EtaKernel.install(context) != null)
            assertEquals(listOf(id), EtaKernel.invalidUnregisteredEtapPackages())
            assertEquals(setOf(PluginCapability.AGENT_TOOLS), store.grantedCapabilities(id))

            assertTrue(EtaKernel.removeInvalidUnregisteredEtapPackage(id))

            assertFalse(packageFile.exists())
            assertFalse(pinFile.exists())
            assertTrue(store.grantedCapabilities(id).isEmpty())
            assertNull(store.config(id))
            assertTrue(EtaKernel.invalidUnregisteredEtapPackages().isEmpty())
            assertFalse(EtaKernel.removeInvalidUnregisteredEtapPackage(id))
        } finally {
            EtaKernel.shutdown()
        }
    }

    private fun samplePackage(): File {
        val workingDirectory = File(requireNotNull(System.getProperty("user.dir"))).canonicalFile
        return generateSequence(workingDirectory) { it.parentFile }
            .map { File(it, "samples/plugins/eta-demo-kit.etap") }
            .firstOrNull { it.isFile }
            ?: throw AssertionError("Repository sample samples/plugins/eta-demo-kit.etap was not found")
    }

    private fun sha256Hex(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes)
        .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
}
