package io.github.mangi.eta.agent.frida

import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 重写后的 APK 必须能被系统直接 mmap：需要未压缩的条目要 16 KB 对齐（同时覆盖 4 KB 页设备），
 * 条目名要么全是 ASCII、要么本地头与中央目录都声明 UTF-8，两处标记不一致时部分解压器会拒绝或乱码。
 */
class FridaApkZipTest {

    @Test
    fun rewriteAlignsStoredEntriesAndKeepsUtf8FlagConsistent() {
        val dir = Files.createTempDirectory("frida-apk-zip").toFile()
        try {
            val source = File(dir, "source.apk")
            buildSource(source)
            val gadget = File(dir, "libgadget.so").apply { writeBytes(ByteArray(200_000) { 5 }) }
            val injected = File(dir, "injected.apk")

            val report = FridaApkZip.rewrite(
                source = source,
                target = injected,
                additions = listOf(
                    FridaApkZip.BytesAddition("classes2.dex", stored = true, data = ByteArray(1_960) { 6 }),
                    FridaApkZip.FileAddition("lib/arm64-v8a/libgadget.so", stored = true, file = gadget),
                ),
            )

            assertEquals("签名文件被剥掉，其余源条目保留", 5, report.keptEntries)
            assertEquals("META-INF 下只有一份签名", 1, report.droppedEntries)
            assertEquals("resources.arsc 与两份 dex、一份 so 都要转成未压缩", 3, report.storedConverted)
            assertEquals(2, report.addedEntries)

            val records = centralRecords(injected)
            assertEquals(7, records.size)
            assertTrue("签名文件不许出现在成品里", records.none { it.name.startsWith("META-INF/") })
            assertNotNull("新增 dex 要写进去", records.firstOrNull { it.name == "classes2.dex" })
            assertNotNull("新增 so 要写进去", records.firstOrNull { it.name == "lib/arm64-v8a/libgadget.so" })

            for (record in records) {
                assertEquals("中央目录必须声明 UTF-8：${record.name}", UTF8_FLAG, record.flags and UTF8_FLAG)
                val (localFlags, dataOffset) = localHeader(injected, record)
                assertEquals("本地头必须与中央目录一致：${record.name}", UTF8_FLAG, localFlags and UTF8_FLAG)
                if (FridaApkZip.requiresStored(record.name)) {
                    assertEquals("${record.name} 必须未压缩", 0, record.method)
                    assertEquals("${record.name} 的数据起点必须按 16 KB 对齐", 0, dataOffset % 16384)
                }
            }

            ZipFile(injected).use { zip ->
                assertEquals(1_960, zip.getEntry("classes2.dex").size)
                assertEquals(200_000, zip.getEntry("lib/arm64-v8a/libgadget.so").size)
                val text = zip.getInputStream(zip.getEntry("assets/说明.txt")).use { it.readBytes().decodeToString() }
                assertEquals("非 ASCII 条目名与内容都要原样读回", "hello", text)
                val manifest = zip.getInputStream(zip.getEntry("AndroidManifest.xml")).use { it.readBytes() }
                assertEquals("压缩条目按原字节搬运", 4096, manifest.size)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun buildSource(source: File) {
        ZipOutputStream(FileOutputStream(source)).use { zip ->
            fun add(name: String, data: ByteArray) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(data)
                zip.closeEntry()
            }
            add("META-INF/CERT.RSA", "signature".toByteArray())
            add("AndroidManifest.xml", ByteArray(4096) { 1 })
            add("resources.arsc", ByteArray(8192) { 2 })
            add("lib/arm64-v8a/libfoo.so", ByteArray(70_000) { 3 })
            add("classes.dex", ByteArray(3_000) { 4 })
            add("assets/说明.txt", "hello".toByteArray())
        }
    }

    private class Central(
        val name: String,
        val flags: Int,
        val method: Int,
        val localOffset: Int,
    )

    private fun centralRecords(file: File): List<Central> {
        val bytes = file.readBytes()
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var end = -1
        for (position in bytes.size - 22 downTo maxOf(0, bytes.size - 22 - 0xFFFF)) {
            if (buffer.getInt(position) == END_OF_CENTRAL) {
                end = position
                break
            }
        }
        assertTrue("成品必须带中央目录结尾", end >= 0)
        val count = buffer.getShort(end + 10).toInt() and 0xFFFF
        val records = ArrayList<Central>(count)
        var position = buffer.getInt(end + 16)
        repeat(count) {
            assertEquals("中央目录条目头", CENTRAL_HEADER, buffer.getInt(position))
            val flags = buffer.getShort(position + 8).toInt() and 0xFFFF
            val method = buffer.getShort(position + 10).toInt() and 0xFFFF
            val nameLength = buffer.getShort(position + 28).toInt() and 0xFFFF
            val extraLength = buffer.getShort(position + 30).toInt() and 0xFFFF
            val commentLength = buffer.getShort(position + 32).toInt() and 0xFFFF
            val localOffset = buffer.getInt(position + 42)
            val name = String(bytes, position + 46, nameLength, Charsets.UTF_8)
            records += Central(name, flags, method, localOffset)
            position += 46 + nameLength + extraLength + commentLength
        }
        return records
    }

    private fun localHeader(file: File, record: Central): Pair<Int, Int> {
        val bytes = file.readBytes()
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals("本地条目头：${record.name}", LOCAL_HEADER, buffer.getInt(record.localOffset))
        val flags = buffer.getShort(record.localOffset + 6).toInt() and 0xFFFF
        val nameLength = buffer.getShort(record.localOffset + 26).toInt() and 0xFFFF
        val extraLength = buffer.getShort(record.localOffset + 28).toInt() and 0xFFFF
        return flags to (record.localOffset + 30 + nameLength + extraLength)
    }

    private companion object {
        const val LOCAL_HEADER = 0x04034b50
        const val CENTRAL_HEADER = 0x02014b50
        const val END_OF_CENTRAL = 0x06054b50
        const val UTF8_FLAG = 0x0800
    }
}
