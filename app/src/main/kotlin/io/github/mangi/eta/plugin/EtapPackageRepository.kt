package io.github.mangi.eta.plugin

import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

internal class EtapPackageRepository(
    private val directory: File,
    private val listFiles: () -> Array<File>? = { directory.listFiles() },
    private val deleteFile: (File) -> Boolean = { it.delete() },
) {
    private val rollbackHistory = EtapRollbackHistory(directory)

    data class InstalledPackage(
        val file: File,
        val packageDefinition: LoadedEtapPackage,
        val ownerId: String = packageDefinition.manifest.id,
    )

    @Synchronized
    fun rollbackHistoryStatus(ownerId: String): EtapRollbackHistoryStatus {
        require(ID_PATTERN.matches(ownerId)) { "PLUGIN_OWNER_ID_INVALID" }
        val marker = File(directory, "$ownerId$REPLACEMENT_MARKER_SUFFIX")
        if (marker.exists()) {
            val committed = runCatching { marker.readText(Charsets.US_ASCII) == "COMMITTED" }.getOrDefault(false)
            return EtapRollbackHistoryStatus(
                if (committed) EtapReplacementState.COMMITTED_RECOVERY_REQUIRED else EtapReplacementState.RECOVERY_REQUIRED,
            )
        }
        val installed = File(directory, "$ownerId.etap")
        val digest = verifiedContentPin(installed) ?: return EtapRollbackHistoryStatus(EtapReplacementState.IDLE)
        val manifestId = runCatching { EtapPackageLoader.load(installed).manifest.id }.getOrNull()
            ?: return EtapRollbackHistoryStatus(EtapReplacementState.IDLE)
        return EtapRollbackHistoryStatus(EtapReplacementState.IDLE, runCatching {
            rollbackHistory.retained(ownerId, digest)?.selection?.takeIf { it.manifestId == manifestId }
        }.getOrNull())
    }

    @Synchronized
    fun rollback(selection: EtapRollbackSelection, onBegin: (String) -> Unit = {},
        onPublished: (LoadedEtapPackage) -> Unit, onRollback: (LoadedEtapPackage) -> Unit,
        onComplete: (String) -> Unit = {}, onUncertain: (String) -> Unit = {}): InstalledPackage {
        require(ID_PATTERN.matches(selection.ownerId)) { "PLUGIN_OWNER_ID_INVALID" }
        require(!File(directory, "${selection.ownerId}$REPLACEMENT_MARKER_SUFFIX").exists()) {
            "ETAP_REPLACEMENT_RECOVERY_REQUIRED"
        }
        val installed = File(directory, "${selection.ownerId}.etap")
        val currentDigest = requireNotNull(verifiedContentPin(installed)) { "ETAP_REPLACEMENT_TARGET_INVALID" }
        val entry = rollbackHistory.retained(selection.ownerId, currentDigest)
            ?: throw IllegalArgumentException("ETAP_ROLLBACK_VERSION_UNAVAILABLE")
        require(entry.selection == selection) { "ETAP_ROLLBACK_SELECTION_STALE" }
        val staged = File.createTempFile(".etap-rollback-", ".tmp", directory)
        try {
            staged.writeBytes(entry.bytes)
            val definition = EtapPackageLoader.load(staged)
            require(definition.manifest.id == selection.manifestId && definition.manifest.version == selection.version) {
                "ETAP_HISTORY_MANIFEST_MISMATCH"
            }
            require(EtapPackageLoader.load(installed).manifest.id == selection.manifestId) {
                "ETAP_HISTORY_MANIFEST_MISMATCH"
            }
            // replace() retains the currently installed version as history on commit.
            replace(staged.inputStream(), onBegin, onPublished, onRollback, onComplete, onUncertain,
                ownerId = selection.ownerId)
            return InstalledPackage(installed, definition, selection.ownerId)
        } finally {
            staged.delete()
        }
    }

    @Synchronized
    fun install(
        source: InputStream,
        ownerId: String? = null,
        beforePublish: (String) -> Unit = {},
    ): InstalledPackage {
        require(directory.isDirectory || directory.mkdirs()) { "ETAP_STORAGE_UNAVAILABLE" }
        val temporary = File.createTempFile(".etap-import-", ".tmp", directory)
        var pendingPin: File? = null
        try {
            copyBounded(source, temporary)
            val packageDefinition = EtapPackageLoader.load(temporary)
            val installationOwnerId = ownerId ?: packageDefinition.manifest.id
            require(ID_PATTERN.matches(installationOwnerId)) { "PLUGIN_OWNER_ID_INVALID" }
            val destination = File(directory, "$installationOwnerId.etap")
            require(!destination.exists()) { "ETAP_PACKAGE_ALREADY_INSTALLED" }
            beforePublish(installationOwnerId)
            // Pin the exact loader-validated bytes before publishing the package: a crash can
            // leave only a harmless orphan pin, never an installed package without its pin.
            val pin = pinFileFor(destination)
            pendingPin = pin
            writePin(pin, sha256Hex(temporary))
            Files.move(temporary.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE)
            pendingPin = null
            return InstalledPackage(destination, packageDefinition, installationOwnerId)
        } finally {
            temporary.delete()
            pendingPin?.let { pin -> runCatching { pin.delete() } }
        }
    }

    @Synchronized
    fun recoverInterruptedReplacements(beforeAcknowledge: (String) -> Unit = {}): Set<String> {
        if (!directory.isDirectory) return emptySet()
        val interrupted = mutableSetOf<String>()
        val files = listFiles() ?: error("ETAP_REPLACEMENT_RECOVERY_SCAN_FAILED")
        files.filter { it.name.endsWith(REPLACEMENT_MARKER_SUFFIX) }.forEach { marker ->
            val id = marker.name.removeSuffix(REPLACEMENT_MARKER_SUFFIX)
            if (!ID_PATTERN.matches(id)) return@forEach
            interrupted += id
            recoverReplacement(marker, id, committed = marker.readText(Charsets.US_ASCII) == "COMMITTED") {
                beforeAcknowledge(id)
            }
        }
        return interrupted
    }

    private fun recoverReplacement(
        marker: File,
        id: String,
        committed: Boolean,
        originalPin: String? = null,
        beforeAcknowledge: () -> Unit,
    ) {
        val destination = File(directory, "$id.etap")
        val pin = pinFileFor(destination)
        val backup = File(directory, "$id.etap.replace-backup")
        val backupPin = File(directory, "$id.etap.sha256.replace-backup")
        if (!committed) {
            if (backup.isFile) {
                if (destination.exists()) require(destination.delete())
                Files.move(backup.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE)
            }
            if (backupPin.isFile) {
                if (pin.exists()) require(pin.delete())
                Files.move(backupPin.toPath(), pin.toPath(), StandardCopyOption.ATOMIC_MOVE)
            }
        }
        val recoveredPin = verifiedContentPin(destination)
        check(recoveredPin != null && (originalPin == null || recoveredPin == originalPin)) {
            "ETAP_REPLACEMENT_RECOVERY_FAILED"
        }
        if (committed) rollbackHistory.publishPending(id, recoveredPin)
        else rollbackHistory.discardPending(id)
        beforeAcknowledge()
        if (backup.exists()) require(backup.delete())
        if (backupPin.exists()) require(backupPin.delete())
        require(deleteFile(marker))
    }

    @Synchronized
    fun replace(
        source: InputStream,
        onBegin: (String) -> Unit = {},
        onPublished: (LoadedEtapPackage) -> Unit,
        onRollback: (LoadedEtapPackage) -> Unit,
        onComplete: (String) -> Unit = {},
        onUncertain: (String) -> Unit = {},
        beforeBegin: (LoadedEtapPackage, String, LoadedEtapPackage, String) -> Unit = { _, _, _, _ -> },
        ownerId: String? = null,
    ): InstalledPackage {
        require(directory.isDirectory || directory.mkdirs()) { "ETAP_STORAGE_UNAVAILABLE" }
        val staged = File.createTempFile(".etap-import-", ".tmp", directory)
        try {
            copyBounded(source, staged)
            val definition = EtapPackageLoader.load(staged)
            val implementationId = definition.manifest.id
            val id = ownerId ?: implementationId
            require(ID_PATTERN.matches(id)) { "PLUGIN_OWNER_ID_INVALID" }
            val transactionMarker = File(directory, "$id$REPLACEMENT_MARKER_SUFFIX")
            require(!transactionMarker.exists()) { "ETAP_REPLACEMENT_RECOVERY_REQUIRED" }
            val destination = File(directory, "$id.etap")
            val originalPin = requireNotNull(verifiedContentPin(destination)) { "ETAP_REPLACEMENT_TARGET_INVALID" }
            val previousDefinition = EtapPackageLoader.load(destination)
            require(previousDefinition.manifest.id == implementationId) { "ETAP_REPLACEMENT_ID_MISMATCH" }
            require(definition.manifest.id == previousDefinition.manifest.id) { "ETAP_REPLACEMENT_ID_MISMATCH" }
            val pin = pinFileFor(destination)
            val backup = File(directory, "$id.etap.replace-backup")
            val backupPin = File(directory, "$id.etap.sha256.replace-backup")
            require(!backup.exists() && !backupPin.exists()) { "ETAP_REPLACEMENT_RECOVERY_REQUIRED" }
            beforeBegin(previousDefinition, originalPin, definition, sha256Hex(staged))
            rollbackHistory.stage(id, previousDefinition.manifest.version, originalPin, sha256Hex(staged), destination)
            try {
                onBegin(id)
            } catch (failure: Throwable) {
                rollbackHistory.discardPending(id)
                throw failure
            }
            var transactionStarted = false
            var callbackStarted = false
            try {
                transactionMarker.writeText("$id\\n", Charsets.US_ASCII)
                transactionStarted = true
                Files.move(destination.toPath(), backup.toPath(), StandardCopyOption.ATOMIC_MOVE)
                Files.move(pin.toPath(), backupPin.toPath(), StandardCopyOption.ATOMIC_MOVE)
                writePin(pin, sha256Hex(staged))
                Files.move(staged.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE)
                require(verifyContent(destination)) { "ETAP_REPLACEMENT_PIN_FAILED" }
                callbackStarted = true
                onPublished(definition)
                transactionMarker.writeText("COMMITTED", Charsets.US_ASCII)
            } catch (failure: Throwable) {
                if (transactionStarted) {
                    // Leave marker and pin the id in this process unless disk + Host rollback
                    // and marker cleanup all complete successfully.
                    try {
                        recoverReplacement(transactionMarker, id, committed = false, originalPin = originalPin) {
                            if (callbackStarted) onRollback(previousDefinition)
                        }
                        onComplete(id)
                    } catch (rollbackFailure: Throwable) {
                        if (rollbackFailure !== failure) failure.addSuppressed(rollbackFailure)
                        runCatching { onUncertain(id) }.exceptionOrNull()?.let(failure::addSuppressed)
                    }
                } else {
                    runCatching { rollbackHistory.discardPending(id) }.exceptionOrNull()?.let(failure::addSuppressed)
                    runCatching { onUncertain(id) }.exceptionOrNull()?.let(failure::addSuppressed)
                }
                throw failure
            }
            try {
                rollbackHistory.publishPending(id, requireNotNull(verifiedContentPin(destination)))
                require(backup.delete()) { "ETAP_REPLACEMENT_BACKUP_CLEANUP_FAILED" }
                require(backupPin.delete()) { "ETAP_REPLACEMENT_BACKUP_CLEANUP_FAILED" }
                require(deleteFile(transactionMarker)) { "ETAP_REPLACEMENT_MARKER_CLEANUP_FAILED" }
                onComplete(id)
            } catch (cleanupFailure: Throwable) {
                runCatching { onUncertain(id) }.exceptionOrNull()?.let(cleanupFailure::addSuppressed)
                throw cleanupFailure
            }
            return InstalledPackage(destination, definition, id)
        } finally {
            staged.delete()
        }
    }

    fun installedPackages(): List<File> {
        if (!directory.isDirectory) return emptyList()
        val root = directory.canonicalFile
        return directory.listFiles()
            .orEmpty()
            .filter { file ->
                file.extension == "etap" && file.isFile && file.canonicalFile.parentFile == root
            }
            .sortedBy(File::getName)
    }

    /**
     * Verifies that [file] still matches the app-private SHA-256 content pin recorded at install.
     * Missing, unreadable, malformed, oversized or mismatched inputs return false so callers fail
     * closed. This is a local integrity binding only; it makes no statement about publisher signatures.
     */
    @Synchronized
    fun verifyContent(file: File): Boolean = verifiedContentPin(file) != null

    @Synchronized
    fun replacementSnapshot(ownerId: String, archiveBytes: ByteArray): EtapReplacementSnapshot {
        require(ID_PATTERN.matches(ownerId)) { "PLUGIN_OWNER_ID_INVALID" }
        require(archiveBytes.size.toLong() in 1..EtapPackageLoader.MAX_ARCHIVE_BYTES) {
            "ETAP_ARCHIVE_SIZE_INVALID"
        }
        val staged = File.createTempFile(".etap-preflight-", ".tmp", directory)
        try {
            staged.writeBytes(archiveBytes)
            val candidate = EtapPackageLoader.load(staged)
            val installedFile = File(directory, "$ownerId.etap")
            val installedDigest = requireNotNull(verifiedContentPin(installedFile)) {
                "ETAP_REPLACEMENT_TARGET_INVALID"
            }
            val installed = EtapPackageLoader.load(installedFile)
            require(candidate.manifest.id == installed.manifest.id) { "ETAP_UPDATE_MANIFEST_ID_MISMATCH" }
            return EtapReplacementSnapshot(
                installed = installed,
                installedArchiveSha256 = installedDigest,
                candidate = candidate,
                candidateArchiveSha256 = sha256Hex(staged),
            )
        } finally {
            staged.delete()
        }
    }

    private fun verifiedContentPin(file: File): String? {
        require(file.canonicalFile.parentFile == directory.canonicalFile) { "ETAP_STORAGE_PATH_INVALID" }
        // Bound both inputs before reading any bytes: an oversized replacement package or pin
        // must fail closed instead of stalling startup with unbounded hashing/reads.
        if (!file.isFile || file.length() !in 1L..EtapPackageLoader.MAX_ARCHIVE_BYTES) return null
        val pin = pinFileFor(file)
        if (!pin.isFile || pin.length() !in 1L..MAX_PIN_BYTES) return null
        val expected = runCatching { pin.readText(Charsets.US_ASCII).trim() }.getOrNull() ?: return null
        if (!PIN_PATTERN.matches(expected)) return null
        return expected.takeIf { sha256Hex(file) == it }
    }

    /**
     * Moves a package that failed pin verification out of the active package path so the same id
     * can be installed again, and drops the now meaningless pin. Bytes are kept as `.rejected`
     * (one slot per id) and are never scanned or registered again.
     */
    @Synchronized
    fun quarantine(file: File, beforeMove: (String) -> Unit = {}): File {
        require(file.canonicalFile.parentFile == directory.canonicalFile) { "ETAP_STORAGE_PATH_INVALID" }
        val rejected = File(directory, "${file.name}.rejected")
        if (rejected.exists()) require(rejected.delete()) { "ETAP_PACKAGE_REMOVE_FAILED" }
        beforeMove(file.nameWithoutExtension)
        Files.move(file.toPath(), rejected.toPath(), StandardCopyOption.ATOMIC_MOVE)
        deletePin(file)
        return rejected
    }

    @Synchronized
    fun remove(file: File) {
        require(file.canonicalFile.parentFile == directory.canonicalFile) { "ETAP_STORAGE_PATH_INVALID" }
        val pin = pinFileFor(file)
        if (!file.exists()) {
            deletePin(file)
            return
        }
        if (!pin.exists()) {
            require(deleteFile(file)) { "ETAP_PACKAGE_REMOVE_FAILED" }
            return
        }

        val stagedPin = File.createTempFile(".etap-remove-pin-", ".tmp", directory)
        var preserveStagedPin = false
        try {
            Files.copy(pin.toPath(), stagedPin.toPath(), StandardCopyOption.REPLACE_EXISTING)
            try {
                require(deleteFile(pin)) { "ETAP_PACKAGE_PIN_FAILED" }
                require(deleteFile(file)) { "ETAP_PACKAGE_REMOVE_FAILED" }
            } catch (failure: Throwable) {
                if (!pin.exists()) {
                    try {
                        Files.move(stagedPin.toPath(), pin.toPath(), StandardCopyOption.ATOMIC_MOVE)
                    } catch (restoreFailure: Throwable) {
                        preserveStagedPin = true
                        failure.addSuppressed(restoreFailure)
                    }
                }
                throw failure
            }
        } finally {
            if (!preserveStagedPin) Files.deleteIfExists(stagedPin.toPath())
        }
    }

    @Synchronized
    fun invalidUnregisteredPackageIds(registeredIds: Set<String>): List<String> {
        if (!directory.isDirectory) return emptyList()
        return installedPackages().mapNotNull { file ->
            val id = file.nameWithoutExtension
            if (id in registeredIds || !ID_PATTERN.matches(id) ||
                File(directory, "$id$REPLACEMENT_MARKER_SUFFIX").exists() || !verifyContent(file)
            ) return@mapNotNull null
            runCatching { EtapPackageLoader.load(file) }.exceptionOrNull()?.let { id }
        }
    }

    @Synchronized
    fun removeInvalidUnregisteredPackage(
        id: String,
        registeredIds: Set<String>,
        beforeRemove: (String) -> Unit = {},
    ): Boolean {
        require(ID_PATTERN.matches(id)) { "ETAP_PLUGIN_ID_INVALID" }
        require(id !in registeredIds) { "ETAP_PACKAGE_ALREADY_REGISTERED" }
        require(!File(directory, "$id$REPLACEMENT_MARKER_SUFFIX").exists()) {
            "ETAP_REPLACEMENT_RECOVERY_REQUIRED"
        }
        val packageFile = File(directory, "$id.etap")
        if (!packageFile.exists()) return false
        require(verifyContent(packageFile)) { "ETAP_PACKAGE_PIN_INVALID" }
        require(runCatching { EtapPackageLoader.load(packageFile) }.isFailure) {
            "ETAP_PACKAGE_NOT_INVALID"
        }
        beforeRemove(id)
        remove(packageFile)
        check(!packageFile.exists()) { "ETAP_PACKAGE_REMOVE_FAILED" }
        return true
    }

    @Synchronized
    fun removeById(id: String): Boolean {
        require(ID_PATTERN.matches(id)) { "ETAP_PLUGIN_ID_INVALID" }
        val packageFile = File(directory, "$id.etap")
        if (!packageFile.exists()) return false
        remove(packageFile)
        check(!packageFile.exists()) { "ETAP_PACKAGE_REMOVE_FAILED" }
        return true
    }

    @Synchronized
    fun removeByOwnerId(ownerId: String): Boolean {
        require(ID_PATTERN.matches(ownerId)) { "PLUGIN_OWNER_ID_INVALID" }
        val packageFile = File(directory, "$ownerId.etap")
        if (!packageFile.exists()) return false
        remove(packageFile)
        check(!packageFile.exists()) { "ETAP_PACKAGE_REMOVE_FAILED" }
        return true
    }

    private companion object {
        const val MAX_PIN_BYTES = 64L
        const val REPLACEMENT_MARKER_SUFFIX = ".replace-in-progress"
        val ID_PATTERN = Regex("^[a-z0-9][a-z0-9._-]{1,63}$")
        val PIN_PATTERN = Regex("^[0-9a-f]{64}$")
    }

    private fun pinFileFor(file: File): File = File(directory, "${file.name}.sha256")

    private fun writePin(pin: File, hex: String) {
        val temporary = File.createTempFile(".etap-pin-", ".tmp", directory)
        try {
            temporary.writeText(hex, Charsets.US_ASCII)
            if (pin.exists()) require(pin.delete()) { "ETAP_PACKAGE_PIN_FAILED" }
            Files.move(temporary.toPath(), pin.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } finally {
            temporary.delete()
        }
    }

    private fun deletePin(file: File) {
        val pin = pinFileFor(file)
        if (pin.exists()) require(pin.delete()) { "ETAP_PACKAGE_PIN_FAILED" }
    }

    private fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
    }

    private fun copyBounded(source: InputStream, destination: File) {
        source.use { input ->
            FileOutputStream(destination).use { output ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                var total = 0L
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    require(total <= EtapPackageLoader.MAX_ARCHIVE_BYTES) { "ETAP_ARCHIVE_SIZE_INVALID" }
                    output.write(buffer, 0, count)
                }
            }
        }
    }
}
