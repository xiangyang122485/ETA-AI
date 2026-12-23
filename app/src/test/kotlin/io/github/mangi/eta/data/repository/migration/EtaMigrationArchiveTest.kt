package io.github.mangi.eta.data.repository.migration

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class EtaMigrationArchiveTest {

    @Test
    fun roundTripsEntriesAndTreesWhileSkippingHiddenPaths() {
        val source = Files.createTempDirectory("migration-tree").toFile()
        try {
            File(source, "SKILL.md").writeText("# demo")
            File(source, "nested").mkdirs()
            File(source, "nested/data.bin").writeBytes(byteArrayOf(1, 2, 3))
            File(source, ".staging").mkdirs()
            File(source, ".staging/partial.json").writeText("half-written")

            val output = ByteArrayOutputStream()
            val treeBytes = EtaMigrationArchive.Writer(output).use { writer ->
                writer.putBytes("manifest.json", "{}".toByteArray())
                writer.putTree("files/skills", source)
            }
            assertEquals(6L + 3L, treeBytes)

            val packageFile = writeTempPackage(output.toByteArray())
            val target = Files.createTempDirectory("migration-target").toFile()
            try {
                EtaMigrationArchive.Reader(packageFile).use { reader ->
                    assertEquals("{}", reader.readBytes("manifest.json", 1024)!!.decodeToString())
                    assertNull(reader.readBytes("missing.json", 1024))
                    assertEquals(9L, reader.extractTree("files/skills", target))
                }
                assertEquals("# demo", File(target, "SKILL.md").readText())
                assertEquals(3, File(target, "nested/data.bin").readBytes().size)
                assertFalse(File(target, ".staging").exists())
            } finally {
                target.deleteRecursively()
            }
        } finally {
            source.deleteRecursively()
        }
    }

    @Test
    fun rejectsTraversalEntryWithoutWritingOutsideTarget() {
        val target = Files.createTempDirectory("migration-traversal").toFile()
        val escapeProbe = File(target.parentFile, "escape-${System.nanoTime()}.txt")
        var packageFile: File? = null
        try {
            val pkg = writeTempPackage(zipWithEntry("files/skills/../${escapeProbe.name}", "pwned"))
            packageFile = pkg
            val failure = assertThrows(EtaMigrationException::class.java) {
                EtaMigrationArchive.Reader(pkg).use { it.extractTree("files/skills", target) }
            }
            assertEquals("migration_package_corrupt", failure.code)
            assertFalse(escapeProbe.exists())
        } finally {
            target.deleteRecursively()
            packageFile?.delete()
        }
    }

    @Test
    fun rejectsUnsafeEntryNames() {
        val unsafe = listOf("", " ", "/abs/path", "a\\b", "a//b", "./a", "a/./b", "a/..", "../x", "bad\u0001name")
        unsafe.forEach { name ->
            val failure = assertThrows(EtaMigrationException::class.java) {
                EtaMigrationArchive.requireSafeName(name)
            }
            assertEquals("migration_package_corrupt", failure.code)
        }
        EtaMigrationArchive.requireSafeName("files/knowledge/documents.jsonl")
    }

    @Test
    fun enforcesByteCapOnRead() {
        val packageFile = writeTempPackage(zipWithEntry("extras.json", "0123456789"))
        try {
            EtaMigrationArchive.Reader(packageFile).use { reader ->
                val failure = assertThrows(EtaMigrationException::class.java) {
                    reader.readBytes("extras.json", 4)
                }
                assertEquals("migration_entry_too_large", failure.code)
            }
        } finally {
            packageFile.delete()
        }
    }

    @Test
    fun missingEntryExtractionReportsCorruptPackage() {
        val packageFile = writeTempPackage(zipWithEntry("manifest.json", "{}"))
        val target = File.createTempFile("migration-missing", ".bin")
        try {
            EtaMigrationArchive.Reader(packageFile).use { reader ->
                val failure = assertThrows(EtaMigrationException::class.java) {
                    reader.extractEntry("backup.json", target, 1024)
                }
                assertEquals("migration_package_corrupt", failure.code)
            }
            assertTrue(target.length() == 0L)
        } finally {
            packageFile.delete()
            target.delete()
        }
    }

    private fun zipWithEntry(name: String, content: String): ByteArray {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            zip.putNextEntry(ZipEntry(name))
            zip.write(content.toByteArray())
            zip.closeEntry()
        }
        return output.toByteArray()
    }

    private fun writeTempPackage(bytes: ByteArray): File =
        File.createTempFile("migration-package", ".zip").apply { writeBytes(bytes) }
}
