package io.github.mangi.eta.agent.terminal.files

/** 后端返回的文件元数据；revision 仅作信息展示。 */
internal data class FileToolStat(
    val path: String,
    val name: String,
    val kind: FileToolKind,
    val sizeBytes: Long,
    val revision: String,
)

internal enum class FileToolKind(val wireName: String) {
    FILE("file"), DIRECTORY("directory"), SYMLINK("symlink"), OTHER("other"),
}

internal data class FileToolDirectoryPage(
    val entries: List<FileToolStat>,
    val nextOffset: Int,
    val hasMore: Boolean,
    val revision: String,
)

internal data class FileToolWriteResult(
    val stat: FileToolStat,
    val atomic: Boolean,
)

internal class FileToolException(val code: String, message: String) : Exception(message)

/** 统一文件后端抽象，按各自命名空间解析路径并执行读写。 */
internal interface FileToolBackend {
    val environment: String
    val identity: String
    fun checkActive() = Unit
    fun resolve(path: String): String
    fun stat(path: String): FileToolStat
    fun readBytes(path: String, offset: Long, limit: Int): ByteArray
    fun list(path: String, offset: Int, limit: Int): FileToolDirectoryPage
    fun write(path: String, bytes: ByteArray, append: Boolean = false): FileToolWriteResult

    /** 文档写入通道的单次分块上限。 */
    val maxWriteBytes: Int get() = 256 * 1024

    /** 整份回读；后端不支持时返回 null。 */
    fun readAllBytes(path: String, maxBytes: Int): ByteArray? {
        val stat = stat(path)
        if (stat.sizeBytes > maxBytes.toLong()) return null
        val total = stat.sizeBytes.toInt()
        val output = ByteArray(total)
        var offset = 0
        while (offset < total) {
            val chunk = readBytes(path, offset.toLong(), minOf(64 * 1024, total - offset))
            if (chunk.isEmpty()) return null
            chunk.copyInto(output, offset, 0, minOf(chunk.size, total - offset))
            offset += chunk.size
        }
        return output
    }

    fun list(
        path: String,
        offset: Int,
        limit: Int,
        expectedRevision: String?,
    ): FileToolDirectoryPage = list(path, offset, limit)

    fun write(
        path: String,
        bytes: ByteArray,
        append: Boolean,
        expectedRevision: String? = null,
        expectedSha256: String? = null,
        requireAbsent: Boolean = false,
    ): FileToolWriteResult {
        if (requireAbsent) {
            val exists = runCatching { stat(path) }.isSuccess
            if (exists) throw FileToolException("FILE_EXISTS", "目标已存在，本次拒绝覆盖：$path")
        }
        return write(path, bytes, append)
    }
}
