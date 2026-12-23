package io.github.mangi.eta.ui.app

import io.github.mangi.eta.agent.memory.MemoryResourceType
import io.github.mangi.eta.ui.model.AgentMemoryUiState
import io.github.mangi.eta.ui.model.MemoryResourceUi
import io.github.mangi.eta.ui.model.mergeCurated
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 核心记忆与资源列表是两条独立回执，谁后到都要保住另一条。
 *
 * 曾经 `refreshMemory()` 在核心记忆读完后直接构造一份新的 `AgentMemoryUiState`，把先一步加载好的
 * 资源列表清空：磁盘上明明有记录，页面却显示「已保存 0 条」。这里一半钉合并函数的行为，一半钉
 * 调用点确实走的是合并而不是重建。
 */
class AgentMemoryResourceStateGuardTest {

    @Test
    fun mergingCuratedContentKeepsLoadedResources() {
        val loaded = AgentMemoryUiState(
            isLoading = true,
            resources = listOf(resource(id = "r1", pending = false)),
            pendingResources = listOf(resource(id = "p1", pending = true)),
            resourceBytes = 4096,
            resourcesLoading = true,
            isSaving = true,
            overwriteArmed = true,
            notice = "已有提示",
        )

        val merged = loaded.mergeCurated(
            enabled = false,
            draft = "# 核心记忆",
            savedContent = "# 核心记忆",
            draftBytes = 18,
            coreBudgetChars = 6_400,
            loadedRevision = "rev-1",
        )

        assertEquals(listOf("r1"), merged.resources.map { it.id })
        assertEquals(listOf("p1"), merged.pendingResources.map { it.id })
        assertEquals(4096L, merged.resourceBytes)
        assertTrue("资源还在读的时候不能被标成读完", merged.resourcesLoading)
        assertEquals("rev-1", merged.loadedRevision)
        assertEquals(6_400, merged.coreBudgetChars)
        assertFalse(merged.isSaving)
        assertFalse(merged.overwriteArmed)
        assertEquals("已有提示", merged.notice)
    }

    @Test
    fun refreshMemoryMergesInsteadOfRebuildingTheState() {
        val source = withoutComments(moduleSource(STORE_SOURCE))
        val body = functionBody(source, "refreshMemory")
        assertTrue("读不到 refreshMemory()，这条守卫等于没跑", body != null)
        val text = requireNotNull(body)
        assertTrue(
            "refreshMemory() 里又出现了整份新建的 AgentMemoryUiState：资源列表是另一条异步回执，" +
                "重建会把已经读到的资源清空\n" + text.take(MAX_REPORT_CHARS),
            "AgentMemoryUiState(" !in text,
        )
        assertTrue(
            "refreshMemory() 没有走 mergeCurated()，核心记忆与资源列表的合并语义等于没接上",
            "mergeCurated(" in text,
        )
    }

    private fun resource(id: String, pending: Boolean) = MemoryResourceUi(
        id = id,
        type = MemoryResourceType.Link,
        title = "example.com/$id",
        reason = "测试用途",
        link = "https://example.com/$id",
        pending = pending,
        missing = false,
        sizeBytes = null,
        createdAtMillis = 1L,
    )

    private fun functionBody(source: String, name: String): String? {
        val start = source.indexOf("fun $name(")
        if (start < 0) return null
        val brace = source.indexOf('{', source.indexOf(')', start))
        if (brace < 0) return null
        var depth = 0
        var index = brace
        while (index < source.length) {
            when (source[index]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return source.substring(brace, index + 1)
                }
            }
            index++
        }
        return null
    }

    private fun moduleSource(relativePath: String): String {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, relativePath).isFile) {
            dir = dir.parentFile
        }
        return dir?.let { File(it, relativePath).readText() }
            ?: error("定位不到 $relativePath，这条守卫等于没跑")
    }

    private fun withoutComments(source: String): String {
        val out = StringBuilder(source.length)
        var index = 0
        var inString = false
        var inLineComment = false
        var inBlockComment = false
        while (index < source.length) {
            val current = source[index]
            val next = source.getOrNull(index + 1)
            when {
                inLineComment -> if (current == '\n') { inLineComment = false; out.append(current) } else Unit
                inBlockComment -> if (current == '*' && next == '/') { inBlockComment = false; index++ } else Unit
                inString -> {
                    out.append(current)
                    if (current == '\\') {
                        source.getOrNull(index + 1)?.let { out.append(it); index++ }
                    } else if (current == '"') {
                        inString = false
                    }
                }
                current == '/' && next == '/' -> { inLineComment = true; index++ }
                current == '/' && next == '*' -> { inBlockComment = true; index++ }
                current == '"' -> { inString = true; out.append(current) }
                else -> out.append(current)
            }
            index++
        }
        return out.toString()
    }

    private companion object {
        const val STORE_SOURCE = "src/main/kotlin/io/github/mangi/eta/ui/state/AgentMemoryStore.kt"
        const val MAX_REPORT_CHARS = 400
    }
}
