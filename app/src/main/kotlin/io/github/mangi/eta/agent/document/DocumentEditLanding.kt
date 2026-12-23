package io.github.mangi.eta.agent.document

import io.github.mangi.eta.agent.terminal.files.FileToolBackend
import io.github.mangi.eta.agent.terminal.files.FileToolException
import io.github.mangi.eta.agent.terminal.files.FileToolKind
import io.github.mangi.eta.agent.terminal.files.FileToolStat
import java.io.File
import java.io.FileOutputStream
import java.nio.file.NoSuchFileException
import java.security.MessageDigest
import java.util.zip.ZipFile
import org.json.JSONArray
import org.json.JSONObject

/**
 * 就地改一份文档包：整份读回 → 规则层改写 → 分块写回同一路径 → 同一后端回读校验。
 *
 * 三条硬规矩都落在这一层，因为它们各自对应一种会把用户的文档弄坏的后果：
 *
 * 1. 原文整份取回来才算读过。分几次读会把两次读之间发生的改动拼成一份哪一版都不是的字节，
 *    拿这种字节去改写等于把没让改的部分换掉；取不回来（超过预算、不是普通文件、这条通道不支持）就直接拒绝。
 * 2. 写回的第一块带原文的 sha256 与 revision：读完之后这份文件又被别人改过，就在这里拒绝，
 *    而不是把第三方的改动覆盖掉。
 * 3. 分块覆盖不是原子动作，所以只要交出去过字节，失败时就把原文写回去，并把「有没有还原」如实报出去。
 *
 * 这一层不碰 Android 类型，整条工序与 [DocumentLanding] 一样可以离机逐条测。
 */
internal object DocumentEditLanding {
    /** 校验用的整份回读预算与输入上限同档：改完这份文件要能整份读回来，否则不算校验过。 */
    private val maxReadBytes: Int = DocumentEditPlan.MAX_INPUT_BYTES.toInt()

    /**
     * 走完一条就地修改并把回执组好。
     *
     * 规则层的拒绝（没命中、命中多处、包读不出来）在这里原样抛出：那时还没有把任何字节交给这条通道，
     * 所以失败消息里「文件未改动」是真话。只有写回阶段的失败才需要还原。
     */
    fun apply(backend: FileToolBackend, spec: DocumentEditSpec): JSONObject {
        val target = backend.resolve(spec.path)
        val before = statOrFail(backend, target)
        if (before.kind != FileToolKind.FILE) {
            throw FileToolException("EDIT_NOT_REGULAR_FILE", "$target 不是普通文件，就地修改只针对单个文件。")
        }
        if (before.sizeBytes > DocumentEditPlan.MAX_INPUT_BYTES) {
            throw DocumentSpecException(
                "EDIT_INPUT_TOO_LARGE",
                "这份文档 ${before.sizeBytes} 字节，超过就地修改上限 ${DocumentEditPlan.MAX_INPUT_BYTES} 字节" +
                    "（这条路要整份读回再整份写回）。文件未改动。",
            )
        }
        val original = backend.readAllBytes(target, maxReadBytes) ?: throw DocumentSpecException(
            "EDIT_SOURCE_UNREADABLE",
            "这条通道没有把 $target 的 ${before.sizeBytes} 字节整份取回来" +
                "（超过上限 ${DocumentEditPlan.MAX_INPUT_BYTES / 1024 / 1024} MiB、这条通道不支持整份取回，" +
                "或当前读不到这份文件）。就地修改不做分段拼接，文件未改动。",
        )
        val digestBefore = sha256(original)
        val source = writeTemporary("eta-edit-source-", original)
        val edited = File.createTempFile("eta-edit-output-", ".bin")
        try {
            val format = detectFormat(original, source, target)
            val outcome = DocumentEditPlan.edit(source, format, spec, edited)
            val bytes = runCatching { edited.readBytes() }.getOrElse {
                throw DocumentSpecException("EDIT_OUTPUT_UNREADABLE", "改写后的包读不回来：${it.message}。文件未改动。")
            }
            val receipt = receiptOf(spec, target, backend, before, original, bytes, outcome)
            if (spec.dryRun) return receipt.put("verification", JSONObject().put("readback", "skipped_dry_run"))
            val digestAfter = sha256(bytes)
            writeBack(backend, target, bytes, before, digestBefore, original, digestAfter)
            return receipt.put("verification", verify(backend, target, bytes.size, digestAfter, format))
        } finally {
            source.delete()
            edited.delete()
        }
    }

