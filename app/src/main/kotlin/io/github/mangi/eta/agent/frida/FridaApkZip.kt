package io.github.mangi.eta.agent.frida

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import java.util.zip.Inflater

/**
 * 重打包后写出的 APK。
 *
 * 设备上的 Linux 环境没有 zipalign 这一件，因此这里自己逐条重写 zip：
 * `android:extractNativeLibs=false` 要求每个 .so、每份 dex 与 `resources.arsc` 都未压缩且按页对齐；
 * 需要对齐的条目改成 STORED，在 local header 的 extra 区补零到 16 KB 边界（同时满足 4 KB 与 16 KB 页设备），
 * 其余条目按中央目录里的压缩数据原样搬运。
 *
 * 源 APK 逐条流式读写，不在内存里攒整包；新增条目可以来自字节数组（引导 dex、脚本）或文件（gadget）。
 */
internal object FridaApkZip {

    /** 新增条目；[stored] 由调用方按 [requiresStored] 决定。 */
    sealed interface Addition {
        val name: String
        val stored: Boolean
    }

    class BytesAddition(
        override val name: String,
        override val stored: Boolean,
        val data: ByteArray,
    ) : Addition

    class FileAddition(
        override val name: String,
        override val stored: Boolean,
        val file: File,
    ) : Addition

    data class Report(
        val keptEntries: Int,
        val droppedEntries: Int,
        val storedConverted: Int,
        val addedEntries: Int,
        val sizeBytes: Long,
    )

    /**
     * 按 16 KB 对齐：4 KB 页设备接受更大对齐，16 KB 页设备（Android 15 起）不接受 4 KB 对齐，
     * 取两者交集才能同一份包在两类机器上都能直接 mmap 未压缩的 .so 与 dex。
     */
    private const val ALIGNMENT = 16384
    private const val LOCAL_HEADER = 0x04034b50
    private const val CENTRAL_HEADER = 0x02014b50
    private const val END_OF_CENTRAL = 0x06054b50
    private const val STORED = 0
    private const val DEFLATED = 8
    /** 条目名一律以 UTF-8 写出。 */
    private const val FLAG_UTF8 = 0x0800
    private const val ALIGN_EXTRA_ID = 0xD935
    private const val COPY_BUFFER = 64 * 1024
    private val EMPTY = ByteArray(0)
    private val DEX_NAME = Regex("classes\\d*\\.dex")

    /** 这条目的名字是否必须未压缩落盘：.so、dex、resources.arsc。 */
    fun requiresStored(name: String): Boolean =
        name.endsWith(".so") || name == "resources.arsc" || (name.startsWith("classes") && name.endsWith(".dex"))

    fun isSignatureFile(name: String): Boolean =
        name.startsWith("META-INF/") &&
            (name.endsWith(".SF") || name.endsWith(".RSA") || name.endsWith(".DSA") || name.endsWith(".MF"))

    /** 源 APK 里已有的 `classes*.dex` 数量，用来给引导 dex 取下一个序号。 */
    fun dexCount(source: File): Int {
        RandomAccessFile(source, "r").use { file ->
            return readCentralDirectory(file).count { DEX_NAME.matches(it.name) }
        }
    }

