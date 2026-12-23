package io.github.mangi.eta.plugin

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EtapArchivePathBoundaryTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private data class ArchiveEntry(val name: String, val bytes: ByteArray)

    private fun manifest(tools: List<Pair<String, String>> = emptyList()): ByteArray {
        val root = JSONObject().put(
            "manifest",
            JSONObject()
                .put("id", "boundary.plugin")
                .put("name", "Boundary")
                .put("version", "1")
                .put("runtime", "JS")
                .put("capabilities", JSONArray(if (tools.isEmpty()) emptyList<String>() else listOf(PluginCapability.AGENT_TOOLS))),
        )
        if (tools.isNotEmpty()) {
            root.put("tools", JSONArray().apply {
                tools.forEachIndexed { index, (path, _) ->
                    val name = "echo$index"
                    put(
                        JSONObject()
                            .put("name", name)
                            .put("script", path)
                            .put("risk", PluginToolRisk.READ_ONLY.name)
                            .put(
                                "schema",
                                JSONObject().put("type", "function").put(
                                    "function",
                                    JSONObject().put("name", name).put(
                                        "parameters",
                                        JSONObject().put("type", "object"),
                                    ),
                                ),
                            ),
                    )
                }
            })
        }
        return root.toString().toByteArray(Charsets.UTF_8)
    }

    private fun archive(vararg entries: ArchiveEntry): File {
        val file = temporaryFolder.newFile("boundary-${System.nanoTime()}.etap")
        ZipOutputStream(FileOutputStream(file)).use { zip ->
            entries.forEach { (name, bytes) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return file
    }

    private fun validArchive(): File {
        val root = JSONObject()
            .put("manifest", JSONObject()
                .put("id", "boundary.plugin")
                .put("name", "Boundary")
                .put("version", "1")
                .put("runtime", "JS")
                .put("capabilities", JSONArray().put(PluginCapability.UI)))
            .put("features", JSONArray().put(JSONObject()
                .put("id", "boundary.feature")
                .put("title", "Boundary feature")
                .put("response", "Ready")))
        return archive(ArchiveEntry("manifest.json", root.toString().toByteArray(Charsets.UTF_8)))
    }

    private fun duplicateManifestArchive(): File {
        val original = validArchive().readBytes()
        val eocd = findSignature(original, 0x06054b50)
        val entryCount = u16(original, eocd + 10)
        val centralSize = u32(original, eocd + 12).toInt()
        val centralOffset = u32(original, eocd + 16).toInt()
        val firstCentralEntrySize = 46 + u16(original, centralOffset + 28) +
            u16(original, centralOffset + 30) + u16(original, centralOffset + 32)
        val duplicate = ByteArray(original.size + firstCentralEntrySize)
        original.copyInto(duplicate, 0, 0, eocd)
        original.copyInto(duplicate, eocd, centralOffset, centralOffset + firstCentralEntrySize)
        original.copyInto(duplicate, eocd + firstCentralEntrySize, eocd, original.size)
        val newEocd = eocd + firstCentralEntrySize
        put16(duplicate, newEocd + 8, entryCount + 1)
        put16(duplicate, newEocd + 10, entryCount + 1)
        put32(duplicate, newEocd + 12, centralSize + firstCentralEntrySize)
        val file = temporaryFolder.newFile("duplicate-manifest.etap")
        file.writeBytes(duplicate)
        return file
    }

    private fun storedArchive(entries: List<ArchiveEntry>): File {
        val bytes = ByteArrayOutputStream()
        val central = ByteArrayOutputStream()
        entries.forEach { entry ->
            val name = entry.name.toByteArray(Charsets.UTF_8)
            val crc = CRC32().apply { update(entry.bytes) }.value
            val localOffset = bytes.size()
            with(bytes) {
                write32(0x04034b50)
                write16(20); write16(0x800); write16(0)
                write16(0); write16(0)
                write32(crc); write32(entry.bytes.size.toLong()); write32(entry.bytes.size.toLong())
                write16(name.size); write16(0); write(name); write(entry.bytes)
            }
            with(central) {
                write32(0x02014b50)
                write16(20); write16(20); write16(0x800); write16(0)
                write16(0); write16(0)
                write32(crc); write32(entry.bytes.size.toLong()); write32(entry.bytes.size.toLong())
                write16(name.size); write16(0); write16(0); write16(0); write16(0)
                write32(0); write32(localOffset.toLong()); write(name)
            }
        }
        val centralOffset = bytes.size()
        bytes.write(central.toByteArray())
        with(bytes) {
            write32(0x06054b50); write16(0); write16(0)
            write16(entries.size); write16(entries.size)
            write32(central.size().toLong()); write32(centralOffset.toLong()); write16(0)
        }
        val file = temporaryFolder.newFile("expanded-${System.nanoTime()}.etap")
        file.writeBytes(bytes.toByteArray())
        return file
    }

    private fun assertRejected(file: File, expected: String) {
        val failure = runCatching { EtapPackageLoader.load(file) }.exceptionOrNull()
        assertEquals(expected, failure?.message)
    }

    @Test
    fun rejectsZipEntryTraversal() {
        val file = archive(
            ArchiveEntry("manifest.json", manifest()),
            ArchiveEntry("tools/../outside.js", "x".toByteArray()),
        )

        assertRejected(file, "ETAP_ENTRY_PATH_INVALID")
    }

    @Test
    fun rejectsDuplicateManifestEntries() {
        assertRejected(duplicateManifestArchive(), "ETAP_ENTRY_INVALID")
    }

    @Test
    fun acceptsExpandedContentWithinBudget() {
        val scripts: List<Pair<String, ByteArray>> = (0 until EtapPackageLoader.MAX_TOOLS).map { index ->
            "tools/script$index.js" to ByteArray(EtapPackageLoader.MAX_SCRIPT_BYTES) { 'x'.code.toByte() }
        }
        val manifestScripts = scripts.map { (path, _) -> path to "x" }
        val entries = listOf(ArchiveEntry("manifest.json", manifest(manifestScripts))) +
            scripts.map { (path, bytes) -> ArchiveEntry(path, bytes) }
        val archive = storedArchive(entries)

        assertTrue(archive.length() <= EtapPackageLoader.MAX_ARCHIVE_BYTES)
        assertEquals(EtapPackageLoader.MAX_TOOLS, EtapPackageLoader.load(archive).tools.size)
    }

    @Test
    fun rejectsMalformedUtf8() {
        assertTrue(runCatching {
            EtapPackageLoader.load(archive(ArchiveEntry("manifest.json", byteArrayOf(0xc3.toByte(), 0x28))))
        }.isFailure)
    }

    @Test
    fun rejectsNonFileAndOversizedArchives() {
        val directory = temporaryFolder.newFolder("not-an-archive")
        val oversized = temporaryFolder.newFile("oversized.etap")
        RandomAccessFile(oversized, "rw").use { it.setLength(EtapPackageLoader.MAX_ARCHIVE_BYTES + 1) }

        assertRejected(directory, "ETAP_ARCHIVE_SIZE_INVALID")
        assertRejected(oversized, "ETAP_ARCHIVE_SIZE_INVALID")
    }

    @Test
    fun failedImportCleansTemporaryFilesPinsAndDestination() {
        val directory = temporaryFolder.newFolder("failed-import-cleanup")
        val repository = EtapPackageRepository(directory)
        val destination = File(directory, "boundary.plugin.etap")
        val source = validArchive()

        val failure = runCatching {
            repository.install(source.inputStream()) {
                error("state publication failed")
            }
        }.exceptionOrNull()

        assertEquals("state publication failed", failure?.message)
        assertFalse(destination.exists())
        assertFalse(File(directory, "boundary.plugin.etap.sha256").exists())
        assertTrue(directory.listFiles().orEmpty().none {
            it.name.startsWith(".etap-import-") || it.name.startsWith(".etap-pin-")
        })
        assertTrue(directory.listFiles().orEmpty().isEmpty())
    }

    private fun findSignature(bytes: ByteArray, signature: Int): Int {
        for (offset in bytes.size - 22 downTo maxOf(0, bytes.size - 65_557)) {
            if (u32(bytes, offset) == signature.toLong()) return offset
        }
        error("ZIP end record missing")
    }

    private fun u16(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xff) or ((bytes[offset + 1].toInt() and 0xff) shl 8)

    private fun u32(bytes: ByteArray, offset: Int): Long =
        (u16(bytes, offset).toLong()) or (u16(bytes, offset + 2).toLong() shl 16)

    private fun put16(bytes: ByteArray, offset: Int, value: Int) {
        bytes[offset] = value.toByte()
        bytes[offset + 1] = (value ushr 8).toByte()
    }

    private fun put32(bytes: ByteArray, offset: Int, value: Int) {
        put16(bytes, offset, value)
        put16(bytes, offset + 2, value ushr 16)
    }

    private fun ByteArrayOutputStream.write16(value: Int) {
        write(value and 0xff)
        write((value ushr 8) and 0xff)
    }

    private fun ByteArrayOutputStream.write32(value: Long) {
        write16(value.toInt())
        write16((value ushr 16).toInt())
    }
}
