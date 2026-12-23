package io.github.mangi.eta.agent.knowledge

import java.io.ByteArrayInputStream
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
 * 知识库落盘的最基本要求：收录说存下了，下一次进程起来时它就得真的还在。
 *
 * 与档案层同一套追加式 JSONL 纪律，但配额钉在**在用副本**上、删除不看上限。最贵的几处错都在这里钉死：
 * Agent 收录不许靠参数直接生效、同一份内容不重复占空间、满了以后"删一份"必须还是走得通的路、
 * 压缩用的是不是含本次追加的最新状态、以及写不进去时会不会照样回一句成功。
 */
class KnowledgeStoreTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val at = 1_700_000_000_000L

    @Test
    fun aUserImportSurvivesANewStoreOverTheSameDirectory() {
        val first = store()
        val copy = first.copyOf("notes.txt", "路由器型号 XR500".toByteArray())
        val saved = first.addText("网络笔记", KnowledgeOrigin.User, KnowledgeStatus.Active, copy, body = "路由器型号 XR500")

        val reread = store()
        assertEquals(listOf(saved.id), reread.documents().map { it.id })
        assertEquals(KnowledgeStatus.Active, reread.documents().single().status)
        assertEquals("路由器型号 XR500", reread.chunksOf(saved.id).single().text)
        assertTrue("台账必须真的落盘", journal().length() > 0)
    }

    @Test
    fun agentIngestCannotBeActiveByParameter() {
        val archived = store()
        val copy = archived.copyOf("agent.txt", "agent-body".toByteArray())

        val failure = assertThrows(KnowledgeException::class.java) {
            archived.addText("Agent 收录", KnowledgeOrigin.Agent, KnowledgeStatus.Active, copy)
        }

        assertEquals("KNOWLEDGE_INVALID", failure.code)
        assertTrue(store().documents().isEmpty())
    }

    @Test
    fun agentIngestLandsAsPending() {
        val archived = store()
        val copy = archived.copyOf("agent.txt", "agent-body".toByteArray())

        val saved = archived.addText("Agent 收录", KnowledgeOrigin.Agent, KnowledgeStatus.Pending, copy)

        assertTrue(saved.pending)
        assertEquals(KnowledgeStatus.Pending, store().documents().single().status)
    }

    @Test
    fun theSameContentIsNotStoredTwice() {
        val archived = store()
        val copy = archived.copyOf("a.txt", "重复内容".toByteArray())
        val original = archived.addText("第一份", KnowledgeOrigin.User, KnowledgeStatus.Active, copy)

        val duplicate = assertThrows(KnowledgeDuplicate::class.java) {
            archived.copyOf("b.txt", "重复内容".toByteArray())
        }

        assertEquals(original.id, duplicate.existing.id)
        assertEquals(1, store().documents().size)
    }

    @Test
    fun anEmptyFileIsRefused() {
        val failure = assertThrows(KnowledgeException::class.java) {
            store().copyOf("empty.txt", ByteArray(0))
        }
        assertEquals("KNOWLEDGE_FILE_EMPTY", failure.code)
    }

    @Test
    fun aSingleFileOverTheCeilingIsRefused() {
        val failure = assertThrows(KnowledgeException::class.java) {
            store(maxFile = 10L).copyOf("big.txt", "x".repeat(20).toByteArray())
        }
        assertEquals("KNOWLEDGE_FILE_TOO_LARGE", failure.code)
    }

    @Test
    fun noParsedTextIsRefused() {
        val archived = store()
        val copy = archived.copyOf("scan.pdf", "binary".toByteArray())

        val failure = assertThrows(KnowledgeException::class.java) {
            archived.addDocument(
                title = "扫描版", origin = KnowledgeOrigin.User, status = KnowledgeStatus.Active,
                format = KnowledgeFormat.Pdf, sourceLocator = "s", copy = copy, mime = "application/pdf",
                chunks = emptyList(), notes = emptyList(), nowMillis = at,
            )
        }
        assertEquals("KNOWLEDGE_NO_TEXT", failure.code)
    }

    /**
     * 顶到在用副本上限时：新的一份如实拒掉，但"删掉一份"必须还是走得通的那条路。
     * 上限若把删除一起堵死，用户就被锁在超限状态里越删越写不进去。
     */
    @Test
    fun aFullLibraryRefusesNewCopiesButNeverRefusesADelete() {
        val archived = store(maxTotal = 100L)
        val copyA = archived.copyOf("a.txt", "a".repeat(60).toByteArray())
        val docA = archived.addText("占位", KnowledgeOrigin.User, KnowledgeStatus.Active, copyA)

        val refused = assertThrows(KnowledgeException::class.java) {
            archived.copyOf("b.txt", "b".repeat(60).toByteArray())
        }
        assertEquals("KNOWLEDGE_STORAGE_FULL", refused.code)

        archived.delete(docA.id)
        val copyB = archived.copyOf("b.txt", "b".repeat(60).toByteArray())
        val docB = archived.addText("腾出来的位置", KnowledgeOrigin.User, KnowledgeStatus.Active, copyB)

        assertEquals(listOf(docB.id), store().documents().map { it.id })
    }

    @Test
    fun confirmPendingActivatesAndASecondConfirmFails() {
        val archived = store()
        val copy = archived.copyOf("agent.txt", "待确认正文".toByteArray())
        val saved = archived.addText("待确认", KnowledgeOrigin.Agent, KnowledgeStatus.Pending, copy, body = "待确认正文")
        assertTrue("确认前不参与召回", store().activeChunks().isEmpty())

        val confirmed = archived.confirmPending(saved.id, at)

        assertEquals(KnowledgeStatus.Active, confirmed.status)
        assertEquals("待确认正文", store().activeChunks().single().text)
        val again = assertThrows(KnowledgeException::class.java) { archived.confirmPending(saved.id, at) }
        assertEquals("KNOWLEDGE_NOT_PENDING", again.code)
    }

    @Test
    fun pendingDocumentsAreExcludedFromActiveChunks() {
        val archived = store()
        archived.addText("用户", KnowledgeOrigin.User, KnowledgeStatus.Active, archived.copyOf("u.txt", "u".toByteArray()), body = "用户正文")
        archived.addText("待确认", KnowledgeOrigin.Agent, KnowledgeStatus.Pending, archived.copyOf("p.txt", "p".toByteArray()), body = "待确认正文")

        assertEquals(listOf("用户正文"), store().activeChunks().map { it.text })
    }

    @Test
    fun deleteRemovesExactlyTheNamedDocumentAndItsFiles() {
        val archived = store()
        val copyA = archived.copyOf("a.txt", "aaa".toByteArray())
        val docA = archived.addText("删掉", KnowledgeOrigin.User, KnowledgeStatus.Active, copyA)
        val copyB = archived.copyOf("b.txt", "bbb".toByteArray())
        val docB = archived.addText("保留", KnowledgeOrigin.User, KnowledgeStatus.Active, copyB)

        assertEquals(docA.id, archived.delete(docA.id).id)

        assertEquals(listOf(docB.id), store().documents().map { it.id })
        assertFalse("块文件要回收", File(chunkDir(), "${docA.id}.jsonl").exists())
        assertFalse("没人引用的副本要回收", File(copyA.storedPath).exists())
        assertTrue("保留那份的副本不许动", File(copyB.storedPath).exists())
        val missing = assertThrows(KnowledgeException::class.java) { archived.delete(docA.id) }
        assertEquals("KNOWLEDGE_NOT_FOUND", missing.code)
    }

    @Test
    fun aTornTrailingLineDoesNotSwallowTheNextRecord() {
        knowledgeDir().mkdirs()
        journal().writeText("{\"op\":\"add\",\"id\":\"k_torn\",\"title\":\"写到一半就断了", Charsets.UTF_8)

        val copy = store().copyOf("after.txt", "残行之后".toByteArray())
        val saved = store().addText("残行之后的一份", KnowledgeOrigin.User, KnowledgeStatus.Active, copy)

        val reread = store()
        assertEquals(listOf(saved.id), reread.documents().map { it.id })
        assertEquals("残行要如实计数，不能当成不存在", 1, reread.stats().unreadableLines)
    }

    @Test
    fun unreadableJournalLinesAreCountedInsteadOfSilentlyDropped() {
        knowledgeDir().mkdirs()
        journal().writeText(
            addRecordLine("k_good", "好的一份") + "\n" +
                "{\"op\":\"add\",\"id\":\"k_bad\"\n" +
                JSONObject().put("op", "hologram").put("id", "k_future").toString() + "\n",
            Charsets.UTF_8,
        )

        val stats = store().stats()

        assertEquals(listOf("k_good"), store().documents().map { it.id })
        assertEquals("坏行与读不懂的操作都要计数", 2, stats.unreadableLines)
    }

    @Test
    fun compactionKeepsTheDocumentThatJustTriggeredIt() {
        seedJournalWithDeadLines(6_000)
        val archived = store()
        assertTrue("触发线以下压缩根本不会跑，这条用例就成了空跑", journal().length() > KnowledgeStore.COMPACT_TRIGGER_BYTES)

        val copy = archived.copyOf("new.txt", "压缩时刚收的那一份".toByteArray())
        val saved = archived.addText("压缩时刚收的", KnowledgeOrigin.User, KnowledgeStatus.Active, copy)

        assertTrue(
            "压缩把活资料写丢了：${saved.id} 不在重放结果里（模型已被告知收录了）",
            store().documents().any { it.id == saved.id },
        )
        assertTrue("压缩完台账该瘦回去", journal().length() < KnowledgeStore.COMPACT_TRIGGER_BYTES)
        assertFalse("临时文件不许留在知识库目录里", File(knowledgeDir(), "documents.jsonl.tmp").exists())
    }

    @Test
    fun aFailedCompactionDoesNotTurnTheSavedRecordIntoAFailedWrite() {
        seedJournalWithDeadLines(6_000)
        File(knowledgeDir(), "documents.jsonl.tmp").mkdirs()
        val archived = store()
        assertTrue("触发线以下压缩根本不会跑", journal().length() > KnowledgeStore.COMPACT_TRIGGER_BYTES)

        val copy = archived.copyOf("new.txt", "压缩失败也要算收录了".toByteArray())
        val saved = runCatching { archived.addText("压缩失败也收录", KnowledgeOrigin.User, KnowledgeStatus.Active, copy) }

        assertTrue("压缩失败发生在写入成功之后，不许报成写入失败：" + saved.exceptionOrNull()?.message, saved.isSuccess)
        assertTrue(store().documents().any { it.id == saved.getOrNull()?.id })
        val warning = archived.consumeCompactWarning()
        assertTrue("压缩失败必须留下警告：$warning", warning?.contains("压缩") == true)
    }

    @Test
    fun anExternalAppendIsPickedUpOnTheNextRead() {
        val archived = store()
        val copy = archived.copyOf("mine.txt", "自己收的".toByteArray())
        archived.addText("自己收的", KnowledgeOrigin.User, KnowledgeStatus.Active, copy)
        assertEquals(1, archived.documents().size)

        journal().appendText(addRecordLine("k_outside", "外部追加的一份") + "\n", Charsets.UTF_8)

        val live = archived.documents()
        assertEquals(2, live.size)
        assertTrue("外部追加的那份必须重放出来", live.any { it.id == "k_outside" })
    }

    @Test
    fun cleanupOrphanedFilesRemovesUnreferencedCopiesAndChunks() {
        val archived = store()
        val referenced = archived.copyOf("keep.txt", "keep".toByteArray())
        archived.addText("保留", KnowledgeOrigin.User, KnowledgeStatus.Active, referenced)
        val orphan = archived.copyOf("orphan.txt", "orphan".toByteArray())
        chunkDir().mkdirs()
        File(chunkDir(), "k_orphan.jsonl").writeText("{\"i\":0,\"loc\":\"段1\",\"text\":\"无主块\"}\n", Charsets.UTF_8)

        val removed = archived.cleanupOrphanedFiles()

        assertTrue("无主副本与无主块文件都要回收", removed >= 2)
        assertTrue("有人引用的副本不许动", File(referenced.storedPath).exists())
        assertFalse("无主副本要回收", File(orphan.storedPath).exists())
        assertFalse("无主块文件要回收", File(chunkDir(), "k_orphan.jsonl").exists())
    }

    private fun store(
        maxFile: Long = KnowledgeStore.MAX_FILE_BYTES,
        maxTotal: Long = KnowledgeStore.MAX_TOTAL_BYTES,
    ): KnowledgeStore = KnowledgeStore(temporaryFolder.root, maxFile, maxTotal)

    private fun KnowledgeStore.copyOf(name: String, bytes: ByteArray, mime: String? = "text/plain"): KnowledgeStore.StoredCopy =
        importCopy(name, mime) { ByteArrayInputStream(bytes) }

    private fun KnowledgeStore.addText(
        title: String,
        origin: KnowledgeOrigin,
        status: KnowledgeStatus,
        copy: KnowledgeStore.StoredCopy,
        body: String = "正文",
    ): KnowledgeDocument = addDocument(
        title = title, origin = origin, status = status, format = KnowledgeFormat.Text,
        sourceLocator = "source", copy = copy, mime = "text/plain",
        chunks = listOf(KnowledgeChunk(docId = "", ordinal = 0, locator = "段1", text = body)),
        notes = emptyList(), nowMillis = at,
    )

    private fun knowledgeDir(): File = File(temporaryFolder.root, "knowledge")
    private fun journal(): File = File(knowledgeDir(), "documents.jsonl")
    private fun chunkDir(): File = File(knowledgeDir(), "chunks")

    private fun seedJournalWithDeadLines(deadLines: Int) {
        knowledgeDir().mkdirs()
        val dead = JSONObject().put("op", "delete").put("id", "k_dead" + "x".repeat(96)).toString()
        val text = StringBuilder(deadLines * 120)
        repeat(deadLines) { text.append(dead).append('\n') }
        journal().writeText(text.toString(), Charsets.UTF_8)
    }

    private fun addRecordLine(id: String, title: String): String = JSONObject()
        .put("op", "add")
        .put("id", id)
        .put("title", title)
        .put("origin", "user")
        .put("status", "active")
        .put("format", "text")
        .put("source", "source")
        .put("stored", "/nonexistent/$id")
        .put("mime", JSONObject.NULL)
        .put("size", 1)
        .put("sha256", "sha-$id")
        .put("chunks", 1)
        .put("chars", 2)
        .put("at", at)
        .put("notes", JSONArray())
        .toString()
}