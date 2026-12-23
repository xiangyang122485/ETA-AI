package io.github.mangi.eta.agent.memory

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 召回排名只有两条承诺，两条都得钉住。
 *
 * 一是切法：连续汉字同时产出单字与相邻二字组。只切单字的话，"路由器"变成"路/由/器"，
 * 任何一条提到"器"的档案都能蹭分；只切整词又要分词器词典。二字组是中间唯一不要词典的位置，
 * 所以它产出什么必须写死在断言里，改切法的人会立刻看到是哪条排名变了。
 * 二是全序：分数相同要有定死的次级键。否则同一次查询在两个调用里给出不同页，模型翻页时
 * 看到重复条目或漏掉一条——那和"分页游标被吞"是同一族错误，只是这里丢的是记忆。
 * 时间加权的口子也钉一下：它只许在两边本来就打平时靠前，不许把明显更对的旧档案压到刚记下的那条后面。
 */
class MemoryRecallIndexTest {
    private val day = 86_400_000L
    private val base = 1_700_000_000_000L

    @Test
    fun cjkRunsYieldUnigramsPlusAdjacentBigramsAndLatinRunsStayWholeWords() {
        assertEquals(listOf("路", "由", "器", "路由", "由器"), MemoryTextTokenizer.tokens("路由器"))
        assertEquals(listOf("xr500", "路", "由", "器", "路由", "由器"), MemoryTextTokenizer.tokens("XR500 路由器"))
        // 标点断句：跨标的两个字不许拼成一个词，否则"你好，世界"会造出一个谁都没说过的"好世"。
        assertEquals(listOf("你", "好", "你好", "世", "界", "世界"), MemoryTextTokenizer.tokens("你好，世界"))
        assertFalse("好世" in MemoryTextTokenizer.tokens("你好，世界"))
        assertEquals(listOf("io", "github", "mangi", "eta", "dev"), MemoryTextTokenizer.tokens("io.github.mangi.eta.dev"))
    }

    /** 数字与字母连成一整串才算一个词：把 "XR500" 切成 "500" 会让型号查询命中一堆不相干的行。 */
    @Test
    fun aPartialLatinWordDoesNotMatch() {
        val index = MemoryRecallIndex(listOf(entry("m_a", "网关型号换成 XR500", base)))

        assertEquals(listOf("m_a"), index.recall("XR500", base, 5, 0).map { it.entry.id })
        assertEquals(0, index.recall("500", base, 5, 0).size)
    }

    @Test
    fun tagsCountTowardAMatchJustLikeTheBodyDoes() {
        val tagged = entry("m_a", "型号已经核对过了", base, tags = listOf("路由器"))
        val unrelated = entry("m_b", "网关那台设备的固件升到最新", base + day)

        val hits = MemoryRecallIndex(listOf(unrelated, tagged)).recall("路由器", base + 2 * day, 5, 0)

        assertEquals(listOf("m_a"), hits.map { it.entry.id })
    }

    /**
     * 新记的一条不许把明显更对的旧档案压下去。
     *
     * 老条目命中查询的每一个词，新条目只命中一个单字——两边差着好几个词频项，而时间加权的天花板只有 1.3 倍。
     * 如果哪天有人把权重调大到能翻这个盘，这条用例就是那个警报。
     */
    @Test
    fun recencyOnlyBreaksTiesAndCannotBuryAClearerMatch() {
        val older = entry("m_old", "女儿的学校要求每学期交一份体检单", base - 1000 * day)
        val newer = entry("m_new", "今天开始学一门新外语", base)

        val hits = MemoryRecallIndex(listOf(newer, older)).recall("女儿学校", base, 5, 0)

        assertEquals("m_old", hits.first().entry.id)
        assertTrue("排名要能拉开差距：${hits.map { it.score }}", hits.first().score > hits.last().score * 2)
    }

    /** 「你记得我什么」走的是空查询这条路：不过筛选排名，整份按时间倒序给出。 */
    @Test
    fun aBlankQueryListsTheWholeArchiveNewestFirstWithoutFakingScores() {
        val entries = listOf(entry("m_a", "第一条", base), entry("m_b", "第二条", base + 2 * day), entry("m_c", "第三条", base + day))

        val hits = MemoryRecallIndex(entries).recall("   ", base + 3 * day, 5, 0)

        assertEquals(listOf("m_b", "m_c", "m_a"), hits.map { it.entry.id })
        assertEquals(listOf(0.0, 0.0, 0.0), hits.map(MemoryRecallIndex.Hit::score))
    }

    @Test
    fun tiesFallBackToNewerThenIdSoTheOrderIsFixed() {
        val sameTime = listOf("m_e", "m_d", "m_c").map { entry(it, "同一句话", base) } + listOf("m_b", "m_a").map { entry(it, "同一句话", base) }
        val ordered = MemoryRecallIndex(sameTime).recall("同一句话", base, 10, 0)

        assertEquals(listOf("m_a", "m_b", "m_c", "m_d", "m_e"), ordered.map { it.entry.id })

        // 时间这个次级键排在 id 前面：id 是随机串，只有写入时间讲得出"新的更近"这个意思。
        val tieWithDifferentTime = MemoryRecallIndex(
            listOf(entry("m_early", "同一句话", base), entry("m_late", "同一句话", base + day)),
        ).recall("同一句话", base + day, 10, 0)
        assertEquals(listOf("m_late", "m_early"), tieWithDifferentTime.map { it.entry.id })
    }

    /** 全序带来的实际承诺：连续翻页既不见重复，也不丢条目。 */
    @Test
    fun consecutivePagesNeitherRepeatNorDropAnEntry() {
        val entries = (1..5).map { entry("m_$it", "设备第 $it 次核对通过", base + it * day) }
        val index = MemoryRecallIndex(entries)

        val pages = listOf(0, 2, 4).map { offset -> index.recall("设备核对通过", base + 6 * day, 2, offset).map { it.entry.id } }

        assertEquals(listOf(listOf("m_5", "m_4"), listOf("m_3", "m_2"), listOf("m_1")), pages)
        assertEquals(5, pages.flatten().distinct().size)
    }

    /** 按时间列全部走的是不建索引的那条口子：它跟 recall 的平手规则必须给出同一个顺序。 */
    @Test
    fun newestPagesOffTheSameTotalOrderAsRecallDoes() {
        val entries = (1..4).map { entry("m_$it", "记录 $it", base + it * day) }

        assertEquals(listOf("m_3", "m_2"), MemoryRecallIndex.newest(entries, 2, 1).map { it.entry.id })
        assertEquals(emptyList<String>(), MemoryRecallIndex.newest(entries, 2, 4).map { it.entry.id })
        assertEquals(
            MemoryRecallIndex(entries).recall("   ", base + 4 * day, 4, 0).map { it.entry.id },
            MemoryRecallIndex.newest(entries, 4, 0).map { it.entry.id },
        )
    }

    private fun entry(
        id: String,
        text: String,
        at: Long,
        kind: MemoryArchiveKind = MemoryArchiveKind.Fact,
        tags: List<String> = emptyList(),
    ): MemoryArchiveEntry = MemoryArchiveEntry(id, kind, text, tags, at, null)
}
