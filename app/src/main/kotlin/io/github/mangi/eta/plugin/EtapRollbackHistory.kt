package io.github.mangi.eta.plugin

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest
import java.util.UUID

/** A confirmation token for one exact retained archive and the installation it would replace. */
internal data class EtapRollbackSelection(
    val manifestId: String,
    val version: String,
    val digest: String,
    val installedDigest: String,
    val revision: String,
    val ownerId: String = manifestId,
)

internal enum class EtapReplacementState { IDLE, RECOVERY_REQUIRED, COMMITTED_RECOVERY_REQUIRED }

internal data class EtapRollbackHistoryStatus(
    val replacementState: EtapReplacementState,
    val retained: EtapRollbackSelection? = null,
)

internal class EtapRollbackRecoveryRequired(
    val replacementState: EtapReplacementState,
    cause: Exception,
) : IllegalStateException("ETAP_ROLLBACK_${replacementState.name}", cause)

/**
 * One local, app-private archive per manifest ID. No grants, config, or publisher trust are stored.
 * The existing replacement marker is the sole commit decision. The pending slot must never be
 * offered to callers; committed recovery can promote it repeatedly without changing the selection.
 * All operations are serialized by EtapPackageRepository.
 */
internal class EtapRollbackHistory(private val directory: File) {
    private fun slot(ownerId: String) = File(directory, "$ownerId.rollback-history")
    private fun pending(ownerId: String) = File(directory, "$ownerId.rollback-pending")

    fun reset(id: String) {
        Files.deleteIfExists(pending(id).toPath())
        Files.deleteIfExists(slot(id).toPath())
    }

    fun stage(id: String, version: String, previousDigest: String, nextDigest: String, previous: File) {
        discardPending(id)
        if (previousDigest == nextDigest) return
        val archive = DataInputStream(previous.inputStream()).use { input ->
            readArchive(input, previous.length(), previousDigest)
        }
        val versionBytes = version.toByteArray(Charsets.UTF_8)
        require(versionBytes.size in 1..EtapPackageLoader.MAX_MANIFEST_BYTES) { "ETAP_HISTORY_VERSION_INVALID" }
        val temporary = File.createTempFile(".etap-history-", ".tmp", directory)
        try {
            DataOutputStream(temporary.outputStream().buffered()).use { output ->
                output.writeInt(FORMAT)
                output.writeUTF(UUID.randomUUID().toString())
                output.writeUTF(previousDigest)
                output.writeUTF(nextDigest)
                output.writeInt(versionBytes.size)
                output.write(versionBytes)
                output.writeInt(archive.size)
                output.write(archive)
            }
            Files.move(temporary.toPath(), pending(id).toPath(), ATOMIC_MOVE)
        } finally {
            temporary.delete()
        }
    }

    fun stageBytes(id: String, version: String, installedDigest: String, retainedDigest: String, archive: ByteArray) {
        require(archive.size in 1..EtapPackageLoader.MAX_ARCHIVE_BYTES.toInt()) { "ETAP_HISTORY_ARCHIVE_SIZE_INVALID" }
        require(digest(archive) == retainedDigest) { "ETAP_HISTORY_DIGEST_MISMATCH" }
        discardPending(id)
        val versionBytes = version.toByteArray(Charsets.UTF_8)
        require(versionBytes.size in 1..EtapPackageLoader.MAX_MANIFEST_BYTES) { "ETAP_HISTORY_VERSION_INVALID" }
        val temporary = File.createTempFile(".etap-history-", ".tmp", directory)
        try {
            DataOutputStream(temporary.outputStream().buffered()).use { output ->
                output.writeInt(FORMAT)
                output.writeUTF(UUID.randomUUID().toString())
                output.writeUTF(retainedDigest)
                output.writeUTF(installedDigest)
                output.writeInt(versionBytes.size)
                output.write(versionBytes)
                output.writeInt(archive.size)
                output.write(archive)
            }
            Files.move(temporary.toPath(), pending(id).toPath(), ATOMIC_MOVE)
        } finally {
            temporary.delete()
        }
    }

    fun discardPending(id: String) {
        Files.deleteIfExists(pending(id).toPath())
    }

    fun publishPending(id: String, installedDigest: String) {
        val candidate = pending(id)
        if (!Files.exists(candidate.toPath(), NOFOLLOW_LINKS)) return // legacy or already finalized
        read(candidate, id, installedDigest)
        Files.move(candidate.toPath(), slot(id).toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
    }

    fun retained(id: String, installedDigest: String): Entry? {
        val file = slot(id)
        if (!Files.exists(file.toPath(), NOFOLLOW_LINKS)) return null
        return read(file, id, installedDigest)
    }

    private fun read(file: File, id: String, installedDigest: String): Entry {
        require(Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)) { "ETAP_HISTORY_PATH_INVALID" }
        return DataInputStream(file.inputStream().buffered()).use { input ->
            require(input.readInt() == FORMAT) { "ETAP_HISTORY_FORMAT_INVALID" }
            val revision = input.readUTF()
            val digest = input.readUTF()
            val boundDigest = input.readUTF()
            require(boundDigest == installedDigest && DIGEST.matches(digest) && digest != boundDigest &&
                REVISION.matches(revision)) { "ETAP_HISTORY_BINDING_INVALID" }
            val versionSize = input.readInt()
            require(versionSize in 1..EtapPackageLoader.MAX_MANIFEST_BYTES) { "ETAP_HISTORY_VERSION_INVALID" }
            val version = ByteArray(versionSize).also { input.readFully(it) }.toString(Charsets.UTF_8)
            require(version.isNotBlank()) { "ETAP_HISTORY_VERSION_INVALID" }
            val bytes = readArchive(input, input.readInt().toLong(), digest)
            val temporaryArchive = File.createTempFile(".etap-history-check-", ".tmp", directory)
            val manifestId = try {
                temporaryArchive.writeBytes(bytes)
                EtapPackageLoader.load(temporaryArchive).manifest.id
            } finally {
                temporaryArchive.delete()
            }
            Entry(EtapRollbackSelection(manifestId, version, digest, boundDigest, revision, ownerId = id), bytes)
        }
    }

    private fun readArchive(input: DataInputStream, size: Long, digest: String): ByteArray {
        require(size in 1..EtapPackageLoader.MAX_ARCHIVE_BYTES) { "ETAP_HISTORY_ARCHIVE_SIZE_INVALID" }
        val bytes = ByteArray(size.toInt()).also { input.readFully(it) }
        require(input.read() == -1) { "ETAP_HISTORY_ARCHIVE_SIZE_INVALID" }
        require(digest(bytes) == digest) { "ETAP_HISTORY_DIGEST_MISMATCH" }
        return bytes
    }

    private fun digest(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") {
        "%02x".format(it.toInt() and 0xff)
    }

    data class Entry(val selection: EtapRollbackSelection, val bytes: ByteArray)

    private companion object {
        const val FORMAT = 0x45544831 // ETH1
        val DIGEST = Regex("[0-9a-f]{64}")
        val REVISION = Regex("[0-9a-f-]{36}")
    }
}
