package io.github.mangi.eta.agent.search

import io.github.mangi.eta.agent.memory.MemoryTextTokenizer
import io.github.mangi.eta.agent.memory.isCjkChar
import java.util.BitSet
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max

/**
 * 词法召回的打分核：BM25 加中文单字/二字组，不靠嵌入模型。
 *
 * 档案记忆与知识库块级检索共用这一份算法：切词、重叠计数、拉丁整段边界、两遍扫描与全序平手规则
 * 只在这里写一遍，两边各自提供"一条文档由哪些字段组成、时间取哪列、id 取哪列"。
 * 算法行为由 MemoryRecallIndexEquivalenceTest 拿参照实现对拍钉住，改这里等于同时改两层召回。
 *
 * 排序必须是全序：分数相同的两条按时间、再按 id 排，否则同一句查询在两次调用里给出不同页，
 * 模型翻页时会看到重复条目或漏掉一条。
 *
 * 打分不给整库分词：第一遍只数 token 总数并挑出"含有查询字符"的候选（不含任何查询字符的条目
 * 分数必然为 0），第二遍只对候选按查询词直接数出现次数。
 */
internal class Bm25Index<T>(
    private val items: List<T>,
    private val fieldsOf: (T) -> List<String>,
    private val timeOf: (T) -> Long,
    private val idOf: (T) -> String,
) {
    /**
     * [matchedTerms] 是这条正文里真实出现的查询词。词法召回会把"只共享了一个虚词"的条目也算成命中，
     * 分数不为零不代表记过这件事；把真正命中的词交出去，调用方才能自己核对。
     */
    data class Hit<T>(val item: T, val score: Double, val matchedTerms: List<String> = emptyList())

    /** [absentTerms] 是"整份语料里一条都没出现过"的查询词，是"没记过/没收录"的直接证据。 */
    data class Recall<T>(val hits: List<Hit<T>>, val absentTerms: List<String>)

    private val recencyOrder = compareByDescending<T> { timeOf(it) }.thenBy { idOf(it) }
    private val hitOrder = compareByDescending<Hit<T>> { it.score }
        .thenComparator { left, right -> recencyOrder.compare(left.item, right.item) }

    /**
     * [query] 为空时不打分，按时间倒序返回（列表类问题走这条路）。
     * [queryWords] 是系统分词给出的整词表：传入时查询词只在各词内部产出（单字＋词内二字组），
     * 跨词的噪音二字组被收窄掉；给不出（null）时与旧的 [recall] 完全同路径。
     * 文档侧永远不变，所以两侧对账靠 [MemoryTextTokenizer.tokensForWords] 的覆盖校验兜住。
     */
    fun recall(query: String, nowMillis: Long, limit: Int, offset: Int, queryWords: List<String>? = null): Recall<T> {
        if (query.isBlank()) {
            return Recall(items.map { Hit(it, 0.0) }.sortedWith(hitOrder).drop(offset).take(limit), emptyList())
        }
        val queryTokens = if (queryWords == null) {
            MemoryTextTokenizer.tokens(query).distinct()
        } else {
            MemoryTextTokenizer.tokensForWords(queryWords)
        }
        if (queryTokens.isEmpty()) return Recall(emptyList(), emptyList())
        val corpus = scan(queryTokens)
        val frequencies = IntArray(queryTokens.size)
        corpus.documents.forEach { document ->
            queryTokens.forEachIndexed { index, token ->
                if (termFrequency(document.fields, token) > 0) frequencies[index]++
            }
        }
        // 候选集是"至少含一个查询字符"的条目，所以每个词的文档频次在这里就是全库口径，
        // 频次为 0 等于整份语料从没出现过这个词。
        val absentTerms = queryTokens.filterIndexed { index, _ -> frequencies[index] == 0 }
        val scored = corpus.documents.mapNotNull { document ->
            var score = 0.0
            val matched = ArrayList<String>(queryTokens.size)
            queryTokens.forEachIndexed { index, token ->
                val termFrequency = termFrequency(document.fields, token)
                if (termFrequency == 0) return@forEachIndexed
                matched += token
                val documentFrequency = frequencies[index]
                val idf = ln(1 + (items.size - documentFrequency + 0.5) / (documentFrequency + 0.5))
                val norm = termFrequency + K1 * (1 - B + B * document.length / max(corpus.averageLength, 1.0))
                score += idf * (termFrequency * (K1 + 1)) / max(norm, 1e-9)
            }
            if (score <= 0.0) null
            else Hit(
                document.item,
                score * recencyBoost(timeOf(document.item), nowMillis),
                matchedTerms = matched,
            )
        }
        return Recall(scored.sortedWith(hitOrder).drop(offset).take(limit), absentTerms)
    }

    /** 第一遍扫描：全库的 token 总数（算平均长度要用）加上候选条目。 */
    private fun scan(queryTokens: List<String>): Corpus {
        val chars = BitSet().apply { queryTokens.forEach { token -> token.forEach { set(it.code) } } }
        var totalLength = 0L
        val documents = ArrayList<ScoredDocument>()
        items.forEach { item ->
            val fields = fieldsOf(item).map(String::lowercase)
            var length = 0
            var sharesQueryChar = false
            fields.forEach { field ->
                length += tokenCount(field)
                if (!sharesQueryChar) sharesQueryChar = containsAnyChar(field, chars)
            }
            totalLength += length
            if (sharesQueryChar) documents += ScoredDocument(item, fields, length)
        }
        return Corpus(documents, if (items.isEmpty()) 0.0 else totalLength.toDouble() / items.size)
    }

    private inner class Corpus(val documents: List<ScoredDocument>, val averageLength: Double)

    /** 各字段合起来是一条文档；字段之间天然断开连续段，所以按字段分开数与拼起来数等价。 */
    private inner class ScoredDocument(val item: T, val fields: List<String>, val length: Int)

    /** [MemoryTextTokenizer] 会产出多少个 token，就在这里数出来，不真的把 token 建出来。 */
    private fun tokenCount(field: String): Int {
        var tokens = 0
        var cjkRun = 0
        var latinRun = false

        fun closeCjk() {
            if (cjkRun > 0) {
                tokens += 2 * cjkRun - 1
                cjkRun = 0
            }
        }

        fun closeLatin() {
            if (latinRun) {
                tokens++
                latinRun = false
            }
        }

        for (char in field) {
            when {
                char.isCjkChar() -> {
                    closeLatin()
                    cjkRun++
                }
                char.isLetterOrDigit() -> {
                    closeCjk()
                    latinRun = true
                }
                else -> {
                    closeLatin()
                    closeCjk()
                }
            }
        }
        closeLatin()
        closeCjk()
        return tokens
    }

    private fun containsAnyChar(field: String, chars: BitSet): Boolean {
        for (index in field.indices) if (chars.get(field[index].code)) return true
        return false
    }

    private fun termFrequency(fields: List<String>, token: String): Int =
        fields.sumOf { field -> occurrences(field, token) }

    /**
     * 查询词在一段正文里出现几次。
     *
     * 汉字段按重叠位置计数：连续四个"密"给出三个"密密"，分词也是这么给的。
     * 拉丁词必须是整段：「etas」里没有「eta」，命中还要验两侧不接着写这段拉丁
     * （汉字是"遇到就收尾"，因此「路由器router」里的 router 算整段——见 [continuesLatinRun]）。
     */
    private fun occurrences(field: String, token: String): Int {
        val overlapping = token.first().isCjkChar()
        var found = 0
        var from = 0
        while (true) {
            val at = field.indexOf(token, from)
            if (at < 0) break
            if (overlapping || isWholeRun(field, at, token.length)) found++
            from = at + 1
        }
        return found
    }

    private fun isWholeRun(field: String, at: Int, length: Int): Boolean {
        val previous = if (at == 0) null else field[at - 1]
        val next = if (at + length == field.length) null else field[at + length]
        return (previous == null || !previous.continuesLatinRun()) && (next == null || !next.continuesLatinRun())
    }

    /** 汉字不算拉丁段的延续：分词遇到汉字先把拉丁段收尾，所以贴着汉字的拉丁词仍是完整 token。 */
    private fun Char.continuesLatinRun(): Boolean = isLetterOrDigit() && !isCjkChar()

    /** 新的稍微靠前，但权重压得很低：老资料不会因为今天收了一份新东西就取不回来。 */
    private fun recencyBoost(createdAtMillis: Long, nowMillis: Long): Double {
        val ageDays = max(0.0, (nowMillis - createdAtMillis) / DAY_MILLIS.toDouble())
        return 1.0 + RECENCY_WEIGHT * exp(-ageDays * LN2 / RECENCY_HALF_LIFE_DAYS)
    }

    companion object {
        /** 按时间倒序列出，不打分也不扫描：列表路径连第一遍扫描都不必做。 */
        fun <T> newest(items: List<T>, timeOf: (T) -> Long, idOf: (T) -> String, limit: Int, offset: Int): List<Hit<T>> =
            items.sortedWith(compareByDescending<T> { timeOf(it) }.thenBy { idOf(it) })
                .drop(offset).take(limit).map { Hit(it, 0.0) }

        private const val K1 = 1.5
        private const val B = 0.75
        private const val RECENCY_WEIGHT = 0.3
        private const val RECENCY_HALF_LIFE_DAYS = 180.0
        private const val LN2 = 0.6931471805599453
        private const val DAY_MILLIS = 24L * 60 * 60 * 1_000
    }
}