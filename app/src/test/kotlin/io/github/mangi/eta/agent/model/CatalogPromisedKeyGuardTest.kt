package io.github.mangi.eta.agent.model

import io.github.mangi.eta.agent.tool.AgentToolCapabilities
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Test
import io.github.mangi.eta.agent.model.catalog.AgentToolCatalog

/**
 * #154：模型看得见的说明里，每一个 `snake_case` 名字都必须是代码真的认得的东西。
 *
 * 这一族已经修过十几条（#132–#149）：说明与实现一脱节，模型就照着说明去做、然后发现结果里没有那一列，只能猜。
 * 装机那半（探针逐条数「这批约定要落地的列缺了哪几列」）已经做了；这一支补离机那半——不开机也能钉住
 * 「说明许诺过的名字确实存在」。
 *
 * 判据分两层，弱的那一层必须逐个点名：
 * ① **强覆盖**——这个名字是目录自己声明的（工具名／参数名／枚举值），或实现里真的把它当**键**用过
 *    （`put`／`putOpt`／`remove`／`optXxx`，含插值拼出来的键名）；
 * ② **弱覆盖**——只在实现某处字符串里出现过（错误码的取值、厂商库里的列名、模式名这类「值是它、键不是它」的词）。
 *    进弱覆盖名单要写清它是什么；名单里的条目哪天不成立了会红（不许留空挂的例外），
 *    新增一个弱覆盖词却不进名单也会红。
 * 两层都不覆盖＝说明凭空许诺了一个实现里根本不存在的名字，直接红。
 *
 * 对账用的是**开了 adb 那一份**目录（见 [fullCatalog]）：能力投影会按本轮可用性整条撤下工具，
 * 被撤下的那条（本机是 `search_clipboard_history`、`update_alarm_time`、`delete_alarm` 这一族，
 * 见 ToolAccessMap.notOnThisDevice）它的说明模型读不到，里面的厂商列名自然也不算承诺。
 */
class CatalogPromisedKeyGuardTest {
    @Test
    fun everyNameTheModelVisibleDescriptionsPromiseIsSomethingTheCodeKnows() {
        val tools = fullCatalog()
        val promised = promisedNames(tools)
        val emitted = emittedKeys()
        val templates = emittedKeyTemplates()
        val literals = mainLiteralTokens()

        // 先证明这把尺子本身是活的：三层读数都要有量级，且用的确实是开了 adb 那一份最宽目录。
        assertTrue("整棵主干源码只扫到 ${emitted.size} 个 put() 键，多半是路径或判据写错了", emitted.size > 500)
        assertTrue("模型可见说明里只抓到 ${promised.size} 个 snake_case 名字，这条守卫等于没跑", promised.size > 100)
        assertTrue(
            "一条插值键名模板都没收到，说明键位的拼接写法变了，这一族会集体降格成弱覆盖例外",
            templates.isNotEmpty(),
        )
        val widest = tools.length()
        assertTrue(
            "开 adb（$widest 条）没有比关 adb（${narrowCatalog().length()} 条）更宽：这份目录被默认能力裁过，" +
                "守卫扫的就不是模型真看到的那一份",
            widest > narrowCatalog().length(),
        )
        assertTrue("投影后只剩 $widest 条工具，远少于实测的 99 条量级", widest > 90)

        val declared = declaredNames(tools)
        val weaklyCovered = promised.keys
            .filterNot { it in declared || isEmitted(it, emitted, templates) || it.endsWith(LOCAL_SUFFIX) }
            .filter { it in literals }
            .toSet()
        val offenders = promised.keys.filterNot {
            it in declared || isEmitted(it, emitted, templates) || it in weaklyCovered || it.endsWith(LOCAL_SUFFIX)
        }
        assertTrue(
            "说明里许诺了实现里根本不存在的名字——模型会照着它去找一列，找不到就只能猜：\n" +
                offenders.joinToString("\n") { name -> "$name ← ${promised.getValue(name).joinToString("+")}" },
            offenders.isEmpty(),
        )

        WEAK_COVERAGE.forEach { (name, whatItIs) ->
            assertTrue("弱覆盖名单里这条已经不成立（$whatItIs），把它从名单删掉：$name", name in weaklyCovered)
        }
        val unlisted = weaklyCovered - WEAK_COVERAGE.keys
        assertTrue(
            "多出一个只被弱覆盖的名字，进名单要写清它到底是个什么（错误码／厂商列名／模式名）：\n" +
                unlisted.joinToString("\n") { name -> "$name ← ${promised.getValue(name).joinToString("+")}" },
            unlisted.isEmpty(),
        )
    }