    fun rewrite(
        source: File,
        target: File,
        additions: List<Addition>,
        skip: (String) -> Boolean = { false },
    ): Report {
        val entries = RandomAccessFile(source, "r").use { readCentralDirectory(it) }
        var kept = 0
        var dropped = 0
        var converted = 0
        var position = 0L
        val central = ArrayList<Record>(entries.size + additions.size)
        FileOutputStream(target).use { output ->
            RandomAccessFile(source, "r").use { input ->
                for (entry in entries) {
                    if (entry.directory || isSignatureFile(entry.name) || skip(entry.name)) {
                        dropped++
                        continue
                    }
                    if (entry.encrypted) throw IOException("APK 含加密条目：${entry.name}")
                    if (entry.method != STORED && entry.method != DEFLATED) {
                        throw IOException("不支持的压缩方式 ${entry.method}：${entry.name}")
                    }
                    val stored = entry.method == STORED || requiresStored(entry.name)
                    if (stored && entry.method == DEFLATED) converted++
                    val nameBytes = entry.name.toByteArray(Charsets.UTF_8)
                    val payloadSize = if (stored) entry.uncompressedSize else entry.compressedSize
                    val extra = if (stored) alignmentExtra(position + 30 + nameBytes.size) else EMPTY
                    writeLocalHeader(
                        output = output,
                        method = if (stored) STORED else DEFLATED,
                        crc = entry.crc,
                        payloadSize = payloadSize,
                        uncompressedSize = entry.uncompressedSize,
                        nameBytes = nameBytes,
                        extra = extra,
                    )
                    input.seek(entry.dataOffset)
                    if (stored && entry.method == DEFLATED) {
                        inflateRange(input, entry.compressedSize, entry.uncompressedSize, output)
                    } else {
                        copyRange(input, entry.compressedSize, output)
                    }
                    central += Record(entry.name, stored, entry.crc, payloadSize, entry.uncompressedSize, position, extra)
                    position += 30L + nameBytes.size + extra.size + payloadSize
                    kept++
                }
            }
            for (addition in additions) {
                val nameBytes = addition.name.toByteArray(Charsets.UTF_8)
                val size = sizeOf(addition)
                val crc = crcOf(addition)
                val extra = if (addition.stored) alignmentExtra(position + 30 + nameBytes.size) else EMPTY
                writeLocalHeader(
                    output = output,
                    method = if (addition.stored) STORED else DEFLATED,
                    crc = crc,
                    payloadSize = size,
                    uncompressedSize = size,
                    nameBytes = nameBytes,
                    extra = extra,
                )
                when (addition) {
                    is BytesAddition -> output.write(addition.data)
                    is FileAddition -> copyFile(addition.file, output)
                }
                central += Record(addition.name, addition.stored, crc, size, size, position, extra)
                position += 30L + nameBytes.size + extra.size + size
            }
            val directoryOffset = position
            val directory = buildCentralDirectory(central)
            output.write(directory)
            writeEndOfCentralDirectory(output, central.size, directory.size.toLong(), directoryOffset)
        }
        return Report(
            keptEntries = kept,
            droppedEntries = dropped,
            storedConverted = converted,
            addedEntries = additions.size,
            sizeBytes = target.length(),
        )
    }

    private class Entry(
        val name: String,
        val directory: Boolean,
        val encrypted: Boolean,
        val method: Int,
        val crc: Long,
        val compressedSize: Long,
        val uncompressedSize: Long,
        val dataOffset: Long,
    )

    private class Record(
        val name: String,
        val stored: Boolean,
        val crc: Long,
        val payloadSize: Long,
        val uncompressedSize: Long,
        val localOffset: Long,
        val extra: ByteArray,
    ) {
        val nameBytes: ByteArray = name.toByteArray(Charsets.UTF_8)
    }

    private fun readCentralDirectory(source: RandomAccessFile): List<Entry> {
        val end = findEndOfCentralDirectory(source)
        // 返回位置正是结尾记录的第一个字节：0/4 是盘号，8/10 是条目数，12 是目录长度，16 是目录偏移。
        val base = end.position()
        val count = end.getShort(base + 10).toInt() and 0xFFFF
        val directorySize = end.getInt(base + 12).toLong() and 0xFFFFFFFFL
        val directoryOffset = end.getInt(base + 16).toLong() and 0xFFFFFFFFL
        if (count == 0xFFFF || directoryOffset == 0xFFFFFFFFL || directorySize == 0xFFFFFFFFL) {
            throw IOException("不支持 ZIP64 结构的 APK")
        }
        if (directoryOffset + directorySize > source.length()) throw IOException("APK 中央目录越界")
        val directory = ByteArray(directorySize.toInt())
        source.seek(directoryOffset)
        source.readFully(directory)
        val buffer = ByteBuffer.wrap(directory).order(ByteOrder.LITTLE_ENDIAN)
        val entries = ArrayList<Entry>(count)
        repeat(count) {
            if (buffer.remaining() < 46 || buffer.int != CENTRAL_HEADER) throw IOException("APK 中央目录结构异常")
            buffer.position(buffer.position() + 4) // version made by / version needed
            val flags = buffer.short.toInt() and 0xFFFF
            val method = buffer.short.toInt() and 0xFFFF
            buffer.position(buffer.position() + 4) // time / date
            val crc = buffer.int.toLong() and 0xFFFFFFFFL
            val compressedSize = buffer.int.toLong() and 0xFFFFFFFFL
            val uncompressedSize = buffer.int.toLong() and 0xFFFFFFFFL
            val nameLength = buffer.short.toInt() and 0xFFFF
            val extraLength = buffer.short.toInt() and 0xFFFF
            val commentLength = buffer.short.toInt() and 0xFFFF
            buffer.position(buffer.position() + 8) // disk start / internal attrs / external attrs
            val localOffset = buffer.int.toLong() and 0xFFFFFFFFL
            if (buffer.remaining() < nameLength + extraLength + commentLength) {
                throw IOException("APK 中央目录条目越界")
            }
            val nameBytes = ByteArray(nameLength)
            buffer.get(nameBytes)
            val name = String(nameBytes, Charsets.UTF_8)
            buffer.position(buffer.position() + extraLength + commentLength)
            entries += Entry(
                name = name,
                directory = name.endsWith("/"),
                encrypted = (flags and 0x0001) != 0,
                method = method,
                crc = crc,
                compressedSize = compressedSize,
                uncompressedSize = uncompressedSize,
                dataOffset = localDataOffset(source, localOffset, name),
            )
        }
        return entries
    }

