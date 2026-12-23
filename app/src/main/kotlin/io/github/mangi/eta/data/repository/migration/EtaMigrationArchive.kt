package io.github.mangi.eta.data.repository.migration

import java.io.BufferedOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** 迁移包的 ZIP 读写：入口名统一校验，解包时拒绝路径穿越并统计真实体积。 */
internal object EtaMigrationArchive {

    class Writer(output: OutputStream) : AutoCloseable {
        private val zip = ZipOutputStream(BufferedOutputStream(output))
        private var closed = false

        fun putBytes(name: String, bytes: ByteArray) {
            requireSafeName(name)
            zip.putNextEntry(ZipEntry(name))
            zip.write(bytes)
            zip.closeEntry()
        }

        fun putFile(name: String, file: File) {
            requireSafeName(name)
            zip.putNextEntry(ZipEntry(name))
            file.inputStream().buffered().use { it.copyTo(zip) }
            zip.closeEntry()
        }

        /** 递归打包目录；符号链接与隐藏文件（安装器暂存、恢复日志）一律跳过。 */
        fun putTree(prefix: String, dir: File, exclude: (File) -> Boolean = { false }): Long {
            if (!dir.isDirectory) return 0L
            var bytes = 0L
            val rootPath = dir.toPath()
            dir.walkTopDown().forEach { file ->
                if (Files.isSymbolicLink(file.toPath())) return@forEach
                if (exclude(file)) return@forEach
                if (!file.isFile) return@forEach
                val relative = rootPath.relativize(file.toPath()).toString().replace(File.separatorChar, '/')
                // 隐藏目录（安装器暂存、恢复日志）整棵跳过，避免把半成品装进包里。
                if (relative.split('/').any { it.startsWith(".") }) return@forEach
                val name = prefix.trimEnd('/') + "/" + relative
                putFile(name, file)
                bytes += file.length()
            }
            return bytes
        }

        override fun close() {
            if (closed) return
            closed = true
            zip.finish()
            zip.flush()
        }
    }

    class Reader(file: File) : AutoCloseable {
        private val zip = ZipFile(file)
        private var extractedBytes = 0L

        fun readBytes(name: String, maxBytes: Long): ByteArray? {
            val entry = zip.getEntry(name) ?: return null
            if (entry.isDirectory) return null
            if (entry.size > maxBytes) throw tooLarge(name)
            return zip.getInputStream(entry).use { input ->
                readBounded(input, maxBytes, name)
            }
        }

        /** 把 `files/` 下某个子树解到 [targetRoot]；返回解出的字节数。 */
        fun extractTree(prefix: String, targetRoot: File): Long {
            val normalized = prefix.trimEnd('/') + "/"
            var bytes = 0L
            val rootPath = targetRoot.canonicalFile.toPath()
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                if (entry.isDirectory) continue
                if (!entry.name.startsWith(normalized)) continue
                requireSafeName(entry.name)
                val relative = entry.name.removePrefix(normalized)
                if (relative.isBlank()) continue
                val target = File(targetRoot, relative).canonicalFile
                if (!target.toPath().startsWith(rootPath)) throw corruptPath(entry.name)
                if (!target.parentFile!!.isDirectory && !target.parentFile!!.mkdirs()) {
                    throw EtaMigrationException("migration_extract_failed", "无法创建解包目录")
                }
                if (entry.size > EtaMigrationFormat.MAX_ENTRY_BYTES) throw tooLarge(entry.name)
                zip.getInputStream(entry).use { input ->
                    target.outputStream().buffered().use { output ->
                        bytes += copyBounded(input, output, entry.name)
                    }
                }
            }
            return bytes
        }

        fun contains(name: String): Boolean = zip.getEntry(name) != null

        fun extractEntry(name: String, target: File, maxBytes: Long) {
            val entry = zip.getEntry(name)
                ?: throw EtaMigrationException("migration_package_corrupt", "迁移包缺少 $name")
            if (entry.isDirectory) throw EtaMigrationException("migration_package_corrupt", "迁移包缺少 $name")
            if (entry.size > maxBytes) throw tooLarge(name)
            target.parentFile?.let { if (!it.isDirectory && !it.mkdirs()) throw EtaMigrationException("migration_extract_failed", "无法创建解包目录") }
            zip.getInputStream(entry).use { input ->
                target.outputStream().buffered().use { output -> copyBounded(input, output, name) }
            }
        }

        override fun close() = zip.close()

        private fun copyBounded(input: InputStream, output: OutputStream, name: String): Long {
            val buffer = ByteArray(64 * 1024)
            var copied = 0L
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                copied += read
                extractedBytes += read
                if (copied > EtaMigrationFormat.MAX_ENTRY_BYTES) throw tooLarge(name)
                if (extractedBytes > EtaMigrationFormat.MAX_PACKAGE_BYTES) {
                    throw EtaMigrationException("migration_package_too_large", "迁移包解包后超过大小上限")
                }
                output.write(buffer, 0, read)
            }
            return copied
        }

        private fun readBounded(input: InputStream, maxBytes: Long, name: String): ByteArray {
            val output = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(64 * 1024)
            var total = 0L
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                if (total > maxBytes) throw tooLarge(name)
                output.write(buffer, 0, read)
            }
            return output.toByteArray()
        }

        private fun tooLarge(name: String) =
            EtaMigrationException("migration_entry_too_large", "迁移包里的 $name 超过大小上限")

        private fun corruptPath(name: String) =
            EtaMigrationException("migration_package_corrupt", "迁移包里的路径无效：$name")
    }

    fun requireSafeName(name: String) {
        val invalid = name.isBlank() || name.startsWith("/") || name.contains('\\') ||
            name.any { it.code < 0x20 } ||
            name.split('/').any { it.isEmpty() || it == "." || it == ".." }
        if (invalid) throw EtaMigrationException("migration_package_corrupt", "迁移包里的路径无效：$name")
    }
}
