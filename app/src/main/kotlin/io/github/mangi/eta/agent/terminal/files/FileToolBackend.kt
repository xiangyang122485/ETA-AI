package io.github.mangi.eta.agent.terminal.files

import io.github.mangi.eta.agent.terminal.ExecutionIdentity

/** revision 是后端生成的不透明值，只在同一后端内比较；目录内容变化必须使其失效。 */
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

/**
 * 参数中的路径均属于后端自身的命名空间；实现必须在每次操作时重新检查访问边界。
 *
 * 单次能交出去的字节数由后端自己声明：分块落盘的调用方按 [maxWriteBytes] 切，不按自己以为的上限切。
 */
internal interface FileToolBackend {
    val environment: String
    val identity: ExecutionIdentity

    /** 一次 [write] 能交出去的字节上限；超出这个数的内容必须自己分块。 */
    val maxWriteBytes: Int

    fun checkActive() = Unit
    fun resolve(path: String): String
    fun stat(path: String): FileToolStat
    fun readBytes(path: String, offset: Long, limit: Int): ByteArray

    /**
     * 整份回读，只给写后校验用。
     *
     * 返回 null 表示这份内容在本后端读不回来（不是普通文件、超出预算或这条通道不支持整份取回），
     * 调用方必须把校验写成"未做"，不能把它当成"读回来一样"。
     */
    fun readAllBytes(path: String, maxBytes: Int): ByteArray? = null

    /** offset 为目录原始枚举位置，不能在分页前过滤。顺序由后端保持，变动通过 revision 检测。 */
    fun list(path: String, offset: Int, limit: Int, expectedRevision: String? = null): FileToolDirectoryPage

    /**
     * expectedSha256 用于编辑时校验读到的完整旧内容；不匹配必须返回 FILE_CHANGED 且不写入。
     * expectedRevision 为可选元数据前置条件；atomic 只描述替换可见性，不承诺跨进程互斥。
     * requireAbsent 为真时目标已存在就必须拒绝写入，且不许先删再写。
     */
    fun write(
        path: String,
        bytes: ByteArray,
        append: Boolean,
        expectedRevision: String? = null,
        expectedSha256: String? = null,
        requireAbsent: Boolean = false,
    ): FileToolWriteResult
}
