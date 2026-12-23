package io.github.mangi.eta.agent.memory

import io.github.mangi.eta.core.DeviceLocalTime
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.json.JSONArray
import org.json.JSONObject

/**
 * 档案层三条动作对模型负责的口径：说明里声明的参数一律真读，读不懂就报 `INVALID_ARGUMENT`。
 *
 * `optString` 兜一个默认值继续跑是 #132 那一族的成因——模型以为筛过了，其实拿到的是全量。
 * 这里同时钉两件只有档案层会出的错：空结果不许讲成"用户没提过这件事"，
 * 以及 `created_local` 那一列必须原样填得回 `since`/`until`（#148：自己发出去的写法自己得收得下）。
 */
class MemoryArchiveToolsTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val day = 86_400_000L
    private var now = 1_700_000_000_000L

    @Test
    fun rememberThenRecallThenForgetLeavesNothingBehind() {
        val tools = tools()

        val written = JSONObject(
            tools.remember(
                JSONObject().put("text", "网关的型号是 XR500").put("kind", "procedure").put("tags", JSONArray().put("网络")),
            ),
        )

        assertTrue("存进去要带 id：" + written.opt("message"), written.getBoolean("ok"))
        assertEquals("procedure", written.getJSONObject("entry").getString("kind"))
        assertEquals(listOf("网络"), written.getJSONObject("entry").stringList("tags"))
        assertTrue("存条目要提醒它档案不会自动进提示：" + written.optString("notice"), written.getString("notice").contains("memory_write"))

        val found = JSONObject(tools.recall(JSONObject().put("query", "网关型号")))
        assertEquals(1, found.getInt("matched_total"))
        assertTrue(found.getJSONArray("entries").getJSONObject(0).getString("text").contains("XR500"))

        val removed = JSONObject(tools.forget(JSONObject().put("id", found.getJSONArray("entries").getJSONObject(0).getString("id"))))
        assertTrue(removed.getBoolean("ok"))
        assertEquals(0, JSONObject(tools.recall(JSONObject())).getInt("archive_entries"))
    }

    /** 说明里声明的每个参数都要真的改变返回，否则就是"声明了却被吞掉"。 */
    @Test
    fun everyDeclaredRecallParameterChangesWhatComesBack() {
        val tools = tools()
        tools.remember(JSONObject().put("text", "网关型号 XR500").put("kind", "fact").put("tags", JSONArray().put("网络")))
        now += day
        tools.remember(JSONObject().put("text", "会议室在三层的东侧，投影仪型号已登记").put("kind", "episode"))

        assertEquals("不带参数就是整份档案", 2, JSONObject(tools.recall(JSONObject())).getInt("matched_total"))
        assertEquals("只给 kind 就该只剩那一类", 1, JSONObject(tools.recall(JSONObject().put("kind", "episode"))).getInt("matched_total"))
        assertEquals("query 决定命中与否", 1, JSONObject(tools.recall(JSONObject().put("query", "网关"))).getInt("matched_total"))
        assertEquals("query 打不着就不许凑数", 0, JSONObject(tools.recall(JSONObject().put("query", "蓝牙"))).getInt("matched_total"))

        // 两条都命中同一条 query，但强弱不同：这一对专门用来验 sort 真的换了排序键。
        assertEquals(
            "relevance 要先把命中更多词的那条排在前面",
            "fact",
            JSONObject(tools.recall(JSONObject().put("query", "网关型号")))
                .getJSONArray("entries").getJSONObject(0).getString("kind"),
        )
        assertEquals(
            "sort=recent 配上 query 也要照时间排，不许还按相关度",
            "episode",
            JSONObject(tools.recall(JSONObject().put("query", "网关型号").put("sort", "recent")))
                .getJSONArray("entries").getJSONObject(0).getString("kind"),
        )

        val byRecent = JSONObject(tools.recall(JSONObject().put("sort", "recent")))
        assertEquals("按时间排要先给最近记的那条", "episode", byRecent.getJSONArray("entries").getJSONObject(0).getString("kind"))
        assertFalse("按时间排不许假装修过相关度", byRecent.getJSONArray("entries").getJSONObject(0).has("score"))

        assertEquals(
            "窗口只框得住后一条",
            1,
            JSONObject(tools.recall(JSONObject().put("since", house(now)))).getInt("matched_total"),
        )
        assertEquals(
            "limit 只决定给几条，不该改变命中数",
            1,
            JSONObject(tools.recall(JSONObject().put("limit", 1))).getInt("count"),
        )
        assertEquals(2, JSONObject(tools.recall(JSONObject().put("limit", 1))).getInt("matched_total"))
    }

    @Test
    fun junkArgumentsComeBackAsInvalidArgumentRatherThanQuietDefaults() {
        val tools = tools()
        val windows = listOf(
            "limit 是字符串" to JSONObject().put("limit", "2"),
            "limit 越上界" to JSONObject().put("limit", 31),
            "limit 越下界" to JSONObject().put("limit", 0),
            "offset 负数" to JSONObject().put("offset", -1),
            "sort 没登记过" to JSONObject().put("sort", "hot"),
            "kind 没登记过" to JSONObject().put("kind", "notes"),
            "since 只给日期" to JSONObject().put("since", "2026-10-05"),
            "since 是裸 epoch" to JSONObject().put("since", "1700000000000"),
            "窗口倒置" to JSONObject().put("since", house(now + day)).put("until", house(now)),
        )
        windows.forEach { (what, args) ->
            val result = JSONObject(tools.recall(args))
            assertFalse("$what 不该被当成合法参数：" + result.opt("message"), result.optBoolean("ok", true))
            assertEquals("$what 该报参数无效", "INVALID_ARGUMENT", result.getString("code"))
        }

        val writes = listOf(
            "没有正文" to JSONObject(),
            "正文是空白" to JSONObject().put("text", "  \n "),
            "kind 没登记过" to JSONObject().put("text", "一条事实").put("kind", "notes"),
            "tags 里混进数字" to JSONObject().put("text", "一条事实").put("tags", JSONArray().put(1)),
            "tags 超数量" to JSONObject().put("text", "一条事实").put("tags", JSONArray().apply { (1..9).forEach { put("标签$it") } }),
            "单个 tag 超长" to JSONObject().put("text", "一条事实").put("tags", JSONArray().put("标签".repeat(30))),
            "conversation 超长" to JSONObject().put("text", "一条事实").put("conversation", "会话".repeat(40)),
        )
        writes.forEach { (what, args) ->
            val result = JSONObject(tools.remember(args))
            assertFalse("$what 不该被悄悄换成默认值写下去：" + result.opt("message"), result.optBoolean("ok", true))
            assertEquals("$what 该报参数无效", "INVALID_ARGUMENT", result.getString("code"))
        }

        val forget = JSONObject(tools.forget(JSONObject()))
        assertFalse("不带 id 的删除不许当成功", forget.optBoolean("ok", true))
        assertEquals("INVALID_ARGUMENT", forget.getString("code"))
        assertEquals("一条也不该落盘", 0, JSONObject(tools.recall(JSONObject())).getInt("archive_entries"))
    }

    /** #148 的口径：结果里那一列 `created_local`，原样填回 `since`/`until` 必须收得下，换成正经 ISO 也收。 */
    @Test
    fun aCreatedLocalColumnFeedsStraightBackIntoTheTimeWindow() {
        val tools = tools()
        val createdLocal = JSONObject(tools.remember(JSONObject().put("text", "路由器每年四月重启一次")))
            .getJSONObject("entry").getString("created_local")

        val sameValue = JSONObject(tools.recall(JSONObject().put("since", createdLocal).put("until", createdLocal)))
        assertEquals("自己发出去的写法要收得下：${sameValue.opt("message")}", 1, sameValue.getInt("matched_total"))

        val asIso = JSONObject(
            tools.recall(JSONObject().put("since", createdLocal.replaceFirst(" ", "T").replace(" ", ""))),
        )
        assertTrue("同一时刻换成正经 ISO 也要收：${asIso.opt("message")}", asIso.getBoolean("ok"))
        assertEquals(1, asIso.getInt("matched_total"))

        assertEquals(1, JSONObject(tools.recall(JSONObject().put("since", createdLocal).put("until", house(now + day)))).getInt("matched_total"))
        assertEquals("窗口挪到明天就不该再有命中", 0, JSONObject(tools.recall(JSONObject().put("since", house(now + day)))).getInt("matched_total"))
    }

    /** 游标必须指向真的下一页：条数、has_more 和 next_offset 要互相对得上。 */
    @Test
    fun theCursorPointsAtANextPageThatIsActuallyDifferent() {
        val tools = tools()
        (1..5).forEach { index ->
            now = 1_700_000_000_000L + index * day
            tools.remember(JSONObject().put("text", "设备第 $index 次核对通过"))
        }

        val first = JSONObject(tools.recall(JSONObject().put("query", "设备核对通过").put("limit", 2)))
        assertEquals(2, first.getInt("count"))
        assertEquals(5, first.getInt("matched_total"))
        assertTrue(first.getBoolean("has_more"))
        assertTrue("has_more 必须同时给 truncated，折叠行才说得出「还有更多」", first.getBoolean("truncated"))
        assertEquals(2, first.getInt("next_offset"))

        val second = JSONObject(
            tools.recall(JSONObject().put("query", "设备核对通过").put("limit", 2).put("offset", first.getInt("next_offset"))),
        )
        assertEquals(2, second.getInt("count"))
        assertEquals(4, second.getInt("next_offset"))
        assertEquals("第二页不许和第一页重复", 4, (first.entryIds() + second.entryIds()).distinct().size)

        val last = JSONObject(
            tools.recall(JSONObject().put("query", "设备核对通过").put("limit", 2).put("offset", second.getInt("next_offset"))),
        )
        assertEquals(1, last.getInt("count"))
        assertFalse(last.getBoolean("has_more"))
        assertFalse("到尾了不许再留一个能继续读的口子", last.has("next_offset"))
        assertEquals(5, (first.entryIds() + second.entryIds() + last.entryIds()).distinct().size)
    }

    /** 空档案要老实说"这一层没有"，不许替用户的历史下结论。 */
    @Test
    fun anEmptyArchiveSaysSoWithoutRewritingWhatTheUserActuallySaid() {
        val empty = JSONObject(tools().recall(JSONObject().put("query", "上次说过的银行卡尾号")))

        assertEquals(0, empty.getInt("matched_total"))
        assertEquals(0, empty.getJSONArray("entries").length())
        assertTrue(
            "空结果要把话说回这一层的边界：" + empty.optString("notice"),
            empty.getString("notice").contains("不代表用户未提及该事项"),
        )
        assertFalse(empty.optBoolean("scan_limited"))
    }

    /** 没给 query 却选了 relevance：排名无从计算，要讲明白这次实际是按时间列的。 */
    @Test
    fun relevanceWithoutAQuerySaysItFellBackToTime() {
        val tools = tools()
        tools.remember(JSONObject().put("text", "第一条"))
        now += day
        tools.remember(JSONObject().put("text", "第二条"))

        val listed = JSONObject(tools.recall(JSONObject().put("sort", "relevance")))

        assertTrue("要说清这次其实按时间列：" + listed.optString("notice"), listed.getString("notice").contains("按写入时间倒序"))
        assertEquals("第二条", listed.getJSONArray("entries").getJSONObject(0).getString("text"))
    }

    /** 同一个事实的第二种写法不该变成两份档案；报回去的那条要带着能接着用的 id。 */
    @Test
    fun aSecondCopyOfTheSameSentencePointsBackAtTheEntryThatAlreadyExists() {
        val tools = tools()
        val existingId = JSONObject(tools.remember(JSONObject().put("text", "Eta 的调试包名是 io.github.mangi.eta.dev")))
            .getJSONObject("entry").getString("id")

        val again = JSONObject(tools.remember(JSONObject().put("text", "  Eta 的调试包名是  io.github.mangi.eta.dev  ")))

        assertFalse(again.getBoolean("ok"))
        assertEquals("MEMORY_DUPLICATE", again.getString("code"))
        assertEquals(existingId, again.getJSONObject("existing").getString("id"))
        assertTrue("要给出下一步怎么走：" + again.getString("message"), again.getString("message").contains("supersedes"))
        assertEquals(1, JSONObject(tools.recall(JSONObject())).getInt("archive_entries"))
    }

    @Test
    fun supersedeAndForgetBothTakeTheOldEntryOutOfEveryQuery() {
        val tools = tools()
        val stale = JSONObject(tools.remember(JSONObject().put("text", "网关的型号是 XR300"))).getJSONObject("entry").getString("id")
        assertEquals(1, JSONObject(tools.recall(JSONObject().put("query", "网关型号"))).getInt("matched_total"))

        val superseded = JSONObject(
            tools.remember(JSONObject().put("text", "网关的型号是 XR500").put("supersedes", JSONArray().put(stale))),
        )
        assertTrue("取代一条不存在的 id 要如实报：" + superseded.opt("message"), superseded.getBoolean("ok"))

        val after = JSONObject(tools.recall(JSONObject().put("query", "网关型号")))
        assertEquals(listOf("网关的型号是 XR500"), after.entryTexts())
        assertEquals("被取代的条数要看得见，模型才知道档案在膨胀", 1, after.getInt("archive_superseded_entries"))

        val replacement = after.getJSONArray("entries").getJSONObject(0).getString("id")
        assertTrue(JSONObject(tools.forget(JSONObject().put("id", replacement))).getBoolean("ok"))
        assertEquals(0, JSONObject(tools.recall(JSONObject())).getInt("archive_entries"))
    }

    @Test
    fun anUnknownIdIsAFailureOnBothSidesRatherThanASilentSuccess() {
        val tools = tools()
        tools.remember(JSONObject().put("text", "先记一条能用的"))

        val supersede = JSONObject(tools.remember(JSONObject().put("text", "换成另一条").put("supersedes", JSONArray().put("m_没有这个id"))))
        assertFalse(supersede.optBoolean("ok", true))
        assertEquals("MEMORY_SUPERSEDE_NOT_FOUND", supersede.getString("code"))

        val forget = JSONObject(tools.forget(JSONObject().put("id", "m_没有这个id")))
        assertFalse("删不存在的 id 回成功，等于让模型以为处理过了", forget.optBoolean("ok", true))
        assertEquals("MEMORY_ENTRY_NOT_FOUND", forget.getString("code"))
        assertTrue("要告诉它去哪找回 id：" + forget.getString("message"), forget.getString("message").contains("memory_recall"))
        assertEquals("两条失败都不许动过档案", 1, JSONObject(tools.recall(JSONObject())).getInt("archive_entries"))
    }

    /** 三条动作都带同一组体积字段：模型判断"该不该合并清理"靠的就是这几个数。 */
    @Test
    fun everyActionReportsTheSameSizeKeys() {
        val tools = tools()
        val written = JSONObject(tools.remember(JSONObject().put("text", "网关的型号是 XR500")))
        val listed = JSONObject(tools.recall(JSONObject()))
        val removed = JSONObject(tools.forget(JSONObject().put("id", written.getJSONObject("entry").getString("id"))))

        val calls = listOf("memory_remember" to written, "memory_recall" to listed, "memory_forget" to removed)
        calls.forEach { (tool, result) ->
            assertEquals(tool, result.getString("tool"))
            listOf("archive_entries", "archive_bytes", "archive_live_bytes", "archive_text_chars", "archive_superseded_entries").forEach { key ->
                assertTrue("$tool 少了 $key 这个体积字段", result.has(key))
            }
            assertTrue("$tool 的日志字节该是正数", result.getLong("archive_bytes") > 0L)
            assertTrue("$tool 的在用字节不许是负数", result.getLong("archive_live_bytes") >= 0L)
        }
        assertEquals("写入与检索要报同一个数", written.getLong("archive_live_bytes"), listed.getLong("archive_live_bytes"))
        assertTrue(
            "删除必须真的把在用字节降下来——上限按在用量算，降不下来就等于把用户锁在超限状态里",
            removed.getLong("archive_live_bytes") < listed.getLong("archive_live_bytes"),
        )
    }

    /** 时间列给本家写法，另配一个算好的岁数：模型不必自己心算时区，也不用自己除毫秒。 */
    @Test
    fun entryTimesComeBackAsHouseValuesPlusAReadableAge() {
        val tools = tools()
        tools.remember(JSONObject().put("text", "网关在凌晨三点自动重启"))
        now += 3 * day + day / 4

        val entry = JSONObject(tools.recall(JSONObject())).getJSONArray("entries").getJSONObject(0)

        assertTrue("时间列不许是空串", entry.getString("created_local").isNotEmpty())
        assertTrue(
            "发出去的时间要能被自己读回（#148）：" + entry.getString("created_local"),
            DeviceLocalTime.readHouse(entry.getString("created_local")) != null,
        )
        assertEquals(3.2, entry.getDouble("age_days"), 0.05)
    }

    /** 删除回执给的是被删掉的整条正文，不是前 160 字——模型转述给用户时不能把半截当成原文。 */
    @Test
    fun forgetHandsBackTheWholeDeletedTextInsteadOfAPrefix() {
        val tools = tools()
        val body = "开头" + "x".repeat(300) + "结尾"
        val id = JSONObject(tools.remember(JSONObject().put("text", body)))
            .getJSONObject("entry").getString("id")

        val removed = JSONObject(tools.forget(JSONObject().put("id", id)))

        assertTrue(removed.getBoolean("ok"))
        assertEquals(body, removed.getJSONObject("removed").getString("text"))
    }

    /** 日志里有读不懂的残行时，空结果必须带上这件事；否则"档案里没有"会被讲成"用户没说过"。 */
    @Test
    fun anUnreadableJournalLineIsAnnouncedAlongsideAnEmptyRecall() {
        val tools = tools()
        tools.remember(JSONObject().put("text", "档案里唯一能读的一条"))
        toolJournal().appendText("{\"op\":\"remember\",\"id\":\"m_torn\"\n", Charsets.UTF_8)

        val miss = JSONObject(tools.recall(JSONObject().put("query", "蓝牙耳机配对")))

        assertEquals(0, miss.getInt("matched_total"))
        assertEquals(1, miss.optInt("archive_unreadable_lines"))
        assertTrue("空结果要带上残行这件事：" + miss.optString("notice"), miss.getString("notice").contains("无法解析"))
        assertTrue("原来那句边界说明也要留着", miss.getString("notice").contains("不代表用户未提及该事项"))
    }

    /** 压缩失败只影响空间回收，记录已经落盘：回执要 ok=true，另带一条说明。 */
    @Test
    fun aFailedCompactionIsReportedAsAWarningWhileTheWriteStaysSuccessful() {
        val tools = tools()
        val archiveDir = File(temporaryFolder.root, "case/memory/archive")
        archiveDir.mkdirs()
        val dead = JSONObject().put("op", "forget").put("id", "m_dead" + "x".repeat(96)).toString()
        val builder = StringBuilder()
        while (builder.length < MemoryArchiveStore.COMPACT_TRIGGER_BYTES + MemoryArchiveStore.COMPACT_SLACK_BYTES + 128_000) {
            builder.append(dead).append('\n')
        }
        toolJournal().writeText(builder.toString(), Charsets.UTF_8)
        File(archiveDir, "entries.jsonl.tmp").mkdirs()

        val written = runCatching { tools.remember(JSONObject().put("text", "压缩失败时记下的一条")) }

        assertTrue(
            "记录已经落盘，不许报成写入失败：" + written.exceptionOrNull()?.message,
            written.isSuccess,
        )
        val result = JSONObject(requireNotNull(written.getOrNull()))
        assertTrue("ok 不许翻成 false：" + result.opt("message"), result.getBoolean("ok"))
        assertTrue("回执要说明压缩没完成：" + result.optString("notice"), result.getString("notice").contains("压缩"))
        assertEquals(1, JSONObject(tools.recall(JSONObject())).getInt("archive_entries"))
    }

    /** 纯标点/表情的 query 一个词都切不出来：空结果的原因不许讲成"档案里没有"。 */
    @Test
    fun aQueryWithoutAnySearchableWordSaysWhyInsteadOfClaimingAnEmptyArchive() {
        val tools = tools()
        tools.remember(JSONObject().put("text", "网关的型号是 XR500"))

        val result = JSONObject(tools.recall(JSONObject().put("query", "？？！😀")))

        assertEquals(0, result.getInt("matched_total"))
        val notice = result.getString("notice")
        assertTrue("要说明 query 本身没有可检索的字词：$notice", notice.contains("没有可检索"))
        assertFalse("不许借用「用户没提过」那句：$notice", notice.contains("不代表用户未提及该事项"))
        assertTrue("要带可判定的标记", result.optBoolean("query_unsearchable"))
    }

    /**
     * sort=recent 时 query 一个字都没用上：回执不说明的话，和"按关键词搜到了全部"长得一模一样，
     * 模型会把整份时间窗当成命中结果转述给用户。
     */
    @Test
    fun aTimeSortedRecallSaysTheQueryWasNotUsedInsteadOfLookingLikeAMatch() {
        val tools = tools()
        tools.remember(JSONObject().put("text", "咖啡豆放在厨房第二层柜子").put("kind", "fact"))
        now += day
        tools.remember(JSONObject().put("text", "路由器已经重启过一次").put("kind", "fact"))

        val recent = JSONObject(tools.recall(JSONObject().put("query", "咖啡").put("sort", "recent")))
        assertEquals("recent 不筛条目，两条都在", 2, recent.getInt("matched_total"))
        assertTrue("要带可判定的标记", recent.optBoolean("query_ignored"))
        val notice = recent.optString("notice")
        assertTrue("要说明 query 没有参与：$notice", notice.contains("不按 query"))

        val relevance = JSONObject(tools.recall(JSONObject().put("query", "咖啡")))
        assertEquals(1, relevance.getInt("matched_total"))
        assertFalse("真的用了 query 时不许也挂这个标记", relevance.optBoolean("query_ignored"))
        assertFalse("用了 query 时不许说它没参与：" + relevance.optString("notice"), relevance.optString("notice").contains("不按 query"))
    }

    /**
     * 压缩没做完这句说明只跟着"刚刚写过"的那条回执。
     *
     * 早先三条动作共用一份口径：谁先取到就按"本次改动已写入档案日志"讲。同一线程里写完马上发回执时
     * 这句话还错位不到哪儿去；两条工具调用交错（档案层按单次调用加锁，追加和发回执之间不是原子的），
     * 先取到的若是 `memory_recall`，它这一次什么都没写却报告已落盘，而真正该收到警告的写入收不到。
     * 这里直接用 store 攒出"刚追加完、回执还没发"的状态，把那次交错变成可重复的现场。
     */
    @Test
    fun onlyTheReceiptThatActuallyWroteClaimsAWriteWhenCompactionFails() {
        val archive = MemoryArchiveStore(File(temporaryFolder.root, "case"))
        val tools = MemoryArchiveTools(archive) { now }
        seedADeadLineHeavyJournalBlockingCompaction()

        archive.remember(
            kind = MemoryArchiveKind.Fact,
            text = "网关的型号是 XR500",
            tags = emptyList(),
            supersedes = emptyList(),
            sourceConversation = null,
            nowMillis = now,
        )

        val peeked = JSONObject(tools.recall(JSONObject()))
        val peekNotice = peeked.getString("notice")
        assertTrue("检索要说得出旧条目没回收完：" + peekNotice, peekNotice.contains("压缩未完成"))
        for (claim in listOf("本次改动已写入", "下次写入会再试", "不影响已写入的内容")) {
            assertFalse("检索没写过，不许出现「$claim」：" + peekNotice, peekNotice.contains(claim))
        }
        assertFalse("检索回执不许写成一条落盘说明：" + peeked, peeked.optString("message").contains("已写入"))

        val blocker = File(temporaryFolder.root, "case/memory/archive/entries.jsonl.tmp")
        reopenCompactionBlocker(blocker)
        val written = JSONObject(tools.remember(JSONObject().put("text", "会议室在三层的东侧")))
        assertTrue(
            "写入回执要说本次已经落盘：" + written.optString("notice"),
            written.getString("notice").contains("本次改动已写入档案日志"),
        )

        reopenCompactionBlocker(blocker)
        val removed = JSONObject(
            tools.forget(JSONObject().put("id", written.getJSONObject("entry").getString("id"))),
        )
        assertTrue(
            "forget 也追加了一条，回执同样按写入口径：" + removed.optString("notice"),
            removed.getString("notice").contains("本次改动已写入档案日志"),
        )
    }

    private fun reopenCompactionBlocker(blocker: File) {
        if (blocker.exists()) blocker.delete()
        assertTrue("前置条件：这一次写入仍然压不成", blocker.mkdirs())
    }

    /** 把日志撑到需要压缩，再用同名临时目录挡住压缩——记录照常落盘，只有回收做不成。 */
    private fun seedADeadLineHeavyJournalBlockingCompaction() {
        val archiveDir = File(temporaryFolder.root, "case/memory/archive")
        archiveDir.mkdirs()
        val dead = JSONObject().put("op", "forget").put("id", "m_dead" + "x".repeat(96)).toString()
        val builder = StringBuilder()
        while (builder.length < MemoryArchiveStore.COMPACT_TRIGGER_BYTES + MemoryArchiveStore.COMPACT_SLACK_BYTES + 128_000) {
            builder.append(dead).append('\n')
        }
        toolJournal().writeText(builder.toString(), Charsets.UTF_8)
        File(archiveDir, "entries.jsonl.tmp").mkdirs()
    }

    private fun tools(): MemoryArchiveTools =
        MemoryArchiveTools(MemoryArchiveStore(File(temporaryFolder.root, "case"))) { now }

    private fun toolJournal(): File = File(temporaryFolder.root, "case/memory/archive/entries.jsonl")

    private fun house(millis: Long): String = DeviceLocalTime.of(millis, DeviceLocalTime.Unit.MILLISECONDS)

    private fun JSONObject.stringList(key: String): List<String> = getJSONArray(key).let { (0 until it.length()).map(it::getString) }

    private fun JSONObject.entryTexts(): List<String> = getJSONArray("entries").let { array ->
        (0 until array.length()).map { array.getJSONObject(it).getString("text") }
    }

    private fun JSONObject.entryIds(): List<String> = getJSONArray("entries").let { array ->
        (0 until array.length()).map { array.getJSONObject(it).getString("id") }
    }
}