    /**
     * 说明里带 `_local` 的时间列，基名必须是代码真实用过的一列。
     *
     * 这一条钉的是「基名存在」，不证明每一行都真带上这一列——后者要靠装机侧的缺列检查（#155 的探针）。
     */
    @Test
    fun everyLocalTimeColumnPromisedInADescriptionHasABaseTheCodeUses() {
        val tools = fullCatalog()
        val promised = promisedNames(tools).filterKeys { it.endsWith(LOCAL_SUFFIX) }
        assertTrue("说明里只提到 ${promised.size} 个 _local 时间列，这条守卫等于没跑", promised.size > 5)

        val emitted = emittedKeys()
        val templates = emittedKeyTemplates()
        val literals = mainLiterals()
        val offenders = promised.keys.filterNot { codeKnows(it, emitted, templates, literals) }
        assertTrue(
            "说明让模型看某个 _local 时间列，可代码里既没发过这一列、也没用过它的基名——" +
                "补列那一步（DeviceLocalTime.attach／putLocalTimes）的基名必须是真实存在的列：\n" +
                offenders.joinToString("\n") { name -> "$name ← ${promised.getValue(name).joinToString("+")}" },
            offenders.isEmpty(),
        )
    }

    /** 这个名字实现认识吗：整串发过、被某个插值键名模板命中、或原样出现在某条字符串字面量里。 */
    private fun codeKnows(
        name: String,
        emitted: Set<String>,
        templates: List<Regex>,
        literals: Set<String>,
    ): Boolean =
        isEmitted(name, emitted, templates) || literals.any { literal -> TOKEN.findAll(literal).any { it.value == name } }

    /** 工具说明＋每个参数的说明里出现的 `snake_case` 名字 → 提到它的工具名集合。注释不算承诺。 */
    private fun promisedNames(tools: JSONArray): Map<String, Set<String>> {
        val out = mutableMapOf<String, MutableSet<String>>()
        tools.functions().forEach { function ->
            val tool = function.optString("name")
            describedTexts(function).forEach { text ->
                TOKEN.findAll(text).forEach { match -> out.getOrPut(match.value) { mutableSetOf() } += tool }
            }
        }
        return out
    }

    private fun describedTexts(function: JSONObject): List<String> =
        buildList {
            function.optString("description").takeIf { it.isNotBlank() }?.let(::add)
            function.optJSONObject("parameters")?.optJSONObject("properties")?.let { properties ->
                properties.keys().forEach { key ->
                    properties.optJSONObject(key)?.optString("description")?.takeIf { it.isNotBlank() }?.let(::add)
                }
            }
        }

    /** 目录自己声明过的名字：工具名、参数名（含条目层）、枚举取值——这些不是对结果的许诺。 */
    private fun declaredNames(tools: JSONArray): Set<String> {
        val out = mutableSetOf<String>()
        tools.functions().forEach { function ->
            out += function.optString("name")
            val parameters = function.optJSONObject("parameters") ?: return@forEach
            parameters.optJSONObject("properties")?.let { properties ->
                properties.keys().forEach { key ->
                    out += key
                    out.collectEnumValues(properties.optJSONObject(key))
                    out.collectItemNames(properties.optJSONObject(key))
                }
            }
            parameters.optJSONArray("required")?.also { required ->
                for (index in 0 until required.length()) out += required.getString(index)
            }
        }
        return out
    }