    /**
     * 读数取不到就分两栏报：这条路上「目标不存在」与「这条通道读不到元数据」是两件事。
     *
     * 目标不存在时模型常以为是路径写错了，反复换写法重试；就地修改不创建新文件，这一条要单独点名，
     * 并把它指回 write_document。
     */
    private fun statOrFail(backend: FileToolBackend, target: String) =
        runCatching { backend.stat(target) }.getOrElse { failure ->
            if (failure is NoSuchFileException) {
                throw FileToolException(
                    "EDIT_FILE_NOT_FOUND",
                    "$target 上没有这份文件。就地修改只改已经存在的文档，不创建新文件；" +
                        "要生成一份新文档用 write_document。",
                )
            }
            throw FileToolException(
                if (failure is FileToolException) failure.code else "EDIT_STAT_FAILED",
                "读不到 $target 的大小与版本：${failure.message ?: failure.javaClass.simpleName}。文件未改动。",
            )
        }

    /** 容器由文件头与包内条目名判定，扩展名不参与；与读取侧同一把尺子，读得到的那份文档才是改得到的那份。 */
    private fun detectFormat(bytes: ByteArray, archive: File, target: String): DocumentFormat {
        val header = bytes.copyOf(minOf(DocumentPlan.HEADER_BYTES, bytes.size))
        if (!DocumentPlan.looksLikeArchive(header)) {
            val format = DocumentPlan.formatOf(header, null)
            throw DocumentSpecException(
                "EDIT_FORMAT_NOT_EDITABLE",
                "就地修改只处理 .docx、.pptx、.xlsx 这三种包容器（读出的类型是 ${format.name.lowercase()}）。" +
                    "PDF 与旧版二进制 Office 文件没有可替换的正文条目。文件未改动：$target",
            )
        }
        val names = runCatching {
            ZipFile(archive).use { zip -> DocumentPlan.entryNames(zip).names }
        }.getOrElse {
            throw DocumentSpecException(
                "EDIT_ARCHIVE_UNREADABLE",
                "这份文档的包结构读不出来，无法改写：${it.message ?: it.javaClass.simpleName}。文件未改动。",
            )
        }
        return DocumentPlan.formatOf(header, names)
    }

    private fun writeTemporary(prefix: String, bytes: ByteArray): File {
        val file = File.createTempFile(prefix, ".bin")
        FileOutputStream(file).use { output -> output.write(bytes) }
        return file
    }

    /**
     * 分块覆盖同一路径：第一块带 CAS，其余块只往后追加。
     *
     * 已经交出去过字节就要还原——这里把原文按同样的分块写回去，还原成不成都要报，
     * 因为「这份文件现在是不是完整的」只有调用方能决定下一步。
     */
    private fun writeBack(
        backend: FileToolBackend,
        target: String,
        bytes: ByteArray,
        before: FileToolStat,
        digestBefore: String,
        original: ByteArray,
        digestAfter: String,
    ) {
        val chunk = backend.maxWriteBytes.coerceAtLeast(1)
        var written = 0
        try {
            while (written < bytes.size) {
                val size = minOf(chunk, bytes.size - written)
                backend.write(
                    path = target,
                    bytes = bytes.copyOfRange(written, written + size),
                    append = written > 0,
                    expectedRevision = if (written == 0) before.revision else null,
                    expectedSha256 = if (written == 0) digestBefore else null,
                )
                written += size
            }
        } catch (failure: Exception) {
            val detail = when (failure) {
                is FileToolException -> "${failure.code}: ${failure.message.orEmpty()}"
                else -> failure.message ?: failure.javaClass.simpleName
            }
            if (written == 0) {
                // 一块都没写进去：CAS 拦住了，盘上还是原文，这条不用还原也不能说还原过。
                throw FileToolException(
                    if (failure is FileToolException) failure.code else "EDIT_WRITE_FAILED",
                    "$detail。本次没有向 $target 交出任何字节，盘上这份仍是原文。",
                )
            }
            val restored = runCatching { rewriteOriginal(backend, target, original, chunk) }.isSuccess
            if (failure is InterruptedException) Thread.currentThread().interrupt()
            throw FileToolException(
                if (failure is FileToolException) failure.code else "EDIT_WRITE_FAILED",
                "$detail；$target 已落下 $written/${bytes.size} 字节（分块覆盖不是原子动作），" +
                    (if (restored) "原文已按读回的字节整份写回，请核对后再重试。"
                    else "原文没能写回，这份文件当前不完整，请从备份或云盘恢复。") +
                    "（改写后的内容 sha256=$digestAfter 未落地）",
            )
        }
    }

    private fun rewriteOriginal(backend: FileToolBackend, target: String, original: ByteArray, chunk: Int) {
        var written = 0
        while (written < original.size) {
            val size = minOf(chunk, original.size - written)
            backend.write(target, original.copyOfRange(written, written + size), append = written > 0)
            written += size
        }
    }

