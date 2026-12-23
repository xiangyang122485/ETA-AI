package io.github.mangi.eta.agent.model

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 说明必须客观：不写系统内部实现写法，也不写比喻和口语转折。
 *
 * 用户 2026-11-01 两次提出：先是「它突然飙这几句话，根本理解不了」，再是「给模型的说明必须客观、科学，
 * 各种文案只要是说明都必须这样」。这些串会被原样转述，所以这条守卫常驻，新增说明想加口语就红。
 *
 * 扫的是去掉注释后的字符串字面量，且只扫含中文的散文串：`dumpsys window`、`pidof`、`vStopped=(true|false)`
 * 这些命令与正则是实现本身，不算说明（注释里出现这些词同样不该让守卫变红）。
 *
 * 扫描面：给模型的 `agent/`、用户看得见的 `ui/` 代码，界面正文实际居住的 `res` 各语言目录下的 `strings.xml`，
 * 以及整篇喂给模型的 `assets/builtin_skills` 技能正文。
 * 语音那半本来就在 `agent/voice/` 里，已被覆盖。
 * **`data/` 有意不扫**：那里唯一的命中是角色人设卡（5 处，写人物性格的散文），人设文案里的破折号与
 * 「吐槽」是作品本身要的，不属于"说明"；给它开一条带例外的白名单，以后谁都能往例外里塞东西。
 * 界面那侧今天实测 214 条中文串、0 处违规，扩面不给现有代码加活，只拦以后新写的口语文案。
 */
class ModelWordingStyleGuardTest {
    @Test
    fun modelFacingProseStaysObjective() {
        val sources = guardedSources()
        assertTrue("定位不到 $GUARD_SOURCE_DIRS，这条守卫等于没跑", sources.isNotEmpty())

        val prose = sources.flatMap { file ->
            parseStringLiterals(file.readText())
                // 「吐槽预设」是唯一放行的例外，见 ROAST_PRESET_* 的说明。
                .filterNot { file.name == ROAST_PRESET_FILE && ROAST_COPY_WORD in it }
        }.filter { it.hasCjk() && it.length >= MIN_PROSE_LENGTH }
        assertTrue("只扫到 ${prose.size} 条中文说明，解析器八成没跑起来", prose.size >= MIN_PROSE_EXPECTED)

        val violations = prose.flatMap { text -> BANNED_TOKENS.mapNotNull { token -> if (token in text) token to text else null } }
        assertTrue(
            "说明里有 ${violations.size} 处不客观或内部写法（这些串会被原样转述给用户）：\n" +
                violations.joinToString("\n") { (token, text) -> "「$token」→ ${text.take(MAX_REPORT_CHARS)}" },
            violations.isEmpty(),
        )
    }

    /** 钉住两个目录各一条已知存在的说明，证明扫描器真的读到了正文而不是一堆空串。 */
    @Test
    fun scannerReadsRealDescriptions() {
        val agentProse = sourcesUnder(AGENT_SOURCE_DIR).flatMap { parseStringLiterals(it.readText()) }.filter { it.hasCjk() }
        assertTrue("扫描器读不到任何一条工具说明，上面的守卫就是假绿", agentProse.any { "核心记忆" in it })
        val uiProse = sourcesUnder(UI_SOURCE_DIR).flatMap { parseStringLiterals(it.readText()) }.filter { it.hasCjk() }
        assertTrue("界面目录一条都没扫到，扩面就是空的", uiProse.any { "子智能体" in it })
    }

    /**
     * 界面正文住在 `res` 各语言目录的 `strings.xml` 里，`.kt` 那边只剩 `stringResource(R.string.…)` 一个引用——
     * 上一轮把守卫扩到 `ui/` 时以为覆盖了界面，实际只覆盖了写在代码里的兜底串。
     * 2026-11-02 实测：`.kt` 面 0 违规的同时，简体中文资源里有 9 条口语说明（虚拟屏与审批那几组是我们自己加的）。
     */
    @Test
    fun localeResourceStringsStayObjective() {
        val entries = localeStringEntries()
        assertTrue("一条资源串都没读到，这条守卫等于没跑", entries.size >= MIN_RESOURCE_STRINGS)

        val prose = entries
            .filterNot { (key, _) -> key.startsWith(ROAST_PRESET_RES_PREFIX) }
            .filter { (_, value) -> value.hasCjk() && value.length >= MIN_PROSE_LENGTH }
        val violations =
            prose.flatMap { (key, value) ->
                BANNED_TOKENS.mapNotNull { token -> if (token in value) token to "$key = ${value.take(MAX_REPORT_CHARS)}" else null }
            }
        assertTrue(
            "界面正文里有 ${violations.size} 处不客观的写法（用户看到的原话就是这些串）：\n" +
                violations.joinToString("\n") { (token, text) -> "「$token」→ $text" },
            violations.isEmpty(),
        )
    }

