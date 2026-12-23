package io.github.mangi.eta.agent.memory

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 召回质量的措辞差异守卫：问法不该和记法逐字相同。
 *
 * 现有测试钉的是机制（分词、边界、平手、分页）；这一份钉的是"换个说法还能不能取回来"。
 * 档案里的句子是陈述句，真实查询是疑问句、口语、省略主语，二者只共享部分字面。
 * 二字组是这里唯一的桥：同义不同词（学校/上学）靠共享的"学"字，术语（路由器）靠二字组排他。
 */
class MemoryRecallQualityTest {

    private val now = 1_800_000_000_000L
    private val day = 24L * 60 * 60 * 1_000

    private fun entry(id: String, text: String, tags: List<String> = emptyList(), ageDays: Long = 0) =
        MemoryArchiveEntry(
            id = id,
            kind = MemoryArchiveKind.Fact,
            text = text,
            tags = tags,
            createdAtMillis = now - ageDays * day,
            sourceConversation = null,
        )

    private val archive =
        listOf(
            entry("a01", "女儿的学校在杭州市西湖区，班主任姓陈。", listOf("家庭", "学校")),
            entry("a02", "家里的路由器型号是 TP-Link XDR6088，放在客厅电视柜。", listOf("网络", "路由器")),
            entry("a03", "车是白色比亚迪宋PLUS，车牌尾号 3F2。", listOf("车")),
            entry("a04", "对花生过敏，点外卖要备注。", listOf("健康", "过敏")),
            entry("a05", "每周三晚上打羽毛球，场地在滨江体育馆。", listOf("运动")),
            entry("a06", "公司报销走钉钉，发票抬头写到部门。", listOf("工作")),
            entry("a07", "妈妈的生日是农历八月十二。", listOf("家庭")),
            entry("a08", "喜欢喝冰美式，不加糖。", listOf("饮食")),
            entry("a09", "护照有效期到 2031 年 5 月。", listOf("证件")),
            entry("a10", "楼上邻居姓王，晚上十点后不要用洗衣机。", listOf("邻居")),
            entry("a11", "体检报告在书桌第二个抽屉。", listOf("健康")),
            entry("a12", "常用银行卡是招商银行，尾号 6688。", listOf("财务")),
            entry("a13", "周末常去西溪湿地跑步。", listOf("运动")),
            entry("a14", "猫的名字叫年糕，吃皇家猫粮。", listOf("宠物")),
            entry("a15", "物业电话贴在冰箱上，报修找李师傅。", listOf("生活")),
        )

    private val cases =
        listOf(
            "女儿在哪上学" to "a01",
            "路由器什么型号" to "a02",
            "车是什么颜色的" to "a03",
            "我花生过敏吗" to "a04",
            "羽毛球场地在哪" to "a05",
            "报销用什么软件" to "a06",
            "妈妈生日是哪天" to "a07",
            "咖啡怎么喝" to "a08",
            "护照什么时候过期" to "a09",
            "猫叫什么名字" to "a14",
        )

    @Test
    fun colloquialQueriesBringBackTheRightEntryWithinTopThree() {
        val index = MemoryRecallIndex(archive)
        val topOneMisses = ArrayList<String>()
        val topThreeMisses = ArrayList<String>()
        for ((query, expected) in cases) {
            val hits = index.recall(query, now, limit = 3, offset = 0).map { it.entry.id }
            if (hits.firstOrNull() != expected) topOneMisses += "$query -> $hits"
            if (expected !in hits) topThreeMisses += "$query -> $hits"
        }
        println("top1 ${cases.size - topOneMisses.size}/${cases.size}: $topOneMisses")
        println("top3 ${cases.size - topThreeMisses.size}/${cases.size}: $topThreeMisses")
        assertTrue("top3 未命中：$topThreeMisses", topThreeMisses.isEmpty())
    }

    /**
     * 长档案 + 老事实：几百条近期无关档案不该把三年前那条目标压下去。
     *
     * 这是"超长记忆"真正要回答的问题——记了两年以后，一句话还找不找得回来。
     * 背景档案刻意不复用目标的字（相机/索尼/定焦），干扰只来自数量与新鲜度。
     */
    @Test
    fun anOldFactSurvivesHundredsOfNewerUnrelatedEntries() {
        val background =
            (1..400).map { n ->
                entry(
                    "bg%03d".format(n),
                    "项目 ${n} 的里程碑评审安排在季度末，负责人是成员 ${n}。",
                    listOf("项目", "里程碑"),
                    ageDays = (n % 30).toLong(),
                )
            }
        val target =
            entry("old01", "三年前买的那台相机是索尼 A7C，配 35mm 定焦。", listOf("相机"), ageDays = 1000)
        val hits =
            MemoryRecallIndex(background + target)
                .recall("我的相机是什么型号", now, limit = 3, offset = 0)
                .map { it.entry.id }
        assertTrue(hits.toString(), hits.firstOrNull() == "old01")
    }

    /**
     * 完全无字符重叠的查询必须返回空：宁可说"没记过"，也不硬凑一条无关档案给模型。
     *
     * 这条是从一次注入验证里长出来的——要证明上一条守卫会红，用的是"量子计算与核聚变"，
     * 结果 `hits=[]`。那种"查无此事"就该是空，不该因为档案里有别的条目就降级成随便给一条。
     * 注意单字蹭分是另一回事（"火箭发动机"里的"机"会撞上"相机"），那是二字组之外的已知代价。
     */
    @Test
    fun aQueryWithNoCharacterOverlapReturnsNothing() {
        val hits =
            MemoryRecallIndex(archive)
                .recall("量子计算与核聚变", now, limit = 3, offset = 0)
        assertTrue(hits.toString(), hits.isEmpty())
    }

    /** 标签是模型自己写的摘要，往往比正文更贴查询词；这条钉住"只写在标签里也取得到"。 */
    @Test
    fun aFactFiledOnlyUnderItsTagsIsStillReachable() {
        val entries =
            archive +
                entry("b01", "这件事不写在正文里，只看标签。", listOf("汽车保养", "下次换机油"))
        val hits =
            MemoryRecallIndex(entries).recall("换机油", now, limit = 3, offset = 0).map { it.entry.id }
        assertTrue(hits.toString(), "b01" in hits)
    }
}
