package io.github.mangi.eta.agent.memory

import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 换算法不许换结果：拿一份照 token 列表直写的参照 BM25 与生产实现对拍。
 *
 * 参照实现就是定义本身（先分词、再逐词数出现次数），生产实现是"扫一遍数 token、按查询词直接找位置"
 * 那一种。只在可观察的口径上比——同一个查询给出同一串 (id, 分数)——所以以后重写打分不必改断言。
 * 二字组的重叠计数、拉丁词的整体边界、大小写、汉字与字母贴在一起、纯标点查询，都是只对一半就会
 * 悄悄改掉名次的形状，随机语料和手写样例各覆盖一遍。
 */
class MemoryRecallIndexEquivalenceTest {

    @Test
    fun handBuiltPitfallsScoreIdenticallyToTheTokenListReference() {
        val entries = listOf(
            entry("m_01", "用户的路由器型号是 XR500", 1_700_000_000_000L, tags = listOf("设备", "网络")),
            entry("m_02", "密密密密麻麻的备注里提到路由器", 1_700_000_001_000L),
            entry("m_03", "包名 io.github.mangi.eta.dev 与 etas 这个词", 1_700_000_002_000L, tags = listOf("Eta DEV")),
            entry("m_04", "路由器router 与 500 号", 1_700_000_003_000L, tags = listOf("带 空格的 标签", "")),
            entry("m_05", "   ", 1_700_000_004_000L),
            entry("m_06", "女儿在学校，学校在市北", 1_700_000_005_000L, tags = listOf("家人")),
            entry("m_07", "！ ？ 。 ；", 1_700_000_006_000L),
            entry("m_08", "XR500XR500 连着 密密集", 1_700_000_007_000L),
        )
        listOf(
            "路由器",
            "XR500",
            "500",
            "eta",
            "etas",
            "dev",
            "密密",
            "密密麻麻",
            "女儿学校",
            "学校",
            "router",
            "带 空格 的 标签",
            "！",
            "   ",
            "",
            "不存在的一串字",
            "路由器的型号与女儿的学校 XR500 etas",
        ).forEach { query ->
            repeat(3) { pageIndex ->
                assertSameRanking(entries, query, NOW, limit = 5, offset = pageIndex)
            }
        }
    }

    @Test
    fun randomCorporaScoreIdenticallyToTheTokenListReference() {
        val alphabet = listOf(
            "路由器", "型号", "女儿", "学校", "密", "集合", "备注", "XR500", "eta", "dev", "500",
            "io.github.mangi.eta.dev", "etas", "router", "测试机", "设备", "网络", "带 空格 的 标签",
            "！", " ", "，", "0", "a1b2", "İ", "ǅ", "ﬀ", "城市", "市北",
        )
        val queries = listOf(
            "路由器 型号", "密密集", "500", "eta", "etas", "女儿的学校", "！", "备注 XR500 router",
            "设备 网络 城市", "a1b2", "İ", "ǅ", "ﬀ", "带 空格 的 标签", "",
        )
        repeat(60) { round ->
            val random = java.util.Random(1_000L + round)
            val size = 1 + random.nextInt(9)
            val entries = (0 until size).map { index ->
                val text = buildString {
                    repeat(1 + random.nextInt(6)) { append(alphabet[random.nextInt(alphabet.size)]) }
                }
                val tags = buildList {
                    repeat(random.nextInt(3)) { add(alphabet[random.nextInt(alphabet.size)]) }
                }
                entry(
                    "r%02d_%02d".format(round, index),
                    text,
                    1_700_000_000_000L + index * 86_400_000L - round * 3_600_000L,
                    tags = tags,
                )
            }
            queries.forEach { query ->
                assertSameRanking(entries, query, NOW, limit = 4, offset = 0)
                assertSameRanking(entries, query, NOW + 400L * 86_400_000L, limit = 4, offset = 0)
            }
        }
    }

    private fun assertSameRanking(
        entries: List<MemoryArchiveEntry>,
        query: String,
        nowMillis: Long,
        limit: Int,
        offset: Int,
    ) {
        val actual = MemoryRecallIndex(entries).recall(query, nowMillis, limit, offset)
        val expected = reference(entries, query, nowMillis, limit, offset)
        assertEquals(
            "query=«$query» now=$nowMillis offset=$offset：名次（谁被挑出来、按什么顺序）必须与参照实现一致",
            expected.map { it.first },
            actual.map { it.entry.id },
        )
        expected.forEach { (id, expectedScore) ->
            val hit = actual.first { it.entry.id == id }
            assertEquals("query=«$query» 条目 $id 的分数", expectedScore, hit.score, 1e-12)
        }
    }

    /** 定义那一种写法：分词、按 token 列表数出现次数。生产实现与它无关，才能当参照。 */
    private fun reference(
        entries: List<MemoryArchiveEntry>,
        query: String,
        nowMillis: Long,
        limit: Int,
        offset: Int,
    ): List<Pair<String, Double>> {
        val documents = entries.map { MemoryTextTokenizer.tokens(it.text + " " + it.tags.joinToString(" ")) }
        val lengths = documents.map(List<String>::size)
        val averageLength = if (lengths.isEmpty()) 0.0 else lengths.average()
        val frequencies = buildMap<String, Int> {
            documents.forEach { tokens ->
                tokens.distinct().forEach { token -> merge(token, 1) { left, right -> left + right } }
            }
        }
        val queryTokens = MemoryTextTokenizer.tokens(query).distinct()
        val hits = if (query.isBlank()) {
            entries.map { it.id to 0.0 }
        } else {
            documents.mapIndexedNotNull { index, tokens ->
                var score = 0.0
                queryTokens.forEach { token ->
                    val termFrequency = tokens.count { it == token }
                    if (termFrequency == 0) return@forEach
                    val documentFrequency = frequencies[token] ?: 0
                    val idf = ln(1 + (entries.size - documentFrequency + 0.5) / (documentFrequency + 0.5))
                    val norm = termFrequency + K1 * (1 - B + B * lengths[index] / max(averageLength, 1.0))
                    score += idf * (termFrequency * (K1 + 1)) / max(norm, 1e-9)
                }
                if (score <= 0.0) null
                else entries[index].id to score * boost(entries[index].createdAtMillis, nowMillis)
            }
        }
        val times = entries.associate { it.id to it.createdAtMillis }
        return hits
            .sortedWith(
                compareByDescending<Pair<String, Double>> { it.second }
                    .thenByDescending { times.getValue(it.first) }
                    .thenBy { it.first },
            )
            .drop(offset)
            .take(limit)
    }

    private fun boost(createdAtMillis: Long, nowMillis: Long): Double {
        val ageDays = max(0.0, (nowMillis - createdAtMillis) / 86_400_000.0)
        return 1.0 + 0.3 * exp(-ageDays * 0.6931471805599453 / 180.0)
    }

    private fun entry(
        id: String,
        text: String,
        at: Long,
        tags: List<String> = emptyList(),
    ): MemoryArchiveEntry = MemoryArchiveEntry(id, MemoryArchiveKind.Fact, text, tags, at, null)

    private companion object {
        const val K1 = 1.5
        const val B = 0.75
        val NOW = 1_730_000_000_000L
    }
}