    private fun localDataOffset(source: RandomAccessFile, localOffset: Long, name: String): Long {
        if (localOffset < 0 || localOffset + 30 > source.length()) throw IOException("APK 条目偏移越界：$name")
        source.seek(localOffset)
        val header = ByteArray(30)
        source.readFully(header)
        val buffer = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        if (buffer.int != LOCAL_HEADER) throw IOException("APK 条目头结构异常：$name")
        buffer.position(26)
        val nameLength = buffer.short.toInt() and 0xFFFF
        val extraLength = buffer.short.toInt() and 0xFFFF
        val dataOffset = localOffset + 30 + nameLength + extraLength
        if (dataOffset > source.length()) throw IOException("APK 条目数据越界：$name")
        return dataOffset
    }

    private fun findEndOfCentralDirectory(source: RandomAccessFile): ByteBuffer {
        val length = source.length()
        if (length < 22) throw IOException("不是有效的 zip 文件：长度不足")
        val window = minOf(length, 0xFFFFL + 22L).toInt()
        val tail = ByteArray(window)
        source.seek(length - window)
        source.readFully(tail)
        val buffer = ByteBuffer.wrap(tail).order(ByteOrder.LITTLE_ENDIAN)
        for (position in window - 22 downTo 0) {
            if (buffer.getInt(position) == END_OF_CENTRAL) {
                buffer.position(position)
                return buffer
            }
        }
        throw IOException("不是有效的 zip 文件：找不到中央目录结尾")
    }

    private fun writeLocalHeader(
        output: FileOutputStream,
        method: Int,
        crc: Long,
        payloadSize: Long,
        uncompressedSize: Long,
        nameBytes: ByteArray,
        extra: ByteArray,
    ) {
        val header = ByteBuffer.allocate(30).order(ByteOrder.LITTLE_ENDIAN)
        header.putInt(LOCAL_HEADER)
        header.putShort(if (method == STORED) 10 else 20)
        header.putShort(FLAG_UTF8.toShort())
        header.putShort(method.toShort())
        header.putShort(0)
        header.putShort(0)
        header.putInt(crc.toInt())
        header.putInt(payloadSize.toInt())
        header.putInt(uncompressedSize.toInt())
        header.putShort(nameBytes.size.toShort())
        header.putShort(extra.size.toShort())
        output.write(header.array())
        output.write(nameBytes)
        output.write(extra)
    }

    private fun buildCentralDirectory(records: List<Record>): ByteArray {
        val size = records.sumOf { 46 + it.nameBytes.size + it.extra.size }
        val buffer = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
        for (record in records) {
            buffer.putInt(CENTRAL_HEADER)
            buffer.putShort(0x031E)
            buffer.putShort(if (record.stored) 10 else 20)
            buffer.putShort(FLAG_UTF8.toShort())
            buffer.putShort((if (record.stored) STORED else DEFLATED).toShort())
            buffer.putShort(0)
            buffer.putShort(0)
            buffer.putInt(record.crc.toInt())
            buffer.putInt(record.payloadSize.toInt())
            buffer.putInt(record.uncompressedSize.toInt())
            buffer.putShort(record.nameBytes.size.toShort())
            buffer.putShort(record.extra.size.toShort())
            buffer.putShort(0)
            buffer.putShort(0)
            buffer.putShort(0)
            buffer.putInt(0)
            buffer.putInt(record.localOffset.toInt())
            buffer.put(record.nameBytes)
            buffer.put(record.extra)
        }
        return buffer.array()
    }

