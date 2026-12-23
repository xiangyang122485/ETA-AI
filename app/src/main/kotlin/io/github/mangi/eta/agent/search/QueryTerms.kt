package io.github.mangi.eta.agent.search

import io.github.mangi.eta.agent.memory.isCjkChar

/**
 * "从没出现过"只按内容词讲：人称、助词与英文虚词随处可见，拿来当缺档证据只会误导。
 * 档案记忆与知识库共用这一份判据；它只影响哪些查询词值得报成缺档，不参与打分。
 */
internal object QueryTerms {
    fun isContentTerm(token: String): Boolean {
        if (token.isEmpty()) return false
        if (token.first().isCjkChar()) return token.length == 1 && token !in QUERY_FUNCTION_CHARS
        return token.length >= 2 && token !in ENGLISH_FILLER_WORDS
    }

    private val QUERY_FUNCTION_CHARS: Set<String> = (
        "我你他她它们咱您" +
            "的了是在有和与及或就也都很太还又再被把给让从到对为以而但如所之其" +
            "这那哪吗呢吧啊呀嘛哦嗯什么怎个着过不没要会能可得去来说做放用"
        ).map(Char::toString).toSet()

    private val ENGLISH_FILLER_WORDS: Set<String> = setOf(
        "what", "is", "are", "am", "was", "were", "be", "been", "being",
        "the", "a", "an", "of", "to", "in", "on", "at", "by", "for", "with",
        "and", "or", "but", "if", "then", "than", "so", "as", "about", "from",
        "my", "your", "his", "her", "its", "our", "their",
        "i", "you", "he", "she", "it", "we", "they", "me", "us", "them",
        "do", "does", "did", "can", "could", "would", "should", "will", "shall",
        "may", "might", "must", "where", "when", "why", "how", "which", "who",
        "whom", "that", "this", "these", "those", "there", "here", "please",
    )
}