    /**
     * 收下条目层的参数名：`blocks[].type`、`page.margin_mm` 这一族讲的是「该往里填什么」，
     * 和顶层参数名同一类，不是「结果里有哪一列」。枚举取值仍由 [collectEnumValues] 递归收。
     */
    private fun MutableSet<String>.collectItemNames(node: JSONObject?) {
        if (node == null) return
        node.optJSONObject("properties")?.let { properties ->
            properties.keys().forEach { key ->
                add(key)
                collectItemNames(properties.optJSONObject(key))
            }
        }
        node.optJSONObject("items")?.let { items -> collectItemNames(items) }
    }

    /**
     * 递归收 `enum` 里的取值：模式名（`force_stop`、`voice_call` 这一族）出现在说明里讲的是「该填什么」，
     * 不是「结果里有哪一列」。
     */
    private fun MutableSet<String>.collectEnumValues(node: JSONObject?) {
        if (node == null) return
        node.optJSONArray("enum")?.also { values ->
            for (index in 0 until values.length()) add(values.getString(index))
        }
        node.optJSONObject("items")?.let { collectEnumValues(it) }
        node.keys().forEach { key -> collectEnumValues(node.optJSONObject(key)) }
    }

    /** 目录发的是 `{function:{…}}` 那一层外壳，说明和参数都在外壳里面。 */
    private fun JSONArray.functions(): List<JSONObject> =
        (0 until length()).mapNotNull { index -> optJSONObject(index)?.optJSONObject("function") }

    /** 实现真的发出去的列名：`put("x", …)`／`putOpt("x", …)`，带不带接收器都算（`apply { put(...) }` 是常态）。 */
    private fun emittedKeys(): Set<String> = buildSet<String> {
        evidenceFiles().forEach { file ->
            val source = stripCommentLines(file.readText())
            EMITTED.findAll(source).forEach { match -> add(match.groupValues[1]) }
            if (file.name == "BrowserDevtoolsScripts.kt") {
                RAW_STRING.findAll(source).forEach { raw ->
                    JS_OBJECT_KEY.findAll(raw.groupValues[1]).forEach { match -> add(match.groupValues[1]) }
                }
            }
        }
    }

    /**
     * 键位上用字符串插值拼出来的名字（形如 put("〈插值〉_has_more", …) 这一族）编译期没有整串字面量，
     * 只能收成模板：把每个插值段当作「一段名字」来匹配。
     *
     * 不收这一族的话，`output_has_more`、`next_stdout_offset`、`log_bytes` 这些**真的发出去过**的列
     * 会被降格成"弱覆盖例外"，于是这一族将来改名或干脆不发，守卫也不会红。
     * 只取**键位**上的字面量（put／putOpt／remove／optXxx／has 的第一个参数），不然说明文案里插值的
     * 半截话也会被当成模板，把强覆盖面糊成一片。
     */
    private fun emittedKeyTemplates(): List<Regex> =
        evidenceFiles()
            .flatMap { file -> KEY_POSITION_LITERAL.findAll(stripCommentLines(file.readText())) }
            .map { it.groupValues[1] }
            .filter { INTERPOLATION.containsMatchIn(it) }
            .map { literal ->
                Regex(
                    "^" +
                        INTERPOLATION.split(literal).joinToString(NAME_RUN) { part ->
                            if (part == "") part else Regex.escape(part)
                        } +
                        "$",
                )
            }
            .distinct()

    /** 这个名字实现真的把它当键用过吗：整串发过，或被某条插值键名模板命中。 */
    private fun isEmitted(name: String, emitted: Set<String>, templates: List<Regex>): Boolean =
        name in emitted || templates.any { template -> template.matches(name) }

    /** 源码字符串字面量里出现过的 `snake_case` 词——弱覆盖判据只到「实现认识这个词」，不比这更宽。 */
    private fun mainLiteralTokens(): Set<String> =
        mainLiterals().flatMap { literal -> TOKEN.findAll(literal).map { it.value } }.toSet()

