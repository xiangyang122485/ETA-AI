package io.github.mangi.eta.agent.memory

import io.github.mangi.eta.agent.search.Bm25Index

/**
 * 档案层的召回排名：词法打分，不靠嵌入模型。
 *
 * 为什么不用向量：这台机器上没有任何本地嵌入通道（仓库里既没有 sqlite-vec 也没有推理运行时，
 * 构建用的 maven 仓库还够不着新的库），而"要不要为召回引一个模型"是产品决定，不该由我顺手替它做。
 * BM25 加上中文二字组能把"他女儿在哪上学""上次说过的路由器型号"这类取回做对，
 * 代价是一次纯内存的算术，不联网、不占安装体积。
 *
 * 中文切法：连续汉字段同时产出单字与相邻二字组。只切单字会让"路由器"变成"路/由/器"，
 * 任何一条提到"器"的档案都能蹭到分；只切整词则需要分词器。二字组是这两者之间唯一不需要词典的位置。
 */
internal object MemoryTextTokenizer {
    fun tokens(text: String): List<String> {
        val out = ArrayList<String>(text.length / 2 + 4)
        val latin = StringBuilder()
        var cjkRun = StringBuilder()

        fun flushLatin() {
            if (latin.isNotEmpty()) {
                out += latin.toString()
                latin.setLength(0)
            }
        }

        fun flushCjk() {
            if (cjkRun.isEmpty()) return
            val run = cjkRun.toString()
            run.forEach { char -> out += char.toString() }
            if (run.length > 1) {
                for (index in 0 until run.length - 1) out += run.substring(index, index + 2)
            }
            cjkRun.setLength(0)
        }

        for (char in text.lowercase()) {
            when {
                char.isCjkChar() -> {
                    flushLatin()
                    cjkRun.append(char)
                }
                char.isLetterOrDigit() -> {
                    flushCjk()
                    latin.append(char)
                }
                else -> {
                    flushLatin()
                    flushCjk()
                }
            }
        }
        flushLatin()
        flushCjk()
        return out
    }

    /**
     * 整词表版切词：每个词内部照旧产出单字与相邻二字组，但**不产跨词二字组**。
     * 有系统分词兜着时用它——「买路由器」不再拿跨词的「买路」去蹭「买路钱」那条档案。
     */
    fun tokensForWords(words: List<String>): List<String> =
        words.flatMap { tokens(it) }.distinct()

}

/** 汉字段判据：单字与相邻二字组都只在这一段内切，评分时的连续段扫描用的是同一个定义。 */
internal fun Char.isCjkChar(): Boolean =
    this in '\u4E00'..'\u9FFF' || this in '\u3400'..'\u4DBF' || this in '\uF900'..'\uFAFF'

/**
 * 一次查询对整份档案打分。
 *
 * 算法本体在 [Bm25Index]（知识库块级检索共用同一份）；这里只把档案条目接上去：
 * 正文与标签合成一条文档，时间取写入时刻，平手按 id。行为等价由
 * MemoryRecallIndexEquivalenceTest 拿参照实现对拍钉住。
 */
internal class MemoryRecallIndex(private val entries: List<MemoryArchiveEntry>) {
    /**
     * [matchedTerms] 是这条正文里真实出现的查询词（单字与二字组按查询里的顺序）。
     * 词法召回会把"只共享了一个虚词"的条目也算成命中，分数不为零不代表记过这件事；
     * 把真正命中的词交出去，模型才能自己核对，而不是把一堆沾边的条目当成档案里的记录。
     */
    data class Hit(
        val entry: MemoryArchiveEntry,
        val score: Double,
        val matchedTerms: List<String> = emptyList(),
    )

    /**
     * 一次查询的全貌：[hits] 与"在整份档案里一条都没出现过的查询词"。
     *
     * [absentTerms] 是"没记过"的直接证据：它在任何一条正文或标签里都找不到。
     * 调用方可以据此把"没命中"和"只共享了别的字"分开讲。
     */
    data class Recall(val hits: List<Hit>, val absentTerms: List<String>)

    private val index = Bm25Index(
        items = entries,
        fieldsOf = { listOf(it.text) + it.tags },
        timeOf = { it.createdAtMillis },
        idOf = { it.id },
    )

    /**
     * [query] 为空时不过筛选排名，按时间倒序返回整份档案（"你记得我什么"这条问题要走这条路）。
     * 工具层不会带空 query 走到这里：那里先分流到 [newest]，连第一遍扫描都不必做。
     */
    fun recall(query: String, nowMillis: Long, limit: Int, offset: Int, queryWords: List<String>? = null): List<Hit> =
        recallDetailed(query, nowMillis, limit, offset, queryWords).hits

    fun recallDetailed(
        query: String,
        nowMillis: Long,
        limit: Int,
        offset: Int,
        queryWords: List<String>? = null,
    ): Recall {
        val result = index.recall(query, nowMillis, limit, offset, queryWords)
        return Recall(
            result.hits.map { Hit(it.item, it.score, it.matchedTerms) },
            result.absentTerms,
        )
    }

    companion object {
        /**
         * 按写入时间倒序列出整份档案。
         *
         * 这条路径不需要打分：[recall] 要扫两遍全库（数 token、挑候选），2 万条实测 94–129 ms，
         * 而"你记得我什么"只是按时间排队，实测 13 ms。做成不碰实例的函数，是让"这条路一行扫描都不做"
         * 由编译器保证——它挂在实例上的那一版，实例构造会把整库分词，一次 503 ms。
         */
        fun newest(entries: List<MemoryArchiveEntry>, limit: Int, offset: Int): List<Hit> =
            entries.sortedWith(recencyOrder).drop(offset).take(limit).map { Hit(it, 0.0) }

        /** 时间倒序、同刻按 id 升序。[recall] 的平手规则和 [newest] 共用这一份，别在别处再写一遍。 */
        private val recencyOrder = compareByDescending<MemoryArchiveEntry> { it.createdAtMillis }.thenBy { it.id }
    }
}