    /** 反向对照：资源文件确实被读进来了，而不是路径拼错导致上面那条空跑。 */
    @Test
    fun localeResourceScannerReadsRealUiText() {
        val values = localeStringEntries().map { (_, value) -> value }
        assertTrue("资源扫描器没读到界面正文，上面的守卫就是假绿", values.any { "代理等待你的批准" in it })
    }

    /**
     * 内置技能的 `SKILL.md` 与它的目录清单同样是被原样喂给模型的说明，住在 `assets` 里，上面两条守卫都够不着。
     *
     * **`assets/catalog` 有意不扫**：那是社区技能目录的出厂快照，文案是别人写的；技能说明里的口语
     * 只能随下次快照更新换掉，不该由这条守卫去改第三方数据。跟 `data/` 里人设卡同一个理由。
     */
    @Test
    fun builtinSkillTextStaysObjective() {
        val files = builtinSkillFiles()
        assertTrue("读不到内置技能正文，这条守卫等于没跑", files.isNotEmpty())

        val text = files.map { it.readText() }
        assertTrue("技能正文一条都没读进来，这条守卫就是假绿", text.any { "仅在用户明确请求" in it })

        val violations =
            text.flatMap { body ->
                BANNED_TOKENS.mapNotNull { token ->
                    val line = body.lineSequence().firstOrNull { token in it }
                    if (line == null) null else token to line.trim().take(MAX_REPORT_CHARS)
                }
            }
        assertTrue(
            "内置技能说明里有 ${violations.size} 处不客观或内部写法（这些整篇会被喂给模型再转述出来）：\n" +
                violations.joinToString("\n") { (token, line) -> "「$token」→ $line" },
            violations.isEmpty(),
        )
    }