    /**
     * 主干源码里每一条字符串（注释已剔除），按原样收，供 `_local` 那条找基名。
     *
     * 三引号原样串也要收，供弱覆盖的字符串词判据使用；BrowserDevtoolsScripts 对象字面量键
     * 另由 [emittedKeys] 按键位识别为强覆盖，避免把说明文字或任意脚本词误判成返回字段。
     */
    private fun mainLiterals(): Set<String> =
        evidenceFiles()
            .flatMap { file ->
                val text = stripCommentLines(file.readText())
                LITERAL.findAll(text).map { it.groupValues[1] } + RAW_STRING.findAll(text).map { it.groupValues[1] }
            }
            .toSet()

    private fun mainFiles(): List<File> = sourceRoot.walkTopDown().filter { it.isFile && it.name.endsWith(".kt") }.toList()

    /**
     * 证据只能来自**实现**：目录声明文件（`*ToolCatalog.kt`）里那些字面量就是承诺本身，
     * 拿它们当证据等于"我说了就算存在"，凭空写一个列名也永远查不出来。
     */
    private fun evidenceFiles(): List<File> = mainFiles().filterNot { it.name.endsWith("ToolCatalog.kt") }

    /** 整行丢掉注释行：行首是双斜杠、块注释起手、或 KDoc 续行；字面量里带的斜杠不受影响。 */
    private fun stripCommentLines(text: String): String =
        text.lines().joinToString("\n") { line ->
            val trimmed = line.trimStart()
            if (trimmed.startsWith("//") || trimmed.startsWith("/*") || trimmed.startsWith("*")) "" else line
        }

