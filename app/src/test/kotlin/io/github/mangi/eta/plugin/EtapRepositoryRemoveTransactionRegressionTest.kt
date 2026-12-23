package io.github.mangi.eta.plugin

import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EtapRepositoryRemoveTransactionRegressionTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `pin deletion failure leaves exact bytes and allows a retry`() {
        val directory = temporaryFolder.newFolder("pin-delete-failure")
        val deleteAttempts = mutableListOf<File>()
        var failPinDelete = true
        val repository = EtapPackageRepository(directory, deleteFile = { file ->
            deleteAttempts += file
            if (failPinDelete && file.extension == "sha256") false else file.delete()
        })
        val packageFile = installDemoPackage(repository)
        val pin = pinFor(packageFile)
        val originalPackage = packageFile.readBytes()
        val originalPin = pin.readBytes()

        val failure = runCatching { repository.remove(packageFile) }.exceptionOrNull()

        assertEquals("ETAP_PACKAGE_PIN_FAILED", failure?.message)
        assertEquals(listOf(pin), deleteAttempts)
        assertArrayEquals(originalPackage, packageFile.readBytes())
        assertArrayEquals(originalPin, pin.readBytes())
        assertTrue(repository.verifyContent(packageFile))
        assertDirectoryContents(directory, packageFile, pin)

        failPinDelete = false
        repository.remove(packageFile)

        assertDirectoryContents(directory)
    }

    @Test
    fun `package deletion failure restores a pin that was already deleted`() {
        val directory = temporaryFolder.newFolder("package-delete-failure")
        val deleteAttempts = mutableListOf<File>()
        val repository = EtapPackageRepository(directory, deleteFile = { file ->
            deleteAttempts += file
            if (file.extension == "etap") {
                assertFalse("pin must already be absent at package deletion", pinFor(file).exists())
                false
            } else {
                file.delete()
            }
        })
        val packageFile = installDemoPackage(repository)
        val pin = pinFor(packageFile)
        val originalPackage = packageFile.readBytes()
        val originalPin = pin.readBytes()

        val failure = runCatching { repository.remove(packageFile) }.exceptionOrNull()

        assertEquals("ETAP_PACKAGE_REMOVE_FAILED", failure?.message)
        assertEquals(listOf(pin, packageFile), deleteAttempts)
        assertArrayEquals(originalPackage, packageFile.readBytes())
        assertArrayEquals(originalPin, pin.readBytes())
        assertTrue(repository.verifyContent(packageFile))
        assertDirectoryContents(directory, packageFile, pin)
    }

    @Test
    fun `successful remove deletes package and pin without leftover files`() {
        val directory = temporaryFolder.newFolder("remove-success")
        val repository = EtapPackageRepository(directory)
        val packageFile = installDemoPackage(repository)
        val pin = pinFor(packageFile)

        repository.remove(packageFile)

        assertFalse(packageFile.exists())
        assertFalse(pin.exists())
        assertDirectoryContents(directory)
    }

    private fun installDemoPackage(repository: EtapPackageRepository): File {
        val archive = generateSequence(File(".").canonicalFile) { it.parentFile }
            .map { File(it, "samples/plugins/eta-demo-kit.etap") }
            .firstOrNull(File::isFile)
            ?: throw AssertionError("Repository sample samples/plugins/eta-demo-kit.etap was not found")
        val installed = archive.inputStream().use { repository.install(it) }
        assertTrue(repository.verifyContent(installed.file))
        return installed.file
    }

    private fun pinFor(packageFile: File): File = packageFile.resolveSibling("${packageFile.name}.sha256")

    private fun assertDirectoryContents(directory: File, vararg expected: File) {
        assertEquals(expected.toSet(), checkNotNull(directory.listFiles()).toSet())
    }
}
