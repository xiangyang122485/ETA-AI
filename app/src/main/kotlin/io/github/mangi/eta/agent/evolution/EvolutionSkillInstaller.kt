package io.github.mangi.eta.agent.evolution

import android.content.Context
import io.github.mangi.eta.agent.skill.SkillIndexService
import io.github.mangi.eta.agent.skill.SkillParser
import io.github.mangi.eta.agent.skill.SkillRuntime
import io.github.mangi.eta.agent.skill.deleteSkillPathWithoutFollowingLinks
import io.github.mangi.eta.agent.skill.moveSkillDirectoryAtomically
import io.github.mangi.eta.agent.skill.skillInstallerWorkRoot
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption

/**
 * 把起草记录落成真实的技能目录。
 *
 * 写入走 Skills 自己的跨进程锁与暂存目录：与技能安装器串行，扫描索引不会撞见半个目录。
 * 目录只在本记录拥有时才覆盖或删除；用户后来手动改过的同名技能不会被接管。
 */
internal class EvolutionSkillInstaller(
    private val skillsRoot: File,
    private val indexService: SkillIndexService,
) {
    constructor(context: Context) : this(
        skillsRoot = SkillRuntime.skillsRoot(context),
        indexService = SkillRuntime.createIndexService(context),
    )

    fun materialize(draft: EvolutionSkillDraft) {
        indexService.withMutationLock {
            val target = File(skillsRoot, draft.skillId)
            if (Files.exists(target.toPath(), LinkOption.NOFOLLOW_LINKS) && !isOwnedBy(target, draft.id)) {
                throw IOException("同名技能已存在：${draft.skillId}")
            }
            val workRoot = skillInstallerWorkRoot(skillsRoot)
            val staging = File(workRoot, "draft-${draft.id}")
            if (!deleteSkillPathWithoutFollowingLinks(workRoot, staging)) {
                throw IOException("无法清理技能暂存目录")
            }
            if (!staging.mkdirs()) throw IOException("无法创建技能暂存目录")
            try {
                File(staging, "SKILL.md").writeText(draft.toSkillMarkdown())
                if (Files.exists(target.toPath(), LinkOption.NOFOLLOW_LINKS) &&
                    !deleteSkillPathWithoutFollowingLinks(skillsRoot, target)
                ) {
                    throw IOException("无法替换旧技能目录")
                }
                moveSkillDirectoryAtomically(staging, target)
            } finally {
                deleteSkillPathWithoutFollowingLinks(workRoot, staging)
            }
            indexService.listSkillsForManagement(forceRefresh = true)
        }
    }

    fun remove(skillId: String, draftId: String) {
        indexService.withMutationLock {
            val target = File(skillsRoot, skillId)
            if (!Files.exists(target.toPath(), LinkOption.NOFOLLOW_LINKS)) return@withMutationLock
            if (!isOwnedBy(target, draftId)) {
                throw IOException("技能目录不属于这份起草记录：$skillId")
            }
            if (!deleteSkillPathWithoutFollowingLinks(skillsRoot, target)) {
                throw IOException("无法删除技能目录：$skillId")
            }
            indexService.listSkillsForManagement(forceRefresh = true)
        }
    }

    private fun isOwnedBy(target: File, draftId: String): Boolean = runCatching {
        val frontmatter = SkillParser.parseSkillFile(File(target, "SKILL.md"))?.frontmatter
            ?: return@runCatching false
        val metadata = frontmatter["metadata"]?.let(SkillParser::parseIndentedBlock) ?: return@runCatching false
        metadata["eta-draft-id"] == draftId
    }.getOrDefault(false)
}