    private fun writeEndOfCentralDirectory(output: FileOutputStream, count: Int, size: Long, offset: Long) {
        val end = ByteBuffer.allocate(22).order(ByteOrder.LITTLE_ENDIAN)
        end.putInt(END_OF_CENTRAL)
        end.putShort(0)
        end.putShort(0)
        end.putShort(count.toShort())
        end.putShort(count.toShort())
        end.putInt(size.toInt())
        end.putInt(offset.toInt())
        end.putShort(0)
        output.write(end.array())
    }

    private fun alignmentExtra(headerEndBeforeExtra: Long): ByteArray {
        val missing = ((ALIGNMENT - (headerEndBeforeExtra % ALIGNMENT)) % ALIGNMENT).toInt()
        if (missing == 0) return EMPTY
        // extra 区长度字段只有 2 字节且自身长度必须 ≥4，放不下补零时整页后移。
        val length = if (missing < 4) missing + ALIGNMENT else missing
        val extra = ByteArray(length)
        extra[0] = (ALIGN_EXTRA_ID and 0xFF).toByte()
        extra[1] = ((ALIGN_EXTRA_ID shr 8) and 0xFF).toByte()
        extra[2] = ((length - 4) and 0xFF).toByte()
        extra[3] = (((length - 4) shr 8) and 0xFF).toByte()
        return extra
    }

    private fun copyRange(source: RandomAccessFile, size: Long, output: FileOutputStream) {
        val buffer = ByteArray(COPY_BUFFER)
        var remaining = size
        while (remaining > 0) {
            val read = source.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
            if (read <= 0) throw IOException("APK 条目数据不完整")
            output.write(buffer, 0, read)
            remaining -= read
        }
    }

    private fun copyFile(file: File, output: FileOutputStream) {
        file.inputStream().use { input ->
            val buffer = ByteArray(COPY_BUFFER)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                output.write(buffer, 0, read)
            }
        }
    }

    private fun inflateRange(source: RandomAccessFile, compressedSize: Long, expected: Long, output: FileOutputStream) {
        val inflater = Inflater(true)
        try {
            val input = object : InputStream() {
                private var remaining = compressedSize
                override fun read(): Int {
                    val one = ByteArray(1)
                    return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF
                }

                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (remaining <= 0) return -1
                    val read = source.read(b, off, minOf(len.toLong(), remaining).toInt())
                    if (read <= 0) return -1
                    remaining -= read
                    return read
                }
            }
            val buffer = ByteArray(COPY_BUFFER)
            val out = ByteArray(COPY_BUFFER)
            var produced = 0L
            while (!inflater.finished()) {
                val read = input.read(buffer)
                if (read < 0) {
                    if (!inflater.finished()) throw IOException("APK 条目解压数据不完整")
                    break
                }
                inflater.setInput(buffer, 0, read)
                while (!inflater.needsInput() && !inflater.finished()) {
                    val count = inflater.inflate(out)
                    if (count == 0) {
                        if (inflater.needsDictionary()) throw IOException("APK 条目解压缺少字典")
                        if (inflater.needsInput()) break
                        throw IOException("APK 条目解压停滞")
                    }
                    output.write(out, 0, count)
                    produced += count
                }
            }
            if (produced != expected) throw IOException("APK 条目解压后长度不符：预期 $expected，实际 $produced")
        } finally {
            inflater.end()
        }
    }

    private fun sizeOf(addition: Addition): Long = when (addition) {
        is BytesAddition -> addition.data.size.toLong()
        is FileAddition -> addition.file.length()
    }

    private fun crcOf(addition: Addition): Long {
        val crc = CRC32()
        when (addition) {
            is BytesAddition -> crc.update(addition.data)
            is FileAddition -> addition.file.inputStream().use { input ->
                val buffer = ByteArray(COPY_BUFFER)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    crc.update(buffer, 0, read)
                }
            }
        }
        return crc.value
    }
}
