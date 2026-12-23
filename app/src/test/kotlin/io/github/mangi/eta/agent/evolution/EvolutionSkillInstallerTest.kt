package io.github.mangi.eta.agent.evolution

import io.github.mangi.eta.agent.skill.SkillIndexService
import io.github.mangi.eta.data.db.EtaDatabase
import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** 起草的技能必须真的成为技能索引里的一项；撤销要把目录删干净，恢复要能重建。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class EvolutionSkillInstallerTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private lateinit var skillsRoot: File
    private lateinit var indexService: SkillIndexService
    private lateinit var installer: EvolutionSkillInstaller

    @Before
    fun setUp() {
        EtaDatabase.closeForTests()
        RuntimeEnvironment.getApplication().deleteDatabase("eta.db")
        skillsRoot = temporary.newFolder("skills")
        indexService = SkillIndexService(RuntimeEnvironment.getApplication(), skillsRoot)
        installer = EvolutionSkillInstaller(skillsRoot, indexService)
    }

    private fun draft(id: String = "draft_1", name: String = "daily-report") = EvolutionSkillDraft(
        id = id,
        skillId = name,
        name = name,
        summary = "汇总日报",
        steps = listOf("取日志", "摘报错"),
        evidenceRefs = listOf("run:r1"),
        sourceRunId = "r1",
        createdAtMillis = 1L,
    )

    @Test
    fun materializingCreatesAnEnabledSkillInTheIndex() {
        installer.materialize(draft())

        val entry = indexService.listSkillsForManagement(forceRefresh = true)
            .singleOrNull { it.id == "daily-report" }
        assertTrue("起草的技能没有进入技能索引", entry != null)
        assertTrue("起草的技能应当可直接使用", entry!!.enabled)
        assertTrue(File(skillsRoot, "daily-report/SKILL.md").isFile)
        assertTrue(
            "技能正文要有步骤：${File(skillsRoot, "daily-report/SKILL.md").readText()}",
            File(skillsRoot, "daily-report/SKILL.md").readText().contains("1. 取日志"),
        )
    }

    @Test
    fun removeDeletesOnlyTheDirectoryThisDraftOwns() {
        installer.materialize(draft())
        installer.remove("daily-report", "draft_1")

        assertFalse(File(skillsRoot, "daily-report").exists())
        assertFalse(
            "撤销后技能索引里不该再有它",
            indexService.listSkillsForManagement(forceRefresh = true).any { it.id == "daily-report" },
        )
    }

    @Test
    fun aForeignSkillWithTheSameNameIsNotOverwritten() {
        val foreign = File(skillsRoot, "daily-report/SKILL.md")
        foreign.parentFile?.mkdirs()
        foreign.writeText("---\nname: daily-report\ndescription: 用户自己装的\n---\n")

        val result = runCatching { installer.materialize(draft()) }

        assertTrue("同名技能不属于这份起草记录时不许覆盖", result.isFailure)
        assertTrue(foreign.readText().contains("用户自己装的"))
    }

    @Test
    fun restoreRebuildsTheDeletedDirectory() {
        installer.materialize(draft())
        installer.remove("daily-report", "draft_1")

        installer.materialize(draft())

        assertTrue(File(skillsRoot, "daily-report/SKILL.md").isFile)
        assertTrue(indexService.listSkillsForManagement(forceRefresh = true).any { it.id == "daily-report" })
    }
}