    private val sourceRoot: File by lazy {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, "app/src/main/kotlin").isDirectory) {
            dir = dir.parentFile
        }
        val root = dir?.let { File(it, "app/src/main/kotlin") }
        assertTrue("找不到 app/src/main/kotlin，这条对账守卫等于没跑", root != null && root.isDirectory)
        root!!
    }

    /**
     * 取**最宽**的那一份目录：adb 那扇门按开着的算。
     *
     * `AgentToolCapabilities.project` 会按本轮可用性裁工具（`ToolAccessMap.privilegedReady` 那一族在
     * adb 关掉时整条消失，实测这份 110 条、关着只有 81 条）。装机时模型读到的正是开了 adb 的那一份，
     * 所以守卫按那一份对账；宽窄这条本身由上面那格实测比出来，不靠我背名单。
     */
    private fun fullCatalog(): JSONArray = catalog(adb = true)

    /** 关掉 adb 那扇门的那一份目录：用来证明 [fullCatalog] 真的拿到了更宽的名单，而不是被默认能力悄悄裁过。 */
    private fun narrowCatalog(): JSONArray = catalog(adb = false)

    private fun catalog(adb: Boolean): JSONArray =
        AgentToolCatalog.build(
            terminalTools = true,
            browserTools = true,
            deviceDirectTools = true,
            deviceSensitiveReadTools = true,
            deviceSensitiveActionTools = true,
            skillGitHubDiscovery = true,
            skillGitHubInstall = true,
            memoryTools = true,
            knowledgeTools = true,
            capabilities = AgentToolCapabilities(adbAvailable = adb),
        )

    private companion object {
        const val LOCAL_SUFFIX = "_local"

        val TOKEN = Regex("\\b[a-z][a-z0-9]*(?:_[a-z0-9]+)+\\b")

        val LITERAL = Regex("\"([^\"]*)\"")

        /** 三引号原样串：里面的 JS 自己拼载荷，键名不出现在任何 Kotlin 字面量里。 */
        val RAW_STRING = Regex("\"\"\"([\\s\\S]*?)\"\"\"")

        /** JS object-literal keys; applied only to BrowserDevtoolsScripts raw strings. */
        val JS_OBJECT_KEY = Regex("(?m)^\\s{10,}([a-z][a-z0-9_]*):\\s*(?:entry\\.|[A-Z]|\\{|\\[|['\"])")

        val EMITTED = Regex("\\b(?:put|putOpt)\\(\\s*\"([a-z][a-z0-9_]+)\"")

        /** 出现在 JSON 键位上的字面量——含插值的那些，供 [emittedKeyTemplates] 收成模板。 */
        val KEY_POSITION_LITERAL =
            Regex(
                "\\b(?:put|putOpt|remove|has|opt|optString|optInt|optLong|optBoolean|optDouble|optJSONObject|optJSONArray)" +
                    "\\(\\s*\"([^\"]*)\"",
            )

        val INTERPOLATION = Regex("\\$\\{[^}]*}")

        val NAME_RUN = "[a-z0-9_]+"

        /**
         * 弱覆盖名单：说明里提到、但**不是**我们发出去的列的那些词——每条都得注明是什么，不写理由不算例外。
         */
        val WEAK_COVERAGE = mapOf(
            "background_mode" to "app_state_control 读回的字段名：实现里是 state_field 这一列的取值（DeviceStateMutations 写 state_field=background_mode），不是结果里的 JSON 键",
            "confirmed_exited" to "liveness 列的取值：本轮探测确认进程已退出，实现里是枚举的 wireName 而不是键",
            "confirmed_running" to "liveness 列的取值：本轮探测确认进程在跑，实现里是枚举的 wireName 而不是键",
            "date_modified" to "MediaStore 的列名，说明讲的是按哪一列取时间",
            "document_page_text" to "result_shape 列的取值：PDF 走自带文本层这一条路，实现里是 basePayload 的 shape 实参，不是结果里的键",
            "document_pages" to "result_shape 列的取值：PDF 走页面栅格化这一条路，实现里是 basePayload 的 shape 实参，不是结果里的键",
            "document_text" to "result_shape 列的取值：Word、PPT、Excel 走正文解析这一条路，实现里是 basePayload 的 shape 实参，不是结果里的键",
            "event_definitions" to "判据词：日程搜索给的是「事件定义」还是「实例」，不是列名",
            "live_scan" to "Wi-Fi 扫描的模式名（实时扫描还是缓存）",
            "not_probed" to "liveness 列的取值：本轮没有探测到该身份的进程，running 一列取自任务记录",
            "not_seen" to "状态取值：实现里是 code 的值，不是键",
            "registry_row_added" to "状态取值：注册表写入结果，实现里是 code 的值",
            "registry_unreachable" to "状态取值：注册表读不到，实现里是 code 的值",
            "window_observed" to "launch_status 列的取值：实现里是 AppLaunchVerification 的 launchStatus（confirmed 时为 window_observed），不是结果里的 JSON 键",
            "x86_64" to "CPU 架构名（ABI）：说明里指交叉编译的目标架构与产物格式，实现里是安装器按 ABI 选包的分支取值，不是结果里的 JSON 键",
            // 2026-11-22：计时器/剪贴板两条工具重新对模型可见（设备结论不再用于隐藏），
            // 说明里提到的厂商列名与库名要在这里登记它们到底是什么。
            "remain_time" to "计时器 provider 的剩余时间列名，说明讲的是读哪一列",
            "pause_remain_time" to "计时器 provider 的暂停剩余时间列名，说明讲的是读哪一列",
            "alert_time" to "计时器 provider 的到点提醒时间列名，说明讲的是读哪一列",
            "first_start_time" to "计时器 provider 的首次启动时间列名，说明讲的是读哪一列",
            "clipboard_db" to "搜狗输入法剪贴板库的文件名，说明讲的是数据源文件，不是结果里的 JSON 键",
            "wifi_credentials" to "旧工具名/选择器别名：说明讲的是已保存 Wi-Fi 密码的数据来源，实现里由 AgentConsolidatedTools 映射到 read_credentials 的 wifi 分支，不是结果里的键",
            "search_qq_chat_images" to "旧工具名/选择器别名：AgentConsolidatedTools 的 personal_search 分支名，说明讲的是 QQ 聊天图片路径过滤范围，不是结果里的键",
            "search_wechat_chat_images" to "旧工具名/选择器别名：AgentConsolidatedTools 的 personal_search 分支名，说明讲的是微信聊天图片路径过滤范围，不是结果里的键",
        )
    }
}
