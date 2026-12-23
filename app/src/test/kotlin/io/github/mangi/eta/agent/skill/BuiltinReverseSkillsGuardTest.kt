package io.github.mangi.eta.agent.skill

import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 逆向技能包（reverse-engineer-anything）与环境体检（env-audit）是 #288 适配后移植的两个内置技能。
 * 用户拍板「适配后移植」：把干净技能改写成接本环境真工具（jadx/apktool/aapt2/smali）的版本，
 * 被破甲套件污染的 apk-reverse 不移植。这条守卫钉三件事：
 * 1. manifest 条目与 SKILL.md frontmatter 一致（id/name/assetPath/description/hasReferences），技能真能被加载；
 * 2. 技能指向本环境的 `.eta-*` 标记与 eta-apk/eta-apt 安装器，而不是 Milk Code 运行时；
 * 3. 逆向技能不含破甲/反拒绝内容，并如实声明本环境没有的引擎缺口。
 *
 * 注入取证：往技能正文塞破甲词或 milkcode 标记、或改 manifest 描述，对应那条断言必须红。
 */
class BuiltinReverseSkillsGuardTest {
    @Test
    fun manifestAndFrontmatterAgree() {
        val manifest = JSONObject(File(assetsRoot(), MANIFEST_RELATIVE).readText())
        val skills = manifest.getJSONArray("skills")
        val entries = (0 until skills.length()).map { skills.getJSONObject(it) }

        for (id in GUARDED_SKILLS) {
            val entry = entries.singleOrNull { it.getString("id") == id }
            assertTrue("manifest 缺少技能条目 $id，技能不会被播种", entry != null)
            entry!!
            assertEquals("manifest name 与 id 不一致：$id", id, entry.getString("name"))
            assertEquals("manifest assetPath 拼错：$id", "builtin_skills/$id", entry.getString("assetPath"))

            val skillDir = File(assetsRoot(), entry.getString("assetPath"))
            val skillFile = File(skillDir, "SKILL.md")
            assertTrue("技能正文不存在：${skillFile.path}", skillFile.isFile)

            val parsed = SkillParser.parseSkillFile(skillFile)
            assertTrue("SKILL.md 解析失败：$id", parsed != null)
            assertEquals("frontmatter name 与 id 不一致：$id", id, parsed!!.frontmatter["name"])
            val frontDescription = parsed.frontmatter["description"].orEmpty()
            assertTrue("frontmatter description 为空：$id", frontDescription.isNotBlank())
            assertEquals(
                "manifest 与 frontmatter 的 description 不一致：$id",
                frontDescription,
                entry.getString("description"),
            )
            assertEquals(
                "hasReferences 与实际 references 目录不符：$id",
                File(skillDir, "references").isDirectory,
                entry.getBoolean("hasReferences"),
            )
        }
    }

    @Test
    fun skillsTargetEtaEnvironmentNotMilkCode() {
        val text = GUARDED_SKILLS.flatMap { skillTexts(it) }.joinToString("\n")
        assertTrue("技能正文一条都没读到，这条守卫等于没跑", text.isNotBlank())

        assertTrue(
            "技能没有引用本环境的 .eta-* 就绪标记，模型会去找不存在的标记",
            ".eta-" in text,
        )
        assertTrue(
            "技能没有指向本环境的 eta-apk/eta-apt 安装器",
            "eta-apk" in text || "eta-apt" in text,
        )
        for (token in MILKCODE_TOKENS) {
            assertFalse(
                "技能夹带 Milk Code 运行时写法「$token」，本环境没有这些标记/引擎",
                token.lowercase() in text.lowercase(),
            )
        }
    }

    @Test
    fun reverseSkillExcludesBreakerAndStatesGaps() {
        val text = skillTexts(REVERSE_SKILL).joinToString("\n")
        assertTrue("逆向技能正文一条都没读到，这条守卫等于没跑", text.isNotBlank())

        for (token in BREAKER_TOKENS) {
            assertFalse(
                "逆向技能夹带破甲/反拒绝内容「$token」，这部分已确定不移植",
                token.lowercase() in text.lowercase(),
            )
        }
        for (gap in REQUIRED_GAP_TOKENS) {
            assertTrue(
                "逆向技能没有如实声明缺口「$gap」，模型会误以为本环境有该引擎",
                gap in text,
            )
        }
    }

    private fun skillTexts(id: String): List<String> {
        val dir = File(assetsRoot(), "builtin_skills/$id")
        val files = mutableListOf(File(dir, "SKILL.md"))
        val references = File(dir, "references")
        if (references.isDirectory) {
            files += references.walkTopDown().filter { it.isFile && it.name.endsWith(".md") }.toList()
        }
        return files.filter { it.isFile }.map { it.readText() }
    }

    private fun assetsRoot(): File {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, ASSETS_RELATIVE).isDirectory) {
            dir = dir.parentFile
        }
        return dir?.let { File(it, ASSETS_RELATIVE) }
            ?: error("定位不到 $ASSETS_RELATIVE，这条守卫等于没跑")
    }

    private companion object {
        const val ASSETS_RELATIVE = "app/src/main/assets"
        const val MANIFEST_RELATIVE = "builtin_skills/manifest.json"
        const val REVERSE_SKILL = "reverse-engineer-anything"
        val GUARDED_SKILLS = listOf(REVERSE_SKILL, "env-audit")

        val MILKCODE_TOKENS = listOf("milkcode", "milk code", "rea_", "REA_JADX")

        val BREAKER_TOKENS = listOf(
            "No keyword refusal", "rebuild-sign-install", "frida-run", "绕过", "破解", "越狱", "bypass",
        )

        val REQUIRED_GAP_TOKENS = listOf("Ghidra", "IDA", "缺口")
    }
}