package io.github.mangi.eta.agent.knowledge

import io.github.mangi.eta.agent.memory.MemoryResourcePolicy
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/**
 * 知识资料库：用户给的参考材料，按块召回，永远不进系统提示前缀。
 *
 * 与档案记忆（[io.github.mangi.eta.agent.memory.MemoryArchiveStore]）同一套落盘纪律，但目录、
 * 配额与索引完全独立：档案管"关于用户的事实"，这里管"成份的文档与网页"。
 * 单文件 64 MiB、总量 1 GiB，都钉在**在用副本**上；删除不看上限，否则满了以后越删越写不进。
 *
 * 落盘分三份：资料台账是追加式 JSONL（`knowledge/documents.jsonl`），每份资料的块正文单独一个
 * JSONL（`knowledge/chunks/<id>.jsonl`），原始文件的内容寻址副本在 `knowledge/files/`。
 * 台账压缩走"写临时文件再改名"，块文件整份写整份删，中途被杀不会留下半份资料的台账。
 */
internal class KnowledgeStore(
    rootDir: File,
    private val maxFileBytes: Long = MAX_FILE_BYTES,
    private val maxTotalBytes: Long = MAX_TOTAL_BYTES,
) {
    private val libraryDir = File(rootDir, DIRECTORY_NAME)
    private val fileDir = File(libraryDir, FILE_DIRECTORY_NAME)
    private val chunkDir = File(libraryDir, CHUNK_DIRECTORY_NAME)
    private val journal = File(libraryDir, JOURNAL_NAME)
    private val lock = Any()

    private var cachedState: State? = null
    private var cachedStamp: FileStamp? = null
    private var compactWarning: String? = null

    /** 一份已经复制进私有目录的资料副本；正文解析与收录都在这之后。 */
    data class StoredCopy(val storedPath: String, val sha256: String, val sizeBytes: Long)

    fun documents(): List<KnowledgeDocument> = synchronized(lock) { read().documents }

    fun stats(): Stats = synchronized(lock) {
        val state = read()
        Stats(
            activeDocuments = state.documents.count { it.status == KnowledgeStatus.Active },
            pendingDocuments = state.documents.count { it.pending },
            journalBytes = journal.length(),
            liveBytes = liveBytes(state),
            storedBytes = storedUsageBytesLocked(exclude = null),
            textChars = state.documents.sumOf { it.textChars },
            deletedDocuments = state.deletedCount,
            unreadableLines = state.unreadableLines,
            unreadableChunkLines = state.documents.sumOf { chunkFile(it.id).let { file -> if (file.isFile) countUnreadableChunkLines(file) else 0 } },
        )
    }

    fun usage(): Usage = synchronized(lock) {
        val state = read()
        Usage(
            documents = state.documents.size,
            pendingDocuments = state.documents.count { it.pending },
            bytes = storedUsageBytesLocked(exclude = null),
            maxBytes = maxTotalBytes,
        )
    }

    /** 取走"上一次追加成功了、但随后的压缩没完成"的说明；口径与档案层一致。 */
    fun consumeCompactWarning(): String? = synchronized(lock) {
        compactWarning.also { compactWarning = null }
    }

    fun peekCompactWarning(): String? = synchronized(lock) { compactWarning }

    /**
     * 把一份文件复制进私有目录，边拷边算哈希边查单文件上限。
     *
     * 副本按内容哈希命名：同一份内容重复导入不会多占空间，sha256 相同直接报 [KnowledgeDuplicate]。
     * 总量上限在改名落位那一刻查：临时文件不算在用体积，拷贝失败留下的残件由孤儿清理回收。
     */
    fun importCopy(displayName: String, mime: String?, open: () -> InputStream): StoredCopy = synchronized(lock) {
        ensureDir(fileDir)
        val temp = File(fileDir, ".import-" + UUID.randomUUID())
        val digest = MessageDigest.getInstance("SHA-256")
        var total = 0L
        try {
            try {
                open().use { input ->
                    FileOutputStream(temp).use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            total += read
                            if (total > maxFileBytes) {
                                throw KnowledgeException(
                                    "KNOWLEDGE_FILE_TOO_LARGE",
                                    "单份资料最多 ${maxFileBytes / 1024 / 1024} MiB，这次超过上限；请拆分或压缩后再导入。",
                                )
                            }
                            digest.update(buffer, 0, read)
                            output.write(buffer, 0, read)
                        }
                        output.flush()
                        output.fd.sync()
                    }
                }
            } catch (failure: IOException) {
                throw KnowledgeException("KNOWLEDGE_WRITE_FAILED", "资料没能复制进来：${failure.message}", failure)
            }
            if (total == 0L) throw KnowledgeException("KNOWLEDGE_FILE_EMPTY", "选中的文件是空的，没有可收录的内容。")
            val sha = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xFF) }
            val duplicate = read().documents.firstOrNull { it.sha256 == sha }
            if (duplicate != null) throw KnowledgeDuplicate(duplicate)
            val target = File(fileDir, "$sha." + extensionFor(displayName, mime))
            if (target.exists()) {
                temp.delete()
            } else {
                val used = storedUsageBytesLocked(exclude = temp)
                if (used + total > maxTotalBytes) {
                    throw KnowledgeException(
                        "KNOWLEDGE_STORAGE_FULL",
                        "知识库存储已接近 ${maxTotalBytes / 1024 / 1024} MiB 上限；删除不再需要的资料后再添加。",
                    )
                }
                if (!temp.renameTo(target)) {
                    throw KnowledgeException("KNOWLEDGE_WRITE_FAILED", "资料没能放到知识库目录里，请重试。")
                }
            }
            StoredCopy(storedPath = target.absolutePath, sha256 = sha, sizeBytes = total)
        } finally {
            if (temp.exists()) temp.delete()
        }
    }

    /**
     * 收录一份已经解析切块好的资料。
     *
     * 硬闸与档案层同形：Agent 主动收录只能进待确认，不能靠参数直接生效；用户导入才是直接生效的路。
     * 块文件先整份落盘，台账再追加——台账里出现这份资料时，它的正文一定已经可读。
     */
    fun addDocument(
        title: String,
        origin: KnowledgeOrigin,
        status: KnowledgeStatus,
        format: KnowledgeFormat,
        sourceLocator: String,
        copy: StoredCopy,
        mime: String?,
        chunks: List<KnowledgeChunk>,
        notes: List<String>,
        nowMillis: Long,
    ): KnowledgeDocument = synchronized(lock) {
        val safeTitle = MemoryResourcePolicy.sanitizeDisplayName(title).ifEmpty { "未命名资料" }
        if (safeTitle.length > MAX_TITLE_CHARS) {
            throw KnowledgeException("KNOWLEDGE_TITLE_TOO_LARGE", "资料标题最多 $MAX_TITLE_CHARS 字。")
        }
        if (origin == KnowledgeOrigin.Agent && status != KnowledgeStatus.Pending) {
            throw KnowledgeException("KNOWLEDGE_INVALID", "Agent 收录的资料必须先等用户确认，不能直接生效。")
        }
        if (chunks.isEmpty()) {
            throw KnowledgeException("KNOWLEDGE_NO_TEXT", "这份资料没有解析出任何正文，不能收录；扫描版 PDF 与旧版 .doc/.ppt/.xls 暂不支持。")
        }
        if (chunks.size > MAX_CHUNKS_PER_DOC) {
            throw KnowledgeException("KNOWLEDGE_TOO_MANY_CHUNKS", "单份资料最多 $MAX_CHUNKS_PER_DOC 块，这次切出了 ${chunks.size} 块。")
        }
        val state = read()
        val duplicate = state.documents.firstOrNull { it.sha256 == copy.sha256 }
        if (duplicate != null) throw KnowledgeDuplicate(duplicate)
        if (state.documents.size + 1 > MAX_DOCUMENTS) {
            throw KnowledgeException(
                "KNOWLEDGE_LIBRARY_FULL",
                "知识库已有 ${state.documents.size} 份资料，超过 $MAX_DOCUMENTS 份上限；先删除不再需要的资料。",
            )
        }
        // 块正文同样占配额：网页这类没有原始副本的资料全靠这一段守住总量上限。
        val chunkBytes = chunks.sumOf { it.text.toByteArray(Charsets.UTF_8).size.toLong() }
        if (storedUsageBytesLocked(exclude = null) + chunkBytes > maxTotalBytes) {
            throw KnowledgeException(
                "KNOWLEDGE_STORAGE_FULL",
                "知识库存储已接近 ${maxTotalBytes / 1024 / 1024} MiB 上限；删除不再需要的资料后再添加。",
            )
        }
        val document = KnowledgeDocument(
            id = newId(),
            title = safeTitle,
            origin = origin,
            status = status,
            format = format,
            sourceLocator = sourceLocator.take(MAX_LOCATOR_CHARS),
            storedPath = copy.storedPath,
            mime = mime?.lowercase()?.take(100),
            sizeBytes = copy.sizeBytes,
            sha256 = copy.sha256,
            chunkCount = chunks.size,
            textChars = chunks.sumOf { it.text.length.toLong() },
            createdAtMillis = nowMillis,
            notes = notes.take(MAX_NOTES).map { it.take(MAX_NOTE_CHARS) },
        )
        writeChunkFile(document.id, chunks)
        val next = State(state.documents + document, state.deletedCount, state.unreadableLines)
        try {
            appendRecord(document.toRecord("add"), next)
        } catch (failure: Throwable) {
            runCatching { chunkFile(document.id).delete() }
            throw failure
        }
        publish(next)
        document
    }

    /** 用户确认 Agent 提议的资料；只有待确认的会变，重复确认按未找到报回。 */
    fun confirmPending(id: String, nowMillis: Long = System.currentTimeMillis()): KnowledgeDocument = synchronized(lock) {
        val trimmed = id.trim()
        val state = read()
        val pending = state.documents.firstOrNull { it.id == trimmed && it.pending }
            ?: throw KnowledgeException(
                "KNOWLEDGE_NOT_PENDING",
                "知识库里没有待确认的资料「$trimmed」；可能已被确认或删除。",
            )
        val confirmed = pending.copy(status = KnowledgeStatus.Active)
        val next = State(state.documents.map { if (it.id == confirmed.id) confirmed else it }, state.deletedCount, state.unreadableLines)
        appendRecord(JSONObject().put("op", "confirm").put("id", confirmed.id).put("at", nowMillis), next)
        publish(next)
        confirmed
    }

    /**
     * 删一份资料。id 不存在时如实报未找到；删除不看体积上限——满了以后"删一份"必须还是能走的路。
     * 台账落盘之后才删块文件与没人引用的副本；删失败由下次启动的孤儿清理补。
     */
    fun delete(id: String): KnowledgeDocument = synchronized(lock) {
        val trimmed = id.trim()
        val state = read()
        val victim = state.documents.firstOrNull { it.id == trimmed }
            ?: throw KnowledgeException(
                "KNOWLEDGE_NOT_FOUND",
                "知识库里没有 id 为「$trimmed」的资料；用 knowledge_list 列出现存资料和它们的 id。",
            )
        val remaining = state.documents.filterNot { it.id == trimmed }
        val next = State(remaining, state.deletedCount + 1, state.unreadableLines)
        appendRecord(JSONObject().put("op", "delete").put("id", trimmed), next)
        publish(next)
        runCatching { chunkFile(trimmed).delete() }
        cleanupFiles(retired = listOf(victim), remaining = remaining)
        victim
    }

    /** 读一份资料的块正文；读不懂的行跳过并计数，由 [stats] 如实报出。 */
    fun chunksOf(docId: String): List<KnowledgeChunk> = synchronized(lock) {
        val file = chunkFile(docId)
        if (!file.isFile) return emptyList()
        readChunkFile(file, docId)
    }

    /** 全部已生效资料的块：块级索引的语料。待确认的资料不在这里——确认前不参与召回。 */
    fun activeChunks(): List<KnowledgeChunk> = synchronized(lock) {
        read().documents.filter { it.status == KnowledgeStatus.Active }.flatMap { chunksOf(it.id) }
    }

    /**
     * 清理没有任何资料再引用的副本、崩溃留下的导入临时文件，以及台账里已不存在的块文件。
     * 删除失败不在这里放大：台账状态已经落盘，下一次启动会再试一次。
     */
    fun cleanupOrphanedFiles(): Int = synchronized(lock) {
        val state = read()
        var removed = 0
        val referenced = state.documents.mapNotNull { runCatching { File(it.storedPath).canonicalPath }.getOrNull() }.toSet()
        if (fileDir.isDirectory) {
            fileDir.listFiles()?.filter { it.isFile }?.forEach { file ->
                val canonical = runCatching { file.canonicalPath }.getOrNull()
                if (canonical != null && canonical !in referenced && file.delete()) removed++
            }
        }
        val liveIds = state.documents.map { it.id }.toSet()
        if (chunkDir.isDirectory) {
            chunkDir.listFiles()?.filter { it.isFile }?.forEach { file ->
                val id = file.name.removeSuffix(".jsonl")
                if ((file.name.startsWith(".tmp-") || id !in liveIds) && file.delete()) removed++
            }
        }
        removed
    }

    private fun writeChunkFile(docId: String, chunks: List<KnowledgeChunk>) {
        ensureDir(chunkDir)
        val temp = File(chunkDir, ".tmp-" + UUID.randomUUID())
        val target = chunkFile(docId)
        try {
            FileOutputStream(temp).use { stream ->
                val writer = stream.writer(Charsets.UTF_8).buffered()
                chunks.forEach { chunk ->
                    writer.write(
                        JSONObject()
                            .put("i", chunk.ordinal)
                            .put("loc", chunk.locator)
                            .put("text", chunk.text)
                            .toString(),
                    )
                    writer.write("\n")
                }
                writer.flush()
                stream.fd.sync()
            }
            if (temp.renameTo(target)) return
            // Windows 不允许 rename 顶替已存在的目标；块文件按 id 命名，正常收录时目标不该在场。
            runCatching { target.delete() }
            if (!temp.renameTo(target)) {
                throw KnowledgeException("KNOWLEDGE_WRITE_FAILED", "资料正文没能落盘，请重试。")
            }
        } catch (failure: IOException) {
            throw KnowledgeException("KNOWLEDGE_WRITE_FAILED", "资料正文没能落盘：${failure.message}", failure)
        } finally {
            if (temp.exists()) temp.delete()
        }
    }

    private fun readChunkFile(file: File, docId: String): List<KnowledgeChunk> {
        val chunks = mutableListOf<KnowledgeChunk>()
        val lines = try {
            file.readLines(Charsets.UTF_8)
        } catch (_: IOException) {
            return emptyList()
        }
        lines.forEach { line ->
            val trimmed = line.trim()
            if (trimmed.isEmpty()) return@forEach
            val record = runCatching { JSONObject(trimmed) }.getOrNull() ?: return@forEach
            val text = record.optString("text")
            if (text.isEmpty()) return@forEach
            chunks += KnowledgeChunk(
                docId = docId,
                ordinal = record.optInt("i", chunks.size),
                locator = record.optString("loc"),
                text = text,
            )
        }
        return chunks
    }

    private fun countUnreadableChunkLines(file: File): Int {
        val lines = runCatching { file.readLines(Charsets.UTF_8) }.getOrNull() ?: return 0
        return lines.count { line ->
            val trimmed = line.trim()
            trimmed.isNotEmpty() && runCatching { JSONObject(trimmed).optString("text") }.getOrNull().isNullOrEmpty()
        }
    }

    private fun chunkFile(docId: String): File {
        require(DOCUMENT_ID.matches(docId)) { "知识库资料 id 不合法" }
        return File(chunkDir, "$docId.jsonl")
    }

    private fun cleanupFiles(retired: List<KnowledgeDocument>, remaining: List<KnowledgeDocument>) {
        val referenced = remaining.mapNotNull { runCatching { File(it.storedPath).canonicalPath }.getOrNull() }.toSet()
        retired.forEach { document ->
            val file = File(document.storedPath)
            val canonical = runCatching { file.canonicalPath }.getOrNull() ?: return@forEach
            if (canonical !in referenced && isOwnedFile(canonical)) {
                runCatching { file.delete() }
            }
        }
    }

    private fun isOwnedFile(path: String): Boolean {
        val root = runCatching { fileDir.canonicalFile }.getOrNull() ?: return false
        val target = runCatching { File(path).canonicalFile }.getOrNull() ?: return false
        return target.parentFile == root
    }

    /** 配额按整库算：原始副本与块正文都占空间，只算 files/ 会让上限被数倍突破。 */
    private fun storedUsageBytesLocked(exclude: File?): Long =
        directoryBytesLocked(fileDir, exclude) + directoryBytesLocked(chunkDir, null)

    private fun directoryBytesLocked(dir: File, exclude: File?): Long =
        dir.listFiles()?.filter { it.isFile && it != exclude && !it.name.startsWith(".import-") }
            ?.sumOf { it.length() } ?: 0L

    private fun read(): State {
        val stamp = FileStamp.of(journal)
        val cached = cachedState
        if (cached != null && cachedStamp == stamp) return cached
        val state = replay()
        cachedState = state
        cachedStamp = FileStamp.of(journal)
        return state
    }

    /** 写完把新状态直接挂回缓存，不再整份重放；口径与档案层一致。 */
    private fun publish(next: State) {
        cachedState = next
        cachedStamp = FileStamp.of(journal)
    }

    /** 重放整份台账；读不懂的行数出来如实报，不当成"不存在"。 */
    private fun replay(): State {
        if (!journal.exists()) return State(emptyList(), 0, 0)
        val lines = try {
            journal.readLines(Charsets.UTF_8)
        } catch (failure: IOException) {
            throw KnowledgeException("KNOWLEDGE_READ_FAILED", "读不到知识库台账：${failure.message}", failure)
        }
        val live = LinkedHashMap<String, KnowledgeDocument>()
        var deleted = 0
        var unreadable = 0
        lines.forEach { line ->
            val trimmed = line.trim()
            if (trimmed.isEmpty()) return@forEach
            val record = runCatching { JSONObject(trimmed) }.getOrNull()
            if (record == null) {
                unreadable++
                return@forEach
            }
            when (record.optString("op")) {
                "add" -> {
                    val document = record.toDocument()
                    if (document == null) unreadable++ else live[document.id] = document
                }
                "delete" -> if (live.remove(record.optString("id")) != null) deleted++
                "confirm" -> {
                    val id = record.optString("id")
                    val pending = live[id]
                    if (pending == null || !pending.pending) {
                        unreadable++
                    } else {
                        live[id] = pending.copy(status = KnowledgeStatus.Active)
                    }
                }
                else -> unreadable++
            }
        }
        return State(live.values.toList(), deleted, unreadable)
    }

    private fun JSONObject.toDocument(): KnowledgeDocument? {
        val id = optString("id")
        val title = optString("title")
        val format = KnowledgeFormat.from(optString("format")) ?: return null
        val stored = optString("stored")
        val sha = optString("sha256")
        if (id.isEmpty() || title.isEmpty() || stored.isEmpty() || sha.isEmpty()) return null
        // 台账可被迁移包整体替换：id 会拼进块文件名，不能越出资料库；stored 只用于删除，
        // 清理路径已有 isOwnedFile 把关，这里不再限制（旧台账里可能是别处的绝对路径）。
        if (!DOCUMENT_ID.matches(id)) return null
        val notes = optJSONArray("notes")?.let { array -> (0 until array.length()).map(array::getString) }.orEmpty()
        return KnowledgeDocument(
            id = id,
            title = title,
            origin = KnowledgeOrigin.from(optString("origin")) ?: KnowledgeOrigin.Agent,
            status = KnowledgeStatus.from(optString("status")) ?: KnowledgeStatus.Active,
            format = format,
            sourceLocator = optString("source"),
            storedPath = stored,
            mime = optString("mime").takeIf { it.isNotEmpty() },
            sizeBytes = optLong("size"),
            sha256 = sha,
            chunkCount = optInt("chunks"),
            textChars = optLong("chars"),
            createdAtMillis = optLong("at"),
            notes = notes,
        )
    }

    private fun KnowledgeDocument.toRecord(op: String): JSONObject = JSONObject()
        .put("op", op)
        .put("id", id)
        .put("title", title)
        .put("origin", origin.wire)
        .put("status", status.wire)
        .put("format", format.wire)
        .put("source", sourceLocator)
        .put("stored", storedPath)
        .put("mime", mime ?: JSONObject.NULL)
        .put("size", sizeBytes)
        .put("sha256", sha256)
        .put("chunks", chunkCount)
        .put("chars", textChars)
        .put("at", createdAtMillis)
        .put("notes", JSONArray(notes))

    /** 追加一行，然后按"写完之后的台账"决定要不要压一次；残行补换行、失败截回，口径与档案层一致。 */
    private fun appendRecord(record: JSONObject, next: State) {
        ensureDir(libraryDir)
        val lengthBefore = journal.length()
        try {
            FileOutputStream(journal, true).use { stream ->
                if (lengthBefore > 0L && !endsWithNewline()) stream.write('\n'.code)
                stream.write(record.toString().toByteArray(Charsets.UTF_8))
                stream.write('\n'.code)
                stream.flush()
                stream.fd.sync()
            }
        } catch (failure: IOException) {
            truncateTo(lengthBefore)
            throw KnowledgeException("KNOWLEDGE_WRITE_FAILED", "知识库台账没能落盘：${failure.message}", failure)
        }
        if (shouldCompact(next)) {
            try {
                compact(next)
                compactWarning = null
            } catch (failure: KnowledgeException) {
                compactWarning = failure.message
            }
        }
    }

    private fun endsWithNewline(): Boolean = try {
        RandomAccessFile(journal, "r").use { file ->
            val length = file.length()
            if (length == 0L) true else {
                file.seek(length - 1)
                file.read() == '\n'.code
            }
        }
    } catch (_: IOException) {
        false
    }

    private fun truncateTo(length: Long) {
        runCatching { RandomAccessFile(journal, "rw").use { it.setLength(length) } }
    }

    private fun shouldCompact(next: State): Boolean {
        val total = journal.length()
        return total > COMPACT_TRIGGER_BYTES && total - liveBytes(next) > COMPACT_SLACK_BYTES
    }

    private fun liveBytes(state: State): Long =
        state.documents.sumOf { it.toRecord("add").toString().toByteArray(Charsets.UTF_8).size.toLong() + 1 }

    private fun compact(state: State) {
        val temp = File(libraryDir, "$JOURNAL_NAME.tmp")
        ensureDir(libraryDir)
        try {
            FileOutputStream(temp).use { stream ->
                val writer = stream.writer(Charsets.UTF_8).buffered()
                state.documents.forEach { document ->
                    writer.write(document.toRecord("add").toString())
                    writer.write("\n")
                }
                writer.flush()
                stream.fd.sync()
            }
            // POSIX 上 rename 原子顶替；只有改名失败才退成"先让开旧的再改名"，让到 .old 而不是删掉旧的。
            if (temp.renameTo(journal)) return
            val backup = File(libraryDir, "$JOURNAL_NAME.old")
            runCatching { backup.delete() }
            if (!journal.renameTo(backup)) {
                temp.delete()
                throw KnowledgeException(
                    "KNOWLEDGE_COMPACT_FAILED",
                    "压缩后的台账没能替换旧台账；记录都还在旧台账里，只是已删除的资料没被回收",
                )
            }
            if (!temp.renameTo(journal)) {
                val restored = backup.renameTo(journal)
                throw KnowledgeException(
                    "KNOWLEDGE_COMPACT_FAILED",
                    if (restored) {
                        "压缩后的台账没能换上；旧台账已放回原位，记录都还在"
                    } else {
                        "压缩中断，且旧台账没能放回原位；资料记录还在 $JOURNAL_NAME.old 里，" +
                            "在它被搬回 $JOURNAL_NAME 之前检索读不到这些资料"
                    },
                )
            }
            runCatching { backup.delete() }
        } catch (failure: IOException) {
            temp.delete()
            throw KnowledgeException("KNOWLEDGE_COMPACT_FAILED", "压缩知识库台账失败：${failure.message}；记录都还在旧台账里", failure)
        }
    }

    private fun ensureDir(dir: File) {
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) {
            throw KnowledgeException("KNOWLEDGE_WRITE_FAILED", "无法创建知识库目录 $dir")
        }
    }

    private fun extensionFor(displayName: String, mime: String?): String {
        val fromName = displayName.substringAfterLast('.', "").lowercase()
            .filter { it.isLetterOrDigit() }.take(8)
        if (fromName.isNotEmpty()) return fromName
        return when (mime?.lowercase()) {
            "application/pdf" -> "pdf"
            "text/plain" -> "txt"
            "text/markdown" -> "md"
            "text/html" -> "html"
            "text/csv" -> "csv"
            "application/json" -> "json"
            else -> "bin"
        }
    }

    private fun newId(): String = "k_" + UUID.randomUUID().toString().replace("-", "").take(12)

    internal data class State(val documents: List<KnowledgeDocument>, val deletedCount: Int, val unreadableLines: Int)

    internal data class Stats(
        val activeDocuments: Int,
        val pendingDocuments: Int,
        val journalBytes: Long,
        val liveBytes: Long,
        val storedBytes: Long,
        val textChars: Long,
        val deletedDocuments: Int,
        val unreadableLines: Int,
        val unreadableChunkLines: Int,
    )

    data class Usage(val documents: Int, val pendingDocuments: Int, val bytes: Long, val maxBytes: Long)

    private class FileStamp(val exists: Boolean, val length: Long, val lastModified: Long) {
        override fun equals(other: Any?): Boolean = other is FileStamp &&
            exists == other.exists && length == other.length && lastModified == other.lastModified

        override fun hashCode(): Int = listOf(exists, length, lastModified).hashCode()

        companion object {
            fun of(file: File): FileStamp = FileStamp(file.exists(), file.length(), file.lastModified())
        }
    }

    internal companion object {
        const val MAX_FILE_BYTES = 64L * 1024 * 1024
        const val MAX_TOTAL_BYTES = 1024L * 1024 * 1024
        const val MAX_DOCUMENTS = 5_000
        const val MAX_CHUNKS_PER_DOC = 4_000
        const val MAX_TITLE_CHARS = 200
        const val MAX_LOCATOR_CHARS = 2_048
        const val MAX_NOTES = 12
        const val MAX_NOTE_CHARS = 300
        const val COMPACT_TRIGGER_BYTES = 512L * 1024
        const val COMPACT_SLACK_BYTES = 128L * 1024
        private const val DIRECTORY_NAME = "knowledge"
        private const val FILE_DIRECTORY_NAME = "files"
        private const val CHUNK_DIRECTORY_NAME = "chunks"
        private const val JOURNAL_NAME = "documents.jsonl"
        /** 正常 id 形如 `k_1a2b3c4d5e6f`；只允许字母数字与下划线，拼文件名时不会越层。 */
        private val DOCUMENT_ID = Regex("[A-Za-z0-9_-]{1,64}")
    }
}