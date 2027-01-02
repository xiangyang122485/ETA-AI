package io.github.mangi.eta.agent.document

internal val String.wireName: String get() = this

import io.github.mangi.eta.agent.terminal.files.FileToolBackend
import io.github.mangi.eta.agent.terminal.files.FileToolException
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import org.json.JSONObject

/**
 * 把已经组好的文档字节落到所选后端，并在同一处回读校验。
 *
 * 落盘与校验共用一个后端，因此"写了多少"和"盘上有多少"是同一条度量出来的两个读数，
 * 不是各算一遍再对账。这一层不碰 Android 类型：整条工序可以离机逐条测。
 */
internal object DocumentLanding {
    /** 回读预算：这份内容要整份读回来才算校验，超出就跳过而不是读半份。 */
    const val MAX_VERIFY_READ_BYTES = 8 * 1024 * 1024

    /**
     * @param parse 回读到的这份字节已经落进 [temporary]，由调用方按容器读出正文计数写进 [columns]；
     * 读不出正文就抛异常，这一条会被写成 `parsed=false`，而不是让成功与损坏共用一个回执。
     */
    fun land(
        backend: FileToolBackend,
        spec: DocumentWriteSpec,
        bytes: ByteArray,
        parse: (temporary: File, format: DocumentWriteFormat, columns: JSONObject) -> Unit,
    ): JSONObject {
        if (bytes.isEmpty()) throw DocumentSpecException("WRITE_EMPTY_OUTPUT", "这份文档没有组出任何字节，本次未写入。")
        val total = bytes.size
        val chunk = backend.maxWriteBytes.coerceAtLeast(1)
        val singleShot = total <= chunk
        val target = backend.resolve(spec.path)
        var written = 0
        var chunks = 0
        var lastAtomic = false
        try {
            while (written < total) {
                val size = minOf(chunk, total - written)
                val result = backend.write(
                    path = target,
                    bytes = bytes.copyOfRange(written, written + size),
                    append = written > 0,
                    requireAbsent = !spec.overwrite && written == 0,
                )
                written += size
                chunks++
                lastAtomic = result.atomic
            }
        } catch (failure: FileToolException) {
            if (written > 0) {
                throw FileToolException(
                    failure.code,
                    "${failure.message.orEmpty()}；$target 已落下 $written/$total 字节（分 $chunks 次写），" +
                        "这份文件不完整，请重试或换路径。",
                )
            }
            throw failure
        }
        val digest = sha256(bytes)
        val stat = backend.stat(target)
        if (stat.sizeBytes != total.toLong()) {
            throw FileToolException(
                "WRITE_SIZE_MISMATCH",
                "$target 落盘后从同一后端读到的大小是 ${stat.sizeBytes} 字节，与本次交出去的 $total 字节不一致；" +
                    "这份文件不可用，请重试或换路径。",
            )
        }
        return JSONObject()
            .put("path", stat.path)
            .put("format", spec.format.extension)
            .put("bytes", total)
            .put("bytes_on_disk", stat.sizeBytes)
            .put("sha256", digest)
            .put("revision", stat.revision)
            .put("atomic", singleShot && lastAtomic)
            .put("write_chunks", chunks)
            .put("overwrite", spec.overwrite)
            .put("verification", verify(backend, spec, target, digest, parse))
    }

    private fun verify(
        backend: FileToolBackend,
        spec: DocumentWriteSpec,
        target: String,
        digest: String,
        parse: (File, DocumentWriteFormat, JSONObject) -> Unit,
    ): JSONObject {
        val readback = backend.readAllBytes(target, MAX_VERIFY_READ_BYTES)
        if (readback == null) {
            return JSONObject()
                .put("readback", "skipped")
                .put(
                    "readback_note",
                    "这条通道没有整份取回这份内容（后端不支持整份读回、超过 " +
                        "${MAX_VERIFY_READ_BYTES / 1024 / 1024} MiB 的校验预算，或这份文件读不到）：" +
                        "落盘大小与生成字节数已核对，包内正文未回读解析。",
                )
        }
        val readDigest = sha256(readback)
        if (readDigest != digest) {
            return JSONObject()
                .put("readback", "mismatch")
                .put("readback_bytes", readback.size)
                .put(
                    "readback_note",
                    "回读字节的 sha256 与本次生成的不一致：盘上这份可能与生成内容不同，请用 read_document 复核。",
                )
        }
        val verification = JSONObject().put("readback", "digest_matched").put("readback_bytes", readback.size)
        val temporary = File.createTempFile("eta-document-verify-", ".${spec.format.extension}")
        try {
            FileOutputStream(temporary).use { output -> output.write(readback) }
            parse(temporary, spec.format, verification)
            verification.put("parsed", true)
        } catch (failure: Exception) {
            verification
                .put("parsed", false)
                .put(
                    "parse_note",
                    "回读字节的 sha256 与生成内容一致，但解析器读不出正文：" +
                        (failure.message ?: failure.javaClass.simpleName),
                )
        } finally {
            temporary.delete()
        }
        return verification
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }
}