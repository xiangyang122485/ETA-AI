package io.github.mangi.eta.plugin

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EtapPackageRepositoryTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private fun archive(id: String = "test.pin", script: String = "JSON.stringify(args)"): ByteArray {
        val manifest = """{"manifest":{"id":"$id","name":"$id","version":"1.0.0","runtime":"V8","defaultEnabled":false,"capabilities":["${PluginCapability.AGENT_TOOLS}"]},"tools":[{"name":"echo","schema":{"type":"function","function":{"name":"echo","description":"echo","parameters":{"type":"object","properties":{}}}},"script":"tools/echo.js","risk":"READ_ONLY"}]}"""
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

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { byte ->
            "%02x".format(byte.toInt() and 0xff)
        }

    /** Streams the file so oversized sparse fixtures are hashed without large allocations. */
    private fun sha256HexOfFile(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
    }

    private fun pinFor(packageFile: File): File = File(packageFile.parentFile, "${packageFile.name}.sha256")

    private fun assertNoTemporaryFiles(directory: File) {
        assertTrue(
            directory.walkTopDown().none { it.name.startsWith(".etap-import-") || it.name.startsWith(".etap-pin-") },
        )
    }

    @Test
    fun `install clears prior state before publishing package bytes`() {
        val directory = temporaryFolder.newFolder("pin-install-order")
        val repository = EtapPackageRepository(directory)
        val calledWith = mutableListOf<String>()

        val installed = repository.install(
            ByteArrayInputStream(archive("reused.plugin")),
            beforePublish = { id ->
                calledWith += id
                assertTrue(repository.installedPackages().isEmpty())
                assertFalse(File(directory, "$id.etap").exists())
            },
        )

        assertEquals(listOf("reused.plugin"), calledWith)
        assertTrue(repository.verifyContent(installed.file))
    }

    @Test
    fun `install does not publish package when prior state clearing fails`() {
        val directory = temporaryFolder.newFolder("pin-install-order-failure")
        val repository = EtapPackageRepository(directory)

        val failure = runCatching {
            repository.install(ByteArrayInputStream(archive("reused.plugin"))) {
                error("state write failed")
            }
        }.exceptionOrNull()

        assertTrue(failure is IllegalStateException)
        assertTrue(repository.installedPackages().isEmpty())
        assertTrue(directory.listFiles().orEmpty().none { it.name.startsWith("reused.plugin.etap.sha256") })
    }

    @Test
    fun `install persists the content hash pin for the exact validated package bytes`() {
        val directory = temporaryFolder.newFolder("pin-install")
        val repository = EtapPackageRepository(directory)

        val installed = repository.install(ByteArrayInputStream(archive()))

        val pin = pinFor(installed.file)
        assertTrue(pin.isFile)
        assertEquals(sha256Hex(installed.file.readBytes()), pin.readText(Charsets.US_ASCII).trim())
        assertTrue(repository.verifyContent(installed.file))
        assertEquals(listOf(installed.file), repository.installedPackages())
        assertNoTemporaryFiles(directory)
    }

    @Test
    fun `install stores identical implementations under distinct owner ids`() {
        val directory = temporaryFolder.newFolder("owner-install")
        val repository = EtapPackageRepository(directory)
        val bytes = archive()

        val first = repository.install(ByteArrayInputStream(bytes), ownerId = "demo.instance.one")
        val second = repository.install(ByteArrayInputStream(bytes), ownerId = "demo.instance.two")

        assertEquals(first.packageDefinition.manifest.id, second.packageDefinition.manifest.id)
        assertEquals("demo.instance.one", first.ownerId)
        assertEquals("demo.instance.two", second.ownerId)
        assertTrue(repository.verifyContent(first.file))
        assertTrue(repository.verifyContent(second.file))
        assertEquals(setOf(first.file, second.file), repository.installedPackages().toSet())
    }

    @Test
    fun `replacement and rollback history remain isolated by installation owner`() {
        val directory = temporaryFolder.newFolder("owner-replacement")
        val repository = EtapPackageRepository(directory)
        val ownerOne = "demo.instance.one"
        val ownerTwo = "demo.instance.two"
        val original = archive(id = "test.pin", script = "JSON.stringify({version: 1})")
        val replacement = archive(id = "test.pin", script = "JSON.stringify({version: 2})")
        val one = repository.install(ByteArrayInputStream(original), ownerId = ownerOne)
        val two = repository.install(ByteArrayInputStream(original), ownerId = ownerTwo)

        repository.replace(
            ByteArrayInputStream(replacement),
            onPublished = {},
            onRollback = {},
            ownerId = ownerOne,
        )

        val selection = requireNotNull(repository.rollbackHistoryStatus(ownerOne).retained)
        assertEquals(ownerOne, selection.ownerId)
        assertEquals(null, repository.rollbackHistoryStatus(ownerTwo).retained)
        assertTrue(repository.installedPackages().containsAll(listOf(one.file, two.file)))
        assertTrue(repository.verifyContent(two.file))

        repository.rollback(selection, onPublished = {}, onRollback = {})

        assertTrue(one.file.readBytes().contentEquals(original))
        assertTrue(two.file.readBytes().contentEquals(original))
        assertTrue(repository.verifyContent(one.file))
        assertTrue(repository.verifyContent(two.file))
    }

    @Test
    fun `replaced payload bytes fail verification while the stale pin stays untouched`() {
        val repository = EtapPackageRepository(temporaryFolder.newFolder("pin-tamper"))
        val installed = repository.install(ByteArrayInputStream(archive()))
        val pin = pinFor(installed.file)
        val pinBefore = pin.readText(Charsets.US_ASCII)

        installed.file.writeBytes(archive(script = "JSON.stringify({tampered: true})"))

        assertFalse("payload replacement must not verify against the original pin", repository.verifyContent(installed.file))
        assertEquals(pinBefore, pin.readText(Charsets.US_ASCII))
    }

    @Test
    fun `missing or corrupt pin fails closed`() {
        val repository = EtapPackageRepository(temporaryFolder.newFolder("pin-missing"))
        val installed = repository.install(ByteArrayInputStream(archive()))
        val pin = pinFor(installed.file)

        assertTrue(pin.delete())
        assertFalse("missing pin must fail closed", repository.verifyContent(installed.file))

        pin.writeText("deadbeef", Charsets.US_ASCII)
        assertFalse("malformed pin must fail closed", repository.verifyContent(installed.file))

        pin.writeText(sha256Hex(archive(script = "different bytes")), Charsets.US_ASCII)
        assertFalse("pin of other content must fail closed", repository.verifyContent(installed.file))

        assertTrue(installed.file.delete())
        assertFalse("missing package must fail closed", repository.verifyContent(installed.file))
    }

    @Test
    fun `oversized replacement package fails closed before hashing even with a well formed pin`() {
        val repository = EtapPackageRepository(temporaryFolder.newFolder("pin-oversized-package"))
        val installed = repository.install(ByteArrayInputStream(archive()))
        val pin = pinFor(installed.file)
        assertTrue(repository.verifyContent(installed.file))

        // Sparse oversized replacement: no large allocation, only the file length changes.
        RandomAccessFile(installed.file, "rw").use { file ->
            file.setLength(0L)
            file.setLength(EtapPackageLoader.MAX_ARCHIVE_BYTES + 1L)
        }
        assertEquals(EtapPackageLoader.MAX_ARCHIVE_BYTES + 1L, installed.file.length())
        assertTrue("pin from install must still be present and well formed", pin.isFile)
        assertEquals(64L, pin.length())
        assertFalse(
            "oversized package must be rejected although the pin is well formed",
            repository.verifyContent(installed.file),
        )

        // Pin the oversized bytes exactly: the length bound alone must reject, not a hash mismatch.
        pin.writeText(sha256HexOfFile(installed.file), Charsets.US_ASCII)
        assertFalse("the length bound must short-circuit before hashing", repository.verifyContent(installed.file))
    }

    @Test
    fun `oversized pin fails closed before it is read`() {
        val repository = EtapPackageRepository(temporaryFolder.newFolder("pin-oversized-pin"))
        val installed = repository.install(ByteArrayInputStream(archive()))
        val pin = pinFor(installed.file)
        val correctHash = sha256Hex(installed.file.readBytes())
        assertTrue(repository.verifyContent(installed.file))

        // 65 bytes: the correct hash plus a trailing newline would match after trim if read.
        pin.writeText("$correctHash\n", Charsets.US_ASCII)
        assertEquals(65L, pin.length())
        assertFalse("a 65-byte pin must be rejected before it is read", repository.verifyContent(installed.file))

        // Sparse multi-megabyte pin: rejected by length, never read into memory.
        RandomAccessFile(pin, "rw").use { file -> file.setLength(1024L * 1024L) }
        assertEquals(1024L * 1024L, pin.length())
        assertFalse("an oversized pin must be rejected before it is read", repository.verifyContent(installed.file))
    }

    @Test
    fun `removeById deletes the package and its pin`() {
        val repository = EtapPackageRepository(temporaryFolder.newFolder("pin-remove"))
        val installed = repository.install(ByteArrayInputStream(archive()))
        val pin = pinFor(installed.file)
        assertTrue(pin.isFile)

        assertTrue(repository.removeById(installed.packageDefinition.manifest.id))

        assertFalse(installed.file.exists())
        assertFalse("uninstall must delete the pin", pin.exists())
        assertTrue(repository.installedPackages().isEmpty())
        assertFalse(repository.verifyContent(installed.file))
        assertFalse(repository.removeById(installed.packageDefinition.manifest.id))
    }

    @Test
    fun `validly pinned unreadable unregistered package can be explicitly removed`() {
        val directory = temporaryFolder.newFolder("pin-invalid-unregistered-remove")
        val repository = EtapPackageRepository(directory)
        val id = "test.unreadable"
        val packageFile = File(directory, "$id.etap")
        val invalidBytes = "not an ETAP archive".toByteArray(Charsets.US_ASCII)
        packageFile.writeBytes(invalidBytes)
        val pin = pinFor(packageFile)
        pin.writeText(sha256Hex(invalidBytes), Charsets.US_ASCII)

        assertEquals(listOf(id), repository.invalidUnregisteredPackageIds(emptySet()))
        assertTrue(repository.invalidUnregisteredPackageIds(setOf(id)).isEmpty())

        val cleared = mutableListOf<String>()
        assertTrue(repository.removeInvalidUnregisteredPackage(id, emptySet(), cleared::add))

        assertEquals(listOf(id), cleared)
        assertFalse(packageFile.exists())
        assertFalse(pin.exists())
        assertTrue(repository.invalidUnregisteredPackageIds(emptySet()).isEmpty())
    }

    @Test
    fun `invalid package cleanup refuses pin mismatches and registered packages`() {
        val directory = temporaryFolder.newFolder("pin-invalid-unregistered-guards")
        val repository = EtapPackageRepository(directory)
        val id = "test.unreadable"
        val packageFile = File(directory, "$id.etap")
        packageFile.writeText("not an ETAP archive", Charsets.US_ASCII)
        val pin = pinFor(packageFile)
        pin.writeText("0".repeat(64), Charsets.US_ASCII)

        assertTrue(repository.invalidUnregisteredPackageIds(emptySet()).isEmpty())
        assertTrue(runCatching {
            repository.removeInvalidUnregisteredPackage(id, emptySet())
        }.isFailure)
        assertTrue(packageFile.exists())

        pin.writeText(sha256Hex(packageFile.readBytes()), Charsets.US_ASCII)
        assertTrue(runCatching {
            repository.removeInvalidUnregisteredPackage(id, setOf(id))
        }.isFailure)
        assertTrue(packageFile.exists())
        assertTrue(pin.exists())
    }

    @Test
    fun `pin deletion failure preserves exact package and pin and allows retry`() {
        val directory = temporaryFolder.newFolder("pin-remove-failure")
        val original = archive()
        var rejectPinDelete = true
        val repository = EtapPackageRepository(directory, deleteFile = { file ->
            if (rejectPinDelete && file == File(directory, "test.pin.etap.sha256")) false else file.delete()
        })
        val installed = repository.install(ByteArrayInputStream(original))
        val pin = pinFor(installed.file)
        val originalPin = pin.readBytes()
        val id = installed.packageDefinition.manifest.id

        val failure = runCatching { repository.removeById(id) }.exceptionOrNull()

        assertEquals("ETAP_PACKAGE_PIN_FAILED", failure?.message)
        assertTrue(installed.file.readBytes().contentEquals(original))
        assertTrue(pin.readBytes().contentEquals(originalPin))
        assertTrue(repository.verifyContent(installed.file))
        assertEquals(setOf(installed.file, pin), directory.listFiles().orEmpty().toSet())

        rejectPinDelete = false
        assertTrue(repository.removeById(id))
        assertTrue(directory.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun `package deletion failure restores the pin already deleted during uninstall`() {
        val directory = temporaryFolder.newFolder("package-remove-failure")
        val original = archive()
        val repository = EtapPackageRepository(directory, deleteFile = { file ->
            if (file.name == "test.pin.etap") false else file.delete()
        })
        val installed = repository.install(ByteArrayInputStream(original))
        val pin = pinFor(installed.file)
        val originalPin = pin.readBytes()
        assertTrue(repository.verifyContent(installed.file))

        val failure = runCatching { repository.removeById(installed.packageDefinition.manifest.id) }.exceptionOrNull()

        assertEquals("ETAP_PACKAGE_REMOVE_FAILED", failure?.message)
        assertTrue(installed.file.readBytes().contentEquals(original))
        assertTrue(pin.readBytes().contentEquals(originalPin))
        assertTrue(repository.verifyContent(installed.file))
        assertEquals(setOf(installed.file, pin), directory.listFiles().orEmpty().toSet())
    }

    @Test
    fun `quarantine moves rejected bytes aside and frees the id for a verified reinstall`() {
        val repository = EtapPackageRepository(temporaryFolder.newFolder("pin-quarantine"))
        val installed = repository.install(ByteArrayInputStream(archive()))
        val tampered = archive(script = "JSON.stringify({tampered: true})")
        installed.file.writeBytes(tampered)
        assertFalse(repository.verifyContent(installed.file))

        val rejected = repository.quarantine(installed.file)

        assertFalse(installed.file.exists())
        assertTrue(rejected.isFile)
        assertTrue(rejected.readBytes().contentEquals(tampered))
        assertFalse("rejected bytes must not keep a pin that could re-verify them", pinFor(installed.file).exists())
        assertTrue(repository.installedPackages().isEmpty())

        val reinstalled = repository.install(ByteArrayInputStream(archive()))
        assertEquals(installed.file.absolutePath, reinstalled.file.absolutePath)
        assertTrue(repository.verifyContent(reinstalled.file))
        assertEquals(listOf(reinstalled.file), repository.installedPackages())
    }

    @Test
    fun `quarantine clears state before moving package bytes`() {
        val directory = temporaryFolder.newFolder("pin-quarantine-order")
        val repository = EtapPackageRepository(directory)
        val installed = repository.install(ByteArrayInputStream(archive()))
        val rejected = repository.quarantine(installed.file) { id ->
            assertEquals("test.pin", id)
            assertTrue(installed.file.isFile)
            assertTrue(repository.installedPackages().contains(installed.file))
        }

        assertFalse(installed.file.exists())
        assertTrue(rejected.isFile)
        assertFalse(pinFor(installed.file).exists())
    }

    @Test
    fun `replace publishes same id version with new pin and retains no backup`() {
        val directory = temporaryFolder.newFolder("replace-success")
        val repository = EtapPackageRepository(directory)
        val original = archive()
        val installed = repository.install(ByteArrayInputStream(original))
        val replacement = archive(script = "JSON.stringify({v2: true})")
        var published = false

        val replaced = repository.replace(
            ByteArrayInputStream(replacement),
            onPublished = { published = true },
            onRollback = { error("unexpected rollback") },
        )

        assertTrue(published)
        assertTrue(replaced.file.readBytes().contentEquals(replacement))
        assertTrue(repository.verifyContent(replaced.file))
        assertFalse(installed.file.resolveSibling("${installed.file.name}.replace-backup").exists())
        assertTrue(directory.listFiles().orEmpty().none { it.name.endsWith(".replace-in-progress") })
    }

    @Test
    fun `replace restores old bytes and pin before rollback and acknowledges after it`() {
        val directory = temporaryFolder.newFolder("replace-rollback")
        val repository = EtapPackageRepository(directory)
        val original = archive()
        val installed = repository.install(ByteArrayInputStream(original))
        val pinBefore = pinFor(installed.file).readText(Charsets.US_ASCII)
        val marker = File(directory, "test.pin.replace-in-progress")
        val replacement = archive(script = "JSON.stringify({v2: true})")
        var rollbackCalls = 0

        val failure = runCatching {
            repository.replace(
                ByteArrayInputStream(replacement),
                onPublished = {
                    assertTrue(installed.file.readBytes().contentEquals(replacement))
                    error("publication rejected")
                },
                onRollback = { previous ->
                    rollbackCalls++
                    assertEquals(installed.packageDefinition.tools.single().script, previous.tools.single().script)
                    assertTrue(installed.file.readBytes().contentEquals(original))
                    assertEquals(pinBefore, pinFor(installed.file).readText(Charsets.US_ASCII))
                    assertTrue(repository.verifyContent(installed.file))
                    assertTrue(marker.isFile)
                },
            )
        }.exceptionOrNull()

        assertEquals("publication rejected", failure?.message)
        assertTrue(failure!!.suppressed.isEmpty())
        assertEquals(1, rollbackCalls)
        assertFalse(marker.exists())
        assertNoTemporaryFiles(directory)
    }

    @Test
    fun `replace keeps marker when rollback callback fails and leaves other markers untouched`() {
        val directory = temporaryFolder.newFolder("replace-rollback-state")
        val repository = EtapPackageRepository(directory)
        val original = archive()
        val installed = repository.install(ByteArrayInputStream(original))
        val marker = File(directory, "test.pin.replace-in-progress")
        repository.install(ByteArrayInputStream(archive(id = "other.pin")))
        val otherMarker = File(directory, "other.pin.replace-in-progress").apply {
            writeText("other.pin", Charsets.US_ASCII)
        }
        val publicationFailure = IllegalStateException("publication rejected")
        val rollbackFailure = IllegalStateException("state write failed")

        val failure = runCatching {
            repository.replace(
                ByteArrayInputStream(archive(script = "JSON.stringify({v2: true})")),
                onPublished = { throw publicationFailure },
                onRollback = { throw rollbackFailure },
            )
        }.exceptionOrNull()

        assertEquals(publicationFailure, failure)
        assertEquals(listOf(rollbackFailure), failure!!.suppressed.toList())
        assertTrue(marker.isFile)
        assertTrue(otherMarker.isFile)
        assertTrue(installed.file.readBytes().contentEquals(original))
        assertTrue(repository.verifyContent(installed.file))

        val retryFailure = runCatching {
            repository.replace(
                ByteArrayInputStream(archive()),
                onPublished = { error("unexpected publish") },
                onRollback = { error("unexpected rollback") },
            )
        }.exceptionOrNull()
        assertEquals("ETAP_REPLACEMENT_RECOVERY_REQUIRED", retryFailure?.message)
        assertTrue(marker.isFile)
    }

    @Test
    fun `replace never rolls back host state when active bytes are not the original package`() {
        val directory = temporaryFolder.newFolder("replace-rollback-wrong-bytes")
        val repository = EtapPackageRepository(directory)
        val installed = repository.install(ByteArrayInputStream(archive()))
        val marker = File(directory, "test.pin.replace-in-progress")
        var rollbackCalled = false

        val failure = runCatching {
            repository.replace(
                ByteArrayInputStream(archive(script = "JSON.stringify({v2: true})")),
                onPublished = {
                    // Model an unavailable backup pair; the replacement still matches its own pin.
                    assertTrue(File(directory, "test.pin.etap.replace-backup").delete())
                    assertTrue(File(directory, "test.pin.etap.sha256.replace-backup").delete())
                    error("publication rejected")
                },
                onRollback = { rollbackCalled = true },
            )
        }.exceptionOrNull()

        assertEquals("publication rejected", failure?.message)
        assertEquals("ETAP_REPLACEMENT_RECOVERY_FAILED", failure!!.suppressed.single().message)
        assertFalse(rollbackCalled)
        assertTrue(marker.isFile)
        assertTrue(repository.verifyContent(installed.file))
    }

    @Test
    fun `interrupted replacement recovery restores verified old bytes but reports id for startup rejection`() {
        val directory = temporaryFolder.newFolder("replace-interrupted")
        val repository = EtapPackageRepository(directory)
        val original = archive()
        val installed = repository.install(ByteArrayInputStream(original))
        val pin = pinFor(installed.file)
        val backup = File(directory, "${installed.file.name}.replace-backup")
        val backupPin = File(directory, "${pin.name}.replace-backup")
        assertTrue(installed.file.renameTo(backup))
        assertTrue(pin.renameTo(backupPin))
        File(directory, "test.pin.replace-in-progress").writeText("test.pin", Charsets.US_ASCII)

        val interrupted = repository.recoverInterruptedReplacements()

        assertEquals(setOf("test.pin"), interrupted)
        assertTrue(installed.file.readBytes().contentEquals(original))
        assertTrue(repository.verifyContent(installed.file))
        assertFalse(File(directory, "test.pin.replace-in-progress").exists())
    }

    @Test
    fun `recovery keeps marker until state revocation succeeds`() {
        val directory = temporaryFolder.newFolder("replace-recovery-state")
        val repository = EtapPackageRepository(directory)
        val installed = repository.install(ByteArrayInputStream(archive()))
        val pin = pinFor(installed.file)
        val backup = File(directory, "${installed.file.name}.replace-backup")
        val backupPin = File(directory, "${pin.name}.replace-backup")
        assertTrue(installed.file.renameTo(backup))
        assertTrue(pin.renameTo(backupPin))
        val marker = File(directory, "test.pin.replace-in-progress").apply {
            writeText("test.pin", Charsets.US_ASCII)
        }

        val failure = runCatching {
            repository.recoverInterruptedReplacements { error("state clear failed") }
        }.exceptionOrNull()

        assertTrue(failure is IllegalStateException)
        assertTrue(marker.isFile)
        assertTrue(repository.verifyContent(installed.file))
    }

    @Test
    fun `interrupted replacement without recoverable package fails and keeps its marker`() {
        val directory = temporaryFolder.newFolder("replace-unrecoverable")
        val repository = EtapPackageRepository(directory)
        val marker = File(directory, "test.pin.replace-in-progress")
        marker.writeText("test.pin", Charsets.US_ASCII)

        val failure = runCatching { repository.recoverInterruptedReplacements() }.exceptionOrNull()

        assertTrue(failure is IllegalStateException)
        assertTrue(marker.isFile)
        assertTrue(repository.installedPackages().isEmpty())
    }

    @Test
    fun `replacement recovery scan failure propagates and does not report completion`() {
        val directory = temporaryFolder.newFolder("replace-scan-failure")
        val marker = File(directory, "test.pin.replace-in-progress").apply {
            writeText("test.pin", Charsets.US_ASCII)
        }
        val repository = EtapPackageRepository(directory, listFiles = { null })

        val failure = runCatching { repository.recoverInterruptedReplacements() }.exceptionOrNull()

        assertEquals("ETAP_REPLACEMENT_RECOVERY_SCAN_FAILED", failure?.message)
        assertTrue(marker.isFile)
    }

    @Test
    fun `replace rejects recovery when restored pin differs from original and marks host uncertain`() {
        val directory = temporaryFolder.newFolder("replace-pin-mismatch")
        var failMarkerDelete = false
        val repository = EtapPackageRepository(directory, deleteFile = { file ->
            if (failMarkerDelete && file.name.endsWith(".replace-in-progress")) false else file.delete()
        })
        val installed = repository.install(ByteArrayInputStream(archive()))
        val original = installed.file.readBytes()
        var uncertain = false
        failMarkerDelete = true

        val failure = runCatching {
            repository.replace(
                ByteArrayInputStream(archive(script = "JSON.stringify({v2:true})")),
                onPublished = {
                    // Simulate external damage to the backup after publication; recovery must
                    // refuse to restore/register bytes that do not match the captured original pin.
                    File(directory, "test.pin.etap.replace-backup").writeBytes(archive(script = "wrong backup"))
                    error("publication rejected")
                },
                onRollback = {},
                onUncertain = { uncertain = true },
            )
        }.exceptionOrNull()

        assertEquals("publication rejected", failure?.message)
        assertTrue(failure!!.suppressed.any { it.message == "ETAP_REPLACEMENT_RECOVERY_FAILED" })
        assertTrue(uncertain)
        assertTrue(File(directory, "test.pin.replace-in-progress").isFile)
        assertFalse("mismatched backup must not be accepted as the original", repository.verifyContent(installed.file))
        assertFalse(installed.file.readBytes().contentEquals(original))
    }

    @Test
    fun `successful replacement marker deletion failure invokes fail closed callback`() {
        val directory = temporaryFolder.newFolder("replace-marker-delete-failure")
        var rejectMarkerDelete = false
        val repository = EtapPackageRepository(directory, deleteFile = { file ->
            if (rejectMarkerDelete && file.name.endsWith(".replace-in-progress")) false else file.delete()
        })
        repository.install(ByteArrayInputStream(archive()))
        var uncertain = false
        rejectMarkerDelete = true

        val failure = runCatching {
            repository.replace(
                ByteArrayInputStream(archive(script = "JSON.stringify({v2:true})")),
                onPublished = {},
                onRollback = {},
                onUncertain = { uncertain = true },
            )
        }.exceptionOrNull()

        assertEquals("ETAP_REPLACEMENT_MARKER_CLEANUP_FAILED", failure?.message)
        assertTrue(uncertain)
        assertTrue(File(directory, "test.pin.replace-in-progress").isFile)
    }

    @Test
    fun `duplicate install is rejected before the existing pin can be overwritten`() {
        val repository = EtapPackageRepository(temporaryFolder.newFolder("pin-duplicate"))
        val installed = repository.install(ByteArrayInputStream(archive()))
        val pin = pinFor(installed.file)
        val pinBefore = pin.readText(Charsets.US_ASCII)

        val failure = runCatching {
            repository.install(ByteArrayInputStream(archive(script = "JSON.stringify({v2: true})")))
        }.exceptionOrNull()

        assertTrue(failure is IllegalArgumentException)
        assertTrue(failure!!.message.orEmpty().contains("ETAP_PACKAGE_ALREADY_INSTALLED"))
        assertEquals(pinBefore, pin.readText(Charsets.US_ASCII))
        assertTrue(repository.verifyContent(installed.file))
        assertNoTemporaryFiles(installed.file.parentFile!!)
    }
}
