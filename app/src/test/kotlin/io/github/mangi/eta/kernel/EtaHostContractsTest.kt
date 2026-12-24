package io.github.mangi.eta.kernel

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EtaHostContractsTest {
    private fun tempRoot(): File = Files.createTempDirectory("eta-host-storage-test").toFile()

    @Test
    fun storageIsIsolatedByOwnerAndSupportsCrud() {
        val root = tempRoot()
        try {
            val storage = EtaScopedStorageService(root)
            assertTrue(storage.write("plugin.one", "notes/a.txt", "hello".toByteArray()))
            assertTrue(storage.write("plugin.two", "notes/a.txt", "other".toByteArray()))
            assertArrayEquals("hello".toByteArray(), storage.read("plugin.one", "notes/a.txt"))
            assertArrayEquals("other".toByteArray(), storage.read("plugin.two", "notes/a.txt"))
            assertEquals(listOf("notes/a.txt"), storage.list("plugin.one"))
            assertTrue(storage.delete("plugin.one", "notes/a.txt"))
            assertNull(storage.read("plugin.one", "notes/a.txt"))
            assertArrayEquals("other".toByteArray(), storage.read("plugin.two", "notes/a.txt"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun storageRejectsTraversalOversizeAndInvalidOwner() {
        val root = tempRoot()
        try {
            val storage = EtaScopedStorageService(root, maxFileBytes = 8)
            assertFalse(storage.write("plugin.one", "../escape.txt", byteArrayOf(1)))
            assertNull(storage.read("plugin.one", "../../etc/passwd"))
            assertFalse(storage.write("Bad Owner", "a.txt", byteArrayOf(1)))
            assertFalse(storage.write("plugin.one", "big.bin", ByteArray(9)))
            assertNull(storage.read("plugin.one", "big.bin"))
            assertFalse(storage.write("plugin.one", "ok.txt", ByteArray(9)))
            assertTrue(storage.write("plugin.one", "ok.txt", ByteArray(8)))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun hostServiceKeysStayInSyncWithVocabulary() {
        assertEquals(EtaHostServices.HOST_INFO, EtaHostServiceKeys.HOST_INFO.id)
        assertEquals(EtaHostServices.SKILLS, EtaHostServiceKeys.SKILLS.id)
        assertEquals(EtaHostServices.STORAGE, EtaHostServiceKeys.STORAGE.id)
        assertEquals(EtaHostServices.EVENTS, EtaHostServiceKeys.EVENTS.id)
        assertTrue(EtaHostServices.all.containsAll(EtaHostServices.requiredRoles))
    }
}