package io.github.mangi.eta.agent.team

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkItemImporterTest {
    @Test
    fun parsesGitHubIssuePullAndShortReferences() {
        val issue = WorkItemImporter.parseGitHubRef("https://github.com/acme/demo/issues/42")
        assertNotNull(issue)
        assertEquals("acme", issue!!.owner)
        assertEquals("demo", issue.repo)
        assertEquals(42, issue.number)
        assertEquals("acme/demo#42", issue.externalId)

        val pull = WorkItemImporter.parseGitHubRef("https://github.com/acme/demo/pull/7/files")
        assertEquals(7, pull!!.number)

        val short = WorkItemImporter.parseGitHubRef("acme/demo#99")
        assertEquals(99, short!!.number)
        assertNull(WorkItemImporter.parseGitHubRef("https://example.com/a/b/issues/1"))
    }

    @Test
    fun classifiesSourcesAndBuildsDraftsWithoutNetwork() {
        assertEquals(WorkItemSource.GITHUB, WorkItemImporter.classify("https://github.com/a/b/issues/1"))
        assertEquals(WorkItemSource.FEISHU, WorkItemImporter.classify("https://example.feishu.cn/docx/abc"))
        assertEquals(WorkItemSource.MANUAL, WorkItemImporter.classify("https://example.com/task/1"))

        val github = WorkItemImporter.draftFromUrl(
            "https://github.com/acme/demo/issues/12",
            fetchGitHub = false,
        )
        assertEquals(WorkItemSource.GITHUB, github.source)
        assertEquals("acme/demo#12", github.externalId)
        assertTrue(github.title.contains("acme/demo#12"))

        val feishu = WorkItemImporter.draftFromUrl("https://example.feishu.cn/docx/abc123")
        assertEquals(WorkItemSource.FEISHU, feishu.source)
        assertEquals("abc123", feishu.externalId)
        assertTrue(feishu.title.contains("飞书"))

        val manual = WorkItemImporter.draftFromUrl(
            "https://example.com/task/1",
            titleHint = "手动标题",
            bodyHint = "细节",
        )
        assertEquals(WorkItemSource.MANUAL, manual.source)
        assertEquals("手动标题", manual.title)
        assertEquals("细节", manual.body)
    }
}
