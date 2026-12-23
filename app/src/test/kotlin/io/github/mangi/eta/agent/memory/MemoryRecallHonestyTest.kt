package io.github.mangi.eta.agent.memory

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.json.JSONObject

/**
 * 召回结果必须能被核对：一条"命中"到底是哪几个词命中的，查询里哪些词在档案里一条都没出现过。
 *
 * 词法召回做不到语义过滤：查询「我的钥匙」时，任何含「的」的条目都能蹭到一点分数。
 * 分数不为零不等于记过这件事，所以结果里要把"只共享了虚词"这件事摊开说，而不是让模型
 * 把一堆无关条目当成"档案里有记录"。
 */
class MemoryRecallHonestyTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private var now = 1_700_000_000_000L

    private fun tools() = MemoryArchiveTools(MemoryArchiveStore(File(temporaryFolder.root, "case"))) { now }

    private fun JSONObject.strings(key: String): List<String> {
        val array = getJSONArray(key)
        return (0 until array.length()).map(array::getString)
    }

    @Test
    fun aSubjectNeverRecordedIsNamedInsteadOfLookingLikeAMatch() {
        val tools = tools()
        tools.remember(JSONObject().put("text", "路由器放在客厅电视柜"))
        tools.remember(JSONObject().put("text", "妈妈的生日是农历八月十二"))

        val result = JSONObject(tools.recall(JSONObject().put("query", "我的钥匙")))

        val absent = result.strings("query_absent_terms")
        assertTrue("档案里从未出现的「钥」「匙」要点名：$absent", absent.containsAll(listOf("钥", "匙")))
        assertEquals("缺几个词要和列出来的对得上", 2, result.getInt("query_absent_terms_total"))
        val notice = result.getString("notice")
        assertTrue("要说明这些词在档案里从未出现过：$notice", notice.contains("从未出现"))
        assertTrue("要告诉模型按 matched_terms 核对正文：$notice", notice.contains("matched_terms") && notice.contains("核对"))

        val entry = result.getJSONArray("entries").getJSONObject(0)
        val matched = entry.strings("matched_terms")
        assertEquals("这条例目的正文只含「的」，命中词不许写到别处：$matched", listOf("的"), matched)
        assertEquals("妈妈的生日是农历八月十二", entry.getString("text"))
    }

    @Test
    fun aRecordedSubjectCarriesNoAbsentListAndSaysWhatMatched() {
        val tools = tools()
        tools.remember(JSONObject().put("text", "家里的常用药放在客厅电视柜"))

        val result = JSONObject(tools.recall(JSONObject().put("query", "药")))

        assertEquals(1, result.getInt("matched_total"))
        assertFalse("关键词真在档案里，不许挂缺失名单", result.has("query_absent_terms"))
        val matched = result.getJSONArray("entries").getJSONObject(0).strings("matched_terms")
        assertTrue("「药」是真实命中的词：$matched", "药" in matched)
        assertFalse("真实命中的结果不许挂「从未出现」：" + result.optString("notice"), result.optString("notice").contains("从未出现"))
    }

    /** 拉丁词按整词报缺失，不许把字母拆开；英文虚词不进缺失名单。 */
    @Test
    fun latinSubjectIsReportedAsWholeWordsAndEnglishFillersAreNotNagged() {
        val tools = tools()
        tools.remember(JSONObject().put("text", "家里的路由器型号是 TP-Link XDR6088"))

        val result = JSONObject(tools.recall(JSONObject().put("query", "what is the WPA3 key")))

        val absent = result.strings("query_absent_terms")
        assertEquals("只点名真正没出现过的实词：$absent", listOf("wpa3", "key"), absent)
    }

    /** 命中的条目若含多个查询词，命中的整词与二字组也要如实列出来（不超过上限时）。 */
    @Test
    fun matchedTermsListTheWordsThatActuallyAppeared() {
        val tools = tools()
        tools.remember(JSONObject().put("text", "网关的型号是 XR500，代号网关B"))

        val matched = JSONObject(tools.recall(JSONObject().put("query", "网关型号")))
            .getJSONArray("entries").getJSONObject(0).strings("matched_terms")

        assertTrue("单字与二字组都该出现：$matched", matched.containsAll(listOf("网", "关", "型", "号", "网关", "型号")))
        assertFalse("正文里没有「关型」这个词，不许报成命中", "关型" in matched)
    }
}
