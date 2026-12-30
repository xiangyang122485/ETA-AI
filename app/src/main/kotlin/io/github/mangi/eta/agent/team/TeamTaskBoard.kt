package io.github.mangi.eta.agent.team

/**
 * 原生智能体团队（Agent Team）共享任务板。
 *
 * 移植自 DeepSeek Harness Agent Teams 的核心语义：任务有依赖、负责人、写入范围与 revision，
 * 认领/完成/更新都按 revision 做 CAS，避免并行 teammate 互相覆盖；写入范围重叠只给提示不阻塞，
 * 由主 Agent（lead）决定是否拆分文件。这里保持纯 Kotlin，便于单测覆盖并发语义。
 */
enum class TeamTaskStatus(val wire: String) {
    PENDING("pending"),
    IN_PROGRESS("in_progress"),
    COMPLETED("completed");

    companion object {
        fun fromWire(value: String): TeamTaskStatus? =
            entries.firstOrNull { it.wire == value.trim().lowercase() }
    }
}

data class TeamTask(
    val id: String,
    val subject: String,
    val description: String = "",
    val status: TeamTaskStatus = TeamTaskStatus.PENDING,
    val owner: String? = null,
    val dependencies: List<String> = emptyList(),
    val writeScopes: List<String> = emptyList(),
    val revision: Long = 1L,
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
    val result: String = "",
    val createdBy: String = "lead",
)

data class TeamTaskView(
    val task: TeamTask,
    val ready: Boolean,
    val blockedBy: List<String>,
    val writeScopeWarnings: List<String>,
)

data class TeamActionResult(
    val ok: Boolean,
    val code: String = "",
    val message: String = "",
    val task: TeamTask? = null,
    val tasks: List<TeamTask> = emptyList(),
    val warnings: List<String> = emptyList(),
)

data class TeamTaskTombstone(
    val id: String,
    val subject: String,
    val deletedBy: String,
    val deletedAt: Long,
    val reason: String = "",
)

