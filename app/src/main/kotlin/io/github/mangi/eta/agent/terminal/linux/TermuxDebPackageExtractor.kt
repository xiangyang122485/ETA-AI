package io.github.mangi.eta.agent.terminal.linux

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Paths
import org.apache.commons.compress.archivers.ar.ArArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.tukaani.xz.XZInputStream

/** Termux deb 是 ar 容器，payload 为 data.tar.xz；只取 aapt2 与 usr/lib 下的运行库。 */
internal fun extractTermuxDebPackage(
    archive: File,
    libraryDir: File,
    binaryTarget: File,
    remainingBytes: LongArray,
): Boolean {
    val links = mutableListOf<Pair<File, String>>()
    var dataMemberFound = false
    var extractedAny = false
    archive.inputStream().buffered().use { raw ->
        ArArchiveInputStream(raw).use { ar ->
            while (true) {
                val member = ar.nextEntry ?: break
                if (member.name.trimEnd('/') != "data.tar.xz") continue
                dataMemberFound = true
                TarArchiveInputStream(XZInputStream(ar, 64 * 1024)).use { tar ->
                    while (true) {
                        val entry = tar.nextEntry ?: break
                        val name = entry.name
                        val baseName = name.substringAfterLast('/')
                        when {
                            entry.isSymbolicLink -> {
                                if ("/usr/lib/" in name && isSafeTermuxLibraryName(baseName)) {
                                    links += File(libraryDir, baseName) to entry.linkName.substringAfterLast('/')
                                }
                            }
                            entry.isFile && name.endsWith("/usr/bin/aapt2") -> {
                                extractedAny =
                                    copyArchiveEntry(tar, entry.size, binaryTarget, remainingBytes) || extractedAny
                            }
                            entry.isFile && "/usr/lib/" in name && ".so" in baseName &&
                                isSafeTermuxLibraryName(baseName) -> {
                                extractedAny =
                                    copyArchiveEntry(tar, entry.size, File(libraryDir, baseName), remainingBytes) ||
                                        extractedAny
                            }
                        }
                    }
                }
                break
            }
        }
    }
    if (!dataMemberFound || !extractedAny) return false
    for ((target, linkName) in links) {
        try {
            Files.deleteIfExists(target.toPath())
            Files.createSymbolicLink(target.toPath(), Paths.get(linkName))
        } catch (_: IOException) {
            val source = File(target.parentFile, linkName)
            if (!source.isFile) return false
            source.copyTo(target, overwrite = true)
        }
    }
    return true
}

private fun isSafeTermuxLibraryName(name: String): Boolean =
    name.isNotEmpty() && name != "." && name != ".." && '\u0000' !in name && '/' !in name

private fun copyArchiveEntry(
    tar: TarArchiveInputStream,
    size: Long,
    target: File,
    remainingBytes: LongArray,
): Boolean {
    if (size <= 0 || size > remainingBytes[0]) return false
    remainingBytes[0] -= size
    target.parentFile?.mkdirs()
    target.outputStream().buffered().use { output ->
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var remaining = size
        while (remaining > 0) {
            val count = tar.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (count < 0) return false
            output.write(buffer, 0, count)
            remaining -= count
        }
    }
    return true
}