    private fun receiptOf(
        spec: DocumentEditSpec,
        target: String,
        backend: FileToolBackend,
        before: FileToolStat,
        original: ByteArray,
        bytes: ByteArray,
        outcome: DocumentEditOutcome,
    ): JSONObject = JSONObject()
        .put("ok", true)
        .put("tool", "edit_document")
        .put("path", target)
        .put("result_shape", "document_edit")
        .put("environment", backend.environment)
        .put("identity", backend.identity.wireName)
        .put("format", formatLabel(outcome.format))
        .put("dry_run", spec.dryRun)
        .put("hits", JSONArray(outcome.hits))
        .put("edits_requested", spec.edits.size)
        .put("parts_scanned", outcome.partsScanned)
        .put("parts_changed", JSONArray(outcome.partsChanged))
        .put("entries_rewritten", outcome.entriesRewritten)
        .put("bytes_before", original.size)
        .put("bytes_after", bytes.size)
        .put("revision_before", before.revision)
        .put("chunk_limit_bytes", backend.maxWriteBytes)
        .apply {
            if (outcome.spaceAttributesAdded > 0) {
                put(
                    "space_attributes_added",
                    JSONObject().put("count", outcome.spaceAttributesAdded).put("note", SPACE_ATTRIBUTE_NOTE),
                )
            }
            if (outcome.format == DocumentFormat.Spreadsheet) {
                put("structure_note", SPREADSHEET_NOTE)
            } else {
                put("structure_note", ZIP_NOTE)
            }
        }

    private fun verify(
        backend: FileToolBackend,
        target: String,
        producedBytes: Int,
        digest: String,
        format: DocumentFormat,
    ): JSONObject {
        val after = statOrFail(backend, target)
        if (after.sizeBytes != producedBytes.toLong()) {
            throw FileToolException(
                "EDIT_SIZE_MISMATCH",
                "$target 落盘后从同一后端读到的大小是 ${after.sizeBytes} 字节，与本次交出去的 $producedBytes 字节不一致；" +
                    "这份文件不可用，请用 read_document 核对后再决定是否重试。",
            )
        }
        val readback = backend.readAllBytes(target, maxReadBytes)
            ?: return JSONObject()
                .put("readback", "skipped")
                .put(
                    "readback_note",
                    "落盘大小已与本次交出的字节核对，但这条通道没能把成品整份读回，" +
                        "因此字节与正文都未校验。",
                )
        val readDigest = sha256(readback)
        if (readDigest != digest) {
            return JSONObject()
                .put("readback", "mismatch")
                .put("readback_bytes", readback.size)
                .put(
                    "readback_note",
                    "回读字节的 sha256 与本次改写出的字节不一致：盘上这份可能与改写结果不同，请用 read_document 复核。",
                )
        }
        val verification = JSONObject().put("readback", "digest_matched").put("readback_bytes", readback.size)
        val parsed = File.createTempFile("eta-edit-verify-", ".bin")
        try {
            FileOutputStream(parsed).use { output -> output.write(readback) }
            val document = OfficeDocumentReader.read(parsed, format)
            verification
                .put("parsed", true)
                .put("read_block_count", document.blocks.size)
                .put("read_revision", after.revision)
            if (document.blocksCapped) verification.put("read_blocks_capped", true)
        } catch (failure: Exception) {
            verification
                .put("parsed", false)
                .put(
                    "parse_note",
                    "回读字节的 sha256 与改写结果一致，但解析器读不出正文：" +
                        (failure.message ?: failure.javaClass.simpleName),
                )
        } finally {
            parsed.delete()
        }
        return verification
    }

    private fun formatLabel(format: DocumentFormat): String = when (format) {
        DocumentFormat.Word -> "word"
        DocumentFormat.Presentation -> "presentation"
        DocumentFormat.Spreadsheet -> "spreadsheet"
        DocumentFormat.Pdf -> "pdf"
        DocumentFormat.LegacyOffice -> "legacy_office"
        DocumentFormat.Unknown -> "unknown"
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private const val SPACE_ATTRIBUTE_NOTE =
        "本次写入的新文本首尾带空格，因此给对应的文本元素补了 xml:space=\"preserve\"；" +
            "不带这个属性时办公套件会把首尾空格当作排版空白去掉。"

    private const val ZIP_NOTE =
        "整份包按原条目次序重写：改过的只有命中的正文条目，其余条目内容不变。" +
            "重新打包会重算压缩，因此没改动的条目字节可能与原来不同，但内容与条目名、次序、压缩方式保持一致。"

    private const val SPREADSHEET_NOTE =
        "xlsx 的文字通常存在共享字符串表里，单元格按下标取值：改共享字符串时单元格的引用不动，" +
            "因此同一处文字被多个格子共用时，这次修改会让这些格子一起变。"
}