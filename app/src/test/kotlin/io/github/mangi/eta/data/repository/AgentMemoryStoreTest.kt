package io.github.mangi.eta.data.repository

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AgentMemoryStoreTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun utf8LimitIsMeasuredInBytesAndFailedWritePreservesOldFile() {
        val store = store()
        val original = store.replaceAll("安全内容")

        assertEquals(12, original.byteSize)
        assertThrows(AgentMemoryException::class.java) {
            store.replaceAll("a".repeat(AgentMemoryStore.MAX_FILE_BYTES + 1))
        }

        assertEquals(original, store.snapshot())
        assertEquals(
            AgentMemoryStore.MAX_FILE_BYTES,
            store.replaceAll("a".repeat(AgentMemoryStore.MAX_FILE_BYTES)).byteSize,
        )
    }

    @Test
    fun supportsPagingCaseInsensitiveSearchAndLineMetadata() {
        val store = store()
        store.replaceAll("# 核心记忆\n喜欢 Kotlin\n## 项目\nEta Agent\n其他")

        val page = store.read(startLine = 3, maxChars = 20)
        assertEquals(3, page.startLine)
        assertTrue(page.content.startsWith("3: ## 项目"))
        assertTrue(page.hasMore)

        val search = store.read(query = "eta agent", maxChars = 200)
        assertEquals(1, search.matchedLines)
        assertTrue(search.content.contains("4: Eta Agent"))
        assertTrue(search.content.contains("3: ## 项目"))
        assertTrue(search.content.contains("5: 其他"))
        assertFalse(search.hasMore)
    }

    @Test
    fun mutationsAreAtomicRevisionCheckedAndCanDeleteOrClear() {
        val store = store()
        val initial = store.replaceAll("# 核心记忆\n旧偏好\n## 项目\n旧项目")

        val replaced = store.mutate(
            AgentMemoryMutation.ReplaceRange(
                revision = initial.revision,
                startLine = 2,
                endLine = 2,
                content = "新偏好",
            ),
        ) as AgentMemoryWriteResult.Success
        assertEquals("# 核心记忆\n新偏好\n## 项目\n旧项目", replaced.snapshot.content)

        val conflict = store.mutate(
            AgentMemoryMutation.Append(initial.revision, "## 冲突追加"),
        ) as AgentMemoryWriteResult.Conflict
        assertEquals(replaced.snapshot.revision, conflict.snapshot.revision)
        assertFalse(store.snapshot().content.contains("冲突追加"))

        val appended = store.mutate(
            AgentMemoryMutation.Append(replaced.snapshot.revision, "## 新章节\n内容"),
        ) as AgentMemoryWriteResult.Success
        val deleted = store.mutate(
            AgentMemoryMutation.ReplaceRange(
                revision = appended.snapshot.revision,
                startLine = 4,
                endLine = 4,
                content = "",
            ),
        ) as AgentMemoryWriteResult.Success
        assertFalse(deleted.snapshot.content.contains("旧项目"))

        val cleared = store.mutate(
            AgentMemoryMutation.Clear(deleted.snapshot.revision),
        ) as AgentMemoryWriteResult.Success
        assertEquals("", cleared.snapshot.content)
        assertEquals(0, cleared.snapshot.byteSize)
        assertEquals(0, cleared.snapshot.lineCount)
    }

    @Test
    fun longLineIsPagedWithCharacterCursorInsteadOfBeingCut() {
        val store = store()
        val line = (1..1_000).joinToString("") { (it % 10).toString() }
        store.replaceAll(line)

        val reassembled = StringBuilder()
        var startChar = 0
        var pages = 0
        while (true) {
            val page = store.read(startLine = 1, maxChars = 120, startChar = startChar)
            assertTrue(page.content.startsWith("1: "))
            reassembled.append(page.content.removePrefix("1: "))
            pages++
            if (!page.hasMore) {
                assertFalse(page.lineTruncated)
                break
            }
            assertTrue(page.lineTruncated)
            assertEquals(1, page.nextStartLine)
            assertTrue(page.nextStartChar > startChar)
            startChar = page.nextStartChar
            assertTrue(pages < 100)
        }

        assertEquals(line, reassembled.toString())
        assertTrue(pages > 1)
    }

    @Test
    fun searchResultsResumeFromTheReportedNextStartLine() {
        val store = store()
        val lines = (1..60).map { index ->
            if (index % 20 == 0) "命中条目 $index" else "普通内容 $index"
        }
        store.replaceAll(lines.joinToString("\n"))

        val first = store.read(query = "命中", maxChars = 40)
        assertTrue(first.hasMore)
        val cursor = requireNotNull(first.nextStartLine)
        assertTrue(cursor > requireNotNull(first.startLine))

        val second = store.read(query = "命中", startLine = cursor, maxChars = 40)
        assertTrue(requireNotNull(second.startLine) >= cursor)
        assertTrue(second.content.contains("40: 命中条目 40"))
        assertFalse(second.content.contains("20: 命中条目 20"))
    }

    @Test
    fun longMatchedLineIsNamedInsteadOfCutMidFact() {
        val store = store()
        val longLine = "开头" + "x".repeat(300) + "命中" + "y".repeat(300)
        store.replaceAll("# 核心记忆\n$longLine\n尾行")

        val result = store.read(query = "命中", maxChars = 80)

        assertEquals(1, result.matchedLines)
        assertEquals(listOf(2), result.skippedLongLines)
        assertFalse(result.content.contains("xxxx"))
        assertTrue(result.content.contains("1: # 核心记忆"))
        assertTrue(result.content.contains("3: 尾行"))
        assertFalse(result.hasMore)
    }

    private fun store(): AgentMemoryStore = AgentMemoryStore(temporaryFolder.newFolder())
}
