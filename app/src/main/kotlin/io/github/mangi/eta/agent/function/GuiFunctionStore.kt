package io.github.mangi.eta.agent.function

import io.github.mangi.eta.agent.terminal.TerminalRuntime
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale
import org.json.JSONObject

/**
 * 固化流程的落盘仓库：工作区 `functions/gui/<id>.json`。
 *
 * 与 Subagent Profile 同一套边界：只认 kebab-case 的 id、拒绝符号链接、写临时文件再替换。
 * 每次读写都过一遍校验，坏文件被跳过而不是让整份清单消失——模型存了一个写坏的流程，
 * 不该连带让其他流程用不了。
 */
internal class GuiFunctionStore(
    private val directory: () -> File = { File(TerminalRuntime.userWorkspacePath, "functions/gui") },
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val lock = Any()

    fun list(): List<GuiFunction> = synchronized(lock) { readAll() }

    fun get(id: String): GuiFunction? = synchronized(lock) { readOne(id) }

    fun save(function: GuiFunction): GuiFunction = synchronized(lock) {
        val existing = readOne(function.id)
        if (existing == null && readAll().size >= MAX_FUNCTIONS) {
            throw IllegalStateException("已保存的界面流程达到上限 $MAX_FUNCTIONS 个；先删除不用的流程")
        }
        write(function)
        function
    }

    fun delete(id: String): Boolean = synchronized(lock) {
        if (!isValidId(id)) return false
        val file = fileFor(id)
        if (!file.isFile || Files.isSymbolicLink(file.toPath())) return false
        file.delete()
    }

    fun recordRun(id: String, success: Boolean, failure: String = ""): GuiFunction? = synchronized(lock) {
        update(id) { current ->
            current.copy(
                runs = current.runs + 1,
                successes = current.successes + if (success) 1 else 0,
                lastFailure = if (success) current.lastFailure else failure.take(200),
                updatedAt = clock(),
            )
        }
    }

    /** 同形状的规则只留最后一条：同一处失败反复记录，学到的应当是最近那次的做法。 */
    fun addRecoveryRule(id: String, rule: GuiRecoveryRule): GuiFunction? = synchronized(lock) {
        update(id) { current ->
            val kept = current.recovery.filterNot { existing ->
                existing.failureCode == rule.failureCode &&
                    existing.stepIndex == rule.stepIndex &&
                    existing.stepAction == rule.stepAction &&
                    existing.stepFind == rule.stepFind
            }
            current.copy(
                recovery = (kept + rule).takeLast(MAX_RECOVERY_RULES_PER_FUNCTION),
                updatedAt = clock(),
            )
        }
    }

    private fun update(id: String, transform: (GuiFunction) -> GuiFunction): GuiFunction? {
        val current = readOne(id) ?: return null
        val next = transform(current)
        write(next)
        return next
    }

    private fun readOne(id: String): GuiFunction? {
        if (!isValidId(id)) return null
        val file = fileFor(id)
        if (!file.isFile || Files.isSymbolicLink(file.toPath())) return null
        if (file.length() !in 1..MAX_FILE_BYTES) return null
        val json = runCatching { JSONObject(file.readText(Charsets.UTF_8)) }.getOrNull() ?: return null
        return GuiFunction.fromJson(json)
    }

    private fun readAll(): List<GuiFunction> {
        val root = directory()
        if (!root.isDirectory || Files.isSymbolicLink(root.toPath())) return emptyList()
        val canonicalRoot = runCatching { root.canonicalFile.toPath() }.getOrNull() ?: return emptyList()
        return root.listFiles()
            .orEmpty()
            .asSequence()
            .filter { it.isFile && it.name.endsWith(".json") && !it.name.startsWith(".") }
            .mapNotNull { file ->
                val id = file.nameWithoutExtension.lowercase(Locale.ROOT)
                if (!isValidId(id)) return@mapNotNull null
                if (file.length() !in 1..MAX_FILE_BYTES) return@mapNotNull null
                if (Files.isSymbolicLink(file.toPath())) return@mapNotNull null
                val canonical = runCatching { file.canonicalFile.toPath() }.getOrNull() ?: return@mapNotNull null
                if (!canonical.startsWith(canonicalRoot)) return@mapNotNull null
                readOne(id)
            }
            .distinctBy { it.id }
            .sortedBy { it.id }
            .toList()
    }

    private fun write(function: GuiFunction) {
        val root = directory()
        if (!root.exists() && !root.mkdirs()) {
            error("无法创建界面流程目录：${root.absolutePath}")
        }
        val canonicalRoot = root.canonicalFile.toPath()
        val target = fileFor(function.id)
        val canonicalTarget = target.canonicalFile.toPath()
        require(canonicalTarget.startsWith(canonicalRoot) && canonicalTarget != canonicalRoot) {
            "非法的界面流程文件路径"
        }
        require(!Files.isSymbolicLink(target.toPath())) { "拒绝写入符号链接文件" }
        val temporary = File(root, "${function.id}.json.tmp")
        temporary.writeText(function.toJson().toString(), Charsets.UTF_8)
        runCatching {
            Files.move(
                temporary.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        }.getOrElse {
            Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun fileFor(id: String): File = File(directory(), "$id.json")

    companion object {
        const val MACRO_TOOL_PREFIX = "gui_macro_"
        const val MAX_FUNCTIONS = 60
        const val MAX_RECOVERY_RULES_PER_FUNCTION = 8
        private const val MAX_FILE_BYTES = 256 * 1024L
        private val ID_REGEX = Regex("^[a-z0-9]+(?:-[a-z0-9]+)*$")

        fun isValidId(id: String): Boolean = id.length in 2..40 && ID_REGEX.matches(id)

        fun toolNameOf(id: String): String = MACRO_TOOL_PREFIX + id.replace('-', '_')

        fun idOfToolName(toolName: String): String? {
            if (!toolName.startsWith(MACRO_TOOL_PREFIX)) return null
            val id = toolName.removePrefix(MACRO_TOOL_PREFIX).replace('_', '-')
            return id.takeIf(::isValidId)
        }

        /** 中文名在工具名里没有位置：退化成时间戳兜底，展示名仍用原文。 */
        fun slugify(name: String): String {
            val base = name.trim().lowercase(Locale.ROOT)
                .replace(Regex("[^a-z0-9]+"), "-")
                .trim('-')
                .take(40)
            if (base.length >= 2) return base
            return "fn-" + System.currentTimeMillis().toString(36)
        }
    }
}

/**
 * 本轮已成功执行的界面动作。
 *
 * 只收"动作真的发出去了"的步骤：失败步骤留在轨迹里只会被原样重放一遍。
 * `do_steps` 整批成功才提交；单条动作只要成功即记。`gui_function_save` 从这里取 `from_trajectory`。
 */
internal class GuiTrajectoryRecorder(private val maxSteps: Int = 40) {
    private val steps = ArrayDeque<JSONObject>()
    private val anchor = ArrayList<String>()
    private var packageName = ""

    data class Snapshot(
        val steps: List<JSONObject>,
        val packageName: String,
        val anchor: List<String> = emptyList(),
    )

    /**
     * [anchor] 只在第一步之前生效：那是流程真正的起点屏，之后的界面已经被自己改过。
     * 起点文字是重放前唯一能判定"现在能不能开始"的依据，模型没显式给 `start_anchor` 时用它。
     */
    @Synchronized
    fun record(step: JSONObject, packageName: String?, anchor: List<String> = emptyList()) {
        val packageOfStep = packageName?.trim().orEmpty()
        if (this.packageName.isEmpty() && packageOfStep.isNotEmpty()) this.packageName = packageOfStep
        if (steps.isEmpty() && this.anchor.isEmpty()) {
            this.anchor += anchor.map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(MAX_ANCHORS)
        }
        steps.addLast(JSONObject(step.toString()))
        while (steps.size > maxSteps) steps.removeFirst()
    }

    @Synchronized
    fun recordBatch(batch: List<JSONObject>, packageName: String?, anchor: List<String> = emptyList()) {
        batch.forEach { record(it, packageName, anchor) }
    }

    @Synchronized
    fun snapshot(): Snapshot =
        Snapshot(steps.map { JSONObject(it.toString()) }, packageName, anchor.toList())

    @Synchronized
    fun size(): Int = steps.size

    @Synchronized
    fun clear() {
        steps.clear()
        anchor.clear()
        packageName = ""
    }

    companion object {
        const val MAX_ANCHORS = 4
    }
}
