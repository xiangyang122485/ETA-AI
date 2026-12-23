package io.github.mangi.eta.agent.memory

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/** 档案记忆的分类；只影响召回时的权重与筛选，不改变正文。 */
internal enum class MemoryArchiveKind(val wire: String) {
    Fact("fact"),
    Preference("preference"),
    Project("project"),
    Procedure("procedure"),
    Episode("episode"),
    Decision("decision"),
    ;

    companion object {
        val wires: List<String> = entries.map(MemoryArchiveKind::wire)

        fun from(wire: String): MemoryArchiveKind? = entries.firstOrNull { it.wire == wire }
    }
}

/**
 * 一条档案记忆。
 *
 * 只有 [createdAtMillis] 一个时间：改一条事实的做法是记新的一条并声明 `supersedes`，旧那条随即出局，
 * 于是"最新的档案"就是"当前成立的事实"，不需要一列永远等于另一列的更新时间。
 */
internal data class MemoryArchiveEntry(
    val id: String,
    val kind: MemoryArchiveKind,
    val text: String,
    val tags: List<String>,
    val createdAtMillis: Long,
    val sourceConversation: String?,
    val resource: MemoryResource? = null,
    val source: MemoryArchiveSource = MemoryArchiveSource.Agent,
    val status: MemoryArchiveStatus = MemoryArchiveStatus.Active,
) {
    val pending: Boolean get() = status == MemoryArchiveStatus.Pending
}