    private fun builtinSkillFiles(): List<File> {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, SKILL_ASSET_DIR).isDirectory) {
            dir = dir.parentFile
        }
        val root = dir?.let { File(it, SKILL_ASSET_DIR) } ?: return emptyList()
        return root.walkTopDown()
            .filter { it.isFile && (it.name.endsWith(".md") || it.name.endsWith(".json")) }
            .toList()
            .sortedBy { it.path }
    }

    private fun localeStringEntries(): List<Pair<String, String>> =
        localeResourceFiles().flatMap { file ->
            Regex("<string name=\"([^\"]+)\"([^>]*)>(.*?)</string>", RegexOption.DOT_MATCHES_ALL)
                .findAll(file.readText())
                .filter { "translatable=\"false\"" !in it.groupValues[2] }
                .map { it.groupValues[1] to it.groupValues[3] }
                .toList()
        }

    private fun localeResourceFiles(): List<File> {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, RES_SOURCE_DIR).isDirectory) {
            dir = dir.parentFile
        }
        val root = dir?.let { File(it, RES_SOURCE_DIR) } ?: return emptyList()
        return root
            .listFiles { f -> f.isDirectory && f.name.startsWith("values") }
            .orEmpty()
            .flatMap { it.listFiles { f -> f.isFile && f.name.endsWith(".xml") }.orEmpty().toList() }
            .sortedBy { it.path }
    }

    private fun guardedSources(): List<File> = GUARD_SOURCE_DIRS.flatMap { sourcesUnder(it) }

    private fun sourcesUnder(relativeDir: String): List<File> {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, relativeDir).isDirectory) {
            dir = dir.parentFile
        }
        val root = dir?.let { File(it, relativeDir) } ?: return emptyList()
        return root.walkTopDown().filter { it.isFile && it.name.endsWith(".kt") }.toList()
    }

    /** 去掉注释与字符串以外的部分，再把字符串字面量取出来；模板里的嵌套串按边界截断。 */
    private fun parseStringLiterals(source: String): List<String> {
        val out = mutableListOf<String>()
        var i = 0
        var state = STATE_CODE
        val buffer = StringBuilder()
        while (i < source.length) {
            val c = source[i]
            when (state) {
                STATE_CODE ->
                    when {
                        source.startsWith("//", i) -> {
                            val end = source.indexOf('\n', i)
                            i = if (end < 0) source.length else end
                        }
                        source.startsWith("/*", i) -> {
                            val end = source.indexOf("*/", i + 2)
                            i = if (end < 0) source.length else end + 2
                        }
                        source.startsWith(QUOTE, i) && source.startsWith(QUOTE.repeat(3), i) -> {
                            state = STATE_TRIPLE
                            buffer.setLength(0)
                            i += 3
                        }
                        c == '"' -> {
                            state = STATE_PLAIN
                            buffer.setLength(0)
                            i += 1
                        }
                        else -> i += 1
                    }
                STATE_PLAIN ->
                    when {
                        c == '\\' -> {
                            buffer.append(source, i, minOf(i + 2, source.length))
                            i += 2
                        }
                        c == '"' -> {
                            out += buffer.toString()
                            state = STATE_CODE
                            i += 1
                        }
                        c == '\n' -> state = STATE_CODE
                        else -> {
                            buffer.append(c)
                            i += 1
                        }
                    }
                STATE_TRIPLE ->
                    when {
                        c == '\\' -> {
                            buffer.append(source, i, minOf(i + 2, source.length))
                            i += 2
                        }
                        source.startsWith(QUOTE.repeat(3), i) -> {
                            out += buffer.toString()
                            state = STATE_CODE
                            i += 3
                        }
                        else -> {
                            buffer.append(c)
                            i += 1
                        }
                    }
            }
        }
        return out
    }

    private fun String.hasCjk() = any { it.code in CJK_RANGE }

    private companion object {
        const val AGENT_SOURCE_DIR = "app/src/main/kotlin/io/github/mangi/eta/agent"
        const val UI_SOURCE_DIR = "app/src/main/kotlin/io/github/mangi/eta/ui"
        const val RES_SOURCE_DIR = "app/src/main/res"
        const val SKILL_ASSET_DIR = "app/src/main/assets/builtin_skills"
        val GUARD_SOURCE_DIRS = listOf(AGENT_SOURCE_DIR, UI_SOURCE_DIR)
        const val MIN_PROSE_LENGTH = 8
        const val MIN_PROSE_EXPECTED = 2_500
        const val MIN_RESOURCE_STRINGS = 1_000
        const val MAX_REPORT_CHARS = 120
        val CJK_RANGE = 0x4E00..0x9FFF

        const val STATE_CODE = 0
        const val STATE_PLAIN = 1
        const val STATE_TRIPLE = 2
        const val QUOTE = "\""

        /**
         * 系统内部写法各有对应的 JSON 列或命令，出现在说明里就是把实现漏给转述。
         *
         * **`dumpsys` 这一类平台命令名不在名单里**（用户 2026-11-02 拍板）：上游 3.4.0 起，环境说明会点名
         * Android 自带的命令行能力，模型照抄就能干活，这属于能力清单而不是我们的内部状态；名单拦的是
         * 我们自己的实现细节（标志位、私有列名、内部账目），那些换谁读到都得先猜。
         */
        val INTERNAL = listOf(
            "pidof", "binder", "SecurityException", "Exception", "vStopped", "FLAG_", "exit-info", "账本",
        )

        /**
         * 口语与拟人写法。这些词一旦进了说明，模型就会原样念给用户听，而用户拿它干活时读到的是无关的描述。
         * 2026-11-01 整批清出去之后钉在这里：新写的句子撞上任何一条都要红。
         */
        val COLLOQUIAL = listOf(
            "——", "不许", "吐槽", "花钱", "吃掉", "这台机器", "这台手机自己", "那份记录", "压住", "等他", "自己拼",
            "这块屏", "那块屏", "屏里", "归他", "替他", "让他", "再说", "讲成", "疲于", "死了", "没人会",
            "绕经", "问一声", "混为一谈", "念给", "挤掉", "读不懂", "放不下", "那条门", "活路", "口子",
            "重跑", "说成", "当成全部", "撞上", "猜含义", "就看一眼", "别重复", "半截", "回给你",
            "你负责", "停在这里等你", "交到了", "接着做", "宁可不", "允许了", "这把", "一把",
            "新建一把", "要忘掉", "不能是空白", "那种情况", "丢了尾巴",

            "看着像", "要他", "看得见", "看不见", "白跑", "白等", "甩给", "掐断",
        )

        val BANNED_TOKENS = INTERNAL + COLLOQUIAL

        /**
         * 2026-11-15 他的原话：「吐槽不用改」。
         *
         * 吐槽预设是他点名要的风格文案，保留口语词；放行范围只限这一个预设的说明与
         * 字符串资源（`agent_prompt_preset_roast_*`），其余说明照旧一条不许有。
         */
        const val ROAST_PRESET_FILE = "AgentPromptPreset.kt"
        const val ROAST_PRESET_RES_PREFIX = "agent_prompt_preset_roast_"
        const val ROAST_COPY_WORD = "吐槽"
    }
}
