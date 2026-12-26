package io.github.mangi.eta.agent.memory

import io.github.mangi.eta.agent.search.QueryTerms
import io.github.mangi.eta.agent.tool.Bound
import io.github.mangi.eta.agent.tool.DeviceListPaging
import io.github.mangi.eta.core.DeviceLocalTime
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/**
 * 档案记忆的三条工具动作：记、取、忘。
 *
 * 参数一律严格读：非数字、越界、没登记的枚举值全部折成 `INVALID_ARGUMENT` 的 JSON 返回，
 * 不 `optString` 兜一个默认值继续跑（#132 那一族的成因就是"声明了却悄悄换掉"）。
 * 时间列一律走 [DeviceLocalTime] 的本家写法，`since`/`until` 也按同一份格式读回——
 * 模型照抄自己看到的那一列必须能用，这是 #148 定的口径。
 */
internal class MemoryArchiveTools(
    private val store: MemoryArchiveStore,
    /** 系统分词给的整词表；给不出回 null，检索退回二字组原路径。默认关，测试不碰 Binder。 */
    private val queryWords: (String) -> List<String>? = { null },
    /** 外部记忆插件接管入口：返回非 null 即作为最终工具结果，返回 null 回退本地档案存储。 */
    private val pluginInterceptor: ((action: String, args: JSONObject) -> String?)? = null,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    fun remember(args: JSONObject): String {
        pluginInterceptor?.invoke("remember", args)?.let { return it }
        val kindError = kindOf(args)
        if (kindError != null) return kindError
        val tagsError = stringList(args, "tags")
        if (tagsError is ListError.Failure) return invalidArguments(tagsError.message)
        val supersedesError = stringList(args, "supersedes")
        if (supersedesError is ListError.Failure) return invalidArguments(supersedesError.message)
        args.optString("conversation").trim()
            .takeIf { it.length > MemoryArchiveStore.MAX_SOURCE_CHARS }
            ?.let { return invalidArguments("conversation 最多 ${MemoryArchiveStore.MAX_SOURCE_CHARS} 字，这次有 ${it.length} 字") }
        val text = args.optString("text")
        if (text.isBlank()) return invalidArguments("text 不得为空；删除已有条目使用 memory_forget 并给出 id")
        val resourceRequest = resourceRequest(args)
        if (resourceRequest is ResourceRequest.Invalid) return invalidArguments(resourceRequest.message)
        val tags = (tagsError as ListError.Values).values
        if (tags.size > MemoryArchiveStore.MAX_TAGS_PER_ENTRY) {
            return invalidArguments("tags 最多 ${MemoryArchiveStore.MAX_TAGS_PER_ENTRY} 个，这次给了 ${tags.size} 个")
        }
        tags.firstOrNull { it.length > MemoryArchiveStore.MAX_TAG_CHARS }?.let { tag ->
            return invalidArguments("单个 tag 最多 ${MemoryArchiveStore.MAX_TAG_CHARS} 字，「${tag.take(48)}」超了")
        }
        val resource = when (resourceRequest) {
            null, is ResourceRequest.Invalid -> null
            is ResourceRequest.Link -> MemoryResource(
                type = MemoryResourceType.Link,
                locator = resourceRequest.url,
                title = resourceRequest.title.orEmpty(),
            )
            is ResourceRequest.Local -> try {
                store.importResource(
                    type = resourceRequest.type,
                    displayName = resourceRequest.file.name,
                    mime = resourceRequest.mime,
                ) { java.io.FileInputStream(resourceRequest.file) }
            } catch (failure: MemoryArchiveException) {
                return failureResult("memory_remember", failure)
            } catch (failure: java.io.IOException) {
                return invalidArguments("读取「${resourceRequest.file.name}」失败：${failure.message}")
            }
        }
        val hasResource = resource != null
        return try {
            val entry = store.remember(
                kind = kindOfOrFact(args),
                text = text,
                tags = tags,
                supersedes = (supersedesError as ListError.Values).values,
                sourceConversation = args.optString("conversation").takeIf(String::isNotBlank),
                nowMillis = nowMillis(),
                resource = resource,
                source = MemoryArchiveSource.Agent,
                // 资源一律先等用户确认；正文事实仍按原有路径直接生效。
                status = if (hasResource) MemoryArchiveStatus.Pending else MemoryArchiveStatus.Active,
            )
            val notices = mutableListOf(
                if (hasResource) {
                    "这条资源记忆已进入待确认：用户在记忆页确认前，它不会参与召回，也不应当被当作已经记住；" +
                        "图片和文件已复制到应用私有目录，链接只保存地址。"
                } else {
                    "档案条目要靠自己按需取回，不会每轮自动出现在提示里；" +
                        "值得每轮都遵守的稳定偏好请另外用 memory_write 收进 MEMORY.md 的核心记忆。"
                },
            )
            statsJson("memory_remember", notices = notices, fromWrite = true)
                .put("ok", true)
                .put("entry", entryJson(entry, score = null, nowMillis = nowMillis()))
                .toString()
        } catch (duplicate: MemoryArchiveDuplicate) {
            if (hasResource) store.cleanupOrphanedResources()
            JSONObject()
                .put("ok", false)
                .put("tool", "memory_remember")
                .put("code", duplicate.code)
                .put("message", duplicate.message)
                .put("existing", entryJson(duplicate.existing, score = null, nowMillis = nowMillis()))
                .toString()
        } catch (failure: MemoryArchiveException) {
            if (hasResource) store.cleanupOrphanedResources()
            failureResult("memory_remember", failure)
        }
    }

    fun recall(args: JSONObject): String {
        pluginInterceptor?.invoke("recall", args)?.let { return it }
        DeviceListPaging.rejectOutOfRange(
            args,
            Bound("limit", 1, MAX_RECALL_LIMIT),
            Bound("offset", 0, DeviceListPaging.MAX_OFFSET),
        )?.let { return invalidArguments(it) }
        val window = DeviceListPaging.window(args, DEFAULT_RECALL_LIMIT, MAX_RECALL_LIMIT)
        val query = args.optString("query").trim()
        val sort = args.optString("sort").trim().ifEmpty { DEFAULT_SORT }
        if (sort !in SORTS) return invalidArguments("sort 只能是 ${SORTS.joinToString("、")}，收到「$sort」")
        kindOf(args)?.let { return it }
        val since = args.optString("since").trim()
        val until = args.optString("until").trim()
        val sinceMillis = if (since.isEmpty()) null else DeviceLocalTime.parse(since)?.toEpochMilli()
            ?: return invalidArguments("since 要带时区偏移的本家写法，例：${DeviceLocalTime.EXAMPLE}")
        val untilMillis = if (until.isEmpty()) null else DeviceLocalTime.parse(until)?.toEpochMilli()
            ?: return invalidArguments("until 要带时区偏移的本家写法，例：${DeviceLocalTime.EXAMPLE}")
        if (sinceMillis != null && untilMillis != null && sinceMillis > untilMillis) {
            return invalidArguments("since 晚于 until，这个窗口里没有哪一天")
        }
        val kind = MemoryArchiveKind.from(args.optString("kind").trim())
        // query 全是标点/符号/表情时一个词都切不出来：这时"没命中"的原因是查询本身不可检索，
        // 不能借用下面那句"档案里没有"——那是替用户的记忆下结论。
        if (query.isNotEmpty() && MemoryTextTokenizer.tokens(query).isEmpty()) {
            val notices = mutableListOf("query 里没有可检索的字词（只有标点或符号），这次没有搜任何条目；请换成关键词重查。")
            return statsJson(
                "memory_recall",
                JSONObject()
                    .put("ok", true)
                    .put("sort", sort)
                    .put("query_unsearchable", true)
                    .put("matched_total", 0)
                    .put("count", 0)
                    .put("offset", window.offset)
                    .put("has_more", false)
                    .put("truncated", false)
                    .put("entries", JSONArray()),
                notices,
            ).toString()
        }
        val now = nowMillis()
        val allEntries = store.entries()
        val pendingResources = allEntries.count { it.pending }
        // 待确认的条目不算记忆：召回只给已确认的，另用数量提示还有多少等用户处理。
        val activeEntries = allEntries.filterNot { it.pending }
        val filtered = activeEntries.filter { entry ->
            (kind == null || entry.kind == kind) &&
                (sinceMillis == null || entry.createdAtMillis >= sinceMillis) &&
                (untilMillis == null || entry.createdAtMillis <= untilMillis)
        }
        val byRecency = sort == SORT_RECENT || query.isEmpty()
        // 一次算完整份再切页：排名是相对的，切完再算会让"第 2 页"和"第 1 页"用两套分数。
        // 按时间这条支路不构造 MemoryRecallIndex：它的分数恒等于 0，建索引等于白把整库分一遍词。
        // 查询词表：vivo 系统分词在机器上就用整词收窄，拿不到回 null、走原二字组路径，行为不变。
        val words = if (byRecency) null else queryWords(query)
        val recall = if (byRecency) null else MemoryRecallIndex(filtered).recallDetailed(query, now, MAX_SCAN_TOTAL, 0, words)
        val ranked = recall?.hits ?: MemoryRecallIndex.newest(filtered, MAX_SCAN_TOTAL, 0)
        val scanLimited = ranked.size >= MAX_SCAN_TOTAL
        val page = ranked.drop(window.offset).take(window.limit)
        val hasMore = window.offset + page.size < ranked.size
        // 只有内容词值得讲"从没出现过"：查询里的「的」「我」和英文虚词随处可见，
        // 把它们当成"没记过"的证据只会让模型把一句普通问句读成缺档。
        val absentTerms = recall?.absentTerms.orEmpty().filter(QueryTerms::isContentTerm)
        val result = JSONObject()
            .put("ok", true)
            .put("tool", "memory_recall")
            .put("sort", sort)
            .put("matched_total", ranked.size)
            .put("count", page.size)
            .put("offset", window.offset)
            .put("has_more", hasMore)
            .put("truncated", hasMore)
            .put("pending_resources", pendingResources)
            .apply { if (hasMore) put("next_offset", window.offset + page.size) }
            .apply {
                if (absentTerms.isNotEmpty()) {
                    put("query_absent_terms", JSONArray(absentTerms.take(MAX_ABSENT_TERMS_LISTED)))
                    put("query_absent_terms_total", absentTerms.size)
                }
            }
            .put(
                "entries",
                JSONArray().apply {
                    page.forEach { hit ->
                        put(
                            entryJson(
                                hit.entry,
                                if (byRecency) null else hit.score,
                                now,
                                matchedTerms = if (recall == null) null else hit.matchedTerms,
                            ),
                        )
                    }
                },
            )
        // 多条说明合成一条 notice：后写的不能把先写的顶掉（空结果 + 坏行 + 扫描上限可能同时成立）。
        val notices = mutableListOf<String>()
        if (query.isEmpty() && sort == SORT_RELEVANCE) {
            notices += "未提供 query 时无法计算 relevance，本次按写入时间倒序列出全部档案条目。"
        }
        // sort=recent 时 query 一个字都没用上：不加说明的话，回执和"按关键词搜到了全部"长得一样。
        if (query.isNotEmpty() && sort == SORT_RECENT) {
            result.put("query_ignored", true)
            notices += "sort=recent 不按 query 筛选也不排序，本次列出的是时间窗内的全部条目；" +
                "按关键词检索请改用 sort=relevance。"
        }
        if (ranked.isEmpty() && absentTerms.isNotEmpty()) {
            val listed = absentTerms.take(MAX_ABSENT_TERMS_LISTED).joinToString("") { "「$it」" }
            notices += "查询中的$listed${absentTermsOverflow(absentTerms)}在档案中从未出现，也没有其他条目命中；" +
                "档案层未记录这些内容；不代表用户未提及该事项：可能在当前会话中提及过，也可能此前未要求记录。"
        } else if (ranked.isEmpty()) {
            notices += "档案中没有符合条件的条目。仅说明档案层未记录（或已被取代、已删除），" +
                "不代表用户未提及该事项；可能在当前会话中提及过，也可能此前未要求记录。"
        } else if (absentTerms.isNotEmpty()) {
            val listed = absentTerms.take(MAX_ABSENT_TERMS_LISTED).joinToString("") { "「$it」" }
            notices += "查询中的$listed${absentTermsOverflow(absentTerms)}在档案中从未出现；" +
                "若这些词是检索的关键内容，则档案层未记录对应条目。每条结果的 matched_terms 只列出实际命中的词，需核对正文后判断。"
        }
        if (pendingResources > 0) {
            notices += "另有 $pendingResources 条资源记忆由 Agent 提议、正等待用户在记忆页确认；确认前不计入召回结果。"
        }
        if (scanLimited) {
            result.put("scan_limited", true)
            notices += "符合条件的条目已超过 $MAX_SCAN_TOTAL 条，matched_total 只是触达的扫描上限，不是总数；" +
                "请添加 query 或 kind 缩小范围后再次检索。"
        }
        return statsJson("memory_recall", result, notices).toString()
    }

    fun forget(args: JSONObject): String {
        pluginInterceptor?.invoke("forget", args)?.let { return it }
        val id = args.optString("id").trim()
        if (id.isEmpty()) return invalidArguments("forget 需要条目 id；不带 query 调一次 memory_recall 可以列出全部现存条目")
        return try {
            val removed = store.forget(id)
            val notices = mutableListOf(
                "这条已从档案里删除，被它取代的旧条目不会自动回来；如需恢复请重新记录并说明依据。",
            )
            // 回执给整条正文：单条上限 4 000 字，删一条本来就少见；截成前缀会让模型把半截转述成原文。
            statsJson("memory_forget", notices = notices, fromWrite = true)
                .put("ok", true)
                .put("removed", entryJson(removed, score = null, nowMillis = nowMillis()))
                .toString()
        } catch (failure: MemoryArchiveException) {
            failureResult("memory_forget", failure)
        }
    }

    private fun entryJson(
        entry: MemoryArchiveEntry,
        score: Double?,
        nowMillis: Long,
        matchedTerms: List<String>? = null,
    ): JSONObject = JSONObject()
        .put("id", entry.id)
        .put("kind", entry.kind.wire)
        .put("text", entry.text)
        .put("tags", JSONArray(entry.tags))
        .put("source", entry.source.wire)
        .put("status", entry.status.wire)
        .put("created_local", DeviceLocalTime.of(entry.createdAtMillis, DeviceLocalTime.Unit.MILLISECONDS))
        .put("age_days", ((nowMillis - entry.createdAtMillis).coerceAtLeast(0L) / 86_400_000.0 * 10).toLong() / 10.0)
        .apply {
            entry.resource?.let { put("resource", resourceJson(it)) }
            score?.let { put("score", kotlin.math.round(it * 1_000).toLong() / 1_000.0) }
            matchedTerms?.let { terms ->
                put("matched_terms", JSONArray(terms.take(MAX_MATCHED_TERMS)))
                if (terms.size > MAX_MATCHED_TERMS) put("matched_terms_truncated", true)
            }
        }

    /**
     * 资源索引只回答"是什么、在哪、现在还能不能取到"，不把正文再抄一遍。
     *
     * 本地副本按应用私有目录的绝对路径给出，模型据此调用 read_image / read_document；
     * 链接只给出 URL，是否还能访问由调用方在真正取用时报回，不在召回时做网络探测。
     */
    private fun resourceJson(resource: MemoryResource): JSONObject {
        val available = when (resource.type) {
            MemoryResourceType.Link -> null
            MemoryResourceType.Image, MemoryResourceType.File -> File(resource.locator).let { it.isFile && it.canRead() }
        }
        return JSONObject()
            .put("type", resource.type.wire)
            .put("title", resource.title)
            .apply {
                if (resource.type == MemoryResourceType.Link) {
                    put("url", resource.locator)
                    put("available", "unverified")
                } else {
                    put("path", resource.locator)
                    put("available", available == true)
                    if (resource.type == MemoryResourceType.Image) {
                        put("how_to_read", "read_image")
                    } else {
                        put("how_to_read", "read_document or read_file")
                    }
                }
            }
            .put("mime", resource.mime ?: JSONObject.NULL)
            .put("size_bytes", resource.sizeBytes ?: JSONObject.NULL)
            .put("sha256", resource.sha256 ?: JSONObject.NULL)
    }

    private fun absentTermsOverflow(terms: List<String>): String =
        if (terms.size > MAX_ABSENT_TERMS_LISTED) "等 ${terms.size} 个词" else ""

    /**
     * 档案体积每次一起回：模型要判断"该不该合并/清理"，只有正文没有数没法判断。
     *
     * [notices] 是本次回执要带的所有说明，多条用「；」连成一条 `notice`。这里顺带把两条只有档案层
     * 才会遇到的真实情况补进去：日志里有读不懂的残行，以及"改动写成了、但压缩没完成"。
     *
     * [fromWrite] 只对真正追加过日志的动作（remember、forget）为真：只有它们能把上一条攒下的
     * 压缩说明取走并清掉。检索动作传 false，只看不取——取走会让下一次写入收不到它。
     */
    private fun statsJson(
        tool: String,
        base: JSONObject = JSONObject(),
        notices: MutableList<String> = mutableListOf(),
        fromWrite: Boolean = false,
    ): JSONObject {
        val stats = store.stats()
        val usage = store.resourceUsage()
        // 压缩未完成只属于"刚刚写过"那条回执：这条说明是上一次追加攒下来的，纯检索把它消费掉之后
        // 回执会声称"本条已写入磁盘"，而那一次什么都没写；该收到它的下一次写入反倒收不到。
        val warning = if (fromWrite) store.consumeCompactWarning() else store.peekCompactWarning()
        warning?.let {
            notices += if (fromWrite) {
                "本次改动已写入档案日志，但其后的日志压缩未完成（$it）；不影响已写入的内容，下次写入会再试。"
            } else {
                "上一次写入已完成，但其后的日志压缩未完成（$it）；档案条目都还在，只是已失效的旧条目仍留在日志里。"
            }
        }
        if (stats.unreadableLines > 0) {
            notices += "档案日志中有 ${stats.unreadableLines} 行无法解析（通常由写入中断留下的残缺行导致），" +
                "对应条目当前不可检索；如仍保留该内容，请重新调用 memory_remember 写入。"
        }
        if (notices.isNotEmpty()) base.put("notice", notices.joinToString("；"))
        return base
            .put("tool", tool)
            .put("archive_entries", stats.activeEntries)
            .put("archive_bytes", stats.journalBytes)
            .put("archive_live_bytes", stats.liveBytes)
            .put("archive_text_chars", stats.textChars)
            .put("archive_superseded_entries", stats.supersededEntries)
            .put("archive_unreadable_lines", stats.unreadableLines)
            .put("resource_entries", usage.resourceEntries)
            .put("pending_resources", usage.pendingEntries)
            .put("resource_bytes", usage.bytes)
    }

    /** 枚举值写错不能悄悄当 fact：那是替模型编一个它没选过的分类。 */
    private sealed interface ResourceRequest {
        data class Link(val url: String, val title: String?) : ResourceRequest
        data class Local(val type: MemoryResourceType, val file: File, val mime: String?) : ResourceRequest
        data class Invalid(val message: String) : ResourceRequest
    }

    /**
     * 资源参数只认三种明确形态，别的写法一律拒绝。
     *
     * 图片/文件必须给可读的绝对路径；复制进私有目录这一步在 [MemoryArchiveTools.remember] 里做，
     * 因此来源是一次性的、会过期的地址也没有关系。
     */
    private fun resourceRequest(args: JSONObject): ResourceRequest? {
        if (!args.has("resource") || args.isNull("resource")) return null
        val resource = args.optJSONObject("resource")
            ?: return ResourceRequest.Invalid("resource 必须是一个对象，包含 type 以及 path 或 url")
        val type = MemoryResourceType.from(resource.optString("type").trim())
            ?: return ResourceRequest.Invalid(
                "resource.type 只能是 ${MemoryResourceType.entries.joinToString("、") { it.wire }}，" +
                    "收到「${resource.optString("type")}」",
            )
        if (type == MemoryResourceType.Link) {
            val url = resource.optString("url").trim()
            if (url.isEmpty()) return ResourceRequest.Invalid("链接资源需要 resource.url")
            if (resource.has("path") && !resource.isNull("path")) {
                return ResourceRequest.Invalid("链接资源只能给 url，不能同时给 path")
            }
            val title = resource.optString("title").trim().takeIf(String::isNotEmpty)
            return ResourceRequest.Link(url, title)
        }
        val path = resource.optString("path").trim()
        if (path.isEmpty()) return ResourceRequest.Invalid("图片或文件资源需要 resource.path（绝对路径）")
        if (resource.has("url") && !resource.isNull("url")) {
            return ResourceRequest.Invalid("本地资源只能给 path，不能同时给 url")
        }
        val file = File(path)
        if (!file.isAbsolute) return ResourceRequest.Invalid("resource.path 必须是绝对路径")
        if (!file.isFile || !file.canRead()) {
            return ResourceRequest.Invalid("resource.path 指向的文件当前不存在或不可读：$path")
        }
        val mime = resource.optString("mime").trim().takeIf(String::isNotEmpty)
        return ResourceRequest.Local(type, file, mime)
    }

    private fun kindOf(args: JSONObject): String? {
        val value = args.optString("kind").trim()
        if (value.isEmpty() || MemoryArchiveKind.from(value) != null) return null
        return invalidArguments("kind 只能是 ${MemoryArchiveKind.wires.joinToString("、")}，收到「$value」")
    }

    private fun kindOfOrFact(args: JSONObject): MemoryArchiveKind =
        MemoryArchiveKind.from(args.optString("kind").trim()) ?: MemoryArchiveKind.Fact

    private sealed interface ListError {
        data class Values(val values: List<String>) : ListError
        data class Failure(val message: String) : ListError
    }

    private fun stringList(args: JSONObject, key: String): ListError {
        if (!args.has(key)) return ListError.Values(emptyList())
        val array = args.optJSONArray(key)
            ?: args.optString(key).takeIf { it.isNotBlank() }?.let { single -> JSONArray().put(single) }
            ?: return ListError.Values(emptyList())
        val values = ArrayList<String>(array.length())
        for (index in 0 until array.length()) {
            val value = array.opt(index) as? String
                ?: return ListError.Failure("$key 的第 ${index + 1} 项不是字符串")
            value.trim().takeIf(String::isNotEmpty)?.let(values::add)
        }
        return ListError.Values(values)
    }

    private fun invalidArguments(message: String): String =
        JSONObject().put("ok", false).put("code", "INVALID_ARGUMENT").put("message", message).toString()

    private fun failureResult(tool: String, failure: MemoryArchiveException): String = JSONObject()
        .put("ok", false)
        .put("tool", tool)
        .put("code", failure.code)
        .put("message", failure.message)
        .toString()

    private companion object {
        const val DEFAULT_RECALL_LIMIT = 8
        const val MAX_RECALL_LIMIT = 30
        const val MAX_SCAN_TOTAL = 10_000
        const val SORT_RELEVANCE = "relevance"
        const val SORT_RECENT = "recent"
        val SORTS = listOf(SORT_RELEVANCE, SORT_RECENT)
        val DEFAULT_SORT = SORT_RELEVANCE
        const val MAX_MATCHED_TERMS = 8
        const val MAX_ABSENT_TERMS_LISTED = 6
    }
}