data class TeamTaskBoard(
    val tasks: List<TeamTask> = emptyList(),
    val tombstones: List<TeamTaskTombstone> = emptyList(),
) {

    fun task(id: String): TeamTask? = tasks.firstOrNull { it.id == id }

    fun views(): List<TeamTaskView> = tasks
        .sortedWith(
            compareBy<TeamTask>(
                { when (it.status) { TeamTaskStatus.IN_PROGRESS -> 0; TeamTaskStatus.PENDING -> 1; TeamTaskStatus.COMPLETED -> 2 } },
                { it.createdAt },
                { it.id },
            ),
        )
        .map { task ->
            val blocked = task.dependencies.filter { dependencyId ->
                tasks.firstOrNull { it.id == dependencyId }?.status != TeamTaskStatus.COMPLETED
            }
            TeamTaskView(
                task = task,
                ready = task.status == TeamTaskStatus.PENDING && blocked.isEmpty(),
                blockedBy = blocked,
                writeScopeWarnings = if (task.status == TeamTaskStatus.COMPLETED) {
                    emptyList()
                } else {
                    scopeConflicts(task.writeScopes, excludeTaskId = task.id)
                },
            )
        }

    fun create(
        subject: String,
        description: String,
        dependencies: List<String>,
        writeScopes: List<String>,
        owner: String?,
        actor: String,
        now: Long,
    ): Pair<TeamTaskBoard, TeamActionResult> {
        val cleanSubject = subject.trim().take(MAX_SUBJECT_CHARS)
        if (cleanSubject.isEmpty()) return this to failure("SUBJECT_REQUIRED", "任务标题 subject 不能为空。")
        if (tasks.size >= MAX_TASKS) {
            return this to failure("TASK_LIMIT_REACHED", "任务板已达上限 $MAX_TASKS 个任务；先完成并清理或删除不再需要的任务，再创建新任务。")
        }
        val cleanDeps = dependencies.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        val missing = cleanDeps.filter { dep -> tasks.none { it.id == dep } }
        if (missing.isNotEmpty()) {
            return this to failure("UNKNOWN_DEPENDENCY", "依赖任务不存在：${missing.joinToString()}。先创建依赖任务再建立后续任务。")
        }
        val cleanScopes = normalizeScopes(writeScopes)
        val cleanOwner = normalizeOwner(owner)
        val nextId = nextTaskId()
        val warnings = if (cleanScopes.isEmpty()) emptyList() else scopeConflicts(cleanScopes, excludeTaskId = nextId)
        val task = TeamTask(
            id = nextId,
            subject = cleanSubject,
            description = description.trim().take(MAX_DESCRIPTION_CHARS),
            status = TeamTaskStatus.PENDING,
            owner = cleanOwner,
            dependencies = cleanDeps,
            writeScopes = cleanScopes,
            revision = 1L,
            createdAt = now,
            updatedAt = now,
            createdBy = actor,
        )
        val nextBoard = copy(tasks = tasks + task)
        return nextBoard to TeamActionResult(
            ok = true,
            message = "已创建任务 ${task.id}",
            task = task,
            tasks = nextBoard.tasks,
            warnings = warnings,
        )
    }

    fun update(
        taskId: String,
        expectedRevision: Long?,
        subject: String?,
        description: String?,
        dependencies: List<String>?,
        writeScopes: List<String>?,
        owner: String?,
        actor: String,
        now: Long,
    ): Pair<TeamTaskBoard, TeamActionResult> {
        val current = task(taskId) ?: return this to failure("TASK_NOT_FOUND", "任务 $taskId 不存在；先 list 查看当前任务板。")
        revisionConflict(current, expectedRevision)?.let { return this to it }
        if (!isLead(actor) && current.owner != actor) {
            return this to failure("FORBIDDEN", "只有 lead 或任务负责人 ${current.owner ?: "(未分配)"} 可以修改 ${current.id}。")
        }
        var cleanSubject = current.subject
        if (subject != null) {
            cleanSubject = subject.trim().take(MAX_SUBJECT_CHARS)
            if (cleanSubject.isEmpty()) return this to failure("SUBJECT_REQUIRED", "任务标题 subject 不能为空。")
        }
        var cleanDeps = current.dependencies
        if (dependencies != null) {
            cleanDeps = dependencies.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            if (current.id in cleanDeps) return this to failure("SELF_DEPENDENCY", "任务不能依赖自己。")
            val missing = cleanDeps.filter { dep -> tasks.none { it.id == dep } }
            if (missing.isNotEmpty()) {
                return this to failure("UNKNOWN_DEPENDENCY", "依赖任务不存在：${missing.joinToString()}。")
            }
            if (hasCycle(current.id, cleanDeps)) {
                return this to failure("DEPENDENCY_CYCLE", "依赖关系形成环：${cleanDeps.joinToString()}。")
            }
        }
        var cleanOwner = current.owner
        if (owner != null) {
            val normalizedOwner = normalizeOwner(owner)
            if (!isLead(actor) && normalizedOwner != actor) {
                return this to failure("FORBIDDEN", "只有 lead 可以把任务改派给其他成员。")
            }
            cleanOwner = normalizedOwner
        }
        val cleanScopes = if (writeScopes != null) normalizeScopes(writeScopes) else current.writeScopes
        val warnings = if (cleanScopes.isEmpty()) emptyList() else scopeConflicts(cleanScopes, excludeTaskId = current.id)
        val updated = current.copy(
            subject = cleanSubject,
            description = description?.trim()?.take(MAX_DESCRIPTION_CHARS) ?: current.description,
            dependencies = cleanDeps,
            writeScopes = cleanScopes,
            owner = cleanOwner,
            revision = current.revision + 1,
            updatedAt = now,
        )
        val nextBoard = replace(updated)
        return nextBoard to TeamActionResult(
            ok = true,
            message = "已更新任务 ${updated.id}（revision ${updated.revision}）",
            task = updated,
            tasks = nextBoard.tasks,
            warnings = warnings,
        )
    }

    fun claim(
        taskId: String,
        expectedRevision: Long?,
        actor: String,
        now: Long,
    ): Pair<TeamTaskBoard, TeamActionResult> {
        val current = task(taskId) ?: return this to failure("TASK_NOT_FOUND", "任务 $taskId 不存在；先 list 查看当前任务板。")
        revisionConflict(current, expectedRevision)?.let { return this to it }
        if (current.status == TeamTaskStatus.COMPLETED) {
            return this to failure("TASK_ALREADY_COMPLETED", "任务 ${current.id} 已完成；若需重做请先 reopen。")
        }
        if (current.status == TeamTaskStatus.IN_PROGRESS && current.owner != null && current.owner != actor && !isLead(actor)) {
            return this to failure("TASK_OWNED_BY_OTHER", "任务 ${current.id} 正由 ${current.owner} 处理，等待其完成或让 lead 改派。")
        }
        val blocked = current.dependencies.filter { dep ->
            tasks.firstOrNull { it.id == dep }?.status != TeamTaskStatus.COMPLETED
        }
        if (blocked.isNotEmpty()) {
            return this to failure("DEPENDENCIES_BLOCKED", "任务 ${current.id} 的前置依赖尚未完成：${blocked.joinToString()}。先做能推进的任务或等待依赖完成。")
        }
        val updated = current.copy(
            status = TeamTaskStatus.IN_PROGRESS,
            owner = actor,
            revision = current.revision + 1,
            updatedAt = now,
        )
        val nextBoard = replace(updated)
        return nextBoard to TeamActionResult(
            ok = true,
            message = "已认领任务 ${updated.id}",
            task = updated,
            tasks = nextBoard.tasks,
            warnings = scopeConflicts(updated.writeScopes, excludeTaskId = updated.id),
        )
    }

    fun release(
        taskId: String,
        expectedRevision: Long?,
        actor: String,
        now: Long,
    ): Pair<TeamTaskBoard, TeamActionResult> {
        val current = task(taskId) ?: return this to failure("TASK_NOT_FOUND", "任务 $taskId 不存在。")
        revisionConflict(current, expectedRevision)?.let { return this to it }
        if (!isLead(actor) && current.owner != actor) {
            return this to failure("FORBIDDEN", "只有 lead 或任务负责人可以释放 ${current.id}。")
        }
        if (current.status != TeamTaskStatus.IN_PROGRESS) {
            return this to failure("TASK_NOT_IN_PROGRESS", "任务 ${current.id} 当前不在进行中，无需释放。")
        }
        val updated = current.copy(
            status = TeamTaskStatus.PENDING,
            owner = null,
            revision = current.revision + 1,
            updatedAt = now,
        )
        val nextBoard = replace(updated)
        return nextBoard to TeamActionResult(
            ok = true,
            message = "已释放任务 ${updated.id}",
            task = updated,
            tasks = nextBoard.tasks,
        )
    }

    fun complete(
        taskId: String,
        expectedRevision: Long?,
        actor: String,
        result: String,
        now: Long,
    ): Pair<TeamTaskBoard, TeamActionResult> {
        val current = task(taskId) ?: return this to failure("TASK_NOT_FOUND", "任务 $taskId 不存在。")
        revisionConflict(current, expectedRevision)?.let { return this to it }
        if (current.status == TeamTaskStatus.COMPLETED) {
            return this to failure("TASK_ALREADY_COMPLETED", "任务 ${current.id} 已完成。")
        }
        if (!isLead(actor) && current.owner != actor) {
            return this to failure("FORBIDDEN", "只有 lead 或任务负责人可以完成 ${current.id}；先 claim 认领。")
        }
        if (current.status != TeamTaskStatus.IN_PROGRESS && current.owner == null) {
            return this to failure("TASK_NOT_CLAIMED", "任务 ${current.id} 还未被认领；先 claim 再完成。")
        }
        val updated = current.copy(
            status = TeamTaskStatus.COMPLETED,
            owner = current.owner ?: actor,
            result = result.trim().take(MAX_RESULT_CHARS),
            revision = current.revision + 1,
            updatedAt = now,
        )
        val nextBoard = replace(updated)
        val unlocked = nextBoard.tasks.filter { task ->
            task.status == TeamTaskStatus.PENDING &&
                task.dependencies.contains(updated.id) &&
                task.dependencies.all { dep -> nextBoard.task(dep)?.status == TeamTaskStatus.COMPLETED }
        }
        return nextBoard to TeamActionResult(
            ok = true,
            message = buildString {
                append("已完成任务 ${updated.id}")
                if (unlocked.isNotEmpty()) append("；解锁了 ${unlocked.joinToString { it.id }}")
            },
            task = updated,
            tasks = nextBoard.tasks,
            warnings = unlocked.map { "任务 ${it.id} 前置依赖已齐，可以认领。" },
        )
    }

    fun reopen(
        taskId: String,
        expectedRevision: Long?,
        actor: String,
        now: Long,
    ): Pair<TeamTaskBoard, TeamActionResult> {
        val current = task(taskId) ?: return this to failure("TASK_NOT_FOUND", "任务 $taskId 不存在。")
        revisionConflict(current, expectedRevision)?.let { return this to it }
        if (current.status != TeamTaskStatus.COMPLETED) {
            return this to failure("TASK_NOT_COMPLETED", "任务 ${current.id} 尚未完成，无需 reopen。")
        }
        if (!isLead(actor)) {
            return this to failure("FORBIDDEN", "只有 lead 可以重新打开已完成任务。")
        }
        val updated = current.copy(
            status = TeamTaskStatus.PENDING,
            owner = null,
            result = "",
            revision = current.revision + 1,
            updatedAt = now,
        )
        val nextBoard = replace(updated)
        return nextBoard to TeamActionResult(
            ok = true,
            message = "已重新打开任务 ${updated.id}",
            task = updated,
            tasks = nextBoard.tasks,
        )
    }

    fun delete(
        taskId: String,
        expectedRevision: Long?,
        actor: String,
        now: Long = 0L,
        reason: String = "",
    ): Pair<TeamTaskBoard, TeamActionResult> {
        val current = task(taskId) ?: return this to failure("TASK_NOT_FOUND", "任务 $taskId 不存在。")
        revisionConflict(current, expectedRevision)?.let { return this to it }
        if (!isLead(actor)) return this to failure("FORBIDDEN", "只有 lead 可以删除任务。")
        if (current.status == TeamTaskStatus.IN_PROGRESS) {
            return this to failure("TASK_IN_PROGRESS", "任务 ${current.id} 进行中；先让负责人完成或释放，再删除。")
        }
        val dependents = tasks.filter { current.id in it.dependencies }
        if (dependents.isNotEmpty()) {
            return this to failure("TASK_HAS_DEPENDENTS", "这些任务依赖 ${current.id}：${dependents.joinToString { it.id }}；先更新它们的 dependencies。")
        }
        val tombstone = TeamTaskTombstone(
            id = current.id,
            subject = current.subject,
            deletedBy = actor,
            deletedAt = now,
            reason = reason.trim().take(200),
        )
        val nextBoard = copy(
            tasks = tasks.filterNot { it.id == current.id },
            tombstones = (tombstones + tombstone).takeLast(MAX_TOMBSTONES),
        )
        return nextBoard to TeamActionResult(
            ok = true,
            message = "已删除任务 ${current.id}（保留删除墓碑，任务 ID 不会复用）",
            tasks = nextBoard.tasks,
        )
    }

    private fun replace(updated: TeamTask): TeamTaskBoard =
        copy(tasks = tasks.map { if (it.id == updated.id) updated else it })

    /** teammate 被中断后，把它名下进行中的任务释放回待认领，避免任务板卡死。 */
    fun releaseOwnedBy(agent: String, now: Long): Pair<TeamTaskBoard, List<TeamTask>> {
        val cleanAgent = normalizeOwner(agent) ?: return this to emptyList()
        var nextBoard = this
        val released = mutableListOf<TeamTask>()
        for (task in tasks) {
            if (task.owner == cleanAgent && task.status == TeamTaskStatus.IN_PROGRESS) {
                val updated = task.copy(
                    status = TeamTaskStatus.PENDING,
                    owner = null,
                    revision = task.revision + 1,
                    updatedAt = now,
                )
                nextBoard = nextBoard.replace(updated)
                released += updated
            }
        }
        return nextBoard to released
    }

    private fun revisionConflict(current: TeamTask, expectedRevision: Long?): TeamActionResult? {
        if (expectedRevision == null || expectedRevision < 0) return null
        if (current.revision == expectedRevision) return null
        return failure(
            "REVISION_CONFLICT",
            "任务 ${current.id} 已被他人更新（期望 revision=$expectedRevision，当前=${current.revision}）；先 list 获取最新任务板再重试。",
        )
    }

    private fun hasCycle(taskId: String, newDependencies: List<String>): Boolean {
        val graph = tasks.associate { it.id to it.dependencies }.toMutableMap()
        graph[taskId] = newDependencies
        val visiting = mutableSetOf<String>()
        val visited = mutableSetOf<String>()
        fun visit(id: String): Boolean {
            if (id in visiting) return true
            if (id in visited) return false
            visiting += id
            for (dependency in graph[id].orEmpty()) {
                if (visit(dependency)) return true
            }
            visiting -= id
            visited += id
            return false
        }
        return visit(taskId)
    }

    private fun scopeConflicts(scopes: List<String>, excludeTaskId: String): List<String> {
        if (scopes.isEmpty()) return emptyList()
        val warnings = mutableListOf<String>()
        for (other in tasks) {
            if (other.id == excludeTaskId || other.status == TeamTaskStatus.COMPLETED) continue
            val overlapping = overlappingScopes(scopes, other.writeScopes)
            if (overlapping.isNotEmpty()) {
                warnings += "写入范围与 ${other.id}（${other.status.wire}, owner=${other.owner ?: "未分配"}）重叠：$overlapping"
            }
        }
        return warnings
    }

    private fun nextTaskId(): String {
        val used = tasks + tombstones.map { TeamTask(id = it.id, subject = it.subject) }
        val max = used.mapNotNull { it.id.removePrefix("task-").toIntOrNull() }.maxOrNull() ?: 0
        var candidate = max + 1
        while (used.any { it.id == "task-$candidate" }) candidate += 1
        return "task-$candidate"
    }

    private fun failure(code: String, message: String): TeamActionResult =
        TeamActionResult(ok = false, code = code, message = message)

    companion object {
        const val MAX_SUBJECT_CHARS = 160
        const val MAX_DESCRIPTION_CHARS = 4_000
        const val MAX_RESULT_CHARS = 4_000
        private const val MAX_SCOPES = 24
        const val MAX_TASKS = 48
        const val MAX_TOMBSTONES = 40

        fun isLead(actor: String): Boolean = actor.trim() == "lead"

        fun normalizeOwner(owner: String?): String? =
            owner?.trim()?.takeIf { it.isNotEmpty() }?.take(64)

        fun normalizeScopes(scopes: List<String>): List<String> =
            scopes.map { normalizeScope(it) }.filter { it.isNotEmpty() }.distinct().take(MAX_SCOPES)

        private fun normalizeScope(raw: String): String =
            raw.trim().replace('\\', '/').removePrefix("./").trimEnd('/').take(200)

        private fun overlappingScopes(left: List<String>, right: List<String>): List<String> {
            val hits = mutableListOf<String>()
            for (a in left) {
                for (b in right) {
                    if (scopeOverlap(a, b)) hits += "$a ↔ $b"
                }
            }
            return hits.distinct().take(4)
        }

        internal fun scopeOverlap(a: String, b: String): Boolean {
            if (a.isEmpty() || b.isEmpty()) return false
            val left = a.substringBefore('*')
            val right = b.substringBefore('*')
            if (left.isEmpty() || right.isEmpty()) return true
            return left == right ||
                left.startsWith(right.trimEnd('/') + "/") ||
                right.startsWith(left.trimEnd('/') + "/")
        }
    }
}