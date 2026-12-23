package io.github.mangi.eta.agent.terminal

import java.io.File
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Gradle 发行包整包落盘：剥目录、拒绝越界、总大小封顶。 */
class RuntimeZipTreeExtractionTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun stripsLeadingDirectoryAndKeepsLayout() {
        val archive = zipOf(
            "gradle-8.14.3/bin/gradle" to "#!/bin/sh\n",
            "gradle-8.14.3/lib/gradle-launcher-8.14.3.jar" to "jar",
            "gradle-8.14.3/LICENSE" to "license",
        )
        val target = File(temporaryFolder.root, "gradle")

        val files = extractZipTree(archive, target, 1, listOf("bin/"), 1024L)

        assertEquals(3, files)
        assertEquals("#!/bin/sh\n", File(target, "bin/gradle").readText())
        assertEquals("jar", File(target, "lib/gradle-launcher-8.14.3.jar").readText())
        assertEquals("license", File(target, "LICENSE").readText())
        assertFalse(File(target, "gradle-8.14.3").exists())
    }

    @Test
    fun refusesEntriesThatEscapeTheTargetDirectory() {
        val archive = zipOf("gradle-8.14.3/../../evil.sh" to "bad")
        val target = File(temporaryFolder.root, "escape")

        assertThrows(IOException::class.java) {
            extractZipTree(archive, target, 1, listOf("bin/"), 1024L)
        }
        assertTrue(!target.exists() || target.list().isNullOrEmpty())
    }

    @Test
    fun enforcesTotalExtractedSize() {
        val archive = zipOf(
            "gradle-8.14.3/bin/gradle" to "aaa",
            "gradle-8.14.3/lib/big.jar" to "bbbb",
        )
        val target = File(temporaryFolder.root, "oversized")

        assertThrows(IOException::class.java) {
            extractZipTree(archive, target, 1, listOf("bin/"), 5L)
        }
        assertTrue(!target.exists() || target.list().isNullOrEmpty())
    }

    private fun zipOf(vararg entries: Pair<String, String>): File {
        val archive = temporaryFolder.newFile("tree-${entries.hashCode()}.zip")
        ZipOutputStream(archive.outputStream()).use { zip ->
            entries.forEach { (name, body) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(body.encodeToByteArray())
                zip.closeEntry()
            }
        }
        return archive
    }
}
