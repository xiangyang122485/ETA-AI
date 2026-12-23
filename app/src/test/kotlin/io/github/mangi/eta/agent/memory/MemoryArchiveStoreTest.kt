package io.github.mangi.eta.agent.memory

import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 档案层落盘的最基本要求：`remember` 说记下了，下一次进程起来时它就得真的还在。
 *
 * 这一层没有 Room、没有事务，只有一份追加式 JSONL，所以"追加一行 + 重放"就是它的全部真相。
 * 两条最容易出事的时刻都在这里：压缩时用的是不是含本次追加的最新状态，以及写不进去时
 * 会不会照样回一句成功。前者丢数据，后者让模型以为已经记住了。
 */
class MemoryArchiveStoreTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val day = 86_400_000L

    @Test
    fun appendsSurviveANewStoreOverTheSameDirectory() {
        val first = store()
        first.remember("喜欢 Kotlin", at = 1_700_000_000_000L)
        first.remember("路由器型号 XR500", at = 1_700_008_640_000L)

        val entries = store().entries()

        assertEquals(2, entries.size)
        assertEquals("路由器型号 XR500", entries.last().text)
        assertTrue("日志必须真的落盘", journal().length() > 0)
    }

    @Test
    fun supersedeRetiresTheOldEntryInclusiveOfTheNewOne() {
        val archived = store()
        val stale = archived.remember("住在杭州", at = 1_700_000_000_000L)

        archived.remember("住在苏州", at = 1_700_000_000_000L + day, supersedes = listOf(stale.id))

        val live = store().entries()
        assertEquals(listOf("住在苏州"), live.map(MemoryArchiveEntry::text))
    }

    @Test
    fun anUnknownSupersedeIdWritesNothingAtAll() {
        val archived = store()
        archived.remember("先记一条", at = 1_700_000_000_000L)
        val bytesBefore = journal().length()

        val failure = assertThrows(MemoryArchiveException::class.java) {
            archived.remember("另一条", at = 1_700_000_000_000L, supersedes = listOf("m_不存在"))
        }

        assertEquals("MEMORY_SUPERSEDE_NOT_FOUND", failure.code)
        assertEquals("这条检查没过就不该动过文件", bytesBefore, journal().length())
        assertEquals(listOf("先记一条"), store().entries().map(MemoryArchiveEntry::text))
    }

    /** 同一条事实的大小写与空白差别的，不该变成档案里的两份。 */
    @Test
    fun theSameSentenceIsNotWrittenTwice() {
        val archived = store()
        val original = archived.remember("ETA 的包名是 io.github.mangi.eta.dev", at = 1_700_000_000_000L)

        val duplicate = assertThrows(MemoryArchiveDuplicate::class.java) {
            archived.remember("  ETA 的包名是  io.github.mangi.eta.dev  ", at = 1_700_000_000_000L + day)
        }

        assertEquals(original.id, duplicate.existing.id)
        assertEquals(1, store().entries().size)
    }

    @Test
    fun forgetRemovesExactlyTheNamedEntry() {
        val archived = store()
        val keep = archived.remember("保留这条", at = 1_700_000_000_000L)
        val drop = archived.remember("删掉这条", at = 1_700_000_000_000L + day)

        assertEquals(drop.id, archived.forget(drop.id).id)

        assertEquals(listOf(keep.id), store().entries().map(MemoryArchiveEntry::id))
        val missing = assertThrows(MemoryArchiveException::class.java) { archived.forget(drop.id) }
        assertEquals("MEMORY_ENTRY_NOT_FOUND", missing.code)
    }

    @Test
    fun blankAndOversizedBodiesAreRefusedBeforeTouchingTheJournal() {
        val archived = store()
        val bytesBefore = journal().length()

        assertEquals("MEMORY_ENTRY_EMPTY", assertThrows(MemoryArchiveException::class.java) {
            archived.remember("   \n  ", at = 1_700_000_000_000L).id
        }.code)
        assertEquals("MEMORY_ENTRY_TOO_LARGE", assertThrows(MemoryArchiveException::class.java) {
            archived.remember("字".repeat(MemoryArchiveStore.MAX_ENTRY_TEXT_CHARS + 1), at = 1_700_000_000_000L).id
        }.code)

        assertEquals(0L, bytesBefore)
        assertFalse(store().entries().any { it.text.isBlank() })
    }

    @Test
    fun tagsAreTrimmedDedupedAndKeptInTheGivenOrder() {
        val archived = store()

        val entry = archived.remember(
            "设备是 vivo 测试机",
            at = 1_700_000_000_000L,
            tags = listOf("  设备 ", "设备", "", "  ", "型号"),
        )

        assertEquals(listOf("设备", "型号"), entry.tags)
    }

    /**
     * 压缩丢行是这一层最贵的错：它回的是成功，模型以为记下了，下一次进程读到的却是旧档案。
     *
     * 判据只看活条目——刚追加的那一条必须也在压缩后的文件里。
     */
    @Test
    fun compactionKeepsTheEntryThatJustTriggeredIt() {
        seedJournalWithDeadLines(live = 2, deadLines = 6_000)
        val archived = store()
        val before = archived.entries().toSet()
        assertTrue("触发线以下压缩根本不会跑，这条用例就成了空跑", journal().length() > MemoryArchiveStore.COMPACT_TRIGGER_BYTES)

        val newest = archived.remember("压缩时刚写的那一条", at = 1_700_000_000_000L + 30 * day)

        assertTrue(
            "压缩把活条目写丢了：新条目 ${newest.id} 不在重放结果里（模型已被告知记下了）",
            store().entries().any { it.id == newest.id },
        )
        assertEquals(
            "压缩只许丢死行，活条目一条都不能少",
            before.map(MemoryArchiveEntry::id) + newest.id,
            store().entries().map(MemoryArchiveEntry::id),
        )
        assertTrue("压缩完日志该瘦回去", journal().length() < MemoryArchiveStore.COMPACT_TRIGGER_BYTES)
        assertFalse("临时文件不许留在档案目录里", File(archiveDir(), "entries.jsonl.tmp").exists())
    }

    /**
     * 顶到「在用的正文」上限时：新的一条如实拒掉，但"删掉一条"必须还是走得通的那条路。
     *
     * 上限若钉在日志文件多大上，删除会跟写入一起堵死——越删越写不进去、档案减不下来，
     * 模型收到的却是一句「已经忘掉了」。所以这里钉两头：拒的确实是正文上限（不是条数上限），
     * 而且删完立刻能记回来。
     */
    @Test
    fun aFullArchiveRefusesNewTextButNeverRefusesADelete() {
        seedLiveArchiveToTheByteCeiling()
        val archived = store()
        val live = archived.entries()
        val used = live.sumOf { it.text.toByteArray(Charsets.UTF_8).size + MemoryArchiveStore.ENTRY_LINE_OVERHEAD }
        val room = MemoryArchiveStore.MAX_LIVE_BYTES - used
        assertTrue(
            "没顶到上限就断言「满了会拒」，这条用例是空跑：还差 $room 字节",
            room < MemoryArchiveStore.MAX_ENTRY_TEXT_CHARS + MemoryArchiveStore.ENTRY_LINE_OVERHEAD,
        )

        val refused = assertThrows(MemoryArchiveException::class.java) {
            archived.remember("eta-full-x".repeat(MemoryArchiveStore.MAX_ENTRY_TEXT_CHARS / 10).take(MemoryArchiveStore.MAX_ENTRY_TEXT_CHARS), at = 1_700_000_000_000L)
        }

        assertEquals("MEMORY_ARCHIVE_FULL", refused.code)
        assertTrue("该是正文上限拦下的，不是条数上限：${refused.message}", refused.message?.contains("正文") == true)
        assertEquals("拒掉就不能改过档案", live.map(MemoryArchiveEntry::id), archived.entries().map(MemoryArchiveEntry::id))

        archived.forget(live.first().id)

        assertEquals("删除必须真的把档案改小——上限不许把用户锁在超限状态里", live.size - 1, store().entries().size)
        val writtenBack = archived.remember("腾出来的位置正好放下一条", at = 1_700_000_000_000L + day)
        assertTrue(
            "删过之后这一条必须落盘（模型会按「记下了」继续讲）",
            store().entries().any { it.id == writtenBack.id },
        )
    }

    /**
     * 写完不许再重放整份日志：那让"记一条、再召回"每轮多付一次全量读（2 万条、8 MiB 实测 219–253 ms）。
     *
     * 缓存只能在**真的写完**之后挂上去，所以两头都钉：同一个实例立刻读得到新条目，
     * 盘上的日志也确实多了这一行（换新实例重放，读到的还是同一条）。
     */
    @Test
    fun aFreshWriteIsVisibleAtOnceAndAlreadyOnDisk() {
        val archived = store()
        archived.remember("先记一条", at = 1_700_000_000_000L)

        val written = archived.remember("写完立刻要能召回", at = 1_700_000_000_000L + day)

        assertEquals(listOf("先记一条", "写完立刻要能召回"), archived.entries().map(MemoryArchiveEntry::text))
        assertTrue("缓存里这条必须也在日志里，否则「记下了」是假的", journal().readText(Charsets.UTF_8).contains(written.id))
        assertEquals(listOf("先记一条", "写完立刻要能召回"), store().entries().map(MemoryArchiveEntry::text))
    }

    /**
     * 不再"写完就清缓存"之后，唯一还能靠的判据是文件本身变没变。
     *
     * 这里模拟外部往日志尾部追加一行——我在真机上排查时就是直接改这个文件——长度一变，
     * 下一次读必须重放并把这一条认成活条目，否则缓存会把别人的写入吞掉。
     */
    @Test
    fun anExternalAppendIsPickedUpOnTheNextRead() {
        val archived = store()
        archived.remember("自己写的一条", at = 1_700_000_000_000L)
        assertEquals(1, archived.entries().size)

        journal().writeText(journal().readText(Charsets.UTF_8) + rememberLine("m_outside", "外部追加的一条") + "\n", Charsets.UTF_8)

        val live = archived.entries()
        assertEquals(2, live.size)
        assertTrue("外部追加的那条必须重放出来", live.any { it.id == "m_outside" && it.text == "外部追加的一条" })
    }

    /**
     * 断电或磁盘写满会在文件尾留下一行没有换行的半条记录。下一次追加必须先补齐换行：
     * 否则新记录会被拼到残行后面，两条一起变成读不懂的一行——模型收到"记下了"，档案里却一条都没有。
     */
    @Test
    fun aTornTrailingLineDoesNotSwallowTheNextRecord() {
        archiveDir().mkdirs()
        journal().writeText(
            "{\"op\":\"remember\",\"id\":\"m_torn\",\"kind\":\"fact\",\"text\":\"写到一半就断了",
            Charsets.UTF_8,
        )

        val saved = store().remember("残行之后记下的一条", at = 1_700_000_000_000L)

        val reread = store()
        assertTrue(
            "新记录被残行吞掉了：${journal().readText(Charsets.UTF_8)}",
            reread.entries().any { it.id == saved.id },
        )
        assertEquals(listOf("残行之后记下的一条"), reread.entries().map(MemoryArchiveEntry::text))
        assertEquals("残行要如实计数，不能当成不存在", 1, reread.stats().unreadableLines)
    }

    /** 读不懂的行不许静默消失：模型不能把"档案里没有"讲成"用户没说过"（同 #162 的空结果口径）。 */
    @Test
    fun unreadableJournalLinesAreCountedInsteadOfSilentlyDropped() {
        archiveDir().mkdirs()
        journal().writeText(
            rememberLine("m_good", "好的一条") + "\n" +
                "{\"op\":\"remember\",\"id\":\"m_bad\"\n" +
                JSONObject().put("op", "remember").put("id", "m_future")
                    .put("kind", "hologram").put("text", "读不懂的分类").toString() + "\n",
            Charsets.UTF_8,
        )

        val stats = store().stats()

        assertEquals(1, stats.activeEntries)
        assertEquals(listOf("好的一条"), store().entries().map(MemoryArchiveEntry::text))
        assertEquals("坏行与读不懂的分类都要计数", 2, stats.unreadableLines)
    }

    /**
     * 压缩失败发生在那一行已经 flush + fsync 之后：不许把"记下了"翻成一次写入失败。
     *
     * 报失败模型会重记一遍，迎头撞上 MEMORY_DUPLICATE——它还以为是没记上。用目录占住临时文件路径，
     * 让压缩必然失败，检查两件事：条目真的在，警告真的留下了。
     */
    @Test
    fun aFailedCompactionDoesNotTurnTheSavedRecordIntoAFailedWrite() {
        seedJournalWithDeadLines(live = 2, deadLines = 6_000)
        File(archiveDir(), "entries.jsonl.tmp").mkdirs()
        val archived = store()
        val before = archived.entries().map(MemoryArchiveEntry::id)
        assertTrue("触发线以下压缩根本不会跑，这条用例就成了空跑", journal().length() > MemoryArchiveStore.COMPACT_TRIGGER_BYTES)

        val saved = runCatching { archived.remember("压缩失败也要算记下了", at = 1_700_000_000_000L + 30 * day) }

        assertTrue(
            "压缩失败发生在写入成功之后，不许把这一条报成写入失败：" + saved.exceptionOrNull()?.message,
            saved.isSuccess,
        )
        assertEquals(
            "压缩失败不许把追加变成失败",
            before + requireNotNull(saved.getOrNull()).id,
            store().entries().map(MemoryArchiveEntry::id),
        )
        val warning = archived.consumeCompactWarning()
        assertTrue("压缩失败必须留下警告：$warning", warning?.contains("压缩") == true)
    }

    /**
     * 被取代的条目这一轮就出局，容量要按"记完之后的档案"算。
     *
     * 拿追加之前的体积去拦，档案越接近上限，"改写一条已有事实"越先被拒——用户只剩删了重记一条路，
     * 而删和重记之间只要重记失败，旧事实就没了。
     */
    @Test
    fun rewritingAnEntryNearTheByteCeilingIsNotLockedOutByItsRetiredText() {
        seedLiveArchiveToTheByteCeiling()
        val archived = store()
        val victim = archived.entries().last().id
        val replacement = "rewritten-body-".repeat(MemoryArchiveStore.MAX_ENTRY_TEXT_CHARS / 15)
            .take(MemoryArchiveStore.MAX_ENTRY_TEXT_CHARS)

        val saved = runCatching {
            archived.remember(replacement, at = 1_700_000_000_000L + day, supersedes = listOf(victim))
        }

        assertTrue("改写一条已占据上限的条目不该被拒：" + saved.exceptionOrNull()?.message, saved.isSuccess)
        val live = store().entries()
        assertTrue("新正文要在档案里", live.any { it.id == saved.getOrNull()?.id })
        assertFalse("被取代的那条要出局", live.any { it.id == victim })
    }

    /** 条数上限同理：档案顶到 20 000 条时，supersede 一条再记一条不该被拦。 */
    @Test
    fun rewritingAtTheEntryCountCeilingCountsTheRetiredEntryOut() {
        seedLiveArchiveToTheEntryCeiling()
        val archived = store()
        val victim = archived.entries().last().id
        assertEquals(MemoryArchiveStore.MAX_ACTIVE_ENTRIES, archived.entries().size)

        val saved = runCatching {
            archived.remember("顶格时改写的那一条", at = 1_700_000_000_000L + day, supersedes = listOf(victim))
        }

        assertTrue("条数顶格时改写一条不该被拒：" + saved.exceptionOrNull()?.message, saved.isSuccess)
        val live = store().entries()
        assertEquals(MemoryArchiveStore.MAX_ACTIVE_ENTRIES, live.size)
        assertTrue("新正文要在档案里", live.any { it.id == saved.getOrNull()?.id })
        assertFalse("被取代的那条要出局", live.any { it.id == victim })
    }

    /**
     * 压缩失败之后，那条说明属于"下一次写入"，不属于中间的任何一次检索。
     *
     * `peekCompactWarning` 只看不取：`memory_recall` 与 `memory_forget` 走同一个回执构造函数，
     * 让它消费掉警告，回执就会出现"本条已写入磁盘"这种本次根本没写过的话，而该收到警告的那次写入收不到。
     */
    @Test
    fun peekingTheCompactionWarningLeavesItForTheNextWrite() {
        seedJournalWithDeadLines(live = 2, deadLines = 6_000)
        File(archiveDir(), "entries.jsonl.tmp").mkdirs()
        val archived = store()
        archived.remember("攒下警告的那一条", at = 1_700_000_000_000L)

        val first = archived.peekCompactWarning()
        assertTrue("压缩失败必须留下警告：$first", first?.contains("压缩") == true)
        assertEquals("看一眼不许把警告取走", first, archived.peekCompactWarning())

        assertEquals(first, archived.consumeCompactWarning())
        assertEquals("取走之后同一份警告不该再出现", null, archived.peekCompactWarning())
    }

    /**
     * 压缩 once 失败留下的说明，必须在下一次压缩成功时清掉。
     *
     * 不清的话，这条早就回收完的说明会一直挂在档案层的第一条回执上：模型每次都看到"压缩未完成"，
     * 却没有任何办法让它变成"已完成"。
     */
    @Test
    fun aSuccessfulCompactionClearsTheWarningFromTheFailedOne() {
        seedJournalWithDeadLines(live = 2, deadLines = 6_000)
        val blocked = File(archiveDir(), "entries.jsonl.tmp")
        blocked.mkdirs()
        val archived = store()
        archived.remember("压缩被挡住的那一条", at = 1_700_000_000_000L)
        assertTrue("前置条件：这一轮压缩必须失败", archived.peekCompactWarning() != null)

        // 压缩失败的回滚里那一步临时文件清理会把这个挡路的空目录一并删掉，所以这里只能要求"不再挡路"。
        assertTrue("前置条件：挡住压缩的目录要撤掉", !blocked.exists() || blocked.delete())
        assertFalse("前置条件：挡路的东西确实不在了", blocked.exists())
        val bytesBeforeCompaction = journal().length()
        archived.remember("压缩补做得成的那一条", at = 1_700_000_000_000L + day)

        assertEquals(
            "压缩补做成功后不该再留说明：" + archived.peekCompactWarning(),
            null,
            archived.peekCompactWarning(),
        )
        assertTrue(
            "压缩要把已失效的旧行回收掉：$bytesBeforeCompaction → ${journal().length()}",
            journal().length() < bytesBeforeCompaction,
        )
    }

    /** 改名换不上时旧日志只能被搬到一边，不能先删：删掉之后再换不上，档案就真的不在盘上了。 */
    @Test
    fun aCompactionThatReplacesTheJournalKeepsEveryLiveEntryAndLeavesNoResidue() {
        seedJournalWithDeadLines(live = 3, deadLines = 6_000)
        val archived = store()
        val ids = archived.entries().map(MemoryArchiveEntry::id)
        val bytesBefore = journal().length()

        archived.remember("触发压缩的那一条", at = 1_700_000_000_000L + day)

        val reread = store()
        assertEquals(ids + reread.entries().last().id, reread.entries().map(MemoryArchiveEntry::id))
        assertTrue("旧行要真的被回收：$bytesBefore → ${journal().length()}", journal().length() < bytesBefore)
        assertFalse("换完不许留下备份", File(archiveDir(), "entries.jsonl.old").exists())
        assertFalse("换完不许留下临时文件", File(archiveDir(), "entries.jsonl.tmp").exists())
        assertTrue(
            "压缩成功不该留下说明：" + archived.peekCompactWarning(),
            archived.peekCompactWarning() == null,
        )
    }

    private fun store(): MemoryArchiveStore = MemoryArchiveStore(temporaryFolder.root)

    private fun MemoryArchiveStore.remember(
        text: String,
        at: Long,
        kind: MemoryArchiveKind = MemoryArchiveKind.Fact,
        tags: List<String> = emptyList(),
        supersedes: List<String> = emptyList(),
    ): MemoryArchiveEntry = remember(kind, text, tags, supersedes, null, at)

    private fun archiveDir(): File = File(temporaryFolder.root, "memory/archive")

    private fun journal(): File = File(archiveDir(), "entries.jsonl")

    /** 造一份"活条目很少、死行很多"的档案：先写 live 条 remember，再用无主的 forget 把文件撑大。 */
    private fun seedJournalWithDeadLines(live: Int, deadLines: Int) {
        archiveDir().mkdirs()
        val text = StringBuilder()
        repeat(live) { index -> text.append(rememberLine("m_seed$index", "种子条目 $index")).append('\n') }
        val dead = deadLine()
        repeat(deadLines) { text.append(dead).append('\n') }
        journal().writeText(text.toString(), Charsets.UTF_8)
    }

    /**
     * 把档案填到在用的正文顶格：每条都取单条上限，最后留下的空隙放不下下一条。
     *
     * 正文用 ASCII——上限按 UTF-8 字节数，一个汉字顶三个字节，凑数会把条数压到看不出来的程度。
     */
    private fun seedLiveArchiveToTheByteCeiling() {
        archiveDir().mkdirs()
        val perEntry = MemoryArchiveStore.MAX_ENTRY_TEXT_CHARS + MemoryArchiveStore.ENTRY_LINE_OVERHEAD
        val count = MemoryArchiveStore.MAX_LIVE_BYTES / perEntry
        val body = "seed-body-".repeat(MemoryArchiveStore.MAX_ENTRY_TEXT_CHARS / 10)
        val text = StringBuilder((count * perEntry).toInt())
        repeat(count.toInt()) { index -> text.append(rememberLine("m_full$index", body)).append('\n') }
        journal().writeText(text.toString(), Charsets.UTF_8)
    }

    private fun seedLiveArchiveToTheEntryCeiling() {
        archiveDir().mkdirs()
        val text = StringBuilder(MemoryArchiveStore.MAX_ACTIVE_ENTRIES * 120)
        repeat(MemoryArchiveStore.MAX_ACTIVE_ENTRIES) { index ->
            text.append(rememberLine("m_count$index", "第 $index 条档案")).append('\n')
        }
        journal().writeText(text.toString(), Charsets.UTF_8)
    }

    private fun rememberLine(id: String, body: String): String = JSONObject()
        .put("op", "remember")
        .put("id", id)
        .put("kind", "fact")
        .put("text", body)
        .put("tags", JSONArray())
        .put("at", 1_700_000_000_000L)
        .put("supersedes", JSONArray())
        .toString()

    private fun deadLine(): String = JSONObject()
        .put("op", "forget")
        .put("id", "m_dead" + "x".repeat(96))
        .toString()
}
