package io.github.mangi.eta.agent.memory

import io.github.mangi.eta.data.repository.AgentMemoryException
import io.github.mangi.eta.data.repository.AgentMemorySnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentMemoryContextBuilderTest {
    @Test
    fun coreBudgetTracksWindowWithSafeUnknownFallback() {
        assertEquals(8_000, AgentMemoryContextBuilder.coreBudgetChars(null))
        assertEquals(8_000, AgentMemoryContextBuilder.coreBudgetChars(128_000))
        assertEquals(16_000, AgentMemoryContextBuilder.coreBudgetChars(256_000))
        assertEquals(32_000, AgentMemoryContextBuilder.coreBudgetChars(1_000_000))
        assertEquals(4_000, AgentMemoryContextBuilder.coreBudgetChars(16_000))
    }

    @Test
    fun injectsOnlyCoreSectionAndBoundedHeadingIndex() {
        val content = "# 核心记忆\n长期偏好\n## 关系\n家人\n# 详细背景\n不应自动注入"
        val context = AgentMemoryContextBuilder.build(snapshot(content), 128_000)

        assertEquals("# 核心记忆\n长期偏好\n## 关系\n家人", context.coreContent)
        assertFalse(context.coreContent.contains("不应自动注入"))
        assertEquals("# 核心记忆\n## 关系\n# 详细背景", context.headingIndex)
        assertFalse(context.coreTruncated)
    }

    @Test
    fun oversizedCoreIsTruncatedWithoutDroppingRevision() {
        val content = "# 核心记忆\n" + "a".repeat(10_000)
        val snapshot = snapshot(content)
        val context = AgentMemoryContextBuilder.build(snapshot, null)

        assertEquals(8_000, context.coreContent.length)
        assertTrue(context.coreTruncated)
        assertEquals(snapshot.revision, context.revision)
    }

    @Test
    fun detailsWithoutCoreHeadingAreIndexedButNotAutomaticallyInjected() {
        val context = AgentMemoryContextBuilder.build(
            snapshot("# 项目\n只应按需读取的细节"),
            256_000,
        )

        assertEquals("", context.coreContent)
        assertEquals("# 项目", context.headingIndex)
    }

    @Test
    fun oversizedHeadingIndexIsFlaggedWithWholeLinesOnly() {
        val allHeadings = listOf("# 核心记忆") + (1..400).map { "## 第${it}节-${"标题".repeat(6)}" }
        val context = AgentMemoryContextBuilder.build(
            snapshot(allHeadings.joinToString("\n") + "\n正文"),
            null,
        )

        assertTrue(context.headingIndexTruncated)
        assertTrue(context.headingIndex.length <= 4_000)
        val kept = context.headingIndex.lines()
        assertTrue(kept.size < allHeadings.size)
        assertTrue(allHeadings.containsAll(kept))
    }

    @Test
    fun oversizedCoreIsCutOnAWholeLineInsteadOfMidFact() {
        val facts = (1..600).map { "第${it}条：长期偏好条目，内容占位。" }
        val context = AgentMemoryContextBuilder.build(
            snapshot("# 核心记忆\n" + facts.joinToString("\n")),
            null,
        )

        assertTrue(context.coreTruncated)
        assertTrue(context.coreContent.length <= 8_000)
        val kept = context.coreContent.lines()
        assertTrue(kept.last() in facts)
        assertTrue(facts.containsAll(kept.drop(1)))
    }

    /**
     * 读记忆文件失败时，不许折成"空记忆"。
     *
     * 折成 `empty()` 会给出一份空正文加空文件的 SHA 当 revision：模型照那个 revision 写回，
     * 磁盘上已有的正文整份没了，而回执说写入成功。这里只要求把"本轮没读到"带出去。
     */
    @Test
    fun unavailableKeepsTheFailureSeparateFromAnActuallyEmptyFile() {
        val context = AgentMemoryContextBuilder.unavailable(
            contextWindow = 128_000,
            reason = "记忆文件未载入（记忆文件超过上限）",
        )

        assertTrue("记忆层仍然开着，取和写都要能用：$context", context.enabled)
        assertEquals("没有可信内容就不许报 revision：" + context.revision, "", context.revision)
        assertEquals("", context.coreContent)
        assertEquals("读取失败不代表预算消失", 8_000, context.coreBudgetChars)
        assertEquals("记忆文件未载入（记忆文件超过上限）", context.readFailure)

        val empty = AgentMemoryContextBuilder.empty(contextWindow = 128_000)
        assertFalse("真的空文件与读不到不是同一件事", empty.readFailure != null)
        assertTrue("真的空文件才有可信的空 revision：" + empty.revision, empty.revision.isNotEmpty())
    }

    /** 未知异常的类型和 message 都不属于模型可读说明，只进日志。 */
    @Test
    fun failureReasonKeepsOnlyTheDocumentedFactAndNeverAnExceptionIdentity() {
        val documented = AgentMemoryException("MEMORY_TOO_LARGE", "记忆文件超过上限")

        val reason = AgentMemoryContextBuilder.readFailureReason(documented)
        assertTrue(reason.contains("记忆文件超过上限"))
        assertFalse("不许把错误码塞给模型：" + reason, reason.contains("MEMORY_TOO_LARGE"))

        val unknown = AgentMemoryContextBuilder.readFailureReason(IllegalStateException("internal-detail"))
        assertEquals("记忆文件未载入（本轮读取记忆文件时发生错误）", unknown)
        for (leak in listOf("IllegalStateException", "internal-detail", "Exception")) {
            assertFalse("未知异常不该带出$leak：$unknown", unknown.contains(leak))
        }
    }

    private fun snapshot(content: String): AgentMemorySnapshot = AgentMemorySnapshot(
        content = content,
        revision = "a".repeat(64),
        byteSize = content.toByteArray(Charsets.UTF_8).size,
        lineCount = content.lines().size,
    )
}
