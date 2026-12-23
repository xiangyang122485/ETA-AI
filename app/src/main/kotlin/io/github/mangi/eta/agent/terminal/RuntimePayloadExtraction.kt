package io.github.mangi.eta.agent.terminal

import java.io.File
import java.io.IOException
import java.util.zip.ZipInputStream
import org.apache.commons.compress.archivers.ar.ArArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.tukaani.xz.XZInputStream

/**
 * Termux deb 是 ar 容器，payload 为 data.tar.xz；按后缀取单个文件（jar 或可执行文件）。
 * 成员路径带 Termux 前缀（`data/data/com.termux/files/usr/...`），所以只按尾部匹配。
 */
internal fun extractTermuxDebMember(
    archive: File,
    memberSuffix: String,
    target: File,
    maxBytes: Long,
): Boolean {
    require(memberSuffix.isNotBlank() && !memberSuffix.startsWith('/') && ".." !in memberSuffix.split('/'))
    var extracted = false
    try {
        archive.inputStream().buffered().use { raw ->
            ArArchiveInputStream(raw).use { ar ->
                while (true) {
                    val member = ar.nextEntry ?: break
                    if (member.name.trimEnd('/') != "data.tar.xz") continue
                    TarArchiveInputStream(XZInputStream(ar, 64 * 1024)).use { tar ->
                        while (true) {
                            val entry = tar.nextEntry ?: break
                            if (!entry.isFile) continue
                            val name = entry.name.removePrefix("./")
                            if (name != memberSuffix && !name.endsWith("/$memberSuffix")) continue
                            if (entry.size <= 0L || entry.size > maxBytes) {
                                throw IOException("deb member size ${entry.size} exceeds $maxBytes: $memberSuffix")
                            }
                            copyBounded(tar, entry.size, target)
                            extracted = true
                            break
                        }
                    }
                    break
                }
            }
        }
    } catch (throwable: Throwable) {
        target.delete()
        throw throwable
    }
    if (!extracted) target.delete()
    return extracted
}

/** 平台包里只有一个 android.jar；解包时按成员名取，大小在读取过程中设上限。 */
internal fun extractZipMember(
    archive: File,
    entryName: String,
    target: File,
    maxBytes: Long,
): Boolean {
    require(entryName.isNotBlank() && !entryName.startsWith('/') && ".." !in entryName.split('/'))
    var extracted = false
    try {
        ZipInputStream(archive.inputStream().buffered()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (entry.isDirectory || entry.name != entryName) continue
                if (entry.size > maxBytes) {
                    throw IOException("zip member size ${entry.size} exceeds $maxBytes: $entryName")
                }
                target.parentFile?.mkdirs()
                target.outputStream().buffered().use { output ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    var total = 0L
                    while (true) {
                        val count = zip.read(buffer)
                        if (count < 0) break
                        total += count
                        if (total > maxBytes) {
                            throw IOException("zip member exceeds $maxBytes: $entryName")
                        }
                        output.write(buffer, 0, count)
                    }
                }
                extracted = true
                break
            }
        }
    } catch (throwable: Throwable) {
        target.delete()
        throw throwable
    }
    if (!extracted) target.delete()
    return extracted
}

/**
 * 整包 zip（如 Gradle 发行包）：剥掉前 [stripComponents] 层目录后原样落盘。
 * zip 不保证保留权限位，命中 [executablePrefixes] 的相对路径补上可执行位。
 * 返回解出的文件数，供调用方判断归档是否为空。
 */
internal fun extractZipTree(
    archive: File,
    targetDir: File,
    stripComponents: Int,
    executablePrefixes: List<String>,
    maxTotalBytes: Long,
): Int {
    var extracted = 0
    var total = 0L
    try {
        ZipInputStream(archive.inputStream().buffered()).use { zip ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val entry = zip.nextEntry ?: break
                val relative = stripZipPrefix(entry.name, stripComponents) ?: continue
                if (entry.isDirectory) {
                    File(targetDir, relative).mkdirs()
                    continue
                }
                val target = File(targetDir, relative)
                target.parentFile?.mkdirs()
                target.outputStream().buffered().use { output ->
                    while (true) {
                        val count = zip.read(buffer)
                        if (count < 0) break
                        total += count
                        if (total > maxTotalBytes) {
                            throw IOException("zip tree exceeds $maxTotalBytes bytes at $relative")
                        }
                        output.write(buffer, 0, count)
                    }
                }
                if (executablePrefixes.any { relative.startsWith(it) } && !target.setExecutable(true, false)) {
                    throw IOException("zip member not executable: $relative")
                }
                extracted++
            }
        }
    } catch (throwable: Throwable) {
        targetDir.deleteRecursively()
        throw throwable
    }
    return extracted
}

/** 剥掉前 N 层目录；不足 N 层的条目返回 null。绝对路径与 `..` 直接拒绝。 */
private fun stripZipPrefix(name: String, stripComponents: Int): String? {
    require(stripComponents >= 0)
    val parts = name.replace('\\', '/').trimEnd('/').split('/')
    if (parts.any { it == ".." }) throw IOException("zip entry escapes target: $name")
    val rest = parts.drop(stripComponents)
    if (rest.isEmpty() || rest.any { it.isEmpty() || it == "." }) return null
    return rest.joinToString("/")
}

private fun copyBounded(source: TarArchiveInputStream, size: Long, target: File) {
    target.parentFile?.mkdirs()
    target.outputStream().buffered().use { output ->
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var remaining = size
        while (remaining > 0) {
            val count = source.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (count < 0) throw IOException("truncated archive member: $target")
            output.write(buffer, 0, count)
            remaining -= count
        }
    }
}
