package io.github.mangi.eta.debug

import android.app.Activity
import android.os.Bundle
import android.os.SystemClock
import io.github.mangi.eta.agent.device.AdbPrivilegedCommandChannel
import io.github.mangi.eta.agent.device.BoundedRootCommandExecutor
import io.github.mangi.eta.agent.device.RootAccess
import io.github.mangi.eta.agent.memory.MemoryArchiveStore
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.skill.SkillRuntime
import io.github.mangi.eta.agent.tool.AgentLocalTools
import io.github.mangi.eta.agent.tool.personal.AgentPrivateDatabaseTools
import io.github.mangi.eta.agent.tool.device.AgentStructuredDeviceTools
import io.github.mangi.eta.core.AndroidAgentLogger
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/**
 * 分页探针：不经模型，直接在进程里按工具目录承诺过的入参调列表类工具，把每页的游标字段落进一个文件。
 *
 * 也带档案记忆那一段（记／取／忘的功能与满档案的毫秒），见 [memoryArchive]——那一段要造两万条合成条目，
 * 所以给了单独跑的口子，跑完自己把档案目录删干净。
 *
 * 为什么要它：`list_alarms` 的 `offset`/`hour`/`minute` 以前 schema 里写着、两条支路都没实现；
 * `skills_read` 更糟，正文超一页时只把前 16 000 字加一个省略号给模型，目录还写着"读全文"。
 * 这类"参数被吞""超载不声明"的缺陷在单测里能红，装机上要真跑一次才算数，
 * 而走模型那一轮要占他的额度、还要在主屏点输入框。
 * 这个探针只依赖 `am start`（实测最稳的触发方式），一次跑完三组用例，不碰界面也不碰模型：
 * 闹钟/计时器/剪贴板这类私有库列表、技能正文与附属文件、以及通知历史/当前通知/使用统计/验证码/
 * Wi‑Fi 扫描与已保存网络这些走结构化路由的工具（#136–#138）。
 *
 * 读数只写结构性字段：条数、游标、`has_more`、错误码、条目身份散列。
 * 本机（vivo）的闹钟标签带着用户自己写的文字，通知标题、短信验证码、SSID 与密码也一样，
 * 所以正文一个字节都不落进这份文件。
 *
 * am start --display 63 -n io.github.mangi.eta.dev/io.github.mangi.eta.debug.DevicePagingProbeActivity
 * 读数：run-as io.github.mangi.eta.dev cat files/device-paging.txt
 * 只跑档案层那一段（功能＋满档案毫秒）：加 `--ez memory-only true`，读数在 `files/memory-probe.txt`。
 */
class DevicePagingProbeActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 档案层那一段要往日志里灌两万条，单独跑一次就够，不必每次把私有库那批列表重扫一遍。
        val memoryOnly = intent?.getBooleanExtra(EXTRA_MEMORY_ONLY, false) == true
        Thread {
            val lines = runCatching { if (memoryOnly) memoryArchive() else probe() }
                .getOrElse { listOf("probe_failed=${it.javaClass.simpleName}:${it.message}") }
            val target = File(filesDir, if (memoryOnly) MEMORY_OUT_FILE else OUT_FILE)
            runCatching { target.writeText(lines.joinToString("\n") + "\n") }
            runOnUiThread { finish() }
        }.start()
    }

    private fun probe(): List<String> = BoundedRootCommandExecutor(
        AndroidAgentLogger,
        rootAvailable = { RootAccess.isGranted },
        channel = AdbPrivilegedCommandChannel,
    ).use { executor ->
        val tools = AgentPrivateDatabaseTools(this, executor)
        val out = mutableListOf(
            "channel=${AdbPrivilegedCommandChannel.name} root=${runCatching { RootAccess.isGranted }.getOrNull()}",
        )
        listOf("list_alarms", "list_active_timers", "search_clipboard_history").forEach { tool ->
            out += case(tools, tool, JSONObject())
            out += case(tools, tool, JSONObject().put("limit", PAGE_LIMIT))
            out += case(tools, tool, JSONObject().put("limit", PAGE_LIMIT).put("offset", PAGE_LIMIT))
            out += case(tools, tool, JSONObject().put("offset", PAST_THE_END))
            out += walk(tools, tool)
        }
        out += case(tools, "list_alarms", JSONObject().put("hour", 25))
        out += case(tools, "list_alarms", JSONObject().put("offset", -1))
        out += hourFilter(tools)
        out += negativeFilters(tools)
        out += skillPaging()
        out += structuredPaging(executor)
        out += memoryArchive()
        out
    }

    /**
     * #136/#137/#138 那批列表在真机上翻一遍：通知历史、当前通知、使用统计、验证码、Wi‑Fi 扫描与已保存网络。
     *
     * 只记结构：每页几条、`offset` 是否被照抄、`has_more` 与 `next_offset` 是否同生同灭、翻完的条数
     * 是否等于 `total`、越界页是否为空页、脏 offset 是否被拒。**通知标题、短信正文与验证码、SSID 与密码
     * 一个字节都不落盘**——所以这里只比条数，不比内容身份。
     *
     * `scan_wifi` 固定带 `refresh=false`：分页要在同一份缓存结果上走，探针不替用户触发射频扫描。
     */
    private fun structuredPaging(executor: BoundedRootCommandExecutor): List<String> {
        val tools =
            AgentStructuredDeviceTools(
                context = this,
                logger = AndroidAgentLogger,
                root = executor,
                rootAvailable = { true },
                colorOs = { false },
            )
        return STRUCTURED_CASES.map { (tool, base, pageLimit, maxPages) ->
            pagerWalk(tools, tool, base, pageLimit, maxPages)
        }
    }

    /**
     * 档案记忆在真机上的两本账：**功能**（记／取／忘／重复／取代／重放）与**满档案的毫秒**。
     *
     * 离机那一轮（HANDOFF §一百二十二）的数全是在本机 JVM 上量的，手机慢几倍没人知道；
     * 而且这一层从没在他机上跑过——装的那版还早于档案层，`files/memory/` 目录都不存在。
     *
     * 三条边界：① 只往 `filesDir/memory/archive` 里写，正文全是探针自造的合成句，**跑完整个目录删干净**；
     * ② 档案文件如果已经有内容，说明他真用过了，一个字节都不许碰，直接记 `skipped` 交回；
     * ③ 读数只有条数、字节、毫秒、id 与散列，不写正文。
     */
    private fun memoryArchive(): List<String> {
        val archiveDir = File(filesDir, "memory/archive")
        val journal = File(archiveDir, "entries.jsonl")
        if (journal.exists() && journal.length() > 0L) {
            return listOf("m skipped(journal 已有 ${journal.length()} B — 不动他真用过的档案)")
        }
        val tools = AgentLocalTools(
            context = this,
            logger = AndroidAgentLogger,
            terminalToolsEnabled = { false },
            memoryToolsEnabled = { true },
        )
        val out = mutableListOf("m start journal=${journal.length()}")
        try {
            out += memoryBasics(tools, journal)
            out += memoryCompaction(tools, archiveDir, journal)
            out += memoryScale(tools, archiveDir, journal)
        } catch (failure: Exception) {
            out += "m failed=${failure.javaClass.simpleName}:${failure.message}"
        } finally {
            runCatching { tools.close() }
            runCatching { archiveDir.deleteRecursively() }
        }
        out += "m cleanup dir_gone=${!archiveDir.exists()} tmp_left=${File(archiveDir, "entries.jsonl.tmp").exists()}"
        return out
    }

    /** 功能面：每条都走 `AgentLocalTools.execute`，也就是模型那一轮真正经过的那道分派，不是绕过它直接戳 store。 */
    private fun memoryBasics(tools: AgentLocalTools, journal: File): List<String> {
        val written = call(tools, "memory_remember", JSONObject().put("text", ARCHIVE_TEXT).put("tags", JSONArray().put("探针")))
            ?: return listOf("m basics unavailable")
        val id = written.optJSONObject("entry")?.optString("id").orEmpty()
        val out = mutableListOf(
            "m_remember ok=${written.optBoolean("ok")} code=${written.optString("code", "-")}" +
                " entries=${written.opt("archive_entries")} journal_b=${written.opt("archive_bytes")}" +
                " live_b=${written.opt("archive_live_bytes")} id=${id.hashCode()}",
        )
        val listed = call(tools, "memory_recall", JSONObject())
        out += "m_recall_noquery ok=${listed?.optBoolean("ok")} matched=${listed?.opt("matched_total")}" +
            " newest_is_it=${entryIds(listed).firstOrNull() == id}" +
            " local_shape=${listed?.optJSONArray("entries")?.optJSONObject(0)?.optString("created_local")?.matches(HOUSE_TIME) == true}"
        val repeated = call(tools, "memory_remember", JSONObject().put("text", "  " + ARCHIVE_TEXT.uppercase() + "  "))
        out += "m_duplicate code=${repeated?.optString("code", "-")} existing_same=${repeated?.optJSONObject("existing")?.optString("id") == id}" +
            " entries=${repeated?.opt("archive_entries")}"
        val moved = call(tools, "memory_remember", JSONObject().put("text", ARCHIVE_TEXT_2).put("supersedes", JSONArray().put(id)))
        val afterMove = call(tools, "memory_recall", JSONObject())
        out += "m_supersede ok=${moved?.optBoolean("ok")} code=${moved?.optString("code", "-")} live=${entryIds(afterMove)}" +
            " superseded=${afterMove?.opt("archive_superseded_entries")}"
        val bytesBeforeAbsent = journal.length()
        val absentTarget = call(tools, "memory_remember", JSONObject().put("text", ARCHIVE_TEXT_3).put("supersedes", JSONArray().put("m_absent")))
        out += "m_supersede_absent code=${absentTarget?.optString("code", "-")} bytes_before=$bytesBeforeAbsent bytes_after=${journal.length()}"
        val secondId = moved?.optJSONObject("entry")?.optString("id").orEmpty()
        val forgot = call(tools, "memory_forget", JSONObject().put("id", secondId))
        val again = call(tools, "memory_forget", JSONObject().put("id", secondId))
        out += "m_forget ok=${forgot?.optBoolean("ok")} entries=${forgot?.opt("archive_entries")} absent_code=${again?.optString("code", "-")}"

        // 外部直接往日志尾部追加一行：进程内那个 store 必须靠文件戳把它读回来——#151「写完发布新状态」的安全边界。
        runCatching { journal.appendText(rememberRecord("m_outside", ARCHIVE_TEXT_4, System.currentTimeMillis()) + "\n", Charsets.UTF_8) }
        val reread = call(tools, "memory_recall", JSONObject().put("query", ARCHIVE_TEXT_4))
        out += "m_external_append picked=${entryIds(reread).contains("m_outside")} matched=${reread?.opt("matched_total")}"

        val blank = call(tools, "memory_remember", JSONObject().put("text", "   \n  "))
        val huge = call(tools, "memory_remember", JSONObject().put("text", "x".repeat(MemoryArchiveStore.MAX_ENTRY_TEXT_CHARS + 1)))
        val badSort = call(tools, "memory_recall", JSONObject().put("sort", "nope"))
        val bareDate = call(tools, "memory_recall", JSONObject().put("since", "2026-10-30"))
        out += "m_reject blank=${blank?.optString("code", "-")} huge=${huge?.optString("code", "-")}" +
            " sort=${badSort?.optString("code", "-")} since_bare_date=${bareDate?.optString("code", "-")}"

        // 换一个全新的 store 实例读同一份文件：这就是「下一次进程起来它还在」的机器版判据。
        val replayed = runCatching { MemoryArchiveStore(filesDir).entries().map { it.id } }
        out += "m_fresh_store entries=${replayed.getOrNull()?.size} has_outside=${replayed.getOrNull()?.contains("m_outside")}" +
            " ids=${replayed.getOrNull()?.joinToString()?.hashCode()}"
        return out
    }

    /**
     * 压缩在真实 `filesDir` 上跑一次：死行撑过触发线后记一条，量出那一次的毫秒，并核对**活条目一条不少**。
     *
     * 这条逻辑离机有单测，但单测跑在 `TemporaryFolder` 上；真机这边要的是路径、权限与耗时都不刺眼。
     */
    private fun memoryCompaction(tools: AgentLocalTools, archiveDir: File, journal: File): List<String> {
        archiveDir.mkdirs()
        val builder = StringBuilder()
        repeat(3) { index -> builder.append(rememberRecord("m_cseed$index", "压缩种子 $index", System.currentTimeMillis())).append('\n') }
        val dead = forgetRecord("m_cdead" + "x".repeat(96))
        var deadLines = 0
        while (builder.length < MemoryArchiveStore.COMPACT_TRIGGER_BYTES + MemoryArchiveStore.COMPACT_SLACK_BYTES + 128_000) {
            builder.append(dead).append('\n')
            deadLines++
        }
        val seedMs = millis { journal.writeText(builder.toString(), Charsets.UTF_8) }
        val before = journal.length()
        val (rememberMs, seeded) = timed(tools, "memory_remember", JSONObject().put("text", "压缩触发时新记的那一条"))
        val listed = call(tools, "memory_recall", JSONObject().put("limit", COMPACT_READ_LIMIT))
        val live = entryIds(listed)
        val newId = seeded?.optJSONObject("entry")?.optString("id").orEmpty()
        return listOf(
            "m_compact seed_ms=$seedMs dead=$deadLines bytes=$before over_trigger=${before > MemoryArchiveStore.COMPACT_TRIGGER_BYTES}",
            "m_compact remember_ms=$rememberMs ok=${seeded?.optBoolean("ok")} code=${seeded?.optString("code", "-")}" +
                " bytes_after=${journal.length()} shrank=${journal.length() < before} tmp_left=${File(archiveDir, "entries.jsonl.tmp").exists()}",
            "m_compact live=$live seeds_kept=${(0..2).all { index -> live.contains("m_cseed$index") }} new_kept=${live.contains(newId)}",
        )
    }

    /**
     * 满档案的毫秒：把日志灌到离条数上限只差一条，然后量**手机上**这四条路径各要多久。
     *
     * 离机量的那份是 Windows JVM（召回 94–129 ms、按时间 13 ms、写 66 ms），这里逐条对：
     * ① 冷读（先回放整份）② 热读同一句 ③ 一个词都不命中 ④ 20 000 条里只命中 1 条 ⑤ 记一条 ⑥ 写完立刻再读。
     * 「不带 query 列档案」是系统提示教模型走的第一步，所以它单独计时——那一条最不该慢。
     */
    private fun memoryScale(tools: AgentLocalTools, archiveDir: File, journal: File): List<String> {
        archiveDir.mkdirs()
        val builder = StringBuilder(SCALE_ENTRIES * 200)
        repeat(SCALE_ENTRIES) { index ->
            val body = if (index == SCALE_SPARSE_INDEX) "稀疏命中的唯一词 $LONELY_TOKEN $index" else "满档案合成正文 $index：探针灌进来的一条无意义记录只为量时间"
            builder.append(rememberRecord("m_s$index", body, SCALE_BASE_MILLIS + index * 1_000L)).append('\n')
        }
        val seedMs = millis { journal.writeText(builder.toString(), Charsets.UTF_8) }
        val bytes = journal.length()
        val (coldMs, cold) = timed(tools, "memory_recall", JSONObject().put("limit", 10))
        val warm = (1..3).map { timed(tools, "memory_recall", JSONObject().put("limit", 10)).first }
        val (absentMs, absent) = timed(tools, "memory_recall", JSONObject().put("query", ABSENT_KEYWORD))
        val (sparseMs, sparse) = timed(tools, "memory_recall", JSONObject().put("query", LONELY_TOKEN))
        val (writeMs, written) = timed(tools, "memory_remember", JSONObject().put("text", "满档案之后新记的一条 $LONELY_TOKEN"))
        val (afterWriteMs, _) = timed(tools, "memory_recall", JSONObject().put("limit", 10))
        return listOf(
            "m_scale seed_ms=$seedMs entries=$SCALE_ENTRIES bytes=$bytes matched=${cold?.opt("matched_total")} scan_limited=${cold?.opt("scan_limited")}",
            "m_scale noquery cold=${coldMs}ms warm=${warm.minOrNull()}/${warm.maxOrNull()}ms",
            "m_scale absent=${absentMs}ms matched=${absent?.opt("matched_total")} sparse=${sparseMs}ms matched=${sparse?.opt("matched_total")}",
            "m_scale remember=${writeMs}ms ok=${written?.optBoolean("ok")} code=${written?.optString("code", "-")} entries=${written?.opt("archive_entries")}" +
                " read_after_write=${afterWriteMs}ms",
        )
    }

    private fun entryIds(json: JSONObject?): List<String> =
        json?.optJSONArray("entries")?.let { rows -> (0 until rows.length()).map { rows.getJSONObject(it).optString("id") } }.orEmpty()

    private fun timed(tools: AgentLocalTools, name: String, args: JSONObject): Pair<Long, JSONObject?> {
        val start = SystemClock.elapsedRealtime()
        val result = call(tools, name, args)
        return (SystemClock.elapsedRealtime() - start) to result
    }

    private fun millis(block: () -> Unit): Long {
        val start = SystemClock.elapsedRealtime()
        block()
        return SystemClock.elapsedRealtime() - start
    }

    /** 与单测同一份夹具形状：只造日志格式，不经过 store，所以能一次造两万条。 */
    private fun rememberRecord(id: String, body: String, at: Long): String = JSONObject()
        .put("op", "remember")
        .put("id", id)
        .put("kind", "fact")
        .put("text", body)
        .put("tags", JSONArray())
        .put("at", at)
        .put("supersedes", JSONArray())
        .toString()

    private fun forgetRecord(id: String): String = JSONObject().put("op", "forget").put("id", id).toString()

    private fun pagerWalk(
        tools: AgentStructuredDeviceTools,
        tool: String,
        base: JSONObject,
        pageLimit: Int,
        maxPages: Int,
    ): String {
        fun args(pageOffset: Int) =
            JSONObject(base.toString()).put("limit", pageLimit).put("offset", pageOffset)

        val first = callStructured(tools, tool, args(0))
            ?: return "page=$tool route returned nothing"
        if (!first.optBoolean("ok")) return "page=$tool code=${first.optString("code", "-")}"
        if (!first.has("total")) return "page=$tool total_missing=true count=${first.opt("count")}"
        val total = first.optInt("total", -1)

        var offset = 0
        var pages = 0
        var walked = 0
        var stalled = false
        var offsetEcho = true
        var cursorShape = true
        val truncatedFields = linkedSetOf<String>()
        var page: JSONObject? = first
        while (pages < maxPages) {
            val current = page ?: callStructured(tools, tool, args(offset))
            page = null
            if (current == null) return "page=$tool page_$pages returned nothing"
            if (!current.optBoolean("ok")) return "page=$tool page_$pages code=${current.optString("code", "-")}"
            offsetEcho = offsetEcho && current.optInt("offset", -2) == offset
            walked += current.optInt("count", -1)
            pages++
            current.optJSONArray("truncated_fields")?.let { fields ->
                for (index in 0 until fields.length()) truncatedFields += fields.optString(index)
            }
            val hasMore = current.optBoolean("has_more")
            val next = current.optInt("next_offset", -1)
            cursorShape = cursorShape && (hasMore == (next >= 0))
            if (!hasMore) break
            if (next <= offset) {
                stalled = true
                break
            }
            offset = next
        }

        val past = callStructured(tools, tool, JSONObject(base.toString()).put("offset", total + 5))
        val pastOk =
            past != null && past.optBoolean("ok") && past.optInt("count", -1) == 0 &&
                !past.optBoolean("has_more") && !past.has("next_offset") &&
                past.optInt("total", -1) == total
        val bad = callStructured(tools, tool, JSONObject(base.toString()).put("offset", "abc"))
        return "page=$tool total=$total pages=$pages walked=$walked match=${walked == total}" +
            " stalled=$stalled offset_echo=$offsetEcho cursor_shape=$cursorShape" +
            " truncated_fields=${truncatedFields.joinToString("+").ifEmpty { "-" }} notice=${first.has("notice")}" +
            " past_end=$pastOk bad_offset_code=${bad?.optString("code", "-")}"
    }

    private fun callStructured(tools: AgentStructuredDeviceTools, name: String, args: JSONObject): JSONObject? =
        runCatching { tools.execute(name, JSONObject(args.toString()))?.content }
            .getOrNull()?.let { runCatching { JSONObject(it) }.getOrNull() }

    /**
     * 技能正文与附属文件的分页在装机上走一遍：单测只证明形状，这里证明**他机器上真实存在的 SKILL.md**
     * 按游标翻完正好等于一次全量读、页边不劈字、越界与脏 offset 都被拒。
     *
     * 只落结构性数字与散列：技能正文可能带着他自己写的文字，一个字符都不进这份文件。
     */
    private fun skillPaging(): List<String> {
        val root = SkillRuntime.skillsRoot(this)
        if (!root.isDirectory) return listOf("skill skipped(no skills root)")
        val index = SkillRuntime.createIndexService(this)
        val entries = runCatching { index.listSkillsForManagement(forceRefresh = true) }
            .getOrNull()?.filter { it.installed && it.enabled }.orEmpty()
        if (entries.isEmpty()) return listOf("skill skipped(no enabled skill)")
        val tools = AgentLocalTools(
            context = this,
            logger = AndroidAgentLogger,
            terminalToolsEnabled = { false },
            skillIndexService = index,
            skillLoader = SkillRuntime.createLoader(this),
            skillResourceReader = SkillRuntime.createResourceReader(this),
            runAvailableSkillIds = entries.map { it.id }.toSet(),
        )
        val out = mutableListOf("skill enabled=${entries.size} probed=${minOf(entries.size, SKILL_PROBE_LIMIT)}")
        try {
            entries.take(SKILL_PROBE_LIMIT).forEach { entry ->
                val id = JSONObject().put("skillId", entry.id)
                val tag = "skill=${entry.id.hashCode()}"
                out += "$tag ${pageWalk(tools, "skills_read", id, "bodyMarkdown", "bodyTotalChars", "bodyTruncated", "bodyNextOffset")}"
                out += "$tag ${refWalk(tools, id)}"
                out += "$tag " + caseOf(tools, "skills_read", id.put("offset", -1))
                out += "$tag " + caseOf(tools, "skills_read", JSONObject().put("skillId", entry.id).put("offset", PAST_THE_END))
                out += "$tag " + caseOf(tools, "skills_read", JSONObject().put("skillId", entry.id).put("offset", "512 起步"))
            }
        } finally {
            runCatching { tools.close() }
        }
        return out
    }

    /** 附属文件：优先取 skills_read 的 references 第一项；这台机器上的内置技能没有 references，就退回读 SKILL.md 本身。 */
    private fun refWalk(tools: AgentLocalTools, id: JSONObject): String {
        val first = call(tools, "skills_read", JSONObject(id.toString()).put("maxChars", 512))
            ?.optJSONArray("references")
            ?.let { if (it.length() == 0) null else it.getString(0) }
            ?: "SKILL.md"
        return "path_is_skill_md=${first == "SKILL.md"} " + pageWalk(
            tools,
            "skills_read_resource",
            JSONObject(id.toString()).put("relativePath", first),
            "text",
            "totalChars",
            "truncated",
            "nextOffset",
        )
    }

    private fun pageWalk(
        tools: AgentLocalTools,
        tool: String,
        base: JSONObject,
        textKey: String,
        totalKey: String,
        truncatedKey: String,
        nextKey: String,
    ): String {
        val whole = call(tools, tool, JSONObject(base.toString()).put("maxChars", MAX_PAGE_CHARS))
            ?: return "$tool unavailable"
        if (!whole.optBoolean("ok")) return "$tool code=${whole.optString("code", "-")}"
        val full = whole.optString(textKey)
        if (whole.optBoolean(truncatedKey)) {
            return "$tool chars=${full.length} whole_page_still_cut=true total=${whole.opt(totalKey)}"
        }
        val pages = mutableListOf<String>()
        var offset = 0
        var count = 0
        var stalled = false
        var midline = 0
        while (count < SKILL_MAX_PAGES) {
            val page = call(
                tools,
                tool,
                JSONObject(base.toString()).put("maxChars", SKILL_PAGE_CHARS).put("offset", offset),
            ) ?: break
            pages += page.optString(textKey)
            if (page.has("startsMidline")) midline++
            count++
            if (!page.optBoolean(truncatedKey)) break
            val next = page.optInt(nextKey, -1)
            if (next <= offset) {
                stalled = true
                break
            }
            offset = next
        }
        val stitched = pages.joinToString("")
        val dangling = pages.count { it.isNotEmpty() && (it.first().isLowSurrogate() || it.last().isHighSurrogate()) }
        return "$tool chars=${full.length} total=${whole.opt(totalKey)} pages=$count stalled=$stalled" +
            " midline=$midline dangling_surrogate=$dangling stitch=${stitched.length} equals_full=${stitched == full}"
    }

    private fun caseOf(tools: AgentLocalTools, tool: String, args: JSONObject): String {
        val parsed = call(tools, tool, args) ?: return "$tool[${args.opt("offset")}] route returned nothing"
        return "$tool[offset=${args.opt("offset")}] ok=${parsed.optBoolean("ok")} code=${parsed.optString("code", "-")}" +
            " chars=${parsed.optString(if (tool == "skills_read") "bodyMarkdown" else "text").length}" +
            " truncated=${parsed.opt(if (tool == "skills_read") "bodyTruncated" else "truncated")}" +
            " midline=${parsed.has("startsMidline")}"
    }

    private fun call(tools: AgentLocalTools, name: String, args: JSONObject): JSONObject? =
        runCatching {
            tools.execute(AgentModelClient.ToolCall(id = "probe-$name", name = name, argumentsJson = args.toString())).content
        }.getOrNull()?.let { runCatching { JSONObject(it) }.getOrNull() }

    /**
     * 反向对照：拿一个**在合法区间内但本机没有**的小时/分钟/关键词各筛一次。
     *
     * 只测"筛得中"等于没测——`hour=9` 在恰好只有一条 09:00 闹钟的机器上，参数被吞也会返回同一条。
     * 吞参数的缺陷只有"筛不中时必须真的少一条"才现形，所以这三条 each 都得是 count=0。
     */
    private fun negativeFilters(tools: AgentPrivateDatabaseTools): List<String> {
        val whole = parse(tools, "list_alarms", JSONObject().put("limit", MAX_LIMIT)) ?: return listOf("negative unavailable")
        val rows = items(whole)
        if (rows.length() == 0) return listOf("negative skipped(no rows)")
        val first = rows.getJSONObject(0)
        val absentHour = (0 until 24).first { h -> (0 until rows.length()).none { rows.getJSONObject(it).optInt("hour", -1) == h } }
        val absentMinute = (0 until 60).first { m -> (0 until rows.length()).none { rows.getJSONObject(it).optInt("minute", -1) == m } }
        val out = mutableListOf(
            "negative rows=${rows.length()} hour=${first.optInt("hour", -1)}:${first.optInt("minute", -1)}",
        )
        out += case(tools, "list_alarms", JSONObject().put("hour", absentHour))
        out += case(tools, "list_alarms", JSONObject().put("minute", absentMinute))
        out += case(tools, "list_alarms", JSONObject().put("query", ABSENT_KEYWORD))
        out += case(tools, "list_alarms", JSONObject().put("hour", first.optInt("hour", -1)).put("minute", absentMinute))
        return out
    }

    /** 一页一条地翻到底：每页的身份散列收起来，最后与"一次全量"比总数、比漏重——翻完的并集必须正好等于全量。 */
    private fun walk(tools: AgentPrivateDatabaseTools, tool: String): List<String> {
        val whole = parse(tools, tool, JSONObject().put("limit", MAX_LIMIT)) ?: return listOf("walk=$tool unavailable")
        val total = items(whole).length()
        val seen = mutableListOf<Int>()
        var offset = 0
        var pages = 0
        var stalled = false
        while (pages < MAX_PAGES) {
            val page = parse(tools, tool, JSONObject().put("limit", PAGE_LIMIT).put("offset", offset)) ?: break
            val rows = items(page)
            seen += (0 until rows.length()).map { identity(rows.getJSONObject(it)) }
            pages++
            if (!page.optBoolean("has_more")) break
            val next = page.optInt("next_offset", -1)
            if (next <= offset) {
                stalled = true
                break
            }
            offset = next
        }
        return listOf(
            "walk=$tool total=$total pages=$pages walked=${seen.size} distinct=${seen.distinct().count()}" +
                " stalled=$stalled missing=${total - seen.distinct().count()} over=${seen.size - total}",
        )
    }

    /** 目录里写着 hour 能筛，那就照全量第一条的小时真筛一次：命中的每一条都得是这个小时。 */
    private fun hourFilter(tools: AgentPrivateDatabaseTools): List<String> {
        val whole = parse(tools, "list_alarms", JSONObject().put("limit", MAX_LIMIT)) ?: return listOf("hour unavailable")
        val rows = items(whole)
        if (rows.length() == 0) return listOf("hour skipped(no rows)")
        val hour = rows.getJSONObject(0).optInt("hour", -1)
        val filtered = parse(tools, "list_alarms", JSONObject().put("limit", MAX_LIMIT).put("hour", hour))
            ?: return listOf("hour=$hour call failed")
        val matched = items(filtered)
        val allSame = (0 until matched.length()).all { matched.getJSONObject(it).optInt("hour", -1) == hour }
        return listOf("hour=$hour full=${rows.length()} matched=${matched.length()} all_same_hour=$allSame")
    }

    private fun case(tools: AgentPrivateDatabaseTools, tool: String, args: JSONObject): String {
        val sent = args.keys().asSequence().sorted().joinToString(" ") { "$it=${args.opt(it)}" }
        val parsed = parse(tools, tool, args)
            ?: return "case=$tool [$sent] -> route returned nothing"
        return "case=$tool [$sent] -> ok=${parsed.optBoolean("ok")} code=${parsed.optString("code", "-")}" +
            " backend=${parsed.optString("backend", "-")} offset=${parsed.opt("offset")}" +
            " count=${parsed.opt("count")} has_more=${parsed.opt("has_more")}" +
            " next_offset=${parsed.opt("next_offset")} truncated=${parsed.opt("truncated")}" +
            " notice_chars=${parsed.optString("notice").length} keys=${identities(items(parsed))}"
    }

    private fun parse(tools: AgentPrivateDatabaseTools, name: String, args: JSONObject): JSONObject? =
        runCatching { tools.execute(name, JSONObject(args.toString()))?.content }
            .getOrNull()?.let { runCatching { JSONObject(it) }.getOrNull() }

    private fun items(json: JSONObject): JSONArray = json.optJSONArray("items") ?: JSONArray()

    private fun identities(rows: JSONArray): String =
        (0 until rows.length()).joinToString(",") { identity(rows.getJSONObject(it)).toString() }

    /** 身份只用 `_id` 或触发时间戳这两个数字，绝不用标签文字。 */
    private fun identity(item: JSONObject): Int =
        if (item.has("_id")) item.optLong("_id").toInt() else item.optLong("next_fire_epoch_ms").toString().hashCode()

    private companion object {
        const val OUT_FILE = "device-paging.txt"
        const val MEMORY_OUT_FILE = "memory-probe.txt"
        const val EXTRA_MEMORY_ONLY = "memory-only"
        const val PAGE_LIMIT = 1
        const val MAX_LIMIT = 50
        const val MAX_PAGES = 12
        const val PAST_THE_END = 9_999
        const val ABSENT_KEYWORD = "zzqx-absent-9d3f"
        const val SKILL_PROBE_LIMIT = 4
        const val SKILL_MAX_PAGES = 40
        const val SKILL_PAGE_CHARS = 512
        const val MAX_PAGE_CHARS = 64_000

        /** 档案层探针：正文全是这几个自造串，没有一句来自他真说过的话。 */
        const val ARCHIVE_TEXT = "探针合成事实甲 xr500probe"
        const val ARCHIVE_TEXT_2 = "探针合成事实乙 取代甲"
        const val ARCHIVE_TEXT_3 = "探针合成事实丙 取代不存在的"
        const val ARCHIVE_TEXT_4 = "探针合成事实丁 外部追加"
        const val LONELY_TOKEN = "lonelytoken7z"
        const val SCALE_ENTRIES = 19_980
        const val SCALE_SPARSE_INDEX = 10_000
        const val SCALE_BASE_MILLIS = 1_700_000_000_000L
        const val COMPACT_READ_LIMIT = 30

        /** 本家写法：`yyyy-MM-dd HH:mm:ss XXX`（#145–#148），偏移前那一个空格是这个家的形状。 */
        val HOUSE_TIME = Regex("""\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2} [+-]\d{2}:\d{2}""")

        /**
         * 工具、固定入参、每页条数、最多翻几页。
         *
         * `scan_wifi` 带 `refresh=false`：分页要走同一份缓存结果，探针不替用户触发扫描；
         * 其余工具没有可安全缩小的窗口参数，按默认窗口取。
         */
        val STRUCTURED_CASES =
            listOf(
                ProbeCase("recent_app_activity", JSONObject(), pageLimit = 5, maxPages = 20),
                ProbeCase("app_usage_summary", JSONObject(), pageLimit = 5, maxPages = 20),
                ProbeCase("search_notification_history", JSONObject(), pageLimit = 5, maxPages = 20),
                ProbeCase("recent_notifications", JSONObject(), pageLimit = 5, maxPages = 20),
                ProbeCase("read_sms_code", JSONObject(), pageLimit = 5, maxPages = 20),
                ProbeCase("scan_wifi", JSONObject().put("refresh", false), pageLimit = 5, maxPages = 10),
                ProbeCase("wifi_credentials", JSONObject(), pageLimit = 5, maxPages = 10),
            )
    }

    private data class ProbeCase(val tool: String, val base: JSONObject, val pageLimit: Int, val maxPages: Int)
}