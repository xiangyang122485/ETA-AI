package io.github.mangi.eta.ui.app

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 繁体资源（`values-b+zh+Hant/` 下所有 xml）的两条底线：
 * 1. 不许混进简体字形——这些串是从简中文件复制过来忘了转繁，繁中用户看到的就是混排。
 * 2. 默认资源里可翻译的条目，繁体（和简中）都必须有——缺条目会回落到 `values/` 的英文，
 *    2026-10-28 普查时繁体就整块漏了 70 条（会话导出、文件工具、网页工具、语音播报）。
 *
 * 字表只收**简繁写法不同、且繁体不作常规用字**的那些：简繁同形（率/展/接/清/面/系/象/志/盈）
 * 和繁体合法常用（台/里/后/干/强/松/温/悦/黄/默/禁）一律不进表，否则守卫会红在合法文案上。
 * 判红时先看那个字是不是繁体本字：是我方错就改文案，别急着扩表或删断言。
 * 表里的字全部核对过"简中在用、繁体一处不用"，所以当前繁体资源零命中不是空表跑出来的。
 */
class ZhHantStringLocaleGuardTest {
    @Test
    fun traditionalResourcesContainNoSimplifiedOnlyForms() {
        val simplifiedOnly =
                "与专东个临为举么义乐书买乱于亏云亚产亲亿仅从仓仪们价众优会伞伟传伤伦体侦俩偿储儿关兴" +
                "册写决况冻净减几凤凭击划刘则刚创删别办务动势匀区华协单卖卫厂历压参双发变叠叶号吗听启" +
                "响唤围图圆场块坚声壶处备复头夹夺奖娇宝实审对寻导将尝尽层属岁帐带帧帮并广库应开异弃张" +
                "弥弹归当录径忆态总悬惊惯愿战户执扩扫扰护报抬拟拥拨择挂捡换据摄摇数断无旧时显晓晕暂术" +
                "机杀杂权条来杨杰极构标栏树样档梦检欢欧残毁汇汉没洁浅测浏涩滚满滤灵灿点热爱牵牺状犹独" +
                "狭狮猎环现瑶电画畅疗疯皱监盖盘着睁矫码础确碍礼离种称秽稳竖竞笔签简类紧纠红约级纪纯" +
                "纳纷纸线练组细织终绍经结给络绝统继绩绪续维综绿缀缓编缩网职联胜脑艰艺节芦苏范获蓝虑虚" +
                "蚀补装见观规视览觉触誉计订认让训议讯记许设访证评识诉诊词译试话询该详语说请读谁调谈负" +
                "财责败账质贩贪购贴费资赏赖赵跃车转轮软轻载较辅辑输边达过迈运还这进远连迟适选递逻遗邮" +
                "邻释鉴针钟钥铁铃银链销锁错键长门闭问闲间闷闹闻阅阔队阶际陆陈陕险随隐难静韵页顶项顺须" +
                "顽顾顿颁颂预领频题颜额颤风飞馈驻验鱼鲜鸟麦齐齿龙" 
        assertTrue(
            "字表里有重复字形（曾经手滑把一整串字形重复粘进去）：" +
                simplifiedOnly.groupingBy { it }.eachCount().filterValues { it > 1 }.keys,
            simplifiedOnly.toSet().size == simplifiedOnly.length,
        )
        val offenders =
            hantFiles()
                .flatMap { file -> translatableEntries(file).filter { (_, value) -> value.any { it in simplifiedOnly } }.map { file.name to it } }
                .joinToString("\n") { (file, entry) -> "${file} ${entry.first} = ${entry.second.take(60)}" }
        assertTrue("繁体资源里混进简体字形：\n$offenders", offenders.isEmpty())
    }

    @Test
    fun everyTranslatableDefaultStringExistsInBothChineseLocales() {
        val defaultNames =
            File(resRoot(), "values")
                .listFiles { f -> f.isFile && f.extension == "xml" }!!
                .flatMap { translatableEntries(it).map { entry -> entry.first } }
                .toSet()
        assertTrue("默认资源里一个可翻译条目都没有，这条守卫等于没跑", defaultNames.isNotEmpty())
        val missing =
            listOf("values-b+zh+Hans", "values-b+zh+Hant")
                .flatMap { dir ->
                    val present = localeNames(dir)
                    defaultNames.filter { it !in present }.map { "$dir/$it" }
                }
                .sorted()
        assertTrue(
            "中文语言缺条目（会回落到英文默认值）：\n${missing.joinToString("\n")}",
            missing.isEmpty(),
        )
    }

    private fun resRoot(): File {
        var base: File? = File(System.getProperty("user.dir"))
        while (base != null) {
            val candidate = File(base, "src/main/res")
            if (candidate.isDirectory) return candidate
            val nested = File(base, "app/src/main/res")
            if (nested.isDirectory) return nested
            base = base.parentFile
        }
        error("找不到 src/main/res（工作目录 ${System.getProperty("user.dir")}）")
    }

    private fun hantFiles(): List<File> =
        File(resRoot(), "values-b+zh+Hant")
            .listFiles { f -> f.isFile && f.extension == "xml" }
            ?.toList()
            .orEmpty()
            .also { assertTrue("繁体资源目录是空的，这条守卫等于没跑", it.isNotEmpty()) }

    private fun localeNames(dir: String): Set<String> =
        File(resRoot(), dir)
            .listFiles { f -> f.isFile && f.extension == "xml" }
            ?.flatMap { translatableEntries(it).map { entry -> entry.first } }
            ?.toSet()
            .orEmpty()

    private fun translatableEntries(file: File): List<Pair<String, String>> =
        Regex("<string name=\"([^\"]+)\"([^>]*)>(.*?)</string>", RegexOption.DOT_MATCHES_ALL)
            .findAll(file.readText())
            .filter { "translatable=\"false\"" !in it.groupValues[2] }
            .map { it.groupValues[1] to it.groupValues[3] }
            .toList()
}
