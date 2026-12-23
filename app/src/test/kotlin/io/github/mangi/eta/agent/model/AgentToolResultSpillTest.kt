package io.github.mangi.eta.agent.model

import io.github.mangi.eta.agent.model.provider.AgentModelClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** P1-4：工具结果统一预算、落盘与敏感结果保护。 */
class AgentToolResultSpillTest {
    private val call = AgentModelClient.ToolCall(
        id = "call-1",
        name = "web_fetch",
        argumentsJson = "{}",
    )

    @Test
    fun withinBudgetPassesThroughWithoutWriting() {
        val root = tempDir()
        try {
            val content = "ok"
            val result = ToolResultSpill(root, "run-1", maxChars = 100).apply(call, toolResult(content))

            assertEquals(content, result.content)
            assertFalse("未超限不应落盘", File(root, "run-1").exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun oversizedResultKeepsHeadTailAndSpillsFullText() {
        val root = tempDir()
        try {
            val head = "HEAD-"
            val tail = "-TAIL"
            val content = head + "x".repeat(1000) + tail
            val result = ToolResultSpill(root, "run-1", maxChars = 100).apply(call, toolResult(content))

            assertTrue("头部要保留", result.content.startsWith("HEAD-"))
            assertTrue("尾部要保留", result.content.endsWith("-TAIL"))
            assertTrue("正文要显著短于原文", result.content.length < content.length)
            assertTrue("说明里要有省略提示", result.content.contains("工具结果过长"))

            val file = File(root, "run-1/call-1.txt")
            assertTrue("完整结果要落盘", file.isFile)
            assertEquals("落盘内容与原文一致", content, file.readText())
            assertTrue("说明里要给出完整路径", result.content.contains(file.absolutePath))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun sensitiveResultIsTruncatedButNeverWrittenToDisk() {
        val root = tempDir()
        try {
            val content = "敏感-" + "x".repeat(200) + "-结尾"
            val result = ToolResultSpill(root, "run-1", maxChars = 100)
                .apply(call, toolResult(content).copy(sensitive = true))

            assertTrue(result.content.length < content.length)
            assertTrue(result.content.contains("敏感结果不落盘"))
            assertFalse("敏感结果不得落盘", File(root, "run-1").exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun privateAtRestToolIsNotWrittenEvenWithoutSensitiveFlag() {
        val root = tempDir()
        try {
            val content = "日志-" + "x".repeat(200) + "-结尾"
            val result = ToolResultSpill(root, "run-1", maxChars = 100).apply(
                call.copy(name = "get_logcat"),
                toolResult(content),
            )

            assertTrue(result.content.length < content.length)
            assertTrue(result.content.contains("敏感结果不落盘"))
            assertFalse("private-at-rest 工具不得落盘", File(root, "run-1").exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun oversizedPersistIsCappedAndMarkerSaysSo() {
        val root = tempDir()
        try {
            val content = "HEAD-" + "x".repeat(5_000) + "-TAIL"
            val result = ToolResultSpill(root, "run-1", maxChars = 100, maxPersistChars = 1_000)
                .apply(call, toolResult(content))

            val file = File(root, "run-1/call-1.txt")
            assertTrue(file.isFile)
            assertEquals("落盘必须停在配额上", 1_000, file.readText().length)
            assertTrue("说明必须照实写只保存了一段", result.content.contains("已保存前 1000 字符"))
            assertFalse("不能声称完整内容已保存", result.content.contains("完整内容已保存到"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun staleRunDirectoriesArePrunedOnFirstSpill() {
        val root = tempDir()
        try {
            val old = System.currentTimeMillis() - 30L * 24 * 60 * 60 * 1_000
            val stale = File(root, "old-run").apply { mkdirs() }
            File(stale, "call-9.txt").apply {
                writeText("old")
                assertTrue(setLastModified(old))
            }
            assertTrue(stale.setLastModified(old))
            val fresh = File(root, "recent-run").apply { mkdirs() }
            File(fresh, "call-8.txt").writeText("recent")

            ToolResultSpill(root, "run-1", maxChars = 100).apply(call, toolResult("x".repeat(200)))

            assertFalse("超过保留期的目录要清掉", stale.exists())
            assertTrue("未过期的目录要保留", fresh.exists())
            assertTrue(File(root, "run-1/call-1.txt").isFile)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun withoutRootStillTruncatesAndHint() {
        val content = "HEAD-" + "x".repeat(200) + "-TAIL"
        val result = ToolResultSpill(null, "run-1", maxChars = 100).apply(call, toolResult(content))

        assertTrue(result.content.startsWith("HEAD-"))
        assertTrue(result.content.endsWith("-TAIL"))
        assertTrue(result.content.contains("缩小查询范围"))
        assertFalse("没有落盘根目录时不能出现路径提示", result.content.contains("已保存到"))
    }

    @Test
    fun cutPointsDoNotSplitSurrogatePairs() {
        val content = "A" + "\uD83D\uDE00".repeat(200) + "Z"
        val result = ToolResultSpill(null, "run-1", maxChars = 101).apply(call, toolResult(content))

        assertFalse("不能留下孤立代理项", hasUnpairedSurrogate(result.content))
    }

    @Test
    fun pathTraversalSegmentsStayInsideRoot() {
        val root = tempDir()
        try {
            val content = "x".repeat(200)
            ToolResultSpill(root, "../../etc", maxChars = 100)
                .apply(call.copy(id = "../../passwd"), toolResult(content))

            val files = root.walkTopDown().filter { it.isFile }.toList()
            assertEquals("只应产生一个文件", 1, files.size)
            val canonical = files.single().canonicalPath
            assertTrue(
                "落盘位置不能越出根目录：$canonical",
                canonical.startsWith(root.canonicalPath + File.separator),
            )
        } finally {
            root.deleteRecursively()
        }
    }

    private fun tempDir(): File = Files.createTempDirectory("eta-tool-results").toFile()

    private fun toolResult(content: String): AgentModelClient.ToolResult =
        AgentModelClient.ToolResult(content = content)

    private fun hasUnpairedSurrogate(text: String): Boolean {
        var index = 0
        while (index < text.length) {
            val char = text[index]
            when {
                Character.isHighSurrogate(char) -> {
                    if (index + 1 >= text.length || !Character.isLowSurrogate(text[index + 1])) return true
                    index += 2
                }
                Character.isLowSurrogate(char) -> return true
                else -> index += 1
            }
        }
        return false
    }
}