internal open class MemoryArchiveException(
    val code: String,
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

/**
 * MEMORY.md 之外的档案层：只追加、按需召回，永远不进系统提示前缀。
 *
 * 为什么另起一层：`MEMORY.md` 每轮都注入，预算按上下文窗口比例给（[AgentMemoryContextBuilder]），
 * 它越大越会把缓存前缀顶穿——精选层必须保持小。而"记了多少"不该等于"注入多少"，所以档案条目
 * 只落盘、只在 `memory_recall` 命中时才回到模型面前，容量与注入预算彻底脱钩。
 *
 * 落盘用追加式 JSONL：写一条 = 往文件尾追加一行，不做整份读改写。压缩只在噪声足够大时才发生
 * （被 supersede/forget 掉的行超过触发线），整份重写走"写临时文件再改名"，中途被系统杀掉只会留下
 * 旧文件或多一个临时文件，不会留下半个档案库。
 *
 * 体积上限钉在**在用的正文**上，而不是日志文件多大：死行把文件撑大是压缩该管的事，
 * 拿文件大小说"档案满了"等于把删除一起堵死——越删越写不进去，用户被锁在超限状态里。
 */
internal class MemoryArchiveStore(
    rootDir: File,
    private val maxResourceBytes: Long = MAX_RESOURCE_BYTES,
    private val maxTotalResourceBytes: Long = MAX_TOTAL_RESOURCE_BYTES,
) {
    private val archiveDir = File(rootDir, DIRECTORY_NAME)
    private val resourceDir = File(rootDir, RESOURCE_DIRECTORY_NAME)
    private val journal = File(archiveDir, JOURNAL_NAME)
    private val lock = Any()

    private var cachedState: State? = null
    private var cachedStamp: FileStamp? = null
    private var compactWarning: String? = null

    fun entries(): List<MemoryArchiveEntry> = synchronized(lock) { read().entries }

    fun stats(): Stats = synchronized(lock) {
        val state = read()
        Stats(
            activeEntries = state.entries.size,
            journalBytes = journal.length(),
            liveBytes = liveBytes(state),
            textChars = state.entries.sumOf { it.text.length.toLong() },
            supersededEntries = state.supersededCount,
            unreadableLines = state.unreadableLines,
        )
    }

    /**
     * 取走"上一次追加成功了、但随后的压缩没完成"的说明。
     *
     * 压缩失败不能让工具回 `ok=false`：那一行在压缩之前就已经 flush + fsync，模型收到失败会重记一遍，
     * 迎头撞上 [MemoryArchiveDuplicate]。它只需要知道"记录在、空间没回收"。
     */
    fun consumeCompactWarning(): String? = synchronized(lock) {
        compactWarning.also { compactWarning = null }
    }

    /**
     * 看一眼那条压缩说明，不取走。
     *
     * 取走只属于写入那条回执：`memory_recall` 也走同一个 statsJson，一次纯检索把警告消费掉，
     * 回执里就会出现"本条已写入磁盘"这种本次根本没写过的话，而真正该收到警告的那条写入反而收不到。
     */
    fun peekCompactWarning(): String? = synchronized(lock) { compactWarning }

    /**
     * 记一条。文本与已有条目归一化后相同的，不再写第二份，改为把已有那条的 id 报回去。
     *
     * 不去重这条档案就会在几周内变成同一个事实的十种写法，召回排名会被同义条目挤满——
     * 精选层靠"提示模型别写重复"约束得住（它总共几百行），档案层没有那个人眼。
     */
    fun remember(
        kind: MemoryArchiveKind,
        text: String,
        tags: List<String>,
        supersedes: List<String>,
        sourceConversation: String?,
        nowMillis: Long,
        resource: MemoryResource? = null,
        source: MemoryArchiveSource = MemoryArchiveSource.Agent,
        status: MemoryArchiveStatus = MemoryArchiveStatus.Active,
    ): MemoryArchiveEntry = synchronized(lock) {
        val body = text.trim()
        if (body.isEmpty()) {
            throw MemoryArchiveException("MEMORY_ENTRY_EMPTY", "档案正文不得为空；删除已有条目使用 memory_forget。")
        }
        if (body.length > MAX_ENTRY_TEXT_CHARS) {
            throw MemoryArchiveException(
                "MEMORY_ENTRY_TOO_LARGE",
                "单条档案最多 $MAX_ENTRY_TEXT_CHARS 字，这次有 ${body.length} 字；" +
                    "请把它拆成几条各自完整的事实，或先压成一句结论。",
            )
        }
        if (io.github.mangi.eta.core.SensitiveText.isSensitive(body)) {
            throw MemoryArchiveException(
                "MEMORY_SENSITIVE_CONTENT",
                "正文里出现了凭据或验证码形态的文本，不能写进长期记忆；去掉这类内容后再记。",
            )
        }
        val normalizedResource = resource?.let { normalizeResource(it) }
        if (resource != null) {
            val description = body.filterNot(Char::isWhitespace)
            if (description.length < MemoryResourcePolicy.MIN_DESCRIPTION_CHARS) {
                throw MemoryArchiveException(
                    "MEMORY_RESOURCE_NEEDS_REASON",
                    "资源记忆需要一段说明，至少 ${MemoryResourcePolicy.MIN_DESCRIPTION_CHARS} 个字：" +
                        "写清这是什么、以后在什么情况下会再用到；只写文件名或「记住这个」无法判断是否值得保留。",
                )
            }
        }
        if (status == MemoryArchiveStatus.Pending && resource == null) {
            throw MemoryArchiveException("MEMORY_ENTRY_INVALID", "只有资源记忆可以进入待确认状态。")
        }
        // 硬闸：Agent 主动写资源只能进待确认，不能靠参数直接生效；用户上传才是直接生效的那条路。
        if (normalizedResource != null && source == MemoryArchiveSource.Agent &&
            status != MemoryArchiveStatus.Pending
        ) {
            throw MemoryArchiveException(
                "MEMORY_ENTRY_INVALID",
                "Agent 主动记下的资源必须先等用户确认，不能直接生效。",
            )
        }
        val state = read()
        val bodyKey = dedupKey(body)
        val duplicate = state.entries.firstOrNull { dedupKey(it.text) == bodyKey }
        if (duplicate != null) {
            throw MemoryArchiveDuplicate(duplicate)
        }
        val unknown = supersedes.filterNot { id -> state.entries.any { it.id == id } }
        if (unknown.isNotEmpty()) {
            throw MemoryArchiveException(
                "MEMORY_SUPERSEDE_NOT_FOUND",
                "要取代的条目已不在档案里：${unknown.joinToString()}；" +
                    "先按新内容重新 memory_recall 取回现存条目的 id，或者不带 supersedes 直接记。",
            )
        }
        val entry = MemoryArchiveEntry(
            id = newId(),
            kind = kind,
            text = body,
            tags = tags.map(String::trim).filter(String::isNotEmpty).distinct().take(MAX_TAGS_PER_ENTRY),
            createdAtMillis = nowMillis,
            sourceConversation = sourceConversation?.take(MAX_SOURCE_CHARS),
            resource = normalizedResource,
            source = source,
            status = status,
        )
        val retired = supersedes.toSet()
        val next = State(
            state.entries.filterNot { it.id in retired } + entry,
            state.supersededCount + retired.size,
            state.unreadableLines,
        )
        // 容量按"记完之后的档案"算：被 supersede 的条目这一轮就出局了。拿追加之前的体积去拦，
        // 会让"改写一条"在接近上限时反而写不进去——上限把更新的路堵死，档案只剩删了重记一条路。
        if (next.entries.size > MAX_ACTIVE_ENTRIES) {
            throw MemoryArchiveException(
                "MEMORY_ARCHIVE_FULL",
                "档案已有 ${next.entries.size} 条，超过 $MAX_ACTIVE_ENTRIES 条上限；" +
                    "先用 memory_forget 删掉过期或被取代的条目，或把它们合并成一条结论再记。",
            )
        }
        if (liveBytes(next) > MAX_LIVE_BYTES) {
            throw MemoryArchiveException(
                "MEMORY_ARCHIVE_FULL",
                "档案当前正文已接近 ${MAX_LIVE_BYTES / 1024 / 1024} MiB 上限（本条 ${body.length} 字无法写入）；" +
                    "用 memory_forget 删除过期或被取代的条目可释放容量；删除操作不受该上限限制。",
            )
        }
        val record = JSONObject()
            .put("op", "remember")
            .put("id", entry.id)
            .put("kind", kind.wire)
            .put("text", entry.text)
            .put("tags", JSONArray(entry.tags))
            .put("at", entry.createdAtMillis)
            .put("conversation", entry.sourceConversation ?: JSONObject.NULL)
            .put("supersedes", JSONArray(supersedes))
            .put("source", entry.source.wire)
            .put("status", entry.status.wire)
            .apply { entry.resource?.let { put("resource", it.toJson()) } }
        appendRecord(record, next)
        publish(next)
        cleanupResources(retiredEntries = state.entries.filter { it.id in retired }, remaining = next.entries)
        entry
    }

    /** 用户确认 Agent 提议的资源记忆；只有待确认的条目会变，重复确认按未找到报回。 */
    fun confirmPending(id: String, nowMillis: Long = System.currentTimeMillis()): MemoryArchiveEntry = synchronized(lock) {
        val trimmed = id.trim()
        val state = read()
        val pending = state.entries.firstOrNull { it.id == trimmed && it.status == MemoryArchiveStatus.Pending }
            ?: throw MemoryArchiveException(
                "MEMORY_ENTRY_NOT_PENDING",
                "档案里没有待确认的条目「$trimmed」；可能已被确认、忽略或删除。",
            )
        val confirmed = pending.copy(status = MemoryArchiveStatus.Active)
        val next = State(state.entries.map { if (it.id == confirmed.id) confirmed else it }, state.supersededCount, state.unreadableLines)
        appendRecord(
            JSONObject()
                .put("op", "confirm")
                .put("id", confirmed.id)
                .put("at", nowMillis),
            next,
        )
        publish(next)
        confirmed
    }

    /**
     * 删一条。id 不存在时如实报未找到，不许回一个 `ok=true removed=false` 让模型以为处理过了。
     *
     * 删除**不看**体积上限：档案满了以后，"删掉一条"必须是还能走的那条路，否则正文顶到上限就再也减不下来，
     * 上限反而把用户锁死在超限状态里。
     */
    fun forget(id: String): MemoryArchiveEntry {
        val trimmed = id.trim()
        return synchronized(lock) {
            val state = read()
            val victim = state.entries.firstOrNull { it.id == trimmed }
                ?: throw MemoryArchiveException(
                    "MEMORY_ENTRY_NOT_FOUND",
                    "档案里没有 id 为「$trimmed」的条目（可能已被取代或已删除）；" +
                        "不带 query 调一次 memory_recall 就能列出现存条目和它们的 id。",
                )
            val remaining = state.entries.filterNot { it.id == trimmed }
            val next = State(remaining, state.supersededCount + 1, state.unreadableLines)
            appendRecord(JSONObject().put("op", "forget").put("id", trimmed), next)
            publish(next)
            cleanupResources(retiredEntries = listOf(victim), remaining = remaining)
            victim
        }
    }

    /**
     * 把一份图片或文件复制进应用私有目录，返回可以直接写进档案的索引。
     *
     * 原始来源可能是相册里的 content://、别的应用给的临时授权或 /data/local/tmp 下的中间产物；
     * 只记地址的话，地址失效时"记住"的内容就悄悄没了。副本按内容哈希命名，同一份内容重复导入不会多占空间。
     */
    fun importResource(
        type: MemoryResourceType,
        displayName: String,
        mime: String?,
        open: () -> InputStream,
    ): MemoryResource {
        if (type == MemoryResourceType.Link) {
            throw MemoryArchiveException("MEMORY_RESOURCE_INVALID", "链接不需要复制文件，直接把 URL 交给记忆。")
        }
        return synchronized(lock) {
            ensureResourceDir()
            val safeName = MemoryResourcePolicy.sanitizeDisplayName(displayName)
            val temp = File(resourceDir, ".import-" + UUID.randomUUID())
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
                                if (total > maxResourceBytes) {
                                    throw MemoryArchiveException(
                                        "MEMORY_RESOURCE_TOO_LARGE",
                                        "单个资源最多 ${maxResourceBytes / 1024 / 1024} MiB，" +
                                            "这次超过上限；请压缩图片或换一个更小的文件。",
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
                    throw MemoryArchiveException("MEMORY_RESOURCE_WRITE_FAILED", "资源没能复制进来：${failure.message}", failure)
                }
                if (total == 0L) {
                    throw MemoryArchiveException("MEMORY_RESOURCE_EMPTY", "选中的文件是空的，没有可保存的内容。")
                }
                val imageFormat = if (type == MemoryResourceType.Image) {
                    MemoryResourcePolicy.imageFormat(temp) ?: throw MemoryArchiveException(
                        "MEMORY_RESOURCE_NOT_IMAGE",
                        "文件头不是受支持的位图格式（JPEG、PNG、WebP、GIF、BMP、TIFF、HEIF、AVIF），" +
                            "不能按图片保存；如果它是文档，请按文件保存。",
                    )
                } else {
                    null
                }
                val extension = imageFormat ?: MemoryResourcePolicy.extensionFor(type, mime, safeName)
                val sha = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xFF) }
                val target = File(resourceDir, "$sha.$extension")
                if (target.exists()) {
                    temp.delete()
                } else {
                    val used = resourceUsageBytesLocked(exclude = temp)
                    if (used + total > maxTotalResourceBytes) {
                        throw MemoryArchiveException(
                            "MEMORY_RESOURCE_STORAGE_FULL",
                            "附加记忆的存储已接近 ${maxTotalResourceBytes / 1024 / 1024} MiB 上限；" +
                                "删除不再需要的资源记忆后再添加。",
                        )
                    }
                    if (!temp.renameTo(target)) {
                        throw MemoryArchiveException("MEMORY_RESOURCE_WRITE_FAILED", "资源没能放到记忆目录里，请重试。")
                    }
                }
                MemoryResource(
                    type = type,
                    locator = target.absolutePath,
                    title = safeName,
                    mime = mime?.lowercase()?.take(100),
                    sizeBytes = total,
                    sha256 = sha,
                )
            } finally {
                if (temp.exists()) temp.delete()
            }
        }
    }

    /** 资源条目只认应用私有目录里的副本；外部路径会随来源失效，不能写进长期记忆。 */
    fun isOwnedResource(path: String): Boolean {
        val file = File(path)
        if (!file.isAbsolute) return false
        val root = runCatching { resourceDir.canonicalFile }.getOrNull() ?: return false
        val target = runCatching { file.canonicalFile }.getOrNull() ?: return false
        return target.parentFile == root
    }

    fun resourceUsage(): ResourceUsage = synchronized(lock) {
        val entries = read().entries
        ResourceUsage(
            resourceEntries = entries.count { it.resource != null },
            pendingEntries = entries.count { it.pending },
            bytes = resourceUsageBytesLocked(exclude = null),
        )
    }

    /**
     * 清理没有任何条目再引用、且崩溃留下的导入临时文件。
     *
     * 档案条目被取代或删除后，副本如果没人回收，用户看到的是"已经删了"，磁盘上却还留着那份图片。
     * 删除失败不在这里放大：真正的条目状态已经落盘，下一次启动会再试一次。
     */
    fun cleanupOrphanedResources(): Int = synchronized(lock) {
        if (!resourceDir.isDirectory) return 0
        val referenced = read().entries.mapNotNull { it.resource?.takeIf { resource -> resource.type != MemoryResourceType.Link } }
            .mapNotNull { runCatching { File(it.locator).canonicalPath }.getOrNull() }
            .toSet()
        var removed = 0
        resourceDir.listFiles()?.filter { it.isFile }?.forEach { resourceFile ->
            val canonical = runCatching { resourceFile.canonicalPath }.getOrNull()
            if (canonical != null && canonical !in referenced) {
                if (resourceFile.delete()) removed++
            }
        }
        removed
    }

    private fun normalizeResource(resource: MemoryResource): MemoryResource = when (resource.type) {
        MemoryResourceType.Link -> {
            val url = MemoryResourcePolicy.normalizeLink(resource.locator)
            MemoryResource(
                type = MemoryResourceType.Link,
                locator = url,
                title = MemoryResourcePolicy.sanitizeDisplayName(
                    resource.title,
                    MemoryResourcePolicy.linkTitle(url),
                ),
            )
        }
        MemoryResourceType.Image, MemoryResourceType.File -> {
            val file = File(resource.locator)
            if (!file.isAbsolute) {
                throw MemoryArchiveException("MEMORY_RESOURCE_INVALID", "资源路径必须是绝对路径。")
            }
            if (!file.isFile || !file.canRead()) {
                throw MemoryArchiveException("MEMORY_RESOURCE_UNAVAILABLE", "资源文件当前不可读，无法写入记忆。")
            }
            if (!isOwnedResource(file.absolutePath)) {
                throw MemoryArchiveException(
                    "MEMORY_RESOURCE_NOT_IMPORTED",
                    "资源必须先复制进应用私有目录再写入记忆；外部路径会随来源失效。",
                )
            }
            if (resource.type == MemoryResourceType.Image && MemoryResourcePolicy.imageFormat(file) == null) {
                throw MemoryArchiveException("MEMORY_RESOURCE_NOT_IMAGE", "文件头不是受支持的位图格式。")
            }
            MemoryResource(
                type = resource.type,
                locator = file.canonicalPath,
                title = MemoryResourcePolicy.sanitizeDisplayName(resource.title, file.name),
                mime = resource.mime?.lowercase()?.take(100),
                sizeBytes = file.length(),
                sha256 = resource.sha256,
            )
        }
    }

    private fun cleanupResources(retiredEntries: List<MemoryArchiveEntry>, remaining: List<MemoryArchiveEntry>) {
        val referenced = remaining.mapNotNull { it.resource?.takeIf { resource -> resource.type != MemoryResourceType.Link } }
            .mapNotNull { runCatching { File(it.locator).canonicalPath }.getOrNull() }
            .toSet()
        retiredEntries.mapNotNull { it.resource?.takeIf { resource -> resource.type != MemoryResourceType.Link } }
            .forEach { resource ->
                val resourceFile = File(resource.locator)
                val canonical = runCatching { resourceFile.canonicalPath }.getOrNull() ?: return@forEach
                if (canonical !in referenced && isOwnedResource(canonical)) {
                    runCatching { resourceFile.delete() }
                }
            }
    }

    private fun resourceUsageBytesLocked(exclude: File?): Long =
        resourceDir.listFiles()?.filter { it.isFile && it != exclude }?.sumOf { it.length() } ?: 0L

    private fun ensureResourceDir() {
        if (!resourceDir.isDirectory && !resourceDir.mkdirs() && !resourceDir.isDirectory) {
            throw MemoryArchiveException("MEMORY_RESOURCE_WRITE_FAILED", "无法创建资源记忆目录 $resourceDir")
        }
    }

    data class ResourceUsage(
        val resourceEntries: Int,
        val pendingEntries: Int,
        val bytes: Long,
    )

    private fun read(): State {
        val stamp = FileStamp.of(journal)
        val cached = cachedState
        if (cached != null && cachedStamp == stamp) return cached
        val state = replay()
        cachedState = state
        cachedStamp = FileStamp.of(journal)
        return state
    }

    /**
     * 写完把新状态直接挂回缓存，不再整份重放。
     *
     * 之前写完就清缓存：下一次读要把整份日志重放一遍（2 万条、8 MiB 实测 219–253 ms），而模型一轮里通常是
     * "记一条、再召回"，等于每记一条都白付一次全量重读。走到这里说明 [appendRecord] 已经 flush + fsync 成功，
     * "记下了"这句话仍然落在写盘这个事实之后；缓存戳按写完之后的文件重新取，别的进程动过文件照样会被下一次读发现。
     */
    private fun publish(next: State) {
        cachedState = next
        cachedStamp = FileStamp.of(journal)
    }

    /**
     * 重放整份日志。
     *
     * 读不懂的行不能当成"不存在"：断电或写盘失败留下的半行会让那条记忆彻底消失，
     * 而模型会拿着"档案里没有"去回答用户。这里把它们数出来，由工具结果如实报给模型。
     */
    private fun replay(): State {
        if (!journal.exists()) return State(emptyList(), 0, 0)
        val lines = try {
            journal.readLines(Charsets.UTF_8)
        } catch (failure: IOException) {
            throw MemoryArchiveException("MEMORY_ARCHIVE_READ_FAILED", "读不到档案日志：${failure.message}", failure)
        }
        val live = LinkedHashMap<String, MemoryArchiveEntry>()
        var superseded = 0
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
                "remember" -> {
                    val entry = record.toEntry()
                    if (entry == null) {
                        unreadable++
                        return@forEach
                    }
                    record.optJSONArray("supersedes")?.let { ids ->
                        for (index in 0 until ids.length()) {
                            if (live.remove(ids.getString(index)) != null) superseded++
                        }
                    }
                    live[entry.id] = entry
                }
                "forget" -> if (live.remove(record.optString("id")) != null) superseded++
                "confirm" -> {
                    val id = record.optString("id")
                    val pending = live[id]
                    if (pending == null || pending.status != MemoryArchiveStatus.Pending) {
                        unreadable++
                    } else {
                        live[id] = pending.copy(status = MemoryArchiveStatus.Active)
                    }
                }
                else -> unreadable++
            }
        }
        return State(live.values.toList(), superseded, unreadable)
    }

    private fun JSONObject.toEntry(): MemoryArchiveEntry? {
        val id = optString("id")
        val text = optString("text")
        val kind = MemoryArchiveKind.from(optString("kind")) ?: return null
        if (id.isEmpty() || text.isEmpty()) return null
        val tags = optJSONArray("tags")?.let { array -> (0 until array.length()).map(array::getString) }.orEmpty()
        return MemoryArchiveEntry(
            id = id,
            kind = kind,
            text = text,
            tags = tags,
            createdAtMillis = optLong("at"),
            sourceConversation = optString("conversation").takeIf { it.isNotEmpty() },
            resource = optJSONObject("resource")?.toResource(),
            source = MemoryArchiveSource.from(optString("source")) ?: MemoryArchiveSource.Agent,
            status = MemoryArchiveStatus.from(optString("status")) ?: MemoryArchiveStatus.Active,
        )
    }

    private fun JSONObject.toResource(): MemoryResource? {
        val type = MemoryResourceType.from(optString("type")) ?: return null
        val locator = optString("locator")
        if (locator.isEmpty()) return null
        return MemoryResource(
            type = type,
            locator = locator,
            title = optString("title"),
            mime = optString("mime").takeIf { it.isNotEmpty() },
            sizeBytes = if (has("size_bytes")) optLong("size_bytes") else null,
            sha256 = optString("sha256").takeIf { it.isNotEmpty() },
        )
    }

    private fun MemoryResource.toJson(): JSONObject = JSONObject()
        .put("type", type.wire)
        .put("locator", locator)
        .put("title", title)
        .put("mime", mime ?: JSONObject.NULL)
        .put("size_bytes", sizeBytes ?: JSONObject.NULL)
        .put("sha256", sha256 ?: JSONObject.NULL)

    /**
     * 追加一行，然后按"写完之后的档案"决定要不要压一次。
     *
     * [next] 必须是**含**这一行的状态：压缩是把活条目整份重写成干净日志，拿追加之前的状态去压，
     * 就等于把刚答应记下的那条抹掉——模型那边已经收到"记下了"。
     */
    private fun appendRecord(record: JSONObject, next: State) {
        ensureDir()
        val lengthBefore = journal.length()
        try {
            FileOutputStream(journal, true).use { stream ->
                // 上一次写入被断电或磁盘写满截断时，文件尾会留下一行没有换行的半条记录。
                // 直接接着追加会把新记录拼到残行后面，两条一起变成读不懂的一行——先补一个换行，
                // 让残行只吞掉它自己（残行本身计入 unreadableLines，会如实报给模型）。
                if (lengthBefore > 0L && !endsWithNewline()) stream.write('\n'.code)
                stream.write(record.toString().toByteArray(Charsets.UTF_8))
                stream.write('\n'.code)
                stream.flush()
                stream.fd.sync()
            }
        } catch (failure: IOException) {
            // 写了一半失败（典型是磁盘满）同样会留下残行；截回写之前的长度，下一次追加才干净。
            truncateTo(lengthBefore)
            throw MemoryArchiveException("MEMORY_ARCHIVE_WRITE_FAILED", "档案没能落盘：${failure.message}", failure)
        }
        if (shouldCompact(next)) {
            try {
                compact(next)
                // 压成功了就把上一次留下的说明清掉：不清的话，这条早就回收完的说明会一直挂在
                // 档案层的第一条回执上，模型看到"压缩未完成"再去补救。
                compactWarning = null
            } catch (failure: MemoryArchiveException) {
                // 压缩只回收已失效的旧条目，而且发生在这一行已经 flush + fsync 之后：报成写入失败会让模型重记一遍。
                compactWarning = failure.message
            }
        }
    }

    private fun endsWithNewline(): Boolean = try {
        RandomAccessFile(journal, "r").use { file ->
            val length = file.length()
            if (length == 0L) {
                true
            } else {
                file.seek(length - 1)
                file.read() == '\n'.code
            }
        }
    } catch (_: IOException) {
        // 判不出来就当"末尾没有换行"：多补一个换行只会留一个空行，replay 直接跳过它；
        // 反过来当"有换行"会把新记录拼进文件尾的残行里，一次烧掉两条记录。
        false
    }

    private fun truncateTo(length: Long) {
        runCatching { RandomAccessFile(journal, "rw").use { it.setLength(length) } }
    }

    /** 被丢掉的行攒到一半以上，就把活条目重写成一份干净日志。 */
    private fun shouldCompact(next: State): Boolean {
        val total = journal.length()
        return total > COMPACT_TRIGGER_BYTES && total - liveBytes(next) > COMPACT_SLACK_BYTES
    }

    /** 活条目真正占用的字节：正文按 UTF-8 数，再加每行 JSON 的固定开销。 */
    private fun liveBytes(state: State): Long = state.entries.sumOf { entryBytes(it.text) }

    private fun entryBytes(text: String): Long = text.toByteArray(Charsets.UTF_8).size.toLong() + ENTRY_LINE_OVERHEAD

    private fun compact(state: State) {
        val temp = File(archiveDir, "$JOURNAL_NAME.tmp")
        ensureDir()
        try {
            FileOutputStream(temp).use { stream ->
                // 先 flush 再 sync：close 之后再取 FD 会抛"Stream closed"，那等于压缩永远做不完。
                val writer = stream.writer(Charsets.UTF_8).buffered()
                state.entries.forEach { entry ->
                    writer.write(
                        JSONObject()
                            .put("op", "remember")
                            .put("id", entry.id)
                            .put("kind", entry.kind.wire)
                            .put("text", entry.text)
                            .put("tags", JSONArray(entry.tags))
                            .put("at", entry.createdAtMillis)
                            .put("conversation", entry.sourceConversation ?: JSONObject.NULL)
                            .put("supersedes", JSONArray())
                            .put("source", entry.source.wire)
                            .put("status", entry.status.wire)
                            .apply { entry.resource?.let { put("resource", it.toJson()) } }
                            .toString(),
                    )
                    writer.write("\n")
                }
                writer.flush()
                stream.fd.sync()
            }
            // 先直接改名：POSIX 上 rename 会原子地顶掉旧文件，档案在任何一刻都在。
            // 只有改名失败（Windows 不允许顶替已存在的目标）才退成"先让开旧的再改名"——反着写会在崩溃
            // 窗口里留下"档案一时不在"，那时读到的就是空档案。
            if (temp.renameTo(journal)) return
            // 让开这一步不能用 delete：删掉旧的之后改名如果再失败，档案就真的不在盘上了，
            // 而失败回执却说"记录都还在旧日志里"。改名让到 .old 就没有这个窗口——失败时能原样搬回去。
            val backup = File(archiveDir, "$JOURNAL_NAME.old")
            runCatching { backup.delete() }
            if (!journal.renameTo(backup)) {
                temp.delete()
                throw MemoryArchiveException(
                    "MEMORY_ARCHIVE_COMPACT_FAILED",
                    "压缩后的日志没能替换旧日志；记录都还在旧日志里，只是已失效的条目没被回收",
                )
            }
            if (!temp.renameTo(journal)) {
                val restored = backup.renameTo(journal)
                throw MemoryArchiveException(
                    "MEMORY_ARCHIVE_COMPACT_FAILED",
                    if (restored) {
                        "压缩后的日志没能换上；旧日志已放回原位，记录都还在"
                    } else {
                        "压缩中断，且旧日志没能放回原位；档案条目还在 $JOURNAL_NAME.old 里，" +
                            "在它被搬回 $JOURNAL_NAME 之前召回读不到这些条目"
                    },
                )
            }
            runCatching { backup.delete() }
        } catch (failure: IOException) {
            temp.delete()
            throw MemoryArchiveException("MEMORY_ARCHIVE_COMPACT_FAILED", "压缩档案失败：${failure.message}；记录都还在旧日志里", failure)
        }
    }

    private fun ensureDir() {
        if (!archiveDir.isDirectory && !archiveDir.mkdirs() && !archiveDir.isDirectory) {
            throw MemoryArchiveException("MEMORY_ARCHIVE_WRITE_FAILED", "无法创建档案目录 $archiveDir")
        }
    }

    private fun newId(): String = "m_" + UUID.randomUUID().toString().replace("-", "").take(12)

    internal data class State(val entries: List<MemoryArchiveEntry>, val supersededCount: Int, val unreadableLines: Int)

    internal data class Stats(
        val activeEntries: Int,
        val journalBytes: Long,
        val liveBytes: Long,
        val textChars: Long,
        val supersededEntries: Int,
        val unreadableLines: Int,
    )

    /**
     * 文本相同、只是大小写与空白差别的，算同一条。
     *
     * 这里直接比归一化后的文本，不再算 SHA-256：去重要扫整份档案，2 万条实测每写一条付 124 ms，
     * 其中大头是每条都新建一次 MessageDigest 再转十六进制串。归一化不变，判定就不变——
     * 少一层摘要反而更准（摘要相同而正文不同这种理论上的误判也没了）。
     */
    private fun dedupKey(text: String): String = text.lowercase().filterNot(Char::isWhitespace)

    private class FileStamp(val exists: Boolean, val length: Long, val lastModified: Long) {
        override fun equals(other: Any?): Boolean = other is FileStamp &&
            exists == other.exists && length == other.length && lastModified == other.lastModified

        override fun hashCode(): Int = listOf(exists, length, lastModified).hashCode()

        companion object {
            fun of(file: File): FileStamp = FileStamp(file.exists(), file.length(), file.lastModified())
        }
    }

    internal companion object {
        const val MAX_ENTRY_TEXT_CHARS = 4_000
        const val MAX_TAGS_PER_ENTRY = 8
        const val MAX_TAG_CHARS = 40
        const val MAX_ACTIVE_ENTRIES = 20_000
        const val MAX_LIVE_BYTES = 16L * 1024 * 1024
        const val COMPACT_TRIGGER_BYTES = 512L * 1024
        const val COMPACT_SLACK_BYTES = 128L * 1024
        const val MAX_SOURCE_CHARS = 64
        const val MAX_RESOURCE_BYTES = 32L * 1024 * 1024
        const val MAX_TOTAL_RESOURCE_BYTES = 256L * 1024 * 1024
        internal const val ENTRY_LINE_OVERHEAD = 160
        private const val DIRECTORY_NAME = "memory/archive"
        private const val RESOURCE_DIRECTORY_NAME = "memory/resources"
        private const val JOURNAL_NAME = "entries.jsonl"
    }
}

/** 归一化后已有同文条目：不算失败，把已有那条交给调用方决定要不要改。 */
internal class MemoryArchiveDuplicate(val existing: MemoryArchiveEntry) :
    MemoryArchiveException(
        "MEMORY_DUPLICATE",
        "档案里已经有一条几乎相同的记录（id=${existing.id}），这次没有重复写入。" +
            "要更正它就用 memory_remember 带 supersedes=[\"${existing.id}\"] 记新的一条；" +
            "要保留两份就在正文里写出区别。",
    )
