package io.github.mangi.eta.agent.team

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TeamTaskBoardTest {
    @Test
    fun dependencyBlocksClaimUntilPrerequisiteCompletes() {
        var board = TeamTaskBoard()
        var result: TeamActionResult
        board = board.create("调研", "收集资料", emptyList(), listOf("docs/research.md"), null, "lead", 1L).also { result = it.second }.first
        val first = result.task!!
        board = board.create("实现", "基于调研写代码", listOf(first.id), listOf("app/src/main"), "worker-a", "lead", 2L).also { result = it.second }.first
        val second = result.task!!

        val blocked = board.claim(second.id, null, "worker-a", 3L)
        assertFalse(blocked.second.ok)
        assertEquals("DEPENDENCIES_BLOCKED", blocked.second.code)

        board = board.claim(first.id, 1L, "worker-b", 4L).first
        board = board.complete(first.id, 2L, "worker-b", "已整理来源", 5L).first

        val claimed = board.claim(second.id, 1L, "worker-a", 6L)
        assertTrue(claimed.second.ok)
        assertEquals(TeamTaskStatus.IN_PROGRESS, claimed.second.task!!.status)
        assertEquals("worker-a", claimed.second.task!!.owner)
    }

    @Test
    fun staleRevisionIsRejectedWithoutOverwriting() {
        var board = TeamTaskBoard()
        val created = board.create("任务", "说明", emptyList(), emptyList(), null, "lead", 1L)
        board = created.first
        val task = created.second.task!!
        board = board.claim(task.id, 1L, "worker-a", 2L).first
        val stale = board.complete(task.id, 1L, "worker-a", "旧版本提交", 3L)
        assertFalse(stale.second.ok)
        assertEquals("REVISION_CONFLICT", stale.second.code)
        assertEquals(TeamTaskStatus.IN_PROGRESS, board.task(task.id)!!.status)
        val fresh = board.complete(task.id, 2L, "worker-a", "完成", 4L)
        assertTrue(fresh.second.ok)
        assertEquals(TeamTaskStatus.COMPLETED, fresh.first.task(task.id)!!.status)
        assertEquals("完成", fresh.first.task(task.id)!!.result)
    }

    @Test
    fun writeScopeOverlapProducesWarningOnly() {
        val board = TeamTaskBoard()
            .create("写 UI", "界面", emptyList(), listOf("app/src/main/ui"), "worker-a", "lead", 1L).first
        val next = board.create("改设置", "设置页", emptyList(), listOf("app/src/main/ui/settings"), "worker-b", "lead", 2L)
        assertTrue(next.second.ok)
        assertTrue(next.second.warnings.any { it.contains("task-1") })
        val views = next.first.views()
        assertTrue(views.first { it.task.id == "task-2" }.writeScopeWarnings.isNotEmpty())
    }

    @Test
    fun cycleAndInvalidOwnershipAreRejected() {
        var board = TeamTaskBoard()
        board = board.create("A", "", emptyList(), emptyList(), null, "lead", 1L).first
        board = board.create("B", "", listOf("task-1"), emptyList(), null, "lead", 2L).first
        val cycle = board.update(
            taskId = "task-1",
            expectedRevision = 1L,
            subject = null,
            description = null,
            dependencies = listOf("task-2"),
            writeScopes = null,
            owner = null,
            actor = "lead",
            now = 3L,
        )
        assertFalse(cycle.second.ok)
        assertEquals("DEPENDENCY_CYCLE", cycle.second.code)

        val hijack = board.update(
            taskId = "task-1",
            expectedRevision = 1L,
            subject = null,
            description = null,
            dependencies = null,
            writeScopes = null,
            owner = "worker-b",
            actor = "worker-a",
            now = 4L,
        )
        assertFalse(hijack.second.ok)
        assertEquals("FORBIDDEN", hijack.second.code)
    }

    @Test
    fun completionReportsUnlockedDependentsAndReopenWorks() {
        var board = TeamTaskBoard()
        board = board.create("A", "", emptyList(), emptyList(), "lead", "lead", 1L).first
        board = board.create("B", "", listOf("task-1"), emptyList(), null, "lead", 2L).first
        board = board.claim("task-1", 1L, "lead", 3L).first
        val completed = board.complete("task-1", 2L, "lead", "done", 4L)
        assertTrue(completed.second.ok)
        assertTrue(completed.second.warnings.any { it.contains("task-2") })
        assertEquals(TeamTaskStatus.COMPLETED, completed.second.task!!.status)

        val reopened = completed.first.reopen("task-1", 3L, "lead", 5L)
        assertTrue(reopened.second.ok)
        assertEquals(TeamTaskStatus.PENDING, reopened.first.task("task-1")!!.status)
        assertNull(reopened.first.task("task-1")!!.owner)
        assertEquals("", reopened.first.task("task-1")!!.result)
        assertFalse(reopened.first.views().first { it.task.id == "task-2" }.ready)
    }

    @Test
    fun deleteRejectsDependentsAndInProgressTasks() {
        var board = TeamTaskBoard()
        board = board.create("A", "", emptyList(), emptyList(), null, "lead", 1L).first
        board = board.create("B", "", listOf("task-1"), emptyList(), null, "lead", 2L).first
        val blockedDelete = board.delete("task-1", 1L, "lead")
        assertFalse(blockedDelete.second.ok)
        assertEquals("TASK_HAS_DEPENDENTS", blockedDelete.second.code)

        board = board.claim("task-1", 1L, "lead", 3L).first
        val inProgress = board.delete("task-1", 2L, "lead")
        assertFalse(inProgress.second.ok)
        assertEquals("TASK_IN_PROGRESS", inProgress.second.code)

        val workerDelete = board.delete("task-1", 2L, "worker-a")
        assertEquals("FORBIDDEN", workerDelete.second.code)
        assertNotNull(board.task("task-1"))
    }

    @Test
    fun deleteKeepsTombstoneAndNeverReusesTaskId() {
        var board = TeamTaskBoard()
        board = board.create("A", "", emptyList(), emptyList(), "lead", "lead", 1L).first
        val deleted = board.delete("task-1", 1L, "lead", 2L, "不再需要")
        assertTrue(deleted.second.ok)
        assertNull(deleted.first.task("task-1"))
        assertEquals(1, deleted.first.tombstones.size)
        assertEquals("不再需要", deleted.first.tombstones.first().reason)

        val created = deleted.first.create("B", "", emptyList(), emptyList(), null, "lead", 3L)
        assertTrue(created.second.ok)
        assertEquals("task-2", created.second.task!!.id)
        assertEquals(1, created.first.tombstones.size)
    }

    @Test
    fun taskLimitAndReleaseOwnedByWork() {
        var board = TeamTaskBoard()
        repeat(TeamTaskBoard.MAX_TASKS) { index ->
            board = board.create("任务$index", "", emptyList(), emptyList(), null, "lead", index.toLong()).first
        }
        val overflow = board.create("超出", "", emptyList(), emptyList(), null, "lead", 99L)
        assertFalse(overflow.second.ok)
        assertEquals("TASK_LIMIT_REACHED", overflow.second.code)

        board = board.claim("task-1", 1L, "worker-a", 100L).first
        val (next, released) = board.releaseOwnedBy("worker-a", 101L)
        assertEquals(listOf("task-1"), released.map { it.id })
        assertEquals(TeamTaskStatus.PENDING, next.task("task-1")!!.status)
        assertNull(next.task("task-1")!!.owner)
        assertEquals(3L, next.task("task-1")!!.revision)
    }
}
