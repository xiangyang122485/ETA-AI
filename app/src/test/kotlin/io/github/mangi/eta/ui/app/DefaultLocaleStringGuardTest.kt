package io.github.mangi.eta.ui.app

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 英文（默认）资源面的三条底线。
 *
 * 1. **不许有只在中文目录里的条目**。这条原先写成"非中文系统会在运行时抛 `Resources.NotFoundException`"——
 *    2026-10-29 实测**推翻**了那个机制：把 `voice_no_speech` 从 `values/strings.xml` 改名（两个中文目录照旧都有它），
 *    `:app:compileDebugKotlin` 直接 `Unresolved reference 'voice_no_speech'`；再单独往 `values-b+zh+Hans` 插一条
 *    没有任何代码引用的 `probe_zh_only_key`，`compile_symbol_list` 与 `runtime_symbol_list` 两份 `R.txt` 里都不见它
 *    ——而 `merged_res/…values-b+zh+Hans.arsc.flat` 里在，说明值照样进了包、只是没有常量。
 *    所以在这套 AGP 上：**字符串只有 `values/` 里的名字才生成 `R.string` 常量**。被代码引用的中文专有条目编译期就断，
 *    没人引用的那条等于"这个语言有值、但没有任何入口"。守卫照留：它红的时候点名 key 和目录，比一屏
 *    `Unresolved reference` 好定位，而且管的正是编译期看不见的那一半。
 *    （对照组也测了：只在 `drawable-xxxhdpi/` 里的 `model_logo_*` 确实在 `R.txt` 里——别把这条读成"所有非默认目录都不生成常量"，
 *    我只验了字符串。）
 *    2026-10-29 首跑：两个中文目录与默认目录的条目集**完全相同**（各 1639 条，双向差 0）。
 *    **判这件事必须扫整个 `values/` 目录，不能只比 `values/strings.xml`**：
 *    `browser_clear_shared_data` 那三条的英文默认值在 `values/browser_sessions.xml` 里，
 *    只比 `strings.xml` 会把它们误判成"只有中文、英文系统会崩"，照着这个结论往
 *    `values/strings.xml` 补就是 `mergeDebugResources` 报 Duplicate resources（这次就是这么撞上去的）。
 *    同一个 key 的默认值只能有一个家，补之前先 `grep` 整个目录。
 * 2. **默认目录里不许留中文值**（#116）。2026-10-29 实测 182 条（`values/strings.xml` 的 1639 条里），
 *    全部补成英文后归零；这条从"钉住实测条数"改成"钉住零"——再写一条中文默认值就会红，
 *    红的时候点名是哪几条，别再回头数总数。
 * 3. **`androidResources.localeFilters` 必须把磁盘上每一个语言目录都列进去**。
 *    实测（2026-10-29）：把 `app/build.gradle.kts:113` 里的 `"b+zh+Hans"` 删掉之后
 *    `:app:processDebugResources` 仍然 **BUILD SUCCESSFUL**、一行警告都没有，而 `aapt2 dump resources` 读链接结果，
 *    `(b+zh+Hans)` 从 1661 条掉到 **0** 条——简体中文整块从包里没了。
 *    这条和第 2 条是相乘的：#116 之前默认目录里全是中文值，掉出去还能退回中文；默认面补成英文之后，
 *    掉出去就是他的整个界面变英文，而打包不报错、装机前看不出来。
 */
class DefaultLocaleStringGuardTest {

    @Test
    fun everyChineseLocaleEntryHasADefaultValue() {
        val defaults = entriesAt("values")
        assertTrue("默认资源目录读不出条目，这条守卫等于没跑", defaults.isNotEmpty())
        val missing =
            listOf("values-b+zh+Hans", "values-b+zh+Hant")
                .flatMap { dir ->
                    val present = entriesAt(dir)
                    (present.keys - defaults.keys).map { "$dir/$it" }
                }
                .sorted()
        assertTrue(
            "只在中文目录里有的条目（没有 R.string 常量：被代码引用就编译不过，没引用就等于这个语言白写）：\n" +
                missing.joinToString("\n"),
            missing.isEmpty(),
        )
    }

    @Test
    fun defaultFileHoldsNoChineseValues() {
        val offenders = entriesAt("values").filter { (_, value) -> value.any { it in '\u4e00'..'\u9fff' } }
        assertTrue(
            "默认（英文）目录里留着中文值，非中文系统就会原样拿到中文：\n" +
                offenders.entries.joinToString("\n") { (key, value) -> "$key = ${value.take(60)}" },
            offenders.isEmpty(),
        )
    }

    @Test
    fun everyLocaleDirectoryIsDeclaredInLocaleFilters() {
        val filters = localeFiltersFromBuildScript()
        assertTrue("build.gradle.kts 里读不到 localeFilters，这条守卫等于没跑", filters.isNotEmpty())
        // 限定符里只有语言部分进 localeFilters；非语言目录按名字白名单放过。
        // 现在磁盘上只有 b+ 这一种语言写法，所以后缀原样比对即可；以后若加了 values-zh-rCN 这种旧式限定符，
        // 先实测 AGP 认哪个 token 再改判据，别猜。
        val nonLocaleQualifiers = setOf("night")
        val unlisted =
            resRoot()
                .listFiles { f -> f.isDirectory }
                .orEmpty()
                .map { it.name }
                .filter { it.startsWith("values-") }
                .map { it.removePrefix("values-") }
                .filter { it !in nonLocaleQualifiers }
                .filterNot { it in filters }
                .sorted()
        assertTrue(
            "这些语言目录没被 localeFilters 列进去，打包会整块丢掉该语言而构建不报错（已实测：删掉 b+zh+Hans 后 BUILD SUCCESSFUL、" +
                "(b+zh+Hans) 条目 1661→0）：\n${unlisted.joinToString("\n")}\nlocaleFilters 现在是：$filters",
            unlisted.isEmpty(),
        )
    }

    private fun localeFiltersFromBuildScript(): Set<String> {
        var dir: File? = resRoot().parentFile // src/main -> src -> app 往上找
        while (dir != null) {
            val script = File(dir, "build.gradle.kts")
            if (script.isFile) {
                return Regex("""localeFilters\s*\+=[^{]*?listOf\(([^)]*)\)""")
                    .find(script.readText())
                    ?.groupValues?.get(1)
                    ?.let { quoted -> Regex("\"([^\"]+)\"").findAll(quoted).map { it.groupValues[1] }.toSet() }
                    .orEmpty()
            }
            dir = dir.parentFile
        }
        error("找不到 build.gradle.kts")
    }

    private fun entriesAt(dir: String): Map<String, String> {
        val root = resRoot()
        return File(root, dir)
            .listFiles { f -> f.isFile && f.extension == "xml" }
            .orEmpty()
            .flatMap { file ->
                Regex("<string name=\"([^\"]+)\"([^>]*)>(.*?)</string>", RegexOption.DOT_MATCHES_ALL)
                    .findAll(file.readText())
                    .filter { "translatable=\"false\"" !in it.groupValues[2] }
                    .map { it.groupValues[1] to it.groupValues[3] }
                    .toList()
            }
            .toMap()
    }

    private fun resRoot(): File {
        var base: File? = File("").absoluteFile
        while (base != null) {
            val candidate = File(base, "src/main/res")
            if (candidate.isDirectory) return candidate
            val nested = File(base, "app/src/main/res")
            if (nested.isDirectory) return nested
            base = base.parentFile
        }
        error("找不到 src/main/res")
    }
}
